/*
 * gyro_daemon.cpp — root 侧陀螺仪自瞄的落地工作
 *
 * 职责：
 *   1. 建共享区文件（/data/local/tmp/.gyro_aim.bin），chmod 0666，让 App 与
 *      被注入进程都能 mmap。
 *   2. 处理 SELinux：优先 magiskpolicy --live 打精确规则，退而求其次 setenforce 0。
 *      KernelSU / APatch 没有 magiskpolicy，必须走后者。
 *   3. 调注入器把 libgyro_shim.so 塞进目标游戏进程，并回读结果。
 *
 * 之所以把 so 直接指向 App 的 nativeLibraryDir：
 *   /data/local/tmp 在多数 ROM 上是 noexec，dlopen 会失败；
 *   而 nativeLibraryDir 是 apk_data_file，可执行且可读。
 */
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <cerrno>
#include <cstdint>
#include <unistd.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>

#include "gyro_shared.h"
#include "gyro_injector.h"
#include "gyro_daemon.h"

static GyroShm* g_shm = nullptr;
static int g_shm_fd = -1;

/* ------------------------------------------------------------------ */
/* 目标进程共享区同步                                                  */
/*                                                                     */
/* 游戏进程的加固库会拦 openat，shim 读不到 /data/local/tmp 的文件。      */
/* 注入器已经在目标进程里 mmap 了一页，这里起个线程把 App 写的脉冲       */
/* pwrite 进去，shim 直接读那块内存。                                    */
/* ------------------------------------------------------------------ */
static volatile int g_sync_run = 0;
static pthread_t g_sync_tid;
static pid_t g_target_pid = 0;
static uint64_t g_target_page = 0;

static void* gyro_sync_thread(void*) {
    int sfd = open(GYRO_SHM_PATH, O_RDONLY);
    if (sfd < 0) return nullptr;
    GyroShm* local = (GyroShm*)mmap(nullptr, GYRO_SHM_SIZE, PROT_READ,
                                    MAP_SHARED, sfd, 0);
    close(sfd);
    if (local == MAP_FAILED) return nullptr;

    char mempath[64];
    snprintf(mempath, sizeof(mempath), "/proc/%d/mem", (int)g_target_pid);
    int mem = open(mempath, O_RDWR);
    if (mem < 0) {
        munmap(local, GYRO_SHM_SIZE);
        return nullptr;
    }

    int32_t last_enable = -2;
    uint32_t last_seq = 0;
    int32_t last_yaw_axis = -99;
    int32_t last_pitch_axis = -99;

    while (g_sync_run) {
        int32_t en = local->enable;
        if (en != last_enable) {
            last_enable = en;
            pwrite(mem, &local->enable, sizeof(int32_t), (off_t)(g_target_page + 8));
        }
        uint32_t seq = local->pulseSeq;
        if (seq != last_seq) {
            last_seq = seq;
            /* 同步 [24, 60)：gyroHandle + 脉冲 + 参数。
             * 跳过 16/20 的 hookedPid/hookErr，那是 shim 自己写的。 */
            pwrite(mem, ((char*)local) + 24, 36, (off_t)(g_target_page + 24));
        }
        /* 轴映射单独检测：它不在 [24,60) 里，漏了就会出现「点 X/Y/Z 没反应」 */
        if (local->yawAxisIdx != last_yaw_axis || local->pitchAxisIdx != last_pitch_axis) {
            last_yaw_axis = local->yawAxisIdx;
            last_pitch_axis = local->pitchAxisIdx;
            pwrite(mem, ((char*)local) + 120, 8, (off_t)(g_target_page + 120));
        }
        usleep(2000);
    }

    close(mem);
    munmap(local, GYRO_SHM_SIZE);
    return nullptr;
}

static void gyro_sync_stop(void);

static void gyro_sync_start(pid_t pid, uint64_t page) {
    gyro_sync_stop();
    if (pid <= 0 || page == 0) return;
    g_target_pid = pid;
    g_target_page = page;
    g_sync_run = 1;
    if (pthread_create(&g_sync_tid, nullptr, gyro_sync_thread, nullptr) == 0) {
        pthread_detach(g_sync_tid);
        fprintf(stderr, "[gyro] sync thread started pid=%d page=0x%llx\n",
                (int)pid, (unsigned long long)page);
    } else {
        g_sync_run = 0;
    }
}

static void gyro_sync_stop(void) {
    if (g_sync_run) {
        g_sync_run = 0;
        usleep(10000);
    }
}

void gyro_shutdown(void) {
    gyro_sync_stop();
}

