/*
 * LanLink 局域网快传 —— 原生传输内核
 *
 * 设计要点：
 *  - UDP 广播发现（8989），2s 心跳，6s 超时下线
 *  - TCP 直连传输（8988），一次连接可连续传输多个文件/文本
 *  - 全链路 SHA-256 完整性校验，接收端先写 .part 再原子 rename
 *  - 前后台统一：服务端 socket 由前台 Service 持有，Kotlin 侧生命周期托管
 *  - 全程超时保护、帧长度上限、路径净化、磁盘空间预检、并发上限
 */
#include <jni.h>
#include <android/log.h>

#include <arpa/inet.h>
#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/time.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include "sha256.h"
#include "aes.h"

#define TAG "LanLinkNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define PROTO_ID      "LANLINK1"
#define DEFAULT_PORT  8988
#define DISCOVERY_PORT 8989
#define MAX_LINE      65536
#define MAX_RESUME   40      /* 传输中途断开的最大续传次数：抖动网络下 12 次太容易用完 */
#define RESUME_WINDOW_MS (10 * 60 * 1000)  /* 断网后最多等这么久，够 Wi-Fi 重连 */
#define CONNECT_FAIL_MAX 600 /* 纯粹连不上（网络没恢复）不计入续传次数 */
#define THROTTLE_BYTES (16 * 1024 * 1024)   /* 每发这么多字节歇一下，给驱动留喘息 */

#define IO_CHUNK      (64 * 1024)
#define MAX_CONN       8
#define MAX_PEERS      32
#define MAX_TASKS      64
#define PEER_TIMEOUT_MS 7000
#define SOCK_TIMEOUT_S      60   /* 收超时：给 Wi-Fi 抖动留窗口 */
#define SOCK_SND_TIMEOUT_S  15   /* 发超时：发不出去就是真断 */
#define IDLE_LIMIT_MS   180000   /* 连续这么多毫秒没有字节才判定真断 */

/* ------------------------------------------------------------------ */
/* 基础工具                                                            */
/* ------------------------------------------------------------------ */

static int64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void set_common_sockopt(int fd)
{
    int one = 1;
    struct timeval tv;
    int bufsz = 512 * 1024;

    setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &one, sizeof(one));
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    /* 默认 keepalive 要 2 小时才动手，Wi-Fi 掉了的对端会一直占着连接；
     * 收紧到 60 秒空闲 + 10 秒间隔 × 3 次，约 90 秒内能被内核断定死 */
    {
        int idle = 60, intvl = 10, cnt = 3;
        setsockopt(fd, IPPROTO_TCP, TCP_KEEPIDLE, &idle, sizeof(idle));
        setsockopt(fd, IPPROTO_TCP, TCP_KEEPINTVL, &intvl, sizeof(intvl));
        setsockopt(fd, IPPROTO_TCP, TCP_KEEPCNT, &cnt, sizeof(cnt));
    }
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &bufsz, sizeof(bufsz));
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &bufsz, sizeof(bufsz));

    /* 收：慢一点没关系，抖动不该被判死；发：卡住就是真断了，早点失败好重连 */
    tv.tv_sec = SOCK_TIMEOUT_S;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    tv.tv_sec = SOCK_SND_TIMEOUT_S;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
}

static int send_all(int fd, const void *data, size_t len)
{
    const uint8_t *p = (const uint8_t *)data;
    size_t off = 0;
    while (off < len) {
        ssize_t n = send(fd, p + off, len - off, MSG_NOSIGNAL);
        if (n > 0) {
            off += (size_t)n;
            continue;
        }
        if (n < 0 && (errno == EINTR)) {
            continue;
        }
        return -1;
    }
    return 0;
}

static int send_str(int fd, const char *s)
{
    return send_all(fd, s, strlen(s));
}

/* 本地文件写入（send_all 只能用于 socket） */
static int write_all(int fd, const void *data, size_t len)
{
    const uint8_t *p = (const uint8_t *)data;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n > 0) {
            off += (size_t)n;
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        return -1;
    }
    return 0;
}

/* 读一行（\n 结尾）。返回长度；-1 断开、-2 出错、-3 行过长、-4 本轮读超时 */
static int read_line(int fd, char *buf, size_t max)
{
    size_t n = 0;
    int overflow = 0;
    for (;;) {
        char c;
        ssize_t r = recv(fd, &c, 1, 0);
        if (r == 0) {
            if (overflow) return -3;
            return n > 0 ? (int)n : -1;
        }
        if (r < 0) {
            if (errno == EINTR) continue;
            /* -4：本轮没等到数据，不等于对端已断，交给调用方决定继续等还是放弃 */
            if (errno == EAGAIN || errno == EWOULDBLOCK) return -4;
            return -2;
        }
        if (c == '\n') {
            if (n > 0 && buf[n - 1] == '\r') n--;
            buf[n] = 0;
            return overflow ? -3 : (int)n;
        }
        if (n + 1 < max) {
            buf[n++] = c;
        } else {
            /* 超长行：继续读到换行为止并丢弃，绝不静默截断 */
            overflow = 1;
        }
    }
}

/* ---- base64（用于设备名/文件名/文本，避免分隔符冲突） ---- */

static const char B64C[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static char *b64_encode(const char *in, size_t len)
{
    size_t outlen = (len + 2) / 3 * 4 + 1;
    char *out = (char *)malloc(outlen);
    if (!out) return NULL;
    size_t o = 0;
    for (size_t i = 0; i < len; i += 3) {
        uint32_t v = ((uint32_t)(uint8_t)in[i]) << 16;
        int rem = (int)(len - i);
        if (rem > 1) v |= ((uint32_t)(uint8_t)in[i + 1]) << 8;
        if (rem > 2) v |= (uint32_t)(uint8_t)in[i + 2];
        out[o++] = B64C[(v >> 18) & 0x3f];
        out[o++] = B64C[(v >> 12) & 0x3f];
        out[o++] = rem > 1 ? B64C[(v >> 6) & 0x3f] : '=';
        out[o++] = rem > 2 ? B64C[v & 0x3f] : '=';
    }
    out[o] = 0;
    return out;
}

static int b64_val(char c)
{
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

static uint8_t *b64_decode(const char *in, size_t *outlen)
{
    size_t len = strlen(in);
    uint8_t *out = (uint8_t *)malloc(len / 4 * 3 + 4);
    if (!out) return NULL;
    size_t o = 0;
    uint32_t acc = 0;
    int bits = 0;
    for (size_t i = 0; i < len; i++) {
        if (in[i] == '=' || in[i] == '\n' || in[i] == '\r') continue;
        int v = b64_val(in[i]);
        if (v < 0) { free(out); return NULL; }
        acc = (acc << 6) | (uint32_t)v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out[o++] = (uint8_t)((acc >> bits) & 0xff);
        }
    }
    *outlen = o;
    return out;
}

/* 文件名净化：取 basename、去掉控制字符与危险字符、限长 */
static void sanitize_name(const char *in, char *out, size_t outsz)
{
    const char *base = in;
    for (const char *p = in; *p; p++) {
        if (*p == '/' || *p == '\\') base = p + 1;
    }
    size_t o = 0;
    while (*base && o + 1 < outsz) {
        unsigned char c = (unsigned char)*base++;
        if (c < 0x20 || c == 0x7f) continue;
        if (strchr("\\/:*?\"<>|", c)) c = '_';
        out[o++] = (char)c;
    }
    out[o] = 0;
    /* 去掉开头/结尾的点与空格（避免隐藏文件与 Windows 兼容问题） */
    char *s = out;
    while (*s == '.' || *s == ' ') s++;
    size_t l = strlen(s);
    while (l > 0 && (s[l - 1] == '.' || s[l - 1] == ' ')) s[--l] = 0;
    if (l == 0) {
        snprintf(out, outsz, "file");
    } else if (s != out) {
        memmove(out, s, l + 1);
    }
}

static void mkdirs(const char *path)
{
    char tmp[1024];
    snprintf(tmp, sizeof(tmp), "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = 0;
            mkdir(tmp, 0770);
            *p = '/';
        }
    }
    mkdir(tmp, 0770);
}

static uint64_t free_bytes(const char *dir)
{
    struct statvfs st;
    if (statvfs(dir, &st) != 0) return UINT64_MAX;
    return (uint64_t)st.f_bavail * (uint64_t)st.f_frsize;
}

/* 生成不覆盖的目标路径 */
static void unique_path(const char *dir, const char *name, char *out, size_t outsz)
{
    snprintf(out, outsz, "%s/%s", dir, name);
    if (access(out, F_OK) != 0) return;

    const char *dot = strrchr(name, '.');
    int has_ext = dot && dot != name && strlen(dot) <= 12;
    char stem[256], ext[32];
    if (has_ext) {
        size_t sl = (size_t)(dot - name);
        if (sl >= sizeof(stem)) sl = sizeof(stem) - 1;
        memcpy(stem, name, sl);
        stem[sl] = 0;
        snprintf(ext, sizeof(ext), "%s", dot);
    } else {
        snprintf(stem, sizeof(stem), "%s", name);
        ext[0] = 0;
    }
    for (int i = 1; i < 1000; i++) {
        snprintf(out, outsz, "%s/%s (%d)%s", dir, stem, i, ext);
        if (access(out, F_OK) != 0) return;
    }
}

/* ------------------------------------------------------------------ */
/* 断点续传：part 用「文件名+大小」派生的稳定 key 命名，重连后能认回       */
/* ------------------------------------------------------------------ */

#define SNAP_MAGIC 0x4C4C5331u   /* 'LLS1' */
#define SNAP_VER 1

typedef struct {
    uint32_t magic;
    int32_t ver;
    int64_t size;      /* 目标文件总大小，防止拿错尺寸的快照 */
    int64_t offset;    /* 快照对应的已收字节数 */
    char key[17];      /* 续传 key，防止同名同大小不同文件串味 */
    char pad[7];
    ll_sha256_ctx ctx;
} ll_sha_snap;

/* 兜底 key：仅当对端没带 key 时用来命名分片，这种情况一律不续传 */
static void resume_key3(const char *name, int64_t size, int64_t mtime, char out[17]);

static void resume_key(const char *name, int64_t size, char out[17])
{
    resume_key3(name, size, 0, out);
}

/* 带修改时间的 key：同名同大小但内容不同（换过文件）不会被错误续上 */
static void resume_key3(const char *name, int64_t size, int64_t mtime, char out[17])
{
    char tmp[600];
    snprintf(tmp, sizeof(tmp), "%s|%lld|%lld", name, (long long)size, (long long)mtime);
    ll_sha256_ctx c;
    uint8_t d[32];
    ll_sha256_init(&c);
    ll_sha256_update(&c, tmp, strlen(tmp));
    ll_sha256_final(&c, d);
    for (int i = 0; i < 8; i++) snprintf(out + i * 2, 3, "%02x", d[i]);
    out[16] = 0;
}

/* 以 .part 结尾，Kotlin 侧的历史文件列表会自动忽略 */
static void part_paths(const char *dir, const char *key, int64_t size,
                       char *part, size_t ps, char *snap, size_t ss)
{
    snprintf(part, ps, "%s/.llpart_%s_%lld.part", dir, key, (long long)size);
    snprintf(snap, ss, "%s.sha", part);
}

/* sha 中间状态落盘：续传时不必重算已收部分 */
static void sha_save(const char *path, const char *key, int64_t size,
                     int64_t offset, const ll_sha256_ctx *ctx)
{
    int f = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0660);
    if (f < 0) return;
    ll_sha_snap snap;
    memset(&snap, 0, sizeof(snap));
    snap.magic = SNAP_MAGIC;
    snap.ver = SNAP_VER;
    snap.size = size;
    snap.offset = offset;
    snprintf(snap.key, sizeof(snap.key), "%s", key ? key : "");
    snap.ctx = *ctx;
    ssize_t n = write(f, &snap, sizeof(snap));
    (void)n;
    close(f);
}

/* 成功返回快照覆盖到的字节数（>=0），不可用返回 -1 */
static int64_t sha_load(const char *path, const char *key, int64_t size,
                        int64_t offset, ll_sha256_ctx *ctx)
{
    int f = open(path, O_RDONLY);
    if (f < 0) return -1;
    ll_sha_snap snap;
    ssize_t n = read(f, &snap, sizeof(snap));
    close(f);
    if (n != (ssize_t)sizeof(snap)) return -1;
    if (snap.magic != SNAP_MAGIC || snap.ver != SNAP_VER) return -1;
    if (snap.size != size) return -1;
    if (snap.offset < 0 || snap.offset > offset) return -1;
    if (key && strcmp(snap.key, key) != 0) return -1;
    *ctx = snap.ctx;
    return snap.offset;
}

/* 启动时清掉 24 小时没动过的半截文件，避免长期占盘 */
static void clean_stale_parts(const char *dir)
{
    DIR *d = opendir(dir);
    if (!d) return;
    struct dirent *e;
    time_t now = time(NULL);
    while ((e = readdir(d)) != NULL) {
        if (strncmp(e->d_name, ".llpart_", 8) != 0) continue;
        char p[1200];
        snprintf(p, sizeof(p), "%s/%s", dir, e->d_name);
        struct stat st;
        if (stat(p, &st) != 0) continue;
        if (now - st.st_mtime > 24 * 3600) {
            char sp[1240];
            snprintf(sp, sizeof(sp), "%s.sha", p);
            unlink(sp);
            unlink(p);
        }
    }
    closedir(d);
}

/* 同一 key 的多轮续传复用同一个任务 id，UI 上不会堆出一串失败记录 */
#define MAX_RESUME_KEYS 32
typedef struct {
    char key[17];
    jlong id;
    int used;
} resume_slot;
static resume_slot g_resume_slots[MAX_RESUME_KEYS];
static pthread_mutex_t g_resume_lock = PTHREAD_MUTEX_INITIALIZER;

static jlong resume_id_get(const char *key)
{
    jlong id = 0;
    pthread_mutex_lock(&g_resume_lock);
    for (int i = 0; i < MAX_RESUME_KEYS; i++) {
        if (g_resume_slots[i].used && strcmp(g_resume_slots[i].key, key) == 0) {
            id = g_resume_slots[i].id;
            break;
        }
    }
    pthread_mutex_unlock(&g_resume_lock);
    return id;
}

static void resume_id_put(const char *key, jlong id)
{
    pthread_mutex_lock(&g_resume_lock);
    int empty = -1;
    for (int i = 0; i < MAX_RESUME_KEYS; i++) {
        if (g_resume_slots[i].used && strcmp(g_resume_slots[i].key, key) == 0) {
            g_resume_slots[i].id = id;
            pthread_mutex_unlock(&g_resume_lock);
            return;
        }
        if (!g_resume_slots[i].used && empty < 0) empty = i;
    }
    if (empty >= 0) {
        g_resume_slots[empty].used = 1;
        snprintf(g_resume_slots[empty].key, sizeof(g_resume_slots[empty].key), "%s", key);
        g_resume_slots[empty].id = id;
    }
    pthread_mutex_unlock(&g_resume_lock);
}

