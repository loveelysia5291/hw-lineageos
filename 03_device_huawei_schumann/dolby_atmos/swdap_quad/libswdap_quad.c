/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * 2-in-4-out AudioEffect wrapper around Huawei's stock /odm/lib64/soundfx/libswdap.so.
 *
 * Stock EMUI 10 AudioFlinger feeds 2ch (AUDIO_CHANNEL_OUT_STEREO = 0x3) into libswdap.so
 * and receives 4ch (AUDIO_CHANNEL_OUT_QUAD = 0x33) output for the 4x TFA9874 SmartPAs.
 * Standard AOSP AudioFlinger passes matching in=0x33, out=0x33 to insert effects, which
 * causes libswdap.so's Dap2Process::configure() to default mInChannelFormat to 2ch (0x22)
 * and fail dap_cpdp_prepare(), falling back to DAP_BYPASSED (only 2 speakers play).
 *
 * This wrapper presents in=0x33, out=0x33 to AOSP AudioFlinger while presenting the stock
 * in=0x3, out=0x33 configuration to the real libswdap.so.
 *
 * Important implementation details (matching stock EMUI / libswdap.so behaviour):
 *  - effect_config_t::outputCfg.accessMode is WRITE, inputCfg.accessMode is READ.
 *  - libswdap.so's EffectContext::process() must be called with the SAME buffer as both
 *    input and output (stock EMUI in-place model).  With distinct buffers, its internal
 *    4ch copy for QUAD (0x33) only copies frames*2 floats (half of the data), leaving
 *    the second half of every 20 ms AudioFlinger buffer zero -> periodic buzz / "電音".
 *    We therefore zero a 4ch-capacity scratch buffer, pack the stereo pair at its front,
 *    call real process() in-place (shared in/out), then memcpy the full 4ch result into
 *    AudioFlinger's outBuffer.  The zeroing also covers the first block's 256-frame
 *    look-ahead tail.
 *  - The audio data is never clamped, scaled or otherwise altered here.
 *  - GET_CONFIG is rewritten to report the 0x33 -> 0x33 configuration we advertise to
 *    AudioFlinger, while SET_CONFIG hands the stock 0x3 -> 0x33 layout to libswdap.so.
 *  - All Dolby tuning commands (EFFECT_CMD_SET_PARAM, proprietary tuning IDs 0x04/0x05/
 *    0x12/0x21, DsManager opcodes, etc.) are passed through untouched.
 */

#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define LOG_TAG "SwdapQuad"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define AUDIO_CHANNEL_OUT_STEREO 0x3u
#define AUDIO_CHANNEL_OUT_QUAD   0x33u
#define AUDIO_FORMAT_PCM_FLOAT   0x5u

/* AOSP <system/media/audio_effects/include/audio_effects/effect_common.h> command IDs
 * (must match the vendor prebuilt libswdap.so's own switch table). */
#define EFFECT_CMD_INIT          0u
#define EFFECT_CMD_SET_CONFIG    1u
#define EFFECT_CMD_RESET         2u
#define EFFECT_CMD_ENABLE        3u
#define EFFECT_CMD_DISABLE       4u
#define EFFECT_CMD_SET_PARAM     5u
#define EFFECT_CMD_GET_CONFIG    14u

#define EFFECT_BUFFER_ACCESS_WRITE 0u
#define EFFECT_BUFFER_ACCESS_READ  1u

#define REAL_LIBSWDAP_PATH "/odm/lib64/soundfx/libswdap.so"

/* AudioFlinger's primary output period on this device is 960 frames (20 ms @ 48 kHz).
 * 4096 frames = 85 ms gives plenty of headroom while keeping the scratch allocation
 * fixed and lock-protected (no realloc on the audio thread in the normal path). */
#define WRAP_SCRATCH_FRAMES 4096u
/* Diagnostic: log boundary-jump vs mid-block slope ratio every 50 process() calls.
 * Set to 0 for a completely silent audio thread.  Never modifies samples. */
