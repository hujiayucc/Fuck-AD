# AutoSkip Root 保活

从 [main.sh](main.sh) 的 `watchdog_tick` 开始读。每轮清空实时状态，由
[policy.sh](policy.sh) 选出一个动作。需要恢复时进入 [recovery.sh](recovery.sh)，
其他情况直接由 [report.sh](report.sh) 上报。只有外层循环负责轮询休眠。

| 要修改的行为 | 对应文件 |
| --- | --- |
| 启停命令、系统就绪、PID | `main.sh`、`process.sh` |
| 服务连接、绑定、心跳快照 | `health.sh` |
| 启动宽限、退避、每小时次数和持久化 | `policy.sh`、`budget.sh` |
| 恢复顺序、客户端和守护进程的共享锁 | `recovery.sh`、`lease.sh` |
| 无障碍列表读写、条件回滚、恢复验证 | `settings.sh`、`transaction.sh`、`verify.sh` |
| 状态字段、日志、JSON 文件 | `status.sh`、`report.sh`、`files.sh` |
| 路径、阈值、时间换算 | `config.sh`、`time.sh` |

各模块共享同一个 Shell 进程。`observed_*` 表示最近一次采样，`STATUS_*` 对应客户端读取的状态。
单轮检查保留上次恢复快照，直到下一次尝试开始。恢复时在拿锁前、拿锁后和写入前复查健康状态。
拿到锁后统一由 `attempt_recovery` 释放，再记录实际执行的恢复次数。取消、锁忙和自行恢复均不计次。

## 授权与用户偏好

配置中的 `requested` 保存保活意愿。状态版本 5 的脚本只在 `runAuthorized` 为真且时间检查通过时执行恢复。旧脚本读取的 `enabled` 恒为假，升级脚本前不会继续按旧策略恢复。配置中不保存令牌、账号或设备标识。

`authorizedAt` 与 `authorizedUntil` 为设备本地 Unix 秒数，`elapsedUntil` 为开机以来的秒数。检查使用左闭右开的时间区间。缺失字段、设备时间早于写入时间、达到任一截止时间都会暂停恢复。获得设置锁后再次校验，退出时释放锁。重新授权会按保留的偏好更新这份配置。

## 构建与测试

在项目根目录执行 `./gradlew :app:generateWatchdog` 即可生成脚本。
`app/build.gradle.kts` 的 `GenerateWatchdogTask` 按清单合并模块，新增文件时同步更新清单，
并保持 `main.sh` 在最后。APK 仍通过 `R.raw.autoskip_watchdog` 安装一个完整脚本。

```sh
./gradlew :app:testDebugUnitTest \
    --tests '*AutoSkipDaemonPolicyTest' --tests '*AutoSkipWatchdogTest'
```

测试对完整生成物做语法检查。行为测试只移除末行的入口调用，在临时目录加载
`app/src/test/resources/watchdog/` 下的模拟命令和测试场景。
