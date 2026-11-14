/*
 * JNI bridge for fetching config from injector via UDS broadcast.
 *
 * 1) Connects to injector's UDS (SOCK_DGRAM, CONFIG_BROADCAST_SOCKET)
 * 2) Sends a command ("GET" for templates, "STATIC" for the switches)
 * 3) Receives raw response JSON (GET: object with templates array)
 * 4) Extracts & transforms the templates array to module-compatible format
 * 5) Returns a clean JSON array string that Template.GSON can parse directly;
 *    a response without a templates array (STATIC) is returned unchanged
 *
 * Transformations:
 *   - Extract templates array from outer object (bracket counting)
 *   - "hide_paths" → "filter_path" (different lengths handled safely)
 *   - Strip injector-only fields (fuse_direct, monitor); "inject_enable" is kept
 *     because the consumer needs it to tell "section not declared" from "section OFF"
 *
 * Based on log_ctl.c: config_broadcast_connect + send_cmd + recv + handle_get_config
 */

#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <poll.h>
#include <stddef.h>
#include <errno.h>
#include <ctype.h>
#include <time.h>
#include <android/log.h>

#define LOG_TAG "nsp_bridge-JNI"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define CONFIG_BROADCAST_SOCKET "nsp_config_broadcast"
/* 单帧配置 JSON 的上限，与 injector 侧 config_publisher.c 的 CONFIG_REPLY_MAX
 * 同值。多留 1 字节：接收端带 MSG_TRUNC 调用 recv，返回值是数据报的真实长度，
 * 超过这个值说明对端发来了超限帧——截断后的 JSON 解析出来是"少了若干条规则"
 * 的配置，按残缺规则去裁剪用户数据比不更新更危险，所以一律当失败，保留旧值。 */
#define BROADCAST_RECEIVE_MAX_SIZE (192 * 1024 + 1)
#define RECV_TIMEOUT_MS 3000

/* ─── Helper: bracket-counting array extraction ─── */

/* Extract the JSON array value after key "templates". Returns malloc'd string.
 * Uses independent counters for [] and {} to avoid nested arrays closing
 * the top-level templates array prematurely.
 *
 * Scans from the start of the JSON with context awareness so that
 * a "templates" substring inside a string value (e.g. a path) is not
 * mistaken for the key.
 */
static char* extract_templates_array(const char *json) {
    const char *key = NULL;
    int in_str = 0, esc = 0, depth = 0;
    /* Scan from start, tracking string state + {} nesting so we only match
     * the top-level "templates" key, never a string value */
    for (const char *p = json; *p; p++) {
        if (esc) { esc = 0; continue; }
        if (*p == '\\' && in_str) { esc = 1; continue; }
        if (*p == '"') {
            /* At opening quote (outside string, top-level key depth=1):
             * check if it's "templates" key — but only if the quote
             * is at a key position (preceded by '{' or ',' not ':'). */
            if (!in_str && depth == 1 && strncmp(p, "\"templates\"", 11) == 0) {
                // Skip whitespace backward to find the real preceding char
                const char *before = p - 1;
                while (before >= json && (*before == ' ' || *before == '\t' || *before == '\n' || *before == '\r'))
                    before--;
                // If preceded by ':' this "templates" is a value string, not a key
                if (before >= json && *before == ':') {
                    in_str = !in_str;
                    continue;
                }
                key = p;
                break;
            }
            in_str = !in_str;
            continue;
        }
        /* Track JSON {} nesting outside strings so we can reject
         * "templates" that appears inside a nested value */
        if (!in_str) {
            if (*p == '{') depth++;
            else if (*p == '}') depth--;
        }
    }
    if (!key) { LOGE("no \"templates\" key"); return NULL; }
    const char *start = strchr(key, '[');
    if (!start) { LOGE("no '[' after templates"); return NULL; }

    /* Reuse in_str/esc from the key-scan phase */
    in_str = 0; esc = 0;
    int arr_depth = 0, obj_depth = 0;
    const char *p = start;
    while (*p) {
        if (esc) { esc = 0; p++; continue; }
        if (*p == '\\' && in_str) { esc = 1; p++; continue; }
        if (*p == '"') { in_str = !in_str; p++; continue; }
        if (!in_str) {
            if (*p == '[') arr_depth++;
            else if (*p == '{') obj_depth++;
            else if (*p == ']') {
                arr_depth--;
                if (arr_depth == 0) {
                    long len = p - start + 1;
                    char *r = malloc(len + 1);
                    if (!r) return NULL;
                    strncpy(r, start, len); r[len] = '\0';
                    return r;
                }
            } else if (*p == '}') obj_depth--;
        }
        p++;
    }
    LOGE("unmatched '['"); return NULL;
}

/* ─── Field name replacement + injector-field stripping ───
 *
 * Uses a bracket-depth-aware field processor. Maintains JSON {} nesting
 * depth and string-state. At depth 2 (inside a template object), when a
 * field key is entering (after '{' or ','), the entire key is looked
 * ahead and compared:
 *   - injector-only fields (fuse_direct, monitor) → skip key + ':' +
 *     value + trailing comma
 *   - "hide_paths" → rename to "filter_path" (12→13 bytes, safe realloc)
 *   - everything else → copied verbatim
 *
 * On any error or unexpected input, characters are copied through
 * without transformation (safe degradation).
 */
