/*
 * gyro_hook.cpp — 注入到目标进程内的陀螺仪注入 shim（libgyro_shim.so）
 *
 * 运行时被 dlopen 进目标进程，构造函数起一个线程等待符号就绪后安装 inline hook。
 * 支持两个 hook 点：
 *   SYSTEM 模式：libsensorservice.so  android::SensorDevice::poll
 *                → 全局改掉所有陀螺仪事件，任何游戏都吃得到，不用知道包名。
 *   PROC   模式：libandroid.so         android::SensorEventQueue::dispatchSensorEvent
 *                → 只改目标进程自己拿到的数据，崩也只崩游戏。
 *
 * 共享区里的 pulseDeg[] 是「本帧还想再转多少度」，本文件按传感器事件 dt 摊分。
 * 总转角因此与事件率、推理帧率都无关。
 */
#include <cstdint>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <cerrno>
#include <cmath>
#include <unistd.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <link.h>
#include <elf.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>

#include "gyro_shared.h"
#include "arm64_hook.h"

#define GYRO_LOG(...) do { if (g_verbose) { fprintf(stderr, "[gyro_shim] " __VA_ARGS__); } } while (0)

/* ------------------------------------------------------------------ */
/* sensors_event_t（只复制本项目需要的部分，ABI 固定 104 字节）          */
/* ------------------------------------------------------------------ */
typedef struct {
    int32_t version;
    int32_t sensor;
    int32_t type;
    int32_t reserved0;
    int64_t timestamp; /* nanoseconds */
    union {
        float data[16];
        struct {
            float x, y, z;
            int8_t status;
            uint8_t reserved[3];
        } vec;
    };
    uint32_t flags;
    int32_t reserved1[3];
} gyro_sensors_event_t;

static constexpr size_t kEventSize = 104;

/* ------------------------------------------------------------------ */
/* 全局状态                                                            */
/* ------------------------------------------------------------------ */
static GyroShm* g_shm = nullptr;
static bool g_verbose = false;
static arm64hook::Trampoline g_tramp;

static float g_pendingDeg[GYRO_AXIS_COUNT];
static int64_t g_lastTsNs = 0;
static uint32_t g_hit = 0;
static uint32_t g_drop = 0;

typedef ssize_t (*poll_fn_t)(void* self, gyro_sensors_event_t* buffer, size_t count);
typedef ssize_t (*read_fn_t)(void* self, gyro_sensors_event_t* events, size_t count);
typedef ssize_t (*getevents_fn_t)(void* queue, gyro_sensors_event_t* events, size_t count);

static poll_fn_t g_orig_poll = nullptr;
static read_fn_t g_orig_read = nullptr;
static getevents_fn_t g_orig_getevents = nullptr;

/* ------------------------------------------------------------------ */
/* 共享区                                                              */
/* ------------------------------------------------------------------ */

/*
 * 由注入器在 dlopen 之后直接写入的共享区地址。
 *
 * 为什么需要这条通路：
 *   国内游戏（腾讯 ACE / 网易易盾等）会在进程里拦 openat，
 *   shim 读 /data/local/tmp 下的共享文件会直接失败（表现为 hookErr=-5）。
 *   注入器本来就在目标进程里做 ptrace，顺手 mmap 一页、把地址写进这个
 *   导出符号，比任何 IPC 都可靠 —— 全程不碰文件系统。
 */
extern "C" __attribute__((visibility("default"))) void* g_gyro_data_ptr = nullptr;

