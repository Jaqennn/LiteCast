/*
 * Native low-latency audio pipeline for the airplay receiver, three layers:
 *   decoding (AAC/ALAC) -> timing/jitter buffer (spike absorption + PTS sync) -> PCM output
 */

#include <jni.h>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

#include "audio_engine.h"
#include "native_trace.h"
#include "audio_decoder.h"
#include "audio_output.h"
#include "log_sink.h"
#include "timeline_buffer.h"

/*
 * debug metrics copied out to Java each overlay poll (see copyDebug). MUST BE PACKED,
 * including nested structs: Java reader (AudioRenderer.audioDebug) mirrors this exact
 * byte layout
 */
struct __attribute__((packed)) AudioDebugData {
    TimelineBuffer::Debug timeline;
    LatencyReporter::Debug decode;
    AudioOutput::Debug output;
    int32_t decodeErrors;  // cumulative packets Decoder::decode() reported as failed
};

struct AudioConfig {
    const int staticCushionMs;   // 0 = adaptive tuner
    const int percentilePct;     // adaptive tuner target percentile
    const int oboeBufferFrames;  // 0 = auto, two bursts in low-latency mode, oboe default in power save
    const bool forceSwAlac;      // embedded ffmpeg software ALAC even when HW available
    const bool forceSwAac;       // embedded ffmpeg software AAC-LC/ELD
    const bool realtimePriority; // decoder: request realtime priority
    const bool lowLatency;       // low-latency decoder + oboe low-latency output
    const bool benchmarkLog;     // periodically log decoder stats
};

struct CodecFormat {
    int spf = 0;  // samples/frame; 0 = not yet announced (decoder uses built-in default)
    bool operator==(const CodecFormat &o) const { return spf == o.spf; }
    bool operator!=(const CodecFormat &o) const { return !(*this == o); }
};

struct AudioEngine {
    AudioEngine(std::shared_ptr<LogSink> log, int sampleRate, int channels)
        : mLog(std::move(log)), mSampleRate(sampleRate), mChannels(channels) {
        mQueued[ctIndex(CT_ALAC)].store(CodecFormat{352}, std::memory_order_relaxed);
        mQueued[ctIndex(CT_AAC_LC)].store(CodecFormat{1024}, std::memory_order_relaxed);
        mQueued[ctIndex(CT_AAC_ELD)].store(CodecFormat{480}, std::memory_order_relaxed);
    }

    ~AudioEngine() {
        delete mPending.load(std::memory_order_relaxed);
    }

    bool configure(const AudioConfig &cfg) {
        std::lock_guard<std::mutex> decodeLock(mDecodeLock);
        std::lock_guard<std::mutex> lk(mRebuildLock);
        if (!mApplied) {
            initInternals(cfg);
            return true;
        }
        // engine may be in use: decode() applies the queued config
        delete mPending.exchange(new AudioConfig(cfg), std::memory_order_release);
        return true;
    }

    bool start() {
        std::lock_guard<std::mutex> lk(mRebuildLock);
        mRunning.store(true, std::memory_order_release);
        if (mOutput && !mOutputActive) {
            mTimeline->flushAndReprime();
            mOutputActive = mOutput->start();
        }
        return mOutputActive;
    }

    void pause() {
        // Flip mRunning first so incoming audio packets drop immediately during teardown
        mRunning.store(false, std::memory_order_release);
        std::lock_guard<std::mutex> decodeLock(mDecodeLock);
        mDecoder = {}; // release HW/SW audio decoder before yielding audio hardware
        std::lock_guard<std::mutex> lk(mRebuildLock);
        if (mOutput && mOutputActive) {
            mOutput->stop();
            mOutputActive = false;
        }
        if (mTimeline) mTimeline->requestFlush();
    }

    void flush() {
        std::lock_guard<std::mutex> decodeLock(mDecodeLock);
        mDecoder = {}; // joins the MediaCodec drain thread before resetting its timeline
        std::lock_guard<std::mutex> lk(mRebuildLock);
        if (mTimeline) mTimeline->requestFlush();
        mRetryAtNs = 0;
        mLastDiagnosticNs = 0;
        mPackets = 0;
        litecast_trace("audio.flush.applied");
    }

    // No concurrent callbacks are allowed during destroy.
    void stop() {
        mRunning.store(false, std::memory_order_release);
        std::lock_guard<std::mutex> decodeLock(mDecodeLock);
        if (mOutput) mOutput->stop();
        mOutputActive = false;
        mDecoder = {};
    }

    void setClientGain(float g) {
        std::lock_guard<std::mutex> lk(mRebuildLock);
        mClientGain = g;
        if (mOutput) mOutput->setClientGain(g);
    }

    void onFormat(int ct, int spf) {
        const int i = ctIndex(ct);
        if (i < 0 || spf <= 0) return;
        mQueued[i].store(CodecFormat{spf}, std::memory_order_release);
    }