static char* transform_templates(const char *src) {
    if (!src || !*src) return strdup("[]");
    size_t src_len = strlen(src);
    size_t max_out = src_len + 100;  /* initial estimate */
    char *out = malloc(max_out + 1);
    if (!out) return NULL;

#define GROW_CHECK(need) do { \
    while (w + (need) > max_out) { \
        size_t new_max = max_out * 2; \
        char *new_out = realloc(out, new_max + 1); \
        if (!new_out) { \
            LOGE("transform_templates: realloc failed"); \
            free(out); return NULL; \
        } \
        out = new_out; \
        max_out = new_max; \
    } \
} while (0)

    /* Unquoted field names to strip (injector-internal).
     * inject_enable 不在其中：应用段 OFF 时该应用的规则必须整条失效，
     * 剥离后消费端只能把一段模板当成"照常生效"。 */
    static const char *injector_fields[] = {
        "fuse_direct", "monitor", NULL
    };

    int depth = 0;      /* {} nesting */
    int in_str = 0;     /* inside JSON string */
    int esc = 0;        /* escape char pending */
    int expect_key = 1; /* next string at depth=1 is a field key (within array) */
    int need_comma = 0; /* 1 = injector fields were stripped; next key needs leading comma */
    int has_emitted_field = 0; /* 1 = at least one non-injector key-value has been emitted at depth=1 */
    size_t w = 0, r = 0;

    while (r < src_len) {
        if (w >= max_out) {
            /* Dynamic realloc instead of hard failure */
            size_t new_max = max_out * 2;
            char *new_out = realloc(out, new_max + 1);
            if (!new_out) {
                LOGE("transform_templates: realloc failed, falling back");
                free(out); return NULL;
            }
            out = new_out;
            max_out = new_max;
        }

        char c = src[r];

        /* ── Escape handling ── */
        if (esc) { esc = 0; goto emit; }
        if (c == '\\' && in_str) { esc = 1; goto emit; }

        /* ── String boundaries & field key detection ── */
        if (c == '"') {
            in_str = !in_str;

            /* Depth=1, after '{' or ',': this " starts a field key */
            if (in_str && depth == 1 && expect_key) {
                size_t ks = r + 1;            /* key start */
                size_t ke = ks;               /* key end (on closing ") */
                while (ke < src_len && src[ke] != '"') ke++;
                size_t klen = ke - ks;

                if (klen > 0) {
                    /* Buffer the key (bounded to 63 chars) */
                    size_t blen = klen < 63 ? klen : 63;
                    char kbuf[64];
                    memcpy(kbuf, src + ks, blen);
                    kbuf[blen] = '\0';

                    /* Check injector fields (skip entire key:value) */
                    int is_injector = 0;
                    for (int f = 0; injector_fields[f]; f++) {
                        size_t flen = strlen(injector_fields[f]);
                        if (klen == flen && memcmp(kbuf, injector_fields[f], flen) == 0) {
                            is_injector = 1; break;
                        }
                    }

                    /* Check hide_paths → filter_path rename */
                    int is_hide_paths = (klen == 10 && memcmp(kbuf, "hide_paths", 10) == 0);
                    /* Check allow_rules → allow_paths rename */
                    int is_allow_rules = (klen == 11 && memcmp(kbuf, "allow_rules", 11) == 0);

                    if (is_injector) {
                        /* ── Injector field: skip key + : + value + trailing comma ── */
                        r = ke + 1;           /* past closing " */
                        expect_key = 0;
                        in_str = 0;

                        /* Skip whitespace before ':', then consume ':' */
                        while (r < src_len && (src[r] == ' ' || src[r] == '\t' || src[r] == '\n' || src[r] == '\r')) r++;
                        if (r < src_len && src[r] == ':') r++;
                        /* Skip whitespace between ':' and value */
                        while (r < src_len && (src[r] == ' ' || src[r] == '\t' || src[r] == '\n' || src[r] == '\r')) r++;
                        /* Skip value generically: string, number, boolean, null, object, array */
                        if (r < src_len) {
                            char vc = src[r];
                            if (vc == '"') {
                                /* Value is a string — skip to closing unescaped " */
                                r++;
                                while (r < src_len) {
                                    if (src[r] == '\\') { r += 2; continue; }
                                    if (src[r] == '"') { r++; break; }
                                    r++;
                                }
                            } else if (vc == '{') {
                                /* Value is an object — skip counting {} depth */
                                int obj_depth = 1; r++;
                                while (r < src_len && obj_depth > 0) {
                                    if (src[r] == '"') {
                                        r++;
                                        /* Skip to closing unescaped " (even backslash count) */
                                        while (r < src_len) {
                                            if (src[r] == '"') {
                                                int bs = 0;
                                                while (bs < r && src[r - bs - 1] == '\\') bs++;
                                                if (bs % 2 == 0) break; /* unescaped quote */
                                            }
                                            r++;
                                        }
                                        if (r < src_len) r++;
                                    } else if (src[r] == '{') { obj_depth++; r++; }
                                    else if (src[r] == '}') { obj_depth--; r++; }
                                    else r++;
                                }
                            } else if (vc == '[') {
                                /* Value is an array — skip counting [] depth */
                                int arr_depth = 1; r++;
                                while (r < src_len && arr_depth > 0) {
                                    if (src[r] == '[') { arr_depth++; r++; }
                                    else if (src[r] == ']') { arr_depth--; r++; }
                                    else r++;
                                }
                            } else {
                                /* Value is a number, boolean, or null — skip alphanumeric chars */
                                while (r < src_len && (isalnum((unsigned char)src[r]) || src[r] == '-' || src[r] == '+' || src[r] == '.' || src[r] == 'e' || src[r] == 'E')) r++;
                            }
                        }
                        /* Skip whitespace then trailing comma */
                        while (r < src_len && (src[r] == ' ' || src[r] == '\t' || src[r] == '\n' || src[r] == '\r')) r++;
                        if (r < src_len && src[r] == ',') {
                            r++;
                            expect_key = 1;
                        }
                        /* Remove trailing comma from output buffer (skip whitespace backward) */
                        {
                            size_t b = w;
                            while (b > 0 && (out[b-1] == ' ' || out[b-1] == '\t' || out[b-1] == '\n' || out[b-1] == '\r')) b--;
                            if (b > 0 && out[b-1] == ',') {
                                w = b - 1;
                                need_comma = 1;
                            }
                        }
                        continue;   /* skip field entirely */
                    }

                    if (is_hide_paths) {
                        /* ── Rename "hide_paths" → "filter_path" ── */
                        /* If injector fields were stripped just before, re-add the comma */
                        if (need_comma) {
                            GROW_CHECK(1);
                            out[w++] = ',';
                            need_comma = 0;
                        }
                        has_emitted_field = 1;
                        GROW_CHECK(13);
                        memcpy(out + w, "\"filter_path\"", 13);
                        w += 13;
                        r = ke + 1;   /* past closing " */
                        in_str = 0;
                        expect_key = 0;
                        continue;     /* key written, continue to ':' */
                    }

                    if (is_allow_rules) {
                        /* ── Rename "allow_rules" → "allow_paths" ── */
                        if (need_comma) {
                            GROW_CHECK(1);
                            out[w++] = ',';
                            need_comma = 0;
                        }
                        has_emitted_field = 1;
                        GROW_CHECK(13);
                        memcpy(out + w, "\"allow_paths\"", 13);
                        w += 13;
                        r = ke + 1;   /* past closing " */
                        in_str = 0;
                        expect_key = 0;
                        continue;     /* key written, continue to ':' */
                    }

                    /* Non-injector, non-hide_paths, non-allow_rules key at depth=1: mark field emitted */
                    has_emitted_field = 1;
                }
            } else if (!in_str) {
                /* Closing quote of a key or value — expect_key remains 0 until ':' */
            }

            /* Fall through: copy the quote character normally */
            if (need_comma && in_str && has_emitted_field) {
                /* Injector fields were stripped just before; re-add leading comma.
                 * Only if at least one non-injector field was already emitted in this object. */
                GROW_CHECK(1);
                out[w++] = ',';
                need_comma = 0;
            }
            goto emit;
        }

        /* ── Depth tracking & state transitions (outside strings) ── */
        if (!in_str) {
            if (c == '{') { depth++; if (depth == 1) { expect_key = 1; need_comma = 0; has_emitted_field = 0; } }
            else if (c == '}') { depth--; if (depth == 1) need_comma = 0; }
            else if (c == ',') { if (depth == 1) expect_key = 1; need_comma = 0; }
            else if (c == ':') { expect_key = 0; }
        }

    emit:
        GROW_CHECK(1);
        out[w++] = c;
        r++;
    }

    out[w] = '\0';
    return out;
}

