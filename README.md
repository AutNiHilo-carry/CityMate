# CityMate｜本地生活智能服务平台

基于 Spring Boot 的本地生活平台，包含店铺搜索、探店笔记、点赞关注、签到、普通领券、异步秒杀和个人订单。在课程业务基础上，增加多层缓存、Canal 数据变更同步、RocketMQ 可靠业务消息、Kafka 行为分析、订单超时关闭及网页体验验证。

项目面向 Java 后端学习与面试实践：既能从页面完成业务操作，也能沿 Controller → Service → Mapper 阅读实现，结合隔离测试理解并发、幂等、事务和故障恢复。

[本地启动](#快速启动) · [轻量部署](deploy/README.md) · [演示与证据导航](docs/DEMO_AND_EVIDENCE.md) · [课程来源与贡献](CONTRIBUTIONS.md)

仓库尚未声明统一开源许可。课程底座、种子 SQL 和关联素材的再分发授权仍待确认，第三方组件的许可按各自文件记录。[许可与资源分发范围](CONTRIBUTIONS.md#第三方来源与授权)

最终验收版本 `2ec707d` 通过 GitHub Actions 基础 CI 和三组隔离集成测试。主回归 317 项、Canal/Outbox 32 项、RocketMQ/Kafka 等中间件 14 项均通过，套件间有重复用例。[远端运行与产物](https://github.com/AutNiHilo-carry/CityMate/actions/runs/48482508896) · [隔离回归](#隔离回归) · [阶段记录](docs/PROJECT_STATUS.md)

**详细教程：[项目 Wiki](wiki/README.md)**。包含 13 章和接口附录，按业务问题、方案推导、源码讲解、操作验证与常见问题展开。

## 业务功能

| 模块 | 当前功能 |
| --- | --- |
| 用户与登录 | 手机验证码登录、令牌刷新、注销、本人资料、登录限流 |
| 店铺与搜索 | 分类、商圈、关键词、价格、评分、优惠券筛选、附近商家与分页排序 |
| 探店社区 | 发布笔记、图片上传、点赞状态、关注关系、共同关注与关注动态 |
| 签到 | 按月 Bitmap 签到、当前月截至今天的连续签到天数 |
| 优惠券与订单 | 普通领券、一人一单、订单快照、本人订单、未付款普通订单取消 |
| 秒杀 | 活动发布、Lua 预占、异步履约、付费订单超时回库、请求状态与持久补偿 |
| 行为分析 | 浏览、订单及模拟付款事件，5/60 分钟商家热榜 |
| 体验与运维 | 缓存路径、Kafka 持久回执、本人订单任务进度、管理员复核与监控 |

配套桌面页面位于 [frontend](frontend)，调用本项目 Java 接口。仓库自带分类图标和占位图，课程种子图片缺失时会显示占位图。

## 核心技术亮点

| 亮点 | 解决的问题 | 当前实现 | 详细讲解 |
| --- | --- | --- | --- |
| 五层查询链路 | 热点重复查询与集中回源 | 请求内缓存 → Caffeine → Memcache → Redis → MySQL；空值缓存、同键加载合并、互斥重建 | [缓存](wiki/05-五层缓存与一致性.md) |
| 缓存一致性 | 更新后旧加载重新回填 | 版本与锁 owner 校验、源到期时间、事务 Outbox 失效、Canal 补充直接数据库变更 | [缓存](wiki/05-五层缓存与一致性.md)、[CDC](wiki/06-Canal与数据库变更同步.md) |
| 普通券幂等 | 双击重复建单与历史价格变化 | 用户锁、稳定数据库槽位、事务、订单金额与规则快照 | [订单](wiki/07-优惠券与订单生命周期.md) |
| 异步秒杀 | 超卖、重复资格与服务中断 | Lua 入口预占、Stream pending 接管、持久预约、Outbox 交接、条件扣库存 | [秒杀](wiki/08-秒杀Lua与RedisStream.md) |
| 精确补偿与复核 | 旧失败释放新订单资格 | 核对 userId/voucherId/orderId、FAILED 与补偿 Outbox 同事务、幂等重放、REVIEW 与只读对账 | [秒杀恢复](wiki/08-秒杀Lua与RedisStream.md) |
| RocketMQ 可靠消息 | 提交后任务丢失、重复投递与工作者竞争 | 业务与 Outbox 同事务、租约认领、owner 条件写回、退避重投、Inbox 消费去重 | [可靠消息](wiki/09-RocketMQ可靠消息.md)、[双路投递压测与恢复](docs/PHASE6_PACKAGED_JAR_PROFILE.md#outbox-双路投递性能与恢复) |
| 延迟关单 | 未付款订单长期占用业务状态 | 普通/秒杀付费订单截止时间、条件关单、DB 回库与释放 Outbox、Redis 幂等归还、定期扫描兜底 | [订单](wiki/07-优惠券与订单生命周期.md)、[消息](wiki/09-RocketMQ可靠消息.md) |
| Kafka 分析 | 统计阻塞请求、重放重复累计 | 有界浏览采集、订单分析 Outbox、eventId 去重、事务聚合、提交数据库后确认 offset | [行为分析](wiki/10-Kafka行为分析与热榜.md) |
| 社区可靠性 | 重试切换点赞、Feed 分页遗漏、图片删除竞争 | 明确点赞状态、持久关系、分批 Feed 续传、时间游标与 offset、图片归属和引用锁 | [社区](wiki/11-社区搜索与页面验证.md) |

MySQL 保存大部分持久业务事实，缓存保存查询副本，Outbox 保存可恢复任务。Redis 还承担登录、验证码、签到和秒杀入口预占，这些内容并非全部能从 MySQL 重建。

## 技术栈与架构

| 分类 | 组件 |
| --- | --- |
| Java 后端 | Java 8、Spring Boot 2.3.12、MyBatis-Plus 3.4.3 |
| 数据与迁移 | MySQL 8、Flyway |
| 缓存与协调 | Redis 7、Redisson 3.13.6、Caffeine 2.9.3、Memcached 1.6 |
| 数据变更同步 | Canal 1.1.8 |
| 消息与分析 | RocketMQ 5.3.2、Kafka 3.9.1 |
| 监控与部署 | Actuator、Micrometer、Prometheus、Alertmanager、Docker Compose、Nginx |
| 配套页面 | Vue 2、Element UI 图标与本地静态资源；桌面浏览器布局 |

```mermaid
flowchart LR
    Browser[桌面页面] --> Nginx[Nginx :8080]
    Nginx -->|/api| Java[Spring Boot :8081]
    Java -->|Mapper| DB[MySQL 业务事实与 Outbox]
    Java --> Cache[请求内 / Caffeine / Memcache / Redis]
    DB -->|binlog| Canal[Canal]
    Canal -->|失效| Cache
    DB --> Relay[Outbox Relay]
    Relay --> MQ[RocketMQ]
    MQ --> Worker[履约 / Feed / 关单 / 投影]
    Worker --> DB
    Java --> Kafka[Kafka 行为事件]
    Kafka --> Analysis[去重与分钟聚合]
    Analysis --> DB
```

秒杀入口在 Redis 内预占并写入 Stream，随后交接数据库预约与可靠任务。浏览采集允许有界丢弃，订单分析通过持久任务继续投递；不同数据使用不同可靠性策略，具体边界见对应 Wiki 章节。

## 快速启动

准备已启动的 Docker 与 Compose v2，并能下载项目镜像和 Maven 依赖。以下命令均在 **`citymate` 项目根目录（包含 `pom.xml`）** 执行。

Windows 本地已有构建包时，推荐使用统一启动入口：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\start-citymate.ps1
```

脚本检查 Docker、启动完整依赖，并等待网页代理的健康检查和分类查询都通过后显示访问地址；不会删除数据卷。未构建 JAR 时加 `-FromSource`，由 Java 容器使用 Maven 从源码启动。修改 Java 代码后须重新构建 JAR，或使用 `-FromSource`；仅修改前端可刷新页面。存在项目根目录 `.env` 时，脚本使用其中的 AI 配置，并在完成后恢复终端原有环境变量。

开发 Compose 默认将上传写入 `dev/uploads/`，Nginx 从同一目录读取。升级已有环境前，在根目录 `.env` 设置 `HMDP_UPLOADS_DIR` 指向原图片目录的绝对路径，继续使用原上传数据。全新克隆直接使用默认配置。

```bash
docker compose -p citymate -f dev/docker-compose.yml up -d
docker compose -p citymate -f dev/docker-compose.yml ps -a
docker compose -p citymate -f dev/docker-compose.yml logs -f java
```

完整环境启动 MySQL、Redis、Memcache、Canal、RocketMQ、Kafka、Java 和 Nginx；首次初始化导入演示数据、创建消息 Topic，并由 Java 执行 Flyway 增量迁移。首次启动需要等待镜像、依赖下载与 Java 初始化；`mq-init`、`kafka-init` 等任务正常完成后退出是预期行为。

| 入口 | 默认地址 |
| --- | --- |
| 桌面首页 | [http://127.0.0.1:8080/](http://127.0.0.1:8080/) |
| 体验验证页 | [http://127.0.0.1:8080/experience.html](http://127.0.0.1:8080/experience.html) |
| Java API | `http://127.0.0.1:8081` |
| 基础健康检查 | [http://127.0.0.1:8081/actuator/health](http://127.0.0.1:8081/actuator/health) |

确认直接 Java 和网页代理都能查询：

```bash
curl -i 'http://127.0.0.1:8081/shop-type/list'
curl -i 'http://127.0.0.1:8080/api/shop-type/list'
```

浏览器经 Nginx 请求时加 `/api`，直接请求 Java 时不加。数据卷保留数据库和消息数据，日常停止使用：

```bash
docker compose -p citymate -f dev/docker-compose.yml down
```

业务环境不使用 `down -v` 清理。已有数据库升级、独立 IDE 启动、上传路径和依赖地址配置见 [环境搭建](wiki/02-环境搭建与启动.md)。只执行 `mvn spring-boot:run` 不会自动启动网页或消息服务。

## 登录、配置与页面体验

### 登录和常用配置

本地开发 Compose 启用演示验证码，可从 Java 调试日志查看并完成登录。轻量部署默认关闭验证码登录。业务请求使用原始 token 作为 `authorization` 请求头，浏览器保存于 `sessionStorage.token`。

| Compose 变量 | 默认值 | 用途 |
| --- | --- | --- |
| `HMDP_WEB_PORT` | 8080 | 网页宿主机端口 |
| `HMDP_API_PORT` | 8081 | Java 宿主机端口 |
| `HMDP_EXPERIENCE_ENABLED` | true | 体验观察接口 |
| `HMDP_ADMIN_IDS` | 空 | 管理员用户 ID 白名单，多个 ID 用逗号分隔 |
| `HMDP_PAYMENT_MOCK_ENABLED` | false | 本地模拟付款 |
| `HMDP_MONITOR_TOKEN` | 开发演示值 | 专用指标抓取凭证 |

管理员 ID 从正常登录后的 `GET /user/me` 获取。配置可以保存在项目根目录自己的 `.env` 中；修改环境后用 `up -d` 重新创建相应服务，`restart` 不刷新环境变量。

单独启动 Java 时，体验、Canal、Memcache、RocketMQ 和分析功能默认关闭；完整 Compose 会启用这些扩展。变量映射与独立运行配置以 [配置附录](wiki/附录-接口配置与数据字典.md) 为准，不能假设宿主机所有环境变量都会自动传入容器。

### 三步体验核心亮点

在 [体验验证页](http://127.0.0.1:8080/experience.html) 按 01 → 02 → 03 操作：

1. **缓存**：匿名选店铺并连续读取 3 次，查看 3 个 HTTP 请求、6 次实际读取及各次命中路径。已有热缓存时不一定出现 MySQL 回源；采样只展示实际经过的层。
2. **Kafka**：产生 3 次真实浏览，查询本次返回的三个 eventId，等待持久回执。再刷新 5 分钟热榜；匹配回执证明本次事件落库，热榜总数还可能受到其他访客影响。
3. **订单**：正常登录后选择真实券提交，重复领取仍有效的普通券并比较订单号，查看本人订单的 Outbox 与 Inbox 进度。付费普通券创建待付款单；免费券可直接领取；秒杀需有效活动，返回订单号后继续查询请求状态。

网页用于验证当前请求的真实结果。CDC 断线恢复、旧值回填竞争、补偿与重复消费等需要受控时序的场景，通过隔离测试验证，详见 [页面验收](wiki/11-社区搜索与页面验证.md) 与 [测试排障](wiki/13-测试监控与故障排查.md)。

## 主要接口

接口使用 `success`、`data`、`errorMsg` 与可选 `total`，空字段可能省略。客户端同时判断 HTTP 状态和业务 success。

| 分类 | 代表接口 | 说明 |
| --- | --- | --- |
| 登录与身份 | `POST /user/code`、`POST /user/login`、`GET /user/me` | 验证码、令牌与当前用户 |
| 签到 | `POST /user/sign`、`GET /user/sign/count` | 本人当日签到与连续天数 |
| 店铺 | `GET /shop/{id}`、`GET /shop/search` | 详情、组合筛选和分页 |
| 优惠券 | `GET /voucher/list/{shopId}` | 当前店铺券目录及活动信息 |
| 普通领券 | `POST /voucher-order/ordinary/{id}` | id 是券 ID，返回本人订单号 |
| 秒杀 | `POST /voucher-order/seckill/{id}`、`GET /voucher-order/requests/{id}` | 提交用券 ID，状态查询用订单 ID |
| 本人订单 | `GET /voucher-order/mine`、`GET /voucher-order/{id}` | 登录与归属检查 |
| 社区 | `POST /blog`、`PUT /blog/like/{id}/state`、`PUT /follow/{id}/{isFollow}` | 发布、明确点赞状态与关注 |
| 热榜 | `GET /shop/hot-ranking` | windowMinutes 只支持 5/60 |
| 体验 | `GET /experience/cache`、`POST /experience/visits`、`GET /experience/visits` | 缓存采样、浏览提交与匹配回执 |
| 运维 | `GET /ops/outbox`、`GET /ops/seckill/tasks` | 管理员查看任务与复核记录 |

原有业务路由与 2 个 Actuator 入口、参数、权限、curl 示例、Redis Key 和数据库字典见 [接口附录](wiki/附录-接口配置与数据字典.md)。金额区分元和分；Java Long 订单号在浏览器保留字符串，避免数值精度损失。

## 项目结构与开发规范

```text
citymate/
├── src/main/java/com/citymate/
│   ├── controller/       HTTP 接口
│   ├── service/          业务接口与实现
│   ├── mapper/           数据访问接口
│   ├── entity/、dto/     实体与传输对象
│   ├── cache/            缓存层与 CDC
│   ├── messaging/        RocketMQ 与可靠消费
│   ├── analytics/        Kafka 行为生产与消费
│   └── reliability/      秒杀恢复、访问保护与运维
├── src/main/resources/
│   ├── mapper/           Mapper XML
│   ├── db/hmdp.sql       原始表与演示数据
│   ├── db/migration/     Flyway 增量迁移
│   └── *.lua             缓存、验证码、限流与秒杀脚本
├── src/test/             分层、单元与集成测试
├── frontend/             配套桌面页面
├── dev/                  Compose、消息与监控配置
├── config/               Java 格式检查配置
├── docs/                 已有测试与性能记录
└── wiki/                 完整项目教程
```

新增功能先明确 Mapper/DAO 与数据约束，再实现 Service 事务和业务规则，最后由 Controller 接收参数并调用 Service。生产数据库访问使用 Mapper，不另建 JDBC 查询路径。Java 先写明确 import，遵循项目 Google Java Style 检查规则；`@Resource` 独立一行，字段声明写在下一行。

## 构建、测试与监控

### 构建和风格检查

Java 本地检查需要 JDK 8 与 Maven，前端检查需要 Node.js 18+：

```bash
sh dev/java-style.sh check
mvn -DskipTests package
npm --prefix frontend run check
npm --prefix frontend test
```

打包命令跳过测试，但仍执行 Maven Checkstyle。前端运行使用已提供的本地资源，不要求先安装 npm 依赖。

### 隔离回归

从仓库根目录运行 [隔离审计脚本](scripts/run-logic-audit.ps1)。它会创建独立的 Compose 项目和测试库，结束后清理本次容器与数据卷。

```powershell
./scripts/run-logic-audit.ps1 -Mode regression
./scripts/run-logic-audit.ps1 -Mode reliability
./scripts/run-logic-audit.ps1 -Mode broker
```

`regression` 覆盖订单、预约、缓存与 Agent 的应用回归。`reliability` 覆盖真实 Canal 暂停与重放、MySQL Outbox/Inbox 状态及投递指标，其中 Outbox 测试使用模拟发布器。`broker` 覆盖真实 RocketMQ 和 Kafka。运行结果、Git HEAD、源码 SHA-256 清单和 JUnit 报告写入 `target/logic-audit/<runId>/`。如果依赖初始化就失败，该目录会记录失败阶段。

已有 [验证报告](docs/experience-verification.json) 生成于 **2026-10-10 北京时间 23:13:58**：90 项 Java 测试、24 个套件，失败/错误/跳过均为 0；12 项前端测试、Google Java 格式和 Checkstyle 检查通过。这是当时的历史验收结果。

[缓存性能记录](docs/cache-benchmark.json) 在单实例、固定热点、并发 8、每阶段 10000 请求、预热 200 的条件下，该报告生成于 **2026-10-11 12:54:47（北京时间）**，记录约 4922 → 9332 QPS，测量阶段详情回源 10000 → 0。该记录用于说明特定查询场景的优化，不能推导全站或秒杀容量。

另有两次固定热点串行的 Memcached 消融，分别测量 Caffeine 持续命中和强制未命中的延迟，并记录实际命中层和回源次数。[Memcached 消融数据](docs/evidence/memcached-ablation-2026-12-09.json)

秒杀压测单独记录全部 HTTP 响应速率与最终订单数。履约延迟以受理到履约完成的链路时间计。[指标口径与原始记录](docs/DEMO_AND_EVIDENCE.md#性能指标口径)

2026-10-30 的本地启动与功能验收：构建、30 项后端单元测试、12 项前端测试和 22 项真实 HTTP 检查通过。未重新压测、未执行完整隔离集成回归，详情见 [本地验收记录](docs/citymate-baseline-2026-10-30.md)。

### 可选监控

```bash
docker compose -p citymate -f dev/docker-compose.yml --profile monitoring up -d
```

默认 [Prometheus :9091](http://127.0.0.1:9091/) 与 [Alertmanager :9094](http://127.0.0.1:9094/)，关注缓存回源、CDC 延迟、Stream pending、Outbox 积压、消费失败和 Kafka lag。基础健康 UP 不等于所有后台任务都已完成，具体事件仍以业务回执判断。指标凭证只用于监控读取，不授予管理员业务权限。

## CityMate 查询工具

已新增 4 个内部只读业务工具：商户搜索、店铺优惠券、本人订单与领取进度，包含参数白名单、认证身份传递、输出字段限制和超时边界。单 Agent 在此基础上增加分类、商圈和知识检索工具，详见 [查询工具说明](docs/citymate-query-tools.md) 与 [单 Agent 阶段](docs/PHASE7_READ_ONLY_AGENT.md)。网页产品名已更新为 CityMate，课程底座与历史资料保留来源说明。

## CityMate 公开知识检索

已实现 RAG 的检索层：管理员发布公开资料、版本与有效期管理、按店铺/优惠券隔离、关键词 BM25 排序和可追踪引用。优惠券规则会复核业务原文摘要。检索接口自身不生成答案，详见 [知识检索说明](docs/citymate-knowledge.md)。

离线评测对比了 BM25、Embedding 和 RRF。向量召回在口语留出集补回两题，16 道业务难例中融合命中率与 BM25 持平，运行时保留 BM25。真实模型走查覆盖秒杀准入快照、本人付款状态和缺少实时证据时的响应。[评测结果与复跑入口](docs/RAG_QUERY_EXPANSION_2026-11-27.md#2026-12-03-业务难例验收)

## CityMate DeepSeek 规则问答

登录后可使用 `POST /knowledge/answer` 查询带版本引用的规则，也可使用 `/agent/query` 查询商户、优惠券和本人订单。模型能力默认关闭，配置 DeepSeek Key 后启用。规则问答包含无证据处理、引用校验、版本复查和调用限制。真实模型在同一组 6 道合成题上的两轮结果为 5/6 和 6/6，其中包含按预期拒答的用例。浏览器领取与恢复另有专项验收。[DeepSeek 接入说明](docs/citymate-deepseek.md) · [模型与浏览器证据](docs/DEMO_AND_EVIDENCE.md)

## 当前实现范围

- 验证码使用本地日志演示，尚未接入真实短信；付款仅有默认关闭的本地模拟能力，真实支付、核销与退款尚未形成完整业务闭环。
- 秒杀返回订单号表示受理，预约 SUCCESS 表示正式订单落库；两者均不能直接作为真实收款证据，当前没有普通用户取消秒杀订单的入口。
- Kafka UV 只去重登录用户，匿名浏览计入 PV；普通订单创建已有生命周期分析事件，秒杀履约尚未统一接入同一创建事件路径。
- 评论 Controller 尚无完整接口；Feed 历史重建、多机高可用和灾备演练仍是后续方向。消息与数据库靠重试、幂等和条件状态保证指定效果，未实现所有组件共享原子事务。
- 默认端口绑定本机 `127.0.0.1`。交付给他人独立运行时提供源码、Wiki 和启动命令；共享部署的网络入口与登录方式见 [部署教程](wiki/02-环境搭建与启动.md)。

学习顺序建议：先按 [运行教程](wiki/02-环境搭建与启动.md) 跑通业务，再读 [架构与数据库](wiki/03-架构代码与数据库.md)，随后学习缓存、秒杀和消息链路；准备面试时结合 [学习路线与面试表达](wiki/12-学习路线与面试表达.md) 与真实验证记录组织自己的讲解。