static void resume_id_drop(const char *key)
{
    pthread_mutex_lock(&g_resume_lock);
    for (int i = 0; i < MAX_RESUME_KEYS; i++) {
        if (g_resume_slots[i].used && strcmp(g_resume_slots[i].key, key) == 0) {
            g_resume_slots[i].used = 0;
            break;
        }
    }
    pthread_mutex_unlock(&g_resume_lock);
}

/* 读 part 的 [from, to) 喂给 sha：快照存在时只补中间那一小段 */
static void sha_feed_fd_range(int fd, int64_t from, int64_t to, ll_sha256_ctx *ctx)
{
    uint8_t *buf = (uint8_t *)malloc(256 * 1024);
    if (!buf) return;
    if (lseek(fd, from, SEEK_SET) != from) {
        free(buf);
        return;
    }
    int64_t left = to - from;
    while (left > 0) {
        size_t want = left > 256 * 1024 ? 256 * 1024 : (size_t)left;
        ssize_t r = read(fd, buf, want);
        if (r <= 0) break;
        ll_sha256_update(ctx, buf, (size_t)r);
        left -= r;
    }
    free(buf);
}

/* ------------------------------------------------------------------ */
/* 任务（用于进度回调与取消）                                           */
/* ------------------------------------------------------------------ */

typedef struct {
    jlong id;
    volatile int cancelled;
    volatile int active;
} ll_task;

static ll_task g_tasks[MAX_TASKS];
static pthread_mutex_t g_task_lock = PTHREAD_MUTEX_INITIALIZER;
static jlong g_next_task_id = 1;

static jlong task_new(void)
{
    pthread_mutex_lock(&g_task_lock);
    jlong id = g_next_task_id++;
    for (int i = 0; i < MAX_TASKS; i++) {
        if (!g_tasks[i].active) {
            g_tasks[i].id = id;
            g_tasks[i].cancelled = 0;
            g_tasks[i].active = 1;
            pthread_mutex_unlock(&g_task_lock);
            return id;
        }
    }
    pthread_mutex_unlock(&g_task_lock);
    return id; /* 任务表满：仍返回 id，只是不可取消 */
}

static ll_task *task_find(jlong id)
{
    for (int i = 0; i < MAX_TASKS; i++) {
        if (g_tasks[i].active && g_tasks[i].id == id) return &g_tasks[i];
    }
    return NULL;
}

/* 由 Kotlin 侧预先分配 id（发送任务），这里登记以便取消 */
static void task_register(jlong id)
{
    pthread_mutex_lock(&g_task_lock);
    for (int i = 0; i < MAX_TASKS; i++) {
        if (g_tasks[i].active && g_tasks[i].id == id) {
            g_tasks[i].cancelled = 0;
            pthread_mutex_unlock(&g_task_lock);
            return;
        }
    }
    for (int i = 0; i < MAX_TASKS; i++) {
        if (!g_tasks[i].active) {
            g_tasks[i].id = id;
            g_tasks[i].cancelled = 0;
            g_tasks[i].active = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_task_lock);
}

static void task_done(jlong id)
{
    pthread_mutex_lock(&g_task_lock);
    for (int i = 0; i < MAX_TASKS; i++) {
        if (g_tasks[i].active && g_tasks[i].id == id) g_tasks[i].active = 0;
    }
    pthread_mutex_unlock(&g_task_lock);
}

/* ------------------------------------------------------------------ */
/* JNI 回调                                                            */
/* ------------------------------------------------------------------ */

static JavaVM *g_vm;
/* Java 侧抛异常后必须 Clear，否则后续所有 JNI 调用都会被这个挂起异常顶掉 */
#define CB_GUARD(env) do {                                     \
        if ((*env)->ExceptionCheck(env)) {                     \
            (*env)->ExceptionDescribe(env);                    \
            (*env)->ExceptionClear(env);                       \
        }                                                      \
    } while (0)

static jobject g_cb;
static jmethodID m_peer, m_peer_lost, m_server, m_incoming, m_progress,
                 m_received, m_error, m_text, m_retry;

/* 回调进 Java 后必须检查并清除异常：JNI 里挂着未处理的异常时，
 * 后面所有 JNI 调用都会失败，表现为回调"静默失效"甚至进程崩掉。 */
static void cb_check_exc(JNIEnv *env)
{
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        LOGW("callback threw, cleared");
    }
}

static JNIEnv *get_env(int *attached)
{
    JNIEnv *env = NULL;
    *attached = 0;
    if (!g_vm) return NULL;
    jint r = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6);
    if (r == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThreadAsDaemon(g_vm, &env, NULL) != JNI_OK) return NULL;
        *attached = 1;
    }
    return env;
}

static int ensure_callbacks(JNIEnv *env)
{
    if (g_cb) return 1;
    jclass cls = (*env)->FindClass(env, "com/lanlink/app/NativeBridge");
    if (!cls) return 0;
    jfieldID fid = (*env)->GetStaticFieldID(env, cls, "INSTANCE", "Lcom/lanlink/app/NativeBridge;");
    if (!fid) return 0;
    jobject inst = (*env)->GetStaticObjectField(env, cls, fid);
    if (!inst) return 0;
    g_cb = (*env)->NewGlobalRef(env, inst);

    jclass c = (*env)->GetObjectClass(env, g_cb);
    m_peer     = (*env)->GetMethodID(env, c, "onPeer", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V");
    m_peer_lost = (*env)->GetMethodID(env, c, "onPeerLost", "(Ljava/lang/String;)V");
    m_server   = (*env)->GetMethodID(env, c, "onServerState", "(ZLjava/lang/String;ILjava/lang/String;)V");
    m_incoming = (*env)->GetMethodID(env, c, "onIncoming", "(JLjava/lang/String;J)V");
    m_progress = (*env)->GetMethodID(env, c, "onProgress", "(JJJJ)V");
    m_received = (*env)->GetMethodID(env, c, "onReceived", "(JLjava/lang/String;Ljava/lang/String;J)V");
    m_error    = (*env)->GetMethodID(env, c, "onError", "(JILjava/lang/String;)V");
    m_text     = (*env)->GetMethodID(env, c, "onText", "(JLjava/lang/String;)V");
    m_retry    = (*env)->GetMethodID(env, c, "onRetry", "(JIJ)V");
    if ((*env)->ExceptionCheck(env)) {
        /* 老版本 Java 侧没有 onRetry：清掉异常，回调降级为不发 */
        (*env)->ExceptionClear(env);
        m_retry = NULL;
    }
    (*env)->DeleteLocalRef(env, c);
    return m_peer && m_peer_lost && m_server && m_incoming &&
           m_progress && m_received && m_error && m_text;
}

static void cb_peer(const char *uuid, const char *name, const char *ip, int port)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    jstring j_uuid = (*env)->NewStringUTF(env, uuid);
    jstring j_name = (*env)->NewStringUTF(env, name);
    jstring j_ip = (*env)->NewStringUTF(env, ip);
    (*env)->CallVoidMethod(env, g_cb, m_peer, j_uuid, j_name, j_ip, port);
    CB_GUARD(env);
    CB_GUARD(env);
    cb_check_exc(env);
    (*env)->DeleteLocalRef(env, j_uuid);
    (*env)->DeleteLocalRef(env, j_name);
    (*env)->DeleteLocalRef(env, j_ip);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cb_peer_lost(const char *uuid)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    jstring j = (*env)->NewStringUTF(env, uuid);
    (*env)->CallVoidMethod(env, g_cb, m_peer_lost, j);
    CB_GUARD(env);
    cb_check_exc(env);
    (*env)->DeleteLocalRef(env, j);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cb_server(int running, const char *ip, int port, const char *msg)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    jstring j_ip = (*env)->NewStringUTF(env, ip ? ip : "");
    jstring j_msg = (*env)->NewStringUTF(env, msg ? msg : "");
    (*env)->CallVoidMethod(env, g_cb, m_server, running ? JNI_TRUE : JNI_FALSE, j_ip, port, j_msg);
    CB_GUARD(env);
    cb_check_exc(env);
    (*env)->DeleteLocalRef(env, j_ip);
    (*env)->DeleteLocalRef(env, j_msg);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cb_incoming(jlong id, const char *name, jlong size)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    jstring j = (*env)->NewStringUTF(env, name ? name : "");
    (*env)->CallVoidMethod(env, g_cb, m_incoming, id, j, size);
    CB_GUARD(env);
    cb_check_exc(env);
    (*env)->DeleteLocalRef(env, j);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cb_progress(jlong id, jlong done, jlong total, jlong speed)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    (*env)->CallVoidMethod(env, g_cb, m_progress, id, done, total, speed);
    CB_GUARD(env);
    CB_GUARD(env);
    cb_check_exc(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

/* 重连进行中：第 attempt 次，约 wait_ms 毫秒后再试 */
static void cb_retry(jlong id, jint attempt, jlong wait_ms)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env) || !m_retry) return;
    (*env)->CallVoidMethod(env, g_cb, m_retry, id, attempt, wait_ms);
    CB_GUARD(env);
    CB_GUARD(env);
    cb_check_exc(env);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cb_received(jlong id, const char *name, const char *path, jlong size)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    jstring jn = (*env)->NewStringUTF(env, name ? name : "");
    jstring jp = (*env)->NewStringUTF(env, path ? path : "");
    (*env)->CallVoidMethod(env, g_cb, m_received, id, jn, jp, size);
    CB_GUARD(env);
    cb_check_exc(env);
    (*env)->DeleteLocalRef(env, jn);
    (*env)->DeleteLocalRef(env, jp);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cb_error(jlong id, int code, const char *msg)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    jstring j = (*env)->NewStringUTF(env, msg ? msg : "");
    (*env)->CallVoidMethod(env, g_cb, m_error, id, code, j);
    CB_GUARD(env);
    cb_check_exc(env);
    (*env)->DeleteLocalRef(env, j);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

static void cb_text(jlong id, const char *text)
{
    int attached;
    JNIEnv *env = get_env(&attached);
    if (!env || !ensure_callbacks(env)) return;
    jstring j = (*env)->NewStringUTF(env, text ? text : "");
    (*env)->CallVoidMethod(env, g_cb, m_text, id, j);
    CB_GUARD(env);
    cb_check_exc(env);
    (*env)->DeleteLocalRef(env, j);
    if (attached) (*g_vm)->DetachCurrentThread(g_vm);
}

/* 注意：NewStringUTF 需要合法 UTF-8。设备名/文件名可能含任意字节，
 * 这里统一在 Kotlin 侧使用 UTF-8 字符串，风险较低；额外做一次清洗。 */

static jstring utf(JNIEnv *env, const char *s)
{
    return (*env)->NewStringUTF(env, s ? s : "");
}

/* ------------------------------------------------------------------ */
/* 全局状态                                                            */
/* ------------------------------------------------------------------ */

static volatile int g_running = 0;
static volatile int g_gen = 0;          /* 服务代次：重启后旧线程据此退出 */
static int g_listen_fd = -1;
static int g_udp_fd = -1;
static pthread_t g_accept_tid, g_udp_tid, g_beacon_tid, g_expire_tid;
static int g_started_mask = 0;   /* bit0 accept / bit1 udp / bit2 beacon / bit3 expire */
static int g_port = DEFAULT_PORT;
static char g_uuid[64] = {0};
static char g_name[128] = {0};
static char g_save_dir[512] = {0};

/* ------------------------------------------------------------------ */
/* 传输加密                                                            */
/* 口令（留空=不加密）经 SHA-256 派生成主密钥，每条连接再用双方随机     */
/* nonce 派生独立会话密钥，AES-256-CTR 只加密文件数据体；文件名/命令行  */
/* 与文本消息不含内容、保持明文。                                       */
/* ------------------------------------------------------------------ */

static uint8_t g_mkey[32];
static volatile int g_crypt = 0;

static void xcrypt_data(const uint8_t *key, int64_t off, uint8_t *buf, size_t len)
{
    if (!key || len == 0) return;
    ll_aes256 aes;
    ll_aes256_init(&aes, key);
    ll_aes256_ctr_skip(&aes, (uint64_t)(off >> 4), (size_t)(off & 15), buf, len);
}

static void gen_nonce(uint8_t out[16])
{
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) {
        ssize_t r = read(fd, out, 16);
        close(fd);
        if (r == 16) return;
    }
    /* 兜底也绝不产生全零 nonce，否则同一口令下密钥会重复 */
    struct timeval tv;
    gettimeofday(&tv, NULL);
    uint64_t x = (uint64_t)tv.tv_sec * 1000000ULL + (uint64_t)tv.tv_usec;
    for (int i = 0; i < 16; i++) {
        x = x * 6364136223846793005ULL + 1442695040888963407ULL;
        out[i] = (uint8_t)(x >> 56);
    }
}


/* 名字/文本这类小段落：加密后转 base64（key 为 NULL 时就是普通 base64）。
 * CTR 不改变长度，因此对端解出来与原字节等长，不会破坏文件名或文本。 */
static char *enc_b64(const uint8_t *key, const void *data, size_t len)
{
    if (!key) return b64_encode((const char *)data, len);
    if (len == 0) return b64_encode("", 0);
    uint8_t *tmp = (uint8_t *)malloc(len);
    if (!tmp) return NULL;
    memcpy(tmp, data, len);
    ll_aes256 aes;
    ll_aes256_init(&aes, key);
    ll_aes256_ctr_skip(&aes, 0, 0, tmp, len);
    char *out = b64_encode((const char *)tmp, len);
    free(tmp);
    return out;
}

static uint8_t *dec_b64(const uint8_t *key, const char *b64, size_t *outlen)
{
    uint8_t *raw = b64_decode(b64, outlen);
    if (!raw || !key || !outlen || *outlen == 0) return raw;
    ll_aes256 aes;
    ll_aes256_init(&aes, key);
    ll_aes256_ctr_skip(&aes, 0, 0, raw, *outlen);
    return raw;
}

static void derive_conn_key(const uint8_t cnonce[16], const uint8_t snonce[16],
                            uint8_t out[32])
{
    ll_sha256_ctx s;
    ll_sha256_init(&s);
    ll_sha256_update(&s, "lanlink-e2e-v2", 14);
    ll_sha256_update(&s, g_mkey, sizeof(g_mkey));
    ll_sha256_update(&s, cnonce, 16);
    ll_sha256_update(&s, snonce, 16);
    ll_sha256_final(&s, out);
}
static volatile int g_conn_count = 0;