static bool attach_shm() {
    /* 优先用注入器塞进来的内存页 */
    void* injected = __atomic_load_n(&g_gyro_data_ptr, __ATOMIC_ACQUIRE);
    if (injected) {
        GyroShm* p = (GyroShm*)injected;
        if (p->magic == GYRO_SHM_MAGIC) {
            g_shm = p;
            GYRO_LOG("shm from injected ptr %p enable=%d\n", injected, p->enable);
            return true;
        }
        GYRO_LOG("injected ptr %p magic mismatch 0x%08x\n", injected, p->magic);
    }
    /*
     * 用裸 syscall 打开 + 映射，不走 libc 的 open/mmap。
     *
     * 原因：国内游戏（腾讯 TP、网易易盾等）的加固库会在进程里 hook
     * open/openat/fopen，把非白名单路径直接拦掉。走 libc 会拿到 -1，
     * 表现为 hookErr=-5「shim 连不上共享区」。
     */
    long fd = syscall(__NR_openat, AT_FDCWD, GYRO_SHM_PATH, O_RDWR, 0);
    if (fd < 0) {
        GYRO_LOG("openat %s failed: ret=%ld errno=%d\n", GYRO_SHM_PATH, fd, errno);
        return false;
    }
    GYRO_LOG("openat ok fd=%ld\n", fd);

    struct stat st;
    memset(&st, 0, sizeof(st));
    long fr = syscall(__NR_fstat, (int)fd, &st);
    if (fr != 0 || (size_t)st.st_size < sizeof(GyroShm)) {
        GYRO_LOG("fstat failed or size too small: ret=%ld errno=%d size=%lld need=%zu\n",
                 fr, errno, (long long)st.st_size, sizeof(GyroShm));
        syscall(__NR_close, (int)fd);
        return false;
    }
    GYRO_LOG("fstat ok size=%lld\n", (long long)st.st_size);

    long p = syscall(__NR_mmap, nullptr, sizeof(GyroShm),
                     PROT_READ | PROT_WRITE, MAP_SHARED, (int)fd, 0);
    syscall(__NR_close, (int)fd);
    if (p == -1) {
        GYRO_LOG("mmap shm failed: ret=%ld errno=%d\n", p, errno);
        return false;
    }
    GYRO_LOG("mmap ok at %p\n", (void*)(uintptr_t)p);
    g_shm = (GyroShm*)(uintptr_t)p;
    if (g_shm->magic != GYRO_SHM_MAGIC) {
        GYRO_LOG("shm magic mismatch: 0x%08x expect 0x%08x\n", g_shm->magic, GYRO_SHM_MAGIC);
        syscall(__NR_munmap, (void*)g_shm, sizeof(GyroShm));
        g_shm = nullptr;
        return false;
    }
    GYRO_LOG("shm attached ok, enable=%d\n", g_shm->enable);
    return true;
}

/* 取走写端累积的角度预算 */
static void drain_pulse() {
    for (int i = 0; i < GYRO_AXIS_COUNT; ++i) {
        uint32_t bits = __atomic_exchange_n(&g_shm->pulseBits[i], 0u, __ATOMIC_ACQ_REL);
        float v;
        memcpy(&v, &bits, sizeof(v));
        if (v == 0.0f) continue;
        if (std::fabs(v) < 1e-4f) continue;
        g_pendingDeg[i] += v;
    }
}

/*
 * 把一个传感器事件的角度预算摊销成角速度叠加到 data[] 上。
 * 返回实际叠加的角度（度），用于统计。
 *
 * 注意：这里不取脉冲。脉冲在一次 poll 里只取一次（见 hook_poll），
 * 否则第一个事件不是陀螺仪时预算会被漏掉。
 */
