#ifndef LITECAST_PLAYBACK_WAIT_H
#define LITECAST_PLAYBACK_WAIT_H

#include <errno.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <time.h>

/* The caller holds playback_info_lock for all operations, including publication of
 * the associated snapshot. A terminal update wins even before the waiter starts. */
typedef struct {
    pthread_cond_t changed;
    uint64_t id;
    bool ready, ended, stopping;
} playback_wait_t;

static inline void playback_wait_init(playback_wait_t *w) {
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&w->changed, &attr);
    pthread_condattr_destroy(&attr);
    w->id = 0;
    w->ready = w->ended = w->stopping = false;
}

static inline void playback_begin(playback_wait_t *w, uint64_t id) {
    w->id = id;
    w->ready = w->ended = false;
    pthread_cond_broadcast(&w->changed);
}

static inline bool playback_current(const playback_wait_t *w, uint64_t id) {
    return id && w->id == id && !w->ended && !w->stopping;
}

static inline bool playback_publish(playback_wait_t *w, uint64_t id, bool ready, bool ended) {
    if (!playback_current(w, id)) return false;
    if (ended || (ready && !w->ready)) {
        w->ended = ended;
        w->ready = ready && !ended;
        pthread_cond_broadcast(&w->changed);
    }
    return true;
}

static inline int64_t playback_now_ns(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (int64_t)now.tv_sec * 1000000000 + now.tv_nsec;
}

/* /play runs on the sole httpd worker. Check for pending controls at most
 * every 100 ms, keeping the final absolute deadline at clock precision. */
static inline const char *playback_wait_until(playback_wait_t *w, pthread_mutex_t *lock,
                                               uint64_t id, int64_t deadline_ns,
                                               bool (*has_input)(void *), void *server) {
    for (;;) {
        if (w->stopping) return "shutdown";
        if (w->id != id) return "replaced";
        if (!id || w->ended) return "ended";
        if (w->ready) return "ready";
        int64_t now = playback_now_ns();
        if (now >= deadline_ns) return "timeout";
        if (has_input(server)) return "control_pending";
        int64_t wake = now + 100000000;
        if (wake > deadline_ns) wake = deadline_ns;
        struct timespec ts = { (time_t)(wake / 1000000000), (long)(wake % 1000000000) };
        int rc = pthread_cond_timedwait(&w->changed, lock, &ts);
        if (rc != 0 && rc != EINTR && rc != ETIMEDOUT) return "error";
    }
}
#endif
