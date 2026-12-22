/* Exercise the actual patched UxPlay handlers and TCP worker on the host. */
#include <semaphore.h>
#include "native_trace.h"
#include "raop.c"
#include "httpd.c"
#undef SECOND_IN_NSECS
#include "raop_rtp_mirror.c"

void raop_rtp_stop(raop_rtp_t *rtp) { abort(); }

static int prepares, stops, held, plays;
static const char *expected_play_url = "https://localhost/test.mov";
static float last_play_pos = -1.0f;
static uint64_t prepare(void *cls, bool hls) {
    return ++prepares;
}

static void direct_play(void *cls, const char *url, float position, uint64_t id) {
    assert(id == prepares);
    if (expected_play_url) assert(!strcmp(url, expected_play_url));
    last_play_pos = position;
    plays++;
}
static void hold_response(void *cls, uint64_t id, bool (*has_input)(void *), void *owner) {
    assert(id == prepares && !has_input(owner));
    held++;
}
static void stop(void *cls) { stops++; }
static float remove_item(void *cls) { return 3.5f; }

/* Send binary plist requests through llhttp, with the same default HTTP
 * response as conn_request. Assert the final status on the wire. */
static void send_http(raop_conn_t *conn, const char *method, const char *path,
                      const char *content_type, const char *body, uint32_t size,
                      raop_handler_t handler, int expected, char *out_body, size_t out_cap) {
    char wire[8192], *data = NULL;
    int n = snprintf(wire, sizeof(wire), "%s %s HTTP/1.1\r\nX-Apple-Session-ID: A\r\n", method, path);
    if (content_type) {
        n += snprintf(wire + n, sizeof(wire) - n, "Content-Type: %s\r\n", content_type);
    }
    n += snprintf(wire + n, sizeof(wire) - n, "Content-Length: %u\r\n\r\n", size);
    assert(n + (int)size <= (int)sizeof(wire));
    if (size > 0 && body) memcpy(wire + n, body, size);
    http_request_t *req = http_request_init();
    http_request_add_data(req, wire, n + size);
    assert(http_request_is_complete(req));
    http_response_t *res = http_response_create();
    http_response_init(res, "HTTP/1.1", 200, "OK");
    int len = 0;
    handler(conn, req, res, &data, &len);
    http_response_finish(res, data, len);
    const char *response = http_response_get_data(res, &len);
    n = snprintf(wire, sizeof(wire), "HTTP/1.1 %d ", expected);
    assert(len >= n && !memcmp(response, wire, n));
    if (out_body && out_cap > 0) {
        size_t copy = (size_t)(len < (int)out_cap - 1 ? len : (int)out_cap - 1);
        memcpy(out_body, response, copy);
        out_body[copy] = '\0';
    }
    http_response_destroy(res);
    http_request_destroy(req);
    free(data);
}

static void post(raop_conn_t *conn, const char *path, plist_t plist, int expected) {
    char *body = NULL;
    uint32_t size = 0;
    plist_to_bin(plist, &body, &size);
    raop_handler_t handler = !strcmp(path, "/play") ? http_handler_play : http_handler_action;
    send_http(conn, "POST", path, "application/x-apple-binary-plist", body, size, handler, expected, NULL, 0);
    free(body);
}

static char trace_path[64];

static char *read_trace_file(void) {
    FILE *f = fopen(trace_path, "rb");
    assert(f);
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    char *buf = calloc((size_t)sz + 1, 1);
    assert(buf);
    size_t got = fread(buf, 1, (size_t)sz, f);
    assert((long)got == sz);
    fclose(f);
    return buf;
}

static int drain_reverse_requests(int fd, unsigned int *ids_out, int max_ids) {
    char buf[8192];
    int count = 0;
    for (;;) {
        ssize_t n = recv(fd, buf, sizeof(buf) - 1, MSG_DONTWAIT);
        if (n <= 0) break;
        buf[n] = '\0';
        const char *p = buf;
        while ((p = strstr(p, "POST /event")) != NULL) {
            if (count < max_ids) {
                const char *xml = strstr(p, "<?xml");
                if (!xml) xml = strstr(p, "bplist");
                ids_out[count] = 1;
                (void)xml;
            }
            count++;
            p += 11;
        }
    }
    return count;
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
    assert(r->video_session_id && !strcmp(r->video_session_id, "A"));
    assert(r->airplay_video[id] && stops == 2); /* cache & session retained */
    post(sender, "/action", remove, 400);
    post(sender, "/play", play, 200);
    id = r->current_video;
    set_initial_fetch_complete(r->airplay_video[id]);
    r->initial_request = 0;
    post(sender, "/action", remove, 200);
    assert(stops == 2 && r->current_video == -1 && !r->video_play_conn);
    assert(r->video_session_id && !strcmp(r->video_session_id, "A"));
    assert(get_resume_position_seconds(r->airplay_video[id]) == 3.5f);
    post(sender, "/action", remove, 400);
    raop_destroy_airplay_video(r, -1);
    assert(!r->video_session_id);
    r->current_video = id; /* stale slot must also fail without an assert */
    post(sender, "/action", remove, 400);
    raop_destroy_airplay_video(r, -1);
    close(pair[0]);
    close(pair[1]);
    reverse->connected = 0;
    plist_free(play);
    plist_free(remove);
}

