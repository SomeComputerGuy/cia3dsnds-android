#include "aes_armv8.h"

#include <stddef.h>
#include <stdatomic.h>
#include <string.h>

#ifdef __aarch64__

#include <arm_neon.h>
#include <sys/auxv.h>
#include <asm/hwcap.h>

/* _Atomic, not a plain int: available() is reached both under the
 * process mutex (decrypt calls) and without it (nativeCiaProfile),
 * so concurrent first calls raced on the cache. Relaxed is enough --
 * every writer stores the same value getauxval reports. */
static _Atomic int g_have_aes = -1;

int cia3ds_aes_arm_available(void) {
    int v = atomic_load_explicit(&g_have_aes, memory_order_relaxed);
    if (v < 0) {
        unsigned long hw = getauxval(AT_HWCAP);
        v = (hw & HWCAP_AES) ? 1 : 0;
        atomic_store_explicit(&g_have_aes, v, memory_order_relaxed);
    }
    return v;
}

/* The AES intrinsics below carry target("aes") themselves: callers only
 * reach them after cia3ds_aes_arm_available() passes (HWCAP_AES), so no
 * other translation unit needs the crypto extension. */
void __attribute__((target("aes"))) cia3ds_aes_arm_encrypt(int nr, const uint8_t *rk,
                            const uint8_t *in, uint8_t *out) {
    uint8x16_t state = vld1q_u8(in);
    for (int i = 0; i < nr - 1; ++i) {
        state = vaeseq_u8(state, vld1q_u8(rk + i * 16));
        state = vaesmcq_u8(state);
    }
    state = vaeseq_u8(state, vld1q_u8(rk + (nr - 1) * 16));
    state = veorq_u8(state, vld1q_u8(rk + nr * 16));
    vst1q_u8(out, state);
}

void __attribute__((target("aes"))) cia3ds_aes_arm_decrypt(int nr, const uint8_t *rk,
                            const uint8_t *in, uint8_t *out) {
    uint8x16_t state = vld1q_u8(in);
    for (int i = 0; i < nr - 1; ++i) {
        state = vaesdq_u8(state, vld1q_u8(rk + i * 16));
        state = vaesimcq_u8(state);
    }
    state = vaesdq_u8(state, vld1q_u8(rk + (nr - 1) * 16));
    state = veorq_u8(state, vld1q_u8(rk + nr * 16));
    vst1q_u8(out, state);
}

void __attribute__((target("aes"))) cia3ds_aes_armv8_build_dec_schedule(uint8_t *out_rk,
                                         const uint8_t *fwd_rk,
                                         int nr) {
    vst1q_u8(out_rk, vld1q_u8(fwd_rk + nr * 16));
    for (int i = 1; i < nr; ++i) {
        uint8x16_t k = vld1q_u8(fwd_rk + (nr - i) * 16);
        vst1q_u8(out_rk + i * 16, vaesimcq_u8(k));
    }
    vst1q_u8(out_rk + nr * 16, vld1q_u8(fwd_rk));
}

#else

int cia3ds_aes_arm_available(void) { return 0; }

void cia3ds_aes_arm_encrypt(int nr, const uint8_t *rk,
                            const uint8_t *in, uint8_t *out) {
    (void)nr; (void)rk; (void)in; (void)out;
}

void cia3ds_aes_arm_decrypt(int nr, const uint8_t *rk,
                            const uint8_t *in, uint8_t *out) {
    (void)nr; (void)rk; (void)in; (void)out;
}

void cia3ds_aes_armv8_build_dec_schedule(uint8_t *out_rk,
                                         const uint8_t *fwd_rk,
                                         int nr) {
    (void)out_rk; (void)fwd_rk; (void)nr;
}

#endif