#ifndef SWDAP_QUAD_DIAG
#define SWDAP_QUAD_DIAG 0
#endif
#define WRAP_DIAG_INTERVAL 50u

typedef struct effect_uuid_s {
    uint32_t timeLow;
    uint16_t timeMid;
    uint16_t timeHiAndVersion;
    uint16_t clockSeq;
    uint8_t  node[6];
} effect_uuid_t;

typedef struct effect_descriptor_s {
    effect_uuid_t type;
    effect_uuid_t uuid;
    uint32_t apiVersion;
    uint32_t flags;
    uint16_t cpuLoad;
    uint16_t memoryUsage;
    char name[64];
    char implementor[64];
} effect_descriptor_t;

typedef struct audio_buffer_s {
    size_t frameCount;
    union {
        void    *raw;
        float   *f32;
        int32_t *s32;
        int16_t *s16;
        uint8_t *u8;
    };
} audio_buffer_t;

typedef struct buffer_provider_s {
    int32_t (*getBuffer)(void *cookie, audio_buffer_t *buffer);
    int32_t (*releaseBuffer)(void *cookie, audio_buffer_t *buffer);
    void *cookie;
} buffer_provider_t;

typedef struct buffer_config_s {
    audio_buffer_t buffer;
    uint32_t samplingRate;
    uint32_t channels;
    buffer_provider_t bufferProvider;
    uint8_t format;
    uint8_t accessMode;
    uint16_t mask;
} buffer_config_t;

typedef struct effect_config_s {
    buffer_config_t inputCfg;
    buffer_config_t outputCfg;
} effect_config_t;

typedef struct effect_interface_s **effect_handle_t;

struct effect_interface_s {
    int32_t (*process)(effect_handle_t self, audio_buffer_t *inBuffer, audio_buffer_t *outBuffer);
    int32_t (*command)(effect_handle_t self, uint32_t cmdCode, uint32_t cmdSize,
                       void *pCmdData, uint32_t *replySize, void *pReplyData);
    int32_t (*get_descriptor)(effect_handle_t self, effect_descriptor_t *pDescriptor);
    int32_t (*process_reverse)(effect_handle_t self, audio_buffer_t *inBuffer, audio_buffer_t *outBuffer);
};

typedef struct audio_effect_library_s {
    uint32_t tag;
    uint32_t version;
    const char *name;
    const char *implementor;
    int32_t (*create_effect)(const effect_uuid_t *uuid, int32_t sessionId, int32_t ioId,
                             effect_handle_t *pHandle);
    int32_t (*release_effect)(effect_handle_t handle);
    int32_t (*get_descriptor)(const effect_uuid_t *uuid, effect_descriptor_t *pDescriptor);
} audio_effect_library_t;

#if SWDAP_QUAD_DIAG
#define GZ_FREQS 10u
static const float g_gz_freqs[GZ_FREQS] = {
    100.0f, 300.0f, 440.0f, 700.0f, 1500.0f, 2200.0f, 3000.0f, 5200.0f, 6000.0f, 10000.0f
};
#endif

typedef struct swdap_quad_ctx {
    const struct effect_interface_s *itfe;
    effect_handle_t real;
    pthread_mutex_t lock;

    int quad_upmix;    /* AF sees 0x33->0x33; libswdap gets 0x3->0x33 */
    int is_float;      /* AF buffer format is PCM_FLOAT */
    int first_process; /* zero output buffer on the first call after config/reset/enable */
    int warned_format;

    /* 4-channel capacity: libswdap may process in-place over the input buffer. */
    float scratch[WRAP_SCRATCH_FRAMES * 4];

#if SWDAP_QUAD_DIAG
    uint32_t diag_calls;
    int diag_has_prev;
    float diag_prev_last[4];
    double diag_boundary_sum;
    float diag_boundary_max;
    double diag_mid_sum;
    uint32_t diag_nonfinite;
    int32_t diag_last_rc;
    float diag_max_in;
    float diag_max_out;
    /* Spectrum probe: per-channel Goertzel accumulators over a 1 s (50 call) window. */
    double gz_re[4][GZ_FREQS];
    double gz_im[4][GZ_FREQS];
    double gz_osc_re[GZ_FREQS];
    double gz_osc_im[GZ_FREQS];
    double gz_cos[GZ_FREQS];
    double gz_sin[GZ_FREQS];
    uint64_t gz_samples;
#endif
} swdap_quad_ctx_t;

