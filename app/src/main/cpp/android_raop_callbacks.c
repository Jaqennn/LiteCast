/*
 * Implements raop_callbacks_t by forwarding to Java/Kotlin via JNI.
 * All callbacks fire from RAOP's internal pthreads, so we AttachCurrentThread.
 */

#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <errno.h>
#include <android/log.h>
#include "android_raop_callbacks.h"
#include "audio_engine.h"
#include "android_jni_thread.h"
#include "native_trace.h"

#define TAG "AirPlayNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* Receiver-local generations survive native server restarts. Never expose
   streamConnectionID, client IDs or pointers to diagnostics. */
static uint64_t _next_stream_id(void) {
    static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
    static uint64_t last;
    pthread_mutex_lock(&lock);
    uint64_t id = ++last;
    pthread_mutex_unlock(&lock);
    return id;
}

static void _clear_exception(JNIEnv *env) {
    if (env && (*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

/* Safe UTF-8 -> jstring conversion: ART's NewStringUTF aborts on 4-byte UTF-8 (emoji)
   or invalid byte sequences. Fast-path pure ASCII, otherwise use String(byte[], "UTF-8"). */
static jstring _new_utf8_string(JNIEnv *env, const char *str) {
    if (!str) str = "";
    size_t len = 0;
    int ascii = 1;
    for (const unsigned char *p = (const unsigned char *)str; *p; ++p) {
        if (*p >= 0x80) ascii = 0;
        len++;
    }
    if (ascii) {
        jstring s = (*env)->NewStringUTF(env, str);
        if (!s) _clear_exception(env);
        return s;
    }
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
    if (!bytes) {
        _clear_exception(env);
        return NULL;
    }
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)str);
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    jmethodID ctor = str_cls ? (*env)->GetMethodID(env, str_cls, "<init>", "([BLjava/lang/String;)V") : NULL;
    jstring charset = ctor ? (*env)->NewStringUTF(env, "UTF-8") : NULL;
    jstring result = (str_cls && ctor && charset)
        ? (jstring)(*env)->NewObject(env, str_cls, ctor, bytes, charset)
        : NULL;
    if (charset) (*env)->DeleteLocalRef(env, charset);
    if (str_cls) (*env)->DeleteLocalRef(env, str_cls);
    (*env)->DeleteLocalRef(env, bytes);
    if (!result) _clear_exception(env);
    return result;
}

static JNIEnv *_get_env(android_callback_ctx_t *ctx) {
    JNIEnv *env = ctx ? litecast_jni_env(ctx->jvm) : NULL;
    /* Clear any pending exception from a previous callback on this thread,
       otherwise JNI calls like NewByteArray will fatally abort. */
    _clear_exception(env);
    return env;
}

void android_callbacks_init(android_callback_ctx_t *ctx, JNIEnv *env, jobject callback_obj) {
    (*env)->GetJavaVM(env, &ctx->jvm);
    ctx->callback_obj = (*env)->NewGlobalRef(env, callback_obj);
    ctx->h265_enabled = 1;
    ctx->require_pin = 0;
    ctx->registered_count = 0;
    ctx->audio_engine = NULL;
    ctx->pending_audio_id = 0;
    memset(ctx->registered_keys, 0, sizeof(ctx->registered_keys));

    pthread_mutex_init(&ctx->playback_info_lock, NULL);
    playback_wait_init(&ctx->wait);
    ctx->playback_position = 0.0;
    /* -1.0 is the video finished sentinel, reserved for _video_stop */
    ctx->playback_duration = 0.0;
    ctx->playback_rate = 0.0f;
    ctx->playback_ready = 0;

    jclass cls = (*env)->GetObjectClass(env, callback_obj);
    ctx->on_video_data = (*env)->GetMethodID(env, cls, "onVideoData", "([BJZJ)V");
    ctx->on_audio_format = (*env)->GetMethodID(env, cls, "onAudioFormat", "(IIZJ)V");
    ctx->on_audio_data_started = (*env)->GetMethodID(env, cls, "onAudioDataStarted", "(J)V");
    ctx->on_video_size = (*env)->GetMethodID(env, cls, "onVideoSize", "(FFFFJ)V");
    ctx->on_client_volume = (*env)->GetMethodID(env, cls, "onClientVolume", "(F)V");
    ctx->on_client_volume_query = (*env)->GetMethodID(env, cls, "onClientVolumeQuery", "()F");
    ctx->on_audio_teardown = (*env)->GetMethodID(env, cls, "onAudioTeardown", "()V");
    ctx->on_conn_init = (*env)->GetMethodID(env, cls, "onConnectionInit", "()V");
    ctx->on_conn_destroy = (*env)->GetMethodID(env, cls, "onConnectionDestroy", "()V");
    ctx->on_sender_replaced = (*env)->GetMethodID(env, cls, "onSenderReplaced", "()V");
    ctx->on_conn_reset = (*env)->GetMethodID(env, cls, "onConnectionReset", "(I)V");
    ctx->on_display_pin = (*env)->GetMethodID(env, cls, "onDisplayPin", "(Ljava/lang/String;)V");
    ctx->on_metadata = (*env)->GetMethodID(env, cls, "onMetadata", "([B)V");
    ctx->on_coverart = (*env)->GetMethodID(env, cls, "onCoverArt", "([B)V");
    ctx->on_progress = (*env)->GetMethodID(env, cls, "onProgress", "(JJJ)V");
    ctx->on_dacp_id = (*env)->GetMethodID(env, cls, "onDacpId", "(Ljava/lang/String;Ljava/lang/String;)V");
    ctx->on_mirror_running = (*env)->GetMethodID(env, cls, "onMirrorRunning", "(ZJ)V");
    ctx->on_mirror_error = (*env)->GetMethodID(env, cls, "onMirrorError", "(JI)V");
    ctx->on_video_preparing = (*env)->GetMethodID(env, cls, "onVideoPreparing", "(J)V");
    ctx->on_video_play = (*env)->GetMethodID(env, cls, "onVideoPlay", "(Ljava/lang/String;FJ)V");
    ctx->on_video_scrub = (*env)->GetMethodID(env, cls, "onVideoScrub", "(F)V");
    ctx->on_video_rate = (*env)->GetMethodID(env, cls, "onVideoRate", "(F)V");
    ctx->on_video_stop = (*env)->GetMethodID(env, cls, "onVideoStop", "(J)V");
    ctx->on_video_playlist_remove = (*env)->GetMethodID(env, cls, "onVideoPlaylistRemove", "(J)V");
    ctx->on_video_session_poll = (*env)->GetMethodID(env, cls, "onVideoSessionPoll", "()V");
    (*env)->DeleteLocalRef(env, cls);
}

void android_callbacks_destroy(android_callback_ctx_t *ctx, JNIEnv *env) {
    if (ctx->callback_obj) {
        (*env)->DeleteGlobalRef(env, ctx->callback_obj);
        ctx->callback_obj = NULL;
    }
    for (int i = 0; i < ctx->registered_count; i++) {
        free(ctx->registered_keys[i]);
        ctx->registered_keys[i] = NULL;
    }
    ctx->registered_count = 0;
    pthread_cond_destroy(&ctx->wait.changed);
    pthread_mutex_destroy(&ctx->playback_info_lock);
}

void android_callbacks_update_playback_info(android_callback_ctx_t *ctx, double position,
                                             double duration, float rate, int ready, uint64_t play_id) {
    pthread_mutex_lock(&ctx->playback_info_lock);
    if (playback_publish(&ctx->wait, play_id, ready, duration < 0)) {
        ctx->playback_position = position;
        ctx->playback_duration = duration;
        ctx->playback_rate = rate;
        ctx->playback_ready = ready;
    }
    pthread_mutex_unlock(&ctx->playback_info_lock);
}

static uint64_t _cancel_play(android_callback_ctx_t *ctx) {
    pthread_mutex_lock(&ctx->playback_info_lock);
    uint64_t id = ctx->wait.id;
    if (playback_publish(&ctx->wait, id, false, true)) {
        ctx->playback_position = 0;
        ctx->playback_duration = -1;
        ctx->playback_rate = 0;
        ctx->playback_ready = 0;
    } else {
        id = 0;
    }
    pthread_mutex_unlock(&ctx->playback_info_lock);
    return id;
}

void android_callbacks_cancel_play(android_callback_ctx_t *ctx) {
    _cancel_play(ctx);
}

void android_callbacks_stop_wait(android_callback_ctx_t *ctx) {
    if (!ctx) return;
    pthread_mutex_lock(&ctx->playback_info_lock);
    ctx->wait.stopping = true;
    pthread_cond_broadcast(&ctx->wait.changed);
    pthread_mutex_unlock(&ctx->playback_info_lock);
}

/* --- RAOP callback implementations --- */

static void _audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    if (!ctx->audio_engine || !data || !data->data || data->data_len <= 0) return;
    /* UxPlay has already discarded empty markers and format-only packets. Signal once,
       even when output is still gated behind an existing URL or DLNA player. */
    uint64_t id = __atomic_load_n(&ctx->pending_audio_id, __ATOMIC_ACQUIRE);
    if (id && __atomic_compare_exchange_n(&ctx->pending_audio_id, &id, 0, false,
                                          __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
        JNIEnv *env = _get_env(ctx);
        if (env) (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_audio_data_started, (jlong)id);
    }
    audio_engine_decode(ctx->audio_engine, data->data, data->data_len,
                        (int)data->ct, (int64_t)data->ntp_time_local, data->rtp_time);
}

static void _video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data, uint64_t run_id) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env || !data || !data->data || data->data_len <= 0) return;
    /* raop_rtp_mirror marks undecryptable packets by setting byte 0 (start code) to 1 */
    if (data->data[0]) {
        return;
    }

    jbyteArray arr = (*env)->NewByteArray(env, data->data_len);
    if (!arr) return;
    (*env)->SetByteArrayRegion(env, arr, 0, data->data_len, (jbyte *)data->data);
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_data,
                           arr, (jlong)data->ntp_time_local, (jboolean)data->is_h265, (jlong)run_id);
    (*env)->DeleteLocalRef(env, arr);
}

