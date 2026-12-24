/*
 * gyro_daemon.h — root 侧陀螺仪自瞄管理接口
 */
#ifndef GYRO_DAEMON_H
#define GYRO_DAEMON_H

#include <cstddef>
#include "gyro_shared.h"

#ifdef __cplusplus
extern "C" {
#endif

int gyro_shm_init(void);
GyroShm* gyro_shm(void);

int gyro_prepare_sepolicy(void);
int gyro_restore_sepolicy(void);

int gyro_inject(int mode, const char* pkg_or_null, const char* shim_path,
                char* err, size_t err_len);
void gyro_set_enable(int on);
int gyro_status(char* out, size_t out_len);

/* daemon 退出前调用：停掉目标进程内存同步线程 */
void gyro_shutdown(void);

#ifdef __cplusplus
}
#endif

#endif /* GYRO_DAEMON_H */