/* injector 在配置超过单帧上限时会显式回一个 {"type":"error","error":"oversize"}
   小包，而不是发半截 JSON。这类包要当失败处理（调用方保留旧配置），不能
   当空配置——空配置意味着"没有任何规则"，会把本该隔离的路径放出去。 */
static int is_oversize_error(const char *payload) {
    return payload != NULL && strstr(payload, "\"error\":\"oversize\"") != NULL;
}

/* ─── JNI entry point ─── */

JNIEXPORT jstring JNICALL
Java_me_gm_cleaner_plugin_xposed_NativeConfigBridge_nativeFetchConfig(
    JNIEnv *env, jclass clazz, jstring cmd_j) {

    if (cmd_j == NULL) { LOGE("cmd_j is NULL"); return NULL; }

    const char *cmd = (*env)->GetStringUTFChars(env, cmd_j, NULL);
    if (!cmd) { LOGE("GetStringUTFChars failed"); return NULL; }

    // 1) socket
    int sock = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (sock < 0) {
        LOGE("socket failed: errno=%d (%s)", errno, strerror(errno));
        (*env)->ReleaseStringUTFChars(env, cmd_j, cmd);
        return NULL;
    }

    // 2) bind
    struct sockaddr_un local;
    memset(&local, 0, sizeof(local));
    local.sun_family = AF_UNIX;
    local.sun_path[0] = '\0';
    snprintf(local.sun_path + 1, sizeof(local.sun_path) - 2, "nsp_jni_%d", getpid());
    socklen_t local_len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(local.sun_path + 1);
    if (bind(sock, (struct sockaddr *)&local, local_len) < 0) {
        LOGE("bind failed: errno=%d (%s)", errno, strerror(errno));
        close(sock); (*env)->ReleaseStringUTFChars(env, cmd_j, cmd);
        return NULL;
    }

    // 3) sendto
    struct sockaddr_un dest;
    memset(&dest, 0, sizeof(dest));
    dest.sun_family = AF_UNIX;
    dest.sun_path[0] = '\0';
    strncpy(dest.sun_path + 1, CONFIG_BROADCAST_SOCKET, sizeof(dest.sun_path) - 2);
    socklen_t dest_len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(CONFIG_BROADCAST_SOCKET);
    if (sendto(sock, cmd, strlen(cmd), MSG_NOSIGNAL,
               (struct sockaddr *)&dest, dest_len) < 0) {
        LOGE("sendto failed: errno=%d (%s)", errno, strerror(errno));
        close(sock); (*env)->ReleaseStringUTFChars(env, cmd_j, cmd);
        return NULL;
    }
    (*env)->ReleaseStringUTFChars(env, cmd_j, cmd);

    // 4) poll + recv
    struct pollfd pfd;
    memset(&pfd, 0, sizeof(pfd));
    pfd.fd = sock; pfd.events = POLLIN;
    int pr = poll(&pfd, 1, RECV_TIMEOUT_MS);
    if (pr <= 0) {
        LOGE("poll %s", pr == 0 ? "timed out" : "error");
        close(sock); return NULL;
    }

    char *raw = malloc(BROADCAST_RECEIVE_MAX_SIZE);
    if (!raw) { LOGE("malloc failed"); close(sock); return NULL; }
    ssize_t n = recv(sock, raw, BROADCAST_RECEIVE_MAX_SIZE - 1, MSG_DONTWAIT | MSG_TRUNC);
    close(sock);
    if (n > BROADCAST_RECEIVE_MAX_SIZE - 1) {
        LOGE("recv oversize: %zd > %d, keeping the previous config", n, BROADCAST_RECEIVE_MAX_SIZE - 1);
        free(raw); return NULL;
    }
    if (n <= 0) { LOGE("recv failed"); free(raw); return NULL; }
    raw[n] = '\0';
    if (is_oversize_error(raw)) {
        LOGE("injector refused the reply as oversize, keeping the previous config");
        free(raw); return NULL;
    }

    LOGD("recv OK: %zd bytes, preview: %.200s", n, raw);

    // 5) Extract templates array. Payloads without one (STATIC reports the
    //    switches and the raw rule files) are handed back untouched, so the
    //    caller can read the fields they carry.
    char *templates = extract_templates_array(raw);
    if (!templates) {
        LOGD("no templates array, returning the payload as received");
        jstring whole = (*env)->NewStringUTF(env, raw);
        free(raw);
        return whole;
    }
    free(raw);
    LOGD("extracted: %s", templates);

    // 6) Transform: rename + strip fields
    char *cleaned = transform_templates(templates);
    free(templates);
    if (!cleaned) { LOGE("transform failed"); return NULL; }
    LOGD("cleaned: %s", cleaned);

    jstring result = (*env)->NewStringUTF(env, cleaned);
    free(cleaned);
    return result;
}