/* ------------------------------------------------------------------ */
/* 共享区                                                              */
/* ------------------------------------------------------------------ */
int gyro_shm_init() {
    if (g_shm) return 0;

    int fd = open(GYRO_SHM_PATH, O_RDWR | O_CREAT, 0666);
    if (fd < 0) {
        fprintf(stderr, "[gyro] open %s failed: %d\n", GYRO_SHM_PATH, errno);
        return -1;
    }
    if (ftruncate(fd, GYRO_SHM_SIZE) != 0) {
        fprintf(stderr, "[gyro] ftruncate failed: %d\n", errno);
        close(fd);
        return -1;
    }
    /* 让普通 app 也能读写（DAC 层面）；SELinux 另算 */
    if (fchmod(fd, 0666) != 0) {
        fprintf(stderr, "[gyro] fchmod failed: %d\n", errno);
    }

    void* p = mmap(nullptr, GYRO_SHM_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        fprintf(stderr, "[gyro] mmap failed: %d\n", errno);
        close(fd);
        return -1;
    }

    g_shm = (GyroShm*)p;

    /*
     * 重复 GYRO_INIT（App 重启、点「重新注入」）时不能 memset：
     * 共享区里可能有正在跑的 shim 的 enable 状态和统计，
     * 清掉会让它以为被关闭，而且 hit/drop 归零会让排障误判。
     */
    if (g_shm->magic == GYRO_SHM_MAGIC) {
        g_shm->version = GYRO_SHM_VERSION;
        g_shm_fd = fd;
        fprintf(stderr, "[gyro] shm reused at %s\n", GYRO_SHM_PATH);
        return 0;
    }

    memset(g_shm, 0, sizeof(GyroShm));
    g_shm->magic = GYRO_SHM_MAGIC;
    g_shm->version = GYRO_SHM_VERSION;
    g_shm->enable = 0;
    g_shm->hookMode = GYRO_HOOK_TARGET_PROC;
    g_shm->hookedPid = 0;
    g_shm->hookErr = GYRO_HOOK_ESHM;   /* 还没注入，先标记成「shim 没连上」 */
    g_shm->gyroHandle = -1;
    g_shm->yawAxisIdx = GYRO_DATA_IDX_YAW;     /* 0 会被当成 x 轴，必须显式初始化 */
    g_shm->pitchAxisIdx = GYRO_DATA_IDX_PITCH;
    g_shm->maxDegPerSec = 1800.0f;
    g_shm->deadbandDeg = 0.05f;
    g_shm->degPerPx = 0.06f;
    g_shm->rawScale = 1.0f;

    g_shm_fd = fd;
    fprintf(stderr, "[gyro] shm ready at %s\n", GYRO_SHM_PATH);
    return 0;
}

GyroShm* gyro_shm() { return g_shm; }

/* ------------------------------------------------------------------ */
/* SELinux                                                             */
/* ------------------------------------------------------------------ */

/* system() 返回的是 wait status，必须解包；
 * 否则命令不存在（127）也会被当成成功，导致 SELinux 实际没放行。 */
static bool run_cmd(const char* cmd) {
    int rc = system(cmd);
    if (rc == -1) return false;
    return WIFEXITED(rc) && WEXITSTATUS(rc) == 0;
}

static bool has_cmd(const char* name) {
    char buf[160];
    snprintf(buf, sizeof(buf), "command -v %s >/dev/null 2>&1", name);
    return run_cmd(buf);
}

static bool is_enforcing() {
    int fd = open("/sys/fs/selinux/enforce", O_RDONLY);
    if (fd < 0) return false;
    char c = '0';
    if (read(fd, &c, 1) != 1) c = '0';
    close(fd);
    return c == '1';
}

/*
 * 返回 0 = 已经是 permissive 或精确规则已打上；
 *      1 = 降级成 permissive；
 *     -1 = 都不行（注入会失败）
 */
int gyro_prepare_sepolicy() {
    if (!is_enforcing()) return 0;

    if (has_cmd("magiskpolicy")) {
        static const char* kRules[] = {
            "magiskpolicy --live 'allow system_server shell_data_file file { open read write getattr map execute }'",
            "magiskpolicy --live 'allow system_server shell_data_file dir { search }'",
            "magiskpolicy --live 'allow untrusted_app shell_data_file file { open read write getattr map }'",
            "magiskpolicy --live 'allow untrusted_app shell_data_file dir { search }'",
            "magiskpolicy --live 'allow untrusted_app_27 shell_data_file file { open read write getattr map }'",
            "magiskpolicy --live 'allow untrusted_app_27 shell_data_file dir { search }'",
            "magiskpolicy --live 'allow priv_app shell_data_file file { open read write getattr map }'",
            "magiskpolicy --live 'allow priv_app shell_data_file dir { search }'",
            "magiskpolicy --live 'allow platform_app shell_data_file file { open read write getattr map }'",
            nullptr,
        };
        bool any = false;
        for (int i = 0; kRules[i]; ++i) {
            if (run_cmd(kRules[i])) any = true;
        }
        if (any) {
            fprintf(stderr, "[gyro] sepolicy rules loaded\n");
            return 0;
        }
    } else {
        fprintf(stderr, "[gyro] magiskpolicy not found (KernelSU/APatch?), fallback to permissive\n");
    }

    /* 兜底：临时 permissive */
    if (run_cmd("setenforce 0")) {
        fprintf(stderr, "[gyro] setenforce 0 (permissive fallback)\n");
        return 1;
    }
    fprintf(stderr, "[gyro] setenforce 0 failed\n");
    return -1;
}

