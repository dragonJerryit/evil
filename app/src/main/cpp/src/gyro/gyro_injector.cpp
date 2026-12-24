/*
 * gyro_injector.cpp — root 下的 so 注入器（ptrace 远程调用）
 *
 * 手法是经典 inject-so，但针对现代 Android 做了三处必要适配：
 *
 *   1. 可执行暂存页
 *      不能把 BRK 桩放在栈上——Android 强制 NX，CPU 去栈上取指直接 SIGSEGV。
 *      所以先用 PTRACE_SYSCALL 单步透过 libc 的 mmap 申请一页 RWX，
 *      再把桩和路径字符串写进去。
 *
 *   2. BTI
 *      Android 14+ 的 linker64 / libc 入口是 `bti c`，从任意 pc 直跳会触发
 *      BTI 故障。这里在每次远程调用前跳过入口的 bti 标记。
 *
 *   3. 超时
 *      PTRACE_ATTACH 只停住被 attach 的那一个线程，目标进程其他线程还在跑。
 *      如果 dlopen 抢锁被挡住，阻塞式 waitpid 会把 daemon 永久挂死，
 *      所以所有等待都改成「非阻塞轮询 + 超时」。
 */
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <cerrno>
#include <cstdarg>
#include <string>
#include <vector>
#include <unistd.h>
#include <fcntl.h>
#include <dirent.h>
#include <signal.h>
#include <dlfcn.h>
#include <link.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <sys/uio.h>
#include <sys/types.h>

#include "gyro_shared.h"
#include "gyro_injector.h"

struct arm64_regs {
    uint64_t regs[31];
    uint64_t sp;
    uint64_t pc;
    uint64_t pstate;
};

static constexpr int kRegX0 = 0;
static constexpr int kRegX30 = 30;

/* aarch64 mmap 的 syscall 号，用于判断 mmap 是否真的走完了 */
static constexpr uint32_t kSysMmap = 222;

static void set_err(char* err, size_t len, const char* fmt, ...);

/* ------------------------------------------------------------------ */
/* 寄存器 / 内存读写                                                   */
/* ------------------------------------------------------------------ */
static bool read_regs(pid_t pid, arm64_regs* out) {
    struct iovec io;
    io.iov_base = out;
    io.iov_len = sizeof(*out);
    return ptrace(PTRACE_GETREGSET, pid, (void*)1 /* NT_PRSTATUS */, &io) == 0;
}

static bool write_regs(pid_t pid, const arm64_regs* in) {
    struct iovec io;
    io.iov_base = const_cast<arm64_regs*>(in);
    io.iov_len = sizeof(*in);
    return ptrace(PTRACE_SETREGSET, pid, (void*)1, &io) == 0;
}

static bool peek(pid_t pid, uint64_t addr, void* buf, size_t len) {
    size_t done = 0;
    while (done < len) {
        errno = 0;
        long word = ptrace(PTRACE_PEEKDATA, pid, (void*)(addr + done), nullptr);
        if (word == -1 && errno != 0) return false;
        size_t n = (len - done < sizeof(long)) ? (len - done) : sizeof(long);
        memcpy((uint8_t*)buf + done, &word, n);
        done += n;
    }
    return true;
}

static bool poke(pid_t pid, uint64_t addr, const void* buf, size_t len) {
    size_t done = 0;
    while (done < len) {
        long word = 0;
        size_t n = (len - done < sizeof(long)) ? (len - done) : sizeof(long);
        if (n < sizeof(long)) {
            errno = 0;
            word = ptrace(PTRACE_PEEKDATA, pid, (void*)(addr + done), nullptr);
            if (word == -1 && errno != 0) return false;
        }
        memcpy(&word, (const uint8_t*)buf + done, n);
        if (ptrace(PTRACE_POKEDATA, pid, (void*)(addr + done), (void*)word) != 0) return false;
        done += n;
    }
    return true;
}

/* 带超时的 waitpid（毫秒） */
static int wait_stop(pid_t pid, int* out_status, int timeout_ms) {
    int steps = timeout_ms / 5;
    if (steps < 1) steps = 1;
    for (int i = 0; i < steps; ++i) {
        int status = 0;
        pid_t w = waitpid(pid, &status, WUNTRACED | WNOHANG);
        if (w == 0) {
            usleep(5000);
            continue;
        }
        if (w < 0) return -1;
        if (out_status) *out_status = status;
        return (int)w;
    }
    return 0; /* timeout */
}