/* ─── Subscription ───
 * Blocking call: subscribe to config changes via UDS.
 * Runs on a dedicated Kotlin thread.
 * Sends "SUBSCRIBE", then loops receiving config push notifications.
 * Each push is processed (extract + transform) and the cleaned result
 * is passed to the Java callback.
 */

static JavaVM *g_jvm = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

static int g_subscribe_running = 0;  /* use __atomic_* for cross-thread access */
static int g_sub_sock = -1;          /* subscription socket fd, for interrupt by nativeStopSubscribe */
static int g_sub_counter = 0;        /* counter for unique bind address on rapid restart */

/* 缓存的接口方法 ID（避免在 R8 混淆后从具体匿名类按名查找失败） */
static jclass g_onConfigUpdateListener_class = NULL;
static jmethodID g_onConfigUpdate_mid = NULL;
static jmethodID g_onError_mid = NULL;

JNIEXPORT void JNICALL
Java_me_gm_cleaner_plugin_xposed_NativeConfigBridge_nativeSubscribeConfig(
    JNIEnv *env, jclass clazz, jobject callback) {

    // 代数计数器 + 当前代数，防止清理时关闭新订阅的 socket
    static int g_sub_gen = 0;
    int my_gen = __sync_fetch_and_add(&g_sub_gen, 1);
    
    /* Atomic test-and-set to guard against concurrent subscription setup */
    if (__sync_lock_test_and_set(&g_subscribe_running, 1)) {
        LOGE("subscribe already running"); return;
    }

    // 0) 首次调用时缓存接口方法 ID（一次初始化）
    if (g_onConfigUpdateListener_class == NULL) {
        jclass local = (*env)->FindClass(env,
            "me/gm/cleaner/plugin/xposed/OnConfigUpdateListener");
        if (local == NULL) {
            LOGE("nativeSubscribeConfig: FindClass OnConfigUpdateListener failed");
            __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE); return;
        }
        g_onConfigUpdateListener_class =
            (jclass)(*env)->NewGlobalRef(env, local);
        g_onConfigUpdate_mid = (*env)->GetMethodID(env,
            g_onConfigUpdateListener_class, "onConfigUpdate",
            "(Ljava/lang/String;)V");
        g_onError_mid = (*env)->GetMethodID(env,
            g_onConfigUpdateListener_class, "onError",
            "(Ljava/lang/String;)V");
        (*env)->DeleteLocalRef(env, local);
        LOGE("nativeSubscribeConfig: cached onConfigUpdate=%p onError=%p",
             (void*)g_onConfigUpdate_mid, (void*)g_onError_mid);
    }

    // 1) socket
    int sock = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (sock < 0) { LOGE("subscribe socket failed"); __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE); return; }
    __atomic_store_n(&g_sub_sock, sock, __ATOMIC_RELEASE);

    // 2) bind — use unique counter to avoid EADDRINUSE on rapid stop/start
    int seq = __sync_fetch_and_add(&g_sub_counter, 1);
    struct sockaddr_un local;
    memset(&local, 0, sizeof(local));
    local.sun_family = AF_UNIX;
    local.sun_path[0] = '\0';
    snprintf(local.sun_path + 1, sizeof(local.sun_path) - 2, "nsp_sub_%d_%d", getpid(), seq);
    socklen_t local_len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(local.sun_path + 1);
    if (bind(sock, (struct sockaddr *)&local, local_len) < 0) {
        LOGE("subscribe bind failed"); close(sock); __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE); return;
    }

    // 3) sendto SUBSCRIBE
    struct sockaddr_un dest;
    memset(&dest, 0, sizeof(dest));
    dest.sun_family = AF_UNIX;
    dest.sun_path[0] = '\0';
    strncpy(dest.sun_path + 1, CONFIG_BROADCAST_SOCKET, sizeof(dest.sun_path) - 2);
    socklen_t dest_len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(CONFIG_BROADCAST_SOCKET);
    if (sendto(sock, "SUBSCRIBE", 9, MSG_NOSIGNAL, (struct sockaddr *)&dest, dest_len) < 0) {
        LOGE("subscribe sendto failed"); close(sock); __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE); return;
    }

    // 4) Loop: poll + recv → process → callback
    //
    // 关键修复：不再因"30s 静默"自动重连。
    // injector 只在配置变更时推送，长时间无数据是正常状态。
    // 仅在 recv 返回对端失联错误（ECONNREFUSED/ENOTCONN/EPIPE 等）
    // 时才认为 injector 退出，执行 reconnect。无数据时永远保持订阅，
    // 避免服务端订阅者列表周期性抖动。
    while (__atomic_load_n(&g_subscribe_running, __ATOMIC_ACQUIRE)) {
        struct pollfd pfd;
        memset(&pfd, 0, sizeof(pfd));
        pfd.fd = sock; pfd.events = POLLIN;
        int pr = poll(&pfd, 1, 2000);
        if (pr <= 0) {
            // 超时或被中断：仅检查是否被 stop，否则保持订阅继续等待
            if (!__atomic_load_n(&g_subscribe_running, __ATOMIC_ACQUIRE)) break;
            continue;
        }

        // poll 可读 → 读取数据
        char *raw = malloc(BROADCAST_RECEIVE_MAX_SIZE);
        if (!raw) continue;
        ssize_t n = recv(sock, raw, BROADCAST_RECEIVE_MAX_SIZE - 1, MSG_DONTWAIT | MSG_TRUNC);
        if (n > BROADCAST_RECEIVE_MAX_SIZE - 1) {
            LOGE("subscribe oversize: %zd > %d, dropped", n, BROADCAST_RECEIVE_MAX_SIZE - 1);
            free(raw);
            continue;
        }
        if (n < 0) {
            int e = errno;
            free(raw);
            // EAGAIN/EWOULDBLOCK/EINTR：暂时无数据或被中断，继续等待
            if (e == EAGAIN || e == EWOULDBLOCK || e == EINTR) continue;
            // 其他错误（ECONNREFUSED/ENOTCONN/EPIPE/EBADF 等）：
            // injector 已退出或 socket 失效 → 关闭并 reconnect
            LOGE("subscribe recv error: %s (%d), reconnecting...", strerror(e), e);
            int old_sock = __atomic_exchange_n(&g_sub_sock, -1, __ATOMIC_ACQ_REL);
            if (old_sock >= 0) close(old_sock);

            // 重连尝试循环，直到成功或被 stop
            while (__atomic_load_n(&g_subscribe_running, __ATOMIC_ACQUIRE)) {
                sock = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
                if (sock < 0) { LOGE("subscribe reconnect socket failed"); __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE); return; }
                __atomic_store_n(&g_sub_sock, sock, __ATOMIC_RELEASE);

                memset(&local, 0, sizeof(local));
                local.sun_family = AF_UNIX;
                local.sun_path[0] = '\0';
                int reconn_seq = __sync_fetch_and_add(&g_sub_counter, 1);
                snprintf(local.sun_path + 1, sizeof(local.sun_path) - 2, "nsp_sub_%d_%d", getpid(), reconn_seq);
                local_len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(local.sun_path + 1);
                if (bind(sock, (struct sockaddr *)&local, local_len) < 0) {
                    LOGE("subscribe reconnect bind failed"); close(sock);
                    __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE); return;
                }

                memset(&dest, 0, sizeof(dest));
                dest.sun_family = AF_UNIX;
                dest.sun_path[0] = '\0';
                strncpy(dest.sun_path + 1, CONFIG_BROADCAST_SOCKET, sizeof(dest.sun_path) - 2);
                dest_len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(CONFIG_BROADCAST_SOCKET);
                if (sendto(sock, "SUBSCRIBE", 9, MSG_NOSIGNAL, (struct sockaddr *)&dest, dest_len) < 0) {
                    LOGE("subscribe reconnect sendto failed"); close(sock);
                    // 退避后重试
                    struct timespec ts = { 2, 0 };
                    nanosleep(&ts, NULL);
                    continue;
                }

                LOGD("subscribe: reconnected successfully");
                // Notify Kotlin side that we reconnected
                if (g_onError_mid) {
                    JNIEnv *cb_env2 = NULL;
                    int nd2 = 0;
                    int ger2 = (*g_jvm)->GetEnv(g_jvm, (void**)&cb_env2, JNI_VERSION_1_6);
                    if (ger2 == JNI_EDETACHED) {
                        if ((*g_jvm)->AttachCurrentThread(g_jvm, &cb_env2, NULL) != JNI_OK) {
                            cb_env2 = NULL;
                        } else { nd2 = 1; }
                    } else if (ger2 != JNI_OK) {
                        cb_env2 = NULL;
                    }
                    if (cb_env2 != NULL && ger2 != JNI_ERR) {
                        jstring err = (*cb_env2)->NewStringUTF(cb_env2, "injector disconnected, reconnected");
                        (*cb_env2)->CallVoidMethod(cb_env2, callback, g_onError_mid, err);
                        if ((*cb_env2)->ExceptionCheck(cb_env2)) (*cb_env2)->ExceptionClear(cb_env2);
                        (*cb_env2)->DeleteLocalRef(cb_env2, err);
                        if (nd2) (*g_jvm)->DetachCurrentThread(g_jvm);
                    }
                }
                break;  // 重连成功，退出重连循环回到主循环
            }
            continue;
        }
        if (n == 0) { free(raw); continue; }
        raw[n] = '\0';

        // Attach JNI early so we can call onError on failure
        JNIEnv *cb_env;
        int need_detach = 0;
        int ger = (*g_jvm)->GetEnv(g_jvm, (void**)&cb_env, JNI_VERSION_1_6);
        if (ger == JNI_EDETACHED) {
            if ((*g_jvm)->AttachCurrentThread(g_jvm, &cb_env, NULL) != JNI_OK) {
                LOGE("AttachCurrentThread failed"); free(raw); continue;
            }
            need_detach = 1;
        } else if (ger != JNI_OK) { free(raw); continue; }

        // Extract templates array + transform
        char *arr = extract_templates_array(raw);
        free(raw);
        if (!arr) {
            if (g_onError_mid) {
                jstring err = (*cb_env)->NewStringUTF(cb_env, "extract_templates_array failed");
                if (err != NULL) {
                    (*cb_env)->CallVoidMethod(cb_env, callback, g_onError_mid, err);
                    if ((*cb_env)->ExceptionCheck(cb_env)) (*cb_env)->ExceptionClear(cb_env);
                    (*cb_env)->DeleteLocalRef(cb_env, err);
                }
            }
            if (need_detach) (*g_jvm)->DetachCurrentThread(g_jvm);
            continue;
        }
        char *cleaned = transform_templates(arr);
        free(arr);
        if (!cleaned) {
            if (g_onError_mid) {
                jstring err = (*cb_env)->NewStringUTF(cb_env, "transform_templates failed");
                if (err != NULL) {
                    (*cb_env)->CallVoidMethod(cb_env, callback, g_onError_mid, err);
                    if ((*cb_env)->ExceptionCheck(cb_env)) (*cb_env)->ExceptionClear(cb_env);
                    (*cb_env)->DeleteLocalRef(cb_env, err);
                }
            }
            if (need_detach) (*g_jvm)->DetachCurrentThread(g_jvm);
            continue;
        }

        // Call Java callback via cached interface method ID
        if (g_onConfigUpdate_mid) {
            jstring js = (*cb_env)->NewStringUTF(cb_env, cleaned);
            if (js == NULL) {
                LOGE("NewStringUTF returned NULL, skipping callback");
                free(cleaned);
                if (need_detach) (*g_jvm)->DetachCurrentThread(g_jvm);
                continue;
            }
            (*cb_env)->CallVoidMethod(cb_env, callback, g_onConfigUpdate_mid, js);
            if ((*cb_env)->ExceptionCheck(cb_env)) (*cb_env)->ExceptionClear(cb_env);
            (*cb_env)->DeleteLocalRef(cb_env, js);
        }
        free(cleaned);
        if (need_detach) (*g_jvm)->DetachCurrentThread(g_jvm);
    }

    // 原子交换 g_sub_sock，仅当代数匹配时才关闭
    if (my_gen == __atomic_load_n(&g_sub_gen, __ATOMIC_ACQUIRE) - 1) {
        int old_sock = __atomic_exchange_n(&g_sub_sock, -1, __ATOMIC_ACQ_REL);
        if (old_sock >= 0) close(old_sock);
    }
    __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE);
}

