#include <assert.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "crypto.h"
#include "logger.h"
#include "raop_buffer.h"
#include "utils.h"

/* Minimal stubs so raop_buffer.c can be tested standalone under ASan/UBSan without OpenSSL. */
struct aes_ctx_s {
    int dummy;
};

aes_ctx_t *aes_cbc_init(const uint8_t *key, const uint8_t *iv, aes_direction_t direction) {
    (void)key;
    (void)iv;
    (void)direction;
    return calloc(1, sizeof(aes_ctx_t));
}

void aes_cbc_reset(aes_ctx_t *ctx) { (void)ctx; }

void aes_cbc_decrypt(aes_ctx_t *ctx, const uint8_t *in, uint8_t *out, int len) {
    (void)ctx;
    if (len > 0) memcpy(out, in, (size_t)len);
}

void aes_cbc_destroy(aes_ctx_t *ctx) { free(ctx); }

void logger_log(logger_t *logger, int level, const char *fmt, ...) {
    (void)logger;
    (void)level;
    (void)fmt;
}

char *utils_data_to_string(const unsigned char *data, int datalen, int charsperline) {
    (void)data;
    (void)datalen;
    (void)charsperline;
    return calloc(1, 1);
}

typedef struct {
    int calls;
    unsigned short last_seq;
    unsigned short last_count;
} resend_spy_t;

static int spy_resend_cb(void *opaque, unsigned short seqno, unsigned short count) {
    resend_spy_t *spy = (resend_spy_t *)opaque;
    spy->calls++;
    spy->last_seq = seqno;
    spy->last_count = count;
    return 0;
}

static void make_header(unsigned char *pkt, unsigned short seqnum, uint32_t ts) {
    memset(pkt, 0, 12);
    pkt[0] = 0x80;
    pkt[1] = 0x60;
    pkt[2] = (unsigned char)(seqnum >> 8);
    pkt[3] = (unsigned char)(seqnum & 0xff);
    pkt[4] = (unsigned char)((ts >> 24) & 0xff);
    pkt[5] = (unsigned char)((ts >> 16) & 0xff);
    pkt[6] = (unsigned char)((ts >> 8) & 0xff);
    pkt[7] = (unsigned char)(ts & 0xff);
}

static int enqueue_audio(raop_buffer_t *buf, unsigned short seqnum, uint32_t ts, unsigned char tag) {
    _Alignas(4) unsigned char pkt[28];
    make_header(pkt, seqnum, ts);
    memset(pkt + 12, tag, 16);
    return raop_buffer_enqueue(buf, pkt, sizeof(pkt), 1);
}

static int enqueue_no_data_marker(raop_buffer_t *buf, unsigned short seqnum, uint32_t ts) {
    _Alignas(4) unsigned char pkt[16];
    static const unsigned char marker[4] = {0x00, 0x68, 0x34, 0x00};
    make_header(pkt, seqnum, ts);
    memcpy(pkt + 12, marker, 4);
    return raop_buffer_enqueue(buf, pkt, sizeof(pkt), 1);
}

static int enqueue_empty12(raop_buffer_t *buf, unsigned short seqnum, uint32_t ts) {
    _Alignas(4) unsigned char pkt[12];
    make_header(pkt, seqnum, ts);
    return raop_buffer_enqueue(buf, pkt, sizeof(pkt), 1);
}

static void test_initial_and_midstream_no_data_markers(void) {
    unsigned char key[16] = {0}, iv[16] = {0};
    raop_buffer_t *buf = raop_buffer_init(NULL, key, iv);
    assert(buf != NULL);
    raop_buffer_set_max_resend_wait(buf, 16);

    resend_spy_t spy = {0};
    unsigned int len = 0;
    uint32_t ts = 0;
    unsigned short seq = 0;

    /* Initial empty packets before any real audio must be ignored. */
    assert(enqueue_no_data_marker(buf, 100, 1000) == 0);
    assert(enqueue_empty12(buf, 101, 1480) == 0);
    assert(raop_buffer_dequeue(buf, &len, &ts, &seq, 0) == NULL);
    raop_buffer_handle_resends(buf, spy_resend_cb, &spy);
    assert(spy.calls == 0);

    /* First real packet initializes stream. */
    assert(enqueue_audio(buf, 102, 1960, 0x11) == 1);
    unsigned char *out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 102 && len == 16 && out[0] == 0x11);
    free(out);

    /* Mid-stream episode-switch empty packets followed by next episode audio. */
    assert(enqueue_no_data_marker(buf, 103, 2440) == 1);
    assert(enqueue_no_data_marker(buf, 104, 2920) == 1);
    assert(enqueue_empty12(buf, 105, 3400) == 1);
    assert(enqueue_audio(buf, 106, 3880, 0x22) == 1);

    /* Single dequeue call must consume empty slots 103..105 internally and return 106. */
    out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 106 && len == 16 && out[0] == 0x22);
    free(out);
    assert(raop_buffer_dequeue(buf, &len, &ts, &seq, 0) == NULL);

    /* Empty slots must never trigger resend requests. */
    raop_buffer_handle_resends(buf, spy_resend_cb, &spy);
    assert(spy.calls == 0);

    raop_buffer_destroy(buf);
}