static void _conn_init(void *cls) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    /* fires for every connection including the player's own hls fetches: clear only a stale sentinel */
    pthread_mutex_lock(&ctx->playback_info_lock);
    if (ctx->playback_duration == -1.0) {
        ctx->playback_position = 0.0;
        ctx->playback_duration = 0.0;
        ctx->playback_rate = 0.0f;
        ctx->playback_ready = 0;
    }
    pthread_mutex_unlock(&ctx->playback_info_lock);
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_conn_init);
}

static void _conn_destroy(void *cls) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_conn_destroy);
}

static void _conn_reset(void *cls, int reason) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_conn_reset, (jint)reason);
}

static void _audio_set_volume(void *cls, float volume) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_client_volume, (jfloat)volume);
}

static void _audio_get_format(void *cls, unsigned char *ct, unsigned short *spf,
                               bool *usingScreen, bool *isMedia, uint64_t *audioFormat) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    char stage[96];
    snprintf(stage, sizeof(stage), "setup.audio ct=%u spf=%u usingScreen=%d isMedia=%d",
             (unsigned)*ct, (unsigned)*spf, *usingScreen, *isMedia);
    litecast_trace(stage);
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    uint64_t id = _next_stream_id();
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_audio_format,
                           (jint)*ct, (jint)*spf, (jboolean)*usingScreen, (jlong)id);
    __atomic_store_n(&ctx->pending_audio_id, *usingScreen ? 0 : id, __ATOMIC_RELEASE);
}

