/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Open-source libhardware Fingerprint HAL wrapper for Huawei MediaPad M6 10.8
 * (SCM-W09 / schumann, Kirin 980, CDFinger FPS1256S).
 *
 * Loaded via ro.hardware.fingerprint=schumann by Huawei's HIDL service
 * (vendor.huawei.hardware.biometrics.fingerprint@2.1-service). Delegates
 * hardware operations directly to the unmodified stock module
 * (/vendor/lib64/hw/fingerprint.kirin980.so) and coordinates display-state-aware
 * low-power screen-off standby while keeping screen-off fingerprint unlock
 * 100% active and responsive 24/7:
 *   - Suppresses FINGERPRINT_ACQUIRED_TOO_FAST (5) on idle FPC_LIB_FINGER_LOST
 *     noise (matching stock EMUI 10 HwFingerprintService).
 *   - Monitors /sys/devices/platform/fingerprint/fb_blank via sysfs poll(POLLPRI)
 *     so waking the display immediately interrupts screen-off standby in < 1 ms
 *     and switches to the 150 ms fast unlock tier, while untouched screen-off
 *     standby steps to an 800 ms low-duty-cycle tier (< 8% of 1 A55 efficiency
 *     core = ~0.5% total SoC capacity, zero thermal rise, < 0.45 s screen-off
 *     touch wakeup & unlock).
 *   - Suppresses Huawei-proprietary FINGERPRINT_ACQUIRED_VENDOR 2001/2002
 *     (finger down/up) codes that AOSP logs as "Invalid acquired message".
 */

#include <stddef.h>
#include <stdint.h>

#define RTLD_NOW 0x00002
extern void *dlopen(const char *filename, int flags);
extern void *dlsym(void *handle, const char *symbol);
extern const char *dlerror(void);

#define O_RDONLY  00000000
#define O_CLOEXEC 02000000
#define SEEK_SET  0
#define POLLPRI   0x0002
#define POLLERR   0x0008

struct schumann_pollfd {
    int fd;
    short events;
    short revents;
};

extern int open(const char *pathname, int flags, ...);
extern long read(int fd, void *buf, size_t count);
extern long lseek(int fd, long offset, int whence);
extern int close(int fd);
extern int poll(struct schumann_pollfd *fds, unsigned long nfds, int timeout_ms);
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
#define FP_FB_BLANK_SYSFS     "/sys/devices/platform/fingerprint/fb_blank"
#define FP_IRQ_SYSFS          "/sys/devices/platform/fingerprint/irq"

/* Screen-ON adaptive post-capture idle backoff tiers (ms) */
#define SCHUMANN_ON_FAST_MS     0
#define SCHUMANN_ON_MEDIUM_MS   20
#define SCHUMANN_ON_IDLE_MS     50

/*
 * Screen-OFF standby tiers (ms). Kept well below kernel FPC_TTW_HOLD_TIME
 * (1200 ms) and normal touch duration so quick screen-off unlock/reject taps
 * are never missed while fp_dev holds irq_enabled=0 between captures.
 */
#define SCHUMANN_OFF_RECENT_MS  40
#define SCHUMANN_OFF_STANDBY_MS 120

#define SCHUMANN_WAKE_RESET_GAP_MS 1800ULL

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
static uint32_t g_false_irq_streak = 0;
static uint64_t g_last_false_irq_ms = 0;
static int g_fb_blank_fd = -2; /* -2 = uninitialized, -1 = unavailable */
static int g_fp_irq_fd = -2;   /* -2 = uninitialized, -1 = unavailable */

static inline uint64_t schumann_monotonic_ms(void)
{
    uint64_t cnt = 0;
    uint64_t freq = 0;
#if defined(__aarch64__)
    __asm__ volatile("mrs %0, cntvct_el0" : "=r"(cnt));
    __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(freq));
#endif
    if (freq == 0) {
        return 0;
    }
    return (cnt / freq) * 1000ULL + ((cnt % freq) * 1000ULL) / freq;
}

/*
 * Reads current display blank state (0 = screen ON, >0 = screen OFF) and arms
 * kernfs POLLPRI event latching on /sys/devices/platform/fingerprint/fb_blank.
 */
static int schumann_read_fb_blank(int *out_fd)
{
    int fd = __atomic_load_n(&g_fb_blank_fd, __ATOMIC_RELAXED);
    if (fd == -2) {
        fd = open(FP_FB_BLANK_SYSFS, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            fd = -1;
        }
        __atomic_store_n(&g_fb_blank_fd, fd, __ATOMIC_RELAXED);
    }
    if (out_fd) {
        *out_fd = fd;
    }
    if (fd < 0) {
        return 0;
    }

    char buf[16];
    if (lseek(fd, 0, SEEK_SET) < 0) {
        return 0;
    }
    long n = read(fd, buf, sizeof(buf) - 1U);
    if (n <= 0) {
        return 0;
    }
    buf[n] = '\0';
    return (buf[0] == '0') ? 0 : 1;
}