JNIEXPORT void JNICALL
Java_me_gm_cleaner_plugin_xposed_NativeConfigBridge_nativeStopSubscribe(
    JNIEnv *env, jclass clazz) {
    __atomic_store_n(&g_subscribe_running, 0, __ATOMIC_RELEASE);

    // 先原子交换拿到 fd 所有权，再发 UNSUBSCRIBE + close，消除竞态
    int fd = __atomic_exchange_n(&g_sub_sock, -1, __ATOMIC_ACQ_REL);
    if (fd >= 0) {
        struct sockaddr_un dest;
        memset(&dest, 0, sizeof(dest));
        dest.sun_family = AF_UNIX;
        dest.sun_path[0] = '\0';
        strncpy(dest.sun_path + 1, CONFIG_BROADCAST_SOCKET, sizeof(dest.sun_path) - 2);
        socklen_t dest_len = offsetof(struct sockaddr_un, sun_path) + 1 + strlen(CONFIG_BROADCAST_SOCKET);
        sendto(fd, "UNSUBSCRIBE", 11, MSG_NOSIGNAL,
               (struct sockaddr *)&dest, dest_len);
        close(fd);
    }
}


/* ─────────────── FUSE 扫描查询通道（nsp_fs_query） ───────────────
 *
 * 对应 FUSE-EVENTS.md v5 的接口 B：把「应用请求扫描的路径」交给 fuse_daemon，用它的规则做
 * 权威翻译（规则含变量/通配/多层作用域，MPM 本地复刻必然漂移）。协议：
 *   AF_UNIX / SOCK_SEQPACKET / 抽象命名空间 nsp_fs_query，一问一答，单帧 ≤1KB。
 *   请求 {cmd:QUERY, v:1, spath:<绝对存储视图路径>, uid:<发起应用>, seq:N}
 *   响应 {v,seq,ok,exists,denied,reason,spath,rpath,vol}；拥塞时 {v,seq,busy:1}
 *
 * 三条硬约束（v5 §4.3 / §5）：
 *  - 每线程一条连接（daemon 侧 accept 上限 8）：懒建，超时/出错即断开，下次调用重连；
 *  - send 必须带 MSG_NOSIGNAL：对端已关闭时 SIGPIPE 会直接杀掉 MediaProvider 进程；
 *  - 2ms 预算：poll 超时立刻放弃并断开连接 —— 否则迟到的响应会被下一次请求读成自己的
 *    结果（seq 校验是第二道保险）。
 */