static void _video_report_size(void *cls, float *w_src, float *h_src, float *w, float *h, uint64_t run_id) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_size,
                           (jfloat)*w_src, (jfloat)*h_src, (jfloat)*w, (jfloat)*h, (jlong)run_id);
}

static void _display_pin(void *cls, char *pin) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    
    /* certain senders trigger pair-pin-start even when we advertise no auth */
    if (!ctx->require_pin || !pin) return;

    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    jstring jpin = _new_utf8_string(env, pin);
    if (!jpin) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_display_pin, jpin);
    (*env)->DeleteLocalRef(env, jpin);
    _clear_exception(env);
}

/* Stubs for less critical callbacks */
static void _noop(void *cls) { (void)cls; }
static void _video_pause(void *cls) { LOGI("video_pause"); }
static void _video_resume(void *cls) { LOGI("video_resume"); }
static void _conn_feedback(void *cls) { (void)cls; }
static void _video_stop(void *cls);
static void _video_reset(void *cls, reset_type_t t) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    LOGI("video_reset %d", t);
    if (t == RESET_TYPE_NOHOLD) {
        /* The new RTSP connection is already counted when UxPlay evicts the old one.
         * A last-socket disconnect will never signal this handoff. */
        _cancel_play(ctx);
        JNIEnv *env = _get_env(ctx);
        if (env) (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_sender_replaced);
        return;
    }
    if (t == RESET_TYPE_HLS_SHUTDOWN || t == RESET_TYPE_HLS_EOS) {
        _video_stop(cls);
    }
    if (t == RESET_TYPE_HLS_CONN_CLOSED) {
        /* abandoned only if paused and ready: rate alone is also 0 while buffering */
        pthread_mutex_lock(&ctx->playback_info_lock);
        int paused = ctx->playback_ready && ctx->playback_rate <= 0.0f;
        pthread_mutex_unlock(&ctx->playback_info_lock);
        if (paused) {
            _video_stop(cls);
        }
    }
    if (t == RESET_TYPE_HLS_SHUTDOWN && ctx->raop) {
        raop_remove_hls_connections(ctx->raop);
    }
}
static void _audio_flush(void *cls) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    LOGI("audio_flush");
    if (ctx->audio_engine) audio_engine_flush(ctx->audio_engine);
}

