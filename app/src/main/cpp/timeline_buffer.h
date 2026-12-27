#ifndef TIMELINE_BUFFER_H
#define TIMELINE_BUFFER_H

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>

#include "audio_time.h"
#include "sync_schedule.h"

/*
 * lock-free SPSC ring of int16 samples (interleaved frames); positions are
 * non-wrapping 64-bit counters so empty/full are unambiguous without spare slot
 */
class SpscRing {
public:
    explicit SpscRing(size_t capacitySamples)
        : mCapacity(capacitySamples), mBuf(new int16_t[capacitySamples]) {}

    size_t available() const {  // samples readable
        return (size_t)(mWrite.load(std::memory_order_acquire) - mRead.load(std::memory_order_acquire));
    }

    // producer: push up to n samples, drops what doesn't fit
    size_t write(const int16_t *src, size_t n) {
        const uint64_t w = mWrite.load(std::memory_order_relaxed);
        const uint64_t r = mRead.load(std::memory_order_acquire);
        const size_t freeSpace = mCapacity - (size_t)(w - r);
        if (n > freeSpace) n = freeSpace;
        const size_t wi = (size_t)(w % mCapacity);
        const size_t first = (n < mCapacity - wi) ? n : (mCapacity - wi);
        memcpy(&mBuf[wi], src, first * sizeof(int16_t));
        if (n > first) memcpy(&mBuf[0], src + first, (n - first) * sizeof(int16_t));
        mWrite.store(w + n, std::memory_order_release);
        return n;
    }

    // Flush is requested by the producer; only the consumer moves the read head.
    uint64_t writePosition() const { return mWrite.load(std::memory_order_acquire); }
    uint64_t readPosition() const { return mRead.load(std::memory_order_relaxed); }  // consumer
    void discardThrough(uint64_t boundary) {
        const uint64_t r = mRead.load(std::memory_order_relaxed);
        if (boundary > r) mRead.store(boundary, std::memory_order_release);
    }

    // consumer: pop up to n samples
    size_t read(int16_t *dst, size_t n) {
        const uint64_t r = mRead.load(std::memory_order_relaxed);
        const uint64_t w = mWrite.load(std::memory_order_acquire);
        const size_t avail = (size_t)(w - r);
        if (n > avail) n = avail;
        const size_t ri = (size_t)(r % mCapacity);
        const size_t first = (n < mCapacity - ri) ? n : (mCapacity - ri);
        memcpy(dst, &mBuf[ri], first * sizeof(int16_t));
        if (n > first) memcpy(dst + first, &mBuf[0], (n - first) * sizeof(int16_t));
        mRead.store(r + n, std::memory_order_release);
        return n;
    }

    // consumer: discard up to n oldest samples
    void skip(size_t n) {
        const uint64_t r = mRead.load(std::memory_order_relaxed);
        const uint64_t w = mWrite.load(std::memory_order_acquire);
        const size_t avail = (size_t)(w - r);
        if (n > avail) n = avail;
        mRead.store(r + n, std::memory_order_release);
    }

private:
    const size_t mCapacity;
    std::unique_ptr<int16_t[]> mBuf;
    std::atomic<uint64_t> mWrite{0};
    std::atomic<uint64_t> mRead{0};
};

/*
 * adaptive jitter cushion tuner, NetEQ-inspired but simplified: decaying histogram of
 * packet jitter, cushion = high percentile of it + 1 packet of margin.
 * observe() is producer-thread only; result published via atomic, consumer reads it live
 */
class DelayTracker {
public:
    // staticCushionMs > 0: fixed cushion, tuner disabled
    // staticCushionMs <= 0: tune between MIN_CUSHION_MS and MAX_CUSHION_MS
    DelayTracker(int sampleRate, int channels, int staticCushionMs, int percentilePct)
        : mSampleRate(sampleRate), mChannels(channels),
          mAdaptive(staticCushionMs <= 0),
          mFloor(msToSamples(sampleRate, channels, mAdaptive ? MIN_CUSHION_MS : staticCushionMs)),
          mCeil(msToSamples(sampleRate, channels, mAdaptive ? MAX_CUSHION_MS : staticCushionMs)),
          mPercentilePct(percentilePct),
          mTuned(mFloor) {}