    bool copyDebug(void *dst, size_t dstLen) {
        if (dstLen < sizeof(AudioDebugData)) return false;
        {
            // never block: return stale data if lock in use
            std::unique_lock<std::mutex> lk(mRebuildLock, std::try_to_lock);
            if (lk.owns_lock() && mOutput) {
                mDebug.timeline = mTimeline->debugInfo();
                mDebug.decode = mDecLatency.debugInfo();
                mDebug.output = mOutput->debugInfo();
                mDebug.decodeErrors = mDecodeErrors.load(std::memory_order_relaxed);
            }
        }
        memcpy(dst, &mDebug, sizeof(mDebug));
        return true;
    }

    // touches decoder: must not run concurrently with stop()
    void decode(const uint8_t *data, size_t len, int ct, int64_t ptsNs, uint32_t rtp) {
        // Drop packets safely while output is paused or gated (prevents premature decoder
        // creation and queue buildup during HDMI -> AirPlay handoff buffer).
        if (!mRunning.load(std::memory_order_acquire)) return;
        std::lock_guard<std::mutex> decodeLock(mDecodeLock);
        if (!mTimeline || !mRunning.load(std::memory_order_acquire)) return;
        if (mPending.load(std::memory_order_relaxed)) {
            if (AudioConfig *raw = mPending.exchange(nullptr, std::memory_order_acquire)) {
                std::unique_ptr<AudioConfig> c(raw);
                mDecoder = {};
                std::lock_guard<std::mutex> lk(mRebuildLock);
                if (mOutputActive) mOutput->stop();
                mOutput.reset();
                initInternals(*c);
                mOutputActive = mRunning.load(std::memory_order_acquire) ? mOutput->start() : false;
            }
        }

        const int ci = ctIndex(ct);
        const CodecFormat wantConfig = ci >= 0 ? mQueued[ci].load(std::memory_order_acquire) : CodecFormat{};
        // transient codec-service failure does not mute entire session
        const bool changed = ct != mDecoder.ct || wantConfig != mDecoder.format;
        if (changed || (!mDecoder.decoder && monoNs() >= mRetryAtNs)) {
            mDecoder = {}; // release old decoder first to free resources
            if (changed) { // also the first packet after flush(), pause() or a config change
                mTimeline->requestFlush();
                mHaveFrame = false;
                // Buffered music has no picture to match, so ride out short pauses in delivery
                // instead of running dry. Mirroring and video sound (AAC) stay low-latency.
                mTimeline->setMinimumCushionMs(ct == CT_ALAC ? MUSIC_CUSHION_MS : 0);
            }
            // codec switch is a discontinuity; reanchor before spawning the new drain thread
            mTimeline->reanchorTracker();
            litecast_trace("audio.decoder.init.begin");
            mDecoder = {ct, wantConfig,
                        makeDecoder(ct, wantConfig.spf, mSampleRate, mChannels, *mTimeline,
                                    mDecLatency, *mLog,
                                    ct == CT_ALAC ? mApplied->forceSwAlac : mApplied->forceSwAac,
                                    mApplied->realtimePriority, mApplied->lowLatency)};
            litecast_trace(mDecoder.decoder ? "audio.decoder.init.ready" : "audio.decoder.init.failed");
            mRetryAtNs = mDecoder.decoder ? 0 : monoNs() + DECODER_RETRY_NS;
        }
        const int64_t mediaNs = ct == CT_ALAC ? sampleTimeNs(rtp) : ptsNs;
        if (mDecoder.decoder && !mDecoder.decoder->decode(data, len, mediaNs))
            mDecodeErrors.fetch_add(1, std::memory_order_relaxed);
        ++mPackets;
        const int64_t now = monoNs();
        if (now - mLastDiagnosticNs >= 5 * NS_PER_SEC) {
            mLastDiagnosticNs = now;
            const auto t = mTimeline->debugInfo();
            const auto d = mDecLatency.debugInfo();
            // Numeric, bounded, rate-limited snapshots; no fsync on the audio path.
            litecast_trace_audio(ct, wantConfig.spf, t.backlogMs, t.tunedCushionMs,
                d.meanUs, d.maxUs, mDecodeErrors.load(), mPackets, ptsNs / 1000000);
        }
    }

private:
    // Music packets on a continuous sample timeline: sender clock corrections in ptsNs would
    // otherwise read as gaps or late packets.
    int64_t sampleTimeNs(uint32_t rtp) {
        mFrame = mHaveFrame ? mFrame + (int32_t)(rtp - mLastRtp) : FIRST_FRAME;
        if (mFrame <= 0) mFrame = FIRST_FRAME;
        mHaveFrame = true;
        mLastRtp = rtp;
        return mFrame / mSampleRate * NS_PER_SEC + mFrame % mSampleRate * NS_PER_SEC / mSampleRate;
    }

    static constexpr int MUSIC_CUSHION_MS = 300;
    static constexpr int64_t FIRST_FRAME = 1LL << 32;  // non-zero, with room to move back
    int64_t mFrame = 0;       // guarded by mDecodeLock, like the next two
    uint32_t mLastRtp = 0;
    bool mHaveFrame = false;