static void _audio_stop_coverart_rendering(void *cls) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    __atomic_store_n(&ctx->pending_audio_id, 0, __ATOMIC_RELEASE);
    LOGI("audio_teardown");
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_audio_teardown);
}
static void _video_flush(void *cls) { LOGI("video_flush"); }
static double _audio_set_client_volume(void *cls) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return 0.0;
    return (double)(*env)->CallFloatMethod(env, ctx->callback_obj, ctx->on_client_volume_query);
}
static void _audio_set_metadata(void *cls, const void *buf, int len) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env || !buf || len <= 0) return;
    jbyteArray arr = (*env)->NewByteArray(env, len);
    if (!arr) { _clear_exception(env); return; }
    (*env)->SetByteArrayRegion(env, arr, 0, len, (jbyte *)buf);
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_metadata, arr);
    (*env)->DeleteLocalRef(env, arr);
    _clear_exception(env);
}

static void _audio_set_coverart(void *cls, const void *buf, int len) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env || !buf || len <= 0) return;
    jbyteArray arr = (*env)->NewByteArray(env, len);
    if (!arr) { _clear_exception(env); return; }
    (*env)->SetByteArrayRegion(env, arr, 0, len, (jbyte *)buf);
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_coverart, arr);
    (*env)->DeleteLocalRef(env, arr);
    _clear_exception(env);
}

static void _audio_remote_control_id(void *cls, const char *dacp_id, const char *active_remote) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    jstring jdacp = _new_utf8_string(env, dacp_id ? dacp_id : "");
    if (!jdacp) return;
    jstring jremote = _new_utf8_string(env, active_remote ? active_remote : "");
    if (!jremote) {
        (*env)->DeleteLocalRef(env, jdacp);
        return;
    }
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_dacp_id, jdacp, jremote);
    (*env)->DeleteLocalRef(env, jdacp);
    (*env)->DeleteLocalRef(env, jremote);
    _clear_exception(env);
}

static void _audio_set_progress(void *cls, uint32_t *start, uint32_t *curr, uint32_t *end) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env || !start || !curr || !end) return;
    char stage[96];
    snprintf(stage, sizeof(stage), "audio.progress start=%u curr=%u end=%u", *start, *curr, *end);
    litecast_trace(stage);
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_progress,
                           (jlong)*start, (jlong)*curr, (jlong)*end);
}

static uint64_t _mirror_video_running(void *cls, bool running, uint64_t run_id) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    if (running) run_id = _next_stream_id();
    char stage[96];
    snprintf(stage, sizeof(stage), "mirror.listener.%s runId=%llu", running ? "start" : "end",
             (unsigned long long)run_id);
    litecast_trace(stage);
    JNIEnv *env = _get_env(ctx);
    if (env) (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_mirror_running,
                                     (jboolean)running, (jlong)run_id);
    return run_id;
}

