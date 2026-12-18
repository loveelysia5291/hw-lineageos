/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Open-source libhardware Fingerprint HAL wrapper for Huawei MediaPad M6 10.8
 * (SCM-W09 / schumann, Kirin 980, CDFinger FPS1256S).
 *
 * Loaded via ro.hardware.fingerprint=schumann by Huawei's HIDL service
 * (vendor.huawei.hardware.biometrics.fingerprint@2.1-service). Delegates
 * hardware operations directly to the unmodified stock module
 * (/vendor/lib64/hw/fingerprint.kirin980.so) and handles CDFinger's
 * uncalibrated 0xdf false-interrupt loop cleanly in userspace:
 *   - Suppresses FINGERPRINT_ACQUIRED_TOO_FAST (5) on idle FPC_LIB_FINGER_LOST
 *     noise (matching stock EMUI 10 HwFingerprintService) and sleeps 160 ms
 *     AFTER capture completes (preserving the exact ~24 ms hardware IRQ gap
 *     for TEE set_algo_irq_convergence while keeping screen-off & screen-on
 *     fingerprint unlock active 24/7 with low CPU usage).
 *   - Suppresses Huawei-proprietary FINGERPRINT_ACQUIRED_VENDOR 2001/2002
 *     (finger down/up) codes that AOSP logs as "Invalid acquired message".
 */

#include <stddef.h>
#include <stdint.h>

#define RTLD_NOW 0x00002
extern void *dlopen(const char *filename, int flags);
extern void *dlsym(void *handle, const char *symbol);
extern const char *dlerror(void);
extern int usleep(uint32_t usec);

#define ANDROID_LOG_INFO  4
#define ANDROID_LOG_ERROR 6
extern int __android_log_print(int prio, const char *tag, const char *fmt, ...);

#define LOG_TAG "fp_hal_schumann"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define HARDWARE_MODULE_TAG 0x48574d54U /* 'HWMT' */
#define FINGERPRINT_MODULE_API_VERSION_2_1 0x0201U
#define HARDWARE_HAL_API_VERSION 0x0100U

#define VENDOR_FP_MODULE_PATH "/vendor/lib64/hw/fingerprint.kirin980.so"

/* Post-capture idle backoff on FPC_LIB_FINGER_LOST (160 ms -> <160 ms screen-off unlock) */
#define SCHUMANN_FALSE_IRQ_BACKOFF_US 160000U

struct hw_module_t;
struct hw_device_t;

typedef struct hw_module_methods_t {
    int (*open)(const struct hw_module_t *module, const char *id,
                struct hw_device_t **device);
} hw_module_methods_t;

typedef struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char *id;
    const char *name;
    const char *author;
    hw_module_methods_t *methods;
    void *dso;
    uint32_t reserved[32 - 7];
} hw_module_t;

typedef struct hw_device_t {
    uint32_t tag;
    uint32_t version;
    hw_module_t *module;
    uint64_t reserved[12];
    int (*close)(struct hw_device_t *device);
} hw_device_t;

typedef enum fingerprint_msg_type {
    FINGERPRINT_ERROR = -1,
    FINGERPRINT_ACQUIRED = 1,
    FINGERPRINT_TEMPLATE_ENROLLING = 2,
    FINGERPRINT_TEMPLATE_REMOVED = 3,
    FINGERPRINT_AUTHENTICATED = 4,
    FINGERPRINT_TEMPLATE_ENUMERATING = 5,
} fingerprint_msg_type_t;

typedef enum fingerprint_acquired_info {
    FINGERPRINT_ACQUIRED_GOOD = 0,
    FINGERPRINT_ACQUIRED_PARTIAL = 1,
    FINGERPRINT_ACQUIRED_INSUFFICIENT = 2,
    FINGERPRINT_ACQUIRED_IMAGER_DIRTY = 3,
    FINGERPRINT_ACQUIRED_TOO_SLOW = 4,
    FINGERPRINT_ACQUIRED_TOO_FAST = 5,
    FINGERPRINT_ACQUIRED_VENDOR_BASE = 1000,
} fingerprint_acquired_info_t;

/* Huawei proprietary acquired vendor notifications */
#define HUAWEI_FP_ACQUIRED_FINGER_DOWN (FINGERPRINT_ACQUIRED_VENDOR_BASE + 1001)
#define HUAWEI_FP_ACQUIRED_FINGER_UP   (FINGERPRINT_ACQUIRED_VENDOR_BASE + 1002)

typedef struct fingerprint_acquired {
    int32_t acquired_info;
} fingerprint_acquired_t;

typedef struct fingerprint_msg {
    int32_t type;
    union {
        uint64_t _align_u64;
        uint8_t _raw[80];
        fingerprint_acquired_t acquired;
    } data;
} fingerprint_msg_t;

typedef void (*fingerprint_notify_t)(const fingerprint_msg_t *msg);

typedef struct fingerprint_device {
    hw_device_t common;
    fingerprint_notify_t notify;
    int (*set_notify)(struct fingerprint_device *dev,
                      fingerprint_notify_t notify);
} fingerprint_device_t;

