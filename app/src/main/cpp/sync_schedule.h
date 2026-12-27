#ifndef SYNC_SCHEDULE_H
#define SYNC_SCHEDULE_H

#include <atomic>
#include <cstddef>
#include <cstdint>

#include "audio_time.h"

/*
 * When each buffered sample is due, for music that plays at the time the sender asked for.
 *
 * The sender stamps every packet with a presentation time, about 1.75 s ahead on iOS. A segment is
 * a run of samples that play back to back; its base is the (monotonic) due time of sample zero, so
 * due(sample) = base + timeOf(sample). A jump in the sender's timeline starts a new segment and
 * leaves the samples already queued on their old schedule.
 *
 * place()/restart() are producer-only, advance() is consumer-only.
 */
class SyncSchedule {
public:
    struct Segment {
        std::atomic<uint64_t> start{0};  // first sample, in ring position
        std::atomic<int64_t> base{0};
    };

    SyncSchedule(int sampleRate, int channels) : mSampleRate(sampleRate), mChannels(channels) {}

    int64_t timeOf(uint64_t sample) const {
        const uint64_t frame = sample / mChannels;
        return (int64_t)(frame / mSampleRate) * NS_PER_SEC
                + (int64_t)(frame % mSampleRate) * NS_PER_SEC / mSampleRate;
    }

    // the queue was discarded: the next packet starts a new schedule
    void restart() { mStarted = false; }

    // producer: a packet is about to be written at `sample`; its stamp is `leadNs` from now
    void place(uint64_t sample, int64_t nowNs, bool stamped, int64_t leadNs) {
        const int64_t at = nowNs - timeOf(sample);
        const int64_t held = mBase - at;  // lead this packet gets from the current schedule
        if (!mStarted || held < MIN_HELD_NS || held > MAX_LEAD_NS) {
            // The first stamps of a session can be far off until both clocks are matched, so start
            // from the lead this sender settled on earlier, or from the usual one.
            begin(sample, at + (mSettledLeadNs ? mSettledLeadNs : NOMINAL_LEAD_NS));
            mStarted = true;
            mProvisional = true;
            mCandidateSinceNs = 0;
        }
        // Too short to be a music buffer, or absurdly long: the clocks are not matched yet.
        if (!stamped || leadNs < MIN_LEAD_NS || leadNs > MAX_LEAD_NS) {
            mCandidateSinceNs = 0;
            return;
        }
        const int64_t base = at + leadNs;
        const int64_t diff = base - mBase;
        if (diff <= JUMP_NS && diff >= -JUMP_NS) {
            mBase += diff / SMOOTHING;
            mSegments[(mCount.load(std::memory_order_relaxed) - 1) % SEGMENTS]
                .base.store(mBase, std::memory_order_relaxed);
            mSettledLeadNs = leadNs;
            mProvisional = false;
            mCandidateSinceNs = 0;
        } else if (!mProvisional) {
            begin(sample, base);
        } else if (mCandidateSinceNs == 0 || base - mCandidate > STEADY_NS || mCandidate - base > STEADY_NS) {
            mCandidate = base;
            mCandidateSinceNs = nowNs;
        } else if (nowNs - mCandidateSinceNs >= SETTLE_NS) {
            begin(sample, base);  // this sender really uses another lead
            mSettledLeadNs = leadNs;
            mProvisional = false;
        }
    }

    // consumer: move to the segment holding `sample`. Returns false before the first one.
    // `changed` reports a new segment, `end` is where the following one starts.
    bool advance(uint64_t sample, int64_t &base, uint64_t &end, bool &changed) {
        const uint32_t count = mCount.load(std::memory_order_acquire);
        while (mCurrent + 1 < count && mSegments[(mCurrent + 1) % SEGMENTS].start.load(std::memory_order_relaxed) <= sample) {
            ++mCurrent;
            mSeen.store(mCurrent, std::memory_order_release);
        }
        if (count == 0) return false;
        changed = mCurrent != mReported;
        mReported = mCurrent;
        base = mSegments[mCurrent % SEGMENTS].base.load(std::memory_order_relaxed);
        end = mCurrent + 1 < count
                ? mSegments[(mCurrent + 1) % SEGMENTS].start.load(std::memory_order_relaxed) : UINT64_MAX;
        return true;
    }

    int64_t settledLeadNs() const { return mSettledLeadNs; }        // producer thread
    uint32_t segments() const { return mCount.load(std::memory_order_relaxed); }

private:
    void begin(uint64_t sample, int64_t base) {
        mBase = base;
        const uint32_t count = mCount.load(std::memory_order_relaxed);
        // Consumer is stopped or far behind: replace the newest entry rather than one it may read.
        const bool full = count - mSeen.load(std::memory_order_acquire) >= SEGMENTS - 1;
        Segment &s = mSegments[(full ? count - 1 : count) % SEGMENTS];
        if (!full) s.start.store(sample, std::memory_order_relaxed);
        s.base.store(base, std::memory_order_relaxed);
        if (!full) mCount.store(count + 1, std::memory_order_release);
    }

    static constexpr uint32_t SEGMENTS = 32;
    static constexpr int64_t MS = 1'000'000LL;
    static constexpr int64_t NOMINAL_LEAD_NS = 1750 * MS;  // what iOS uses for buffered music
    static constexpr int64_t MIN_LEAD_NS = 500 * MS;
    static constexpr int64_t MAX_LEAD_NS = 3000 * MS;
    static constexpr int64_t MIN_HELD_NS = 200 * MS;
    static constexpr int64_t JUMP_NS = 120 * MS;           // larger = the sender moved its timeline
    static constexpr int64_t STEADY_NS = 50 * MS;
    static constexpr int64_t SETTLE_NS = 3000 * MS;
    static constexpr int SMOOTHING = 64;

    const int mSampleRate;
    const int mChannels;
    Segment mSegments[SEGMENTS];
    std::atomic<uint32_t> mCount{0};
    std::atomic<uint32_t> mSeen{0};
    uint32_t mCurrent = 0;             // consumer-only
    uint32_t mReported = UINT32_MAX;   // consumer-only
    int64_t mBase = 0;                 // producer-only from here on
    int64_t mSettledLeadNs = 0;
    int64_t mCandidate = 0;
    int64_t mCandidateSinceNs = 0;
    bool mStarted = false;
    bool mProvisional = true;
};

#endif  // SYNC_SCHEDULE_H
