/* Exercise the actual patched UxPlay handlers and TCP worker on the host. */
#include <semaphore.h>
#include "raop.c"
#include "httpd.c"
#undef SECOND_IN_NSECS
#include "raop_rtp_mirror.c"

void litecast_trace(const char *stage) {}
void raop_rtp_stop(raop_rtp_t *rtp) { abort(); }

static int prepares, stops, held;
static uint64_t prepare(void *cls, bool hls) {
    return ++prepares;
}

static void direct_play(void *cls, const char *url, float position, uint64_t id) {
    assert(id == prepares && !strcmp(url, "https://localhost/test.mov"));
}
static void hold_response(void *cls, uint64_t id, bool (*has_input)(void *), void *owner) {
    assert(id == prepares && !has_input(owner));
    held++;
}
static void stop(void *cls) { stops++; }
static float remove_item(void *cls) { return 3.5f; }

/* Send binary plist requests through llhttp, with the same default HTTP
 * response as conn_request. Assert the final status on the wire. */
static void post(raop_conn_t *conn, const char *path, plist_t plist, int expected) {
    char wire[2048], *body = NULL, *data = NULL;
    uint32_t size = 0;
    plist_to_bin(plist, &body, &size);
    int n = snprintf(wire, sizeof(wire), "POST %s HTTP/1.1\r\nX-Apple-Session-ID: A\r\n"
                     "Content-Type: application/x-apple-binary-plist\r\nContent-Length: %u\r\n\r\n",
                     path, size);
    assert(n + size <= sizeof(wire));
    memcpy(wire + n, body, size);
    free(body);
    http_request_t *req = http_request_init();
    http_request_add_data(req, wire, n + size);
    assert(http_request_is_complete(req));
    http_response_t *res = http_response_create();
    http_response_init(res, "HTTP/1.1", 200, "OK");
    int len = 0;
    raop_handler_t handler = !strcmp(path, "/play") ? http_handler_play : http_handler_action;
    handler(conn, req, res, &data, &len);
    http_response_finish(res, data, len);
    const char *response = http_response_get_data(res, &len);
    n = snprintf(wire, sizeof(wire), "HTTP/1.1 %d ", expected);
    assert(len >= n && !memcmp(response, wire, n));
    http_response_destroy(res);
    http_request_destroy(req);
    free(data);
}

static void check_hls(raop_t *r, raop_conn_t *sender, http_connection_t *reverse) {
    const char *url = "https://localhost/master.m3u8";
    plist_t play = plist_new_dict(), remove = plist_new_dict();
    plist_t params = plist_new_dict(), item = plist_new_dict();
    plist_dict_set_item(play, "Content-Location", plist_new_string(url));
    plist_dict_set_item(remove, "type", plist_new_string("playlistRemove"));
    plist_dict_set_item(remove, "params", params);
    plist_dict_set_item(params, "item", item);
    plist_dict_set_item(item, "uuid", plist_new_string(url));

    /* No reverse channel, then a peer that has closed the reverse socket. */
    post(sender, "/play", play, 502);
    assert(prepares == 1 && stops == 1 && !r->video_play_conn && !r->initial_request);
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    raop_conn_t peer = {.raop = r, .client_session_id = "A"};
    *reverse = (http_connection_t){.connected = 1, .type = CONNECTION_TYPE_PTTH,
                                   .user_data = &peer, .socket_fd = pair[0]};
    close(pair[1]);
    post(sender, "/play", play, 502);
    assert(prepares == 2 && stops == 2 && r->current_video == -1);
    close(pair[0]);

    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    reverse->socket_fd = pair[0];
    post(sender, "/play", play, 200);
    assert(r->video_play_conn == sender && r->initial_request);
    raop_destroy_airplay_video(r, -1); /* SETUP 110 */
    assert(!r->video_play_conn && !r->initial_request && r->current_video == -1);
    post(sender, "/action", remove, 400);

    post(sender, "/play", play, 200);
    int id = r->current_video;
    post(sender, "/action", remove, 200);
    assert(!r->video_play_conn && !r->initial_request && r->current_video == -1);
    assert(r->airplay_video[id] && stops == 3); /* cache retained */
    post(sender, "/action", remove, 400);
    post(sender, "/play", play, 200);
    id = r->current_video;
    set_initial_fetch_complete(r->airplay_video[id]);
    r->initial_request = 0;
    post(sender, "/action", remove, 200);
    assert(stops == 4 && r->current_video == -1 && !r->video_play_conn);
    assert(get_resume_position_seconds(r->airplay_video[id]) == 3.5f);
    post(sender, "/action", remove, 400);
    raop_destroy_airplay_video(r, -1);
    r->current_video = id; /* stale slot must also fail without an assert */
    post(sender, "/action", remove, 400);
    raop_destroy_airplay_video(r, -1);
    close(pair[0]);
    close(pair[1]);
    reverse->connected = 0;
    plist_free(play);
    plist_free(remove);
}