/* ------------------------------------------------------------------ */
/* ELF / 进程信息                                                      */
/* ------------------------------------------------------------------ */
/* 读 /proc/<pid>/maps，取某个 so 的加载基址（offset==0 的段起始） */
static uint64_t find_module_base(pid_t pid, const char* so_name) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE* f = fopen(path, "r");
    if (!f) return 0;

    char line[1024];
    uint64_t best = 0;
    while (fgets(line, sizeof(line), f)) {
        uint64_t start = 0, end = 0, off = 0;
        char perms[8] = {0};
        char dev[16] = {0};
        unsigned long inode = 0;
        char fname[512] = {0};
        int n = sscanf(line, "%lx-%lx %7s %lx %15s %lu %511s", &start, &end, perms, &off,
                       dev, &inode, fname);
        if (n < 7) continue;
        if (off != 0) continue;
        const char* slash = strrchr(fname, '/');
        const char* base = slash ? slash + 1 : fname;
        if (strcmp(base, so_name) != 0) continue;
        if (best == 0 || start < best) best = start;
    }
    fclose(f);
    return best;
}

/* 取本进程某个符号真实所在的模块名与基址 */
static bool local_symbol_site(void* sym, char* mod_name, size_t mod_len, uint64_t* base) {
    Dl_info info;
    if (!dladdr(sym, &info) || !info.dli_fname || !info.dli_fbase) return false;
    const char* slash = strrchr(info.dli_fname, '/');
    snprintf(mod_name, mod_len, "%s", slash ? slash + 1 : info.dli_fname);
    *base = (uint64_t)(uintptr_t)info.dli_fbase;
    return true;
}

/*
 * 把本进程里的符号地址换算成目标进程里的地址。
 * 同一个 so 在两个进程里的装载偏移一致，所以 offset 相加即可。
 */
static uint64_t remote_symbol(pid_t pid, const char* name, char* err, size_t err_len) {
    void* local = (void*)(uintptr_t)dlsym(RTLD_DEFAULT, name);
    if (!local) {
        set_err(err, err_len, "dlsym(%s) failed", name);
        return 0;
    }
    char mod_name[256] = {0};
    uint64_t local_base = 0;
    if (!local_symbol_site(local, mod_name, sizeof(mod_name), &local_base)) {
        set_err(err, err_len, "dladdr(%s) failed", name);
        return 0;
    }
    uint64_t remote_base = find_module_base(pid, mod_name);
    if (!remote_base) {
        set_err(err, err_len, "module %s not found in target", mod_name);
        return 0;
    }
    return remote_base + ((uint64_t)(uintptr_t)local - local_base);
}

/*
 * 判断目标是否是 64 位 aarch64 进程。
 * 读 /proc/<pid>/exe 的 ELF header，比用 maps 地址猜可靠。
 */
static bool is_arm64_process(pid_t pid) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/exe", pid);
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;

    unsigned char hdr[20] = {0};
    ssize_t n = read(fd, hdr, sizeof(hdr));
    close(fd);
    if (n < 20) return false;
    if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') return false;
    if (hdr[4] != 2) return false;            /* ELFCLASS64 */
    uint16_t machine = (uint16_t)(hdr[18] | (hdr[19] << 8));
    return machine == 0xB7u;                  /* EM_AARCH64 */
}

/* bti c / bti j / bti jc —— 从任意 pc 直跳进函数入口会触发 BTI 故障 */
static bool is_bti(uint32_t insn) {
    return insn == 0xD503245Fu /* bti c  */
        || insn == 0xD503249Fu /* bti j  */
        || insn == 0xD50324DFu /* bti jc */;
}

/* ------------------------------------------------------------------ */
/* 远程调用                                                            */
/* ------------------------------------------------------------------ */

/*
 * 用 PTRACE_SYSCALL 透过 libc 的 mmap 申请一页 RWX。
 *
 * 为什么不用普通远程调用：这时候手里还没有任何可执行内存可以放 BRK 桩，
 * 而栈是 NX 的。syscall 会把线程停在「进内核前」和「出内核后」两个点，
 * 在出内核后直接读 x0、再把现场恢复回去即可。
 */