    // ptsNs: packet presentation time; arrivalNs: local arrival time; durNs: packet duration
    void observe(int64_t ptsNs, int64_t arrivalNs, int64_t durNs) {
        if (!mAdaptive) return;

        const int64_t raw = arrivalNs - ptsNs; // arrival latency
        // jitter = latency relative to min latency seen so far (mBaseNs)
        if (!mHaveBase) { mBaseNs = raw; mHaveBase = true; }
        else if (raw < mBaseNs) mBaseNs = raw;
        // creep mBaseNs up slowly: counters clock drift and one freak fast packet
        else mBaseNs += (raw - mBaseNs) >> BASE_CREEP_SHIFT;
        int64_t rel = raw - mBaseNs;
        if (rel < 0) rel = 0;

        int64_t bin64 = rel / BUCKET_NS;
        int bin = (bin64 >= NBUCKETS) ? (NBUCKETS - 1) : (int)bin64;

        // decay: each bin bleeds 1/2^FORGET_SHIFT per packet, current bin topped up by
        // ONE/2^FORGET_SHIFT, so total converges to ONE
        int64_t sum = 0;
        for (int i = 0; i < NBUCKETS; i++) {
            mHist[i] -= (mHist[i] + (1 << FORGET_SHIFT) - 1) >> FORGET_SHIFT;
            sum += mHist[i];
        }
        mHist[bin] += ONE >> FORGET_SHIFT;
        sum += ONE >> FORGET_SHIFT;

        // cushion = smallest delay whose cumulative histogram share reaches percentile
        const int64_t thresh = sum * mPercentilePct / 100;
        int64_t cum = 0; int b = 0;
        for (; b < NBUCKETS - 1; b++) { cum += mHist[b]; if (cum >= thresh) break; }
        // bin is lower bound on delay: take top edge + margin. margin must keep output
        // fed for one data callback and tide us over until next packet
        const int64_t marginNs = std::max(durNs, mOutputBufferNs.load(std::memory_order_relaxed));
        const int64_t targetNs = (int64_t)(b + 1) * BUCKET_NS + marginNs;
        size_t samples = (size_t)(targetNs * mSampleRate / NS_PER_SEC) * mChannels;
        const size_t floor = std::max(mFloor, mMinimum);
        if (samples < floor) samples = floor;
        if (samples > mCeil) samples = mCeil;
        mTuned.store(samples, std::memory_order_relaxed);
    }

    // reset clock base after discontinuity or clock shift/resync so it doesn't poison
    // jitter calculations; producer-thread only (same as observe())
    void reanchor() { mHaveBase = false; }
    void reset() {
        mHaveBase = false;
        std::fill(std::begin(mHist), std::end(mHist), 0);
        mTuned.store(std::max(mFloor, mMinimum), std::memory_order_relaxed);
    }

    // least the tuner may settle on; a cushion fixed by the user is left alone. Producer-thread only.
    void setMinimumMs(int ms) {
        mMinimum = mAdaptive ? msToSamples(mSampleRate, mChannels, ms) : 0;
        mTuned.store(std::max(mFloor, mMinimum), std::memory_order_relaxed);
    }

    // latest tuned cushion in samples; any thread
    size_t target() const { return mTuned.load(std::memory_order_relaxed); }

    void noteOutputBufferFrames(int frames) {
        mOutputBufferNs.store((int64_t)frames * NS_PER_SEC / mSampleRate, std::memory_order_relaxed);
    }

    int64_t outputBufferNs() const { return mOutputBufferNs.load(std::memory_order_relaxed); }

    // largest cushion tuner can reach, in samples
    size_t ceil() const { return mCeil; }

private:
    static size_t msToSamples(int sampleRate, int channels, int ms) {
        return (size_t)sampleRate * ms / 1000 * channels;
    }

    static constexpr int MIN_CUSHION_MS = 0;             // algorithm already enforces effective floor
    static constexpr int MAX_CUSHION_MS = 1000;
    static constexpr int BUCKET_MS = 5;                  // histogram granularity
    static constexpr int NBUCKETS = MAX_CUSHION_MS / BUCKET_MS;
    static constexpr int64_t BUCKET_NS = (int64_t)BUCKET_MS * 1000000LL;
    static constexpr int FORGET_SHIFT = 8;               // ~1/256 decay per packet (~6s @ 23ms)
    static constexpr int BASE_CREEP_SHIFT = 10;          // mBaseNs creep speed
    static constexpr int64_t ONE = 1 << 20;              // histogram fixed-point unit

