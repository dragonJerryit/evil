/*
 * gyro_shared.h — 陀螺仪自瞄共享内存契约
 *
 * 写端：本 App（通过 root daemon 创建 / 授权）+ root_daemon
 * 读端：被注入到目标进程里的 libgyro_shim.so
 *
 * 设计要点：
 *   1. 共享区只有一页，用 mmap(MAP_SHARED) 映射，写端与读端零 IPC。
 *   2. 传输的是「角度预算」（单位：度），不是角速度。读端按传感器事件的
 *      dt 把预算摊分成这一拍的角速度，因此总转角与事件率、帧率无关。
 *   3. 写端用 fetch_add 累积，读端用 exchange 归零 —— 帧率抖动时不会丢脉冲。
 */
#ifndef GYRO_SHARED_H
#define GYRO_SHARED_H

#include <cstddef>
#include <cstdint>

/* 共享区文件。root 创建后 chmod 0666，SELinux 需放行（见 gyro_prepare）。 */
#define GYRO_SHM_PATH   "/data/local/tmp/.gyro_aim.bin"
#define GYRO_SHM_SIZE   4096
#define GYRO_SHM_MAGIC  0x47594F31u /* "GYO1" */
#define GYRO_SHM_VERSION 2u

/* 注入的 shim 落地路径（daemon 从 APK 的 nativeLibraryDir 复制过来） */
#define GYRO_SHIM_PATH  "/data/local/tmp/libgyro_shim.so"

/* 传感器类型（与 hardware/sensors.h 保持一致，避免 shim 里再 include 私有头） */
#define GYRO_TYPE_GYROSCOPE               4
#define GYRO_TYPE_GYROSCOPE_UNCALIBRATED  16

enum {
    GYRO_AXIS_YAW = 0,   /* 对应 sensors_event_t.gyro.z（绕 Z 轴，水平转头） */
    GYRO_AXIS_PITCH = 1, /* 对应 sensors_event_t.gyro.x（绕 X 轴，抬头低头） */
    GYRO_AXIS_ROLL = 2,  /* 对应 sensors_event_t.gyro.y（绕 Y 轴） */
    GYRO_AXIS_COUNT = 3,
};

/* 陀螺仪三轴在 sensors_event_t.data[] 里的下标 */
#define GYRO_DATA_IDX_YAW   2u /* .gyro.z */
#define GYRO_DATA_IDX_PITCH 0u /* .gyro.x */
#define GYRO_DATA_IDX_ROLL  1u /* .gyro.y */

/* 注入模式 */
enum {
    GYRO_HOOK_TARGET_PROC = 0, /* 注入到目标游戏进程，hook libandroid.so */
    GYRO_HOOK_TARGET_SYSTEM = 1, /* 注入到 system_server，hook libsensorservice.so */
};

/* hook 结果 */
enum {
    GYRO_HOOK_OK = 0,
    GYRO_HOOK_ENOENT = -1,   /* 目标 so 未加载 */
    GYRO_HOOK_ESYM = -2,     /* 找不到符号 */
    GYRO_HOOK_EPATCH = -3,   /* 函数头不可打补丁 */
    GYRO_HOOK_EPERM = -4,    /* mprotect/dlsym 失败 */
    GYRO_HOOK_ESHM = -5,     /* shim 连不上共享区（几乎都是 SELinux 没放行） */
};

struct GyroShm {
    /* ---- 头部 ---- */
    uint32_t magic;
    uint32_t version;

    /* ---- 控制面 ---- */
    int32_t enable;        /* 1 = 注入生效 */
    int32_t hookMode;      /* GYRO_HOOK_TARGET_* */
    int32_t hookedPid;     /* 被注入进程 pid，0 = 未注入 */
    int32_t hookErr;       /* 最近一次 hook 的 GYRO_HOOK_* 结果 */
    int32_t gyroHandle;    /* 只处理该 sensor handle，-1 = 全部陀螺仪 */

    /* ---- 数据面：角度预算，单位「度」 ---- */
    /*
     * 用 uint32 存 float 的位模式，而不是 float 数组：
     * __atomic_exchange_n 只接受整型/指针，float 会编译失败。
     * 两端都用「位模式 ↔ float」转换，偏移不变，也没有 ABI 差异。
     */
    uint32_t pulseBits[GYRO_AXIS_COUNT];
    uint32_t pulseSeq;     /* 写端每次累加后自增，仅供调试统计 */

    /* ---- 标定 / 限幅 ---- */
    float maxDegPerSec;    /* 单轴角速度上限，防游戏 clamp 抖动 */
    float deadbandDeg;     /* 小于该角度直接丢弃 */
    float degPerPx;        /* 像素→角度标定系数（App 侧使用，shim 不读） */
    float rawScale;        /* 全局增益，App 侧使用 */

    /* ---- 统计（shim 写） ---- */
    uint32_t hitCount;       /* 命中「陀螺仪事件且实际注入角度」的次数 */
    uint32_t dropCount;      /* 因限幅/死区被丢弃的脉冲数 */
    float lastDtMs;          /* 最近一次事件 dt */
    float lastAppliedDeg;    /* 最近一次实际注入的角度 */

    /* ---- 诊断（shim 写） ---- */
    /*
     * readCalls / lastEventType 用来区分排障时最容易混淆的两种情况：
     *   readCalls == 0            → hook 点根本没被调用（hook 没生效 或 该进程不读传感器）
     *   readCalls > 0, hit == 0   → 调用了，但没有陀螺仪事件（游戏没开陀螺仪）
     */
    uint32_t readCalls;      /* hook 入口被调用次数（不分事件类型） */
    uint32_t lastEventType;  /* 最近一批事件里第一个的 type */
    int32_t  lastSensorHandle;
    int32_t  patchStage;     /* try_install 走到哪一步：0未开始 1已hook 2已存在 3打补丁失败 */

    /* ---- 符号解析诊断 ---- */
    uint64_t readSymAddr;      /* dlsym 拿到的 SensorEventQueue::read，0 = 没找到 */
    int32_t  readInstallRc;    /* read 的 try_install 返回码 */
    int32_t  getEventsInstallRc; /* ASensorEventQueue_getEvents 的返回码 */

    /*
     * shim 实际使用的共享区地址（由 shim 自己写入）。
     *
     * 用途：bionic 的 dlopen 按 soname 去重，同一进程里再注入一次
     * 「同名但路径不同」的 shim 只会返回旧 handle，constructor 不会重跑。
     * 这时 daemon 只能复用已有实例，但仍然要知道它在哪一页内存上，
     * 才能把脉冲同步过去。所以让 shim 把这个地址报回来。
     */
    uint64_t selfDataPage;

    /*
     * 注入轴映射（0=x, 1=y, 2=z）。
     *
     * Android 传感器坐标是「设备固定坐标系」，以竖屏为基准：
     *   竖屏：绕 Z 轴 = 水平转头，绕 X 轴 = 抬头低头
     *   横屏：设备整体转了 90°，垂直轴变成 X 轴，水平转头就不再是 Z
     * 横屏游戏里往 Z 注入等于推了一个不相关的轴，准心会被持续往错方向带。
     */
    int32_t yawAxisIdx;
    int32_t pitchAxisIdx;

    /* ---- 保留 ---- */
    uint8_t reserved[GYRO_SHM_SIZE - 160];
};

static_assert(sizeof(GyroShm) <= GYRO_SHM_SIZE, "GyroShm 超出共享页大小");

#endif /* GYRO_SHARED_H */
