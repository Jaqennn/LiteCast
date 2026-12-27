// Runs the real buffer against a fake clock.
#include <cstdint>
static int64_t gMono = 1'000'000'000'000LL;
static constexpr int64_t WALL = 1'700'000'000'000'000'000LL;
#define monoNs realMonoNs
#define wallNs realWallNs
#include "audio_time.h"
#undef monoNs
#undef wallNs
static int64_t monoNs() { return gMono; }
static int64_t wallNs() { return gMono + WALL; }
#include "timeline_buffer.h"

#undef NDEBUG
#include <cassert>
#include <cmath>
#include <functional>
#include <iostream>
#include <vector>

static constexpr int SR = 44100, CH = 2, PACKET = 352, CALLBACK = 192;

// Every packet carries its own number as its sample value, so the output shows what is heard when.
struct Rig {
    TimelineBuffer buffer{SR, CH, 0, 95};
    int64_t start = gMono;
    int64_t output = 0;             // frames played
    int sent = 0;
    std::vector<double> heardAt = std::vector<double>(30000, -1);
    double now() const { return (gMono - start) / 1e9; }

    Rig() { buffer.requestFlush(); buffer.setSynchronized(true); }

    void send(double lead) {        // lead < -90: no stamp
        std::vector<int16_t> pcm(PACKET * CH, (int16_t)(sent + 1));
        buffer.write(pcm.data(), pcm.size(), lead < -90 ? 0 : gMono + WALL + (int64_t)(lead * 1e9));
        ++sent;
    }
    void play() {
        int16_t out[CALLBACK * CH];
        buffer.read(out, CALLBACK);
        for (int f = 0; f < CALLBACK; ++f) {
            const int v = out[f * CH + 1];
            assert(out[f * CH] == v);
            // a fade-in changes value on every frame; only a steady value is a packet number
            const bool steady = f + 1 < CALLBACK ? out[(f + 1) * CH] == v : out[(f - 1) * CH] == v;
            if (steady && v > 0 && heardAt[v - 1] < 0) heardAt[v - 1] = now() + (double)f / SR;
        }
        output += CALLBACK;
        gMono = start + output * NS_PER_SEC / SR;
    }
};
static double due(int packet) { return (double)packet * PACKET / SR; }
static bool near(double a, double b, double tolerance = .02) { return std::fabs(a - b) <= tolerance; }

// Steady sender. `lead(t)` is what the stamps claim at time t.
static void run(Rig &rig, double until, const std::function<double(double)> &lead,
                const std::function<double(double)> &sendable = [](double t) { return t; }) {
    while (rig.now() < until) {
        while (due(rig.sent) <= sendable(rig.now()))
            rig.send(lead(rig.now()) < -90 ? -99 : lead(rig.now()) + due(rig.sent) - rig.now());
        rig.play();
    }
}

int main() {
    {   // plays when the stamp says, for whatever lead a sender uses
        for (double lead : {1.2, 1.765, 2.0}) {
            Rig rig;
            run(rig, 12, [&](double) { return lead; });
            for (int p = 700; p < 1200; ++p) assert(near(rig.heardAt[p], due(p) + lead, .012));
            assert(rig.buffer.debugInfo().metrics.underruns == 0);
        }
    }
    {   // unmatched clocks at first (seen on a Fire TV: -0.04 s for 5 s, then 1.764): no gap, no skip
        Rig rig;
        run(rig, 14, [](double t) { return t < 6 ? -.041 : 1.764; });
        for (int p = 20; p < 1400; ++p) {
            assert(rig.heardAt[p] >= 0);
            assert(near(rig.heardAt[p] - rig.heardAt[p - 1], due(1), .002));
        }
        assert(near(rig.heardAt[1300], due(1300) + 1.764, .012));
        assert(rig.buffer.syncDebug().skips == 0 && rig.buffer.syncDebug().holds == 0);
    }
    {   // stamps never arrive: still plays
        Rig rig;
        run(rig, 6, [](double) { return -99.; });
        assert(near(rig.heardAt[300], due(300) + 1.75));
    }
    {   // a one second network stall followed by a burst is inaudible
        Rig rig;
        run(rig, 10, [](double) { return 1.765; }, [](double t) { return t > 5 && t < 6 ? 5. : t; });
        for (int p = 100; p < 1000; ++p) assert(near(rig.heardAt[p], due(p) + 1.765));
        assert(rig.buffer.debugInfo().metrics.underruns == 0 && rig.buffer.syncDebug().skips == 0);
    }
    {   // sender moves its timeline by a second: queued audio finishes on time, the rest waits
        Rig rig;
        run(rig, 5, [](double) { return 1.765; });
        const int cut = rig.sent;
        run(rig, 12, [](double) { return 2.765; });
        assert(near(rig.heardAt[cut - 5], due(cut - 5) + 1.765));
        assert(near(rig.heardAt[cut + 50], due(cut + 50) + 2.765));
        for (int p = cut; p < cut + 400; ++p) assert(rig.heardAt[p] >= 0);
    }
    {   // flush silences at once and the next audio is on time, using the lead already learned
        Rig rig;
        run(rig, 5, [](double) { return 1.9; });
        const int cut = rig.sent;
        rig.buffer.requestFlush();
        run(rig, 10, [](double) { return 1.9; });
        for (int p = cut - 100; p < cut; ++p) assert(rig.heardAt[p] < 0);
        assert(near(rig.heardAt[cut + 2], due(cut + 2) + 1.9));
    }
    {   // lost packets leave a hole instead of shifting what follows
        Rig rig;
        run(rig, 5, [](double) { return 1.765; });
        rig.sent += 5;
        run(rig, 10, [](double) { return 1.765; });
        assert(near(rig.heardAt[1000], due(1000) + 1.765, .012));
        assert(rig.buffer.debugInfo().metrics.silences == 1);
    }
    {   // sender clock 100 ppm fast for 10 minutes: follows without an audible correction
        Rig rig;
        int64_t frames = 0;
        const int64_t ns = NS_PER_SEC;
        while (rig.now() < 600) {
            while (frames * ns / SR <= (int64_t)(rig.now() * 1.0001 * 1e9)) {
                std::vector<int16_t> pcm(PACKET * CH, 1);
                rig.buffer.write(pcm.data(), pcm.size(), rig.start + WALL + (int64_t)(frames / 44100. / 1.0001 * 1e9) + 1'765'000'000LL);
                frames += PACKET;
            }
            rig.play();
        }
        const auto d = rig.buffer.debugInfo();
        assert(d.metrics.underruns == 0 && rig.buffer.syncDebug().skips == 0 && rig.buffer.syncDebug().holds == 0);
        assert(d.backlogMs > 1700 && d.backlogMs < 1830);
    }
    std::cout << "Timeline sync tests passed\n";
}