static void *g_real_so = NULL;
static audio_effect_library_t *g_real_lib = NULL;
static pthread_once_t g_real_once = PTHREAD_ONCE_INIT;

/* Stock libswdap.so DlbSecurityCheck::check() calls property_get("ro.build.version.emui", ...).
 * LineageOS does not expose that property to vendor hal_audio_default under SELinux Enforcing,
 * causing libswdap to silently fall back to uncalibrated device-processing-disabled mode.
 * Patching libswdap.so's own .got/.got.plt entry for property_get avoids SELinux/prop edits. */
#define LIBSWDAP_GOT_PROPERTY_GET 0x163c98UL

static int (*g_real_property_get)(const char *key, char *value, const char *default_value) = NULL;

static int hook_property_get(const char *key, char *value, const char *default_value) {
    if (key && value && strcmp(key, "ro.build.version.emui") == 0) {
        static const char kEmui[] = "EmotionUI_10.1.0";
        memcpy(value, kEmui, sizeof(kEmui));
        return (int)(sizeof(kEmui) - 1u);
    }
    if (g_real_property_get) {
        return g_real_property_get(key, value, default_value);
    }
    if (value && default_value) {
        size_t len = strlen(default_value);
        if (len > 91u) len = 91u;
        memcpy(value, default_value, len);
        value[len] = '\0';
        return (int)len;
    }
    if (value) value[0] = '\0';
    return 0;
}

static int patch_swdap_phdr_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    int *patched = (int *)data;
    if (!info->dlpi_name || !strstr(info->dlpi_name, "libswdap.so")) {
        return 0;
    }
    /* Skip ourselves if named similarly; match the real /odm/lib64/soundfx/libswdap.so */
    if (!strstr(info->dlpi_name, "/odm/")) {
        return 0;
    }
    uintptr_t slot_addr = (uintptr_t)info->dlpi_addr + LIBSWDAP_GOT_PROPERTY_GET;
    uintptr_t *slot = (uintptr_t *)slot_addr;
    if (*slot != (uintptr_t)g_real_property_get) {
        ALOGE("property_get GOT mismatch at %p (got=%p expected=%p)",
              slot, (void *)(*slot), (void *)g_real_property_get);
        return 1;
    }
    long page_sz = sysconf(_SC_PAGESIZE);
    if (page_sz <= 0) page_sz = 4096;
    uintptr_t page = slot_addr & ~((uintptr_t)page_sz - 1u);
    if (mprotect((void *)page, (size_t)page_sz, PROT_READ | PROT_WRITE) != 0) {
        ALOGE("mprotect RW failed for %p", (void *)page);
        return 1;
    }
    *slot = (uintptr_t)&hook_property_get;
    mprotect((void *)page, (size_t)page_sz, PROT_READ);
    *patched = 1;
    ALOGI("Patched libswdap.so property_get GOT at %p", slot);
    return 1;
}

static void load_real_lib_once(void) {
    void *libcutils = dlopen("libcutils.so", RTLD_LAZY);
    if (libcutils) {
        g_real_property_get = (int (*)(const char *, char *, const char *))
                dlsym(libcutils, "property_get");
    }
    if (!g_real_property_get) {
        g_real_property_get = (int (*)(const char *, char *, const char *))
                dlsym(RTLD_DEFAULT, "property_get");
    }

    g_real_so = dlopen(REAL_LIBSWDAP_PATH, RTLD_NOW);
    if (!g_real_so) {
        ALOGE("dlopen(%s) failed: %s", REAL_LIBSWDAP_PATH, dlerror());
        return;
    }

    if (g_real_property_get) {
        int patched = 0;
        dl_iterate_phdr(patch_swdap_phdr_cb, &patched);
        if (!patched) {
            ALOGE("Failed to patch property_get GOT in %s", REAL_LIBSWDAP_PATH);
        }
    }

    g_real_lib = (audio_effect_library_t *)dlsym(g_real_so, "AELI");
    if (!g_real_lib) {
        ALOGE("dlsym(AELI) failed: %s", dlerror());
        return;
    }
    ALOGI("Loaded real %s (AELI=%p tag=0x%x ver=0x%x)",
          REAL_LIBSWDAP_PATH, g_real_lib, g_real_lib->tag, g_real_lib->version);
}

