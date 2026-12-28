#include "timeline_buffer.h"
#include <cassert>
#include <algorithm>
#include <iostream>
#include <vector>

int main() {
    TimelineBuffer timeline(1000, 1, 1, 95);
    int16_t oldAudio[100], newAudio[20], output[20];
    std::fill_n(oldAudio, 100, 111);
    std::fill_n(newAudio, 20, 222);
    timeline.write(oldAudio, 100, 1000000000LL);
    timeline.requestFlush();
    // New samples arrive before the consumer gets around to the flush.
    timeline.write(newAudio, 20, 5000000000LL);
    timeline.read(output, 20);
    for (auto sample : output) assert(sample == 222);

    // Repeated flushes preserve only samples after the newest boundary.
    timeline.write(oldAudio, 100, 6000000000LL);
    timeline.requestFlush();
    timeline.write(oldAudio, 100, 7000000000LL);
    timeline.requestFlush();
    timeline.write(newAudio, 20, 8000000000LL);
    timeline.read(output, 20);
    for (auto sample : output) assert(sample == 222);

    // Empty/partly consumed queues never rewind the read position.
    timeline.requestFlush();
    timeline.read(output, 20);
    for (auto sample : output) assert(sample == 0);
    timeline.write(newAudio, 20, 9000000000LL);
    timeline.read(output, 20);
    for (auto sample : output) assert(sample == 222);

    // No flush: ordinary continuous playback keeps the original ordering.
    timeline.write(oldAudio, 100, 9020000000LL);
    timeline.write(newAudio, 20, 9120000000LL);
    for (int i = 0; i < 5; ++i) {
        timeline.read(output, 20);
        for (auto sample : output) assert(sample == 111);
    }
    timeline.read(output, 20);
    for (auto sample : output) assert(sample == 222);

    // Regression: DelayTracker must clamp huge arrival-PTS deltas in 64-bit (no negative OOB write)
    // and underrun must reanchor DelayTracker so clock shifts don't poison mBaseNs.
    {
        TimelineBuffer adaptive(44100, 2, 0, 95);
        int16_t pcm[256] = {1};
        int16_t out[256] = {0};
        adaptive.write(pcm, 256, 1'000'000'000LL);
        // Trigger underrun
        adaptive.read(out, 128);
        adaptive.read(out, 128);
        // Huge clock jump (> 124 days, which previously wrapped int32 bin negative in observe())
        adaptive.write(pcm, 256, 1'795'000'000'000'000'000LL);
        // Direct DelayTracker check with > INT32_MAX * BUCKET_NS delta without reanchor
        DelayTracker tracker(44100, 2, 0, 95);
        tracker.observe(1'795'000'000'000'000'000LL, 1'000'000'000LL, 10'000'000LL);
        tracker.observe(1'000'000'000LL, 2'000'000'000LL, 10'000'000LL);
        assert(tracker.target() <= tracker.ceil());
    }

    // Regression: hardCap immediately trims extreme post-underrun burst backlog back to cushion
    // instead of waiting for 2s sustain + 2s post-underrun throttle (episode-switch A/V desync).
    {
        constexpr int SR = 44100, CH = 2;
        constexpr size_t FRAME_SAMPLES = 480 * CH;
        TimelineBuffer tb(SR, CH, 100, 95);  // softCap = 200ms, hardCap = max(400ms, 500ms) = 500ms
        std::vector<int16_t> out(FRAME_SAMPLES, 0);

        // Prime and force an underrun so mLastTrimBlockNs is set right now.
        std::vector<int16_t> seed(100 * SR / 1000 * CH, 1000);
        tb.write(seed.data(), seed.size(), 1'000'000'000LL);
        for (int i = 0; i < 12; ++i) tb.read(out.data(), 480);
        assert(tb.debugInfo().metrics.underruns >= 1);

        // Burst-write ~2400ms (2200ms stale 1000 + 200ms fresh 20000), mimicking a stalled RTP flush.
        std::vector<int16_t> stale(FRAME_SAMPLES, 1000);
        std::vector<int16_t> fresh(FRAME_SAMPLES, 20000);
        int64_t pts = 2'000'000'000LL;
        const int64_t pktNs = 480LL * NS_PER_SEC / SR;
        for (int i = 0; i < 200; ++i) {
            tb.write(stale.data(), stale.size(), pts);
            pts += pktNs;
        }
        for (int i = 0; i < 20; ++i) {
            tb.write(fresh.data(), fresh.size(), pts);
            pts += pktNs;
        }
        assert(tb.debugInfo().backlogMs > 2000);

        // First read after underrun must immediately snap backlog down to ~100ms cushion.
        tb.read(out.data(), 480);
        const auto dbg = tb.debugInfo();
        assert(dbg.metrics.trims == 1);
        assert(dbg.backlogMs <= 105);
        // Faded in smoothly from silence (mPriming was true) up to fresh audio 20000.
        assert(out[0] > 0 && out[0] < 20000);
        assert(out[(480 - 1) * CH] == 20000);
    }

    // Mild excess (softCap < avail <= hardCap) must still respect the 2s conservative gate.
    {
        constexpr int SR = 44100, CH = 2;
        TimelineBuffer tb(SR, CH, 100, 95);  // softCap = 200ms, hardCap = 500ms
        std::vector<int16_t> audio(300 * SR / 1000 * CH, 5000);
        std::vector<int16_t> out(480 * CH, 0);
        tb.write(audio.data(), audio.size(), 1'000'000'000LL);
        tb.read(out.data(), 480);
        assert(tb.debugInfo().metrics.trims == 0);
        assert(tb.debugInfo().backlogMs >= 280);
    }

    // Active (!mPriming) hardCap trim crossfades smoothly from old tail to fresh head.
    {
        constexpr int SR = 44100, CH = 2;
        TimelineBuffer tb(SR, CH, 100, 95);  // hardCap = 500ms
        std::vector<int16_t> oldPcm(120 * SR / 1000 * CH, 10000);
        std::vector<int16_t> out(480 * CH, 0);
        tb.write(oldPcm.data(), oldPcm.size(), 1'000'000'000LL);
        tb.read(out.data(), 480);  // exits mPriming
        assert(out[0] == 10000);

        // Push 500ms of old 10000 + 120ms of new -10000 -> exceeds 500ms hardCap.
        std::vector<int16_t> moreOld(500 * SR / 1000 * CH, 10000);
        std::vector<int16_t> fresh(120 * SR / 1000 * CH, -10000);
        tb.write(moreOld.data(), moreOld.size(), 1'120'000'000LL);
        tb.write(fresh.data(), fresh.size(), 1'620'000'000LL);
        tb.read(out.data(), 480);
        assert(tb.debugInfo().metrics.trims == 1);
        assert(tb.debugInfo().backlogMs <= 105);
        // Crossfade starts near +10000 and ends at -10000.
        assert(out[0] > 0 && out[0] < 10000);
        assert(out[(480 - 1) * CH] == -10000);
    }

    // Regression: long positive PTS gap (>120ms, e.g. episode-switch no_data_marker pause)
    // must re-anchor without backfilling hundreds of ms of silence into mRing.
    {
        constexpr int SR = 44100, CH = 2;
        TimelineBuffer tb(SR, CH, 100, 95);  // softCap = 200ms
        std::vector<int16_t> chunk(50 * SR / 1000 * CH, 1234);
        tb.write(chunk.data(), chunk.size(), 1'000'000'000LL);
        // 600ms positive gap without underrun (ring still holds 50ms)
        tb.write(chunk.data(), chunk.size(), 1'650'000'000LL);
        const auto dbg = tb.debugInfo();
        assert(dbg.metrics.silences == 0);
        assert(dbg.backlogMs >= 98 && dbg.backlogMs <= 102);

        // Small jitter gap (40ms <= 120ms) with non-empty ring still pads exact silence.
        tb.write(chunk.data(), chunk.size(), 1'740'000'000LL);
        const auto dbg2 = tb.debugInfo();
        assert(dbg2.metrics.silences == 1);
        assert(dbg2.backlogMs >= 188 && dbg2.backlogMs <= 192);  // 100 + 40 + 50

        // Small gap when backlog is already near softCap (200ms) is clamped to softCap.
        std::vector<int16_t> small(10 * SR / 1000 * CH, 1234);
        tb.write(small.data(), small.size(), 1'870'000'000LL);  // +80ms gap, only ~10ms headroom to 200ms
        const auto dbg3 = tb.debugInfo();
        assert(dbg3.backlogMs <= 212);  // ~200ms after clamped silence + 10ms new audio
    }

    // Empty ring + small gap (no underrun flag, e.g. priming/exact drain) must not backfill silence.
    {
        constexpr int SR = 44100, CH = 2;
        TimelineBuffer tb(SR, CH, 100, 95);
        std::vector<int16_t> chunk(100 * SR / 1000 * CH, 777);
        std::vector<int16_t> out(100 * SR / 1000 * CH, 0);
        tb.write(chunk.data(), chunk.size(), 1'000'000'000LL);
        tb.read(out.data(), 100 * SR / 1000);  // drains ring cleanly to 0 without underrun
        assert(tb.debugInfo().backlogMs == 0);
        assert(tb.debugInfo().metrics.underruns == 0);

        tb.write(chunk.data(), chunk.size(), 1'160'000'000LL);  // +60ms gap while ring is empty
        const auto dbg = tb.debugInfo();
        assert(dbg.metrics.silences == 0);
        assert(dbg.backlogMs >= 98 && dbg.backlogMs <= 102);
    }

    // Music cushion: the minimum holds output until 300ms is queued, survives a flush and tuning,
    // rides out a 250ms delivery stall, and leaves a user-fixed cushion alone.
    {
        constexpr int SR = 44100, CH = 2, PACKET = 441;  // 10ms
        TimelineBuffer tb(SR, CH, 0, 95);
        tb.requestFlush();
        tb.setMinimumCushionMs(300);
        std::vector<int16_t> pcm(PACKET * CH, 999), out(PACKET * CH);
        int64_t pts = 1'000'000'000LL;
        auto send = [&] { tb.write(pcm.data(), pcm.size(), pts); pts += 10'000'000LL; };
        for (int i = 0; i < 29; ++i) send();
        tb.read(out.data(), PACKET);
        assert(out[0] == 0);
        send();
        for (int i = 0; i < 25; ++i) {  // nothing arrives for 250ms
            tb.read(out.data(), PACKET);
            assert(out[0] == 999);
        }
        assert(tb.debugInfo().metrics.underruns == 0);
        tb.requestFlush();
        assert(tb.debugInfo().tunedCushionMs == 300);
        tb.setMinimumCushionMs(0);
        assert(tb.debugInfo().tunedCushionMs == 0);

        TimelineBuffer fixed(SR, CH, 100, 95);
        fixed.setMinimumCushionMs(300);
        assert(fixed.debugInfo().tunedCushionMs == 100);
    }

    std::cout << "Timeline flush/hardCap/silence/music cushion tests passed\n";
}
