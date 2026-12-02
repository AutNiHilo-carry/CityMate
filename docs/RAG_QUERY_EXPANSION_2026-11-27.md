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
