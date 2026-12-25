/* SPDX-License-Identifier: Apache-2.0
 * AArch64 ABI-exact forwarding trampolines for /system/lib64/libaudiohal.so.
 * Preserves indirect return register x8 (sp<T> sret) and all argument registers
 * bit-for-bit without depending on internal libc++ / RefBase layout.
 */

    .text
    .p2align 2

.macro FORWARD_TAIL sym, ptr
    .globl \sym
    .type \sym, %function
\sym:
    adrp x16, \ptr
    ldr  x16, [x16, :lo12:\ptr]
    cbnz x16, 1f
    stp  x29, x30, [sp, #-96]!
    mov  x29, sp
    stp  x0, x1, [sp, #16]
    stp  x2, x3, [sp, #32]
    stp  x4, x5, [sp, #48]
    stp  x6, x7, [sp, #64]
    str  x8,     [sp, #80]
    bl   hw_dolby_ensure_stock
    ldr  x8,     [sp, #80]
    ldp  x6, x7, [sp, #64]
    ldp  x4, x5, [sp, #48]
    ldp  x2, x3, [sp, #32]
    ldp  x0, x1, [sp, #16]
    ldp  x29, x30, [sp], #96
    adrp x16, \ptr
    ldr  x16, [x16, :lo12:\ptr]
    cbz  x16, 2f
1:
    br   x16
2:
    mov  x0, #0
    ret
.endm

    FORWARD_TAIL _ZN7android6detail19createPreferredImplEb, g_stock_create_preferred_impl
    FORWARD_TAIL _ZN7android26EffectsFactoryHalInterface10isNullUuidEPK12audio_uuid_s, g_stock_is_null_uuid
    FORWARD_TAIL _ZN7android26DevicesFactoryHalInterface6createEv, g_stock_devices_create

    /* Bionic linker requires __cfi_check to be 4 KB page-aligned */
    .p2align 12
    FORWARD_TAIL __cfi_check, g_stock_cfi_check

    .globl _ZN7android26EffectsFactoryHalInterface6createEv
    .type _ZN7android26EffectsFactoryHalInterface6createEv, %function
_ZN7android26EffectsFactoryHalInterface6createEv:
    stp  x29, x30, [sp, #-32]!
    mov  x29, sp
    str  x8, [sp, #16]
    bl   hw_dolby_ensure_stock
    ldr  x8, [sp, #16]
    adrp x16, g_stock_effects_create
    ldr  x16, [x16, :lo12:g_stock_effects_create]
    cbz  x16, 1f
    blr  x16
    ldr  x8, [sp, #16]
    ldr  x0, [x8]
    bl   hw_dolby_on_effects_factory_created
    ldp  x29, x30, [sp], #32
    ret
1:
    ldr  x8, [sp, #16]
    str  xzr, [x8]
    ldp  x29, x30, [sp], #32
    ret
