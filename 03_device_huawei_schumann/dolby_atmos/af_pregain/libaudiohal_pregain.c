/* SPDX-License-Identifier: Apache-2.0
 * Stock Huawei EffectDapController (updatePregain 0x10 + checkForBypass 0x12)
 * restoration inside audioserver via libaudiohal.so wrapper.
 *
 * Why this is needed:
 *   libswdap.so advertises EFFECT_FLAG_VOLUME_IND (0x80), so AudioMixer applies
 *   Track::mFinalVolume attenuation BEFORE libswdap runs. Stock EMUI's
 *   libaudioflinger.huawei.so (PlaybackThreadProxy::prepareTrack ->
 *   EffectDapController::updatePregain / checkForBypass) notifies libswdap of
 *   the maximum active track volume via EFFECT_CMD_SET_PARAM id 0x10 ('preg')
 *   in Q8.24 fixed-point and toggles idle bypass via id 0x12 when active
 *   tracks == 0. Without id 0x10, libswdap keeps pregain = 0 dB while AudioMixer
 *   attenuates PCM by -20..-45 dB, causing Movie mode's Volume Leveler / AGC /
 *   noise gate (volume-leveler-amount=4, volmax-boost=128) to pump after silence.
 */

#define _GNU_SOURCE
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define LOG_TAG "HwDolbyAfPregain"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define AUDIO_CHANNEL_OUT_QUAD 0x33u

/* AOSP Effect command codes (system/media/audio/include/system/audio_effect.h) */
#define EFFECT_CMD_RESET   2u
#define EFFECT_CMD_ENABLE  3u
#define EFFECT_CMD_DISABLE 4u
#define EFFECT_CMD_SET_PARAM 5u

/* Huawei / Dolby libswdap.so EffectContext::setParam command IDs */
#define DAP_PARAM_PREGAIN 0x10
#define DAP_PARAM_BYPASS  0x12

/* AOSP AudioMixer parameters (frameworks/av/media/libaudioprocessing/include/media/AudioMixer.h) */
#define AM_TARGET_TRACK       0x3000
#define AM_TARGET_VOLUME      0x3001
#define AM_TARGET_RAMP_VOLUME 0x3002

#define AM_PARAM_MIXER_CHANNEL_MASK 0x4006
#define AM_PARAM_VOLUME0 0x4200
#define AM_PARAM_VOLUME1 0x4201
#define AM_PARAM_VOLUME_MAX 0x4203

/* Vtable slot offsets in android::EffectsFactoryHalInterface / EffectHalInterface */
#define VTABLE_FACTORY_CREATE_EFFECT_IDX 12 /* +0x60 */
#define VTABLE_EFFECT_PROCESS_IDX         8 /* +0x40 */
#define VTABLE_EFFECT_COMMAND_IDX        10 /* +0x50 */
#define VTABLE_EFFECT_CLOSE_IDX          12 /* +0x60 */

/* 9d4921da-8225-4f29-aefa-39537a04bcaa (DAP FULL, matching libswdap.so @ 0x3587c) */
static const uint8_t kDolbyDapUuid[16] = {
    0xda, 0x21, 0x49, 0x9d, 0x25, 0x82, 0x29, 0x4f,
    0xfa, 0xae, 0x39, 0x53, 0x7a, 0x04, 0xbc, 0xaa
};

/* Referenced by trampoline.S (hidden so AArch64 adrp+lo12 works cleanly in -shared) */
__attribute__((visibility("hidden"))) void *g_stock_create_preferred_impl = NULL;
__attribute__((visibility("hidden"))) void *g_stock_is_null_uuid = NULL;
__attribute__((visibility("hidden"))) void *g_stock_devices_create = NULL;
__attribute__((visibility("hidden"))) void *g_stock_effects_create = NULL;
__attribute__((visibility("hidden"))) void *g_stock_cfi_check = NULL;

static void *g_stock_hal_so = NULL;
static pthread_once_t g_stock_once = PTHREAD_ONCE_INIT;

typedef int32_t (*fn_create_effect_t)(void *self, const uint8_t *uuid, int32_t session_id,
                                      int32_t io_id, int32_t device_id, void **effect_sp_out);
typedef int32_t (*fn_eff_process_t)(void *self);
typedef int32_t (*fn_eff_command_t)(void *self, uint32_t cmd_code, uint32_t cmd_size,
                                    void *cmd_data, uint32_t *reply_size, void *reply_data);