static void test_empty_slot_safety_boundaries(void) {
    unsigned char key[16] = {0}, iv[16] = {0};
    raop_buffer_t *buf = raop_buffer_init(NULL, key, iv);
    assert(buf != NULL);
    raop_buffer_set_max_resend_wait(buf, 16);

    resend_spy_t spy = {0};
    unsigned int len = 0;
    uint32_t ts = 0;
    unsigned short seq = 0;

    /* Valid packet 110 must never be overwritten by a duplicate empty packet. */
    assert(enqueue_audio(buf, 110, 1000, 0xAA) == 1);
    assert(enqueue_no_data_marker(buf, 110, 1000) == 0);
    assert(enqueue_empty12(buf, 110, 1000) == 0);
    unsigned char *out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 110 && len == 16 && out[0] == 0xAA);
    free(out);

    /* Stale out-of-order empty packet (seq < first_seqnum) must be ignored cleanly. */
    assert(enqueue_no_data_marker(buf, 105, 500) == 0);
    assert(enqueue_empty12(buf, 109, 900) == 0);

    /* Out-of-order gap: 112 arrives before 111; resent 111 arrives as no_data_marker. */
    assert(enqueue_audio(buf, 112, 1960, 0xBB) == 1);
    assert(raop_buffer_dequeue(buf, &len, &ts, &seq, 0) == NULL);
    raop_buffer_handle_resends(buf, spy_resend_cb, &spy);
    assert(spy.calls == 1 && spy.last_seq == 111 && spy.last_count == 1);

    /* Resent empty marker fills 111 -> no more resends, and dequeue immediately returns 112. */
    assert(enqueue_no_data_marker(buf, 111, 1480) == 1);
    assert(enqueue_no_data_marker(buf, 111, 1480) == 0); /* duplicate empty ignored */
    spy.calls = 0;
    raop_buffer_handle_resends(buf, spy_resend_cb, &spy);
    assert(spy.calls == 0);

    out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 112 && len == 16 && out[0] == 0xBB);
    free(out);

    raop_buffer_destroy(buf);
}

static void test_bounded_resend_wait_mirroring_vs_audio(void) {
    unsigned char key[16] = {0}, iv[16] = {0};
    unsigned int len = 0;
    uint32_t ts = 0;
    unsigned short seq = 0;

    /* Mirroring (AAC-ELD, ct=8): max_resend_wait = 16. */
    raop_buffer_t *mirror = raop_buffer_init(NULL, key, iv);
    raop_buffer_set_max_resend_wait(mirror, 16);
    assert(enqueue_audio(mirror, 200, 1000, 0x01) == 1);
    unsigned char *out = raop_buffer_dequeue(mirror, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 200);
    free(out);

    /* Drop seq 201 permanently; enqueue 202..215 (entry_count = 15 < 16) -> still waiting. */
    for (unsigned short s = 202; s <= 215; ++s) {
        assert(enqueue_audio(mirror, s, 1000 + (uint32_t)(s - 200) * 480, (unsigned char)(s & 0xff)) == 1);
        assert(raop_buffer_dequeue(mirror, &len, &ts, &seq, 0) == NULL);
    }
    /* Enqueue 216 (entry_count = 16) -> skips 201 and immediately returns 202..216. */
    assert(enqueue_audio(mirror, 216, 1000 + 16 * 480, 0xD8) == 1);
    unsigned short expected = 202;
    while ((out = raop_buffer_dequeue(mirror, &len, &ts, &seq, 0)) != NULL) {
        assert(seq == expected++);
        free(out);
    }
    assert(expected == 217);
    raop_buffer_destroy(mirror);

    /* Buffered audio (ALAC/AAC-LC): max_resend_wait = 64. */
    raop_buffer_t *music = raop_buffer_init(NULL, key, iv);
    raop_buffer_set_max_resend_wait(music, 64);
    assert(enqueue_audio(music, 300, 1000, 0x01) == 1);
    out = raop_buffer_dequeue(music, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 300);
    free(out);

    /* Drop 301; enqueue 302..363 (entry_count = 63 < 64) -> keeps waiting for weak-WiFi resend. */
    for (unsigned short s = 302; s <= 363; ++s) {
        assert(enqueue_audio(music, s, 1000 + (uint32_t)(s - 300) * 352, 0x55) == 1);
        assert(raop_buffer_dequeue(music, &len, &ts, &seq, 0) == NULL);
    }
    /* Enqueue 364 (entry_count = 64) -> skips 301 and drains 302..364. */
    assert(enqueue_audio(music, 364, 1000 + 64 * 352, 0x55) == 1);
    expected = 302;
    while ((out = raop_buffer_dequeue(music, &len, &ts, &seq, 0)) != NULL) {
        assert(seq == expected++);
        free(out);
    }
    assert(expected == 365);
    raop_buffer_destroy(music);
}

