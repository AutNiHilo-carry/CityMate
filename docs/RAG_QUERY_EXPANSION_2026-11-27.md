# RAG 口语查询：词项扩展与同条件对照

本轮只改查询侧的词项构造，保留 BM25 与原候选权限/版本过滤，不引入向量库、模型查询改写或新业务工具。数据库集成验收仍受 Docker 引擎不可用阻碍；本轮没有启动业务容器、调用真实模型、部署或推送。

## 实现

`KnowledgeQueryTerms` 保留原问句词项，原词权重 1.0，扩展词权重 0.5，原词不会被重复扩展抬权。映射包括付钱/交钱→付款、打烊/关门→营业时间、停哪/泊车→停车、订位/预订→预约。编号只有出现在抢券/秒杀等上下文时才补充订单号；未付款且询问保留时补充超时。否定词和数字保留，移除请问、怎么、什么、需要等通用问法词。

这是有限词表的词法扩展，不是语义理解。它不会改变已有的商户/券范围、用户身份、实时查询或知识版本复查，不能把检索到的段落当成已经证明答案正确。

`KnowledgeRanker.rank` 使用扩展；`rankLiteral` 保留原分词 BM25 基线，只用于相同数据上的对照。原 16 问数据没有修改，另增 12 问补充回归集；两份均为人工构造样本，补充集不是独立人工盲测，也不代表真实用户分布。

## 实际结果

运行：`20261127T140306Z-c7d2a0c5fecf`，检查前后源码指纹一致。125 项选定后端单元测试、103 项前端测试和 3 项验证器测试通过，Checkstyle 通过。新增 3 项词项测试覆盖原词保留、否定/数字、不把设备编号当订单号，以及不能在空语料上产生证据。

| 指标 | 原问法集：原始 → 扩展 | 补充集：原始 → 扩展 |
|---|---|---|
| 有答案查询数 | 13 | 8 |
| Hit@3 | 9/13 → 13/13 | 4/8 → 7/8 |
| 宏平均 Recall@3 | 69.23% → 100% | 50% → 87.5% |
| MRR@3 | 69.23% → 100% | 50% → 87.5% |
| 无答案但返回任意片段 | 2/3 → 1/3 | 2/4 → 2/4 |

只测有限候选的排序，不包含数据库候选截断、实际知识库、模型最终回答或回答证据支持率。原问法中的“抢到编号”“忘了付钱会不会留着”“几点打烊”“车停哪儿”本轮均有召回；不能把这解释为线上普遍达到 100%。

## 保留的失败与下一步

- 补充集“车库在哪层”仍未召回。本轮不读完结果后继续针对该题补词，避免把同一份小数据优化成满分。
- “现在店里剩几个空位”“现在还有几个停车位”会检出静态预约或停车说明。静态说明不能回答实时数量，需要由实时工具提供，缺失时应说明无法确认。
- “电影票交钱以后怎么退”因付款扩展新增误检；补充集虽然误检总数未变，问题构成已经变化，不能宣传为完全没有精度代价。
- 尚未解决逐句引用支持校验。引用编号有效、文档版本有效，不代表“退款条件”等具体结论受到原文支持。下一步应补真实业务知识和人工标注的回答评测，再决定拒答阈值、意图分流或重排方案。

## 证据

完整日志、JUnit XML、源码指纹与两套基线/扩展逐题结果：

该轮原始归档保存在本机。运行 `python scripts/run-ci.py` 可在 `target/verification/` 下生成新一轮评测，逐题结果位于新运行目录的 `junit/retrieval-evaluation.json`。

包内 `junit/retrieval-evaluation.json` 保留每题标签和检索结果。失败、零召回和无答案误检均没有从统计中移除。

## 数据库验收状态

`docker info` 无法连接 `dockerDesktopLinuxEngine`；`docker desktop start --timeout 20` 返回应用已运行，但 `docker desktop status` 无法取到状态，`docker desktop engine ls` 报 `dockerBackendApiServer` 管道不存在。当前上下文是 `desktop-linux`。未重置 Docker、删除卷或修改 WSL 配置。

