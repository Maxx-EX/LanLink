/* AES-256 加密方向 + CTR。S 盒用 GF(2^8) 逆元 + 仿射变换现算，
 * 避免手抄 256 字节表抄错一个数就整段悄悄出错的隐患。 */
#include "aes.h"
#include <string.h>
#include <pthread.h>

static uint8_t g_sbox[256];
static uint8_t g_rsbox[256];
static pthread_once_t g_once = PTHREAD_ONCE_INIT;

static uint8_t gmul(uint8_t a, uint8_t b)
{
    uint8_t p = 0;
    for (int i = 0; i < 8; i++) {
        if (b & 1) p ^= a;
        uint8_t hi = (uint8_t)(a & 0x80);
        a = (uint8_t)(a << 1);
        if (hi) a ^= 0x1b;
        b = (uint8_t)(b >> 1);
    }
    return p;
}

static uint8_t ginv(uint8_t a)
{
    if (!a) return 0;
    for (int x = 1; x < 256; x++) {
        if (gmul(a, (uint8_t)x) == 1) return (uint8_t)x;
    }
    return 0;
}

static void build_tables(void)
{
    for (int i = 0; i < 256; i++) {
        uint8_t x = ginv((uint8_t)i);
        uint8_t y = (uint8_t)((x << 1) | (x >> 7));
        uint8_t z = (uint8_t)((y << 1) | (y >> 7));
        uint8_t w = (uint8_t)((z << 1) | (z >> 7));
        uint8_t v = (uint8_t)((w << 1) | (w >> 7));
        uint8_t s = (uint8_t)(x ^ y ^ z ^ w ^ v ^ 0x63);
        g_sbox[i] = s;
        g_rsbox[s] = (uint8_t)i;
    }
}

void ll_aes256_init(ll_aes256 *a, const uint8_t key[32])
{
    pthread_once(&g_once, build_tables);

    static const uint8_t rcon[11] = {0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36};
    const int nk = 8, nr = 14;
    a->nr = nr;

    uint8_t *w = a->rk;
    memcpy(w, key, 32);
    int total = 4 * (nr + 1);
    for (int i = nk; i < total; i++) {
        uint8_t t[4];
        memcpy(t, w + (i - 1) * 4, 4);
        if (i % nk == 0) {
            uint8_t tmp = t[0];
            t[0] = g_sbox[t[1]];
            t[1] = g_sbox[t[2]];
            t[2] = g_sbox[t[3]];
            t[3] = g_sbox[tmp];
            t[0] ^= rcon[i / nk];
        } else if (i % nk == 4) {
            for (int k = 0; k < 4; k++) t[k] = g_sbox[t[k]];
        }
        for (int k = 0; k < 4; k++) w[i * 4 + k] = (uint8_t)(w[(i - nk) * 4 + k] ^ t[k]);
    }
}

static void add_round_key(uint8_t s[16], const uint8_t *rk)
{
    for (int i = 0; i < 16; i++) s[i] ^= rk[i];
}

static void sub_bytes(uint8_t s[16])
{
    for (int i = 0; i < 16; i++) s[i] = g_sbox[s[i]];
}

/* 状态按列存：s[col*4 + row] */
static void shift_rows(uint8_t s[16])
{
    uint8_t t;
    t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t;
    t = s[2]; s[2] = s[10]; s[10] = t; t = s[6]; s[6] = s[14]; s[14] = t;
    t = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = s[3]; s[3] = t;
}

static uint8_t xtime(uint8_t v)
{
    return (uint8_t)((v << 1) ^ ((v & 0x80) ? 0x1b : 0));
}

static void mix_columns(uint8_t s[16])
{
    for (int c = 0; c < 4; c++) {
        uint8_t *p = s + c * 4;
        uint8_t a0 = p[0], a1 = p[1], a2 = p[2], a3 = p[3];
        uint8_t t = (uint8_t)(a0 ^ a1 ^ a2 ^ a3);
        p[0] = (uint8_t)(a0 ^ t ^ xtime((uint8_t)(a0 ^ a1)));
        p[1] = (uint8_t)(a1 ^ t ^ xtime((uint8_t)(a1 ^ a2)));
        p[2] = (uint8_t)(a2 ^ t ^ xtime((uint8_t)(a2 ^ a3)));
        p[3] = (uint8_t)(a3 ^ t ^ xtime((uint8_t)(a3 ^ a0)));
    }
}

static void encrypt_block(ll_aes256 *a, const uint8_t in[16], uint8_t out[16])
{
    uint8_t s[16];
    memcpy(s, in, 16);
    add_round_key(s, a->rk);
    for (int round = 1; round < a->nr; round++) {
        sub_bytes(s);
        shift_rows(s);
        mix_columns(s);
        add_round_key(s, a->rk + round * 16);
    }
    sub_bytes(s);
    shift_rows(s);
    add_round_key(s, a->rk + a->nr * 16);
    memcpy(out, s, 16);
}

void ll_aes256_ctr_skip(ll_aes256 *a, uint64_t ctr, size_t skip, uint8_t *buf, size_t len)
{
    /* skip：从当前块的 skip 字节处开始取流，用于断点续传按非 16 对齐的偏移继续 */
    if (skip >= 16) skip = 0;
    uint8_t blk[16], ks[16];
    size_t done = 0;
    int first = 1;
    while (done < len) {
        memset(blk, 0, 16);
        blk[0] = (uint8_t)(ctr >> 56);
        blk[1] = (uint8_t)(ctr >> 48);
        blk[2] = (uint8_t)(ctr >> 40);
        blk[3] = (uint8_t)(ctr >> 32);
        blk[4] = (uint8_t)(ctr >> 24);
        blk[5] = (uint8_t)(ctr >> 16);
        blk[6] = (uint8_t)(ctr >> 8);
        blk[7] = (uint8_t)ctr;
        encrypt_block(a, blk, ks);
        size_t start = first ? skip : 0;
        first = 0;
        size_t n = 16 - start;
        if (n > len - done) n = len - done;
        for (size_t i = 0; i < n; i++) buf[done + i] ^= ks[start + i];
        done += n;
        ctr++;
    }
}

void ll_aes256_ctr(ll_aes256 *a, uint64_t ctr, uint8_t *buf, size_t len)
{
    uint8_t blk[16], ks[16];
    size_t off = 0;
    while (off < len) {
        memset(blk, 0, 16);
        blk[0] = (uint8_t)(ctr >> 56);
        blk[1] = (uint8_t)(ctr >> 48);
        blk[2] = (uint8_t)(ctr >> 40);
        blk[3] = (uint8_t)(ctr >> 32);
        blk[4] = (uint8_t)(ctr >> 24);
        blk[5] = (uint8_t)(ctr >> 16);
        blk[6] = (uint8_t)(ctr >> 8);
        blk[7] = (uint8_t)ctr;
        encrypt_block(a, blk, ks);
        size_t n = len - off < 16 ? len - off : 16;
        for (size_t i = 0; i < n; i++) buf[off + i] ^= ks[i];
        off += n;
        ctr++;
    }
}