typedef int32_t (*fn_eff_close_t)(void *self);

typedef int32_t (*fn_am_create_t)(void *self, int name, uint32_t channel_mask,
                                  uint32_t format, int session_id);
typedef void (*fn_am_name_t)(void *self, int name);
typedef void (*fn_am_set_ch_masks_t)(void *self, int name, uint32_t track_mask, uint32_t mixer_mask);
typedef void (*fn_am_set_param_t)(void *self, int name, int target, int param, void *value);

static fn_create_effect_t g_orig_create_effect = NULL;
static fn_eff_process_t g_orig_eff_process = NULL;
static fn_eff_command_t g_orig_eff_command = NULL;
static fn_eff_close_t g_orig_eff_close = NULL;

static fn_am_create_t g_orig_am_create = NULL;
static fn_am_name_t g_orig_am_enable = NULL;
static fn_am_name_t g_orig_am_disable = NULL;
static fn_am_name_t g_orig_am_destroy = NULL;
static fn_am_set_ch_masks_t g_orig_am_set_ch_masks = NULL;
static fn_am_set_param_t g_orig_am_set_param = NULL;

/* Track state across AudioMixer instances */
#define MAX_MIXERS 8
#define MAX_TRACKS 64

typedef struct {
    int used;
    int name;
    int enabled;
    float vol[4];
} am_track_t;

typedef struct {
    void *mixer;
    int is_quad;
    am_track_t tracks[MAX_TRACKS];
} am_state_t;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static am_state_t g_mixers[MAX_MIXERS];
static void *g_quad_mixer = NULL;

static void *g_dap_effect = NULL;
static int g_dap_enabled = 0;
static int g_user_bypass = 0;
static int g_hw_bypass = -1;
static uint32_t g_last_pregain = 0;

static int patch_ptr_slot(void **slot, void *new_val, void **old_out) {
    if (!slot || !new_val) {
        return -1;
    }
    if (*slot == new_val) {
        return 0;
    }
    long page_sz = sysconf(_SC_PAGESIZE);
    if (page_sz <= 0) page_sz = 4096;
    uintptr_t addr = (uintptr_t)slot;
    uintptr_t page = addr & ~((uintptr_t)page_sz - 1u);
    if (mprotect((void *)page, (size_t)page_sz, PROT_READ | PROT_WRITE) != 0) {
        ALOGE("mprotect RW failed at %p", slot);
        return -1;
    }
    if (old_out && !*old_out) {
        *old_out = *slot;
    }
    *slot = new_val;
    /* Keep PROT_READ: vtable / RELRO / GOT.PLT stay non-writable after patching. */
    mprotect((void *)page, (size_t)page_sz, PROT_READ);
    return 0;
}

static am_state_t *get_mixer_locked(void *mixer, int create) {
    am_state_t *free_slot = NULL;
    for (int i = 0; i < MAX_MIXERS; i++) {
        if (g_mixers[i].mixer == mixer) {
            return &g_mixers[i];
        }
        if (!free_slot && g_mixers[i].mixer == NULL) {
            free_slot = &g_mixers[i];
        }
    }
    if (create && free_slot) {
        memset(free_slot, 0, sizeof(*free_slot));
        free_slot->mixer = mixer;
        return free_slot;
    }
    return NULL;
}

static am_track_t *get_track_locked(am_state_t *ms, int name, int create) {
    if (!ms) return NULL;
    am_track_t *free_slot = NULL;
    for (int i = 0; i < MAX_TRACKS; i++) {
        if (ms->tracks[i].used && ms->tracks[i].name == name) {
            return &ms->tracks[i];
        }
        if (!free_slot && !ms->tracks[i].used) {
            free_slot = &ms->tracks[i];
        }
    }
    if (create && free_slot) {
        memset(free_slot, 0, sizeof(*free_slot));
        free_slot->used = 1;
        free_slot->name = name;
        return free_slot;
    }
    return NULL;
}

static int32_t hook_am_create(void *self, int name, uint32_t channel_mask,
                              uint32_t format, int session_id) {
    int32_t rc = g_orig_am_create(self, name, channel_mask, format, session_id);
    if (rc == 0) {
        pthread_mutex_lock(&g_lock);
        am_state_t *ms = get_mixer_locked(self, 1);
        am_track_t *tr = get_track_locked(ms, name, 1);
        if (tr) {
            tr->enabled = 0;
            memset(tr->vol, 0, sizeof(tr->vol));
        }
        pthread_mutex_unlock(&g_lock);
    }
    return rc;
}