static int remote_mmap_rwx(pid_t pid, const arm64_regs* saved, uint64_t mmap_fn,
                           size_t len, int prot, uint64_t* out_addr,
                           char* err, size_t err_len) {
    uint32_t insn = 0;
    uint64_t fn = mmap_fn;
    while (peek(pid, fn, &insn, sizeof(insn)) && is_bti(insn)) fn += 4;

    arm64_regs call = *saved;
    call.regs[0] = 0;                    /* addr   */
    call.regs[1] = len;                  /* length */
    call.regs[2] = (uint64_t)prot;       /* prot   */
    call.regs[3] = 0x22;                 /* MAP_PRIVATE|MAP_ANONYMOUS */
    call.regs[4] = (uint64_t)-1;         /* fd     */
    call.regs[5] = 0;                    /* offset */
    call.regs[kRegX30] = 0;
    call.pc = fn;

    if (!write_regs(pid, &call)) {
        set_err(err, err_len, "SETREGSET(mmap) failed: %s", strerror(errno));
        return -1;
    }

    int status = 0;
    /* syscall enter */
    if (ptrace(PTRACE_SYSCALL, pid, nullptr, nullptr) != 0) {
        set_err(err, err_len, "PTRACE_SYSCALL failed: %s", strerror(errno));
        return -1;
    }
    if (wait_stop(pid, &status, 1000) <= 0) {
        set_err(err, err_len, "mmap enter timeout");
        return -1;
    }
    /* syscall exit */
    if (ptrace(PTRACE_SYSCALL, pid, nullptr, nullptr) != 0) {
        set_err(err, err_len, "PTRACE_SYSCALL failed: %s", strerror(errno));
        return -1;
    }
    if (wait_stop(pid, &status, 1000) <= 0) {
        set_err(err, err_len, "mmap exit timeout");
        return -1;
    }

    arm64_regs now;
    if (!read_regs(pid, &now)) {
        set_err(err, err_len, "GETREGSET(mmap) failed");
        return -1;
    }
    *out_addr = now.regs[0];

    /* 丢弃 mmap 的返回流程，把现场恢复成调用前 */
    write_regs(pid, saved);

    if (*out_addr == 0 || *out_addr == (uint64_t)-1) {
        set_err(err, err_len, "remote mmap returned 0x%llx", (unsigned long long)*out_addr);
        return -1;
    }
    return 0;
}

/*
 * 在目标进程里执行一次普通函数调用：设置寄存器 → CONT → 等 BRK → 读 x0。
 * stub_addr 必须指向一块可执行内存里的 `BRK #0; B .`。
 */
static int remote_call(pid_t pid, const arm64_regs* saved, uint64_t fn,
                       uint64_t a0, uint64_t a1, uint64_t a2, uint64_t a3,
                       uint64_t a4, uint64_t a5, uint64_t stub_addr,
                       uint64_t* out_ret, char* err, size_t err_len) {
    uint32_t insn = 0;
    uint64_t target = fn;
    while (peek(pid, target, &insn, sizeof(insn)) && is_bti(insn)) target += 4;

    arm64_regs call = *saved;
    call.regs[0] = a0;
    call.regs[1] = a1;
    call.regs[2] = a2;
    call.regs[3] = a3;
    call.regs[4] = a4;
    call.regs[5] = a5;
    call.regs[kRegX30] = stub_addr;
    call.pc = target;

    if (!write_regs(pid, &call)) {
        set_err(err, err_len, "SETREGSET failed: %s", strerror(errno));
        return -1;
    }
    if (ptrace(PTRACE_CONT, pid, nullptr, nullptr) != 0) {
        set_err(err, err_len, "PTRACE_CONT failed: %s", strerror(errno));
        return -1;
    }

    int status = 0;
    for (int i = 0; i < 600; ++i) {          /* 600 * 5ms = 3s */
        status = 0;
        pid_t w = waitpid(pid, &status, WUNTRACED | WNOHANG);
        if (w == 0) {
            usleep(5000);
            continue;
        }
        if (w < 0) break;
        if (!WIFSTOPPED(status)) break;

        int sig = WSTOPSIG(status);
        if (sig == SIGTRAP) {
            arm64_regs now;
            if (!read_regs(pid, &now)) {
                set_err(err, err_len, "GETREGSET after call failed");
                return -1;
            }
            if (out_ret) *out_ret = now.regs[0];
            return 0;
        }
        if (sig == SIGSEGV || sig == SIGBUS || sig == SIGILL) {
            set_err(err, err_len, "remote call crashed (sig %d)", sig);
            return -1;
        }
        /* 其他信号吞掉继续等 */
        ptrace(PTRACE_CONT, pid, nullptr, nullptr);
    }
    set_err(err, err_len, "remote call timeout");
    return -1;
}