static float apply_to_event(gyro_sensors_event_t* ev) {
    if (!g_shm || !g_shm->enable) {
        g_pendingDeg[0] = g_pendingDeg[1] = g_pendingDeg[2] = 0.0f;
        return 0.0f;
    }

    int type = ev->type;
    if (type != GYRO_TYPE_GYROSCOPE && type != GYRO_TYPE_GYROSCOPE_UNCALIBRATED) {
        return 0.0f;
    }
    int want_handle = g_shm->gyroHandle;
    if (want_handle >= 0 && ev->sensor != want_handle) return 0.0f;

    int64_t ts = ev->timestamp;
    int64_t dt_ns;
    if (g_lastTsNs == 0 || ts <= g_lastTsNs) {
        dt_ns = 5000000; /* 默认 5ms */
    } else {
        dt_ns = ts - g_lastTsNs;
        if (dt_ns > 100000000) dt_ns = 5000000; /* 掉线重置 */
    }
    g_lastTsNs = ts;

    float dt = (float)dt_ns / 1e9f;
    if (dt < 1e-4f) dt = 1e-4f;

    float maxRate = g_shm->maxDegPerSec;
    if (maxRate <= 0.0f) maxRate = 2000.0f;
    float deadband = g_shm->deadbandDeg;

    float appliedTotal = 0.0f;

    /* 轴映射由 App 按屏幕方向下发，缺省退回竖屏映射 */
    uint32_t yawIdx = GYRO_DATA_IDX_YAW;
    uint32_t pitchIdx = GYRO_DATA_IDX_PITCH;
    int32_t ya = g_shm->yawAxisIdx;
    int32_t pa = g_shm->pitchAxisIdx;
    if (ya >= 0 && ya <= 2) yawIdx = (uint32_t)ya;
    if (pa >= 0 && pa <= 2) pitchIdx = (uint32_t)pa;

    const uint32_t kIdx[GYRO_AXIS_COUNT] = {
        yawIdx, pitchIdx, GYRO_DATA_IDX_ROLL};

    for (int axis = 0; axis < GYRO_AXIS_COUNT; ++axis) {
        float want = g_pendingDeg[axis];
        if (want == 0.0f) continue;
        if (std::fabs(want) < deadband) {
            g_pendingDeg[axis] = 0.0f;
            __atomic_add_fetch(&g_shm->dropCount, 1u, __ATOMIC_RELAXED);
            continue;
        }
        float maxStep = maxRate * dt; /* 本事件最多转这么多度 */
        float step = want;
        if (step > maxStep) step = maxStep;
        if (step < -maxStep) step = -maxStep;

        /* 度/秒 → 弧度/秒，叠加到原始角速度上 */
        float radPerSec = (step / dt) * 0.017453292519943295f;
        ev->data[kIdx[axis]] += radPerSec;

        g_pendingDeg[axis] -= step;
        if (std::fabs(g_pendingDeg[axis]) < 1e-3f) g_pendingDeg[axis] = 0.0f;
        appliedTotal += std::fabs(step);
    }

    if (appliedTotal > 0.0f) {
        g_hit++;
        g_shm->hitCount = g_hit;
        g_shm->lastDtMs = dt * 1000.0f;
        g_shm->lastAppliedDeg = appliedTotal;
    }
    return appliedTotal;
}

/* ------------------------------------------------------------------ */
/* hook 目标 A（首选）：libsensor.so → SensorEventQueue::read         */
/*                                                                     */
/* 这是所有传感器数据的必经入口：Java 层 SensorManager 和 NDK 的        */
/* ASensorEventQueue_getEvents 最终都落到这里。符号是导出的，          */
/* 而 dispatchSensorEvent / SensorDevice::poll 在多数 ROM 上被裁掉。   */
/* ------------------------------------------------------------------ */
static ssize_t hook_read(void* self, gyro_sensors_event_t* events, size_t count) {
    ssize_t n = g_orig_read(self, events, count);
    if (!g_shm) return n;
    __atomic_add_fetch(&g_shm->readCalls, 1u, __ATOMIC_RELAXED);
    if (n <= 0 || !events) return n;
    g_shm->lastEventType = (uint32_t)events[0].type;
    g_shm->lastSensorHandle = events[0].sensor;
    if (!g_shm->enable) return n;

    drain_pulse();
    for (ssize_t i = 0; i < n; ++i) {
        uint8_t* base = (uint8_t*)events + (size_t)i * kEventSize;
        apply_to_event((gyro_sensors_event_t*)base);
    }
    return n;
}