static void test_seqnum_wraparound_with_empty_markers(void) {
    unsigned char key[16] = {0}, iv[16] = {0};
    raop_buffer_t *buf = raop_buffer_init(NULL, key, iv);
    raop_buffer_set_max_resend_wait(buf, 16);

    resend_spy_t spy = {0};
    unsigned int len = 0;
    uint32_t ts = 0;
    unsigned short seq = 0;

    assert(enqueue_audio(buf, 65534, 100, 0x33) == 1);
    unsigned char *out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 65534);
    free(out);

    assert(enqueue_no_data_marker(buf, 65535, 580) == 1);
    assert(enqueue_empty12(buf, 0, 1060) == 1);
    assert(enqueue_audio(buf, 1, 1540, 0x44) == 1);

    out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 1 && out[0] == 0x44);
    free(out);
    raop_buffer_handle_resends(buf, spy_resend_cb, &spy);
    assert(spy.calls == 0);

    raop_buffer_destroy(buf);
}

static void test_empty_slot_reused_after_256_packets(void) {
    unsigned char key[16] = {0}, iv[16] = {0};
    raop_buffer_t *buf = raop_buffer_init(NULL, key, iv);
    assert(buf != NULL);
    raop_buffer_set_max_resend_wait(buf, 16);

    unsigned int len = 0;
    uint32_t ts = 0;
    unsigned short seq = 0;

    /* Initialize at seq 10, then place an empty marker at seq 11 (slot 11 % 256). */
    assert(enqueue_audio(buf, 10, 1000, 0x10) == 1);
    unsigned char *out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 10);
    free(out);

    assert(enqueue_no_data_marker(buf, 11, 1480) == 1);
    assert(raop_buffer_dequeue(buf, &len, &ts, &seq, 0) == NULL);

    /* Advance 255 normal packets (seq 12..266) so seq 267 lands on the exact same slot (11 % 256). */
    for (unsigned short s = 12; s <= 266; ++s) {
        assert(enqueue_audio(buf, s, 1000 + (uint32_t)(s - 10) * 480, (unsigned char)(s & 0xff)) == 1);
        out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
        assert(out != NULL && seq == s && len == 16 && out[0] == (unsigned char)(s & 0xff));
        free(out);
    }

    /* Slot 11 (267 % 256) is now reused by a valid packet; must allocate, decrypt, and dequeue cleanly. */
    assert(enqueue_audio(buf, 267, 1000 + 257 * 480, 0x7E) == 1);
    out = raop_buffer_dequeue(buf, &len, &ts, &seq, 0);
    assert(out != NULL && seq == 267 && len == 16 && out[0] == 0x7E);
    free(out);

    raop_buffer_destroy(buf);
}

int main(void) {
    test_initial_and_midstream_no_data_markers();
    test_empty_slot_safety_boundaries();
    test_bounded_resend_wait_mirroring_vs_audio();
    test_seqnum_wraparound_with_empty_markers();
    test_empty_slot_reused_after_256_packets();
    printf("RAOP buffer empty-slot and resend-wait tests passed\n");
    return 0;
}
