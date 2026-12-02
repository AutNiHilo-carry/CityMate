# Phase 6F：独立可执行 JAR 的交易复测

[查看 2026-12-01 的 Outbox 双路投递对照与停机恢复](#outbox-双路投递性能与恢复)

标为「本地归档」的原始附件仅保留在维护者的归档中。可从项目同级的 CityMate-local-history/2026-11-30 按原相对路径查找。

2026-11-08。运行编号 `b383f4f8993b457e8723615136d34ac9`。本轮只新增打包/复测工具并扩展负载器参数，没有再改业务 Java、Lua 或持久化策略。

## 测的是什么

构建当前工作区的 Spring Boot 可执行 JAR，复制进专用镜像；应用容器实际命令为 `java -Xmx512m -jar /app/app.jar`。运行时 bind mount 数量为 0，不挂载源码、target/classes 或测试探针，没有 Maven 父进程或 SpringBootTest 应用 JVM。

基础镜像复用缓存的 Maven/Temurin 8 镜像以保持 Java 版本一致；虽然镜像内带构建工具，应用进程只运行 JAR。本轮不把它宣传为最小化生产镜像或多机部署。

核验内容：Java 8 类文件版本 52；9 个 Lua 文件与源码逐字节一致；迁移、Mapper 和配置资源存在；测试请求探针与 .env 未进入 JAR。JAR SHA-256 为 `0373c567a0261b53979e00746087b6f8a453c7d5a95048f24b30b95baacd2040`，镜像 ID、实际 JVM 版本与命令在 runtime.json 中留存。

## 正常交易结果

独立 Windows Python 负载进程直连发布到回环地址的 18087 端口；4 并发/20 请求预热不计入下表。每档 200 个不同用户请求、100 份免费秒杀库存，100 次有效受理、100 次库存不足，正式履约均为 100 单；系统错误、限流和重复订单为 0。

| 并发 | 全部 HTTP 响应/秒 | 全部响应 P95 ms | 全部响应 P99 ms | 最终订单 |
| --- | --- | --- | --- | --- |
| 8 | 73.50 | 126.18 | 129.47 | 100 |
| 16 | 139.69 | 135.60 | 141.24 | 100 |
| 32 | 264.60 | 137.79 | 147.67 | 100 |

合计 600 次测量请求、300 单；另有 20 单预热。全部对账检查通过：受理与落库订单 ID 集合相等，持久预约 SUCCESS 与 fulfillment Inbox 数量正确，数据库和 Redis 剩余库存均为 0，履约 Outbox 已完成，Stream pending 为 0。

**指标边界**：响应速率和 P99 包含库存不足响应，不是有效订单 TPS。每档只有一个有限批次，没有寻找容量极限。完成观察从准备发送请求到外部确认最终订单，包含文件交接、docker exec 查询和轮询，不能当成消费者稳态吞吐。

## 外部准备与对账

外部 Python 进程在隔离 MySQL 中创建合成券，并向隔离 Redis 写入测试登录状态；随后通过已有受保护的 `/ops/seckill/{id}/publish` HTTP 接口发布活动。它没有 Spring 容器，也不调用 Java 履约服务或逐条代替消费者。

真实处理路径仍是：HTTP 鉴权/限流 → Lua 资格和库存预占 → Redis Stream → 持久预约/Outbox → 真实 RocketMQ → Inbox/正式订单。Redis 的实际 CONFIG GET 已核对 AOF yes / appendfsync always。免费券只验证领取与履约，不是实际收款测试。

采集 17 个 Prometheus/Docker 资源观测点，采集错误 0 个。采样本身会增加负载；首次尝试曾把 redis-cli INFO 的文本当作 JSON，在测量负载开始前退出并清理，修复后添加两项解析回归检查，失败轮次不计入数据。

## 可以得出的结论

当前优化代码能够以独立可执行 JAR 正常启动并完成真实消息履约，资源打包和普通交易对账已验证。之前的源码挂载/测试 JVM 不是唯一能运行的方式。

本次只测优化后的 JAR，没有未优化 JAR 的同条件对照；因此不能把此前开发挂载环境的约 12 倍响应速率改善或 P99 降幅，直接推广为生产收益。本轮与以前运行还存在日期、探针和协调方式差异，不能按数字相减得出因果结论。

仍未完成最大容量、持续长压、多机、真实支付及真实进程故障验收。本轮未经过 Nginx；运行于本机 Docker，也不是线上生产环境。

## 复验与证据

```powershell
python scripts/test-packaged-profile.py
.\scripts\measure-packaged-transaction.ps1
```

脚本仅使用 citymate-jar-p6 专用项目与 18087 端口，拒绝已有同名环境和端口占用。应用镜像只复制已验证 JAR。默认结束后清理专用容器、卷和唯一运行标签的镜像，保留 target 内的构建产物与日志。不要向其填入业务数据库地址。

- [验证汇总](phase6-packaged-profile-verification.json)
- 交易样本与对账（本地归档：`docs/packaged-profiles/b383f4f8993b457e8723615136d34ac9/application.json`）
- 资源观测（本地归档：`docs/packaged-profiles/b383f4f8993b457e8723615136d34ac9/observations.json`）
- JAR 与资源核验（本地归档：`docs/packaged-profiles/b383f4f8993b457e8723615136d34ac9/artifact.json`）
- 实际运行方式（本地归档：`docs/packaged-profiles/b383f4f8993b457e8723615136d34ac9/runtime.json`）

该次复测的证据独立归档。后续的双路性能对照和真实进程恢复见下节。

## Outbox 双路投递性能与恢复

2026-12-01，在本地隔离 Docker 环境用可执行 JAR 验证免费秒杀。先测出单条投递的时间主要花在数据库续租和状态回写，再对比单路、双路，并验证两个停机窗口。

### 定位和实现

单路分段计时覆盖 2,920 条事件，含预热和后续订单事件。MySQL 续租平均 18.73 ms，RocketMQ 同步发送平均 6.53 ms，状态写回平均 17.81 ms。续租和写回合计占单条投递累计耗时约 85%。领取一批平均 30.39 ms，含空轮询。

配置 `hmdp.mq.relay-workers=2` 后，RocketMQ 路径最多双路并行。按 `aggregateId` 分路，同一订单在已领取批次内保持发送顺序，两路都结束后再领取下一批。发送前仍需续租，写回仍校验租约 owner 和任务状态，消费端通过任务状态和 Inbox 防止重复履约。默认配置为单路、批量 20、批间等待 1,000 ms。 [投递实现](../src/main/java/com/citymate/service/impl/OutboxRelayServiceImpl.java) · [应用配置](../src/main/resources/application.yaml)

### 同一 JAR 的性能对照

两组均以 12 请求/秒持续 120 秒，固定批量 40、批间等待 200 ms，各受理并落库 1,440 笔。两组均零超卖、零重复订单、零系统错误，最终全局 Outbox 清零，连接池采样均未观察到等待。

| 指标 | 单路 | 双路 |
| --- | ---: | ---: |
| HTTP 响应 P99 | 108.65 ms | 117.34 ms |
| 履约 P95 | 17.66 s | 1.01 s |
| 全局 Outbox 未完成事件峰值 | 397 条 | 27 条 |
| 停流后确认全局 Outbox 排空 | 25.84 s | 1.64 s |

履约 P95 从 Redis Stream 接纳计到 MySQL 履约事务内的 Outbox 完成时间。排空时间包含外部轮询开销。双路组的履约 P95 下降约 94%，四个连续 30 秒窗口的全局积压中位数约为 15、17、16、19 条。结果限于这次单机两分钟负载，长时稳定性、生产容量以及跨实例消息顺序仍待验证。

### 两个停机窗口

两次实验使用同一份双路 JAR，在测试库用 MySQL 锁控制时序，强制终止专用应用容器。测试租约为 30 秒，应用默认租约为 60 秒。

| 停机时机 | 恢复和对账结果 |
| --- | --- |
| 两路续租时，Broker 尚未接收 | 重启后，新租约在旧租约到期约 157 ms 后接管两条原事件。重复 HTTP 请求和重放 Redis Stream 后，仍只有 2 张原订单、2 条履约 Inbox 记录。 |
| RocketMQ 已确认，两路尚未写回 `SENT` | 测试消费者暂停至两条原事件重投完成。恢复消费后，识别 2 条重复消息并成功履约 2 次，最终仍只有 2 张原订单、2 条履约 Inbox 记录。 |

两次均核对订单 ID、事件 ID、MySQL 和 Redis 库存、Stream pending 与全局 Outbox。两笔库存各扣减一次，两套库存余额均为 0，全局 Outbox 均清零。157 ms 是单次实验中从旧租约到期到新租约领取的间隔。

### 复跑命令和证据

在仓库根目录运行，使用 Python 3 和已启动的 Docker Compose v2。第一条命令构建当前源码，后续三条按 SHA-256 校验并复用同一份 JAR。每条命令成功后再执行下一条。压测和故障脚本使用专用 Compose 项目与回环端口 18087、18088，正常结束后清理本次容器和数据卷。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-packaged-transaction.ps1 `
  -CapacityWindow -CapacityRate 12 -RelayBatchSize 40 -RelayDelayMs 200 -RelayWorkers 1

$jarSha256 = (Get-FileHash target/citymate-0.0.1-SNAPSHOT.jar -Algorithm SHA256).Hash
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-packaged-transaction.ps1 `
  -CapacityWindow -CapacityRate 12 -RelayBatchSize 40 -RelayDelayMs 200 -RelayWorkers 2 `
  -ExpectedJarSha256 $jarSha256

powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-process-recovery.ps1 `
  -ParallelRelay -ExpectedJarSha256 $jarSha256
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-process-recovery.ps1 `
  -ParallelRelayAckGap -ExpectedJarSha256 $jarSha256
```

原始文件保存在本机被 Git 忽略的 `target/verification/`。复跑会生成新运行编号。`application.json` 保存对账和故障前后快照，压测目录的 `observations.json` 保存监控采样。`artifact.json` 和 `runtime.json` 可核对 JAR 指纹与运行参数。

| 证据 | `target/verification/` 下的原运行目录 |
| --- | --- |
| 单路分段计时 | `packaged-profiles/983a0eb9dbf84f26b81f77e4c9af194f/` |
| 单路性能基线 | `packaged-profiles/bba9d163566844d4801fa47a9111dde7/` |
| 双路性能对照 | `packaged-profiles/c823acb6daf745bab126cdce3460855a/` |
| 续租时停机 | `process-recoveries/60e71af3e30b4f9295cf99b6c23b11d0/` |
| Broker 确认后停机 | `process-recoveries/92df7a3dfc4f4a63bd9805725d5e855f/` |

### 简历表述

> 将 RocketMQ Outbox 投递改为按订单分路的可配置双路投递。在本地 12 请求/秒持续 120 秒的同 JAR 对照中，履约 P95 从 17.66 秒降至 1.01 秒，全局积压峰值从 397 条降至 27 条。通过两次容器停机实验验证租约到期接管，以及重复消息下的订单与库存幂等。

### Broker 停机期间继续受理

2026-12-02，使用同一 JAR 和双路配置停止专用 RocketMQ Broker，应用进程继续运行。Broker 停止后，8 笔免费秒杀均返回原订单号并写入 Outbox。8 条事件分别记录了发送失败和退避时间，此时正式订单和履约 Inbox 均为 0，MySQL 仍有 8 份库存，Redis 已预占 8 份。

启动同一个 Broker 后，原事件自动重试，从发出启动命令到确认全局 Outbox 排空约 29.41 秒，含 Broker 启动、重试和外部对账轮询。应用 PID 始终相同，最终原订单与履约 Inbox 各 8 条，两套库存余额和全局积压均为 0。实验覆盖短停机后自动恢复，长时间故障耗尽重试的行为仍待单独验证。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-process-recovery.ps1 `
  -BrokerOutage -ExpectedJarSha256 $jarSha256
```

从上一节的构建步骤取得 `$jarSha256`，或省略 `-ExpectedJarSha256` 直接从当前源码构建。原始报告位于 `target/verification/process-recoveries/10d7324c420743d3ad49262ac847a891/application.json`。

### Redis 停机时拒绝秒杀

2026-12-02，在隔离环境先完成一笔订单并保留一份库存，再停止 Redis，随后由另一位用户发起秒杀。首轮 HTTP 等待 30 秒超时。配置 Lettuce 命令超时为 3 秒，并在会话读取或续期遇到 Redis 连接失败、查询超时时返回 HTTP 503。复跑中，停机请求约 3.05 秒收到 503，MySQL 仍保有一笔原订单和一份库存。

原 Redis 使用 AOF `always`，重启后库存、获券资格和订单映射与停机前一致。应用进程持续运行。已购用户重复提交返回原订单号，新用户重试完成最后一笔订单，重复重试仍返回同一订单号。最终订单和履约 Inbox 各 2 条，双库存及全局 Outbox 均清零。验证窗口是 Redis 已停止后发起的新请求。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-process-recovery.ps1 -RedisOutage
```

原始报告位于 `target/verification/process-recoveries/c3e174cba7684e9a91a3e69655cb536b/application.json`。

### MySQL 停机后恢复待履约订单

2026-12-02，先完成一笔免费秒杀订单并保留一份库存，再停止专用 MySQL。下一笔请求由 Redis 预占库存并返回订单号。原 Stream 消息进入待确认列表，处理失败后仍保留在该列表。复跑中，MySQL 从确认停止到发出启动命令约 30.45 秒。

启动原 MySQL 后，应用进程持续运行，待确认消息自动完成履约。约 5.39 秒后确认两张原订单、两条履约 Inbox 记录，MySQL 和 Redis 库存均为 0，Stream 待确认列表和全局 Outbox 均清空。这一步在发起任何 HTTP 重试前完成，随后重复提交均返回原订单号。5.39 秒包含 MySQL 启动、自动重试和外部对账轮询。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-process-recovery.ps1 -MysqlOutage
```

原始报告位于 `target/verification/process-recoveries/dda9e4490f704cd1862d20c843ece025/application.json`。

### Outbox 积压告警触发与恢复

2026-12-02，停止专用 RocketMQ Broker 后受理 220 笔免费秒杀。Prometheus 实际抓取应用的 Outbox 指标。仓库原有 `BusinessEventsBacklog` 规则在积压超过 200 条时进入 `pending`，持续 2 分钟后变为 `firing`，本地 Alertmanager 收到活动告警。 [告警规则](../dev/monitoring/alerts.yml)

启动原 Broker 后，220 笔原订单自动落库并产生 220 条履约 Inbox 记录，零重复订单，MySQL 与 Redis 库存和全局 Outbox 均清零。Prometheus 确认抓取正常且积压指标为 0，Alertmanager 中该活动告警解除。从发出 Broker 启动命令算起，约 116.28 秒确认业务对账，约 124.95 秒观察到告警解除。这两段时间包含重试、数据采集与外部轮询。测试使用本地接收器，覆盖 Prometheus 到 Alertmanager 的链路。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/measure-process-recovery.ps1 `
  -BrokerOutage -OutboxAlert
```

原始报告位于 `target/verification/process-recoveries/40f1582df304422d9b0a183bf6558972/application.json`。隔离 Prometheus 和 Alertmanager 通过回环端口 18089、18090 提供查询。