/* ------------------------------------------------------------------ */
/* hook 目标 B（后备）：libandroid.so → ASensorEventQueue_getEvents   */
/* 只覆盖 NDK 读法，Java 层不走这里，但符号一定导出。                   */
/* ------------------------------------------------------------------ */
static ssize_t hook_getevents(void* queue, gyro_sensors_event_t* events, size_t count) {
    ssize_t n = g_orig_getevents(queue, events, count);
    if (n <= 0 || !events || !g_shm || !g_shm->enable) return n;

    drain_pulse();
    for (ssize_t i = 0; i < n; ++i) {
        uint8_t* base = (uint8_t*)events + (size_t)i * kEventSize;
        apply_to_event((gyro_sensors_event_t*)base);
    }
    return n;
}

/* ------------------------------------------------------------------ */
/* hook 目标 C：libsensorservice.so → SensorDevice::poll              */
/* 只在还导出该符号的 ROM 上有用（本机已裁掉，保留兼容）。              */
/* ------------------------------------------------------------------ */
static ssize_t hook_poll(void* self, gyro_sensors_event_t* buffer, size_t count) {
    ssize_t n = g_orig_poll(self, buffer, count);
    if (n <= 0 || !buffer || !g_shm || !g_shm->enable) return n;

    drain_pulse();
    for (ssize_t i = 0; i < n; ++i) {
        uint8_t* base = (uint8_t*)buffer + (size_t)i * kEventSize;
        apply_to_event((gyro_sensors_event_t*)base);
    }
    return n;
}

/* ------------------------------------------------------------------ */
/* 符号解析                                                            */
/* ------------------------------------------------------------------ */
static const char* kReadSyms[] = {
    "_ZN7android16SensorEventQueue4readEP12ASensorEventm",
    "_ZN7android16SensorEventQueue4readEP12ASensorEventj",
    nullptr,
};

static const char* kGetEventsSyms[] = {
    "ASensorEventQueue_getEvents",
    nullptr,
};

static const char* kPollSyms[] = {
    "_ZN7android13SensorDevice4pollEP14sensors_event_tm",
    "_ZN7android13SensorDevice4pollEP14sensors_event_ti",
    "_ZN7android13SensorDevice4pollEP14sensors_event_tj",
    nullptr,
};

/*
 * 在指定库里按名字找符号 —— 直接解析 ELF 动态符号表。
 *
 * 为什么不能用 dlsym：
 *   libsensor.so 是由 libandroid.so 的 DT_NEEDED 带进进程的，
 *   bionic 的 dlsym(RTLD_DEFAULT) 搜不到它的符号（返回 NULL）；
 *   而 dlopen("libsensor.so") 又被 linker namespace 拦（非 NDK 公开库）。
 *   所以只能自己从 PT_DYNAMIC 里读 DT_SYMTAB / DT_STRTAB 逐个比对。
 */
struct SymFindCtx {
    const char* lib_substr;
    const char* sym_name;
    void* result;
};