static int ensure_real_lib(void) {
    pthread_once(&g_real_once, load_real_lib_once);
    return g_real_lib ? 0 : -1;
}

static void reset_diag_locked(swdap_quad_ctx_t *ctx) {
#if SWDAP_QUAD_DIAG
    ctx->diag_calls = 0;
    ctx->diag_has_prev = 0;
    ctx->diag_boundary_sum = 0.0;
    ctx->diag_boundary_max = 0.0f;
    ctx->diag_mid_sum = 0.0;
    ctx->diag_nonfinite = 0;
    ctx->diag_last_rc = 0;
    ctx->diag_max_in = 0.0f;
    ctx->diag_max_out = 0.0f;
    memset(ctx->diag_prev_last, 0, sizeof(ctx->diag_prev_last));
    memset(ctx->gz_re, 0, sizeof(ctx->gz_re));
    memset(ctx->gz_im, 0, sizeof(ctx->gz_im));
    ctx->gz_samples = 0;
    for (unsigned int k = 0; k < GZ_FREQS; k++) {
        double w = 2.0 * 3.14159265358979323846 * (double)g_gz_freqs[k] / 48000.0;
        ctx->gz_cos[k] = cos(w);
        ctx->gz_sin[k] = sin(w);
        ctx->gz_osc_re[k] = 1.0;
        ctx->gz_osc_im[k] = 0.0;
    }
#else
    (void)ctx;
#endif
}