static void set_err(char* err, size_t len, const char* fmt, ...) {
    if (!err || len == 0) return;
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(err, len, fmt, ap);
    va_end(ap);
}

/* ------------------------------------------------------------------ */
/* 主注入流程                                                          */
/* ------------------------------------------------------------------ */
int gyro_inject_so(pid_t pid, const char* so_path, char* err, size_t err_len) {
    return gyro_inject_so_ex(pid, so_path, nullptr, err, err_len);
}

int gyro_inject_so_ex(pid_t pid, const char* so_path, uint64_t* out_data_page,
                      char* err, size_t err_len) {
    if (out_data_page) *out_data_page = 0;
    if (pid <= 0 || !so_path) {
        set_err(err, err_len, "bad args");
        return -1;
    }
    if (pid == getpid()) {
        set_err(err, err_len, "refuse to inject self");
        return -1;
    }
    if (!is_arm64_process(pid)) {
        set_err(err, err_len, "target is not arm64");
        return -1;
    }

    /* 1) 解析远端符号地址 */
    uint64_t remote_dlopen = remote_symbol(pid, "dlopen", err, err_len);
    if (!remote_dlopen) return -1;
    uint64_t remote_mmap = remote_symbol(pid, "mmap64", err, err_len);
    if (!remote_mmap) remote_mmap = remote_symbol(pid, "mmap", err, err_len);
    if (!remote_mmap) return -1;

    /* 2) 停住目标 */
    if (ptrace(PTRACE_ATTACH, pid, nullptr, nullptr) != 0) {
        set_err(err, err_len, "PTRACE_ATTACH failed: %s", strerror(errno));
        return -1;
    }
    int status = 0;
    if (wait_stop(pid, &status, 2000) <= 0) {
        ptrace(PTRACE_DETACH, pid, nullptr, nullptr);
        set_err(err, err_len, "attach wait failed");
        return -1;
    }

    arm64_regs saved;
    if (!read_regs(pid, &saved)) {
        set_err(err, err_len, "GETREGSET failed: %s", strerror(errno));
        ptrace(PTRACE_DETACH, pid, nullptr, nullptr);
        return -1;
    }

    int rc = -1;
    do {
        /* 3) 申请一页 RWX 作为暂存区（桩 + 路径字符串） */
        uint64_t page = 0;
        if (remote_mmap_rwx(pid, &saved, remote_mmap, 4096, 7, &page, err, err_len) != 0) break;

        /* 4) 写桩：BRK #0 ; B . */
        uint32_t stub[2] = {0xD4200000u, 0x14000000u};
        if (!poke(pid, page, stub, sizeof(stub))) {
            set_err(err, err_len, "poke stub failed: %s", strerror(errno));
            break;
        }
        /* 路径放在同页 +0x100，离桩足够远 */
        uint64_t path_addr = page + 0x100;
        size_t plen = strlen(so_path) + 1;
        if (plen > 0xE00) plen = 0xE00;
        if (!poke(pid, path_addr, so_path, plen)) {
            set_err(err, err_len, "poke path failed: %s", strerror(errno));
            break;
        }

        /* 5) 远程 dlopen(path, RTLD_NOW) */
        uint64_t handle = 0;
        if (remote_call(pid, &saved, remote_dlopen, path_addr, 2, 0, 0, 0, 0,
                        page, &handle, err, err_len) != 0) {
            break;
        }
        if (handle == 0) {
            set_err(err, err_len, "remote dlopen returned null");
            rc = -2;
            break;
        }
        rc = 0;

        /*
         * 7) 给 shim 塞共享区指针（关键一步）
         *
         * 游戏进程的加固库会拦 openat，shim 读不了 /data/local/tmp。
         * 这里的做法是：在目标进程里 mmap 一页 RW，把共享文件当前内容复制进去，
         * 再把页地址写进 shim 导出的 g_gyro_data_ptr。
         * shim 直接用这块内存，全程不碰文件系统。
         */
        uint64_t dlsym_fn = remote_symbol(pid, "dlsym", err, err_len);
        if (!dlsym_fn) {
            fprintf(stderr, "[gyro] remote_symbol(dlsym) failed: %s\n", err);
        } else {
            uint64_t data_page = 0;
            int mr = remote_mmap_rwx(pid, &saved, remote_mmap, 4096, 3 /*RW*/,
                                     &data_page, err, err_len);
            if (mr != 0) {
                fprintf(stderr, "[gyro] mmap data page failed: %s\n", err);
            } else {
                /* 把共享文件的当前内容搬过去，shim 才能通过 magic 校验 */
                int sfd = open(GYRO_SHM_PATH, O_RDONLY);
                if (sfd >= 0) {
                    uint8_t buf[GYRO_SHM_SIZE];
                    memset(buf, 0, sizeof(buf));
                    ssize_t got = read(sfd, buf, sizeof(buf));
                    close(sfd);
                    if (got > 0) poke(pid, data_page, buf, (size_t)got);
                }

                uint64_t name_addr = page + 0x800;   /* 复用暂存页的空闲区 */
                const char* sym_name = "g_gyro_data_ptr";
                poke(pid, name_addr, sym_name, strlen(sym_name) + 1);

                uint64_t sym = 0;
                int cr = remote_call(pid, &saved, dlsym_fn, handle, name_addr,
                                     0, 0, 0, 0, page, &sym, err, err_len);
                if (cr != 0) {
                    fprintf(stderr, "[gyro] remote dlsym call failed: %s\n", err);
                } else if (!sym) {
                    fprintf(stderr, "[gyro] dlsym(g_gyro_data_ptr) returned null\n");
                } else {
                    poke(pid, sym, &data_page, sizeof(data_page));
                    if (out_data_page) *out_data_page = data_page;
                    fprintf(stderr, "[gyro] data page 0x%llx -> sym 0x%llx\n",
                            (unsigned long long)data_page, (unsigned long long)sym);
                }
            }
        }
        break;
    } while (0);

    /* 6) 恢复现场并放行 */
    write_regs(pid, &saved);
    ptrace(PTRACE_DETACH, pid, nullptr, nullptr);
    return rc;
}

