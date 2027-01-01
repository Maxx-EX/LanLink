/* AES-256（仅加密方向）+ CTR 模式，用于局域网传输的端到端加密。
 * 只实现加密方向：CTR 解密与加密是同一运算，省一半代码和一半出错机会。 */
#ifndef LANLINK_AES_H
#define LANLINK_AES_H

#include <stddef.h>
#include <stdint.h>

typedef struct {
    uint8_t rk[240]; /* 15 轮密钥 × 16 字节 */
    int nr;
} ll_aes256;

void ll_aes256_init(ll_aes256 *a, const uint8_t key[32]);

/* 用一个 128 位计数器块加密一段数据（原地）。ctr 是起始块号，按大端递增。
 * 同一 ctr + 同一 key 再跑一次即可还原明文。 */
void ll_aes256_ctr(ll_aes256 *a, uint64_t ctr, uint8_t *buf, size_t len);

/* 同 ll_aes256_ctr，但从当前块的第 skip 字节开始取流（续传按字节偏移继续用） */
void ll_aes256_ctr_skip(ll_aes256 *a, uint64_t ctr, size_t skip, uint8_t *buf, size_t len);

#endif /* LANLINK_AES_H */