/* Compile-time ABI assertions verified against Huawei kirin980 LP64 binaries */
_Static_assert(offsetof(hw_module_t, methods) == 0x20,
               "hw_module_t.methods LP64 offset mismatch");
_Static_assert(offsetof(fingerprint_device_t, notify) == 0x78,
               "fingerprint_device_t.notify LP64 offset mismatch");
_Static_assert(offsetof(fingerprint_device_t, set_notify) == 0x80,
               "fingerprint_device_t.set_notify LP64 offset mismatch");
_Static_assert(offsetof(fingerprint_msg_t, type) == 0x00,
               "fingerprint_msg_t.type offset mismatch");
_Static_assert(offsetof(fingerprint_msg_t, data.acquired.acquired_info) == 0x08,
               "fingerprint_msg_t.acquired_info LP64 offset mismatch");

static void *g_vendor_dso = NULL;
static const hw_module_t *g_vendor_hmi = NULL;
static int (*g_vendor_set_notify)(fingerprint_device_t *dev,
                                  fingerprint_notify_t notify) = NULL;
static fingerprint_notify_t g_framework_notify = NULL;

static void schumann_notify_filter(const fingerprint_msg_t *msg)
{
    fingerprint_notify_t cb = __atomic_load_n(&g_framework_notify, __ATOMIC_ACQUIRE);
    if (!msg || !cb) {
        return;
    }

    if (msg->type == FINGERPRINT_ACQUIRED) {
        int32_t info = msg->data.acquired.acquired_info;
        if (info == FINGERPRINT_ACQUIRED_TOO_FAST) {
            usleep(SCHUMANN_FALSE_IRQ_BACKOFF_US);
            return;
        }
        if (info == HUAWEI_FP_ACQUIRED_FINGER_DOWN ||
            info == HUAWEI_FP_ACQUIRED_FINGER_UP) {
            return;
        }
    }

    cb(msg);
}

static int schumann_set_notify(fingerprint_device_t *dev,
                               fingerprint_notify_t notify)
{
    __atomic_store_n(&g_framework_notify, notify, __ATOMIC_RELEASE);
    if (!g_vendor_set_notify) {
        dev->notify = notify ? schumann_notify_filter : NULL;
        return 0;
    }
    return g_vendor_set_notify(dev, notify ? schumann_notify_filter : NULL);
}

static int schumann_fp_open(const hw_module_t *module, const char *id,
                            hw_device_t **device)
{
    (void)module;
    if (!device) {
        return -22; /* -EINVAL */
    }

    if (!g_vendor_dso) {
        g_vendor_dso = dlopen(VENDOR_FP_MODULE_PATH, RTLD_NOW);
        if (!g_vendor_dso) {
            const char *err = dlerror();
            ALOGE("dlopen(%s) failed: %s", VENDOR_FP_MODULE_PATH,
                  err ? err : "unknown");
            return -2; /* -ENOENT */
        }
    }

    if (!g_vendor_hmi) {
        g_vendor_hmi = (const hw_module_t *)dlsym(g_vendor_dso, "HMI");
        if (!g_vendor_hmi || !g_vendor_hmi->methods ||
            !g_vendor_hmi->methods->open) {
            ALOGE("Invalid HMI in %s", VENDOR_FP_MODULE_PATH);
            return -22;
        }
    }

    hw_device_t *vendor_dev = NULL;
    int ret = g_vendor_hmi->methods->open(g_vendor_hmi, id, &vendor_dev);
    if (ret != 0 || !vendor_dev) {
        ALOGE("Vendor fingerprint open failed: %d", ret);
        return ret != 0 ? ret : -19; /* -ENODEV */
    }

    /*
     * Return Huawei's native hw_fingerprint_device_t allocation in-place so all
     * extended vendor fields (+0x280 FIDO / virtual_cmd_server / calibration)
     * remain 100% intact, hooking only set_notify (+0x80).
     */
    fingerprint_device_t *fp_dev = (fingerprint_device_t *)vendor_dev;
    g_vendor_set_notify = fp_dev->set_notify;
    fp_dev->set_notify = schumann_set_notify;

    *device = vendor_dev;
    ALOGI("Loaded Schumann fingerprint HAL filter wrapping %s",
          VENDOR_FP_MODULE_PATH);
    return 0;
}

static hw_module_methods_t schumann_module_methods = {
    .open = schumann_fp_open,
};

typedef struct fingerprint_module {
    hw_module_t common;
    uint64_t reserved_ext[2];
} fingerprint_module_t;

__attribute__((visibility("default")))
fingerprint_module_t HMI = {
    .common = {
        .tag = HARDWARE_MODULE_TAG,
        .module_api_version = FINGERPRINT_MODULE_API_VERSION_2_1,
        .hal_api_version = HARDWARE_HAL_API_VERSION,
        .id = "fingerprint",
        .name = "Schumann Open-Source Fingerprint HAL Filter",
        .author = "LineageOS Schumann Maintainers",
        .methods = &schumann_module_methods,
        .dso = NULL,
        .reserved = {0},
    },
    .reserved_ext = {0},
};