typedef struct {
    char uuid[64];
    char name[128];
    char ip[48];
    int port;
    int64_t last_seen;
    int used;    /* 当前在线（有心跳） */
    int known;   /* 曾经拿到过有效地址，掉线后仍可兜底使用 */
} ll_peer;

static ll_peer g_peers[MAX_PEERS];
static pthread_mutex_t g_peer_lock = PTHREAD_MUTEX_INITIALIZER;

/* 把任意字节串净化为合法 UTF-8。JNI NewStringUTF 遇到非法字节会崩，
 * 而设备名/文件名都来自对端，必须当作不可信输入处理。 */
static void utf8_scrub(const char *in, char *out, size_t outsz)
{
    const unsigned char *p = (const unsigned char *)in;
    size_t o = 0;
    while (p && *p && o + 1 < outsz) {
        unsigned char c = *p;
        int len = 0;
        if (c < 0x80) len = 1;
        else if ((c & 0xE0) == 0xC0 && c >= 0xC2) len = 2;
        else if ((c & 0xF0) == 0xE0) len = 3;
        else if ((c & 0xF8) == 0xF0 && c <= 0xF4) len = 4;

        int ok = len > 0;
        for (int i = 1; ok && i < len; i++) {
            if ((p[i] & 0xC0) != 0x80) ok = 0;
        }
        if (!ok) {
            out[o++] = '?';
            p++;
            continue;
        }
        if (o + (size_t)len >= outsz) break;
        memcpy(out + o, p, (size_t)len);
        o += (size_t)len;
        p += len;
    }
    out[o] = 0;
}

static int is_own_uuid(const char *uuid)
{
    return g_uuid[0] && strcmp(uuid, g_uuid) == 0;
}

/* 取某个设备当前最新的地址：Wi-Fi 断开重连后 DHCP 可能换 IP，
 * 只认发送那一刻拿到的旧 IP 就会一直"连不上对方设备"。 */
static int peer_lookup(const char *uuid, char *ip, size_t ips, int *port)
{
    if (!uuid || !uuid[0]) return 0;
    int found = 0, stale = -1;
    pthread_mutex_lock(&g_peer_lock);
    for (int i = 0; i < MAX_PEERS; i++) {
        if (!g_peers[i].known || strcmp(g_peers[i].uuid, uuid) != 0) continue;
        if (g_peers[i].used) {
            snprintf(ip, ips, "%s", g_peers[i].ip);
            if (port) *port = g_peers[i].port;
            found = 1;
            break;
        }
        if (stale < 0) stale = i;
    }
    /* 对方 Wi-Fi 断开会短暂广播不到（心跳 7 秒就过期），
     * 这时用最后一次已知地址继续试，比直接放弃强 */
    if (!found && stale >= 0) {
        snprintf(ip, ips, "%s", g_peers[stale].ip);
        if (port) *port = g_peers[stale].port;
        found = 1;
    }
    pthread_mutex_unlock(&g_peer_lock);
    return found;
}

/* 是否还收到过它的心跳（判断"对方确实在，只是服务没开"用） */
static int peer_online(const char *uuid)
{
    if (!uuid || !uuid[0]) return 0;
    int online = 0;
    pthread_mutex_lock(&g_peer_lock);
    for (int i = 0; i < MAX_PEERS; i++) {
        if (g_peers[i].used && strcmp(g_peers[i].uuid, uuid) == 0) { online = 1; break; }
    }
    pthread_mutex_unlock(&g_peer_lock);
    return online;
}

static ll_peer *peer_upsert(const char *uuid, const char *name, const char *ip, int port,
                            int *changed)
{
    ll_peer *slot = NULL;
    ll_peer *spare = NULL;
    if (changed) *changed = 0;
    pthread_mutex_lock(&g_peer_lock);
    for (int i = 0; i < MAX_PEERS; i++) {
        /* 同一台设备（哪怕当下离线）必须复用原槽位，别把已知地址冲掉 */
        if (strcmp(g_peers[i].uuid, uuid) == 0) {
            slot = &g_peers[i];
            break;
        }
        if (!g_peers[i].used && !g_peers[i].known && !spare) spare = &g_peers[i];
        if (!g_peers[i].used && !spare) spare = &g_peers[i];
    }
    if (!slot) slot = spare;
    if (slot) {
        int same = slot->used &&
                   strcmp(slot->uuid, uuid) == 0 &&
                   strcmp(slot->name, name) == 0 &&
                   strcmp(slot->ip, ip) == 0 &&
                   slot->port == port;
        snprintf(slot->uuid, sizeof(slot->uuid), "%s", uuid);
        snprintf(slot->name, sizeof(slot->name), "%s", name);
        snprintf(slot->ip, sizeof(slot->ip), "%s", ip);
        slot->port = port;
        slot->last_seen = now_ms();
        slot->used = 1;
        slot->known = 1;
        if (changed && !same) *changed = 1;
    }
    pthread_mutex_unlock(&g_peer_lock);
    return slot;
}

/* ------------------------------------------------------------------ */
/* 网络接口                                                            */
/* ------------------------------------------------------------------ */

static void get_local_ip(char *out, size_t outsz)
{
    struct ifaddrs *ifa = NULL;
    char best[48] = "";
    char wlan[48] = "";

    out[0] = 0;
    if (getifaddrs(&ifa) != 0) return;

    for (struct ifaddrs *p = ifa; p; p = p->ifa_next) {
        if (!p->ifa_addr || p->ifa_addr->sa_family != AF_INET) continue;
        if (!(p->ifa_flags & IFF_UP)) continue;
        if (p->ifa_flags & IFF_LOOPBACK) continue;
        char ip[48];
        struct sockaddr_in *sin = (struct sockaddr_in *)p->ifa_addr;
        if (!inet_ntop(AF_INET, &sin->sin_addr, ip, sizeof(ip))) continue;
        if (strncmp(ip, "169.254.", 8) == 0) continue;
        if (strncmp(p->ifa_name, "wlan", 4) == 0 || strncmp(p->ifa_name, "ap", 2) == 0 ||
            strncmp(p->ifa_name, "eth", 3) == 0 || strncmp(p->ifa_name, "swlan", 5) == 0) {
            if (!wlan[0]) snprintf(wlan, sizeof(wlan), "%s", ip);
        }
        if (!best[0]) snprintf(best, sizeof(best), "%s", ip);
    }
    freeifaddrs(ifa);
    snprintf(out, outsz, "%s", wlan[0] ? wlan : best);
}

/* ------------------------------------------------------------------ */
/* 发现：UDP 广播                                                      */
/* ------------------------------------------------------------------ */

#define MCAST_GROUP "239.255.42.99"

static void send_beacon_to(int fd, uint32_t addr_be)
{
    struct sockaddr_in to;
    memset(&to, 0, sizeof(to));
    to.sin_family = AF_INET;
    to.sin_port = htons(DISCOVERY_PORT);
    to.sin_addr.s_addr = addr_be;

    char *b64name = b64_encode(g_name, strlen(g_name));
    if (!b64name) return;
    char payload[512];
    snprintf(payload, sizeof(payload), "%s|%s|%s|%d|", PROTO_ID, g_uuid, b64name, g_port);
    free(b64name);
    sendto(fd, payload, strlen(payload), 0, (struct sockaddr *)&to, sizeof(to));
}

/* 在每个可用网卡上加入组播组，路由器过滤广播时还能靠组播发现 */
static void join_multicast(int fd)
{
    struct in_addr group;
    if (inet_pton(AF_INET, MCAST_GROUP, &group) != 1) return;

    unsigned char ttl = 1;
    unsigned char loop = 1;
    setsockopt(fd, IPPROTO_IP, IP_MULTICAST_TTL, &ttl, sizeof(ttl));
    setsockopt(fd, IPPROTO_IP, IP_MULTICAST_LOOP, &loop, sizeof(loop));

    struct ifaddrs *ifa = NULL;
    if (getifaddrs(&ifa) != 0) {
        struct ip_mreq m;
        m.imr_multiaddr = group;
        m.imr_interface.s_addr = htonl(INADDR_ANY);
        setsockopt(fd, IPPROTO_IP, IP_ADD_MEMBERSHIP, &m, sizeof(m));
        return;
    }

    for (struct ifaddrs *p = ifa; p; p = p->ifa_next) {
        if (!p->ifa_addr || p->ifa_addr->sa_family != AF_INET) continue;
        if (!(p->ifa_flags & IFF_UP)) continue;
        if (p->ifa_flags & IFF_LOOPBACK) continue;
        if (!(p->ifa_flags & IFF_MULTICAST)) continue;
        struct ip_mreq m;
        m.imr_multiaddr = group;
        m.imr_interface = ((struct sockaddr_in *)p->ifa_addr)->sin_addr;
        setsockopt(fd, IPPROTO_IP, IP_ADD_MEMBERSHIP, &m, sizeof(m));
    }
    freeifaddrs(ifa);

    struct ip_mreq m;
    m.imr_multiaddr = group;
    m.imr_interface.s_addr = htonl(INADDR_ANY);
    setsockopt(fd, IPPROTO_IP, IP_ADD_MEMBERSHIP, &m, sizeof(m));
}

static volatile int g_beacon_kick = 0;
static volatile int g_wake_epoch = 0;   /* 网络恢复时加一，让重试等待立刻结束 */

/* 分片等待：网络一恢复（nativeKick）就立刻结束，不必干等退避时间 */
static void sleep_wake(useconds_t ms) {
    int ep = g_wake_epoch;
    while (ms >= 100 && g_running) {
        usleep(100 * 1000);
        if (g_wake_epoch != ep) return;
        ms -= 100;
    }
    if (ms > 0 && g_running) usleep(ms * 1000);
}

static void *beacon_thread(void *arg)
{
    int fd = (int)(intptr_t)arg;
    int gen = g_gen;
    struct in_addr bc;
    bc.s_addr = htonl(INADDR_BROADCAST);

    while (g_running && gen == g_gen) {
        send_beacon_to(fd, bc.s_addr);

        /* 同时发一份组播：不少路由器会过滤广播但放行组播 */
        struct in_addr mc;
        if (inet_pton(AF_INET, MCAST_GROUP, &mc) == 1) {
            send_beacon_to(fd, mc.s_addr);
        }

        /* 同时向各网卡广播地址发送，提升多网卡/热点场景命中率 */
        struct ifaddrs *ifa = NULL;
        if (getifaddrs(&ifa) == 0) {
            for (struct ifaddrs *p = ifa; p; p = p->ifa_next) {
                if (!p->ifa_broadaddr || p->ifa_broadaddr->sa_family != AF_INET) continue;
                if (!(p->ifa_flags & IFF_BROADCAST) || (p->ifa_flags & IFF_LOOPBACK)) continue;
                struct sockaddr_in *sin = (struct sockaddr_in *)p->ifa_broadaddr;
                if (sin->sin_addr.s_addr != bc.s_addr) {
                    send_beacon_to(fd, sin->sin_addr.s_addr);
                }
            }
            freeifaddrs(ifa);
        }
        for (int i = 0; i < 20 && g_running && gen == g_gen; i++) {
            if (g_beacon_kick) {
                g_beacon_kick = 0;
                break;   /* 网络切换后立刻补一轮，不等 2 秒 */
            }
            usleep(100 * 1000);
        }
    }
    return NULL;
}

static void *discover_thread(void *arg)
{
    int fd = (int)(intptr_t)arg;
    int gen = g_gen;
    char buf[1024];
    struct sockaddr_in from;

    while (g_running && gen == g_gen) {
        socklen_t fl = sizeof(from);
        ssize_t n = recvfrom(fd, buf, sizeof(buf) - 1, 0, (struct sockaddr *)&from, &fl);
        if (n <= 0) {
            if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) continue;
            if (!g_running || gen != g_gen) break;
            usleep(50 * 1000);
            continue;
        }
        buf[n] = 0;

        char *save = NULL;
        char *proto = strtok_r(buf, "|", &save);
        if (!proto || strcmp(proto, PROTO_ID) != 0) continue;
        char *uuid = strtok_r(NULL, "|", &save);
        char *b64name = strtok_r(NULL, "|", &save);
        char *port_s = strtok_r(NULL, "|", &save);
        if (!uuid || !b64name || !port_s) continue;
        if (is_own_uuid(uuid)) continue;

        size_t nlen = 0;
        uint8_t *nb = b64_decode(b64name, &nlen);
        char raw[128] = {0};
        char name[128] = "未知设备";
        if (nb) {
            size_t cpy = nlen < sizeof(raw) - 1 ? nlen : sizeof(raw) - 1;
            memcpy(raw, nb, cpy);
            raw[cpy] = 0;
            free(nb);
            if (raw[0]) utf8_scrub(raw, name, sizeof(name));
        }
        int port = atoi(port_s);
        if (port <= 0 || port > 65535) port = DEFAULT_PORT;

        char ip[48];
        if (!inet_ntop(AF_INET, &from.sin_addr, ip, sizeof(ip))) continue;
        /* 169.254.x.x 是链路本地地址，局域网传输里没有意义 */
        if (strncmp(ip, "169.254.", 8) == 0) continue;

        int changed = 0;
        ll_peer *p = peer_upsert(uuid, name, ip, port, &changed);
        /* 心跳每秒都会来，只有新增或信息变化才回调，避免无意义地刷 UI */
        if (p && changed) {
            cb_peer(uuid, name, ip, port);
            /* 单向广播被路由器拦掉时，用单播把我们的信息直接回给对方 */
            send_beacon_to(fd, from.sin_addr.s_addr);
        }
    }
    return NULL;
}

static void *expire_thread(void *arg)
{
    (void)arg;
    int gen = g_gen;
    while (g_running && gen == g_gen) {
        int64_t now = now_ms();
        char lost[MAX_PEERS][64];
        int nl = 0;
        pthread_mutex_lock(&g_peer_lock);
        for (int i = 0; i < MAX_PEERS; i++) {
            if (g_peers[i].used && now - g_peers[i].last_seen > PEER_TIMEOUT_MS) {
                g_peers[i].used = 0;
                snprintf(lost[nl++], sizeof(lost[0]), "%s", g_peers[i].uuid);
            }
        }
        pthread_mutex_unlock(&g_peer_lock);
        for (int i = 0; i < nl; i++) cb_peer_lost(lost[i]);
        for (int i = 0; i < 10 && g_running && gen == g_gen; i++) usleep(100 * 1000);
    }
    return NULL;
}

/* ------------------------------------------------------------------ */
/* 服务端：接收                                                        */
/* ------------------------------------------------------------------ */