#define QUERY_SOCKET "nsp_fs_query"
#define QUERY_REQ_MAX 1024
#define QUERY_RESP_MAX 1024
#define QUERY_BACKOFF_MIN_MS 100
#define QUERY_BACKOFF_MAX_MS 2000

/* 线程内状态：连接、退避、seq。MediaProvider 的 binder 线程池是固定的一批线程，
 * 每线程持有一条查询连接即可（daemon 侧上限 8 条连接，超出会回 busy=1）。 */
static __thread int t_query_fd = -1;
static __thread int64_t t_query_backoff_until_ms = 0;
static __thread int t_query_backoff_ms = 0;
static __thread uint64_t t_query_seq = 0;

static int64_t nsp_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void nsp_query_close(void) {
    if (t_query_fd >= 0) {
        close(t_query_fd);
        t_query_fd = -1;
    }
}

static int nsp_query_connect(void) {
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    const char *name = QUERY_SOCKET;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, strlen(name));
    socklen_t len = (socklen_t) (offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name));
    if (connect(fd, (struct sockaddr *) &addr, len) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/* 路径里出现引号/反斜杠/控制字符时请求会变成非法 JSON —— 先转义再拼。 */
static int nsp_json_escape(char *dst, size_t cap, const char *src) {
    size_t n = 0;
    for (const unsigned char *p = (const unsigned char *) src; *p; p++) {
        unsigned char c = *p;
        const char *esc = NULL;
        char tmp[8];
        switch (c) {
            case '"': esc = "\\\""; break;
            case '\\': esc = "\\\\"; break;
            case '\n': esc = "\\n"; break;
            case '\r': esc = "\\r"; break;
            case '\t': esc = "\\t"; break;
            default:
                if (c < 0x20) {
                    snprintf(tmp, sizeof tmp, "\\u%04x", c);
                    esc = tmp;
                }
        }
        size_t need = esc ? strlen(esc) : 1;
        if (n + need + 1 > cap) return -1;
        if (esc) {
            memcpy(dst + n, esc, need);
            n += need;
        } else {
            dst[n++] = (char) c;
        }
    }
    dst[n] = '\0';
    return (int) n;
}

JNIEXPORT jstring JNICALL
Java_me_gm_cleaner_plugin_xposed_NativeQueryBridge_nativeQuery(
        JNIEnv *env, jclass clazz, jstring jspath, jint uid, jint timeout_ms) {
    (void) clazz;
    if (jspath == NULL) return NULL;
    const char *spath = (*env)->GetStringUTFChars(env, jspath, NULL);
    if (spath == NULL) return NULL;

    jstring result = NULL;
    char req[QUERY_REQ_MAX];
    char esc[QUERY_REQ_MAX / 2];
    char resp[QUERY_RESP_MAX];

    int64_t now = nsp_now_ms();
    if (now < t_query_backoff_until_ms) goto done;
    if (nsp_json_escape(esc, sizeof esc, spath) < 0) goto done;

    if (t_query_fd < 0) {
        t_query_fd = nsp_query_connect();
        if (t_query_fd < 0) {
            /* 连不上（daemon 未启动 / 开关关闭 / 白名单拒绝）：指数退避，期间直接走本地降级 */
            t_query_backoff_ms = t_query_backoff_ms <= 0
                                 ? QUERY_BACKOFF_MIN_MS
                                 : (t_query_backoff_ms * 2 > QUERY_BACKOFF_MAX_MS
                                    ? QUERY_BACKOFF_MAX_MS : t_query_backoff_ms * 2);
            t_query_backoff_until_ms = now + t_query_backoff_ms;
            LOGD("query: connect failed, backoff %d ms", t_query_backoff_ms);
            goto done;
        }
        t_query_backoff_ms = 0;
        t_query_backoff_until_ms = 0;
    }

    unsigned long long seq = ++t_query_seq;
    int len = snprintf(req, sizeof req,
                       "{\"cmd\":\"QUERY\",\"v\":1,\"spath\":\"%s\",\"uid\":%d,\"seq\":%llu}\n",
                       esc, (int) uid, seq);
    if (len <= 0 || len >= (int) sizeof req) {
        nsp_query_close();
        goto done;
    }
    if (send(t_query_fd, req, (size_t) len, MSG_NOSIGNAL) != len) {
        LOGD("query: send failed: %s", strerror(errno));
        nsp_query_close();
        goto done;
    }

    struct pollfd p = { .fd = t_query_fd, .events = POLLIN, .revents = 0 };
    int pr = poll(&p, 1, timeout_ms > 0 ? timeout_ms : 2);
    if (pr <= 0) {
        /* 超时必须断开：迟到的响应会让下一条请求读错结果 */
        LOGD("query: poll timeout (%d ms)", timeout_ms);
        nsp_query_close();
        goto done;
    }

    ssize_t r = recv(t_query_fd, resp, sizeof resp - 1, 0);
    if (r <= 0) {
        LOGD("query: recv failed: %s", strerror(errno));
        nsp_query_close();
        goto done;
    }
    resp[r] = '\0';

    /* seq 回显校验：不匹配说明读到的是上一次超时请求的响应 */
    char seq_pat[40];
    snprintf(seq_pat, sizeof seq_pat, "\"seq\":%llu", seq);
    if (strstr(resp, seq_pat) == NULL) {
        LOGD("query: seq mismatch, dropping connection");
        nsp_query_close();
        goto done;
    }
    result = (*env)->NewStringUTF(env, resp);

done:
    (*env)->ReleaseStringUTFChars(env, jspath, spath);
    return result;
}

/* ─── FUSE 事件订阅（nsp_fs_events，FUSE-EVENTS.md v5 §3） ───
 * 语义是「阻塞订阅」：Kotlin 侧起一条专用线程调用，本函数在整条线程生命周期内
 * 收事件并通过回调交给 Kotlin；stop 时置位并关闭 socket 打断 poll。
 *
 * 三个必须做对的细节：
 * 1) 客户端地址是**抽象**命名空间（sun_path[0]='\0'），reply 字段必须与它一致，
 *    否则 daemon sendto 会 ENOTCONN，订阅者永远收不到事件；
 * 2) daemon 每 5s 发一次 ping，15s 收不到任何帧就重发 SUBSCRIBE（daemon 侧订阅
 *    TTL 60s，且被踢掉后不会主动通知）；
 * 3) 帧按 **byte[]** 交给 Kotlin：NewStringUTF 期待 modified UTF-8，路径里的 4 字节
 *    序列（emoji 文件名）会被解成替换字符，事件路径就废了。
 */
#define EVENTS_SOCKET "nsp_fs_events"
#define EVENTS_RECEIVE_MAX 2048
#define EVENTS_SUBSCRIBE_MAX 512
#define EVENTS_RESUBSCRIBE_MS 15000

static int g_events_running = 0; /* use __atomic_* for cross-thread access */
static int g_events_sock = -1;   /* for interrupt by nativeStopEvents */
static int g_events_counter = 0; /* unique reply address on rapid restart */

static jclass g_on_fuse_event_class = NULL;
static jmethodID g_on_fuse_event_mid = NULL;
static jmethodID g_on_fuse_event_error_mid = NULL;

static void events_dispatch_bytes(JNIEnv *env, jobject cb, const char *data, size_t len) {
    if (g_on_fuse_event_mid == NULL) return;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize) len);
    if (arr == NULL) return;
    (*env)->SetByteArrayRegion(env, arr, 0, (jsize) len, (const jbyte *) data);
    (*env)->CallVoidMethod(env, cb, g_on_fuse_event_mid, arr);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    (*env)->DeleteLocalRef(env, arr);
}

