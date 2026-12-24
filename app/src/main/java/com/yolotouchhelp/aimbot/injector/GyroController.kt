package com.yolotouchhelp.aimbot.injector

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * GyroController — 陀螺仪自瞄的 App 侧
 *
 * 关键设计：**独占一条 root daemon 连接**。
 *
 * 触摸链路（RootInjectorClient）那条连接上的命令是每帧都要发的
 * （isFingerInTriggerZone / isFingerInAdsZone）。而 GYRO_INJECT_* 一次要
 * 阻塞等 shim 安装完成（百毫秒到秒级）。如果两条链路共用一条连接和同一个
 * cmdLock，注入期间推理循环每帧都会被锁住，表现就是「每秒识别次数骤降、
 * 拖框严重」。
 *
 * 所以这里自己起一个 su 进程 + 自己的 daemon 实例，完全和触摸链路隔离。
 */
class GyroController {

    companion object {
        private const val TAG = "GyroController"

        const val SHM_PATH = "/data/local/tmp/.gyro_aim.bin"
        private const val SHM_SIZE = 4096L

        // 与 cpp/src/gyro/gyro_shared.h 的 GyroShm 严格对应
        const val OFF_MAGIC = 0
        const val OFF_VERSION = 4
        const val OFF_ENABLE = 8
        const val OFF_HOOK_MODE = 12
        const val OFF_HOOKED_PID = 16
        const val OFF_HOOK_ERR = 20
        const val OFF_GYRO_HANDLE = 24
        const val OFF_PULSE_YAW = 28
        const val OFF_PULSE_PITCH = 32
        const val OFF_PULSE_ROLL = 36
        const val OFF_SEQ = 40
        const val OFF_MAX_DEG_PER_SEC = 44
        const val OFF_DEADBAND = 48
        const val OFF_DEG_PER_PX = 52
        const val OFF_RAW_SCALE = 56
        const val OFF_HIT = 60
        const val OFF_DROP = 64
        const val OFF_READ_CALLS = 76
        const val OFF_LAST_EVENT_TYPE = 80
        const val OFF_PATCH_STAGE = 88
        const val OFF_YAW_AXIS = 120
        const val OFF_PITCH_AXIS = 124

        /** 传感器数据下标：0=x 1=y 2=z */
        const val AXIS_X = 0
        const val AXIS_Y = 1
        const val AXIS_Z = 2

        const val MODE_PROC = 0
        const val MODE_SYSTEM = 1

        const val HOOK_OK = 0

        private const val MAGIC = 0x47594F31.toInt()
    }

    // ------------------------------------------------------------------
    // 独占的 root shell
    // ------------------------------------------------------------------
    private var process: Process? = null
    private var stdin: OutputStream? = null
    private var reader: BufferedReader? = null
    private val ioLock = Object()

    @Volatile
    private var shellReady = false