static int sym_find_cb(dl_phdr_info* info, size_t /*size*/, void* data) {
    SymFindCtx* ctx = (SymFindCtx*)data;
    if (!info->dlpi_name || !strstr(info->dlpi_name, ctx->lib_substr)) return 0;

    const Elf64_Dyn* dyn = nullptr;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = (const Elf64_Dyn*)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const Elf64_Sym* symtab = nullptr;
    const char* strtab = nullptr;
    const uint32_t* hash = nullptr;
    const uint32_t* gnu_hash = nullptr;

    for (const Elf64_Dyn* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:
                symtab = (const Elf64_Sym*)(info->dlpi_addr + d->d_un.d_ptr);
                break;
            case DT_STRTAB:
                strtab = (const char*)(info->dlpi_addr + d->d_un.d_ptr);
                break;
            case DT_HASH:
                hash = (const uint32_t*)(info->dlpi_addr + d->d_un.d_ptr);
                break;
            case DT_GNU_HASH:
                gnu_hash = (const uint32_t*)(info->dlpi_addr + d->d_un.d_ptr);
                break;
            default:
                break;
        }
    }
    if (!symtab || !strtab) return 0;

    size_t count = 0;
    if (hash) {
        count = hash[1];                 /* nchain */
    } else if (gnu_hash) {
        uint32_t nbuckets = gnu_hash[0];
        uint32_t symoffset = gnu_hash[1];
        uint32_t bloom_size = gnu_hash[2];
        const uint32_t* buckets = gnu_hash + 4 + bloom_size * 2;
        const uint32_t* chain = buckets + nbuckets;
        uint32_t maxsym = 0;
        for (uint32_t i = 0; i < nbuckets; ++i) {
            if (buckets[i] > maxsym) maxsym = buckets[i];
        }
        if (maxsym < symoffset) {
            count = symoffset;
        } else {
            uint32_t i = maxsym;
            while (((chain[i - symoffset]) & 1u) == 0) ++i;
            count = (size_t)i + 1;
        }
    } else {
        return 0;
    }

    for (size_t i = 0; i < count; ++i) {
        const char* n = strtab + symtab[i].st_name;
        if (n && strcmp(n, ctx->sym_name) == 0 && symtab[i].st_value != 0) {
            ctx->result = (void*)(uintptr_t)(info->dlpi_addr + symtab[i].st_value);
            return 1;                    /* 停止遍历 */
        }
    }
    return 0;
}

static void* find_sym_in_lib(const char* lib_substr, const char* sym_name) {
    SymFindCtx ctx = {lib_substr, sym_name, nullptr};
    dl_iterate_phdr(sym_find_cb, &ctx);
    return ctx.result;
}

static void* resolve_from(const char* libname, const char** names) {
    /* 1) 直接解析目标库的 .dynsym —— 唯一可靠的方式 */
    for (int i = 0; names[i]; ++i) {
        void* p = find_sym_in_lib(libname, names[i]);
        if (p) return p;
    }
    /* 2) 兜底：符号恰好是全局可见的（NDK 库）时 dlsym 也能拿到 */
    for (int i = 0; names[i]; ++i) {
        void* p = dlsym(RTLD_DEFAULT, names[i]);
        if (p) return p;
    }
    void* h = dlopen(libname, RTLD_NOW | RTLD_NOLOAD);
    if (!h) h = dlopen(libname, RTLD_NOW);
    if (!h) return nullptr;
    for (int i = 0; names[i]; ++i) {
        void* p = dlsym(h, names[i]);
        if (p) return p;
    }
    return nullptr;
}

/* ------------------------------------------------------------------ */
/* 安装                                                                */
/* ------------------------------------------------------------------ */

/* addr 是否落在任何一个 libgyro_shim 的映射里 */
static bool in_own_module(uint64_t addr) {
    FILE* f = fopen("/proc/self/maps", "r");
    if (!f) return false;
    char line[1024];
    bool hit = false;
    while (fgets(line, sizeof(line), f)) {
        if (!strstr(line, "libgyro_shim")) continue;
        uint64_t start = 0, end = 0;
        if (sscanf(line, "%lx-%lx", &start, &end) < 2) continue;
        if (addr >= start && addr < end) {
            hit = true;
            break;
        }
    }
    fclose(f);
    return hit;
}

static int try_install(void* fn, void* replace, void** out_orig) {
    if (!fn) return GYRO_HOOK_ESYM;

    /*
     * 入口已经是本工具的跳转：说明这个进程被上一份 shim 注入过
     * （App 更新后 so 路径变了，会再 dlopen 一次新文件）。
     * 旧 shim 仍然有效（共享区是同一个文件），直接当成功，绝不能重复打补丁。
     */
    uint64_t dest = 0;
    if (arm64hook::decode_own_patch(fn, &dest) && in_own_module(dest)) {
        if (g_shm) g_shm->patchStage = 2;   /* 已存在旧的 hook */
        if (out_orig) *out_orig = nullptr;
        return GYRO_HOOK_OK;
    }

    void* orig = nullptr;
    int stage = 0;
    int rc = arm64hook::install(fn, replace, &orig, &g_tramp, &stage);
    if (rc != 0) {
        if (g_shm) g_shm->patchStage = 3;   /* 打补丁失败 */
        return (rc == -3) ? GYRO_HOOK_EPATCH : GYRO_HOOK_EPERM;
    }
    if (g_shm) g_shm->patchStage = 1;       /* 本次新打的补丁 */
    if (out_orig) *out_orig = orig;
    return GYRO_HOOK_OK;
}