static void hook_am_enable(void *self, int name) {
    g_orig_am_enable(self, name);
    pthread_mutex_lock(&g_lock);
    am_state_t *ms = get_mixer_locked(self, 1);
    am_track_t *tr = get_track_locked(ms, name, 1);
    if (tr) {
        tr->enabled = 1;
    }
    pthread_mutex_unlock(&g_lock);
}

static void hook_am_disable(void *self, int name) {
    g_orig_am_disable(self, name);
    pthread_mutex_lock(&g_lock);
    am_state_t *ms = get_mixer_locked(self, 0);
    am_track_t *tr = get_track_locked(ms, name, 0);
    if (tr) {
        tr->enabled = 0;
    }
    pthread_mutex_unlock(&g_lock);
}

static void hook_am_destroy(void *self, int name) {
    g_orig_am_destroy(self, name);
    pthread_mutex_lock(&g_lock);
    am_state_t *ms = get_mixer_locked(self, 0);
    am_track_t *tr = get_track_locked(ms, name, 0);
    if (tr) {
        memset(tr, 0, sizeof(*tr));
    }
    pthread_mutex_unlock(&g_lock);
}

static void hook_am_set_ch_masks(void *self, int name, uint32_t track_mask, uint32_t mixer_mask) {
    g_orig_am_set_ch_masks(self, name, track_mask, mixer_mask);
    if (mixer_mask == AUDIO_CHANNEL_OUT_QUAD) {
        pthread_mutex_lock(&g_lock);
        am_state_t *ms = get_mixer_locked(self, 1);
        if (ms) {
            if (!ms->is_quad) {
                ms->is_quad = 1;
                g_quad_mixer = self;
                ALOGI("Identified quad AudioMixer=%p via setChannelMasks(0x%x)", self, mixer_mask);
            }
        }
        pthread_mutex_unlock(&g_lock);
    }
}

static void hook_am_set_param(void *self, int name, int target, int param, void *value) {
    g_orig_am_set_param(self, name, target, param, value);
    if (target == AM_TARGET_TRACK && param == AM_PARAM_MIXER_CHANNEL_MASK) {
        uint32_t mask = (uint32_t)(uintptr_t)value;
        if (mask == AUDIO_CHANNEL_OUT_QUAD) {
            pthread_mutex_lock(&g_lock);
            am_state_t *ms = get_mixer_locked(self, 1);
            if (ms && !ms->is_quad) {
                ms->is_quad = 1;
                g_quad_mixer = self;
                ALOGI("Identified quad AudioMixer=%p via MIXER_CHANNEL_MASK(0x%x)", self, mask);
            }
            pthread_mutex_unlock(&g_lock);
        }
        return;
    }
    if ((target == AM_TARGET_VOLUME || target == AM_TARGET_RAMP_VOLUME) &&
        value && param >= AM_PARAM_VOLUME0 && param <= AM_PARAM_VOLUME_MAX) {
        float v = *(const float *)value;
        if (!(v >= 0.0f && v <= 16.0f)) {
            return;
        }
        int ch = param - AM_PARAM_VOLUME0;
        pthread_mutex_lock(&g_lock);
        am_state_t *ms = get_mixer_locked(self, 1);
        am_track_t *tr = get_track_locked(ms, name, 1);
        if (tr) {
            tr->vol[ch] = v;
        }
        pthread_mutex_unlock(&g_lock);
    }
}

typedef struct {
    int32_t status;
    uint32_t psize;
    uint32_t vsize;
    int32_t param_id;
    int32_t value;
} __attribute__((packed)) dap_param_cmd_t;

static int send_dap_int_param(void *effect, int32_t param_id, int32_t val) {
    if (!effect || !g_orig_eff_command) {
        return -19;
    }
    dap_param_cmd_t cmd;
    cmd.status = 0;
    cmd.psize = 4u;
    cmd.vsize = 4u;
    cmd.param_id = param_id;
    cmd.value = val;
    int32_t reply = -22;
    uint32_t reply_sz = sizeof(reply);
    int32_t rc = g_orig_eff_command(effect, EFFECT_CMD_SET_PARAM, sizeof(cmd), &cmd,
                                    &reply_sz, &reply);
    return (rc == 0) ? reply : rc;
}