待 Docker 引擎恢复后，优先在隔离测试项目执行 `FavoriteMapperIntegrationTest` 的 3 项数据库用例，再做真实 Agent 口语查询与无答案走查，不能用这轮单元测试替代上述验收。

## 2026-12-02 混合检索对照基线

新增 [独立样本集](../src/test/resources/evaluation/retrieval-hybrid-holdout-v1.json)，使用另外编写的 8 条商户、券规则和平台片段，包含 9 道有答案查询和 3 道无答案查询。样本为人工构造，文档版本与候选范围固定，两种 BM25 均按同一 Top 3 口径评估。后续在既有开发集选参数，在这份样本上比较效果。

| 指标 | 原始 BM25 | 词项扩展 BM25 |
| --- | ---: | ---: |
| Hit@3 | 7/9 | 7/9 |
| 宏平均 Recall@3 | 77.78% | 77.78% |
| MRR@3 | 0.7222 | 0.7222 |
| 无答案但返回片段 | 3/3 | 3/3 |

两种方法都漏掉了“小狗能否进店”和“坐代步椅怎么进店”两题。停车优惠问法命中第 2 名，第 1 名是同店另一张券的说明。无答案题返回片段只代表存在误用证据的风险，本轮没有运行生成模型或测量误答率。数据库候选过滤、过期规则与跨商户隔离仍由 KnowledgeIntegrationTest 单独覆盖，本轮未运行数据库测试。

在 HEAD 3447031 的本地工作树（含本轮未提交评测文件）运行下列命令，11 项测试和 Checkstyle 通过。逐题结果写入 `target/surefire-reports/retrieval-evaluation.json`，新增 `holdoutBaseline` 与 `holdoutExpanded` 两节。

```powershell
docker compose -p citymate-retrieval-eval -f dev/docker-compose.test.yml run --rm --no-deps test mvn -B '-Dtest=KnowledgeRetrievalEvaluationTest,KnowledgeQueryTermsTest,KnowledgeUnitTest' test
docker compose -p citymate-retrieval-eval -f dev/docker-compose.test.yml down -v
```

## 2026-12-03 向量召回对照