static void _mirror_error(void *cls, uint64_t run_id, int reason) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    if (!run_id) run_id = _next_stream_id(); /* listener setup failed before running */
    char stage[96];
    snprintf(stage, sizeof(stage), "mirror.error runId=%llu reason=%d",
             (unsigned long long)run_id, reason);
    litecast_trace(stage);
    JNIEnv *env = _get_env(ctx);
    if (env) (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_mirror_error,
                                     (jlong)run_id, (jint)reason);
}

static void _register_client(void *cls, const char *device_id, const char *pk_str, const char *name) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    (void)device_id; (void)name;
    if (!pk_str || ctx->registered_count >= 16) return;
    for (int i = 0; i < ctx->registered_count; i++) {
        if (ctx->registered_keys[i] && strcmp(ctx->registered_keys[i], pk_str) == 0) return;
    }
    char *copy = strdup(pk_str);
    if (!copy) return;
    ctx->registered_keys[ctx->registered_count++] = copy;
    LOGI("registered client pk (slot %d)", ctx->registered_count);
}

static bool _check_register(void *cls, const char *pk_str) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    if (!pk_str) return false;
    for (int i = 0; i < ctx->registered_count; i++) {
        if (ctx->registered_keys[i] && strcmp(ctx->registered_keys[i], pk_str) == 0) return true;
    }
    return false;
}

/* --- AirPlay Video (HLS) playback callbacks --- */

static uint64_t _video_prepare(void *cls, bool fetching_playlist) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    uint64_t id = _next_stream_id();
    pthread_mutex_lock(&ctx->playback_info_lock);
    playback_begin(&ctx->wait, id);
    ctx->playback_position = 0.0;
    ctx->playback_duration = 0.0;
    ctx->playback_rate = 0.0f;
    ctx->playback_ready = 0;
    pthread_mutex_unlock(&ctx->playback_info_lock);
    if (fetching_playlist) {
        litecast_trace("callback.video-prepare.hls");
        JNIEnv *env = _get_env(ctx);
        if (env) (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_preparing, (jlong)id);
        if (!env || (*env)->ExceptionCheck(env)) {
            _clear_exception(env);
            _cancel_play(ctx);
        }
    }
    return id;
}

static void _video_play(void *cls, const char *location, const float start_position, uint64_t id) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    pthread_mutex_lock(&ctx->playback_info_lock);
    bool current = playback_current(&ctx->wait, id);
    if (current) ctx->playback_position = start_position;
    pthread_mutex_unlock(&ctx->playback_info_lock);
    if (!current) {
        litecast_trace("callback.video-play.ignored");
        return;
    }
    litecast_trace("callback.video-play");
    JNIEnv *env = _get_env(ctx);
    jstring jloc = (env && location) ? _new_utf8_string(env, location) : NULL;
    if (jloc) {
        (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_play, jloc,
                               (jfloat)start_position, (jlong)id);
        (*env)->DeleteLocalRef(env, jloc);
        if (!(*env)->ExceptionCheck(env)) return;
        _clear_exception(env);
    }
    litecast_trace("callback.video-play.failed");
    android_callbacks_update_playback_info(ctx, 0, -1, 0, 0, id);
}

/* self-driven senders (macOS) latch their scrubber timeline at /play; hold the response
   until the player reports ready so that read must carry the real duration */
static void _video_wait_ready(void *cls, uint64_t id, bool (*has_input)(void *), void *server) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    int64_t start = playback_now_ns();
    litecast_trace("callback.wait-player");
    pthread_mutex_lock(&ctx->playback_info_lock);
    const char *result = playback_wait_until(&ctx->wait, &ctx->playback_info_lock, id,
                                              start + 10LL * 1000000000, has_input, server);
    pthread_mutex_unlock(&ctx->playback_info_lock);
    char stage[112];
    snprintf(stage, sizeof(stage), "callback.wait-player.done playId=%llu result=%s elapsed_ms=%lld",
             (unsigned long long)id, result, (long long)((playback_now_ns() - start) / 1000000));
    litecast_trace(stage);
}

static void _video_scrub(void *cls, const float position) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_scrub, (jfloat)position);
}

static void _video_rate(void *cls, const float rate) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_rate, (jfloat)rate);
}

