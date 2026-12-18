/* cc -std=c11 -pthread -I. tests/playback_wait_test.c -o /tmp/playback-wait-test */
#define _POSIX_C_SOURCE 200809L
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "playback_wait.h"

static playback_wait_t state;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static bool has_input(void *server) {
    return server != NULL;
}

/* The waiter owns lock when the worker starts. The update therefore races
 * neither the initial state check nor the call to pthread_cond_timedwait. */
static void *finish(void *data) {
    pthread_mutex_lock(&lock);
    assert(playback_publish(&state, state.id, false, true));
    pthread_mutex_unlock(&lock);
    return data;
}

int main(void) {
    playback_wait_init(&state);
    pthread_mutex_lock(&lock);
    playback_begin(&state, 1);
    assert(playback_publish(&state, 1, false, true));
    assert(!playback_publish(&state, 1, true, false));  /* late timeline */
    assert(!strcmp("ended", playback_wait_until(&state, &lock, 1, 0, has_input, NULL)));

    playback_begin(&state, 2);
    assert(!playback_publish(&state, 1, false, true)); /* delayed teardown */
    assert(!playback_publish(&state, 1, true, false));
    assert(!strcmp("replaced", playback_wait_until(&state, &lock, 1, 0, has_input, NULL)));
    assert(!strcmp("control_pending", playback_wait_until(&state, &lock, 2, playback_now_ns() + 1000000000,
                                                            has_input, &state)));
    assert(playback_current(&state, 2)); /* pending control releases only the HTTP response */
    int64_t deadline = playback_now_ns() + 500000; /* sub-millisecond budget */
    assert(!strcmp("timeout", playback_wait_until(&state, &lock, 2, deadline, has_input, NULL)));
    assert(playback_now_ns() >= deadline);
    assert(playback_publish(&state, 2, true, false));
    assert(!strcmp("ready", playback_wait_until(&state, &lock, 2, 0, has_input, NULL)));

    playback_begin(&state, 3);
    pthread_t worker;
    assert(!pthread_create(&worker, NULL, finish, NULL));
    deadline = playback_now_ns() + 2000000000;
    assert(!strcmp("ended", playback_wait_until(&state, &lock, 3, deadline, has_input, NULL)));
    assert(playback_now_ns() < deadline);
    assert(!pthread_join(worker, NULL));

    state.stopping = true;
    playback_begin(&state, 4);
    assert(!playback_current(&state, 4)); /* shutdown cannot restart */
    assert(!strcmp("shutdown", playback_wait_until(&state, &lock, 4, 0, has_input, NULL)));
    pthread_mutex_unlock(&lock);
    pthread_cond_destroy(&state.changed);
    pthread_mutex_destroy(&lock);
    puts("AirPlay playback wait regression passed");
    return 0;
}