static plist_t make_fcup_response(unsigned int req_id, uint64_t status, const char *url, const char *payload) {
    plist_t root = plist_new_dict(), params = plist_new_dict();
    plist_dict_set_item(root, "type", plist_new_string("unhandledURLResponse"));
    plist_dict_set_item(root, "params", params);
    plist_dict_set_item(params, "FCUP_Response_RequestID", plist_new_uint(req_id));
    plist_dict_set_item(params, "FCUP_Response_StatusCode", plist_new_uint(status));
    if (url) plist_dict_set_item(params, "FCUP_Response_URL", plist_new_string(url));
    if (payload) plist_dict_set_item(params, "FCUP_Response_Data", plist_new_data(payload, strlen(payload)));
    return root;
}

static void check_queue_quality_switch(raop_t *r, raop_conn_t *sender, http_connection_t *reverse) {
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    raop_conn_t peer = {.raop = r, .client_session_id = "A"};
    *reverse = (http_connection_t){.connected = 1, .type = CONNECTION_TYPE_PTTH,
                                   .user_data = &peer, .socket_fd = pair[0]};
    const char *url1 = "https://localhost/q1/master.m3u8";
    const char *url2 = "https://localhost/q2/master.m3u8";
    plist_t play = plist_new_dict();
    plist_dict_set_item(play, "Content-Location", plist_new_string(url1));
    plist_dict_set_item(play, "uuid", plist_new_string("uuid-q1"));
    int stops_before = stops;
    int plays_before = plays;
    post(sender, "/play", play, 200);
    int id1 = r->current_video;
    assert(id1 >= 0);
    char **uris1 = calloc(1, sizeof(char *));
    uris1[0] = strdup("https://localhost/q1/v1.m3u8");
    create_media_data_store(r->airplay_video[id1], uris1, 1);
    free(uris1);
    int cnt1 = 1;
    float dur1 = 120.0f;
    bool end1 = true;
    assert(store_media_playlist(r->airplay_video[id1],
                                strdup("#EXTM3U\n#EXTINF:120.0,\na.ts\n#EXT-X-ENDLIST\n"),
                                &cnt1, &dur1, &end1, 0) == 0);
    set_initial_fetch_complete(r->airplay_video[id1]);
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);

    plist_t remove = plist_new_dict(), rparams = plist_new_dict(), ritem = plist_new_dict();
    plist_dict_set_item(remove, "type", plist_new_string("playlistRemove"));
    plist_dict_set_item(remove, "params", rparams);
    plist_dict_set_item(rparams, "item", ritem);
    plist_dict_set_item(ritem, "uuid", plist_new_string("uuid-q1"));
    post(sender, "/action", remove, 200);
    assert(r->current_video == -1 && r->video_session_id && !strcmp(r->video_session_id, "A"));
    assert(stops == stops_before);

    /* Control and property requests must keep succeeding while detached. */
    char resp[2048];
    send_http(sender, "POST", "/rate?value=1.0", NULL, NULL, 0, http_handler_rate, 200, resp, sizeof(resp));
    send_http(sender, "POST", "/scrub?position=5.0", NULL, NULL, 0, http_handler_scrub, 200, resp, sizeof(resp));

    plist_t lang_plist = plist_new_dict(), arr = plist_new_array(), entry = plist_new_dict();
    plist_dict_set_item(entry, "MediaSelectionOptionsName", plist_new_string("Chinese"));
    plist_dict_set_item(entry, "MediaSelectionOptionsUnicodeLanguageIdentifier", plist_new_string("zh-Hans"));
    plist_array_append_item(arr, entry);
    plist_dict_set_item(lang_plist, "value", arr);
    char *lbin = NULL;
    uint32_t lsize = 0;
    plist_to_bin(lang_plist, &lbin, &lsize);
    send_http(sender, "PUT", "/setProperty?selectedMediaArray", "application/x-apple-binary-plist",
              lbin, lsize, http_handler_set_property, 200, resp, sizeof(resp));
    assert(strstr(resp, "<key>errorCode</key>") && strstr(resp, "<integer>0</integer>"));
    free(lbin);
    plist_free(lang_plist);

    send_http(sender, "PUT", "/setProperty?actionAtItemEnd", "application/x-apple-binary-plist",
              NULL, 0, http_handler_set_property, 200, resp, sizeof(resp));
    assert(strstr(resp, "<key>errorCode</key>") && strstr(resp, "<integer>0</integer>"));
    send_http(sender, "GET", "/getProperty?playbackLikelyToKeepUp", NULL,
              NULL, 0, http_handler_get_property, 200, resp, sizeof(resp));
    assert(strstr(resp, "<key>errorCode</key>") && strstr(resp, "<integer>0</integer>"));

    /* Insert a new quality URL: starts FCUP and inherits session language preference. */
    plist_t ins = plist_new_dict(), iparams = plist_new_dict(), iitem = plist_new_dict();
    plist_dict_set_item(ins, "type", plist_new_string("playlistInsert"));
    plist_dict_set_item(ins, "params", iparams);
    plist_dict_set_item(iparams, "item", iitem);
    plist_dict_set_item(iitem, "uuid", plist_new_string("uuid-q2"));
    plist_dict_set_item(iitem, "Content-Location", plist_new_string(url2));
    post(sender, "/action", ins, 200);
    assert(r->current_video >= 0 && r->initial_in_flight == 1);
    assert(get_language_code(r->airplay_video[r->current_video]) &&
           !strcmp(get_language_code(r->airplay_video[r->current_video]), "zh-Hans"));
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);

    /* Remove and re-insert cached UUID: resumes at saved position 3.5f without FCUP. */
    expected_play_url = NULL;
    plist_t ins_cached = plist_new_dict(), cparams = plist_new_dict(), citem = plist_new_dict();
    plist_dict_set_item(ins_cached, "type", plist_new_string("playlistInsert"));
    plist_dict_set_item(ins_cached, "params", cparams);
    plist_dict_set_item(cparams, "item", citem);
    plist_dict_set_item(citem, "uuid", plist_new_string("uuid-q1"));
    post(sender, "/action", ins_cached, 200);
    assert(plays == plays_before + 1 && last_play_pos == 3.5f);
    expected_play_url = "https://localhost/test.mov";

    /* Explicit /stop clears video_session_id and triggers stop callback. */
    send_http(sender, "POST", "/stop", NULL, NULL, 0, http_handler_stop, 200, resp, sizeof(resp));
    assert(!r->video_session_id && r->current_video == -1 && stops == stops_before + 1);

    plist_free(play);
    plist_free(remove);
    plist_free(ins);
    plist_free(ins_cached);
    close(pair[0]);
    close(pair[1]);
    reverse->connected = 0;
}