static void _video_stop(void *cls) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    uint64_t id = _cancel_play(ctx);
    if (!id) return;
    JNIEnv *env = _get_env(ctx);
    if (!env) return;
    (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_stop, (jlong)id);
}

/* httpd thread: reads the kotlin-pushed snapshot, never calls into the player */
static void _video_acquire_playback_info(void *cls, playback_info_t *info) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    pthread_mutex_lock(&ctx->playback_info_lock);
    info->position = ctx->playback_position;
    info->duration = ctx->playback_duration;
    info->rate = ctx->playback_rate;
    info->ready_to_play = ctx->playback_ready;
    info->playback_buffer_empty = false;
    info->playback_buffer_full = true;
    info->playback_likely_to_keep_up = true;
    info->seek_start = 0.0;
    info->seek_duration = ctx->playback_duration > 0.0 ? ctx->playback_duration : 0.0;
    pthread_mutex_unlock(&ctx->playback_info_lock);
    /* polls are the earliest video-channel signal, starting ~1s before /play */
    JNIEnv *env = _get_env(ctx);
    if (env) {
        (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_session_poll);
    }
}

static float _video_playlist_remove(void *cls) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    uint64_t id = _next_stream_id();
    pthread_mutex_lock(&ctx->playback_info_lock);
    double position = ctx->playback_position;
    playback_begin(&ctx->wait, id);
    ctx->playback_position = 0.0;
    ctx->playback_duration = 0.0;
    ctx->playback_rate = 0.0f;
    ctx->playback_ready = 0;
    pthread_mutex_unlock(&ctx->playback_info_lock);
    litecast_trace("callback.video-playlist-remove");
    JNIEnv *env = _get_env(ctx);
    if (env) {
        (*env)->CallVoidMethod(env, ctx->callback_obj, ctx->on_video_playlist_remove, (jlong)id);
        _clear_exception(env);
    }
    return (float) position;
}

static int _video_set_codec(void *cls, video_codec_t codec) {
    android_callback_ctx_t *ctx = (android_callback_ctx_t *)cls;
    LOGI("video_set_codec: %d (h265_enabled=%d)", codec, ctx->h265_enabled);
    if (codec == VIDEO_CODEC_H265 && !ctx->h265_enabled) return -1;
    return 0;
}

void android_callbacks_fill(raop_callbacks_t *cbs, android_callback_ctx_t *ctx) {
    memset(cbs, 0, sizeof(raop_callbacks_t));
    cbs->cls = ctx;

    cbs->audio_process = _audio_process;
    cbs->video_process = _video_process;
    cbs->video_pause = _video_pause;
    cbs->video_resume = _video_resume;
    cbs->conn_feedback = _conn_feedback;
    cbs->conn_reset = _conn_reset;
    cbs->video_reset = _video_reset;
    cbs->conn_init = _conn_init;
    cbs->conn_destroy = _conn_destroy;
    cbs->audio_flush = _audio_flush;
    cbs->video_flush = _video_flush;
    cbs->audio_set_client_volume = _audio_set_client_volume;
    cbs->audio_set_volume = _audio_set_volume;
    cbs->audio_set_metadata = _audio_set_metadata;
    cbs->audio_set_coverart = _audio_set_coverart;
    cbs->audio_stop_coverart_rendering = _audio_stop_coverart_rendering;
    cbs->audio_remote_control_id = _audio_remote_control_id;
    cbs->audio_set_progress = _audio_set_progress;
    cbs->audio_get_format = _audio_get_format;
    cbs->video_report_size = _video_report_size;
    cbs->mirror_video_running = _mirror_video_running;
    cbs->mirror_error = _mirror_error;
    cbs->display_pin = _display_pin;
    cbs->video_set_codec = _video_set_codec;
    cbs->on_video_prepare = _video_prepare;
    cbs->on_video_play = _video_play;
    cbs->on_video_wait_ready = _video_wait_ready;
    cbs->on_video_scrub = _video_scrub;
    cbs->on_video_rate = _video_rate;
    cbs->on_video_stop = _video_stop;
    cbs->on_video_acquire_playback_info = _video_acquire_playback_info;
    cbs->on_video_playlist_remove = _video_playlist_remove;
    if (ctx->require_pin) {
        cbs->check_register = _check_register;
        cbs->register_client = _register_client;
    }
}
