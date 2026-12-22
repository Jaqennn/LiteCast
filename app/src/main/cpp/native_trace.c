#include "native_trace.h"
#include <pthread.h>
#include <fcntl.h>
#include <unistd.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>

static pthread_mutex_t trace_lock = PTHREAD_MUTEX_INITIALIZER;
static int trace_fd = -1;
static char previous[96];
void litecast_trace_open(const char *path) {
    pthread_mutex_lock(&trace_lock);
    if (trace_fd >= 0) close(trace_fd);
    trace_fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    previous[0] = 0;
    pthread_mutex_unlock(&trace_lock);
}
/* Fixed stage labels only: no URLs, addresses, keys, or sender-provided strings.
 * Written before risky operations, never from a signal handler. This is a bounded
 * breadcrumb trail, not proof that an interrupted session necessarily crashed. */
void litecast_trace(const char *stage) {
    pthread_mutex_lock(&trace_lock);
    if (trace_fd >= 0 && strcmp(previous, stage)) {
        struct stat info;
        if (fstat(trace_fd, &info) == 0 && info.st_size > 24000) ftruncate(trace_fd, 0);
        struct timespec now;
        clock_gettime(CLOCK_REALTIME, &now);
        char line[192];
        int size = snprintf(line, sizeof(line), "%lld.%03ld tid=%ld %s\n",
            (long long)now.tv_sec, now.tv_nsec / 1000000, (long)syscall(SYS_gettid), stage);
        if (size > 0 && size < (int)sizeof(line) && write(trace_fd, line, size) == size) {
            fsync(trace_fd);
            snprintf(previous, sizeof(previous), "%s", stage);
        }
    }
    pthread_mutex_unlock(&trace_lock);
}
void litecast_trace_audio(int ct, int spf, int backlog, int cushion, int mean_us,
                          int max_us, int errors, unsigned packets, long long pts_ms) {
    if (pthread_mutex_trylock(&trace_lock) != 0) return;
    if (trace_fd >= 0) {
        struct stat info;
        if (fstat(trace_fd, &info) == 0 && info.st_size > 24000) ftruncate(trace_fd, 0);
        struct timespec now;
        clock_gettime(CLOCK_REALTIME, &now);
        char line[256];
        int n = snprintf(line, sizeof(line),
            "%lld.%03ld audio ct=%d spf=%d queue_ms=%d cushion_ms=%d decode_us=%d/%d errors=%d packets=%u pts_ms=%lld\n",
            (long long)now.tv_sec, now.tv_nsec / 1000000, ct, spf, backlog, cushion,
            mean_us, max_us, errors, packets, pts_ms);
        if (n > 0 && n < (int)sizeof(line)) (void)write(trace_fd, line, n);
    }
    pthread_mutex_unlock(&trace_lock);
}
static int _path_eq(const char *path, size_t len, const char *lit) {
    return strlen(lit) == len && strncmp(path, lit, len) == 0;
}

static int _is_ascii_alpha(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
}

static int _is_seg_char(char c) {
    return _is_ascii_alpha(c) || (c >= '0' && c <= '9') || c == '-';
}

void litecast_trace_request(const char *method, const char *url) {
    if (!method || !url) { litecast_trace("request.invalid"); return; }
    if (!strcmp(method, "SETUP")) { litecast_trace("request.setup"); return; }
    if (!strcmp(method, "TEARDOWN")) { litecast_trace("request.teardown"); return; }
    if (!strcmp(method, "RECORD")) { litecast_trace("request.record"); return; }
    if (!strcmp(method, "OPTIONS")) { litecast_trace("request.options"); return; }
    if (!strcmp(method, "FLUSH")) { litecast_trace("request.flush"); return; }
    if (!strcmp(method, "GET_PARAMETER")) { litecast_trace("request.get-parameter"); return; }
    if (!strcmp(method, "SET_PARAMETER")) { litecast_trace("request.set-parameter"); return; }

    size_t plen = strcspn(url, "?");
    if (_path_eq(url, plen, "/info")) litecast_trace("request.info");
    else if (_path_eq(url, plen, "/server-info")) litecast_trace("request.server-info");
    else if (_path_eq(url, plen, "/pair-pin-start")) litecast_trace("request.pair-pin-start");
    else if (_path_eq(url, plen, "/pair-setup-pin")) litecast_trace("request.pair-setup-pin");
    else if (_path_eq(url, plen, "/pair-setup")) litecast_trace("request.pair-setup");
    else if (_path_eq(url, plen, "/pair-verify")) litecast_trace("request.pair-verify");
    else if (_path_eq(url, plen, "/fp-setup")) litecast_trace("request.fp-setup");
    else if (_path_eq(url, plen, "/fp-setup2")) litecast_trace("request.fp-setup2");
    else if (_path_eq(url, plen, "/audioMode")) litecast_trace("request.audio-mode");
    else if (_path_eq(url, plen, "/feedback")) litecast_trace("request.feedback");
    else if (_path_eq(url, plen, "/reverse")) litecast_trace("request.reverse");
    else if (_path_eq(url, plen, "/play")) litecast_trace("request.play");
    else if (_path_eq(url, plen, "/playback-info")) litecast_trace("request.playback-info");
    else if (_path_eq(url, plen, "/stop")) litecast_trace("request.stop");
    else if (_path_eq(url, plen, "/action")) litecast_trace("request.action");
    else if (_path_eq(url, plen, "/rate")) litecast_trace("request.rate");
    else if (_path_eq(url, plen, "/scrub")) litecast_trace("request.scrub");
    else if (_path_eq(url, plen, "/setProperty")) litecast_trace("request.set-property");
    else if (_path_eq(url, plen, "/getProperty")) litecast_trace("request.get-property");
    else if (plen >= 12 && !strncmp(url + plen - 12, "/master.m3u8", 12)) litecast_trace("request.hls.master");
    else if (plen >= 5 && !strncmp(url + plen - 5, ".m3u8", 5)) litecast_trace("request.hls.playlist");
    else if (url[0] == '/' && plen > 1) {
        const char *seg = url + 1;
        size_t seg_len = 0;
        while (seg_len < plen - 1 && seg[seg_len] != '/') seg_len++;
        int safe = seg_len >= 1 && seg_len <= 20 && _is_ascii_alpha(seg[0]);
        for (size_t i = 1; safe && i < seg_len; i++) {
            if (!_is_seg_char(seg[i])) safe = 0;
        }
        if (safe) {
            char stage[48];
            memcpy(stage, "request.other.", 14);
            for (size_t i = 0; i < seg_len; i++) {
                char c = seg[i];
                if (c >= 'A' && c <= 'Z') c = (char)(c + ('a' - 'A'));
                stage[14 + i] = c;
            }
            stage[14 + seg_len] = '\0';
            litecast_trace(stage);
        } else {
            litecast_trace("request.other");
        }
    } else {
        litecast_trace("request.other");
    }
}
