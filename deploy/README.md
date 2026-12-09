# 阿里云初步体验部署：2GB 轻量版

参考部署环境为 Alibaba Cloud Linux 3、x86_64、2GB 内存与 Docker Compose。CityMate 尚未部署到云服务器。轻量发布包已在本地隔离环境验证启动、演示登录及带引用的真实模型问答。

## 1. 这套部署运行什么

运行 Nginx 桌面网页、Java、MySQL、Redis、Memcache。后端使用当前源码编译的可执行 JAR，前端使用当前 `frontend` 静态页面，所有网页请求仍走同域 `/api`。

登录、店铺/搜索、签到、社区、普通券与订单、缓存采样可以体验。秒杀需要管理员准备并发布活动，走 Redis Stream 和本地履约。持久 Outbox/Inbox 仍用于本地投影。免费券的“已领取”状态不表示真实收款，模拟支付默认关闭。

轻量配置默认关闭 Kafka、RocketMQ 和 Canal。体验页会显示对应功能未启用。五层缓存实现保留，具体采样命中哪一层取决于当时状态。数据库直改不再由 CDC 自动传播，演示更新请使用业务接口。

限额用于约束容器和 JVM，并不保证任何负载都能运行在 2GB；首次启动和实际体验后需检查内存与 OOM。当前只做小范围试用，暂无真实短信、支付或多机容灾。

## 2. 本地打包，再上传服务器

先在本机终端进入包含 `pom.xml` 的 Java 项目根目录；以下构建和打包命令不是在云端 SSH 中执行。Windows PowerShell 可先运行：

```powershell
Set-Location -LiteralPath '<CITYMATE_PROJECT_DIR>'
```

默认打包只需当前仓库和编译好的 JAR。缺失的课程种子图片由发布包内置的占位图补齐。已有可分发的种子图片时，可用 `python3 deploy/package-release.py --images-dir "/path/to/seed-images"` 打包。以下是 Bash 示例。Windows 上也可使用 `python`。

```bash
# 本机有 Maven 时使用；跳过业务测试，但保留已有构建检查
mvn -Dmaven.test.skip=true package
python3 deploy/package-release.py
```

本机没有 Maven 时，可使用已经存在的开发 Maven 缓存：

```bash
docker run --rm -v "$PWD:/workspace" \
  -v citymate_maven-cache:/root/.m2 -w /workspace \
  maven:3.9-eclipse-temurin-8 mvn -Dmaven.test.skip=true package
python3 deploy/package-release.py
```

生成 `target/citymate-cloud-release.tar.gz`。包内有可执行 JAR、前端、初始数据库 SQL、可选种子图片、云端配置与校验清单。它建立新的演示环境，打包内容不包含本机凭据、数据库备份或用户上传文件。

通过阿里云远程连接工具的文件上传功能，把这个包传到服务器 `/root`。也可在 Mac 终端使用：

```bash
scp target/citymate-cloud-release.tar.gz root@203.0.113.10:/root/
```

当前云端登录工具生成的临时 SSH 密钥不一定被本机 scp 自动使用。需要额外认证时，使用你已有的文件上传功能或自己已有的 SSH 凭证；不必把密码/私钥发给助手。初次独立连接还要确认服务器主机指纹。

## 3. 服务器端解压和创建配置

以下在已经登录的云服务器终端中执行。首次安装到 `/opt/hmdp-cloud`，如目标目录已经有别的部署，先核对归属，不直接覆盖。

```bash
mkdir -p /opt/hmdp-cloud
tar -xzf /root/citymate-cloud-release.tar.gz -C /opt/hmdp-cloud --strip-components=1
cd /opt/hmdp-cloud
sh init-env.sh
docker compose --env-file .env -f compose.yml config --quiet
```

`init-env.sh` 生成独立随机的数据库 root、业务数据库、Redis 和监控凭证，文件权限为 600；已有 `.env` 时不覆盖。后端以 `hmdp_app` 连接数据库，不使用 root。首次创建数据库卷时导入课程初始 SQL，随后 Java 自动执行已有 Flyway 增量迁移。

四项凭据都生成并校验成功后才发布 `.env`。生成失败时检查 `openssl`，再重新运行初始化脚本。