static int32_t hook_dap_process(void *self) {
    void *cur_dap;
    void *quad_mixer;
    int enabled;
    int user_bypass;
    int hw_bypass;
    uint32_t last_pregain;
    int active_count = 0;
    float max_vol = 0.0f;

    pthread_mutex_lock(&g_lock);
    cur_dap = g_dap_effect;
    quad_mixer = g_quad_mixer;
    enabled = g_dap_enabled;
    user_bypass = g_user_bypass;
    hw_bypass = g_hw_bypass;
    last_pregain = g_last_pregain;

    if (self == cur_dap && enabled && quad_mixer) {
        am_state_t *ms = get_mixer_locked(quad_mixer, 0);
        if (ms) {
            for (int i = 0; i < MAX_TRACKS; i++) {
                const am_track_t *tr = &ms->tracks[i];
                if (!tr->used || !tr->enabled) {
                    continue;
                }
                active_count++;
                for (int c = 0; c < 4; c++) {
                    if (tr->vol[c] > max_vol) {
                        max_vol = tr->vol[c];
                    }
                }
            }
        }
    }
    pthread_mutex_unlock(&g_lock);

    if (self == cur_dap && enabled && quad_mixer) {
        int want_bypass = (active_count == 0) ? 1 : user_bypass;
        if (want_bypass != hw_bypass) {
            if (send_dap_int_param(self, DAP_PARAM_BYPASS, want_bypass) == 0) {
                pthread_mutex_lock(&g_lock);
                g_hw_bypass = want_bypass;
                pthread_mutex_unlock(&g_lock);
                ALOGI("checkForBypass: active=%d user_bypass=%d -> bypass=%d",
                      active_count, user_bypass, want_bypass);
            }
        }
        if (active_count > 0 && want_bypass == 0) {
            float v = max_vol;
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            uint32_t pregain = (uint32_t)llroundf(v * 16777216.0f);
            if (pregain != 0u && pregain != last_pregain) {
                if (send_dap_int_param(self, DAP_PARAM_PREGAIN, (int32_t)pregain) == 0) {
                    pthread_mutex_lock(&g_lock);
                    g_last_pregain = pregain;
                    pthread_mutex_unlock(&g_lock);
                    ALOGI("updatePregain: active=%d max_vol=%.5f pregain=%u (0x%08x)",
                          active_count, (double)v, pregain, pregain);
                }
            }
        }
    }

    return g_orig_eff_process(self);
}