#if SWDAP_QUAD_DIAG
static void diag_update_locked(swdap_quad_ctx_t *ctx, const float *out, size_t frames,
                               int32_t rc, float in_peak) {
    if (!out || frames < 2) {
        return;
    }
    float out_peak = 0.0f;
    for (size_t i = 0; i < frames * 4u; i++) {
        float a = fabsf(out[i]);
        if (!(a <= 1e30f)) {
            ctx->diag_nonfinite++;
            break;
        }
        if (a > out_peak) {
            out_peak = a;
        }
    }
    if (in_peak > ctx->diag_max_in) {
        ctx->diag_max_in = in_peak;
    }
    if (out_peak > ctx->diag_max_out) {
        ctx->diag_max_out = out_peak;
    }
    if (ctx->diag_has_prev) {
        float d = 0.0f;
        for (unsigned int c = 0; c < 4u; c++) {
            float v = fabsf(out[c] - ctx->diag_prev_last[c]);
            if (v > d) {
                d = v;
            }
        }
        ctx->diag_boundary_sum += (double)d;
        if (d > ctx->diag_boundary_max) {
            ctx->diag_boundary_max = d;
        }
    }

    /* Sample 32 intra-block deltas (O(1) cost, no per-sample scan). */
    size_t step = frames / 32u;
    if (step < 1u) {
        step = 1u;
    }
    double mid_sum = 0.0;
    unsigned int mid_count = 0;
    for (size_t i = step; i < frames; i += step) {
        float d = 0.0f;
        for (unsigned int c = 0; c < 4u; c++) {
            float v = fabsf(out[i * 4u + c] - out[(i - 1u) * 4u + c]);
            if (v > d) {
                d = v;
            }
        }
        mid_sum += (double)d;
        mid_count++;
    }
    if (mid_count > 0u) {
        ctx->diag_mid_sum += mid_sum / (double)mid_count;
    }

    memcpy(ctx->diag_prev_last, out + (frames - 1u) * 4u, sizeof(float) * 4u);
    ctx->diag_has_prev = 1;
    ctx->diag_calls++;
    ctx->diag_last_rc = rc;

    /* Accumulate 1 s complex spectrum over all samples (diagnostic only). */
    for (size_t i = 0; i < frames; i++) {
        const float *s4 = out + i * 4u;
        for (unsigned int k = 0; k < GZ_FREQS; k++) {
            double or_ = ctx->gz_osc_re[k];
            double oi_ = ctx->gz_osc_im[k];
            ctx->gz_re[0][k] += (double)s4[0] * or_;
            ctx->gz_im[0][k] += (double)s4[0] * oi_;
            ctx->gz_re[1][k] += (double)s4[1] * or_;
            ctx->gz_im[1][k] += (double)s4[1] * oi_;
            ctx->gz_re[2][k] += (double)s4[2] * or_;
            ctx->gz_im[2][k] += (double)s4[2] * oi_;
            ctx->gz_re[3][k] += (double)s4[3] * or_;
            ctx->gz_im[3][k] += (double)s4[3] * oi_;
            double cw = ctx->gz_cos[k];
            double sw = ctx->gz_sin[k];
            ctx->gz_osc_re[k] = or_ * cw + oi_ * sw;
            ctx->gz_osc_im[k] = oi_ * cw - or_ * sw;
        }
    }
    ctx->gz_samples += (uint64_t)frames;

    if (ctx->diag_calls >= WRAP_DIAG_INTERVAL) {
        double bavg = ctx->diag_boundary_sum / (double)ctx->diag_calls;
        double mavg = ctx->diag_mid_sum / (double)ctx->diag_calls;
        ALOGI("diag calls=%u boundary_avg=%.5f mid_avg=%.5f ratio=%.2f bmax=%.5f nonfinite=%u last_rc=%d in_peak=%.4f out_peak=%.4f",
              ctx->diag_calls, bavg, mavg,
              (mavg > 1e-7 && mavg == mavg) ? (bavg / mavg) : 0.0,
              (double)ctx->diag_boundary_max, ctx->diag_nonfinite, ctx->diag_last_rc,
              (double)ctx->diag_max_in, (double)ctx->diag_max_out);
        if (ctx->gz_samples > 0) {
            double inv = 2.0 / (double)ctx->gz_samples;
            for (unsigned int c = 0; c < 4u; c++) {
                char line[160];
                int off = 0;
                for (unsigned int k = 0; k < GZ_FREQS; k++) {
                    double re = ctx->gz_re[c][k], im = ctx->gz_im[c][k];
                    double amp = sqrt(re * re + im * im) * inv;
                    double db = 20.0 * log10(amp + 1e-9);
                    off += snprintf(line + off, sizeof(line) - (size_t)off, " %.1f", db);
                }
                ALOGI("gz ch%u:%s (Hz:100 300 440 700 1500 2200 3000 5200 6000 10000)",
                      c, line);
            }
        }
        reset_diag_locked(ctx);
    }
}
#endif

