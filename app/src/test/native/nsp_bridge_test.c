/* Linux host: from app/src/test/native with JAVA_HOME set, run
 * cc -std=gnu11 -pthread -I. -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
 *    -Wno-incompatible-pointer-types nsp_bridge_test.c -o /tmp/nsp_test && /tmp/nsp_test
 * The desktop JDK declares AttachCurrentThread's second parameter as void **.
 */
#define _GNU_SOURCE
#include <assert.h>
#include <pthread.h>
#include <stdint.h>
#include "../../main/jni/nsp_bridge.c"

#define query Java_me_gm_cleaner_plugin_xposed_NativeQueryBridge_nativeQuery
#define subscribe Java_me_gm_cleaner_plugin_xposed_NativeEventBridge_nativeSubscribeEvents
#define stop Java_me_gm_cleaner_plugin_xposed_NativeEventBridge_nativeStopEvents

static const char *get_chars(JNIEnv *e, jstring s, jboolean *copy) { return (const char *)s; }
static void release_chars(JNIEnv *e, jstring s, const char *p) {}
static jstring make_string(JNIEnv *e, const char *s) { return (jstring)strdup(s); }
static jobject retain(JNIEnv *e, jobject o) { return o; }
static void drop(JNIEnv *e, jobject o) {}
static jclass find_class(JNIEnv *e, const char *name) { return (jclass)name; }
static jmethodID method(JNIEnv *e, jclass c, const char *name, const char *sig) {
    return (jmethodID)name;
}
static jobject current(JNIEnv *e, jclass c, jmethodID m, ...) { return c; }
static jboolean cancelled;
static jboolean interrupted(JNIEnv *e, jobject o, jmethodID m, ...) { return cancelled; }
static jboolean no_exception(JNIEnv *e) { return JNI_FALSE; }
static const struct JNINativeInterface_ functions = {
    .GetStringUTFChars = get_chars, .ReleaseStringUTFChars = release_chars,
    .NewStringUTF = make_string, .FindClass = find_class, .GetMethodID = method,
    .NewGlobalRef = retain, .DeleteGlobalRef = drop, .DeleteLocalRef = drop,
    .GetStaticMethodID = method, .CallStaticObjectMethod = current,
    .CallBooleanMethod = interrupted, .ExceptionCheck = no_exception,
};
static JNIEnv env = &functions;

static double now_ms(void) {
    struct timespec ts;
    assert(clock_gettime(CLOCK_MONOTONIC, &ts) == 0);
    return ts.tv_sec * 1000.0 + ts.tv_nsec / 1e6;
}

static int server(int type, const char *name) {
    int fd = socket(AF_UNIX, type, 0);
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    strcpy(addr.sun_path + 1, name);
    assert(bind(fd, (struct sockaddr *)&addr,
                offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name)) == 0);
    return fd;
}

static void *late_accept(void *arg) {
    usleep(50000);
    int peer = accept(*(int *)arg, NULL, NULL);
    assert(peer >= 0);
    close(peer);
    return NULL;
}

static void *worker(void *arg) {
    subscribe(&env, NULL, (jobject)arg);
    return NULL;
}

static void test_query_io(void) {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK, 0, pair) == 0);
    t_query_fd = pair[0];
    const char reply[] = "{\"seq\":1,\"ok\":1}";
    assert(send(pair[1], reply, sizeof reply - 1, 0) == sizeof reply - 1);
    jstring result = query(&env, NULL, (jstring)"/file", 10001, 100);
    assert(result && strcmp((char *)result, reply) == 0);
    free(result);
    char req[QUERY_REQ_MAX] = {0};
    assert(recv(pair[1], req, sizeof req, 0) > 0 && strstr(req, "\"seq\":1"));
    double start = now_ms();
    assert(query(&env, NULL, (jstring)"/file", 10001, 2) == NULL);
    double silent_ms = now_ms() - start;
    assert(t_query_fd == -1 && silent_ms >= 1 && silent_ms < 25);
    close(pair[1]);

    assert(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK, 0, pair) == 0);
    t_query_fd = pair[0];
    while (send(pair[0], req, sizeof req, 0) > 0) {}
    assert(errno == EAGAIN);
    start = now_ms();
    assert(query(&env, NULL, (jstring)"/file", 10001, 2) == NULL);
    double send_ms = now_ms() - start;
    assert(t_query_fd == -1 && send_ms >= 1 && send_ms < 25);
    close(pair[1]);
    fprintf(stderr, "silent peer: %.3f ms, full send buffer: %.3f ms\n", silent_ms, send_ms);
}

int main(void) {
    alarm(5);
    test_query_io();
    pthread_t thread;
    int fd = server(SOCK_SEQPACKET, QUERY_SOCKET);
    assert(listen(fd, 0) == 0);
    int queued = nsp_query_connect();
    assert(queued >= 0);
    assert(pthread_create(&thread, NULL, late_accept, &fd) == 0);
    double start = now_ms();
    assert(query(&env, NULL, (jstring)"/file", 10001, 2) == NULL);
    double full_ms = now_ms() - start;
    assert(t_query_fd == -1);
    assert(pthread_join(thread, NULL) == 0);
    close(queued);
    close(fd);
    fprintf(stderr, "full backlog, 2ms budget: %.3f ms\n", full_ms);

    fd = server(SOCK_DGRAM, EVENTS_SOCKET);
    assert(pthread_create(&thread, NULL, worker, &fd) == 0);
    char frame[EVENTS_SUBSCRIBE_MAX];
    assert(recv(fd, frame, sizeof frame, 0) > 0);
    /* A concurrent subscribe must return without replacing the active worker. */
    subscribe(&env, NULL, (jobject)&fd);
    assert(recv(fd, frame, sizeof frame, MSG_DONTWAIT) == -1 && errno == EAGAIN);
    usleep(10000);
    start = now_ms();
    stop(&env, NULL);
    assert(pthread_join(thread, NULL) == 0);
    double stop_ms = now_ms() - start;
    cancelled = JNI_TRUE;
    subscribe(&env, NULL, (jobject)&fd);
    assert(recv(fd, frame, sizeof frame, MSG_DONTWAIT) == -1 && errno == EAGAIN);
    cancelled = JNI_FALSE;
    for (int i = 0; i < 100; i++) {
        assert(pthread_create(&thread, NULL, worker, &fd) == 0);
        assert(recv(fd, frame, sizeof frame, 0) > 0);
        stop(&env, NULL);
        stop(&env, NULL);
        assert(pthread_join(thread, NULL) == 0);
    }
    close(fd);
    fprintf(stderr, "stop while polling: %.3f ms\n", stop_ms);
    assert(full_ms < 25 && stop_ms < 250);
}