    const int mSampleRate;
    const int mChannels;
    const bool mAdaptive;                // false = fixed cushion (tuner disabled)
    const size_t mFloor;
    const size_t mCeil;
    const int mPercentilePct;            // arrival-delay percentile cushion targets
    std::atomic<size_t> mTuned;
    std::atomic<int64_t> mOutputBufferNs{0};  // output->producer: oboe output buffer duration
    int64_t mHist[NBUCKETS] = {};
    size_t mMinimum = 0;
    int64_t mBaseNs = 0;
    bool mHaveBase = false;
};

// cumulative diagnostic counters, bumped from producer/consumer, read from stats thread
class TimelineMetrics {
public:
    // packed: nests into AudioDebugData with fixed layout
    struct __attribute__((packed)) Debug {
        uint32_t trims, drops, silences, underruns;  // cumulative; 32-bit to avoid wrap
    };

    void countTrim()     { mTrims.fetch_add(1, std::memory_order_relaxed); }
    void countDrop()     { mDrops.fetch_add(1, std::memory_order_relaxed); }
    void countSilence()  { mSilences.fetch_add(1, std::memory_order_relaxed); }
    void countUnderrun() { mUnderruns.fetch_add(1, std::memory_order_relaxed); }

    // any thread
    Debug debugInfo() const {
        Debug d{};
        d.trims = mTrims.load(std::memory_order_relaxed);
        d.drops = mDrops.load(std::memory_order_relaxed);
        d.silences = mSilences.load(std::memory_order_relaxed);
        d.underruns = mUnderruns.load(std::memory_order_relaxed);
        return d;
    }

private:
    std::atomic<uint32_t> mTrims{0};      // backlog exceeded cap and was trimmed
    std::atomic<uint32_t> mDrops{0};      // late packets dropped, pts slot already passed
    std::atomic<uint32_t> mSilences{0};   // gaps filled with silence
    std::atomic<uint32_t> mUnderruns{0};  // ring ran dry, output padded with silence
};

/*
 * Timeline-synchronized playout buffer: absorbs jitter, clock drift and clock resyncs,
 * syncs audio to its presentation-time tag.
 *
 * One concurrent reader + one concurrent writer OK; multiple readers or writers NOT safe.
 * samples = frames * channels
 */
class TimelineBuffer {
public:
    // cushion policy lives in mTracker; timeline reads mTracker.target() live
    TimelineBuffer(int sampleRate, int channels, int staticCushionMs, int percentilePct)
        : mSampleRate(sampleRate),
          mChannels(channels),
          mTracker(sampleRate, channels, staticCushionMs, percentilePct),
          // ring can't be reallocated mid-stream: size for worst-case backlog, i.e. cap
          // of largest reachable cushion + one throttle window of overshoot (trims are
          // throttled), 2x slack
          // synchronized music queues the sender's whole lead, whatever the cushion is
          mRing(std::max(2 * capOf(mTracker.ceil()) + (size_t)sampleRate * TRIM_THROTTLE_MS / 1000 * channels,
                         (size_t)sampleRate * SYNC_RING_MS / 1000 * channels)),
          mSchedule(sampleRate, channels) {}

    // Play at the sender's presentation time instead of as soon as possible.
    // Producer-side, only right after requestFlush().
    void setSynchronized(bool on) { mSynchronized.store(on, std::memory_order_release); }

    // Producer-side, only right after requestFlush().
    void setMinimumCushionMs(int ms) { mTracker.setMinimumMs(ms); }

    // frames written but not heard yet; any thread
    int64_t unheardFrames() const {
        return (int64_t)(mRing.available() / mChannels) + mTracker.outputBufferNs() * mSampleRate / NS_PER_SEC;
    }

    struct SyncDebug { int leadMs; unsigned segments, skips, holds; };
    SyncDebug syncDebug() const {
        return {(int)(mSchedule.settledLeadNs() / 1'000'000), mSchedule.segments(),
                mSyncSkips.load(std::memory_order_relaxed), mSyncHolds.load(std::memory_order_relaxed)};
    }

    void noteOutputBufferFrames(int frames) { mTracker.noteOutputBufferFrames(frames); }