static int32_t wrap_process(effect_handle_t self, audio_buffer_t *inBuffer, audio_buffer_t *outBuffer) {
    swdap_quad_ctx_t *ctx = (swdap_quad_ctx_t *)self;
    if (!ctx || !ctx->real || !(*ctx->real)->process) {
        return -22;
    }

    pthread_mutex_lock(&ctx->lock);

    /* Not configured as the quad wrapper path: behave exactly like the stock library. */
    if (!ctx->quad_upmix) {
        int32_t rc = (*ctx->real)->process(ctx->real, inBuffer, outBuffer);
        pthread_mutex_unlock(&ctx->lock);
        return rc;
    }

    if (!inBuffer || !outBuffer || !inBuffer->f32 || !outBuffer->f32) {
        pthread_mutex_unlock(&ctx->lock);
        return -22;
    }

    size_t frames = inBuffer->frameCount;
    if (outBuffer->frameCount < frames) {
        frames = outBuffer->frameCount;
    }
    if (frames == 0) {
        pthread_mutex_unlock(&ctx->lock);
        return 0;
    }

    /* The old wrapper let a non-float 0x33->0x33 config fall through and handed the
     * 4-channel AF buffer straight to the library configured for 2ch input.  Never do
     * that: abort this buffer with silence instead of feeding garbage channels. */
    if (!ctx->is_float) {
        memset(outBuffer->f32, 0, outBuffer->frameCount * 4u * sizeof(float));
        if (!ctx->warned_format) {
            ctx->warned_format = 1;
            ALOGE("process: non-float quad buffer rejected (is_float=0), output muted");
        }
        pthread_mutex_unlock(&ctx->lock);
        return -22;
    }

    float *work = ctx->scratch;
    int heap_work = 0;
    if (frames > WRAP_SCRATCH_FRAMES) {
        /* Unusual (>85 ms) buffer: allocate a temporary 4ch-capacity work buffer. */
        work = (float *)malloc(frames * 4u * sizeof(float));
        if (!work) {
            memset(outBuffer->f32, 0, outBuffer->frameCount * 4u * sizeof(float));
            pthread_mutex_unlock(&ctx->lock);
            return -12;
        }
        heap_work = 1;
    }

    /* Stock EMUI runs libswdap.so fully in-place: the same buffer carries the packed
     * stereo (FL,FR) input at its front and is overwritten with the 4-channel output.
     * libswdap.so's EffectContext::process() has a quad-output copy bug when in and out
     * are distinct buffers: its channel-mask -> channel-count mapping only knows 0x3f
     * (6ch) and 0x63f (8ch) and falls back to 2ch for QUAD (0x33), so it only memcpy's
     * frames*2 floats (= half of the 4ch data) into the output buffer.  The second half
     * of every 20 ms AF buffer was left zero -> 50 Hz-style "robotic" buzz every 960
     * frames.  Passing the same buffer as both in and out makes EffectContext skip that
     * copy entirely; the DAP writes the complete 4ch output in place.  We then copy the
     * 4ch result into AudioFlinger's outBuffer ourselves.
     *
     * Zero the whole work buffer first: the 256-frame look-ahead means the tail of the
     * very first processed block is not written, and it must be silence, not stale data. */
    memset(work, 0, frames * 4u * sizeof(float));
    const float *src = inBuffer->f32;
#if SWDAP_QUAD_DIAG
    float in_peak = 0.0f;
#endif
    for (size_t i = 0; i < frames; i++) {
        float l = src[i * 4u + 0u];
        float r = src[i * 4u + 1u];
        work[i * 2u + 0u] = l;
        work[i * 2u + 1u] = r;
#if SWDAP_QUAD_DIAG
        float al = fabsf(l), ar = fabsf(r);
        if (al > in_peak) in_peak = al;
        if (ar > in_peak) in_peak = ar;
#endif
    }

    audio_buffer_t shared;
    shared.frameCount = frames;
    shared.f32 = work;

    int32_t rc = (*ctx->real)->process(ctx->real, &shared, &shared);

    if (rc == 0) {
        memcpy(outBuffer->f32, work, frames * 4u * sizeof(float));
    } else {
        memset(outBuffer->f32, 0, frames * 4u * sizeof(float));
    }

    if (heap_work) {
        free(work);
    }

#if SWDAP_QUAD_DIAG
    if (outBuffer->f32 && frames > 0) {
        diag_update_locked(ctx, outBuffer->f32, frames, rc, in_peak);
    }
#endif

    pthread_mutex_unlock(&ctx->lock);
    return rc;
}