/*
 * 按「覆盖面从大到小」依次尝试：
 *   1. libsensor.so  SensorEventQueue::read   —— 全部传感器数据的必经入口
 *   2. libandroid.so ASensorEventQueue_getEvents —— NDK 读法
 *   3. libsensorservice.so SensorDevice::poll —— 部分 ROM 还留着这个符号
 * 每个 ROM 裁掉的符号不同，所以不靠 mode 决定，而是按可用性回退。
 */
static int install_for_mode(int mode) {
    (void)mode;

    void* fn = resolve_from("libsensor.so", kReadSyms);
    if (g_shm) g_shm->readSymAddr = (uint64_t)(uintptr_t)fn;
    if (fn) {
        void* orig = nullptr;
        int rc = try_install(fn, (void*)&hook_read, &orig);
        if (g_shm) g_shm->readInstallRc = rc;
        if (rc == GYRO_HOOK_OK) {
            g_orig_read = (read_fn_t)orig;
            return GYRO_HOOK_OK;
        }
        if (rc == GYRO_HOOK_EPATCH) return rc;
    }

    fn = resolve_from("libandroid.so", kGetEventsSyms);
    if (fn) {
        void* orig = nullptr;
        int rc = try_install(fn, (void*)&hook_getevents, &orig);
        if (g_shm) g_shm->getEventsInstallRc = rc;
        if (rc == GYRO_HOOK_OK) {
            g_orig_getevents = (getevents_fn_t)orig;
            return GYRO_HOOK_OK;
        }
    }

    fn = resolve_from("libsensorservice.so", kPollSyms);
    if (fn) {
        void* orig = nullptr;
        int rc = try_install(fn, (void*)&hook_poll, &orig);
        if (rc == GYRO_HOOK_OK) {
            g_orig_poll = (poll_fn_t)orig;
            return GYRO_HOOK_OK;
        }
    }

    return GYRO_HOOK_ESYM;
}

static void* installer_thread(void*) {
    /* 共享区可能比 shim 稍晚就绪，轮询 5 秒 */
    for (int i = 0; i < 50 && !g_shm; ++i) {
        if (!attach_shm()) {
            usleep(100 * 1000);
        }
    }
    if (!g_shm) {
        /* 连不上共享区：99% 是 SELinux 没放行 /data/local/tmp，明确报出来 */
        return nullptr;
    }

    int mode = g_shm->hookMode;
    int rc = GYRO_HOOK_ESYM;
    for (int i = 0; i < 20; ++i) {
        rc = install_for_mode(mode);
        if (rc == GYRO_HOOK_OK) break;
        if (rc == GYRO_HOOK_EPATCH) break; /* 打补丁失败重试无意义 */
        usleep(200 * 1000);                /* 等目标 so 被 dlopen */
    }

    g_shm->hookErr = rc;
    g_shm->hookedPid = getpid();
    /* 报告实际使用的共享区地址，供 daemon 复用实例时同步脉冲 */
    g_shm->selfDataPage = (uint64_t)(uintptr_t)g_shm;
    return nullptr;
}

__attribute__((constructor)) static void gyro_shim_init() {
    const char* v = getenv("GYRO_SHIM_VERBOSE");
    /* 默认打开日志：目标进程的 stderr 会进 logcat，排障时能直接看到卡在哪一步 */
    g_verbose = (v == nullptr) || (v[0] != '0');

    pthread_t th;
    if (pthread_create(&th, nullptr, installer_thread, nullptr) == 0) {
        pthread_detach(th);
    }
}