已有部署继续使用原 Compose 项目名 `hmdp-cloud`，以复用现有数据卷。Compose 会把 `.env` 中的 `HMDP_ADMIN_IDS` 和 `HMDP_PAYMENT_MOCK_ENABLED` 传给新版 Java 配置。直接启动 JAR 时，请把自行设置的旧应用配置前缀改为 `citymate.`，环境变量前缀改为 `CITYMATE_`。

不要删除 `.env` 再生成密码后继续连接旧数据库卷：旧库密码不会因此自动更新。升级保留 `.env` 和三个数据卷。配置检查使用 `--quiet`，避免把展开的凭证输出后复制到聊天或分享材料中。

## 4. 构建并启动

```bash
cd /opt/hmdp-cloud
docker compose --env-file .env -f compose.yml up -d --build
docker compose --env-file .env -f compose.yml ps -a
docker compose --env-file .env -f compose.yml logs --tail=100 java
curl -i 'http://127.0.0.1:8080/api/shop-type/list'
```

构建只把预编译 JAR 放入 Java 8 运行镜像，云端无需重新运行 Maven。首次仍需下载基础镜像。若 Docker Hub 拉取失败，要使用你有权限的镜像仓库/加速配置，或通过可信本机 `docker save` 上传所需镜像；不要随意替换为来源不明的项目镜像。

`image-init` 的 Exited(0) 表示种子图片初始化完成。默认包里的种子目录为空，服务仍可正常启动。已提供的种子图片会复制到 `uploads` 卷中，保留同路径的现有图片。用户上传也保存在独立于发布包的 `uploads` 持久卷中，升级时复用该卷。web 的健康检查经过 `/api/actuator/health`，等待 Java 启动后才能 healthy。

网页端口为 `127.0.0.1:8080`，Java 8081 仅绑定服务器本机。MySQL、Redis 和 Memcached 不发布宿主端口。网页 Nginx 屏蔽 `/api/ops/` 和 Prometheus 路由，并把核验后的客户端地址转给 Java 用于限流。默认以直接连接 Nginx 的地址为准。

## 5. HTTPS 和公网入口

默认网页入口绑定服务器本机 `127.0.0.1:8080`。需要分享给外部体验者时，在宿主机或受信任的入口配置 HTTPS 反向代理，将流量转发到该回环地址。安全组开放 HTTPS 入口的 443 端口，原有直连 8080 的公网放行规则可以关闭。证书和域名由部署环境提供。

双层代理部署时，外层 HTTPS 入口需要覆盖客户端传入的 `X-Forwarded-For`。如果外层本身是直接面向访客的 Nginx，可用 `proxy_set_header X-Forwarded-For $remote_addr;`。在发布目录创建 `trusted-proxy.local.conf`，为每个受控上游写一行 `set_real_ip_from <地址>;`。这里填内层 Nginx 实际观察到的上游连接地址，容器网络下它可能和上游的监听地址不同。

在发布目录的 `.env` 添加 `CITYMATE_TRUSTED_PROXY_CONFIG=./trusted-proxy.local.conf`，执行 `docker compose up -d --force-recreate web`。只填写受控代理的精确地址，并限制其他客户端直连该信任入口。升级时保留这份站点配置和 `.env`。

验收时确认外部浏览器可通过 HTTPS 访问，8080 和 8081 无法从外部直连。再从两个独立客户端检查同一限流接口，在其中一个客户端触发限流后，另一个客户端仍可正常访问。

### 容器之间无法通信时

先查看 `docker compose ps` 和相关服务日志，确认 MySQL、Redis 已启动，Java 使用 Compose 服务名连接依赖。若报 `No route to host`，检查 Docker 桥接网络及宿主机防火墙规则。发布包的 HTTP 服务默认只绑定本机，公网入口通过独立的 HTTPS 反向代理配置。

## 6. 浏览与演示登录

从服务器访问 `http://127.0.0.1:8080/`，或通过 SSH 端口转发在本地浏览器查看。同一地址下的 `/experience.html` 提供体验验证。对外分享使用已配置的 HTTPS 域名。店铺、搜索与缓存观察支持匿名浏览。

轻量部署默认关闭验证码登录。需要在受控环境演示时，在部署目录的 `.env` 设置 `CITYMATE_AUTH_DEMO_CODE_ENABLED=true`，执行以下命令重建 Java 容器，然后在登录页申请验证码，从日志读取。验证码两分钟内有效。演示结束后恢复为 `false` 并重建容器。