typedef struct {
    int fd;
} conn_arg;

static int recv_file_body(int fd, int out_fd, int64_t start, int64_t size,
                          ll_task *task, ll_sha256_ctx *sha, const char *key,
                          const char *snap_path, char *err, size_t errsz,
                          int64_t *got_out, const uint8_t *ckey)
{
    uint8_t *buf = (uint8_t *)malloc(IO_CHUNK);
    if (!buf) {
        snprintf(err, errsz, "内存不足");
        return -1;
    }
    int64_t got = start;          /* 总进度（含续传前已落盘部分） */
    int64_t last_cb = 0, last_bytes = start, last_t = now_ms();
    int64_t last_snap = start;
    int64_t idle_ms = 0;          /* 连续没有数据的累计时长 */

    /* 起点先落一次快照：下次断线只需补算 [start, 断点)，不必全量重算 */
    if (size > 0) sha_save(snap_path, key, size, start, sha);

    while (got < size) {
        size_t want = (size - got) > IO_CHUNK ? IO_CHUNK : (size_t)(size - got);
        ssize_t n = recv(fd, buf, want, 0);
        if (n == 0) {
            snprintf(err, errsz, "连接中断（已收 %lld 字节）", (long long)got);
            if (got_out) *got_out = got;
            free(buf);
            return -1;
        }
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                /* 慢一慢不算断：Wi-Fi 到顶时常常一停十几秒。
                 * 这里绝不能发 PING，对端正在推正文，
                 * 它对 PING 的 PONG 会混进数据把文件写坏。 */
                idle_ms += (int64_t)SOCK_TIMEOUT_S * 1000;
                if (idle_ms < IDLE_LIMIT_MS) continue;
                snprintf(err, errsz, "连接中断（长时间无数据，已收 %lld 字节）",
                         (long long)got);
            } else {
                snprintf(err, errsz, "接收中断：%s", strerror(errno));
            }
            if (got_out) *got_out = got;
            free(buf);
            return -1;
        }
        idle_ms = 0;
        if (task && task->cancelled) {
            snprintf(err, errsz, "已取消");
            if (got_out) *got_out = got;
            free(buf);
            return -2;
        }
        /* 收到的是密文：按本块起始偏移解出明文，再算哈希/落盘。
         * 偏移不必 16 对齐，xcrypt_data 会按块内偏移取流。 */
        if (ckey) xcrypt_data(ckey, got, buf, (size_t)n);
        ll_sha256_update(sha, buf, (size_t)n);
        size_t off = 0;
        while (off < (size_t)n) {
            ssize_t w = write(out_fd, buf + off, (size_t)n - off);
            if (w < 0) {
                if (errno == EINTR) continue;
                snprintf(err, errsz, "写入失败：%s", strerror(errno));
                if (got_out) *got_out = got;
                free(buf);
                return -1;
            }
            off += (size_t)w;
        }
        got += n;

        int64_t t = now_ms();
        if (t - last_cb >= 200 || got == size) {
            int64_t dt = t - last_t;
            int64_t speed = dt > 0 ? (got - last_bytes) * 1000 / dt : 0;
            cb_progress(task ? task->id : 0, got, size, speed);
            last_cb = t;
            last_t = t;
            last_bytes = got;
        }
        /* 每 8MB 存一次 sha 快照，断线重连后不必重算已收部分 */
        if (got - last_snap >= 8 * 1024 * 1024) {
            sha_save(snap_path, key, size, got, sha);
            last_snap = got;
        }
    }
    sha_save(snap_path, key, size, size, sha);
    if (got_out) *got_out = got;
    free(buf);
    return 0;
}

#define MAX_TEXT_LEN 65536

static void handle_text(int fd, const char *b64, const uint8_t *ckey)
{
    if (strlen(b64) > MAX_TEXT_LEN) {
        send_str(fd, "ERR 12 text-too-long\n");
        return;
    }
    size_t len = 0;
    uint8_t *data = dec_b64(ckey, b64, &len);
    if (!data || len == 0) {
        free(data);
        send_str(fd, "ERR 3 bad-text\n");
        return;
    }
    char *raw = (char *)malloc(len + 1);
    if (!raw) {
        free(data);
        send_str(fd, "ERR 9 oom\n");
        return;
    }
    memcpy(raw, data, len);
    raw[len] = 0;
    free(data);

    /* 对端文本按不可信字节处理，净化后再落盘与回调 */
    char *text = (char *)malloc(len * 2 + 4);
    if (!text) {
        free(raw);
        send_str(fd, "ERR 9 oom\n");
        return;
    }
    utf8_scrub(raw, text, len * 2 + 4);
    free(raw);

    jlong id = task_new();
    char stamp[32];
    time_t t = time(NULL);
    struct tm tmv;
    localtime_r(&t, &tmv);
    strftime(stamp, sizeof(stamp), "%Y%m%d-%H%M%S", &tmv);

    char fname[128];
    snprintf(fname, sizeof(fname), "文本-%s.txt", stamp);
    char path[1024];
    unique_path(g_save_dir, fname, path, sizeof(path));

    int out = open(path, O_WRONLY | O_CREAT | O_EXCL, 0660);
    if (out >= 0) {
        if (write_all(out, text, strlen(text)) != 0) {
            close(out);
            unlink(path);
            send_str(fd, "ERR 7 write\n");
            free(text);
            return;
        }
        fsync(out);
        close(out);
    } else {
        send_str(fd, "ERR 7 open\n");
        free(text);
        return;
    }

    send_str(fd, "OK\n");
    cb_text(id, text);
    cb_received(id, fname, path, (jlong)strlen(text));
    task_done(id);
    free(text);
}