    private fun connectShell(daemonPath: String): Boolean {
        if (shellReady) return true
        try {
            val pb = ProcessBuilder("su")
            pb.redirectErrorStream(false)
            val p = pb.start()
            process = p
            stdin = p.outputStream
            reader = BufferedReader(InputStreamReader(p.inputStream))

            stdin!!.write("exec $daemonPath\n".toByteArray())
            stdin!!.flush()

            /* daemon 的诊断信息走 stderr，转到 logcat 才能在真机上排障 */
            Thread({
                try {
                    BufferedReader(InputStreamReader(p.errorStream)).use { er ->
                        while (true) {
                            val line = er.readLine() ?: break
                            Log.d(TAG, "daemon> $line")
                        }
                    }
                } catch (_: Exception) {
                }
            }, "gyro-stderr").start()

            // daemon 第一行固定是 READY
            val line = reader!!.readLine()
            if (line != "READY") {
                Log.e(TAG, "daemon 首行不是 READY: $line")
                closeShell()
                return false
            }
            shellReady = true
            Log.d(TAG, "独立的 gyro daemon 已连接")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "连接 root 失败: ${e.message}")
            closeShell()
            return false
        }
    }

    private fun exec(cmd: String): String? {
        if (!shellReady) return null
        synchronized(ioLock) {
            return try {
                stdin!!.write("$cmd\n".toByteArray())
                stdin!!.flush()
                reader!!.readLine()
            } catch (e: Exception) {
                Log.e(TAG, "exec 失败($cmd): ${e.message}")
                shellReady = false
                null
            }
        }
    }

    private fun closeShell() {
        try { stdin?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { process?.destroy() } catch (_: Exception) {}
        stdin = null
        reader = null
        process = null
        shellReady = false
    }

    // ------------------------------------------------------------------
    // 共享区
    // ------------------------------------------------------------------
    @Volatile
    private var mapped: MappedByteBuffer? = null

    @Volatile
    var injected = false
        private set

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    var hookMode: Int = MODE_PROC
        private set
    @Volatile
    var targetPackage: String = ""
        private set

    private val writeLock = Any()

    /**
     * 建立共享区并注入。**必须在后台线程调用**：里面会阻塞等 shim 安装。
     *
     * @param daemonPath APK nativeLibraryDir 下的 libroot_daemon.so
     * @param shimPath   APK nativeLibraryDir 下的 libgyro_shim.so
     * @param mode       0 = 目标游戏进程（实际可行），1 = system_server
     * @param pkg        mode=0 时必填
     */
    fun init(daemonPath: String, shimPath: String, mode: Int, pkg: String): Boolean {
        hookMode = mode
        targetPackage = pkg

        if (!connectShell(daemonPath)) {
            lastError = "root 不可用"
            return false
        }

        val initResp = exec("GYRO_INIT")
        if (initResp?.startsWith("OK") != true) {
            lastError = "GYRO_INIT 失败: $initResp"
            Log.e(TAG, lastError)
            return false
        }

        val sep = exec("GYRO_SEPOLICY")
        Log.d(TAG, "sepolicy: $sep")

        val injectCmd = if (mode == MODE_SYSTEM) {
            "GYRO_INJECT_SYSTEM $shimPath"
        } else {
            if (pkg.isBlank()) {
                lastError = "未指定目标包名"
                return false
            }
            "GYRO_INJECT_PROC $pkg $shimPath"
        }
        val resp = exec(injectCmd)
        Log.d(TAG, "inject: $resp")

        // 注入失败也要把共享区挂上，才能读回 hookErr 给用户看
        mapped = mapShm()

        if (resp?.startsWith("OK") != true) {
            lastError = resp?.removePrefix("ERR:") ?: "注入无响应"
            return false
        }
        if (mapped == null) {
            lastError = "共享区 mmap 失败（SELinux 或权限）"
            Log.e(TAG, lastError)
            return false
        }
        if (mapped!!.getInt(OFF_MAGIC) != MAGIC) {
            lastError = "共享区 magic 不匹配"
            mapped = null
            return false
        }

        injectCommandLine(this.maxDegPerSec, this.deadbandDeg, this.degPerPx, this.gain)
        setEnabled(false)
        injected = true
        lastError = ""
        Log.d(TAG, "gyro ready, mode=$mode target=$pkg")
        return true
    }

    private fun mapShm(): MappedByteBuffer? {
        return try {
            RandomAccessFile(SHM_PATH, "rw").use { raf ->
                val ch = raf.channel
                val buf = ch.map(FileChannel.MapMode.READ_WRITE, 0, SHM_SIZE) ?: return null
                buf.order(ByteOrder.nativeOrder())
                buf
            }
        } catch (e: Exception) {
            Log.e(TAG, "mapShm: ${e.message}")
            null
        }
    }

    // ------------------------------------------------------------------
    // 参数
    // ------------------------------------------------------------------
    @Volatile var maxDegPerSec = 1800f
    @Volatile var deadbandDeg = 0.05f
    @Volatile var degPerPx = 0.06f
    @Volatile var gain = 1.0f

    /**
     * 设置注入轴。
     *
     * Android 传感器是设备固定坐标系（以竖屏为基准）：
     *   竖屏：yaw = Z(2)，pitch = X(0)
     *   横屏：设备转了 90°，yaw = X(0)，pitch = Y(1)
     * 横屏游戏往 Z 注入等于推错轴，准心会持续往错误方向偏。
     */
    fun setAxes(yawAxis: Int, pitchAxis: Int) {
        val b = mapped ?: return
        synchronized(writeLock) {
            b.putInt(OFF_YAW_AXIS, yawAxis)
            b.putInt(OFF_PITCH_AXIS, pitchAxis)
            /* 推进 seq，daemon 的同步线程才会把这几个字段搬到目标进程 */
            b.putInt(OFF_SEQ, b.getInt(OFF_SEQ) + 1)
        }
    }

    fun injectCommandLine(maxDegPerSec: Float, deadbandDeg: Float, degPerPx: Float, rawScale: Float) {
        val b = mapped ?: return
        synchronized(writeLock) {
            b.putFloat(OFF_MAX_DEG_PER_SEC, maxDegPerSec)
            b.putFloat(OFF_DEADBAND, deadbandDeg)
            b.putFloat(OFF_DEG_PER_PX, degPerPx)
            b.putFloat(OFF_RAW_SCALE, rawScale)
            b.putInt(OFF_SEQ, b.getInt(OFF_SEQ) + 1)
        }
    }

    fun setEnabled(on: Boolean) {
        val b = mapped ?: return
        b.putInt(OFF_ENABLE, if (on) 1 else 0)
        if (!on) clearPulse()
    }

    // ------------------------------------------------------------------
    // 数据面
    // ------------------------------------------------------------------

    /*
     * pulseBits 存的是 float 的位模式：读端要用 __atomic_exchange_n 取走并清零，
     * 那个内建只支持整型。偏移不变，等价于 putFloat。
     */
    private fun readPulseBits(b: MappedByteBuffer, off: Int): Float =
        Float.fromBits(b.getInt(off))

    private fun writePulseBits(b: MappedByteBuffer, off: Int, v: Float) =
        b.putInt(off, v.toRawBits())

    /**
     * 累积本帧的角度预算。用累加而不是覆盖：帧率抖动时多个推理帧会挤在同一段
     * 传感器事件里，覆盖会丢脉冲。
     */
    fun pulse(yawDeg: Float, pitchDeg: Float) {
        val b = mapped ?: return
        if (b.getInt(OFF_ENABLE) == 0) return
        if (!yawDeg.isFinite() || !pitchDeg.isFinite()) return
        synchronized(writeLock) {
            writePulseBits(b, OFF_PULSE_YAW, readPulseBits(b, OFF_PULSE_YAW) + yawDeg)
            writePulseBits(b, OFF_PULSE_PITCH, readPulseBits(b, OFF_PULSE_PITCH) + pitchDeg)
            b.putInt(OFF_SEQ, b.getInt(OFF_SEQ) + 1)
        }
    }

    fun clearPulse() {
        val b = mapped ?: return
        synchronized(writeLock) {
            b.putInt(OFF_PULSE_YAW, 0)
            b.putInt(OFF_PULSE_PITCH, 0)
            b.putInt(OFF_PULSE_ROLL, 0)
        }
    }

    /**
     * 读回 shim 的统计，用于面板显示与排障。
     *
     * calls = hook 入口被调用次数，type = 最近一个事件类型（4 = 陀螺仪）。
     * 这两个能把排障时最容易混的两种情况分开：
     *   calls 一直是 0        → hook 没生效，或该进程根本不读传感器
     *   calls 涨但 type != 4  → 在读传感器，但不是陀螺仪（游戏没开陀螺仪）
     */
    fun stats(): String {
        val b = mapped ?: return "未初始化"
        return "hookErr=${b.getInt(OFF_HOOK_ERR)} calls=${b.getInt(OFF_READ_CALLS)} " +
            "type=${b.getInt(OFF_LAST_EVENT_TYPE)} hit=${b.getInt(OFF_HIT)} " +
            "drop=${b.getInt(OFF_DROP)}"
    }

    fun hookError(): Int = mapped?.getInt(OFF_HOOK_ERR) ?: -99

    fun hitCount(): Int = mapped?.getInt(OFF_HIT) ?: 0

    // ------------------------------------------------------------------
    // 释放
    // ------------------------------------------------------------------
    fun release() {
        try {
            setEnabled(false)
            clearPulse()
        } catch (_: Exception) {
        }
        mapped = null
        injected = false
        closeShell()
    }
}