static int32_t hook_dap_command(void *self, uint32_t cmd_code, uint32_t cmd_size,
                                void *cmd_data, uint32_t *reply_size, void *reply_data) {
    int32_t rc = g_orig_eff_command(self, cmd_code, cmd_size, cmd_data, reply_size, reply_data);
    pthread_mutex_lock(&g_lock);
    if (self == g_dap_effect && rc == 0) {
        if (cmd_code == EFFECT_CMD_ENABLE) {
            g_dap_enabled = 1;
            g_hw_bypass = -1;
            g_last_pregain = 0;
        } else if (cmd_code == EFFECT_CMD_DISABLE || cmd_code == EFFECT_CMD_RESET) {
            g_dap_enabled = 0;
            g_hw_bypass = -1;
            g_last_pregain = 0;
        } else if (cmd_code == EFFECT_CMD_SET_PARAM && cmd_data && cmd_size >= sizeof(dap_param_cmd_t)) {
            const dap_param_cmd_t *pc = (const dap_param_cmd_t *)cmd_data;
            if (pc->psize == 4u && pc->vsize >= 4u && pc->param_id == DAP_PARAM_BYPASS) {
                int ub = (pc->value != 0) ? 1 : 0;
                g_user_bypass = ub;
                g_hw_bypass = ub;
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    return rc;
}

static int32_t hook_dap_close(void *self) {
    pthread_mutex_lock(&g_lock);
    if (self == g_dap_effect) {
        g_dap_effect = NULL;
        g_dap_enabled = 0;
        g_hw_bypass = -1;
        g_last_pregain = 0;
    }
    pthread_mutex_unlock(&g_lock);
    return g_orig_eff_close(self);
}

static int32_t hook_create_effect(void *self, const uint8_t *uuid, int32_t session_id,
                                  int32_t io_id, int32_t device_id, void **effect_sp_out) {
    int32_t rc = g_orig_create_effect(self, uuid, session_id, io_id, device_id, effect_sp_out);
    if (rc == 0 && uuid && memcmp(uuid, kDolbyDapUuid, 16) == 0 &&
        session_id == 0 && effect_sp_out && *effect_sp_out) {
        void *eff = *effect_sp_out;
        void **ev = *(void ***)eff;
        patch_ptr_slot(&ev[VTABLE_EFFECT_PROCESS_IDX], (void *)&hook_dap_process,
                       (void **)&g_orig_eff_process);
        patch_ptr_slot(&ev[VTABLE_EFFECT_COMMAND_IDX], (void *)&hook_dap_command,
                       (void **)&g_orig_eff_command);
        patch_ptr_slot(&ev[VTABLE_EFFECT_CLOSE_IDX], (void *)&hook_dap_close,
                       (void **)&g_orig_eff_close);
        pthread_mutex_lock(&g_lock);
        g_dap_effect = eff;
        g_dap_enabled = 0;
        g_hw_bypass = -1;
        g_last_pregain = 0;
        pthread_mutex_unlock(&g_lock);
        ALOGI("Hooked DAP FULL EffectHal=%p (ioId=%d)", eff, io_id);
    }
    return rc;
}

static uintptr_t adjust_dyn_ptr(uintptr_t base, Elf64_Xword val) {
    uintptr_t u = (uintptr_t)val;
    return (u < base) ? (base + u) : u;
}

static int patch_plt_in_phdr(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    (void)data;
    const char *name = info->dlpi_name;
    /* Match main executable (/system/bin/audioserver) and audioflinger sub-DSOs */
    int match = (!name || !name[0] || strstr(name, "/audioserver") || strstr(name, "audioflinger"));
    if (!match) {
        return 0;
    }

    const Elf64_Dyn *dyn = NULL;
    for (Elf64_Half i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = (const Elf64_Dyn *)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) {
        return 0;
    }

    uintptr_t jmprel = 0;
    size_t pltrelsz = 0;
    uintptr_t symtab = 0;
    uintptr_t strtab = 0;
    Elf64_Xword pltrel_type = DT_RELA;

    for (const Elf64_Dyn *d = dyn; d->d_tag != DT_NULL; d++) {
        switch (d->d_tag) {
            case DT_JMPREL:   jmprel = adjust_dyn_ptr(info->dlpi_addr, d->d_un.d_ptr); break;
            case DT_PLTRELSZ: pltrelsz = (size_t)d->d_un.d_val; break;
            case DT_SYMTAB:   symtab = adjust_dyn_ptr(info->dlpi_addr, d->d_un.d_ptr); break;
            case DT_STRTAB:   strtab = adjust_dyn_ptr(info->dlpi_addr, d->d_un.d_ptr); break;
            case DT_PLTREL:   pltrel_type = d->d_un.d_val; break;
            default: break;
        }
    }

    if (!jmprel || !pltrelsz || !symtab || !strtab || pltrel_type != DT_RELA) {
        return 0;
    }

    const Elf64_Rela *relas = (const Elf64_Rela *)jmprel;
    size_t count = pltrelsz / sizeof(Elf64_Rela);
    const Elf64_Sym *syms = (const Elf64_Sym *)symtab;
    const char *strs = (const char *)strtab;

    for (size_t i = 0; i < count; i++) {
        if (ELF64_R_TYPE(relas[i].r_info) != R_AARCH64_JUMP_SLOT) {
            continue;
        }
        uint32_t sym_idx = ELF64_R_SYM(relas[i].r_info);
        const char *sname = strs + syms[sym_idx].st_name;
        void **got_slot = (void **)(info->dlpi_addr + relas[i].r_offset);

        if (strcmp(sname, "_ZN7android14AudioMixerBase6createEi20audio_channel_mask_t14audio_format_ti") == 0) {
            patch_ptr_slot(got_slot, (void *)&hook_am_create, (void **)&g_orig_am_create);
        } else if (strcmp(sname, "_ZN7android14AudioMixerBase6enableEi") == 0) {
            patch_ptr_slot(got_slot, (void *)&hook_am_enable, (void **)&g_orig_am_enable);
        } else if (strcmp(sname, "_ZN7android14AudioMixerBase7disableEi") == 0) {
            patch_ptr_slot(got_slot, (void *)&hook_am_disable, (void **)&g_orig_am_disable);
        } else if (strcmp(sname, "_ZN7android14AudioMixerBase7destroyEi") == 0) {
            patch_ptr_slot(got_slot, (void *)&hook_am_destroy, (void **)&g_orig_am_destroy);
        }
    }
    return 0;
}

static void hook_audiomixer_once(void) {
    static int done = 0;
    if (done) return;
    done = 1;

    void *ap = dlopen("libaudioprocessing.so", RTLD_LAZY | RTLD_NOLOAD);
    if (!ap) ap = dlopen("libaudioprocessing.so", RTLD_LAZY);
    if (!ap) {
        ALOGE("Failed to open libaudioprocessing.so: %s", dlerror());
        return;
    }

    void **vtable_base = (void **)dlsym(ap, "_ZTVN7android10AudioMixerE");
    void *fn_set_param = dlsym(ap, "_ZN7android10AudioMixer12setParameterEiiiPv");
    void *fn_set_masks = dlsym(ap, "_ZN7android10AudioMixer15setChannelMasksEi20audio_channel_mask_tS1_");

    if (!vtable_base || !fn_set_param || !fn_set_masks) {
        ALOGE("Missing AudioMixer symbols (vt=%p param=%p masks=%p)",
              vtable_base, fn_set_param, fn_set_masks);
    } else {
        for (int i = 2; i < 20; i++) {
            if (vtable_base[i] == fn_set_param) {
                patch_ptr_slot(&vtable_base[i], (void *)&hook_am_set_param,
                               (void **)&g_orig_am_set_param);
            } else if (vtable_base[i] == fn_set_masks) {
                patch_ptr_slot(&vtable_base[i], (void *)&hook_am_set_ch_masks,
                               (void **)&g_orig_am_set_ch_masks);
            }
        }
    }

    /* Fallbacks if AudioMixerBase PLT entries weren't yet populated */
    if (!g_orig_am_create) {
        g_orig_am_create = (fn_am_create_t)dlsym(
            ap, "_ZN7android14AudioMixerBase6createEi20audio_channel_mask_t14audio_format_ti");
    }
    if (!g_orig_am_enable) {
        g_orig_am_enable = (fn_am_name_t)dlsym(ap, "_ZN7android14AudioMixerBase6enableEi");
    }
    if (!g_orig_am_disable) {
        g_orig_am_disable = (fn_am_name_t)dlsym(ap, "_ZN7android14AudioMixerBase7disableEi");
    }
    if (!g_orig_am_destroy) {
        g_orig_am_destroy = (fn_am_name_t)dlsym(ap, "_ZN7android14AudioMixerBase7destroyEi");
    }

    dl_iterate_phdr(patch_plt_in_phdr, NULL);
    ALOGI("AudioMixer hooks installed (param=%p masks=%p enable=%p disable=%p)",
          g_orig_am_set_param, g_orig_am_set_ch_masks, g_orig_am_enable, g_orig_am_disable);
}

static void load_stock_once(void) {
    g_stock_hal_so = dlopen("/system/lib64/libaudiohal_stock.so", RTLD_NOW | RTLD_LOCAL);
    if (!g_stock_hal_so) {
        ALOGE("dlopen(libaudiohal_stock.so) failed: %s", dlerror());
        return;
    }
    g_stock_create_preferred_impl = dlsym(g_stock_hal_so, "_ZN7android6detail19createPreferredImplEb");
    g_stock_is_null_uuid = dlsym(g_stock_hal_so, "_ZN7android26EffectsFactoryHalInterface10isNullUuidEPK12audio_uuid_s");
    g_stock_devices_create = dlsym(g_stock_hal_so, "_ZN7android26DevicesFactoryHalInterface6createEv");
    g_stock_effects_create = dlsym(g_stock_hal_so, "_ZN7android26EffectsFactoryHalInterface6createEv");
    g_stock_cfi_check = dlsym(g_stock_hal_so, "__cfi_check");
}

__attribute__((visibility("hidden")))
void hw_dolby_ensure_stock(void) {
    pthread_once(&g_stock_once, load_stock_once);
}

__attribute__((visibility("hidden")))
void hw_dolby_on_effects_factory_created(void *factory) {
    pthread_mutex_lock(&g_lock);
    hook_audiomixer_once();
    if (factory && !g_orig_create_effect) {
        void **fv = *(void ***)factory;
        patch_ptr_slot(&fv[VTABLE_FACTORY_CREATE_EFFECT_IDX], (void *)&hook_create_effect,
                       (void **)&g_orig_create_effect);
        ALOGI("Hooked EffectsFactoryHal=%p createEffect=%p", factory, g_orig_create_effect);
    }
    pthread_mutex_unlock(&g_lock);
}