/* system_server 的 pid（pidof 的等价实现） */
pid_t gyro_find_system_server() {
    std::vector<pid_t> candidates;
    DIR* d = opendir("/proc");
    if (!d) return -1;
    struct dirent* de;
    while ((de = readdir(d)) != nullptr) {
        char* end = nullptr;
        long v = strtol(de->d_name, &end, 10);
        if (!end || *end != '\0' || v <= 0) continue;
        char cpath[64];
        snprintf(cpath, sizeof(cpath), "/proc/%ld/comm", v);
        int fd = open(cpath, O_RDONLY);
        if (fd < 0) continue;
        char comm[64] = {0};
        ssize_t n = read(fd, comm, sizeof(comm) - 1);
        close(fd);
        if (n <= 0) continue;
        if (strncmp(comm, "system_server", 13) == 0) {
            candidates.push_back((pid_t)v);
        }
    }
    closedir(d);
    return candidates.empty() ? -1 : candidates.front();
}

/* 按包名找主进程 pid */
pid_t gyro_find_pid_by_package(const char* pkg) {
    if (!pkg || !pkg[0]) return -1;
    pid_t best = -1;
    DIR* d = opendir("/proc");
    if (!d) return -1;
    struct dirent* de;
    while ((de = readdir(d)) != nullptr) {
        char* end = nullptr;
        long v = strtol(de->d_name, &end, 10);
        if (!end || *end != '\0' || v <= 0) continue;
        char cpath[64];
        snprintf(cpath, sizeof(cpath), "/proc/%ld/cmdline", v);
        int fd = open(cpath, O_RDONLY);
        if (fd < 0) continue;
        char cmdline[256] = {0};
        ssize_t n = read(fd, cmdline, sizeof(cmdline) - 1);
        close(fd);
        if (n <= 0) continue;
        if (strcmp(cmdline, pkg) == 0) {
            best = (pid_t)v;
            break;
        }
    }
    closedir(d);
    return best;
}
