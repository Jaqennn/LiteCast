// Music that plays on arrival: short delivery stalls must be inaudible. Runs against a fake clock.
#include <cstdint>
static int64_t gMono = 1'000'000'000'000LL;
#define monoNs realMonoNs
#include "audio_time.h"
#undef monoNs
static int64_t monoNs() { return gMono; }
#include "timeline_buffer.h"

#undef NDEBUG
#include <cassert>
#include <iostream>
#include <vector>

static constexpr int SR = 44100, CH = 2, PACKET = 352, CALLBACK = 192;

struct Rig {
    TimelineBuffer buffer{SR, CH, 0, 95};
    const int64_t start = gMono;
    int64_t played = 0, sent = 0;
    int silent = 0;                  // silent frames since the last reset
    explicit Rig(int cushionMs) { buffer.requestFlush(); buffer.setMinimumCushionMs(cushionMs); }
    double now() const { return (double)(gMono - start) / 1e9; }
    void run(double until, double stallFrom = 1e9, double stallTo = 1e9) {
        while (now() < until) {
            const bool stalled = now() >= stallFrom && now() < stallTo;
            while (!stalled && sent * PACKET <= (int64_t)(now() * SR)) {
                std::vector<int16_t> pcm(PACKET * CH, 1000);
                buffer.write(pcm.data(), pcm.size(), NS_PER_SEC + sent * PACKET * NS_PER_SEC / SR);
                ++sent;
            }
            int16_t out[CALLBACK * CH];
            buffer.read(out, CALLBACK);
            for (int f = 0; f < CALLBACK; ++f) silent += out[f * CH] == 0;
            played += CALLBACK;
            gMono = start + played * NS_PER_SEC / SR;
        }
    }
};

int main() {
    {   // a 250 ms stall and the burst after it: nothing silent, nothing cut
        Rig rig(300);
        rig.run(5);
        assert(rig.silent > SR * .28 && rig.silent < SR * .33);  // the start waits for the cushion
        rig.silent = 0;
        rig.run(15, 6, 6.25);
        const auto d = rig.buffer.debugInfo();
        assert(rig.silent == 0 && d.metrics.trims == 0 && d.metrics.drops == 0 && d.metrics.underruns == 0);
        assert(d.backlogMs > 270 && d.backlogMs < 330);
    }
    {   // the same stall is audible without the cushion
        Rig rig(0);
        rig.run(5);
        rig.silent = 0;
        rig.run(15, 6, 6.25);
        assert(rig.silent > 0 && rig.buffer.debugInfo().metrics.underruns > 0);
    }
    std::cout << "Timeline music tests passed\n";
}
