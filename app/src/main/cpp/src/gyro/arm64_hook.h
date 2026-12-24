/*
 * arm64_hook.h — 极简 ARM64 inline hook（仅用于本项目内部）
 *
 * 只做一件事：把函数入口 16 字节替换成 `LDR X16, #8 / BR X16 / <绝对地址>`，
 * 并把被覆盖的 4 条指令搬进 trampoline，trampoline 末尾绝对跳回 fn+16。
 *
 * 约束（有意为之，换取零依赖与可预测性）：
 *   - 只接受前 16 字节不含 PC 相对寻址的函数入口。
 *     arm64 函数 prologue 绝大多数是 stp/mov/sub，满足该条件。
 *   - 不支持 ADRP/ADR/LDR-literal/CBZ/TBZ 重定位。命中时直接报 GYRO_HOOK_EPATCH，
 *     由上层换一个 hook 目标（本项目的候选符号多，够用）。
 *   - trampoline 用绝对跳，因此不需要 near-memory 分配。
 */
#ifndef ARM64_HOOK_H
#define ARM64_HOOK_H

#include <cstdint>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>

namespace arm64hook {

static constexpr size_t kPatchLen = 16; /* 4 条 A64 指令 */
static constexpr size_t kInstrLen = 4;

inline uint32_t read32(const void* p) {
    uint32_t v;
    memcpy(&v, p, sizeof(v));
    return v;
}

inline void write32(void* p, uint32_t v) {
    memcpy(p, &v, sizeof(v));
}

inline void write64(void* p, uint64_t v) {
    memcpy(p, &v, sizeof(v));
}

inline uint64_t read64(const void* p) {
    uint64_t v;
    memcpy(&v, p, sizeof(v));
    return v;
}

/*
 * 判断入口是不是「已经打成我们这种形态」的绝对跳转：
 *   LDR X16, #8 / BR X16 / .quad dest
 * 如果是，返回 true 并给出跳转目标，由上层再判断目标是否属于自己。
 * 用于「App 更新后再次注入同一进程」的场景——旧 shim 已经把入口改过了，
 * 这种情况下不能重复打补丁（会破坏 trampoline），但要当成成功。
 */
inline bool decode_own_patch(void* fn, uint64_t* out_dest) {
    if (!fn) return false;
    uint32_t a = read32(fn);
    uint32_t b = read32((uint8_t*)fn + 4);
    if (a != 0x58000050u || b != 0xD61F0200u) return false;
    if (out_dest) *out_dest = read64((uint8_t*)fn + 8);
    return true;
}

/* 该指令是否与自身地址相关（重定位才可搬迁） */
inline bool is_pc_relative(uint32_t insn) {
    if ((insn & 0x9F000000u) == 0x90000000u) return true; /* ADRP */
    if ((insn & 0x9F000000u) == 0x10000000u) return true; /* ADR  */
    if ((insn & 0x3B000000u) == 0x18000000u) return true; /* LDR (literal) */
    if ((insn & 0x7C000000u) == 0x14000000u) return true; /* B    */
    if ((insn & 0xFC000000u) == 0x94000000u) return true; /* BL   */
    if ((insn & 0xFF000010u) == 0x54000000u) return true; /* B.cond */
    if ((insn & 0x7E000000u) == 0x34000000u) return true; /* CBZ/CBNZ */
    if ((insn & 0x7E000000u) == 0x36000000u) return true; /* TBZ/TBNZ */
    return false;
}

/* 是否为无法安全搬迁的“无条件 B”（我们其实可以转成绝对跳，这里保守拒绝） */
inline bool is_uncond_branch(uint32_t insn) {
    return (insn & 0xFC000000u) == 0x14000000u;
}

inline size_t page_size() {
    static size_t ps = 0;
    if (ps == 0) {
        long v = sysconf(_SC_PAGESIZE);
        ps = (v > 0) ? (size_t)v : 4096u;
    }
    return ps;
}

inline void* page_align_down(void* p) {
    return (void*)((uintptr_t)p & ~(uintptr_t)(page_size() - 1));
}

inline void* page_align_up(void* p) {
    return (void*)(((uintptr_t)p + page_size() - 1) & ~(uintptr_t)(page_size() - 1));
}

/* 让 [addr, addr+len) 可写；返回原保护（简化：失败返回 -1） */
inline int make_writable(void* addr, size_t len) {
    void* start = page_align_down(addr);
    void* end = page_align_up((void*)((uintptr_t)addr + len));
    return mprotect(start, (size_t)((uintptr_t)end - (uintptr_t)start),
                    PROT_READ | PROT_WRITE | PROT_EXEC);
}

struct Trampoline {
    void* mem = nullptr;
    size_t size = 0;
};

/*
 * 安装 hook。
 *   fn       被 hook 的函数
 *   replace  替换函数（必须与原函数 ABI 一致）
 *   out_orig 输出：trampoline 入口，调用它等价于调用原函数
 * 返回 0 成功；负数见 gyro_shared.h 的 GYRO_HOOK_*。
 */
inline int install(void* fn, void* replace, void** out_orig, Trampoline* tramp,
                   int* err_stage) {
    if (!fn || !replace) return -1;
    if (err_stage) *err_stage = 0;

    uint32_t head[4];
    memcpy(head, fn, kPatchLen);
    for (int i = 0; i < 4; ++i) {
        if (is_pc_relative(head[i]) || is_uncond_branch(head[i])) {
            if (err_stage) *err_stage = 1; /* 指令不可搬迁 */
            return -3;
        }
    }

    /* trampoline: 4 条原指令 + LDR/BR + 绝对地址 */
    size_t tsize = page_size();
    void* tmem = mmap(nullptr, tsize, PROT_READ | PROT_WRITE | PROT_EXEC,
                      MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tmem == MAP_FAILED) {
        if (err_stage) *err_stage = 2;
        return -4;
    }

    uint8_t* t = (uint8_t*)tmem;
    memcpy(t, head, kPatchLen);
    /* LDR X16, #8 */
    write32(t + 16, 0x58000050u);
    /* BR X16 */
    write32(t + 20, 0xD61F0200u);
    /* .quad fn + 16 */
    write64(t + 24, (uint64_t)((uintptr_t)fn + kPatchLen));

    if (make_writable(fn, kPatchLen) != 0) {
        munmap(tmem, tsize);
        if (err_stage) *err_stage = 3;
        return -4;
    }

    /* LDR X16, #8 ; BR X16 ; .quad replace */
    uint8_t patch[kPatchLen];
    write32(patch + 0, 0x58000050u);
    write32(patch + 4, 0xD61F0200u);
    write64(patch + 8, (uint64_t)(uintptr_t)replace);
    memcpy(fn, patch, kPatchLen);

    __builtin___clear_cache((char*)fn, (char*)fn + kPatchLen);
    __builtin___clear_cache((char*)tmem, (char*)tmem + 32);

    if (out_orig) *out_orig = tmem;
    if (tramp) {
        tramp->mem = tmem;
        tramp->size = tsize;
    }
    return 0;
}

} // namespace arm64hook

#endif /* ARM64_HOOK_H */