static void events_dispatch_error(JNIEnv *env, jobject cb, const char *msg) {
    if (g_on_fuse_event_error_mid == NULL) return;
    jstring js = (*env)->NewStringUTF(env, msg);
    if (js == NULL) return;
    (*env)->CallVoidMethod(env, cb, g_on_fuse_event_error_mid, js);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    (*env)->DeleteLocalRef(env, js);
}

JNIEXPORT void JNICALL
Java_me_gm_cleaner_plugin_xposed_NativeEventBridge_nativeSubscribeEvents(
        JNIEnv *env, jclass clazz, jobject listener) {
    (void) clazz;
    if (listener == NULL) return;
    if (__sync_lock_test_and_set(&g_events_running, 1)) {
        LOGD("events: already subscribed");
        return;
    }
    jobject cb = (*env)->NewGlobalRef(env, listener);
    if (cb == NULL) {
        __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
        return;
    }
    if (g_on_fuse_event_class == NULL) {
        jclass local = (*env)->FindClass(env, "me/gm/cleaner/plugin/xposed/OnFuseEventListener");
        if (local == NULL) {
            LOGE("events: FindClass OnFuseEventListener failed");
            (*env)->DeleteGlobalRef(env, cb);
            __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
            return;
        }
        g_on_fuse_event_class = (jclass) (*env)->NewGlobalRef(env, local);
        g_on_fuse_event_mid = (*env)->GetMethodID(env, g_on_fuse_event_class, "onFuseEvent", "([B)V");
        g_on_fuse_event_error_mid = (*env)->GetMethodID(env, g_on_fuse_event_class,
                                                        "onFuseEventError", "(Ljava/lang/String;)V");
        (*env)->DeleteLocalRef(env, local);
        if (g_on_fuse_event_mid == NULL) {
            LOGE("events: GetMethodID onFuseEvent failed");
            (*env)->DeleteGlobalRef(env, cb);
            __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
            return;
        }
    }

    int sock = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (sock < 0) {
        LOGE("events: socket failed: %s", strerror(errno));
        (*env)->DeleteGlobalRef(env, cb);
        __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
        return;
    }
    __atomic_store_n(&g_events_sock, sock, __ATOMIC_RELEASE);

    char reply[80];
    snprintf(reply, sizeof reply, "nsp_fs_events.%d.%d", (int) getpid(),
             __sync_fetch_and_add(&g_events_counter, 1));

    struct sockaddr_un local;
    memset(&local, 0, sizeof local);
    local.sun_family = AF_UNIX;
    local.sun_path[0] = '\0';
    snprintf(local.sun_path + 1, sizeof local.sun_path - 2, "%s", reply);
    socklen_t local_len = (socklen_t) (offsetof(struct sockaddr_un, sun_path) + 1 +
                                       strlen(local.sun_path + 1));
    if (bind(sock, (struct sockaddr *) &local, local_len) < 0) {
        LOGE("events: bind failed: %s", strerror(errno));
        close(sock);
        __atomic_store_n(&g_events_sock, -1, __ATOMIC_RELEASE);
        (*env)->DeleteGlobalRef(env, cb);
        __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
        return;
    }

    struct sockaddr_un dest;
    memset(&dest, 0, sizeof dest);
    dest.sun_family = AF_UNIX;
    dest.sun_path[0] = '\0';
    strncpy(dest.sun_path + 1, EVENTS_SOCKET, sizeof dest.sun_path - 2);
    socklen_t dest_len = (socklen_t) (offsetof(struct sockaddr_un, sun_path) + 1 +
                                      strlen(EVENTS_SOCKET));

    char sub[EVENTS_SUBSCRIBE_MAX];
    int sub_len = snprintf(sub, sizeof sub,
                           "{\"cmd\":\"SUBSCRIBE\",\"reply\":\"%s\","
                           "\"filter\":{\"types\":[\"write_done\",\"write_denied\","
                           "\"media_refresh\"]}}\n",
                           reply);
    if (sub_len <= 0 || sub_len >= (int) sizeof sub) {
        LOGE("events: subscribe frame too long");
        close(sock);
        __atomic_store_n(&g_events_sock, -1, __ATOMIC_RELEASE);
        (*env)->DeleteGlobalRef(env, cb);
        __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
        return;
    }

    int64_t last_frame_ms = nsp_now_ms();
    int send_fail_logged = 0;
    if (sendto(sock, sub, (size_t) sub_len, MSG_NOSIGNAL, (struct sockaddr *) &dest, dest_len) < 0) {
        /* daemon 没起 / [GLOBAL] FUSE_EVENTS OFF：不刷日志，重订时再试 */
        LOGD("events: subscribe sendto failed: %s", strerror(errno));
    } else {
        LOGD("events: subscribed as %s", reply);
    }

    while (__atomic_load_n(&g_events_running, __ATOMIC_ACQUIRE)) {
        struct pollfd p = { .fd = sock, .events = POLLIN, .revents = 0 };
        int pr = poll(&p, 1, 1000);
        int64_t now = nsp_now_ms();
        if (pr < 0 && errno != EINTR) {
            LOGD("events: poll failed: %s", strerror(errno));
            break;
        }
        if (pr > 0 && (p.revents & POLLIN)) {
            char buf[EVENTS_RECEIVE_MAX];
            ssize_t n = recv(sock, buf, sizeof buf - 1, 0);
            if (n > 0) {
                last_frame_ms = now;
                events_dispatch_bytes(env, cb, buf, (size_t) n);
            } else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                LOGD("events: recv failed: %s", strerror(errno));
                break;
            }
        }
        if (now - last_frame_ms >= EVENTS_RESUBSCRIBE_MS) {
            last_frame_ms = now;
            if (sendto(sock, sub, (size_t) sub_len, MSG_NOSIGNAL, (struct sockaddr *) &dest,
                       dest_len) < 0) {
                if (!send_fail_logged) {
                    LOGD("events: resubscribe failed: %s (daemon 未启动或 FUSE_EVENTS OFF)",
                         strerror(errno));
                    send_fail_logged = 1;
                }
            } else if (send_fail_logged) {
                send_fail_logged = 0;
                LOGD("events: resubscribed");
            }
        }
    }

    int old_sock = __atomic_exchange_n(&g_events_sock, -1, __ATOMIC_ACQ_REL);
    if (old_sock >= 0) close(old_sock);
    (*env)->DeleteGlobalRef(env, cb);
    __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
    LOGD("events: subscriber stopped");
}

JNIEXPORT void JNICALL
Java_me_gm_cleaner_plugin_xposed_NativeEventBridge_nativeStopEvents(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    __atomic_store_n(&g_events_running, 0, __ATOMIC_RELEASE);
    int fd = __atomic_exchange_n(&g_events_sock, -1, __ATOMIC_ACQ_REL);
    if (fd >= 0) close(fd); /* 从别的线程关闭：poll 立刻返回 EBADF，够用 */
}