    static int ctIndex(int ct) {
        switch (ct) {
            case CT_ALAC:    return 0;
            case CT_AAC_LC:  return 1;
            case CT_AAC_ELD: return 2;
            default:         return -1;
        }
    }

    void initInternals(const AudioConfig &cfg) {
        mDecLatency.setEnableLogging(cfg.benchmarkLog);
        mTimeline = std::make_shared<TimelineBuffer>(mSampleRate, mChannels,
                                                     cfg.staticCushionMs, cfg.percentilePct);
        mOutput = AudioOutput::create(mSampleRate, mChannels, cfg.oboeBufferFrames,
                                      cfg.lowLatency, mTimeline, mLog);
        mOutput->setClientGain(mClientGain);  // carry current level across rebuild
        mApplied = std::make_unique<AudioConfig>(cfg);
    }

    const int mSampleRate;
    const int mChannels;
    std::unique_ptr<AudioConfig> mApplied;
    std::shared_ptr<LogSink> mLog;

    // thread safety: decode thread reads mTimeline/mOutput unguarded (nothing else writes them outside teardown) and writes them under mRebuildLock
    // all other threads read them under mRebuildLock; mDecoder is decode-thread-only
    // teardown stop() requires caller to guarantee no in-flight or future decode() calls

    std::mutex mDecodeLock; // decode/flush serialize; always acquired before mRebuildLock
    std::mutex mRebuildLock;
    int64_t mLastDiagnosticNs = 0;
    unsigned mPackets = 0;
    std::shared_ptr<TimelineBuffer> mTimeline; // guarded by mRebuildLock
    std::shared_ptr<AudioOutput> mOutput;      // guarded by mRebuildLock
    std::atomic<bool> mRunning{false};         // requested output state; atomic for fast drop in decode()
    bool mOutputActive = false;                // actual output state, guarded by mRebuildLock
    float mClientGain = 1.0f;                  // last-set sender gain, guarded by mRebuildLock

    LatencyReporter mDecLatency{"decode", *mLog};
    // decoder + codec/config it was built with
    // ct == -1: not initialized; ct != -1 && decoder == nullptr: build for ct failed
    struct CreatedDecoder {
        int ct = -1;
        CodecFormat format;
        std::unique_ptr<Decoder> decoder;
    };
    CreatedDecoder mDecoder;
    static constexpr int64_t DECODER_RETRY_NS = 1'000'000'000LL;
    int64_t mRetryAtNs = 0;  // earliest retry of failed decoder

    // wanted config per codec, keyed by ctIndex
    static constexpr int NUM_CT = 3;
    std::atomic<CodecFormat> mQueued[NUM_CT] = {};

    // pending config change, applied on next decode()
    std::atomic<AudioConfig *> mPending{nullptr};

    AudioDebugData mDebug{};
    std::atomic<int32_t> mDecodeErrors{0};
};

AudioEngine *audio_engine_create(std::shared_ptr<LogSink> log, int sampleRate, int channels) {
    if (!log) return nullptr;
    return new AudioEngine(std::move(log), sampleRate, channels);
}



extern "C" {

void audio_engine_set_default_stream_values(int sampleRate, int framesPerBurst) {
    // configures oboe's OpenSL ES backend for pre-AAudio devices
    if (sampleRate > 0) oboe::DefaultStreamValues::SampleRate = sampleRate;
    if (framesPerBurst > 0) oboe::DefaultStreamValues::FramesPerBurst = framesPerBurst;
}

bool audio_engine_configure(AudioEngine *engine, int cushionMs, int percentilePct,
                            int oboeBufferFrames, bool forceSwAlac, bool forceSwAac,
                            bool realtimePriority, bool lowLatency, bool benchmarkLog) {
    if (!engine) return false;
    return engine->configure({cushionMs, percentilePct, oboeBufferFrames, forceSwAlac, forceSwAac,
                              realtimePriority, lowLatency, benchmarkLog});
}

void audio_engine_set_client_gain(AudioEngine *engine, float gain) {
    if (engine) engine->setClientGain(gain);
}

void audio_engine_flush(AudioEngine *engine) {
    if (engine) engine->flush();
}

void audio_engine_on_format(AudioEngine *engine, int ct, int spf) {
    if (engine) engine->onFormat(ct, spf);
}

bool audio_engine_start(AudioEngine *engine) {
    return engine && engine->start();
}

void audio_engine_pause(AudioEngine *engine) {
    if (engine) engine->pause();
}

bool audio_engine_get_debug(AudioEngine *engine, void *dst, size_t dstLen) {
    if (!engine || !dst) return false;
    return engine->copyDebug(dst, dstLen);
}

void audio_engine_destroy(AudioEngine *engine) {
    if (!engine) return;
    engine->stop();
    delete engine;
}

// decode straight from RAOP audio callback, no JNI crossing
void audio_engine_decode(AudioEngine *engine, const uint8_t *data, int len, int ct, int64_t pts_ns, uint32_t rtp) {
    if (engine && data && len > 0) {
        engine->decode(data, (size_t)len, ct, pts_ns, rtp);
    }
}

}