/* Exercise each listener slot with loopback TCP, even on hosts without IPv6. */
static void check_listener(raop_conn_t *sender, int *slot) {
    unsigned short port = 0;
    *slot = netutils_init_socket(&port, 0, 0);
    assert(*slot >= 0 && listen(*slot, 1) == 0);
    assert(!play_control_pending(sender));
    int client = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_port = htons(port),
                               .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    assert(!connect(client, (struct sockaddr *)&addr, sizeof(addr)));
    assert(play_control_pending(sender));
    int accepted = accept(*slot, NULL, NULL);
    assert(accepted >= 0 && !play_control_pending(sender));
    close(accepted);
    close(client);
    close(*slot);
    *slot = -1;
}

static void check_control(raop_conn_t *sender, http_connection_t *channels) {
    int owner[2], other[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, owner));
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, other));
    raop_conn_t peer = {.client_session_id = "A"};
    channels[0] = (http_connection_t){.connected = 1, .type = CONNECTION_TYPE_AIRPLAY,
                                       .user_data = sender, .socket_fd = owner[0]};
    channels[1] = (http_connection_t){.connected = 1, .type = CONNECTION_TYPE_AIRPLAY,
                                       .user_data = &peer, .socket_fd = other[0]};
    const char poll[] = "GET /playback-info HTTP/1.1\r\n\r\n";
    const char halt[] = "POST /stop HTTP/1.1\r\n\r\n";
    char data[64];
    assert(send(other[1], poll, sizeof(poll), 0) == sizeof(poll));
    plist_t play = plist_new_dict();
    plist_dict_set_item(play, "Content-Location", plist_new_string("https://localhost/test.mov"));
    post(sender, "/play", play, 200);
    assert(held == 1);
    plist_free(play);
    /* A concurrent GET stays queued while the sole HTTP worker yields to
     * a new connection or an actual RTSP transition, but not feedback. */
    check_listener(sender, &sender->raop->httpd->server_fd4);
    check_listener(sender, &sender->raop->httpd->server_fd6);
    int rtsp[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, rtsp));
    channels[2] = (http_connection_t){.connected = 1, .type = CONNECTION_TYPE_RAOP, .socket_fd = rtsp[0]};
    const char *requests[] = {"POST /feedback RTSP/1.0\r\n\r\n", "SETUP rtsp://tv RTSP/1.0\r\n\r\n",
                              "TEARDOWN rtsp://tv RTSP/1.0\r\n\r\n"};
    for (int i = 0; i < 3; i++) {
        size_t len = strlen(requests[i]);
        assert(send(rtsp[1], requests[i], len, 0) == (ssize_t)len);
        assert(play_control_pending(sender) == (i != 0));
        assert(recv(rtsp[0], data, sizeof(data), 0) == (ssize_t)len && !memcmp(data, requests[i], len));
        assert(!play_control_pending(sender));
    }
    channels[2].connected = 0;
    close(rtsp[0]);
    close(rtsp[1]);
    assert(recv(other[0], data, sizeof(data), 0) == sizeof(poll));
    assert(send(other[1], halt, sizeof(halt), 0) == sizeof(halt));
    peer.client_session_id = "B";
    assert(!play_control_pending(sender));
    peer.client_session_id = "A";
    peer.play_id = sender->play_id - 1;
    assert(!play_control_pending(sender));
    peer.play_id = sender->play_id;
    assert(play_control_pending(sender));
    assert(recv(other[0], data, sizeof(data), 0) == sizeof(halt) && !strcmp(data, halt));
    close(other[1]);
    assert(!play_control_pending(sender));
    close(owner[1]);
    assert(play_control_pending(sender));
    close(owner[0]);
    close(other[0]);
    raop_destroy_airplay_video(sender->raop, -1);
}

/* Observe re-keying without requiring Android's OpenSSL build. */
static int rekeys;
static sem_t exited;
void mirror_buffer_init_aes(mirror_buffer_t *buf, const uint64_t *id) {
    assert(*id == 42);
    rekeys++;
}
void mirror_buffer_decrypt(mirror_buffer_t *buf, unsigned char *in, unsigned char *out, int len) {
    abort();
}
static uint64_t running(void *cls, bool active, uint64_t id) {
    if (!active) sem_post(&exited);
    return rekeys;
}

