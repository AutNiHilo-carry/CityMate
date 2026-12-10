# 来源与贡献范围

CityMate 以黑马点评课程项目为基础继续开发。课程基础包含商户、笔记、关注、登录签到与优惠券等业务。Java 源码已迁移到 `com.citymate`。数据库继续沿用 `tb_` 表名前缀和 `hmdp` 等历史库名，以兼容现有数据库和部署配置。

本项目维护者确认，升级工作属于自己的项目贡献：多层缓存与版本校验、Canal 同步、Redis Stream 秒杀、持久预约、Outbox/Inbox、RocketMQ 投递与恢复、关单补偿、Kafka 行为统计、轻量 RAG、模型工具调用、用户确认领取及桌面交互。各阶段具体实现和限制见 [项目进度](docs/PROJECT_STATUS.md)。

Git 历史保留了课程和早期开发提交；作者字段和一次集中交付不能独立证明每行代码的来源。本文说明开发范围，不替代提交差异、源码审阅与可复现测试。后续交付应按具体改动提交，并把验证清单绑定到提交和源码哈希，不改写历史作者信息。

使用 AI 辅助开发不替代维护者对方案解释、测试和结果核实的责任。未完成的真实支付、退款、核销不属于完整交付能力。

## 第三方来源与授权

CityMate 仓库目前没有统一的开源许可证。下列许可声明对应各自的第三方文件。

| 内容 | 来源和核查结果 |
| --- | --- |
| 黑马点评课程代码、`src/main/resources/db/hmdp.sql` 中的课程种子数据和关联素材 | 课程页面提供配套资源领取方式。尚未找到覆盖本仓库再分发的授权文本或权利人确认。[黑马程序员课程页](https://www.bilibili.com/video/BV1cr4y1671t/?p=24) |
| `frontend/vendor/vue.js` | 与 Vue 2.5.16 的 npm 发布文件比较，逐行去掉首尾空白后内容一致。发布包保留上游 MIT 许可。[Vue 许可文本](frontend/vendor/licenses/vue-2.5.16.txt) |
| `frontend/assets/fonts/element-icons.woff` | 与 Element UI 2.15.14 发布包中的字体逐字节一致。发布包保留上游 MIT 许可。[Element UI 许可文本](frontend/vendor/licenses/element-ui.txt) |
| 项目图片 | 小橙形象的生成来源已有记录。其他图片按各自来源核验，含历史图片和课程数据中的第三方图片引用。[小橙素材说明](frontend/assets/mascots/README.md) |

以上为项目内直接复制的前端依赖和课程资源的来源说明。经 Maven 或容器镜像引入的组件各自沿用上游许可。

公开仓库保留课程底座与历史。轻量发布包的根目录包含课程种子 `hmdp.sql`，应用 JAR 内也包含同一资源，默认前端目录包含 `frontend/assets/hangzhou-terrace.png`。课程资源的再分发授权和该首页图片的来源仍待确认。可选种子图随 `--images-dir` 指定的批次单独核对。[打包范围](deploy/package-release.py)