static int32_t wrap_command(effect_handle_t self, uint32_t cmdCode, uint32_t cmdSize,
                            void *pCmdData, uint32_t *replySize, void *pReplyData) {
    swdap_quad_ctx_t *ctx = (swdap_quad_ctx_t *)self;
    if (!ctx || !ctx->real || !(*ctx->real)->command) {
        return -22;
    }

    if (cmdCode == EFFECT_CMD_SET_CONFIG && pCmdData && cmdSize >= sizeof(effect_config_t)) {
        const effect_config_t *in_cfg = (const effect_config_t *)pCmdData;
        int quad_cfg = (in_cfg->inputCfg.channels == AUDIO_CHANNEL_OUT_QUAD &&
                        in_cfg->outputCfg.channels == AUDIO_CHANNEL_OUT_QUAD);
        int is_float = (in_cfg->inputCfg.format == AUDIO_FORMAT_PCM_FLOAT &&
                        in_cfg->outputCfg.format == AUDIO_FORMAT_PCM_FLOAT);

        pthread_mutex_lock(&ctx->lock);
        if (quad_cfg) {
            effect_config_t mod_cfg = *in_cfg;
            mod_cfg.inputCfg.channels = AUDIO_CHANNEL_OUT_STEREO;
            mod_cfg.outputCfg.channels = AUDIO_CHANNEL_OUT_QUAD;
            mod_cfg.inputCfg.accessMode = EFFECT_BUFFER_ACCESS_READ;
            mod_cfg.outputCfg.accessMode = EFFECT_BUFFER_ACCESS_WRITE;

            int32_t rc = (*ctx->real)->command(ctx->real, cmdCode, cmdSize, &mod_cfg,
                                                replySize, pReplyData);
            if (rc == 0) {
                ctx->quad_upmix = 1;
                ctx->is_float = is_float;
                ctx->first_process = 1;
                ctx->warned_format = 0;
                reset_diag_locked(ctx);
                ALOGI("SET_CONFIG quad 0x33->0x33 mapped to stock 0x3->0x33 rate=%u fmt=%u float=%d rc=0",
                      in_cfg->inputCfg.samplingRate, in_cfg->inputCfg.format, is_float);
            } else {
                ctx->quad_upmix = 0;
                ctx->is_float = 0;
                ALOGE("SET_CONFIG quad mapping failed rate=%u fmt=%u rc=%d",
                      in_cfg->inputCfg.samplingRate, in_cfg->inputCfg.format, rc);
            }
            pthread_mutex_unlock(&ctx->lock);
            return rc;
        }

        ctx->quad_upmix = 0;
        ctx->is_float = is_float;
        ctx->first_process = 1;
        reset_diag_locked(ctx);
        int32_t rc = (*ctx->real)->command(ctx->real, cmdCode, cmdSize, pCmdData,
                                           replySize, pReplyData);
        pthread_mutex_unlock(&ctx->lock);
        ALOGI("SET_CONFIG passthrough in=0x%x out=0x%x rate=%u fmt=%u rc=%d",
              in_cfg->inputCfg.channels, in_cfg->outputCfg.channels,
              in_cfg->inputCfg.samplingRate, in_cfg->inputCfg.format, rc);
        return rc;
    }

    if (cmdCode == EFFECT_CMD_GET_CONFIG && replySize && pReplyData &&
        *replySize >= sizeof(effect_config_t)) {
        pthread_mutex_lock(&ctx->lock);
        int quad = ctx->quad_upmix;
        int32_t rc = (*ctx->real)->command(ctx->real, cmdCode, cmdSize, pCmdData,
                                           replySize, pReplyData);
        if (rc == 0 && quad) {
            /* libswdap reports the 0x3->0x33 config it really uses; AudioFlinger must
             * keep seeing the 0x33->0x33 config this wrapper was configured with. */
            effect_config_t *rep = (effect_config_t *)pReplyData;
            if (rep->inputCfg.channels == AUDIO_CHANNEL_OUT_STEREO) {
                rep->inputCfg.channels = AUDIO_CHANNEL_OUT_QUAD;
            }
            if (rep->outputCfg.channels == AUDIO_CHANNEL_OUT_STEREO) {
                rep->outputCfg.channels = AUDIO_CHANNEL_OUT_QUAD;
            }
        }
        pthread_mutex_unlock(&ctx->lock);
        return rc;
    }

    if (cmdCode == EFFECT_CMD_RESET || cmdCode == EFFECT_CMD_ENABLE || cmdCode == EFFECT_CMD_DISABLE) {
        pthread_mutex_lock(&ctx->lock);
        int32_t rc = (*ctx->real)->command(ctx->real, cmdCode, cmdSize, pCmdData,
                                           replySize, pReplyData);
        if (rc == 0) {
            if (cmdCode == EFFECT_CMD_RESET || cmdCode == EFFECT_CMD_ENABLE) {
                ctx->first_process = 1;
            }
            reset_diag_locked(ctx);
        }
        pthread_mutex_unlock(&ctx->lock);
        return rc;
    }

    /* Everything else (EFFECT_CMD_SET_PARAM and Dolby's proprietary tuning commands) is
     * forwarded byte-for-byte to the stock library. */
    return (*ctx->real)->command(ctx->real, cmdCode, cmdSize, pCmdData, replySize, pReplyData);
}