int gyro_restore_sepolicy() {
    if (!is_enforcing()) {
        if (run_cmd("setenforce 1")) return 0;
    }
    return -1;
}

/* ------------------------------------------------------------------ */
/* 注入                                                                */
/* ------------------------------------------------------------------ */
int gyro_inject(int mode, const char* pkg_or_null, const char* shim_path,
                char* err, size_t err_len) {
    if (!shim_path || !shim_path[0]) {
        snprintf(err, err_len, "shim path empty");
        return -1;
    }
    if (!g_shm && gyro_shm_init() != 0) {
        snprintf(err, err_len, "shm init failed");
        return -1;
    }

    pid_t pid = -1;
    if (mode == GYRO_HOOK_TARGET_SYSTEM) {
        pid = gyro_find_system_server();
    } else {
        pid = gyro_find_pid_by_package(pkg_or_null);
    }
    if (pid <= 0) {
        snprintf(err, err_len, "%s not found",
                 mode == GYRO_HOOK_TARGET_SYSTEM ? "system_server"
                                                 : (pkg_or_null ? pkg_or_null : "package"));
        return -1;
    }

    /*
     * 同一进程里已经有一份正常工作的 shim：直接复用。
     *
     * bionic 的 dlopen 按 soname 去重 —— App 更新后 so 路径变了但名字还是
     * libgyro_shim.so，再次 dlopen 只会拿回旧 handle，constructor 不会重跑，
     * 新 shim 永远不初始化，结果就是 hookErr=-5。
     * 旧实例本身是好的，只要把它的共享区地址接上、重新起同步线程就行。
     */
    if (g_shm->hookedPid == pid && g_shm->hookErr == GYRO_HOOK_OK) {
        uint64_t page = g_shm->selfDataPage;
        fprintf(stderr, "[gyro] reuse existing shim pid=%d page=0x%llx\n",
                (int)pid, (unsigned long long)page);
        gyro_sync_start(pid, page);
        return 0;
    }

    /* 先写 hookMode，shim 的构造函数会读它 */
    g_shm->hookMode = mode;
    g_shm->hookedPid = 0;
    g_shm->selfDataPage = 0;
    g_shm->hookErr = GYRO_HOOK_ESHM;

    uint64_t data_page = 0;
    int rc = gyro_inject_so_ex(pid, shim_path, &data_page, err, err_len);
    if (rc != 0) {
        g_shm->hookErr = GYRO_HOOK_EPERM;
        return -1;
    }

    /* 拿到目标进程里那页内存就开始同步脉冲 */
    gyro_sync_start(pid, data_page);

    /* 等 shim 完成 hook（最多 3 秒）。
     * shim 连不上共享区时不会写 hookedPid，超时后会落到 ESHM 上。 */
    for (int i = 0; i < 60; ++i) {
        usleep(50 * 1000);
        if (g_shm->hookedPid == pid) break;
    }

    if (g_shm->hookedPid != pid) {
        snprintf(err, err_len, "shim loaded but cannot reach shm (hookErr=%d)",
                 g_shm->hookErr);
        return -2;
    }
    if (g_shm->hookErr != GYRO_HOOK_OK) {
        snprintf(err, err_len, "shim loaded but hook failed: %d", g_shm->hookErr);
        return -2;
    }
    return 0;
}

void gyro_set_enable(int on) {
    if (g_shm) g_shm->enable = on ? 1 : 0;
}

int gyro_status(char* out, size_t out_len) {
    if (!g_shm) {
        snprintf(out, out_len, "shm=0");
        return 0;
    }
    snprintf(out, out_len,
             "shm=1 pid=%d err=%d enable=%d hit=%u drop=%u mode=%d "
             "calls=%u type=%u handle=%d patch=%d readSym=%llx readRc=%d geRc=%d",
             g_shm->hookedPid, g_shm->hookErr, g_shm->enable,
             g_shm->hitCount, g_shm->dropCount, g_shm->hookMode,
             g_shm->readCalls, g_shm->lastEventType,
             g_shm->lastSensorHandle, g_shm->patchStage,
             (unsigned long long)g_shm->readSymAddr,
             g_shm->readInstallRc, g_shm->getEventsInstallRc);
    return 1;
}