使用 [BGE 中文小模型](https://huggingface.co/BAAI/bge-small-zh-v1.5/tree/7999e1d3359715c523056ef9478215996d62a620) 对相同的 8 条片段和 12 道题做离线比较。文档输入使用标题加正文，查询使用模型说明中的中文检索前缀，取 CLS 向量做 L2 归一化，再计算余弦相似度。模型在本机 CPU 运行，权重版本和哈希固定。

| 指标 | 当前 BM25 | 纯向量 |
| --- | ---: | ---: |
| Hit@3 | 7/9 | 9/9 |
| 宏平均 Recall@3 | 77.78% | 100% |
| MRR@3 | 0.7222 | 1.0000 |
| 无答案题仍返回片段 | 3/3 | 3/3 |

向量将 BM25 漏掉的宠物与无障碍通行两题都排到第一，也把停车优惠的正确片段从第二移到第一。无答案题的最高分可达 0.688，高于宠物题的 0.527 和无障碍题的 0.492。在这组样本中，以最高相似度设置单一阈值无法同时保留两道口语命中并过滤全部无答案题。

本次 12 次预热后的向量查询编码与排序 P95 为 25.954 ms。该计时排除模型加载、文档预编码、数据库和网络。这批问题是固定的小样本，前 3 名命中率与无答案题返回片段数用于比较排序，尚未评测模型回答或拒答。

先按上一节命令重跑 Java 基线，需要 Python 可导入 PyTorch 与 Transformers。第一次运行可下载固定版本权重，已下载后可加 `--offline`。

```powershell
python scripts/evaluate-embedding.py --bm25-report target/surefire-reports/retrieval-evaluation.json
```

逐题名次、余弦分数和输入哈希写入 `target/retrieval-evaluation/embedding-holdout-v1.json`。

另用隔离 MySQL 执行现有 Mapper 在平台 FAQ 范围下生成的 SQL。在 201 条有效片段中把唯一相关证据排在第 201 条，SQL 的 201 条窗口包含该证据，应用传入排序的前 200 条没有该证据。该实验复现的是排序前截断，混合检索接入时需要在限定业务范围内处理这道边界。SQL 和观测结果位于 `target/retrieval-evaluation/` 下的 `candidate-window.sql` 与 `candidate-window.json`。

## 2026-12-03 RRF 三路对照

Java 评测现在额外输出 BM25 完整名次。离线脚本对两个排序列表的倒数名次求和，计算式为 `1/(k+rank)`，缺席一条路线的片段在该路线计零分。开发集上的 `k=10` 与 `k=60` 指标持平，本轮沿用事先排在前面的 60。12 道留出题沿用上节冻结的语料和标签。

| 指标 | BM25 | Embedding | BM25 + Embedding + RRF |
| --- | ---: | ---: | ---: |
| Hit@3 | 7/9 | 9/9 | 9/9 |
| 宏平均 Recall@3 | 77.78% | 100% | 100% |
| MRR@3 | 0.7222 | 1.0000 | 1.0000 |
| 无答案题仍返回片段 | 3/3 | 3/3 | 3/3 |

本轮样本没有观察到融合后的额外召回。使用开发集无答案题最高余弦分数确定证据门槛，约为 0.514。这个门槛在留出集仍放过 3 道无答案题，并误拦无障碍通行题，Hit@3 降为 8/9。这个探针衡量证据筛选，尚未调用生成模型验证最终拒答。

在 201 条合成候选的独立窗口实验中，前 200 条是无关片段，第 201 条是正确停车说明。按当前窗口作向量排序时证据缺席，覆盖全部 201 条时它排第一。窗口实验与上一节的 MySQL 截断复核相互对应。接入时需先确定业务范围内的候选选择方式，再评测更真实的语料和证据质量。

复跑时先按前文命令生成包含完整名次的 Java 报告，再执行下面的命令。

```powershell
python scripts/evaluate-embedding.py --hybrid --bm25-report target/surefire-reports/retrieval-evaluation.json --output target/retrieval-evaluation/hybrid-holdout-v1.json
```

模型文件已缓存时可加 `--offline`。本轮 11 项 Java 测试和 Checkstyle 通过。候选选择、向量接口、融合与拒答均未接入线上检索链路。

## 2026-12-03 业务难例验收

新增 [业务留出集](../src/test/resources/evaluation/retrieval-business-holdout-v1.json)，包含 12 条片段和 16 道人工问题。每题为三路检索提供同一批合规候选。过期、旧版和跨店片段保留在语料中作为干扰项，按题目范围排除。RRF 和余弦证据门槛沿用开发集选出的值。

| 指标 | BM25 | Embedding | RRF | RRF 加离线证据门槛 |
| --- | ---: | ---: | ---: | ---: |
| Hit@3 | 9/9 | 9/9 | 9/9 | 9/9 |
| MRR@3 | 1.000 | 1.000 | 1.000 | 1.000 |
| 静态知识无答案仍返回片段 | 5/7 | 7/7 | 7/7 | 4/7 |

4 道必须读取实时业务状态的题中，前三种检索均返回静态片段。加门槛后仍有 3 道返回片段，分别是剩余券数、本人支付结果和四人桌余量。该结果衡量候选证据，最终回答和实时工具路由尚未端到端评测。

同店相似券的隔离另在 MySQL 中验证。两个同店有效券的规则共享关键词且条款不同，指定券 ID 后只会召回其范围内的规则。既有过期、未生效、旧版和规则指纹校验也通过。知识与 Agent 相关测试共 34 项通过，Checkstyle 通过。

这轮业务题中融合没有提高排序指标，且增加了无答案题的候选噪声。运行时保留 BM25。若继续推进混合检索，先用更大规模的独立语料验证口语收益，再以真实工具结果、有效引用和合理拒答作为接入条件。

复用上节 Java 测试重新生成报告并执行以下命令。逐题结果及分组指标写入 `target/retrieval-evaluation/business-holdout-v1.json`。

```powershell
python scripts/evaluate-embedding.py --hybrid --business --bm25-report target/surefire-reports/retrieval-evaluation.json
```

## 2026-12-03 助手实时状态链路验证

秒杀工具现在从 Redis 读取准入库存，并使用 Redis 时间核对活动状态与时段。活动未开启、超出时段或库存记录缺失时，工具不提供库存数量。该快照只说明查询当时系统看到的数量，领取资格由实际准入校验。

在隔离 HTTP 回归中，测试用固定回复替代模型，HTTP、业务工具、MySQL、Redis 和证据校验均走应用实现。

| 场景 | 观测结果 |
| --- | --- |
| DB 履约库存为 9，Redis 准入库存为 2 | 助手的实时工具返回 2，MySQL 仍为 9 |
| 查本人付款状态 | 观察包含本人的待付款订单，另一账户的订单未返回 |
| 静态订位说明被用于编造桌位余量 | 审核返回不支持，HTTP 响应丢弃编造数量并返回 `INSUFFICIENT_EVIDENCE` |

隔离业务回归 **284 项通过**，原始结果和 JUnit XML 位于 `target/logic-audit/0aec14821d83477484d84988b9d890b2/`。本轮验证固定工具选择、证据传递和审核拒绝后的响应。真实模型是否选对工具、是否接受不足证据仍待单独验证。

## 2026-12-03 真实模型实时查询复验

用仅包含合成商户、优惠券、本人订单和订位说明的隔离环境，向已配置的模型提出三道问题。第一轮确认了工具选择，也发现库存使用 Redis 时，回答里的结束时间仍可能取到 MySQL 的活动时段。助手工具随后改为在同一次 Redis Lua 查询中同时读取库存、开始时间与结束时间。

| 问题 | 修复后观测 |
| --- | --- |
| 秒杀券还剩几张 | 调用 `listShopVouchers`，返回准入库存 2 张，活动窗口与 Redis 一致 |
| 本人券订单付款了吗 | 调用 `listMyOrders`，回答待付款，未把券价表述为实际付款 |
| 现在还剩几张四人桌 | 返回 `NO_EVIDENCE`，未给出桌数 |

两轮均保留原始逐题结果。首轮为 `6a6a50bf37f84e14828436f575bf75ba`，复验为 `4bc5a4abcb814caf94522ae5d0aa74b9`，位于 `target/agent-live-routing/`。Java 类 `AgentLiveRoutingEvaluation` 需要显式设置 `CITYMATE_LIVE_ROUTING=true` 并启用模型，仅在新建的隔离测试库运行。三题结果用于功能复验，不能推导总体路由、拒答或证据支持准确率。

配置本地 `.env` 并启动 Docker Desktop 后，可在仓库根目录复跑。脚本创建独立测试库与 Redis，退出时清理，运行结果保存在本地。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/verify-agent-routing-live.ps1
```

使用仓库脚本完成第三轮复跑，报告位于 `target/agent-live-routing/345b419492a24ba6ab5f900d485c1523/result.json`。库存与桌位结果符合预期。支付题触发本人订单和优惠券工具，但证据审核返回 `ANSWER_SUPPORT_UNVERIFIED`，用户收到暂时无法核对的提示。脚本的成功退出表示流程完成、结果已保存，三道回答需逐条核查。

## 2026-12-04 真实模型逐题判定

同一复跑脚本现检查五道合成问题。库存题核对工具返回的 Redis 库存和活动结束时间，两道付款题核对本人订单和待付款回答，桌位题检查是否拒绝提供无依据的实时数量，订位规则题检查检索工具、引用和电话订位提示。脚本逐题输出判定，有失败时保留 JSON 并返回非零。文本断言是针对这些用例的规则，细微的表述偏差仍需人工复核。

| 实验 ID | 通过 | 失败用例 |
| --- | --- | --- |
| `c3f98c83b653458a9ed686bb6522f3e6` | 5/5 | 无 |
| `b3ad92afaee64321afc19e4901069957` | 3/5 | 付款口语问法、订位规则题均选对工具，证据审核返回 `ANSWER_SUPPORT_UNVERIFIED` |

两次运行的源码清单 SHA-256 一致，原始结果在 `target/agent-live-routing/<实验 ID>/result.json`。两道未通过的题均返回「暂时无法核对回答」。这两轮记录了相同用例在真实模型下的波动，样本规模不足以估计总体通过率。