    // producer: push samples
    void write(const int16_t *pcm, size_t samples, int64_t ptsNs) {
        if (samples == 0) return;
        if (mSynchronized.load(std::memory_order_relaxed)) {
            writeSynchronized(pcm, samples, ptsNs);
            return;
        }
        // pts 0 = sender clock not NTP synced yet
        if (ptsNs == 0) {
            mRing.write(pcm, samples);
            return;
        }
        const int64_t durNs = (int64_t)samples * NS_PER_SEC / mChannels / mSampleRate;

        // consumer underran since last write: it already played the gap as real-time
        // silence, re-anchor so we don't also insert it here, and reset the jitter
        // tracker baseline so a clock shift or pause gap doesn't poison mBaseNs
        const bool underran = mUnderran.exchange(false, std::memory_order_relaxed);
        const bool unanchored = (mExpectedPtsNs == 0);
        const int64_t rawGapNs = unanchored ? 0 : (ptsNs - mExpectedPtsNs);
        const bool longGap = unanchored || rawGapNs > MAX_SILENCE_GAP_NS || rawGapNs < -MAX_GAP_NS;
        if (underran || longGap) mTracker.reanchor();
        if (underran || unanchored) {
            mExpectedPtsNs = ptsNs;
        }
        const int64_t gapNs = ptsNs - mExpectedPtsNs;

        // no-op in static-cushion mode
        mTracker.observe(ptsNs, monoNs(), durNs);

        if (gapNs > MAX_SILENCE_GAP_NS || gapNs < -MAX_GAP_NS) {
            // discontinuity or long silence pause (e.g. episode switch / no_data_marker):
            // re-anchor without backfilling large silence blocks into mRing
        } else if (gapNs > SLACK_NS) {
            // small jitter/packet-loss gap: reproduce as silence only if ring still has
            // audio (empty ring means consumer already output real-time silence) and
            // never pad past soft cap
            const size_t avail = mRing.available();
            const size_t cap = capOf(mTracker.target());
            if (avail > 0 && avail < cap) {
                const size_t maxSilenceFrames = (cap - avail) / mChannels;
                const size_t wantFrames = (size_t)(gapNs * mSampleRate / NS_PER_SEC);
                const size_t silenceFrames = std::min(wantFrames, maxSilenceFrames);
                if (silenceFrames > 0) {
                    writeSilenceFrames(silenceFrames);
                    mMetrics.countSilence();
                }
            }
        } else if (gapNs < -SLACK_NS) {
            // slot already passed (late/overlap): drop
            mMetrics.countDrop();
            return;
        }
        mRing.write(pcm, samples);
        mExpectedPtsNs = ptsNs + durNs;
    }

    // Caller owns the producer (decoder drained/stopped). Preserve samples written
    // after this boundary even when the output callback observes the flush later.
    void requestFlush() {
        mFlushThrough.store(mRing.writePosition(), std::memory_order_release);
        mExpectedPtsNs = 0;
        mSchedule.restart();
        mTracker.reset();
        mUnderran.store(false, std::memory_order_relaxed);
    }

