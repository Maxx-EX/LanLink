#ifndef LANLINK_SHA256_H
#define LANLINK_SHA256_H

#include <stddef.h>
#include <stdint.h>

typedef struct {
    uint32_t state[8];
    uint64_t bitlen;
    uint8_t  buf[64];
    size_t   buflen;
} ll_sha256_ctx;

void ll_sha256_init(ll_sha256_ctx *ctx);
void ll_sha256_update(ll_sha256_ctx *ctx, const void *data, size_t len);
void ll_sha256_final(ll_sha256_ctx *ctx, uint8_t out[32]);
void ll_sha256_hex(const uint8_t digest[32], char out[65]);

#endif