static void check_fcup_dedup_and_pipelining(raop_t *r, raop_conn_t *sender, http_connection_t *reverse) {
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    raop_conn_t peer = {.raop = r, .client_session_id = "A"};
    *reverse = (http_connection_t){.connected = 1, .type = CONNECTION_TYPE_PTTH,
                                   .user_data = &peer, .socket_fd = pair[0]};
    const char *master_url = "https://cdn.example/base/master.m3u8";
    const char *master_body =
        "#EXTM3U\n"
        "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"En\",URI=\"https://cdn.example/base/sub1.m3u8\"\n"
        "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"EnDup\",URI=\"https://cdn.example/base/sub1.m3u8\"\n"
        "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"Zh\",URI=\"https://cdn.example/base/sub2.m3u8\"\n"
        "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",DEFAULT=YES,NAME=\"Main\",URI=\"https://cdn.example/base/a1.m3u8\"\n"
        "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",DEFAULT=NO,NAME=\"Dup\",URI=\"https://cdn.example/base/a1.m3u8\"\n"
        "#EXT-X-STREAM-INF:BANDWIDTH=1000\nhttps://cdn.example/base/v1.m3u8\n"
        "#EXT-X-STREAM-INF:BANDWIDTH=1000\nhttps://cdn.example/base/v1.m3u8\n"
        "#EXT-X-STREAM-INF:BANDWIDTH=2000\nhttps://cdn.example/base/v2.m3u8\n"
        "#EXT-X-STREAM-INF:BANDWIDTH=3000\nhttps://cdn.example/base/v3.m3u8\n";
    const char *uris[6] = {
        "https://cdn.example/base/sub1.m3u8",
        "https://cdn.example/base/sub2.m3u8",
        "https://cdn.example/base/a1.m3u8",
        "https://cdn.example/base/v1.m3u8",
        "https://cdn.example/base/v2.m3u8",
        "https://cdn.example/base/v3.m3u8",
    };
    const char *media_body = "#EXTM3U\n#EXTINF:2.0,\nseg1.ts\n#EXT-X-ENDLIST\n";

    plist_t play = plist_new_dict();
    plist_dict_set_item(play, "Content-Location", plist_new_string(master_url));
    int plays_before = plays;
    expected_play_url = NULL;
    post(sender, "/play", play, 200);
    assert(r->ptth_inflight && r->initial_in_flight == 1);
    unsigned int master_req = r->ptth_last_req;
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);

    /* Master response triggers parse + dedup + dispatch of slot 1. */
    plist_t master_resp = make_fcup_response(master_req, 200, master_url, master_body);
    post(sender, "/action", master_resp, 200);
    plist_free(master_resp);
    char *trace = read_trace_file();
    assert(strstr(trace, "hls.master.parsed total=9 unique=6 subs=2") != NULL);
    free(trace);
    assert(r->initial_in_flight == 1 && r->ptth_inflight);
    unsigned int req_ids[6];
    req_ids[0] = r->ptth_last_req;
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);

    /* HTTP/1.1 200 OK dispatches item 2. */
    const char ack1[] = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
    httpd_consume_reverse(r->httpd, reverse, ack1, (int)strlen(ack1));
    assert(r->initial_in_flight == 2 && r->ptth_inflight);
    req_ids[1] = r->ptth_last_req;
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);

    /* Split EVENT/1.0 200 OK with body dispatches item 3 only after full body. */
    const char ack2a[] = "EVENT/1.0 200 OK\r\nContent-Length: 2\r\n\r\n";
    const char ack2b[] = "ok";
    httpd_consume_reverse(r->httpd, reverse, ack2a, (int)strlen(ack2a));
    assert(r->initial_in_flight == 2 && !drain_reverse_requests(pair[1], NULL, 0));
    httpd_consume_reverse(r->httpd, reverse, ack2b, (int)strlen(ack2b));
    assert(r->initial_in_flight == 3 && r->ptth_inflight);
    req_ids[2] = r->ptth_last_req;
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);

    /* Dispatches item 4, then caps at FCUP_MAX_WINDOW == 4. */
    const char ack3[] = "EVENT/1.0 200 OK\r\n\r\n";
    httpd_consume_reverse(r->httpd, reverse, ack3, (int)strlen(ack3));
    assert(r->initial_in_flight == 4 && r->ptth_inflight);
    req_ids[3] = r->ptth_last_req;
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);
    httpd_consume_reverse(r->httpd, reverse, ack3, (int)strlen(ack3));
    assert(r->initial_in_flight == 4 && !drain_reverse_requests(pair[1], NULL, 0));

    /* Out-of-order responses for 4, 2, 3, 1 pump 5 and 6 and start playback once. */
    int order[4] = {3, 1, 2, 0};
    for (int i = 0; i < 4; i++) {
        int idx = order[i];
        plist_t mr = make_fcup_response(req_ids[idx], 200, uris[idx], media_body);
        post(sender, "/action", mr, 200);
        plist_free(mr);
        if (i == 0) {
            req_ids[4] = r->ptth_last_req;
            assert(drain_reverse_requests(pair[1], NULL, 0) == 1);
            httpd_consume_reverse(r->httpd, reverse, ack1, (int)strlen(ack1));
            /* Window is still full (items 0, 1, 2, 4 in flight), so item 5 waits. */
            assert(r->initial_in_flight == 4 && !drain_reverse_requests(pair[1], NULL, 0));
        } else if (i == 1) {
            req_ids[5] = r->ptth_last_req;
            assert(drain_reverse_requests(pair[1], NULL, 0) == 1);
        }
    }
    assert(plays == plays_before);
    for (int idx = 4; idx < 6; idx++) {
        plist_t mr = make_fcup_response(req_ids[idx], 200, uris[idx], media_body);
        post(sender, "/action", mr, 200);
        plist_free(mr);
    }
    assert(plays == plays_before + 1 && r->initial_in_flight == 0);
    raop_destroy_airplay_video(r, -1);

    /* HTTP 403 during initial fetch must fail fast and converge cleanly. */
    int stops_before = stops;
    post(sender, "/play", play, 200);
    unsigned int fail_req = r->ptth_last_req;
    assert(drain_reverse_requests(pair[1], NULL, 0) == 1);
    plist_t err_resp = make_fcup_response(fail_req, 403, master_url, NULL);
    post(sender, "/action", err_resp, 400);
    plist_free(err_resp);
    assert(stops == stops_before + 1 && !r->video_session_id && r->current_video == -1);
    assert(r->initial_in_flight == 0 && !r->ptth_inflight);

    expected_play_url = "https://localhost/test.mov";
    plist_free(play);
    close(pair[0]);
    close(pair[1]);
    reverse->connected = 0;
}