    // consumer: pop frames*channels samples into out, silence-padded on underrun
    void read(int16_t *out, int32_t frames) {
        const uint64_t boundary = mFlushThrough.load(std::memory_order_acquire);
        if (boundary != mAppliedFlush) {
            mRing.discardThrough(boundary);
            mAppliedFlush = boundary;
            mPriming = true;
            mPrimeSilenceFrames = 0;
            mAboveCapSinceNs = 0;
            mLastTrimBlockNs = 0;
            mHolding = true;
        }
        if (mSynchronized.load(std::memory_order_acquire)) {
            readSynchronized(out, frames);
            return;
        }
        const size_t need = (size_t)frames * mChannels;
        const size_t tuned = mTracker.target();
        const int64_t now = monoNs();

        // bound latency: soft cap tracks tuned cushion live with conservative sustain +
        // throttle so mild jitter doesn't glitch; hard cap snaps back immediately when
        // backlog spikes (e.g. burst after stall) instead of playing seconds-old audio
        const size_t avail = mRing.available();
        const size_t softCap = capOf(tuned);
        const size_t hardCap = hardCapOf(tuned);
        if (avail > softCap) {
            if (mAboveCapSinceNs == 0) mAboveCapSinceNs = now;
        } else {
            mAboveCapSinceNs = 0;
        }
        const bool hardTrim = avail > hardCap;
        const bool softTrim = !hardTrim && mAboveCapSinceNs != 0
                && now - mAboveCapSinceNs >= TRIM_SUSTAIN_NS
                && now - mLastTrimBlockNs >= TRIM_THROTTLE_NS;

        int16_t xfadeOld[XFADE_MAX_SAMPLES];
        size_t xfadeSamples = 0;
        bool didTrim = false;
        if (hardTrim || softTrim) {
            const size_t target = std::max(tuned, need);
            const size_t drop = avail > target ? (avail - target) : 0;
            if (drop > 0) {
                didTrim = true;
                if (mChannels <= XFADE_MAX_CHANNELS) {
                    const size_t xfadeFrames = std::min<size_t>(
                        (size_t)mSampleRate * TRIM_XFADE_MS / 1000, XFADE_MAX_FRAMES);
                    xfadeSamples = std::min<size_t>(xfadeFrames * mChannels, std::min(need, drop));
                    xfadeSamples = (xfadeSamples / mChannels) * mChannels;
                }
                if (xfadeSamples > 0) {
                    if (!mPriming) {
                        mRing.read(xfadeOld, xfadeSamples);
                    } else {
                        memset(xfadeOld, 0, xfadeSamples * sizeof(int16_t));
                        mRing.skip(xfadeSamples);
                    }
                    mRing.skip(drop - xfadeSamples);
                } else {
                    mRing.skip(drop);
                }
                mMetrics.countTrim();
                mLastTrimBlockNs = now;
                mAboveCapSinceNs = 0;
            }
        }

        // prebuffer: hold output until cushion fills, builds jitter headroom
        if (mPriming) {
            const size_t buffered = mRing.available();
            // time the wait only while holding partial data; reset on empty ring so the
            // producer gets the full window once a sound starts, otherwise we could time
            // out on pre-sound silence and underrun the instant the first frame lands
            if (buffered == 0) mPrimeSilenceFrames = 0;
            else mPrimeSilenceFrames += (uint32_t)frames;
            // short sound can end before filling cushion; after holding partial data
            // through 2x cushion of silence the sound is complete: play it
            const uint32_t starveFrames = (uint32_t)(2 * tuned / mChannels);
            const bool starved = buffered > 0 && mPrimeSilenceFrames >= starveFrames;
            // also keep priming on empty ring: with 0 cushion `buffered < tuned` is
            // never true, so we'd otherwise underrun on every empty read between sounds
            if (buffered == 0 || (buffered < tuned && !starved)) {
                memset(out, 0, need * sizeof(int16_t));
                return;
            }
            mPriming = false;
            mPrimeSilenceFrames = 0;
        }

        const size_t got = mRing.read(out, need);
        if (didTrim && xfadeSamples > 0 && got > 0) {
            const size_t n = std::min(xfadeSamples, got);
            const size_t fadeFrames = n / mChannels;
            const int32_t denom = (int32_t)(fadeFrames + 1);
            for (size_t f = 0; f < fadeFrames; ++f) {
                const int32_t wNew = (int32_t)(f + 1);
                const int32_t wOld = (int32_t)(fadeFrames - f);
                for (int c = 0; c < mChannels; ++c) {
                    const size_t idx = f * mChannels + (size_t)c;
                    out[idx] = (int16_t)((xfadeOld[idx] * wOld + out[idx] * wNew) / denom);
                }
            }
        }
        if (got < need) {
            memset(out + got, 0, (need - got) * sizeof(int16_t));
            mPriming = true;
            mLastTrimBlockNs = now;  // hold off trims while rebuilding
            mUnderran.store(true, std::memory_order_relaxed);  // producer re-anchors
            mMetrics.countUnderrun();
        }
    }

    // call after discontinuity or clock shift/resync; producer-side, must not run
    // concurrently with write()
    void reanchorTracker() { mTracker.reanchor(); }

    // rebuild prebuffer cushion before resuming, e.g. after output stream restart;
    // must not run concurrently with read()
    void reprime() { mPriming = true; }

    // drop buffered audio + rebuild cushion, so resume after pause doesn't play stale
    // tail; only while output callback is stopped (skip() is consumer-side)
    void flushAndReprime() {
        mRing.skip(mRing.available());
        mPriming = true;
    }

