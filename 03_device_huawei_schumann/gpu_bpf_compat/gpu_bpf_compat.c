// SPDX-License-Identifier: Apache-2.0
// Freestanding AArch64 GPU BPF compatibility map initializer for Kirin 980 / LineageOS 24.
//
// Upstream LineageOS vendor/bin/gpu_bpf_compat invoked chown(1000, 1003) BEFORE chmod(0440),
// which forced CAP_FOWNER/CAP_FSETID in SELinux Enforcing. Running chmod(0440) BEFORE
// chown(1000, 1003) while still euid=0 only needs CAP_CHOWN and runs natively in `bpfloader`.

#include <asm/unistd.h>
#include <stdint.h>

#define AT_FDCWD (-100)
#define F_OK 0

#define BPF_MAP_CREATE 0
#define BPF_MAP_UPDATE_ELEM 2
#define BPF_OBJ_PIN 6
#define BPF_MAP_TYPE_HASH 1
#define BPF_ANY 0

#define SYS_faccessat __NR_faccessat
#define SYS_fchmodat __NR_fchmodat
#define SYS_fchownat __NR_fchownat
#define SYS_close __NR_close
#define SYS_write __NR_write
#define SYS_exit_group __NR_exit_group
#define SYS_bpf __NR_bpf

static long sc5(long nr, long a0, long a1, long a2, long a3, long a4) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4)
                     : "memory", "cc");
    return x0;
}

static long sc4(long nr, long a0, long a1, long a2, long a3) {
    return sc5(nr, a0, a1, a2, a3, 0);
}

static long sc3(long nr, long a0, long a1, long a2) {
    return sc5(nr, a0, a1, a2, 0, 0);
}

static long sc1(long nr, long a0) {
    return sc5(nr, a0, 0, 0, 0, 0);
}

static void log_msg(const char *msg, uint64_t len) {
    (void)sc3(SYS_write, 2, (long)(uintptr_t)msg, (long)len);
}

struct bpf_create_attr {
    uint32_t map_type;
    uint32_t key_size;
    uint32_t value_size;
    uint32_t max_entries;
    uint32_t map_flags;
    uint32_t inner_map_fd;
    uint32_t numa_node;
    char map_name[16];
    uint8_t pad[124];
};

struct bpf_update_attr {
    uint32_t map_fd;
    uint32_t pad0;
    uint64_t key;
    uint64_t value;
    uint64_t flags;
    uint8_t pad1[136];
};

struct bpf_pin_attr {
    uint64_t pathname;
    uint32_t bpf_fd;
    uint32_t file_flags;
    uint8_t pad[152];
};

_Static_assert(sizeof(struct bpf_create_attr) == 168, "bpf_create_attr size");
_Static_assert(sizeof(struct bpf_update_attr) == 168, "bpf_update_attr size");
_Static_assert(sizeof(struct bpf_pin_attr) == 168, "bpf_pin_attr size");

static void zero_bytes(void *dst, uint64_t n) {
    volatile uint8_t *p = (volatile uint8_t *)dst;
    for (uint64_t i = 0; i < n; i++) {
        p[i] = 0;
    }
}

static int run_compat(void) {
    static const char map_path[] = "/sys/fs/bpf/map_gpuMem_gpu_mem_total_map";
    if (sc4(SYS_faccessat, AT_FDCWD, (long)(uintptr_t)map_path, F_OK, 0) == 0) {
        return 0;
    }

    struct bpf_create_attr cattr;
    zero_bytes(&cattr, sizeof(cattr));
    cattr.map_type = BPF_MAP_TYPE_HASH;
    cattr.key_size = 8;
    cattr.value_size = 8;
    cattr.max_entries = 1;

    long map_fd = sc3(SYS_bpf, BPF_MAP_CREATE, (long)(uintptr_t)&cattr, 168);
    if (map_fd < 0) {
        static const char err[] = "gpu_bpf_compat: bpf map_create failed\n";
        log_msg(err, sizeof(err) - 1);
        return 1;
    }

    uint64_t key = 0;
    uint64_t val = 0;
    struct bpf_update_attr uattr;
    zero_bytes(&uattr, sizeof(uattr));
    uattr.map_fd = (uint32_t)map_fd;
    uattr.key = (uint64_t)(uintptr_t)&key;
    uattr.value = (uint64_t)(uintptr_t)&val;
    uattr.flags = BPF_ANY;

    if (sc3(SYS_bpf, BPF_MAP_UPDATE_ELEM, (long)(uintptr_t)&uattr, 168) < 0) {
        static const char err[] = "gpu_bpf_compat: bpf update failed\n";
        log_msg(err, sizeof(err) - 1);
        sc1(SYS_close, map_fd);
        return 1;
    }

    struct bpf_pin_attr pattr;
    zero_bytes(&pattr, sizeof(pattr));
    pattr.pathname = (uint64_t)(uintptr_t)map_path;
    pattr.bpf_fd = (uint32_t)map_fd;

    if (sc3(SYS_bpf, BPF_OBJ_PIN, (long)(uintptr_t)&pattr, 168) < 0) {
        static const char err[] = "gpu_bpf_compat: bpf pin failed\n";
        log_msg(err, sizeof(err) - 1);
        sc1(SYS_close, map_fd);
        return 1;
    }

    sc1(SYS_close, map_fd);

    // Apply permissions BEFORE changing UID away from root so CAP_FOWNER is not required.
    if (sc4(SYS_fchmodat, AT_FDCWD, (long)(uintptr_t)map_path, 0440, 0) < 0 ||
        sc5(SYS_fchownat, AT_FDCWD, (long)(uintptr_t)map_path, 1000, 1003, 0) < 0) {
        static const char err[] = "gpu_bpf_compat: chmod/chown failed\n";
        log_msg(err, sizeof(err) - 1);
        return 1;
    }

    return 0;
}

__attribute__((noreturn)) void _start(void) {
    int rc = run_compat();
    sc1(SYS_exit_group, rc);
    __builtin_unreachable();
}
