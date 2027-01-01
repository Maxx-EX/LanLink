/*
 * glass.c —— 液态玻璃的模糊内核（纯 C，不依赖 RenderEffect / AGSL）
 *
 * Android 12 才有 RenderEffect 实时模糊，Android 13 才有 AGSL 着色器；
 * 这里用三次 box blur 近似高斯，滑动窗口累加，复杂度 O(w*h)，任何版本都能跑，
 * 所以 Android 7/8/9 上的液态玻璃也是真模糊，不是拿半透明色块假装。
 */
#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <math.h>

/* 单通道纵向 box blur，src/dst 为 width*height 的单通道数组 */
static void box_h(const int *src, int *dst, int w, int h, int r) {
    int win = r * 2 + 1;
    for (int y = 0; y < h; y++) {
        const int *row = src + (size_t) y * w;
        int *out = dst + (size_t) y * w;
        long sum = 0;
        /* 边缘用首/尾像素补齐，避免四周发黑 */
        sum += (long) row[0] * (r + 1);
        for (int x = 0; x < r; x++) sum += (long) row[x < w ? x : w - 1];
        for (int x = 0; x < w; x++) {
            int add = x + r;
            int sub = x - r - 1;
            if (add >= w) add = w - 1;
            sum += row[add];
            if (sub >= 0) sum -= row[sub];
            else sum -= row[0];
            out[x] = (int) (sum / win);
        }
    }
}

static void box_v(const int *src, int *dst, int w, int h, int r) {
    int win = r * 2 + 1;
    for (int x = 0; x < w; x++) {
        long sum = 0;
        sum += (long) src[x] * (r + 1);
        for (int y = 0; y < r; y++) sum += src[(size_t) (y < h ? y : h - 1) * w + x];
        for (int y = 0; y < h; y++) {
            int add = y + r;
            int sub = y - r - 1;
            if (add >= h) add = h - 1;
            sum += src[(size_t) add * w + x];
            if (sub >= 0) sum -= src[(size_t) sub * w + x];
            else sum -= src[x];
            dst[(size_t) y * w + x] = (int) (sum / win);
        }
    }
}

static void blur_plane(int *plane, int w, int h, int r, int passes, int *tmp) {
    if (r <= 0) return;
    if (r > (w < h ? w : h) / 2) r = (w < h ? w : h) / 2;
    if (r <= 0) return;
    for (int i = 0; i < passes; i++) {
        box_h(plane, tmp, w, h, r);
        memcpy(plane, tmp, (size_t) w * h * sizeof(int));
        box_v(plane, tmp, w, h, r);
        memcpy(plane, tmp, (size_t) w * h * sizeof(int));
    }
}

/*
 * 就地模糊 ARGB_8888 像素数组。
 * radius 是按像素的模糊半径，传 0 直接返回。
 */
JNIEXPORT void JNICALL
Java_com_lanlink_app_NativeBridge_nativeBlur(JNIEnv *env, jclass cls,
                                             jintArray pixels, jint w, jint h, jint radius) {
    if (!pixels || w <= 0 || h <= 0 || radius <= 0) return;
    jsize len = (*env)->GetArrayLength(env, pixels);
    if (len < w * h) return;

    jint *px = (*env)->GetPrimitiveArrayCritical(env, pixels, NULL);
    if (!px) return;

    int *plane = (int *) malloc((size_t) w * h * sizeof(int) * 2);
    if (!plane) {
        (*env)->ReleasePrimitiveArrayCritical(env, pixels, px, JNI_ABORT);
        return;
    }
    int *tmp = plane + (size_t) w * h;

    /* 三个通道分开做，避免跨越字节进位把颜色搅乱 */
    for (int ch = 0; ch < 4; ch++) {
        if (ch == 3) continue; /* alpha 不动，保持玻璃面板的不透明度 */
        int shift = ch * 8;
        for (int i = 0; i < w * h; i++) plane[i] = (px[i] >> shift) & 0xFF;
        /* 半径 r 的三次 box ≈ 高斯，sigma 约等于 r */
        blur_plane(plane, w, h, (int) (radius * 0.6f) + 1, 3, tmp);
        for (int i = 0; i < w * h; i++) {
            int v = plane[i] & 0xFF;
            px[i] = (px[i] & ~(0xFF << shift)) | (v << shift);
        }
    }
    free(plane);
    (*env)->ReleasePrimitiveArrayCritical(env, pixels, px, 0);
}