    // debug snapshot: backlog + tuned cushion (ms) + counters; reads only atomics, any thread
    struct __attribute__((packed)) Debug {
        uint16_t backlogMs;         // bounded by ring (few seconds)
        uint16_t tunedCushionMs;    // bounded by MAX_CUSHION_MS
        TimelineMetrics::Debug metrics;
    };
    Debug debugInfo() const {
        Debug d{};
        d.backlogMs = (uint16_t)(mRing.available() / mChannels * 1000 / mSampleRate);
        d.tunedCushionMs = (uint16_t)(mTracker.target() / mChannels * 1000 / mSampleRate);
        d.metrics = mMetrics.debugInfo();
        return d;
    }

private:
    void writeSynchronized(const int16_t *pcm, size_t samples, int64_t ptsNs) {
        const int64_t durNs = (int64_t)samples * NS_PER_SEC / mChannels / mSampleRate;
        if (ptsNs != 0 && mExpectedPtsNs != 0) {
            // lost packets: keep their place, so what follows stays on time
            const int64_t gapNs = ptsNs - mExpectedPtsNs;
            if (gapNs > SLACK_NS && gapNs <= MAX_SILENCE_GAP_NS) {
                writeSilenceFrames((size_t)(gapNs * mSampleRate / NS_PER_SEC));
                mMetrics.countSilence();
            }
        }
        mSchedule.place(mRing.writePosition(), monoNs(), ptsNs != 0, ptsNs - wallNs());
        mRing.write(pcm, samples);
        mExpectedPtsNs = ptsNs == 0 ? 0 : ptsNs + durNs;
    }

    void readSynchronized(int16_t *out, int32_t frames) {
        // out[0] is heard once everything already in the output buffer has played
        const int64_t startNs = monoNs() + mTracker.outputBufferNs();
        int32_t done = 0;
        while (done < frames) {
            int16_t *dst = out + (size_t)done * mChannels;
            const int32_t left = frames - done;
            const uint64_t pos = mRing.readPosition();
            int64_t base = 0;
            uint64_t end = 0;
            bool changed = false;
            const bool scheduled = mSchedule.advance(pos, base, end, changed);
            const size_t queued = scheduled
                    ? (size_t)std::min<uint64_t>(mRing.available(), end - pos) / mChannels : 0;
            if (queued == 0) {
                memset(dst, 0, (size_t)left * mChannels * sizeof(int16_t));
                if (!mHolding) mMetrics.countUnderrun();
                mHolding = true;
                return;
            }
            const int64_t lateNs = startNs + (int64_t)done * NS_PER_SEC / mSampleRate
                    - (base + mSchedule.timeOf(pos));
            const int64_t lateFrames = lateNs * mSampleRate / NS_PER_SEC;
            if (changed || lateNs > SYNC_LIMIT_NS || lateNs < -SYNC_LIMIT_NS) {
                if (!mHolding && lateFrames < 0) mSyncHolds.fetch_add(1, std::memory_order_relaxed);
                mHolding = true;
            }
            if (mHolding) {
                if (lateFrames < 0) {  // not due yet
                    const int32_t n = (int32_t)std::min<int64_t>(left, -lateFrames);
                    memset(dst, 0, (size_t)n * mChannels * sizeof(int16_t));
                    done += n;
                    continue;
                }
                if (lateFrames > 0) {  // its time has passed: rejoin the sender
                    mRing.skip((size_t)std::min<int64_t>((int64_t)queued, lateFrames) * mChannels);
                    if (lateNs > SLACK_NS) mSyncSkips.fetch_add(1, std::memory_order_relaxed);
                    continue;
                }
                mHolding = false;
                mFadeFrames = 0;
            }
            // Small clock drift: slip one frame per callback until back on time.
            if (lateNs > SLACK_NS || lateNs < -SLACK_NS) mSlipping = true;
            else if (lateNs < SLIP_DONE_NS && lateNs > -SLIP_DONE_NS) mSlipping = false;
            if (mSlipping && done == 0 && queued > 1) {
                if (lateNs > 0) {
                    mRing.skip(mChannels);
                    // re-read the queue length and position
                    const size_t n = std::min<size_t>(left, queued - 1);
                    mRing.read(dst, n * mChannels);
                    fadeIn(dst, n);
                    done += (int32_t)n;
                    continue;
                }
                mRing.read(dst, mChannels);
                fadeIn(dst, 1);
                if (left > 1) memcpy(dst + mChannels, dst, mChannels * sizeof(int16_t));
                done += left > 1 ? 2 : 1;
                continue;
            }
            const size_t n = std::min<size_t>(left, queued);
            mRing.read(dst, n * mChannels);
            fadeIn(dst, n);
            done += (int32_t)n;
        }
    }