static void check_fps_clamp_and_trace_redaction(raop_t *r) {
    assert(raop_set_plist(r, "maxFPS", 0) == 1 && r->maxFPS == 1);
    assert(raop_set_plist(r, "maxFPS", 300) == 1 && r->maxFPS == 255);
    assert(raop_set_plist(r, "refreshRate", 999) == 1 && r->refreshRate == 255);
    assert(raop_set_plist(r, "maxFPS", 60) == 0 && r->maxFPS == 60);

    litecast_trace_request("PUT", "/setProperty?token=123");
    litecast_trace_request("GET", "/getProperty?x=1");
    litecast_trace_request("POST", "/action");
    litecast_trace_request("POST", "/rate?value=1");
    litecast_trace_request("POST", "/scrub?position=2");
    litecast_trace_request("POST", "/reverse");
    litecast_trace_request("POST", "/audioMode");
    litecast_trace_request("POST", "/feedback");
    litecast_trace_request("POST", "/fp-setup2");
    litecast_trace_request("POST", "/pair-pin-start");
    litecast_trace_request("POST", "/pair-setup-pin");
    litecast_trace_request("GET", "/SECRET_YT_TOKEN/master.m3u8?token=123");
    litecast_trace_request("GET", "/foo/SECRET_PATH_TOKEN/list.m3u8");
    litecast_trace_request("GET", "/custom-route/SECRET_PATH_TOKEN?token=123");
    litecast_trace_request("GET", "/192.168.1.88/x");
    litecast_trace_request("GET", "/very-long-segment-name-over-twenty/a");
    litecast_trace_request("OPTIONS", "*");
    litecast_trace_request("FLUSH", "rtsp://tv");
    litecast_trace_request("GET_PARAMETER", "rtsp://tv");
    litecast_trace_request("SET_PARAMETER", "rtsp://tv");

    char *trace = read_trace_file();
    const char *must_have[] = {
        "request.set-property", "request.get-property", "request.action", "request.rate",
        "request.scrub", "request.reverse", "request.audio-mode", "request.feedback",
        "request.fp-setup2", "request.pair-pin-start", "request.pair-setup-pin",
        "request.hls.master", "request.hls.playlist", "request.other.custom-route",
        "request.options", "request.flush", "request.get-parameter", "request.set-parameter",
    };
    for (size_t i = 0; i < sizeof(must_have) / sizeof(must_have[0]); i++) {
        assert(strstr(trace, must_have[i]) != NULL);
    }
    const char *must_hide[] = {
        "SECRET_YT_TOKEN", "SECRET_PATH_TOKEN", "192.168.1.88", "token=123", "very-long-segment",
    };
    for (size_t i = 0; i < sizeof(must_hide) / sizeof(must_hide[0]); i++) {
        assert(strstr(trace, must_hide[i]) == NULL);
    }
    free(trace);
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
    strcpy(trace_path, "/tmp/litecast-trace-XXXXXX");
    int tfd = mkstemp(trace_path);
    assert(tfd >= 0);
    close(tfd);
    litecast_trace_open(trace_path);

    logger_t *logger = logger_init();
    logger_set_level(logger, -1);
    http_connection_t channels[3] = {0};
    httpd_t httpd = {.logger = logger, .max_connections = 3, .connections = channels,
                     .server_fd4 = -1, .server_fd6 = -1};
    raop_t r = {.logger = logger, .httpd = &httpd, .current_video = -1, .port = 7000};
    httpd.callbacks.conn_reverse = conn_reverse;
    r.callbacks.on_video_prepare = prepare;
    r.callbacks.on_video_play = direct_play;
    r.callbacks.on_video_wait_ready = hold_response;
    r.callbacks.on_video_stop = stop;
    r.callbacks.on_video_playlist_remove = remove_item;
    raop_conn_t sender = {.raop = &r, .client_session_id = "A"};
    check_hls(&r, &sender, channels);
    check_queue_quality_switch(&r, &sender, channels);
    check_fcup_dedup_and_pipelining(&r, &sender, channels);
    check_fps_clamp_and_trace_redaction(&r);
    check_control(&sender, channels);
    check_language(&r);
    check_mirror(logger);
    logger_destroy(logger);
    unlink(trace_path);
    puts("AirPlay HTTP and mirror session regressions passed");
}