/* key 会拼进分片文件名，必须严格是 16 位十六进制，防止路径注入 */
static int is_hex16(const char *s)
{
    if (!s || strlen(s) != 16) return 0;
    for (int i = 0; i < 16; i++) {
        char c = s[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')))
            return 0;
    }
    return 1;
}

/* 目标目录里是否已经有一份同名同大小的完整文件（用于重试秒传，避免生成副本） */
static int same_file_exists(const char *name, int64_t size, char *out, size_t outsz)
{
    char p[1200];
    snprintf(p, sizeof(p), "%s/%s", g_save_dir, name);
    struct stat st;
    if (stat(p, &st) != 0 || !S_ISREG(st.st_mode) || (int64_t)st.st_size != size) return 0;
    if (out) snprintf(out, outsz, "%s", p);
    return 1;
}

/* 返回 1 保持连接，0 关闭连接 */
static int handle_file(int fd, const char *b64name, int64_t size, const char *key_in,
                       const uint8_t *ckey)
{
    size_t nlen = 0;
    uint8_t *nb = dec_b64(ckey, b64name, &nlen);
    if (!nb) {
        send_str(fd, "ERR 3 bad-name\n");
        return 1;
    }
    char raw[256] = "file";
    size_t cpy = nlen < sizeof(raw) - 1 ? nlen : sizeof(raw) - 1;
    memcpy(raw, nb, cpy);
    raw[cpy] = 0;
    free(nb);

    char name[256];
    sanitize_name(raw, name, sizeof(name));
    char clean[256];
    utf8_scrub(name, clean, sizeof(clean));
    snprintf(name, sizeof(name), "%s", clean[0] ? clean : "file");

    if (size < 0 || size > (int64_t)1024 * 1024 * 1024 * 1024) {
        send_str(fd, "ERR 2 bad-size\n");
        return 1;
    }
    uint64_t freeb = free_bytes(g_save_dir);
    if (freeb != UINT64_MAX && (uint64_t)size + 16u * 1024 * 1024 > freeb) {
        send_str(fd, "ERR 6 no-space\n");
        return 1;
    }

    /* 稳定 key：优先用对端给的，缺省时按 文件名+大小 自己算 */
    char key[17];
    if (is_hex16(key_in)) {
        snprintf(key, sizeof(key), "%s", key_in);
    } else {
        resume_key(name, size, key);
    }
    char part[1200], snap[1220];
    part_paths(g_save_dir, key, size, part, sizeof(part), snap, sizeof(snap));

    jlong id = resume_id_get(key);
    int reused = id != 0;
    if (!reused) {
        id = task_new();
    } else {
        ll_task *old = task_find(id);
        if (!old) {
            /* 旧任务已结束，重新登记同一个 id */
            task_register(id);
            old = task_find(id);
        }
        if (old) old->cancelled = 0;
    }
    ll_task *task = task_find(id);
    if (!task) {
        /* 任务表异常（被清理/上限），不要带着空指针往下走 */
        send_str(fd, "ERR 9 no-task\n");
        return 1;
    }
    resume_id_put(key, id);

    /* ---- 续传判定 ----
     * 只有对端在 FILE 行里带了 16 位 key（即明确认识 RESUME）才允许续传。
     * 老版本客户端收到 RESUME 会照样从 0 开始发，服务端却从 offset 续写，
     * 文件会整体错位，比重新下载更糟，所以这里必须硬性拦住。 */
    int client_can_resume = is_hex16(key_in);
    int64_t offset = 0;
    int out = -1;
    ll_sha256_ctx sha;
    ll_sha256_init(&sha);

    struct stat st;
    int64_t part_len = 0;
    if (stat(part, &st) == 0 && S_ISREG(st.st_mode)) part_len = (int64_t)st.st_size;

    /* 上次其实已经收完、只是"完成"回执没送回去（对方重试）：
     * 直接回 ALREADY，避免再存一份 "(1)" 副本，也省掉一次全量重传 */
    if (client_can_resume && part_len == 0) {
        char exist[1200];
        if (same_file_exists(name, size, exist, sizeof(exist))) {
            if (send_str(fd, "ALREADY\n") == 0) {
                if (!reused) cb_incoming(id, name, (jlong)size);
                cb_progress(id, size, (jlong)size, 0);
                cb_received(id, name, exist, (jlong)size);
                resume_id_drop(key);
                task_done(id);
                return 1;
            }
        }
    }

    if (!client_can_resume) {
        unlink(part);
        unlink(snap);
        part_len = 0;
    }

    if (client_can_resume && part_len > 0 && part_len <= size) {
        out = open(part, O_WRONLY, 0660);
        if (out >= 0) {
            offset = part_len;
            int rfd = -1;
            int64_t snap_off = sha_load(snap, key, size, offset, &sha);
            if (snap_off < 0) {
                /* 快照缺失/过期：从头重算，慢但一定对 */
                ll_sha256_init(&sha);
                snap_off = 0;
            }
            if (snap_off < offset) {
                if (rfd < 0) rfd = open(part, O_RDONLY);
                if (rfd >= 0) {
                    sha_feed_fd_range(rfd, snap_off, offset, &sha);
                } else {
                    offset = 0;
                    ll_sha256_init(&sha);
                }
            }
            if (rfd >= 0) close(rfd);
            if (offset > 0 && lseek(out, offset, SEEK_SET) != offset) {
                close(out);
                out = -1;
                offset = 0;
                ll_sha256_init(&sha);
            }
        }
    }

    if (out < 0) {
        offset = 0;
        ll_sha256_init(&sha);
        out = open(part, O_WRONLY | O_CREAT | O_TRUNC, 0660);
    }
    if (out < 0) {
        char m[128];
        snprintf(m, sizeof(m), "ERR 7 open:%d\n", errno);
        send_str(fd, m);
        task_done(id);
        return 1;
    }

    if (!reused) cb_incoming(id, name, (jlong)size);
    if (offset > 0) cb_progress(id, offset, (jlong)size, 0);

    char hello[80];
    if (offset > 0) snprintf(hello, sizeof(hello), "RESUME %lld\n", (long long)offset);
    else snprintf(hello, sizeof(hello), "READY\n");
    if (send_str(fd, hello) != 0) {
        /* 连回声都没发出去：保留 part，等对方重连续传 */
        close(out);
        task_done(id);
        return 0;
    }

    char err[256] = {0};
    int64_t got = offset;   /* recv_file_body 会填成实际落盘进度 */
    int rc = recv_file_body(fd, out, offset, size, task, &sha, key, snap,
                            err, sizeof(err), &got, ckey);

    char expect[128] = {0};
    if (rc == 0) {
        if (read_line(fd, expect, sizeof(expect)) <= 0) {
            rc = -1;
            snprintf(err, sizeof(err), "未收到校验值");
        }
    }

    if (rc == 0) {
        uint8_t digest[32];
        char got_hex[65];
        ll_sha256_final(&sha, digest);
        ll_sha256_hex(digest, got_hex);
        fsync(out);
        close(out);
        out = -1;

        if (strcmp(got_hex, expect) != 0) {
            LOGE("hash mismatch %s != %s", got_hex, expect);
            unlink(part);
            unlink(snap);
            resume_id_drop(key);
            send_str(fd, "ERR 5 hash\n");
            cb_error(id, 5, "文件校验失败，已丢弃");
            task_done(id);
            return 0;
        }

        char path[1024];
        unique_path(g_save_dir, name, path, sizeof(path));

        /* 用 link 原子落名，绝不覆盖已有文件；同名则自动改名重试 */
        int linked = 0;
        for (int attempt = 0; attempt < 64 && !linked; attempt++) {
            if (link(part, path) == 0) {
                linked = 1;
                break;
            }
            if (errno == EEXIST) {
                unique_path(g_save_dir, name, path, sizeof(path));
                continue;
            }
            /* 个别文件系统不支持硬链接，退化到 rename（仍避免覆盖） */
            if (errno == EPERM || errno == ENOSYS || errno == EOPNOTSUPP) {
                if (access(path, F_OK) == 0) unique_path(g_save_dir, name, path, sizeof(path));
                if (rename(part, path) == 0) linked = 1;
            }
            break;
        }
        if (!linked) {
            unlink(part);
            unlink(snap);
            send_str(fd, "ERR 8 rename\n");
            cb_error(id, 8, "保存失败");
            task_done(id);
            return 0;
        }
        /* 先告诉对方"已收到"，再清理分片：回执丢了也能靠 ALREADY 补上 */
        if (send_str(fd, "OK\n") != 0) {
            unlink(part);
            unlink(snap);
            resume_id_drop(key);
            cb_error(id, 1, "连接中断，文件已保存，重发会直接秒传");
            task_done(id);
            return 0;
        }
        unlink(part);
        unlink(snap);
        resume_id_drop(key);
        cb_progress(id, size, size, 0);
        cb_received(id, name, path, (jlong)size);
        task_done(id);
        return 1;
    }

    /* ---- 失败分流：取消要清干净，断网必须保留进度 ---- */
    if (out >= 0) {
        fsync(out);
        close(out);
    }

    char m[300];
    if (rc == -2) {
        unlink(part);
        unlink(snap);
        resume_id_drop(key);
        snprintf(m, sizeof(m), "ERR 10 cancelled\n");
        send_str(fd, m);
        cb_error(id, 10, "已取消");
    } else {
        /* 半截数据留在 part 里，对方重连后从 offset 继续 */
        /* 报实际已收字节数，不是续传起点：对方据此 seek 才不会重发或漏发 */
        snprintf(m, sizeof(m), "ERR 1 interrupted %lld\n", (long long)got);
        send_str(fd, m);
        cb_error(id, 1, "连接中断，进度已保留，等待续传");
    }
    task_done(id);
    return 0;   /* 半途失败的连接已不可信，直接关闭，避免协议错位 */
}

/* ------------------------------------------------------------------ */
/* 远程浏览 + 拉取（传输用的下载器）                                    */
/* 对方在我这边点“浏览对方文件”时，把接收目录列表回给对方；             */
/* 对方选中某个文件，就按偏移把数据发过去，对方落盘校验。               */
/* ------------------------------------------------------------------ */

static int name_is_safe(const char *n)
{
    if (!n || !*n) return 0;
    if (strstr(n, "..")) return 0;
    if (strchr(n, '/') || strchr(n, '\\')) return 0;
    return 1;
}

/* LS <n> / ENT <b64名> <size> <mtime> × n / END */
static void handle_list(int fd, const uint8_t *ckey)
{
    DIR *d = opendir(g_save_dir);
    if (!d) {
        send_str(fd, "LS 0\nEND\n");
        return;
    }
    struct dirent *e;
    int count = 0;
    while ((e = readdir(d)) != NULL) {
        if (e->d_name[0] == '.') continue;
        char p[768];
        snprintf(p, sizeof(p), "%s/%s", g_save_dir, e->d_name);
        struct stat st;
        if (stat(p, &st) != 0 || !S_ISREG(st.st_mode)) continue;
        if (++count >= 2000) break;
    }
    char hdr[64];
    snprintf(hdr, sizeof(hdr), "LS %d\n", count);
    send_str(fd, hdr);

    rewinddir(d);
    int sent = 0;
    while (sent < count && (e = readdir(d)) != NULL) {
        if (e->d_name[0] == '.') continue;
        char p[768];
        snprintf(p, sizeof(p), "%s/%s", g_save_dir, e->d_name);
        struct stat st;
        if (stat(p, &st) != 0 || !S_ISREG(st.st_mode)) continue;
        char *b64 = enc_b64(ckey, e->d_name, strlen(e->d_name));
        if (b64) {
            size_t need = strlen(b64) + 96;
            char *out = (char *)malloc(need);
            if (out) {
                snprintf(out, need, "ENT %s %lld %lld\n", b64,
                         (long long)st.st_size, (long long)st.st_mtime);
                send_str(fd, out);
                free(out);
            }
            free(b64);
        }
        sent++;
    }
    closedir(d);
    send_str(fd, "END\n");
}

/* GET <b64名> <off>  →  DATA <size> <off> + 剩余字节 + SHA <整文件hex> */
static void handle_get(int fd, const char *b64name, int64_t off, const uint8_t *ckey)
{
    size_t nlen = 0;
    uint8_t *nb = dec_b64(ckey, b64name, &nlen);
    if (!nb || nlen == 0) {
        free(nb);
        send_str(fd, "ERR 4 文件名无效\n");
        return;
    }
    char fname[512];
    size_t cp = nlen < sizeof(fname) - 1 ? nlen : sizeof(fname) - 1;
    memcpy(fname, nb, cp);
    fname[cp] = 0;
    free(nb);
    if (!name_is_safe(fname)) {
        send_str(fd, "ERR 4 文件名无效\n");
        return;
    }

    char path[768];
    snprintf(path, sizeof(path), "%s/%s", g_save_dir, fname);
    int rfd = open(path, O_RDONLY);
    if (rfd < 0) {
        send_str(fd, "ERR 4 文件已不存在\n");
        return;
    }
    struct stat st;
    if (fstat(rfd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(rfd);
        send_str(fd, "ERR 4 不是普通文件\n");
        return;
    }
    int64_t size = (int64_t)st.st_size;
    if (off < 0 || off > size) off = 0;

    /* 整文件哈希：对方断点续传时会先把本地已有部分算进哈希，所以这里给的
     * 一定是整个文件的摘要，不管从哪个偏移开始发。 */
    ll_sha256_ctx sha;
    ll_sha256_init(&sha);
    sha_feed_fd_range(rfd, 0, size, &sha);
    uint8_t dig[32];
    ll_sha256_final(&sha, dig);
    char hex[65];
    ll_sha256_hex(dig, hex);

    char hdr[128];
    snprintf(hdr, sizeof(hdr), "DATA %lld %lld\n", (long long)size, (long long)off);
    if (send_str(fd, hdr) != 0) {
        close(rfd);
        return;
    }
    if (lseek(rfd, off, SEEK_SET) != off) {
        close(rfd);
        return;
    }
    uint8_t *buf = (uint8_t *)malloc(IO_CHUNK);
    if (!buf) {
        close(rfd);
        return;
    }
    int64_t left = size - off;
    jlong id = task_new();
    int64_t last = off;
    struct timeval t0, t1;
    gettimeofday(&t0, NULL);
    int broken = 0;
    while (left > 0) {
        size_t want = left > IO_CHUNK ? IO_CHUNK : (size_t)left;
        ssize_t r = read(rfd, buf, want);
        if (r <= 0) { broken = 1; break; }
        if (ckey) xcrypt_data(ckey, size - left, buf, (size_t)r);
        if (send_all(fd, buf, (size_t)r) != 0) { broken = 1; break; }
        left -= r;
        gettimeofday(&t1, NULL);
        int64_t dt = (t1.tv_sec - t0.tv_sec) * 1000 + (t1.tv_usec - t0.tv_usec) / 1000;
        if (dt >= 200) {
            int64_t speed = dt > 0 ? (size - off - left - (last - off)) * 1000 / dt : 0;
            cb_progress(id, size - left, size, speed > 0 ? speed : 0);
            last = size - left;
            t0 = t1;
        }
    }
    free(buf);
    close(rfd);
    if (broken) {
        task_done(id);
        return;
    }
    char tail[96];
    snprintf(tail, sizeof(tail), "SHA %s\n", hex);
    send_str(fd, tail);
    cb_progress(id, size, size, 0);
    task_done(id);
}

static void server_conn_loop(int fd)
{
    char *line = (char *)malloc(MAX_LINE);
    if (!line) {
        close(fd);
        return;
    }

    uint8_t ckey[32];
    memset(ckey, 0, sizeof(ckey));
    int encrypted = 0;

    if (read_line(fd, line, MAX_LINE) <= 0 || strncmp(line, "HELLO ", 6) != 0) {
        free(line);
        close(fd);
        return;
    }
    /* HELLO <版本> <uuid> <b64名> [b64(cnonce)]
     * 按 token 数组取，最后一个是 nonce：uuid / 设备名可能为空，
     * 用固定位置取会在空字段处整体错位，这里不能那么脆。 */
    char *tok[8];
    int nt = 0;
    char *hsave = NULL;
    for (char *t = strtok_r(line, " ", &hsave); t && nt < 8;
         t = strtok_r(NULL, " ", &hsave)) {
        tok[nt++] = t;
    }
    char *hver = nt > 1 ? tok[1] : NULL;
    int want_crypt = (hver && strcmp(hver, "2") == 0);
    char *hb64c = (want_crypt && nt >= 3) ? tok[nt - 1] : NULL;

    if (want_crypt && !g_crypt) {
        send_str(fd, "ERR 2 本机未开启加密传输\n");
        free(line);
        close(fd);
        return;
    }
    if (!want_crypt && g_crypt) {
        send_str(fd, "ERR 2 本机已开启加密传输，请给对方设置同一口令\n");
        free(line);
        close(fd);
        return;
    }

    char *b64self = b64_encode(g_name, strlen(g_name));
    char welcome[768];
    if (want_crypt) {
        size_t cnlen = 0;
        uint8_t *cn = hb64c ? b64_decode(hb64c, &cnlen) : NULL;
        if (!cn || cnlen != 16) {
            free(cn);
            free(b64self);
            send_str(fd, "ERR 2 握手数据异常\n");
            free(line);
            close(fd);
            return;
        }
        uint8_t snonce[16];
        gen_nonce(snonce);
        derive_conn_key(cn, snonce, ckey);
        encrypted = 1;
        free(cn);
        char *b64sn = b64_encode((const char *)snonce, 16);
        snprintf(welcome, sizeof(welcome), "WELCOME 2 %s %s\n",
                 b64self ? b64self : "", b64sn ? b64sn : "");
        free(b64sn);
    } else {
        snprintf(welcome, sizeof(welcome), "WELCOME 1 %s\n", b64self ? b64self : "");
    }
    free(b64self);
    if (send_str(fd, welcome) != 0) {
        free(line);
        close(fd);
        return;
    }

    int64_t idle_ms = 0;
    while (g_running) {
        int r = read_line(fd, line, MAX_LINE);
        if (r == -3) {
            send_str(fd, "ERR 3 line-too-long\n");
            break;
        }
        if (r == -4) {
            /* 只是这一轮没数据：连接还活着就继续等，久到没意义再收 */
            idle_ms += (int64_t)SOCK_TIMEOUT_S * 1000;
            if (idle_ms >= IDLE_LIMIT_MS) break;
            continue;
        }
        if (r <= 0) break;
        idle_ms = 0;

        if (strcmp(line, "LIST") == 0) {
            handle_list(fd, encrypted ? ckey : NULL);
        } else if (strncmp(line, "GET ", 4) == 0) {
            char *gsave = NULL;
            char *gb64 = strtok_r(line + 4, " ", &gsave);
            char *goff = strtok_r(NULL, " ", &gsave);
            if (!gb64) {
                send_str(fd, "ERR 3 bad-get\n");
                continue;
            }
            handle_get(fd, gb64, goff ? strtoll(goff, NULL, 10) : 0, encrypted ? ckey : NULL);
        } else if (strncmp(line, "FILE ", 5) == 0) {
            char *save = NULL;
            char *b64name = strtok_r(line + 5, " ", &save);
            char *size_s = strtok_r(NULL, " ", &save);
            if (!b64name || !size_s) {
                send_str(fd, "ERR 3 bad-file\n");
                continue;
            }
            int64_t size = strtoll(size_s, NULL, 10);
            char *key_s = strtok_r(NULL, " ", &save);
            /* 文件名统一 base64，因此不会出现空格导致切分歧义 */
            if (!handle_file(fd, b64name, size, key_s, encrypted ? ckey : NULL)) break;
        } else if (strncmp(line, "TEXT ", 5) == 0) {
            handle_text(fd, line + 5, encrypted ? ckey : NULL);
        } else if (strcmp(line, "PING") == 0) {
            send_str(fd, "PONG\n");
        } else if (strcmp(line, "QUIT") == 0) {
            break;
        } else {
            send_str(fd, "ERR 3 unknown\n");
        }
    }
    free(line);
    close(fd);
}

/* 连接登记表：断网留下的半开连接会一直占着槽位（要等到 180 秒没数据才散），
 * 连断几次就满了，新连接会被 ERR 11 拒掉。所以满了就踢最旧的那个。 */
typedef struct {
    int fd;
    int64_t since;
    int used;
} ll_conn;

static ll_conn g_conns[MAX_CONN];
static pthread_mutex_t g_conn_lock = PTHREAD_MUTEX_INITIALIZER;

static void conn_register(int fd)
{
    int kicked = -1;
    pthread_mutex_lock(&g_conn_lock);
    int slot = -1;
    for (int i = 0; i < MAX_CONN; i++) {
        if (!g_conns[i].used) { slot = i; break; }
    }
    if (slot < 0) {
        int oldest = 0;
        for (int i = 1; i < MAX_CONN; i++) {
            if (g_conns[i].since < g_conns[oldest].since) oldest = i;
        }
        kicked = g_conns[oldest].fd;
        g_conns[oldest].used = 0;
        slot = oldest;
    }
    g_conns[slot].fd = fd;
    g_conns[slot].since = now_ms();
    g_conns[slot].used = 1;
    pthread_mutex_unlock(&g_conn_lock);
    /* 只 shutdown 不 close：fd 归它自己的线程关闭，避免重复关闭 */
    if (kicked >= 0) shutdown(kicked, SHUT_RDWR);
}

static void conn_unregister(int fd)
{
    pthread_mutex_lock(&g_conn_lock);
    for (int i = 0; i < MAX_CONN; i++) {
        if (g_conns[i].used && g_conns[i].fd == fd) { g_conns[i].used = 0; break; }
    }
    pthread_mutex_unlock(&g_conn_lock);
}

static void *conn_thread(void *arg)
{
    int fd = ((conn_arg *)arg)->fd;
    free(arg);
    conn_register(fd);
    server_conn_loop(fd);
    conn_unregister(fd);
    __sync_fetch_and_sub(&g_conn_count, 1);
    return NULL;
}

static void *accept_thread(void *arg)
{
    int listen_fd = (int)(intptr_t)arg;
    int gen = g_gen;
    while (g_running && gen == g_gen) {
        struct sockaddr_storage cli;
        socklen_t cl = sizeof(cli);
        int fd = accept(listen_fd, (struct sockaddr *)&cli, &cl);
        if (fd < 0) {
            if (errno == EINTR) continue;
            if (!g_running || gen != g_gen) break;
            LOGW("accept error: %s", strerror(errno));
            usleep(100 * 1000);
            continue;
        }
        set_common_sockopt(fd);

        /* 槽位由 conn_register 统一管理（满了踢最旧的半开连接），这里不再拒绝 */
        __sync_fetch_and_add(&g_conn_count, 1);

        conn_arg *a = (conn_arg *)malloc(sizeof(conn_arg));
        if (!a) {
            __sync_fetch_and_sub(&g_conn_count, 1);
            close(fd);
            continue;
        }
        a->fd = fd;

        pthread_t tid;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_attr_setstacksize(&attr, 512 * 1024);
        if (pthread_create(&tid, &attr, conn_thread, a) != 0) {
            __sync_fetch_and_sub(&g_conn_count, 1);
            free(a);
            close(fd);
        }
        pthread_attr_destroy(&attr);
    }
    return NULL;
}

/* ------------------------------------------------------------------ */
/* 客户端：发送                                                        */
/* ------------------------------------------------------------------ */

/* 支持域名 / IPv4 / IPv6 主机名，逐个地址尝试 */
static int connect_timeout(const char *host, int port, int timeout_ms, int *errp)
{
    if (errp) *errp = 0;
    char portstr[16];
    snprintf(portstr, sizeof(portstr), "%d", port);

    struct addrinfo hints;
    struct addrinfo *res = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    if (getaddrinfo(host, portstr, &hints, &res) != 0 || !res) {
        if (errp) *errp = -2;
        return -2;
    }

    int fd = -1;
    int last = -1;
    for (struct addrinfo *ai = res; ai; ai = ai->ai_next) {
        fd = socket(ai->ai_family, SOCK_STREAM, 0);
        if (fd < 0) { last = -1; continue; }

        int flags = fcntl(fd, F_GETFL, 0);
        fcntl(fd, F_SETFL, flags | O_NONBLOCK);

        int r = connect(fd, ai->ai_addr, (socklen_t)ai->ai_addrlen);
        if (r == 0) {
            fcntl(fd, F_SETFL, flags);
            break;
        }
        if (errno == EINPROGRESS) {
            fd_set wfds;
            FD_ZERO(&wfds);
            FD_SET(fd, &wfds);
            struct timeval tv;
            tv.tv_sec = timeout_ms / 1000;
            tv.tv_usec = (timeout_ms % 1000) * 1000;
            r = select(fd + 1, NULL, &wfds, NULL, &tv);
            if (r > 0) {
                int soerr = 0;
                socklen_t sl = sizeof(soerr);
                getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &sl);
                if (soerr == 0) {
                    fcntl(fd, F_SETFL, flags);
                    break;
                }
                if (errp) *errp = soerr;
            }
            if (r == 0 && errp) *errp = ETIMEDOUT;
            last = (r == 0) ? -3 : -1;
        } else {
            if (errp) *errp = errno;
            last = -1;
        }
        close(fd);
        fd = -1;
    }
    freeaddrinfo(res);
    return fd >= 0 ? fd : (last == -3 ? -3 : -1);
}

/* 双栈监听：一个 IPv6 套接字同时接 IPv4（v6only=0），失败再退回纯 IPv4 */
static int open_listen_socket(int port)
{
    int one = 1, zero = 0;
    int fd = socket(AF_INET6, SOCK_STREAM, 0);
    if (fd >= 0) {
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof(zero));
        struct sockaddr_in6 a6;
        memset(&a6, 0, sizeof(a6));
        a6.sin6_family = AF_INET6;
        a6.sin6_port = htons((uint16_t)port);
        a6.sin6_addr = in6addr_any;
        if (bind(fd, (struct sockaddr *)&a6, sizeof(a6)) == 0 && listen(fd, 16) == 0) {
            return fd;
        }
        close(fd);
    }

    fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in a4;
    memset(&a4, 0, sizeof(a4));
    a4.sin_family = AF_INET;
    a4.sin_port = htons((uint16_t)port);
    a4.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(fd, (struct sockaddr *)&a4, sizeof(a4)) != 0 || listen(fd, 16) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/* 列出可用于跨网连接的地址：每行 "4|<ipv4>" 或 "6|<ipv6>" */
static void collect_local_ips(char *out, size_t outsz)
{
    out[0] = 0;
    struct ifaddrs *ifa = NULL;
    if (getifaddrs(&ifa) != 0) return;

    size_t used = 0;
    for (struct ifaddrs *p = ifa; p; p = p->ifa_next) {
        if (!p->ifa_addr || !(p->ifa_flags & IFF_UP)) continue;
        if (p->ifa_flags & IFF_LOOPBACK) continue;
        char ip[64];
        const char *tag = NULL;
        if (p->ifa_addr->sa_family == AF_INET) {
            struct sockaddr_in *sin = (struct sockaddr_in *)p->ifa_addr;
            if (!inet_ntop(AF_INET, &sin->sin_addr, ip, sizeof(ip))) continue;
            if (strncmp(ip, "169.254.", 8) == 0) continue;
            tag = "4";
        } else if (p->ifa_addr->sa_family == AF_INET6) {
            struct sockaddr_in6 *s6 = (struct sockaddr_in6 *)p->ifa_addr;
            if (!inet_ntop(AF_INET6, &s6->sin6_addr, ip, sizeof(ip))) continue;
            /* 只保留全局地址与 ULA，链路本地/回环无法直接跨网使用 */
            if (strncmp(ip, "fe80", 4) == 0 || strcmp(ip, "::1") == 0) continue;
            if (strncmp(ip, "fd", 2) != 0 && strncmp(ip, "fc", 2) != 0 &&
                strncmp(ip, "2", 1) != 0 && strncmp(ip, "3", 1) != 0) continue;
            tag = "6";
        } else {
            continue;
        }
        int n = snprintf(out + used, outsz - used, "%s%s|%s", used ? "\n" : "", tag, ip);
        if (n <= 0 || (size_t)n >= outsz - used) break;
        used += (size_t)n;
    }
    freeifaddrs(ifa);
}

static int parse_err(const char *line, char *err, size_t errsz);

/* 握手。返回 0 成功，负值失败；本机开启加密时把会话密钥写进 ckey。 */
static int handshake(int fd, uint8_t ckey[32], char *err, size_t errsz)
{
    char *b64name = b64_encode(g_name, strlen(g_name));
    if (!b64name) return -1;

    char buf[768];
    uint8_t cnonce[16];
    memset(cnonce, 0, sizeof(cnonce));
    if (g_crypt) {
        gen_nonce(cnonce);
        char *b64n = b64_encode((const char *)cnonce, 16);
        if (!b64n) {
            free(b64name);
            return -1;
        }
        snprintf(buf, sizeof(buf), "HELLO 2 %s %s %s\n", g_uuid, b64name, b64n);
        free(b64n);
    } else {
        snprintf(buf, sizeof(buf), "HELLO 1 %s %s\n", g_uuid, b64name);
    }
    free(b64name);

    if (send_str(fd, buf) != 0) {
        snprintf(err, errsz, "发送握手失败");
        return -1;
    }
    char line[1024];
    if (read_line(fd, line, sizeof(line)) <= 0) {
        LOGI("hs: no response (crypt=%d)", g_crypt);
        snprintf(err, errsz, "对方未响应");
        return -2;
    }
    LOGI("hs: crypt=%d resp=[%s]", g_crypt, line);
    if (strncmp(line, "ERR", 3) == 0) {
        parse_err(line, err, errsz);
        /* ERR 2 是加密/握手配置不匹配：重试一万次也一样，交给上层直接报错 */
        int ecode = atoi(line + 4);
        return ecode == 2 ? -3 : -2;
    }
    if (strncmp(line, "WELCOME 2 ", 10) != 0) {
        if (g_crypt) {
            snprintf(err, errsz, "对方未开启加密传输，请让对方设置同一口令");
            return -3;
        }
        if (strncmp(line, "WELCOME", 7) != 0) {
            snprintf(err, errsz, "对方未响应");
            return -2;
        }
        return 0;
    }
    if (!g_crypt) {
        snprintf(err, errsz, "对方要求加密传输，本机未设置口令");
        return -3;
    }
    /* WELCOME 2 <b64名> <b64(snonce)>：设备名可能为空，最后一个 token 才是 nonce */
    char *wtok[8];
    int wnt = 0;
    char *save = NULL;
    for (char *t = strtok_r(line, " ", &save); t && wnt < 8;
         t = strtok_r(NULL, " ", &save)) {
        wtok[wnt++] = t;
    }
    char *b64sn = wnt >= 3 ? wtok[wnt - 1] : NULL;
    if (!b64sn) {
        snprintf(err, errsz, "握手数据异常");
        return -3;
    }
    size_t nlen = 0;
    uint8_t *sn = b64_decode(b64sn, &nlen);
    if (!sn || nlen != 16) {
        free(sn);
        snprintf(err, errsz, "握手数据异常");
        return -3;
    }
    if (ckey) derive_conn_key(cnonce, sn, ckey);
    free(sn);
    return 0;
}

static int parse_err(const char *line, char *err, size_t errsz)
{
    if (strncmp(line, "ERR ", 4) != 0) return 0;
    int code = atoi(line + 4);
    const char *msg = strchr(line + 4, ' ');
    if (code == 2) {
        /* 2 = 加密/握手类配置不匹配：把对方原话透出来，别让人对着"重连中"猜 */
        snprintf(err, errsz, "%s", msg ? msg : "对方拒绝了握手");
    } else if (code == 6) snprintf(err, errsz, "对方存储空间不足");
    else if (code == 11) snprintf(err, errsz, "对方连接数已满，请稍后再试");
    else if (code == 5) snprintf(err, errsz, "文件校验失败");
    else snprintf(err, errsz, "对方拒绝接收%s", msg ? msg : "");
    return -1;
}

static int send_text_impl(const char *ip, int port, const char *text, jlong id,
                          char *err, size_t errsz)
{
    int fd = connect_timeout(ip, port, 5000, NULL);
    if (fd < 0) {
        snprintf(err, errsz, "无法连接对方设备");
        return -1;
    }
    set_common_sockopt(fd);

    uint8_t ckey[32];
    memset(ckey, 0, sizeof(ckey));
    int rc = handshake(fd, ckey, err, errsz);
    if (rc != 0) { close(fd); return rc; }

    char *b64 = g_crypt ? enc_b64(ckey, text, strlen(text))
                        : b64_encode(text, strlen(text));
    if (!b64) { close(fd); return -1; }
    size_t need = strlen(b64) + 8;
    char *line = (char *)malloc(need);
    if (!line) { free(b64); close(fd); return -1; }
    snprintf(line, need, "TEXT %s\n", b64);
    free(b64);

    int ok = 0;
    if (send_str(fd, line) == 0) {
        char resp[512];
        if (read_line(fd, resp, sizeof(resp)) > 0) {
            ok = (strcmp(resp, "OK") == 0);
            if (!ok) parse_err(resp, err, errsz);
        }
    }
    free(line);
    close(fd);
    cb_progress(id, 1, 1, 0);
    if (!ok && err[0] == 0) snprintf(err, errsz, "发送失败");
    return ok ? 0 : -1;
}

static int send_file_impl(const char *ip, int port, int file_fd, const char *name,
                          int64_t size, jlong id, const char *uuid,
                          char *err, size_t errsz)
{
    /* 地址要用可更新的副本：对方 Wi-Fi 重连换了 IP 时要跟着换 */
    char cur_ip[48];
    snprintf(cur_ip, sizeof(cur_ip), "%s", ip ? ip : "");
    int cur_port = port;
    /* key 带上修改时间：同一个文件重发必然一致，换过文件则不会误续 */
    int64_t mtime = 0;
    struct stat fst;
    if (fstat(file_fd, &fst) == 0) mtime = (int64_t)fst.st_mtime;
    char key[17];
    resume_key3(name, size, mtime, key);

    uint8_t *buf = (uint8_t *)malloc(IO_CHUNK);
    if (!buf) {
        snprintf(err, errsz, "内存不足");
        return -1;
    }

    ll_task *task = task_find(id);
    int rc = -1;
    int64_t pause_acc = 0;
    int rounds = 0;        /* 总轮次，用于提示与退避 */
    int resumes = 0;       /* 传输中途断开的次数（这才是真正的"续传次数"） */
    int net_fails = 0;     /* 连续连不上的次数：Wi-Fi 还没恢复，不算续传失败 */
    int refused = 0;       /* 对方主机可达但端口被拒：多半是没开接收服务 */
    int64_t first_fail_ms = 0;
    int64_t deadline = now_ms() + RESUME_WINDOW_MS;

    for (;;) {
        if (task && task->cancelled) {
            snprintf(err, errsz, "已取消");
            rc = -2;
            break;
        }
        if (rounds > 0) {
            /* 网络没恢复就慢一点探，别把次数白白耗光；
             * 断过一次说明链路吃不住满速，退避也跟着拉长 */
            int wait_ms;
            if (net_fails > 0) {
                int sh = net_fails > 3 ? 3 : net_fails;
                wait_ms = 600 << sh;
                if (wait_ms > 5000) wait_ms = 5000;
            } else {
                int r = rounds > 4 ? 4 : rounds;
                wait_ms = 300 + 300 * r;
            }
            cb_retry(id, rounds, (jlong)wait_ms);
            sleep_wake((useconds_t)wait_ms);
            if (now_ms() > deadline) {
                snprintf(err, errsz, "等待网络恢复超时，进度已保留，网络好了点“继续”接着传");
                rc = -1;
                break;
            }
            /* 断线期间对方可能已换了 IP（DHCP 续租/重连），按 uuid 取最新地址 */
            char nip[48];
            int nport = cur_port;
            if (peer_lookup(uuid, nip, sizeof(nip), &nport)) {
                snprintf(cur_ip, sizeof(cur_ip), "%s", nip);
                cur_port = nport;
            }
            if (lseek(file_fd, 0, SEEK_SET) < 0) {
                snprintf(err, errsz, "该文件来自云盘，不支持断点续传，请先保存到本机再发送");
                rc = -1;
                break;
            }
        }
        rounds++;
        if (resumes > MAX_RESUME || net_fails > CONNECT_FAIL_MAX) {
            snprintf(err, errsz, "重连次数已用尽，进度已保留，可点“继续”接着传");
            rc = -1;
            break;
        }

        int cerr = 0;
        int fd = connect_timeout(cur_ip, cur_port, 3000, &cerr);
        if (fd < 0) {
            if (!first_fail_ms) first_fail_ms = now_ms();
            if (cerr == ECONNREFUSED) {
                /* 主机在、端口没人听：可能对方关了接收，也可能它刚换 IP。
                 * 不急着下结论——断网恢复、路由器换租都可能短暂出现这种错误。
                 * 只有在"确实听不到它的心跳"且持续 20 秒以上才判定没开服务。 */
                refused++;
                int online = peer_online(uuid);
                if (!online && refused >= 5 && now_ms() - first_fail_ms > 20000) {
                    snprintf(err, errsz,
                             "对方没有开启接收服务（或应用已退出），请在对方设备上打开接收开关");
                    rc = -1;
                    break;
                }
            } else {
                /* 本机没网/不可达：这一轮不算续传失败，等下一轮再试 */
                net_fails++;
            }
            snprintf(err, errsz, "网络未就绪，正在等待重连");
            continue;
        }
        refused = 0;
        first_fail_ms = 0;
        set_common_sockopt(fd);

        uint8_t ckey[32];
        memset(ckey, 0, sizeof(ckey));
        int hrc = handshake(fd, ckey, err, errsz);
        if (hrc != 0) {
            close(fd);
            if (hrc == -3) {   /* 口令/加密不匹配：重试只会一直撞，直接告诉用户 */
                rc = -1;
                break;
            }
            net_fails++;
            continue;
        }
        net_fails = 0;

        /* 文件名也加密：协议里该字段始终是 b64(密文)，加密关闭时就是普通 b64 */
        char *wirename = g_crypt ? enc_b64(ckey, name, strlen(name))
                                 : b64_encode(name, strlen(name));
        if (!wirename) {
            close(fd);
            snprintf(err, errsz, "内存不足");
            rc = -1;
            break;
        }
        char head[600];
        snprintf(head, sizeof(head), "FILE %s %lld %s\n", wirename, (long long)size, key);
        int hsend = send_str(fd, head);
        free(wirename);
        if (hsend != 0) {
            snprintf(err, errsz, "发送请求失败");
            close(fd);
            net_fails++;
            continue;
        }

        char resp[512] = {0};
        if (read_line(fd, resp, sizeof(resp)) <= 0) {
            snprintf(err, errsz, "对方无响应");
            close(fd);
            net_fails++;
            continue;
        }

        /* 对端告诉我们从哪续传 */
        int64_t offset = 0;
        if (strcmp(resp, "READY") == 0) {
            offset = 0;
        } else if (strncmp(resp, "RESUME ", 7) == 0) {
            offset = strtoll(resp + 7, NULL, 10);
            if (offset < 0 || offset > size) {
                /* 位置非法就没法对齐，重连让对端重新给出断点，绝不能当作 0 直接发 */
                snprintf(err, errsz, "对端返回的续传位置异常，正在重试");
                close(fd);
                continue;
            }
        } else if (strcmp(resp, "ALREADY") == 0) {
            /* 对端已有同名同大小文件（上次其实成功了），直接算完成 */
            close(fd);
            rc = 0;
            break;
        } else if (strncmp(resp, "ERR 1 ", 6) == 0) {
            /* 对端中断但保留了进度：重连继续，不是拒绝 */
            snprintf(err, errsz, "连接中断，正在续传");
            close(fd);
            resumes++;
            continue;
        } else {
            parse_err(resp, err, errsz);
            if (g_crypt && strncmp(resp, "ERR 5", 5) == 0) {
                snprintf(err, errsz, "校验失败：口令与对方不一致，或文件在传输中被改");
            }
            close(fd);
            break;   /* 对端明确拒绝（空间不足/校验失败等），重试无意义 */
        }

        /* 整文件 sha 校验：先把 [0, offset) 读一遍喂进去（本地读，不进网络） */
        ll_sha256_ctx sha;
        ll_sha256_init(&sha);
        int64_t skipped = 0;
        int skip_failed = 0;
        while (skipped < offset) {
            size_t want = (offset - skipped) > IO_CHUNK ? IO_CHUNK : (size_t)(offset - skipped);
            ssize_t n = read(file_fd, buf, want);
            if (n <= 0) {
                skip_failed = 1;
                break;
            }
            ll_sha256_update(&sha, buf, (size_t)n);
            skipped += n;
        }
        if (skip_failed) {
            snprintf(err, errsz, "续传定位失败，正在重试");
            close(fd);
            continue;
        }
        if (offset > 0) cb_progress(id, offset, (jlong)size, 0);

        int64_t sent = offset;
        int64_t last_t = now_ms(), last_bytes = offset;
        int failed = 0;
        int cancelled = 0;

        while (sent < size) {
            if (task && task->cancelled) {
                snprintf(err, errsz, "已取消");
                failed = 1;
                cancelled = 1;
                break;
            }
            size_t chunk = resumes > 0 ? (IO_CHUNK / 2) : IO_CHUNK;
            size_t want = (size - sent) > (int64_t)chunk ? chunk : (size_t)(size - sent);
            /* 顺序读，兼容 SAF 管道型 fd（不支持 pread） */
            size_t got = 0;
            while (got < want) {
                ssize_t n = read(file_fd, buf + got, want - got);
                if (n > 0) { got += (size_t)n; continue; }
                if (n == 0) break;
                if (errno == EINTR) continue;
                snprintf(err, errsz, "读取文件失败：%s", strerror(errno));
                failed = 1;
                break;
            }
            if (failed) break;
            if (got == 0) {   /* 文件在发送过程中被截断 */
                snprintf(err, errsz, "文件已被修改，传输中止");
                failed = 1;
                break;
            }

            ll_sha256_update(&sha, buf, got);
            /* 加密只影响链路，哈希仍按明文算，对端解完再校验才一致 */
            if (g_crypt) xcrypt_data(ckey, sent, buf, got);
            if (send_all(fd, buf, got) != 0) {
                snprintf(err, errsz, "网络中断：%s", strerror(errno));
                failed = 1;
                break;
            }
            sent += (int64_t)got;

            int64_t t = now_ms();
            if (t - last_t >= 200) {
                int64_t dt = t - last_t;
                jlong speed = dt > 0 ? (jlong)((sent - last_bytes) * 1000 / dt) : 0;
                cb_progress(id, sent, (jlong)size, speed);
                last_t = t;
                last_bytes = sent;
            }

            /* 轻微节流：持续满速会把部分手机的 WiFi 驱动顶到复位，间歇几毫秒即可 */
            pause_acc += (int64_t)got;
            /* 已经断过一次说明这条链路吃不住满速：块减半、歇得更久，
             * 用一点速度换"不再断" */
            int64_t thr = resumes > 0 ? (THROTTLE_BYTES / 2) : THROTTLE_BYTES;
            if (pause_acc >= thr) {
                usleep(resumes > 0 ? 5000 : 2000);
                pause_acc = 0;
            }
        }

        if (cancelled) {
            close(fd);
            rc = -2;
            break;
        }
        if (failed) {
            close(fd);
            resumes++;
            rc = -1;
            continue;   /* 断线：下一轮带 RESUME 续传 */
        }

        if (sent == size) {
            uint8_t digest[32];
            char hex[65];
            ll_sha256_final(&sha, digest);
            ll_sha256_hex(digest, hex);
            char tail[80];
            snprintf(tail, sizeof(tail), "%s\n", hex);
            if (send_str(fd, tail) != 0) {
                snprintf(err, errsz, "网络中断");
                close(fd);
                continue;
            }
            char done_line[256] = {0};
            if (read_line(fd, done_line, sizeof(done_line)) <= 0) {
                snprintf(err, errsz, "等待确认超时");
                close(fd);
                continue;
            }
            if (strcmp(done_line, "OK") != 0) {
                parse_err(done_line, err, errsz);
                if (err[0] == 0) snprintf(err, errsz, "对方未能保存文件");
                if (g_crypt && strncmp(done_line, "ERR 5", 5) == 0) {
                    snprintf(err, errsz, "校验失败：口令与对方不一致，或文件在传输中被改");
                }
                close(fd);
                break;   /* 对端校验失败等，重试也没用 */
            }
            close(fd);
            rc = 0;
            break;
        }
        close(fd);
    }

    free(buf);

    if (rc == 0) {
        if (size > 0) cb_progress(id, size, size, 0);
        else cb_progress(id, 1, 1, 0);
        return 0;
    }
    if (rc != -2 && !strstr(err, "没有开启接收服务")) {
        char more[96];
        snprintf(more, sizeof(more), "（已重连 %d 次，分片保留 24 小时，可点继续）", rounds);
        size_t l = strlen(err);
        if (l + strlen(more) + 1 < errsz) {
            if (err[0]) strcat(err, " ");
            strcat(err, more);
        }
    }
    return -1;
}

/* ------------------------------------------------------------------ */
/* JNI 接口                                                            */
/* ------------------------------------------------------------------ */

/* 停止：先让所有线程退出并 join，再关 fd。
 * 必须 join —— 否则马上重新 start 时旧线程会继续使用新的全局 fd，
 * 出现两个 accept 线程抢同一个监听套接字（改名重启场景必现）。 */
static void stop_locked(void)
{
    int was_running = g_running;
    g_running = 0;
    g_gen++;

    if (g_listen_fd >= 0) shutdown(g_listen_fd, SHUT_RDWR);
    if (g_udp_fd >= 0) shutdown(g_udp_fd, SHUT_RDWR);

    if (g_started_mask & 1) pthread_join(g_accept_tid, NULL);
    if (g_started_mask & 2) pthread_join(g_udp_tid, NULL);
    if (g_started_mask & 4) pthread_join(g_beacon_tid, NULL);
    if (g_started_mask & 8) pthread_join(g_expire_tid, NULL);
    g_started_mask = 0;

    if (g_listen_fd >= 0) { close(g_listen_fd); g_listen_fd = -1; }
    if (g_udp_fd >= 0) { close(g_udp_fd); g_udp_fd = -1; }

    if (was_running) LOGI("server threads joined");
}

JNIEXPORT jint JNICALL
Java_com_lanlink_app_NativeBridge_nativeStart(JNIEnv *env, jobject thiz,
                                              jint port, jstring jname,
                                              jstring jsave_dir, jstring juuid)
{
    (void)thiz;
    if (g_running) return 0;
    if (!ensure_callbacks(env)) return -10;

    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    const char *dir = (*env)->GetStringUTFChars(env, jsave_dir, NULL);
    const char *uuid = (*env)->GetStringUTFChars(env, juuid, NULL);
    if (!name || !dir || !uuid) return -11;

    snprintf(g_name, sizeof(g_name), "%s", name);
    snprintf(g_save_dir, sizeof(g_save_dir), "%s", dir);
    snprintf(g_uuid, sizeof(g_uuid), "%s", uuid);
    g_port = port > 0 ? port : DEFAULT_PORT;

    (*env)->ReleaseStringUTFChars(env, jname, name);
    (*env)->ReleaseStringUTFChars(env, jsave_dir, dir);
    (*env)->ReleaseStringUTFChars(env, juuid, uuid);

    mkdirs(g_save_dir);
    clean_stale_parts(g_save_dir);
    memset(g_peers, 0, sizeof(g_peers));

    /* TCP 监听（IPv4/IPv6 双栈） */
    int one = 1;
    g_listen_fd = open_listen_socket(g_port);
    if (g_listen_fd < 0) return -2;

    /* UDP 广播 */
    g_udp_fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (g_udp_fd < 0) {
        close(g_listen_fd);
        g_listen_fd = -1;
        return -4;
    }
    setsockopt(g_udp_fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    setsockopt(g_udp_fd, SOL_SOCKET, SO_BROADCAST, &one, sizeof(one));
    int rcvbuf = 256 * 1024;
    setsockopt(g_udp_fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
    struct timeval utv;
    utv.tv_sec = 0;
    utv.tv_usec = 500 * 1000;   /* 500ms 超时，用于响应 stop */
    setsockopt(g_udp_fd, SOL_SOCKET, SO_RCVTIMEO, &utv, sizeof(utv));

    struct sockaddr_in ua;
    memset(&ua, 0, sizeof(ua));
    ua.sin_family = AF_INET;
    ua.sin_port = htons(DISCOVERY_PORT);
    ua.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(g_udp_fd, (struct sockaddr *)&ua, sizeof(ua)) != 0) {
        close(g_udp_fd);
        g_udp_fd = -1;
        close(g_listen_fd);
        g_listen_fd = -1;
        return -5;
    }

    join_multicast(g_udp_fd);

    g_running = 1;
    g_gen++;
    g_started_mask = 0;

    /* 线程均为 joinable，stop 时统一回收；逐个记录，创建失败也能安全回收 */
    if (pthread_create(&g_accept_tid, NULL, accept_thread, (void *)(intptr_t)g_listen_fd) == 0)
        g_started_mask |= 1;
    if ((g_started_mask & 1) &&
        pthread_create(&g_udp_tid, NULL, discover_thread, (void *)(intptr_t)g_udp_fd) == 0)
        g_started_mask |= 2;
    if ((g_started_mask & 2) &&
        pthread_create(&g_beacon_tid, NULL, beacon_thread, (void *)(intptr_t)g_udp_fd) == 0)
        g_started_mask |= 4;
    if ((g_started_mask & 4) &&
        pthread_create(&g_expire_tid, NULL, expire_thread, NULL) == 0)
        g_started_mask |= 8;

    if (g_started_mask != 15) {
        LOGE("pthread_create failed mask=%d", g_started_mask);
        stop_locked();
        return -6;
    }

    char ip[48];
    get_local_ip(ip, sizeof(ip));
    cb_server(1, ip, g_port, "ok");
    LOGI("server started on %s:%d", ip, g_port);
    return 0;
}

/* ------------------------------------------------------------------ */
/* 客户端：列对方目录、从对方拉文件                                      */
/* ------------------------------------------------------------------ */

static int open_peer_conn(const char *ip, int port, uint8_t ckey[32],
                         char *err, size_t errsz)
{
    int fd = connect_timeout(ip, port, 5000, NULL);
    if (fd < 0) {
        snprintf(err, errsz, "无法连接对方设备");
        return -1;
    }
    set_common_sockopt(fd);
    if (ckey) memset(ckey, 0, 32);
    if (handshake(fd, ckey, err, errsz) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/* 把 b64 名字里的不安全字符去掉，用于 part 临时文件命名 */
static void part_key_of(const char *b64name, char *out, size_t outsz)
{
    ll_sha256_ctx sha;
    ll_sha256_init(&sha);
    ll_sha256_update(&sha, b64name, strlen(b64name));
    uint8_t dig[32];
    ll_sha256_final(&sha, dig);
    char hex[65];
    ll_sha256_hex(dig, hex);
    snprintf(out, outsz, "%.16s", hex);
}

/* 返回列表文本：每行 name<TAB>size<TAB>mtime；失败返回 #ERR<TAB>原因 */
static char *list_dir_impl(const char *ip, int port)
{
    char err[256] = {0};
    uint8_t ckey[32];
    int fd = open_peer_conn(ip, port, ckey, err, sizeof(err));
    if (fd < 0) {
        size_t need = strlen(err) + 8;
        char *o = (char *)malloc(need);
        if (o) snprintf(o, need, "#ERR\t%s", err);
        return o;
    }
    if (send_str(fd, "LIST\n") != 0) {
        close(fd);
        return strdup("#ERR\t发送失败");
    }
    char line[1024];
    if (read_line(fd, line, sizeof(line)) <= 0 || strncmp(line, "LS ", 3) != 0) {
        close(fd);
        return strdup("#ERR\t对方未响应");
    }
    int n = atoi(line + 3);
    if (n < 0) n = 0;
    if (n > 2000) n = 2000;

    size_t cap = 256 + (size_t)n * 320;
    char *out = (char *)malloc(cap);
    if (!out) {
        close(fd);
        return NULL;
    }
    size_t used = 0;
    out[0] = 0;
    for (int i = 0; i < n; i++) {
        int r = read_line(fd, line, sizeof(line));
        if (r <= 0) break;
        if (strncmp(line, "ENT ", 4) != 0) break;
        char *sv = NULL;
        char *b64 = strtok_r(line + 4, " ", &sv);
        char *sz = strtok_r(NULL, " ", &sv);
        char *mt = strtok_r(NULL, " ", &sv);
        if (!b64) continue;
        size_t nlen = 0;
        uint8_t *nb = dec_b64(g_crypt ? ckey : NULL, b64, &nlen);
        if (!nb || nlen == 0) {
            free(nb);
            continue;
        }
        /* 把制表符/换行等会破坏行格式的字符清掉，保证 Kotlin 侧好解析 */
        char name[512];
        size_t cp = nlen < sizeof(name) - 1 ? nlen : sizeof(name) - 1;
        memcpy(name, nb, cp);
        name[cp] = 0;
        free(nb);
        for (size_t k = 0; k < cp; k++) {
            if (name[k] == '\t' || name[k] == '\n' || name[k] == '\r') name[k] = ' ';
        }
        int w = snprintf(out + used, cap - used, "%s\t%s\t%s\n", name,
                         sz ? sz : "0", mt ? mt : "0");
        if (w <= 0 || (size_t)w >= cap - used) break;
        used += (size_t)w;
    }
    read_line(fd, line, sizeof(line)); /* END，读不到也不影响 */
    close(fd);
    return out;
}

typedef struct {
    char ip[64];
    int port;
    char name[1024];
    jlong id;
} ll_get_req;

static void fetch_run(const char *ip, int port, const char *name, jlong id)
{
    char err[256] = {0};
    uint8_t ckey[32];
    int fd = open_peer_conn(ip, port, ckey, err, sizeof(err));
    if (fd < 0) {
        cb_error(id, 2, err);
        return;
    }

    /* 文件名在链路上可能就是密文：本地 part 用它的哈希命名，两端一致即可 */
    char *wire = g_crypt ? enc_b64(ckey, name, strlen(name))
                         : b64_encode(name, strlen(name));
    if (!wire) {
        close(fd);
        cb_error(id, 2, "内存不足");
        return;
    }
    char key[24];
    part_key_of(wire, key, sizeof(key));
    char part[768];
    snprintf(part, sizeof(part), "%s/.llget_%s.part", g_save_dir, key);

    int64_t have = 0;
    struct stat st;
    if (stat(part, &st) == 0 && S_ISREG(st.st_mode)) have = (int64_t)st.st_size;

    size_t need = strlen(wire) + 40;
    char *req = (char *)malloc(need);
    if (!req) {
        free(wire);
        close(fd);
        cb_error(id, 2, "内存不足");
        return;
    }
    snprintf(req, need, "GET %s %lld\n", wire, (long long)have);
    int s = send_str(fd, req);
    free(req);
    if (s != 0) {
        close(fd);
        cb_error(id, 1, "发送请求失败");
        return;
    }

    char line[1024];
    if (read_line(fd, line, sizeof(line)) <= 0) {
        close(fd);
        cb_error(id, 1, "对方未响应");
        return;
    }
    if (strncmp(line, "ERR", 3) == 0) {
        parse_err(line, err, sizeof(err));
        close(fd);
        cb_error(id, 4, err);
        return;
    }
    if (strncmp(line, "DATA ", 5) != 0) {
        close(fd);
        cb_error(id, 4, "对方响应异常");
        return;
    }
    int64_t size = strtoll(line + 5, NULL, 10);
    char *sp = strchr(line + 5, ' ');
    int64_t off = sp ? strtoll(sp + 1, NULL, 10) : 0;
    if (size < 0) size = 0;
    if (off < 0 || off > size) off = 0;

    int pfd = open(part, O_RDWR | O_CREAT, 0644);
    if (pfd < 0) {
        close(fd);
        cb_error(id, 6, "本地无法写入缓存文件");
        return;
    }
    /* 服务端给的起点和本地已有长度不一致时，以服务端为准截断，避免拼出坏文件 */
    if (have != off) {
        if (ftruncate(pfd, off) != 0) off = 0;
        if (lseek(pfd, off, SEEK_SET) != off) off = 0;
    }

    ll_sha256_ctx sha;
    ll_sha256_init(&sha);
    if (off > 0) sha_feed_fd_range(pfd, 0, off, &sha);

    uint8_t *buf = (uint8_t *)malloc(IO_CHUNK);
    if (!buf) {
        close(pfd);
        close(fd);
        cb_error(id, 2, "内存不足");
        return;
    }
    int64_t got = off;
    int64_t left = size - off;
    int64_t last_report = 0;
    struct timeval t0, t1;
    gettimeofday(&t0, NULL);
    int fail = 0;
    while (left > 0) {
        ll_task *task = task_find(id);
        if (task && task->cancelled) {
            fail = 2;
            break;
        }
        size_t want = left > IO_CHUNK ? IO_CHUNK : (size_t)left;
        ssize_t r = recv(fd, buf, want, 0);
        if (r == 0) { fail = 1; break; }
        if (r < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) continue;
            fail = 1;
            break;
        }
        if (g_crypt) xcrypt_data(ckey, got, buf, (size_t)r);
        if (write(pfd, buf, (size_t)r) != r) { fail = 3; break; }
        ll_sha256_update(&sha, buf, (size_t)r);
        got += r;
        left -= r;
        gettimeofday(&t1, NULL);
        int64_t dt = (t1.tv_sec - t0.tv_sec) * 1000 + (t1.tv_usec - t0.tv_usec) / 1000;
        if (dt >= 200) {
            int64_t speed = (got - last_report) * 1000 / (dt > 0 ? dt : 1);
            cb_progress(id, got, size, speed);
            last_report = got;
            t0 = t1;
        }
    }
    free(buf);

    if (fail != 0) {
        if (fail == 2) {
            char m[64];
            snprintf(m, sizeof(m), "ERR 10 cancelled\n");
            send_str(fd, m);
        }
        close(pfd);
        close(fd);
        cb_progress(id, got, size, 0);
        if (fail == 3) cb_error(id, 6, "写入本地失败，可能是存储空间不足");
        else if (fail == 2) cb_error(id, 10, "已取消");
        else cb_error(id, 1, "连接中断，已下部分保留，再点一次可续传");
        return;
    }

    if (read_line(fd, line, sizeof(line)) <= 0 || strncmp(line, "SHA ", 4) != 0) {
        close(pfd);
        close(fd);
        cb_error(id, 5, "没收到校验值，已下部分保留，可重试续传");
        return;
    }
    char expect[80];
    snprintf(expect, sizeof(expect), "%s", line + 4);
    uint8_t dig[32];
    ll_sha256_final(&sha, dig);
    char hex[65];
    ll_sha256_hex(dig, hex);
    close(pfd);
    close(fd);

    if (strcasecmp(hex, expect) != 0) {
        unlink(part);
        cb_error(id, 5, g_crypt ? "校验失败：口令与对方不一致，请核对两边的口令"
                                : "校验失败，文件已损坏，请重试");
        return;
    }

    char safe[512];
    snprintf(safe, sizeof(safe), "%s", name_is_safe(name) ? name : "lanlink_file");

    char dest[768];
    unique_path(g_save_dir, safe, dest, sizeof(dest));
    if (rename(part, dest) != 0) {
        free(wire);
        cb_error(id, 6, "保存失败");
        return;
    }
    free(wire);
    cb_progress(id, size, size, 0);
    cb_received(id, safe, dest, size);
}

static void *get_thread(void *arg)
{
    ll_get_req *r = (ll_get_req *)arg;
    fetch_run(r->ip, r->port, r->name, r->id);
    free(r);
    return NULL;
}

JNIEXPORT jstring JNICALL
Java_com_lanlink_app_NativeBridge_nativeListDir(JNIEnv *env, jobject thiz,
                                                jstring jip, jint port)
{
    (void)thiz;
    if (!jip) return NULL;
    const char *ip = (*env)->GetStringUTFChars(env, jip, NULL);
    if (!ip) return NULL;
    char *out = list_dir_impl(ip, (int)port);
    (*env)->ReleaseStringUTFChars(env, jip, ip);
    if (!out) return NULL;
    jstring js = (*env)->NewStringUTF(env, out);
    free(out);
    return js;
}

JNIEXPORT jint JNICALL
Java_com_lanlink_app_NativeBridge_nativeFetchFile(JNIEnv *env, jobject thiz,
                                                  jstring jip, jint port,
                                                  jstring jname, jlong id)
{
    (void)thiz;
    if (!jip || !jname) return -1;
    const char *ip = (*env)->GetStringUTFChars(env, jip, NULL);
    const char *nm = (*env)->GetStringUTFChars(env, jname, NULL);
    if (!ip || !nm) {
        if (ip) (*env)->ReleaseStringUTFChars(env, jip, ip);
        if (nm) (*env)->ReleaseStringUTFChars(env, jname, nm);
        return -1;
    }
    ll_get_req *r = (ll_get_req *)calloc(1, sizeof(ll_get_req));
    if (!r) {
        (*env)->ReleaseStringUTFChars(env, jip, ip);
        (*env)->ReleaseStringUTFChars(env, jname, nm);
        return -1;
    }
    snprintf(r->ip, sizeof(r->ip), "%s", ip);
    snprintf(r->name, sizeof(r->name), "%s", nm);
    r->port = (int)port;
    r->id = id;
    (*env)->ReleaseStringUTFChars(env, jip, ip);
    (*env)->ReleaseStringUTFChars(env, jname, nm);

    task_register(id);
    pthread_t th;
    if (pthread_create(&th, NULL, get_thread, r) != 0) {
        free(r);
        task_done(id);
        return -2;
    }
    pthread_detach(th);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_lanlink_app_NativeBridge_nativeStop(JNIEnv *env, jobject thiz)
{
    (void)env;
    (void)thiz;
    if (!g_running && !g_started_mask) return;
    stop_locked();
    memset(g_peers, 0, sizeof(g_peers));
    /* 注意：这里不清空任务取消标记。关闭“接收”不应该把正在发送的任务一起掐掉，
     * 发送连接有自己的生命周期，由用户显式取消。 */
    cb_server(0, "", 0, "stopped");
    LOGI("server stopped");
}

JNIEXPORT jstring JNICALL
Java_com_lanlink_app_NativeBridge_nativeLocalIp(JNIEnv *env, jobject thiz)
{
    (void)thiz;
    char ip[48];
    get_local_ip(ip, sizeof(ip));
    return utf(env, ip);
}

JNIEXPORT void JNICALL
Java_com_lanlink_app_NativeBridge_nativeKick(JNIEnv *env, jobject thiz)
{
    (void)env;
    (void)thiz;
    g_beacon_kick = 1;
    g_wake_epoch++;      /* 网络恢复：正在退避等待的重传立刻重连 */
}

JNIEXPORT jstring JNICALL
Java_com_lanlink_app_NativeBridge_nativeLocalIps(JNIEnv *env, jobject thiz)
{
    (void)thiz;
    char buf[1024];
    collect_local_ips(buf, sizeof(buf));
    return utf(env, buf);
}

JNIEXPORT jlong JNICALL
Java_com_lanlink_app_NativeBridge_nativeSendFile(JNIEnv *env, jobject thiz,
                                                 jstring jip, jint port, jint file_fd,
                                                 jstring jname, jlong size, jlong task_id,
                                                 jstring juuid)
{
    (void)thiz;
    const char *ip = (*env)->GetStringUTFChars(env, jip, NULL);
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    const char *uuid = juuid ? (*env)->GetStringUTFChars(env, juuid, NULL) : NULL;
    if (!ip || !name) {
        if (ip) (*env)->ReleaseStringUTFChars(env, jip, ip);
        if (name) (*env)->ReleaseStringUTFChars(env, jname, name);
        if (uuid) (*env)->ReleaseStringUTFChars(env, juuid, uuid);
        close(file_fd);
        return -1;
    }

    jlong id = task_id;
    task_register(id);
    char err[256] = {0};
    int rc = send_file_impl(ip, port, file_fd, name, size, id, uuid, err, sizeof(err));

    (*env)->ReleaseStringUTFChars(env, jip, ip);
    (*env)->ReleaseStringUTFChars(env, jname, name);
    if (uuid) (*env)->ReleaseStringUTFChars(env, juuid, uuid);

    close(file_fd);
    if (rc != 0) cb_error(id, 20, err[0] ? err : "发送失败");
    task_done(id);
    return id;
}

JNIEXPORT jlong JNICALL
Java_com_lanlink_app_NativeBridge_nativeSendText(JNIEnv *env, jobject thiz,
                                                 jstring jip, jint port, jstring jtext,
                                                 jlong task_id)
{
    (void)thiz;
    const char *ip = (*env)->GetStringUTFChars(env, jip, NULL);
    const char *text = (*env)->GetStringUTFChars(env, jtext, NULL);
    if (!ip || !text) return -1;

    jlong id = task_id;
    task_register(id);
    char err[256] = {0};
    int rc = send_text_impl(ip, port, text, id, err, sizeof(err));

    (*env)->ReleaseStringUTFChars(env, jip, ip);
    (*env)->ReleaseStringUTFChars(env, jtext, text);

    if (rc != 0) cb_error(id, 21, err[0] ? err : "发送失败");
    task_done(id);
    return id;
}

JNIEXPORT void JNICALL
Java_com_lanlink_app_NativeBridge_nativeCancel(JNIEnv *env, jobject thiz, jlong id)
{
    (void)env;
    (void)thiz;
    pthread_mutex_lock(&g_task_lock);
    for (int i = 0; i < MAX_TASKS; i++) {
        if (g_tasks[i].active && g_tasks[i].id == id) g_tasks[i].cancelled = 1;
    }
    pthread_mutex_unlock(&g_task_lock);
}

JNIEXPORT jint JNICALL
Java_com_lanlink_app_NativeBridge_nativeSetKey(JNIEnv *env, jobject thiz, jstring jpass)
{
    (void)thiz;
    if (!jpass) {
        g_crypt = 0;
        memset(g_mkey, 0, sizeof(g_mkey));
        return 0;
    }
    const char *pass = (*env)->GetStringUTFChars(env, jpass, NULL);
    if (!pass) return -1;
    size_t len = strlen(pass);
    if (len == 0) {
        g_crypt = 0;
        memset(g_mkey, 0, sizeof(g_mkey));
    } else {
        ll_sha256_ctx s;
        ll_sha256_init(&s);
        ll_sha256_update(&s, "lanlink-master", 14);
        ll_sha256_update(&s, pass, len);
        ll_sha256_final(&s, g_mkey);
        g_crypt = 1;
    }
    (*env)->ReleaseStringUTFChars(env, jpass, pass);
    return g_crypt;
}

JNIEXPORT void JNICALL
Java_com_lanlink_app_NativeBridge_nativeInit(JNIEnv *env, jobject thiz)
{
    (void)thiz;
    ensure_callbacks(env);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}