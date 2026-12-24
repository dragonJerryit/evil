/*
 * gyro_injector.h — root 注入器对外接口
 */
#ifndef GYRO_INJECTOR_H
#define GYRO_INJECTOR_H

#include <sys/types.h>
#include <cstddef>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 把 so_path 注入到 pid 进程。
 * 成功返回 0；失败返回负数并把原因写进 err。
 */
int gyro_inject_so(pid_t pid, const char* so_path, char* err, size_t err_len);

/*
 * 同上，另外回传注入器在目标进程里 mmap 的共享区页地址（0 = 没拿到）。
 * daemon 拿到地址后起同步线程，把 App 写的脉冲直接 pwrite 进这页内存，
 * 从而绕开加固库对 openat 的拦截。
 */
int gyro_inject_so_ex(pid_t pid, const char* so_path, uint64_t* out_data_page,
                      char* err, size_t err_len);

/* 找 system_server 的 pid，找不到返回 -1 */
pid_t gyro_find_system_server(void);

/* 按包名找主进程 pid，找不到返回 -1 */
pid_t gyro_find_pid_by_package(const char* pkg);

#ifdef __cplusplus
}
#endif

#endif /* GYRO_INJECTOR_H */