static int32_t wrap_get_descriptor(effect_handle_t self, effect_descriptor_t *pDescriptor) {
    swdap_quad_ctx_t *ctx = (swdap_quad_ctx_t *)self;
    if (!ctx || !ctx->real || !(*ctx->real)->get_descriptor) {
        return -22;
    }
    return (*ctx->real)->get_descriptor(ctx->real, pDescriptor);
}

static int32_t wrap_process_reverse(effect_handle_t self, audio_buffer_t *inBuffer, audio_buffer_t *outBuffer) {
    swdap_quad_ctx_t *ctx = (swdap_quad_ctx_t *)self;
    if (!ctx || !ctx->real || !(*ctx->real)->process_reverse) {
        return -38;
    }
    return (*ctx->real)->process_reverse(ctx->real, inBuffer, outBuffer);
}

static const struct effect_interface_s g_wrap_itfe = {
    wrap_process,
    wrap_command,
    wrap_get_descriptor,
    wrap_process_reverse,
};

static int32_t lib_create_effect(const effect_uuid_t *uuid, int32_t sessionId, int32_t ioId,
                                 effect_handle_t *pHandle) {
    if (ensure_real_lib() != 0 || !g_real_lib->create_effect) {
        return -19;
    }
    effect_handle_t real_h = NULL;
    int32_t rc = g_real_lib->create_effect(uuid, sessionId, ioId, &real_h);
    if (rc != 0 || !real_h) {
        return rc;
    }
    swdap_quad_ctx_t *ctx = (swdap_quad_ctx_t *)calloc(1, sizeof(swdap_quad_ctx_t));
    if (!ctx) {
        g_real_lib->release_effect(real_h);
        return -12;
    }
    pthread_mutex_init(&ctx->lock, NULL);
    ctx->itfe = &g_wrap_itfe;
    ctx->real = real_h;
    ctx->first_process = 1;
    *pHandle = (effect_handle_t)ctx;
    return 0;
}

static int32_t lib_release_effect(effect_handle_t handle) {
    swdap_quad_ctx_t *ctx = (swdap_quad_ctx_t *)handle;
    if (!ctx) {
        return -22;
    }
    int32_t rc = 0;
    if (g_real_lib && g_real_lib->release_effect && ctx->real) {
        rc = g_real_lib->release_effect(ctx->real);
    }
    pthread_mutex_destroy(&ctx->lock);
    free(ctx);
    return rc;
}

static int32_t lib_get_descriptor(const effect_uuid_t *uuid, effect_descriptor_t *pDescriptor) {
    if (ensure_real_lib() != 0 || !g_real_lib->get_descriptor) {
        return -19;
    }
    return g_real_lib->get_descriptor(uuid, pDescriptor);
}

__attribute__((visibility("default")))
audio_effect_library_t AELI = {
    .tag = 0x41454c54u, /* 'AELT' */
    .version = 0x00030000u,
    .name = "Dolby SWDAP 2-to-4 Wrapper",
    .implementor = "LineageOS Schumann",
    .create_effect = lib_create_effect,
    .release_effect = lib_release_effect,
    .get_descriptor = lib_get_descriptor,
};