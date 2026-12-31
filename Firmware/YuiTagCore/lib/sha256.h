#ifndef SHA256_H
#define SHA256_H

#include <stdint.h>
#include <stddef.h>

#define SHA256_HASH_LEN 32

void sha256(const uint8_t *data, size_t len, uint8_t hash[SHA256_HASH_LEN]);
void hmac_sha256_key16_prefix(const uint8_t key[16],
                              const uint8_t *prefix, size_t prefixLen,
                              const uint8_t *data, size_t len,
                              uint8_t out[SHA256_HASH_LEN]);
void hmac_sha256_key16(const uint8_t key[16], const uint8_t *data, size_t len, uint8_t out[SHA256_HASH_LEN]);

#endif