static void check_mirror(logger_t *logger) {
    raop_rtp_mirror_t m = {.logger = logger, .joined = 1};
    m.callbacks.mirror_video_running = running;
    MUTEX_CREATE(m.run_mutex);
    assert(!sem_init(&exited, 0, 0));
    unsigned short port = 0, duplicate = 0;
    raop_rtp_mirror_start(&m, &port, 0, 42);
    assert(port && rekeys == 1);
    raop_rtp_mirror_start(&m, &duplicate, 0, 42);
    assert(duplicate == port && rekeys == 1);

    /* Reset a real TCP connection, wait until running=0 but joined=0, then
     * request the same listener port. Rebinding requires closing the old fd. */
    int client = socket(AF_INET, SOCK_STREAM, 0);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_port = htons(port),
                               .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    struct linger reset = {1, 0};
    assert(!connect(client, (struct sockaddr *)&addr, sizeof(addr)));
    assert(!setsockopt(client, SOL_SOCKET, SO_LINGER, &reset, sizeof(reset)));
    close(client);
    struct timespec deadline = {.tv_sec = time(NULL) + 5};
    assert(!sem_timedwait(&exited, &deadline));
    assert(!m.running && !m.joined);
    raop_rtp_mirror_start(&m, &port, 0, 42);
    assert(port == duplicate && rekeys == 2);
    raop_rtp_mirror_stop(&m);
    assert(m.joined && m.mirror_data_sock == -1);
    /* No mirror_error callback registered. Binding a busy port must be safe. */
    int busy = netutils_init_socket(&port, 0, 0);
    assert(busy >= 0 && !listen(busy, 1));
    raop_rtp_mirror_start(&m, &port, 0, 42);
    assert(!port && m.joined && !m.running);
    close(busy);
    MUTEX_DESTROY(m.run_mutex);
    sem_destroy(&exited);
}

/* YouTube offers dubbed audio as "zh-Hant" etc.; codes can also be longer than their names. */
static void check_language(raop_t *r) {
    const char *head = "#EXTM3U\n", *tail = "#EXT-X-STREAM-INF:BANDWIDTH=1\nmlhls://localhost/v/1\n";
    const char *media = "#EXT-X-MEDIA:URI=\"mlhls://localhost/a/%d\",TYPE=AUDIO,GROUP-ID=\"g\",DEFAULT=%s,"
                        "NAME=\"%s\",LANGUAGE=\"%s\",YT-EXT-AUDIO-CONTENT-ID=\"x\"\n";
    const char *codes[] = {"zh-Hant", "zh-Hans", "es-419", "sr-Latn-RS-x-a-private-tag-longer-than-any-real-one-0123456789-abc"};
    for (int i = 0; i < 4; i++) {
        char english[256], other[256], all[1024], want[1024];
        snprintf(english, sizeof(english), media, 1, "NO", "English", "en");
        snprintf(other, sizeof(other), media, 2, "YES", "A", codes[i]);
        snprintf(all, sizeof(all), "%s%s%s%s", head, english, other, tail);
        snprintf(want, sizeof(want), "%s%s%s", head, other, tail);
        airplay_video_t *video = airplay_video_init(r, 7000, NULL);
        char *got = select_master_playlist_language(video, strdup(all));
        assert(!strcmp(got, want));
        assert(!strcmp(get_language_name(video), "A"));
        assert(!strncmp(get_language_code(video), codes[i], 35)); /* longest real tag */
        free(got);
        airplay_video_destroy(video);
    }
}

int main(void) {
    logger_t *logger = logger_init();
    logger_set_level(logger, -1);
    http_connection_t channels[3] = {0};
    httpd_t httpd = {.logger = logger, .max_connections = 3, .connections = channels,
                     .server_fd4 = -1, .server_fd6 = -1};
    raop_t r = {.logger = logger, .httpd = &httpd, .current_video = -1, .port = 7000};
    r.callbacks.on_video_prepare = prepare;
    r.callbacks.on_video_play = direct_play;
    r.callbacks.on_video_wait_ready = hold_response;
    r.callbacks.on_video_stop = stop;
    r.callbacks.on_video_playlist_remove = remove_item;
    raop_conn_t sender = {.raop = &r, .client_session_id = "A"};
    check_hls(&r, &sender, channels);
    check_control(&sender, channels);
    check_language(&r);
    check_mirror(logger);
    logger_destroy(logger);
    puts("AirPlay HTTP and mirror session regressions passed");
}