```bash
docker compose --env-file .env -f compose.yml up -d --no-deps java
docker compose --env-file .env -f compose.yml logs --since=2m java
```

### 可选的「问一问」演示

轻量部署默认关闭 AI。需要在受控环境演示时，在部署目录的私有 `.env` 中启用服务：

```dotenv
CITYMATE_AI_ENABLED=true
DEEPSEEK_API_KEY=<你自己的 DeepSeek API Key>
DEEPSEEK_MODEL=deepseek-flash
```

重建 Java 容器使变量生效。用普通演示账号打开 `/assistant.html`，先问公开优惠规则并核对引用，再查店铺和优惠券。助手依赖登录，对外体验使用 HTTPS 入口。本地演示可按上一节启用验证码。API Key 只保存在运行机的 `.env`，发布包只包含空值示例。

## 7. 管理员与模拟支付

先正常登录，在浏览器 Network 查看 `/api/user/me` 返回的真实 `data.id`。编辑 `/opt/hmdp-cloud/.env` 的 `HMDP_ADMIN_IDS`，多个 ID英文逗号分隔。需要模拟支付演示时设置 `HMDP_PAYMENT_MOCK_ENABLED=true`，不要将模拟交易解释为真实支付。

```bash
cd /opt/hmdp-cloud
vi .env
docker compose --env-file .env -f compose.yml up -d --no-deps java
```

重建容器才能更新环境变量，`restart` 不会重新读取 .env。管理员可准备商品；运维接口从服务器 localhost:8081或自己的 SSH隧道访问，仍要求业务管理员身份。

## 8. 内存、运行状态与日志

```bash
docker compose --env-file .env -f compose.yml ps -a
docker stats --no-stream
free -h
df -h /
docker compose --env-file .env -f compose.yml logs --tail=100 mysql java web
```

Java堆上限 256MB，容器上限512MB；MySQL上限512MB并缩小缓冲区，Redis上限192MB且禁用自动淘汰业务 Key，Memcache上限64MB，Nginx上限64MB。这是初始体验预算，应用的原生内存、线程、数据库初始化峰值和宿主进程都要算在内。

如果容器重启，检查是否 OOMKilled，不先用反复重启掩盖。Redis达到 maxmemory后会拒绝新增写入，不能为腾空间使用 FLUSHALL或随机删秒杀/签到数据。进一步并发演示、全部中间件或更大数据量需要重新评估资源，本文件不保证2GB可以承载所有亮点与压测。

日志轮转每容器最多3份10MB文件，避免长期运行的普通日志无界增长。数据库、Redis和图片仍是持久数据，需要按实际增长规划备份。

## 9. 日常停止与更新

```bash
# 保留数据卷与 .env
docker compose --env-file .env -f compose.yml down
# 继续使用现有数据
docker compose --env-file .env -f compose.yml up -d
```

不要在保存了体验数据的环境使用 `down -v`。更新前备份数据库、Redis持久数据、uploads与 .env；新包中的SQL只用于首次数据库卷初始化，不要手工再导入覆盖旧库。

重新编译打包后，将新包上传并更新运行文件，保留已有 .env和数据卷，再执行 `up -d --build`。这是就地升级，不是零停机滚动发布；Flyway执行结构迁移前应具备可恢复备份。

## 10. 首次部署验收清单

本地轻量包已通过空库启动、演示账号登录、知识检索与引用回查。首次云端部署时，使用实际发布包重新检查以下项目。

- 首页返回真实店铺；图片成功加载。
- 代理分类接口 success=true；Java与数据库未公开宿主端口。
- 正常登录后 `/user/me` 返回当前用户；无登录不能读取本人订单。
- 签到与普通领券正常，重复领取按当前状态返回原订单或明确忙碌。
- 缓存观察有两次读取轨迹。
- Kafka、MQ、CDC显示未启用，避免把开关关闭当故障。
- 专用管理员配置有效，普通访客不能执行管理操作。
- 外部电脑访问成功，内存与容器运行稳定，没有 OOM重启。

准备对外共享前，从独立浏览器验证 HTTPS 证书、页面、登录和订单权限，并记录发布包校验值、验收日期和测试范围。