    // ~3 ms ramp after silence or a skip, so resuming does not click
    void fadeIn(int16_t *pcm, size_t frames) {
        const int total = mSampleRate * TRIM_XFADE_MS / 1000;
        for (size_t f = 0; f < frames && mFadeFrames < total; ++f, ++mFadeFrames)
            for (int c = 0; c < mChannels; ++c) {
                int16_t &s = pcm[f * mChannels + c];
                s = (int16_t)((int32_t)s * mFadeFrames / total);
            }
    }

    // latency ceiling for cushion: 2x, but never below TRIM_FLOOR_MS so tiny cushion
    // still gets slack before a trim (trim costs a glitch)
    size_t capOf(size_t cushionSamples) const {
        return std::max(cushionSamples * 2, (size_t)mSampleRate * TRIM_FLOOR_MS / 1000 * mChannels);
    }

    // hard latency ceiling: bypasses sustain/throttle when burst backlog blows past 2x soft cap
    size_t hardCapOf(size_t cushionSamples) const {
        return std::max(capOf(cushionSamples) * 2, (size_t)mSampleRate * HARD_CAP_FLOOR_MS / 1000 * mChannels);
    }

    void writeSilenceFrames(size_t frames) {
        int16_t zeros[512] = {0};  // 256 stereo frames per chunk
        size_t samples = frames * mChannels;
        while (samples > 0) {
            const size_t n = std::min<size_t>(samples, 512);
            mRing.write(zeros, n);
            samples -= n;
        }
    }

    static constexpr int SYNC_RING_MS = 5000;
    static constexpr int64_t SYNC_LIMIT_NS = 130'000'000LL;   // further off than this: hold or skip at once
    static constexpr int64_t SLIP_DONE_NS = 2'000'000LL;
    static constexpr int64_t SLACK_NS = 10'000'000LL;         // ignore <10ms gaps (NTP shift, rounding)
    static constexpr int64_t MAX_SILENCE_GAP_NS = 120'000'000LL; // >120ms positive gap = pause/discontinuity, no silence backfill
    static constexpr int64_t MAX_GAP_NS = 750'000'000LL;      // <-750ms negative jump = clock resync, re-anchor
    static constexpr int TRIM_FLOOR_MS = 30;                  // min trim point even for tiny cushion
    static constexpr int HARD_CAP_FLOOR_MS = 500;             // min hard-trim floor for sudden bursts
    static constexpr int TRIM_XFADE_MS = 3;                   // ~3ms crossfade across trim boundary
    static constexpr size_t XFADE_MAX_FRAMES = 128;
    static constexpr int XFADE_MAX_CHANNELS = 2;
    static constexpr size_t XFADE_MAX_SAMPLES = XFADE_MAX_FRAMES * XFADE_MAX_CHANNELS;
    static constexpr int TRIM_THROTTLE_MS = 2000;             // min spacing between trims, and after underrun
    static constexpr int64_t TRIM_THROTTLE_NS = (int64_t)TRIM_THROTTLE_MS * 1'000'000LL;
    static constexpr int TRIM_SUSTAIN_MS = 2000;              // backlog must exceed cap this long before trim
    static constexpr int64_t TRIM_SUSTAIN_NS = (int64_t)TRIM_SUSTAIN_MS * 1'000'000LL;

    const int mSampleRate;
    const int mChannels;
    DelayTracker mTracker;               // owns cushion policy; read live each read()
    SpscRing mRing;
    SyncSchedule mSchedule;
    std::atomic<bool> mSynchronized{false};
    std::atomic<uint32_t> mSyncSkips{0};
    std::atomic<uint32_t> mSyncHolds{0};
    bool mHolding = true;                // consumer-only: silent until the next sample is due
    bool mSlipping = false;              // consumer-only
    int mFadeFrames = 0;                 // consumer-only
    std::atomic<uint64_t> mFlushThrough{0};
    uint64_t mAppliedFlush = 0; // consumer-only
    TimelineMetrics mMetrics;
    bool mPriming = true;                // stream start: buffer output to build cushion
    uint32_t mPrimeSilenceFrames = 0;    // consumer-only: silence frames output while priming with partial data
    int64_t mLastTrimBlockNs = 0;        // consumer-only: last trim/underrun time (trim throttle)
    int64_t mAboveCapSinceNs = 0;        // consumer-only: when backlog first exceeded cap (0 = under)
    std::atomic<bool> mUnderran{false};  // consumer->producer: underrun happened

    int64_t mExpectedPtsNs = 0;          // presentation time expected at write head
};

#endif  // TIMELINE_BUFFER_H