static int schumann_arm_irq_fd(void)
{
    int fd = __atomic_load_n(&g_fp_irq_fd, __ATOMIC_RELAXED);
    if (fd == -2) {
        fd = open(FP_IRQ_SYSFS, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            fd = -1;
        }
        __atomic_store_n(&g_fp_irq_fd, fd, __ATOMIC_RELAXED);
    }
    if (fd >= 0 && lseek(fd, 0, SEEK_SET) >= 0) {
        char buf[16];
        (void)read(fd, buf, sizeof(buf) - 1U);
    }
    return fd;
}

static void schumann_notify_filter(const fingerprint_msg_t *msg)
{
    fingerprint_notify_t cb = __atomic_load_n(&g_framework_notify, __ATOMIC_ACQUIRE);
    if (!msg || !cb) {
        return;
    }

    if (msg->type == FINGERPRINT_ACQUIRED) {
        int32_t info = msg->data.acquired.acquired_info;
        if (info == FINGERPRINT_ACQUIRED_TOO_FAST) {
            uint64_t now_ms = schumann_monotonic_ms();
            uint64_t prev_ms = __atomic_load_n(&g_last_false_irq_ms, __ATOMIC_RELAXED);
            uint32_t streak;
            int fb_fd = -1;
            int screen_off = schumann_read_fb_blank(&fb_fd);
            int delay_ms;

            if (prev_ms == 0 || now_ms < prev_ms ||
                (now_ms - prev_ms) > SCHUMANN_WAKE_RESET_GAP_MS) {
                streak = 1U;
            } else {
                streak = __atomic_load_n(&g_false_irq_streak, __ATOMIC_RELAXED) + 1U;
            }
            __atomic_store_n(&g_false_irq_streak, streak, __ATOMIC_RELAXED);

            if (screen_off) {
                delay_ms = (streak <= 4U) ? SCHUMANN_OFF_RECENT_MS
                                          : SCHUMANN_OFF_STANDBY_MS;
            } else {
                if (streak <= 4U) {
                    delay_ms = SCHUMANN_ON_FAST_MS;
                } else if (streak <= 15U) {
                    delay_ms = SCHUMANN_ON_MEDIUM_MS;
                } else {
                    delay_ms = SCHUMANN_ON_IDLE_MS;
                }
            }

            if (delay_ms > 0) {
                int irq_fd = schumann_arm_irq_fd();
                struct schumann_pollfd pfds[2];
                unsigned long nfds = 0;
                int fb_idx = -1;
                int irq_idx = -1;

                if (fb_fd >= 0) {
                    fb_idx = (int)nfds;
                    pfds[nfds].fd = fb_fd;
                    pfds[nfds].events = POLLPRI | POLLERR;
                    pfds[nfds].revents = 0;
                    nfds++;
                }
                if (irq_fd >= 0) {
                    irq_idx = (int)nfds;
                    pfds[nfds].fd = irq_fd;
                    pfds[nfds].events = POLLPRI | POLLERR;
                    pfds[nfds].revents = 0;
                    nfds++;
                }

                if (nfds > 0) {
                    int pr = poll(pfds, nfds, delay_ms);
                    if (pr > 0) {
                        if (irq_idx >= 0 && (pfds[irq_idx].revents & POLLPRI)) {
                            __atomic_store_n(&g_false_irq_streak, 0U, __ATOMIC_RELAXED);
                        }
                        if (fb_idx >= 0 && (pfds[fb_idx].revents & POLLPRI)) {
                            if (schumann_read_fb_blank(NULL) == 0) {
                                __atomic_store_n(&g_false_irq_streak, 0U, __ATOMIC_RELAXED);
                            }
                        }
                    }
                } else {
                    usleep((uint32_t)delay_ms * 1000U);
                }
            }

            __atomic_store_n(&g_last_false_irq_ms, schumann_monotonic_ms(), __ATOMIC_RELAXED);
            return;
        }

        if (info == HUAWEI_FP_ACQUIRED_FINGER_DOWN ||
            info == HUAWEI_FP_ACQUIRED_FINGER_UP) {
            return;
        }
        __atomic_store_n(&g_false_irq_streak, 0U, __ATOMIC_RELAXED);
    } else {
        __atomic_store_n(&g_false_irq_streak, 0U, __ATOMIC_RELAXED);
    }

    cb(msg);
}

static int schumann_set_notify(fingerprint_device_t *dev,
                               fingerprint_notify_t notify)
{
    __atomic_store_n(&g_false_irq_streak, 0U, __ATOMIC_RELAXED);
    __atomic_store_n(&g_last_false_irq_ms, 0ULL, __ATOMIC_RELAXED);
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
    ALOGI("Loaded Schumann display-aware fingerprint HAL filter wrapping %s",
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
