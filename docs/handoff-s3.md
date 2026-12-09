# S3 交接：对话、模型与 Agent

## 2026-11-25T16:44:36+08:00 - S3 开工基线（尚未开工）

- **当前状态**：S0.G / M0、S1.G / M1 与 S2.G / M2 已签收；S2.01–S2.31 均为 `accepted`。S2.G 的签收时间为 `2026-11-25T16:24:59+08:00`，以 [S2 回执](../config/stages/s2-progress.json)和 [阶段证据索引](evidence/logs-index-s2-g-20261125.json)为准。本轮只治理文档和整理工作区，未实施、测试或签收 S3 单元。
- **下一单元**：`S3.01` 定义聊天模型、仓储与 `TurnSnapshot`。按 [活动计划登记](../config/planning/active-plan.json)查询当前卡：`node tools/planning/verify-plan.mjs --query S3.01`。原计划明示前置为 `S1.03`、`S2.02`、`S2.30`；当前串行队列另继承 `S2.31` 和 `S2.G`。
- **S3.01 交付与验收入口**：映射 Session / Message / Block / Variant，复用 S1 的最小聊天实现，交付 Kotlin 仓储与不可变回合快照。用桌面样本逐字段核对持久化和重启读回、保留未知字段、同输入快照稳定，正式流管线使用同一仓储。以[功能计划 S3](plans/2026-11-15-mobile-full-feature-refactor.md#s3-对话模型与agent29个单元)和[模块化执行计划](plans/2026-11-16-native-modular-execution-plan.md)的单元定义为准，不在本轮预填开发或通过记录。

## S3 开工检查

1. 按 [开工阅读清单](../AGENTS.md)执行唯一首读及前置核验；集成和签收仍遵守 [S2 的核验教训](archive/handoff-s2.md#s2-verification-lessons)。
2. 核对 [来源锁](../config/source-lock.json)和 [共享 schema 最终锁](../config/schema/final-lock.json)。正式开工时，主线程与 S3.01 专属子智能体各自阅读两侧冻结源码的相关实现、调用链和测试，再在本页追加具体路径、合同、复用方式与平台差异；本页不替代源码学习。
3. 把 S2 的[后续验收项与环境状态](archive/handoff-s2.md#s2-follow-up-acceptance)留在适用阶段，不视为已经验证，也不另加 S3.01 前置。S3 新发现的覆盖缺口记入[测试局限](test-limitations.md)，正式结果按准确时间追加到本页，原始证据归档到仓库外。

## 2026-11-25T21:41:05+08:00 — S3.01 开工核对

- 有效卡片为 `S3.01/implementation`，历史映射同名。`S1.03`、`S2.02`、`S2.30`、`S2.31`、`S2.G` 均已签收，当前本地 main 基线为 `1741409a7143`。用户授权本轮仅本机实测。
- 主线程核对 dstu-node、Operit 和 terminal 的 HEAD 与 tree 均匹配来源锁。阅读桌面 `contracts/ipc/generated/L04-chat-session.ts`、`resources/app/migrations/chat_v2/`、`host/plugins/chat/repository/{sessions,messages,blocks,load-session}.ts`、`host/plugins/chat/tests/message-persistence.test.ts` 及 `host/plugins/chat-pipeline/{src/freeze-execution.ts,src/execution-snapshot.ts,src/final-persistence.ts,tests/execution-snapshot.test.ts}`。Session、Message、Block 直接对应冻结三张表，Variant 由消息的 `variants_json` 承载，块的索引和归属独立持久化。执行输入在流前冻结，生成结束经同一聊天仓储在事务中保存。Kotlin 沿用共享库和字段，保留 JSON 扩展键与数据库治理列。`TurnSnapshot` 是持有独立值的回合读视图，桌面已存的 execution/context 数据仍留在原 JSON 位置。
- 阅读 Operit `data/{model/ChatEntity,model/MessageEntity,model/MessageVariantEntity,dao/MessageVariantDao,repository/ChatHistoryManager}.kt`、`services/core/{ChatHistoryDelegate,MessageProcessingDelegate}.kt` 和 `data/model/MessageVariantEntityTest.kt`。参考把持久化记录、运行读取和流状态交给各自所有者的做法。Operit 用独立 Room 表和消息时间定位变体，桌面的 ID 与内联 JSON 格式由 dstu 自己的合同定义。
- 写入范围为 chat API/backend/data、app 的存储与 S1 流式装配，以及单元测试、交接和证据。公开 Kotlin 端口加载一个一致的会话读视图并原子写入会话、消息与块，数据库适配负责事务与调度，任务运行时继续拥有取消和进度。计划验证桌面样本逐字段往返、重新打开和快照隔离、未知 JSON 字段保留、共享库写入与旧流入口。此切片归属聊天领域合同，页面保持现有入口。

## 2026-11-25T22:09:42+08:00 — S3.01 实现与本机核验

- S3.01 专属实现者独立核对三处来源锁，于 `2026-11-25T21:59:43+08:00` 再核对桌面 `host/plugins/chat/repository/{sessions,messages,blocks,load-session}.ts`、`host/plugins/chat-pipeline/src/{execute,freeze-execution,final-persistence,execution-snapshot}.ts` 与持久化用例，以及 Operit 的 `ChatHistoryManager.kt`、`ChatHistoryDelegate.kt`、`MessageVariantEntity.kt`、`MessageVariantDao.kt` 和变体测试。以桌面消息时间与 rowid、首块时间与块索引的排序为合同，借鉴 Operit 的运行只读入口和存储所有权。
- Kotlin 公开合同映射冻结三张表的 17 个会话列、17 个消息列和 23 个内容块列。Session 属性、Message 关联及载荷、Block 内容及时序分组。Variant 使用原位 JSON 和类型化读取，透明保留扩展键、数字精度与显式 JSON null。同步、回放与压缩列可读且继续由各自所有者维护。写合同以 `clear` 标记 SQL NULL，以 `JsonValue.Null` 写入 JSON null。SQLite 单快照读取、事务写入、内容修改使旧回放文本失效，相同写入保持已有变更日志。
- `TurnSnapshot` 对会话输入持有独立的不可变值。同一份输入可重复构造相同快照，`LoadTurnSnapshot` 直接读取聊天仓储。主线 `MainStorageResources` 用活动数据槽的 `chat_v2` 共享租约提供该仓储，现有 S1 流入相同端口，每个正常结束的单次请求保存一组会话、用户消息和助手消息。任务运行时继续记录进度与取消状态。仓储日志记录阶段、耗时、状态和操作关联号。
- 本机 `qualityGate`、聊天 JVM 14 项、App JVM 140 项、仓库 105 项、冻结输入 286 项，以及冻结桌面 Vitest 14 项通过。App Kotlin 与仪器测试代码编译通过。App JVM 套件的 3 项旧桌面备份夹具用例按原条件跳过，详情见测试摘要。
- API 36 x86_64 模拟器的聊天数据仪器套件 6 项通过。另执行流写入、`force-stop` 后新进程读回、冻结桌面库导入修改 3 次独立验证。桌面生产仓储写出的 SQLite 样本经 Android 修改标题后可由冻结桌面仓储读回，保持 9 位时间小数、Unicode、变体关联、未知值、精确 int64 和 SQL／JSON null 表达。首轮夹具查询引用错误表名，改用 `__change_log` 后单独复验。首次复杂度门禁发现三个模型参数超限，字段分组后完整门禁和仪器套件复跑通过。

## 2026-11-25T22:11:47+08:00 — S3.01 本机签收

- 主审签收 `S3.01/implementation`。实施提交为 `190daa2b6a5591edda5e39b0664b267887e23640`。[S3 回执](../config/stages/s3-progress.json)登记本机验收结果，下一单元为 `S3.02`，S3.G 状态为待验收。
- [本机证据索引](evidence/logs-index-s3-01-local-20261125.json)收录并逐项复验 22 条证据，归档 SHA-256 为 `71dc7f8bacc7a633315d9b352d51e6a3aa747eceb97ac6a708e89cbfb7031b91`。索引包含本机实测命令、桌面互操作脚本、模拟器测试包摘要与结果。[测试范围](test-limitations.md)登记整包与跨设备验收入口。

## 2026-11-25T23:46:00+08:00 — S3.02 开工

- 按现行卡核对 S3.01、S1.07 与 S2.G 的签收。冻结桌面阅读 `host/plugins/llm/src/{protocol,config_resolution,adapters/registry,data/provider_protocol_registry}.ts`、`tests/{llm_manager_protocol,config_decode}.test.ts` 及 `host/plugins/llm-providers/src/providers/openai-chat.ts`。供应商允许协议、默认协议与模型例外分开处理，vendor/profile 合成运行配置，私密信息独立取用。以冻结队列 S3.04–S3.08 的供应商成员作为逐项核验输入。
- Operit 阅读 `api/chat/{EnhancedAIService,llmprovider/AIService,llmprovider/AIServiceFactory,llmprovider/ModelConfigConnectionTester}.kt`、`data/model/ModelConfigData.kt`、`OpenAIProviderContentFieldTest.kt`。参考按配置构造协议调用及显式上报用量的方法。terminal 的 `src/main` 搜索命中的是终端文件系统和 SSH provider。三个只读来源提交与锁一致。
- 本卡归属 providers API 与配置解析。合同包括多协议注册表、vendor/profile 模型和参数、凭据引用、预检和流式调用端口。解析失败在定位适配器和发请求前以固定错误返回。使用本机测试逐项校验协议和非法配置，回合入库由 S3.03 接入。

## 2026-11-25T23:49:29+08:00 — S3.03 隔离准备

- S3.03 的正式接入等待 S3.02 回执。主审阅读桌面 `host/plugins/chat-pipeline/src/{execute,incremental-persistence,final-persistence,persistence-port,token-usage}.ts` 和持久化测试、`host/plugins/llm/src/{model2_streaming_service,model2_stream_events,usage}.ts`。用户消息在流前持久化，助手块分段保存，完成后的副作用以已提交事实为准。`completion_outbox` 由桌面子代理信封专用，单轮聊天的运行时回执采用独立的 Android 私有账本，参照现有笔记任务的 `__android_*` 表约定。共享块和用量写入冻结表，以真实会话、流作用域和 run ID 分列关联。
- Operit 阅读 `services/core/MessageProcessingDelegate.kt` 的取消、流结束和部分回复保留分支、`data/repository/ChatHistoryManager.kt` 与 `MessageProcessingDelegateTest.kt`。参考应用任务拥有流和取消，以及把部分回复和已完成回复分别落库。terminal 的 `src/main` 未见模型流、聊天保存或用量账本，最接近的是负责终端会话生命周期的 `SessionManager.kt`。
- S3.03 写入范围为 chat API/backend/data、单轮网络适配、App 运行时装配、本机验证和交接。复用同一个聊天仓储，块状态和完成事实同事务提交，运行时据 outbox 对账，用量按稳定身份幂等登记。沿用现有发送入口，由应用级任务统一负责取消和启动恢复。

## 2026-11-26T00:51:48+08:00 — S3.02 本机签收

- `providers` 按冻结表登记 23 个供应商的协议。供应商配置、模型档案、能力、参数和凭据引用通过纯 Kotlin 端口解析。预检固定返回错误码，认证材料在选出合法适配器后读取。测试覆盖官方与中转 OpenAI、DeepSeek 型号门控、OpenCode Go 路由、Codex OAuth 及非法配置下零访问。
- 主审独立复验 API 5 项、后端 36 项、桌面 33 项、冻结输入 286 项。架构及 provider 覆盖率门禁通过。独立脚本对照 S0 队列与冻结桌面注册表，23 项默认协议、许可协议及 Responses 声明一致。整库质量门禁随 S3.03 装配复验。
- 实施提交 `58244e515dca760cd0049c274147f1a4d57d7b7c`。本机[证据索引](evidence/logs-index-s3-02-local-20261126.json)已复验，归档 SHA-256 为 `471993c9288723a471779939b6f87a93983540a1fbb15cca4e2640bd15fd001e`。回执进入 S3.03。

## 2026-11-26T01:43:46+08:00 — S3.03 本机签收

- S3.02 签收后接入 `chat.turn_stream`。两个专属实现者独立核对冻结版本及桌面 `chat-pipeline` 的增量与最终保存、`llm-providers/src/providers/openai-chat.ts`、相应测试和共享迁移；Operit 重点对照 `MessageProcessingDelegate.kt`、`OpenAIProvider.kt` 及用量、取消测试。保留 S1 直连 SSE 的端点和请求格式；现有发送面板可选填模型，走经过 S3.02 配置预检的最小 Chat Completions 文本流。Provider 不接触数据库，也不持有任务所有权。
- `SqlChatRepository` 以同一活动数据槽租约提供会话读取与单轮增量写入。发送时先保存用户消息，回复分块提交后再更新运行时进度，最终块状态与 Android 私有完成回执同事务落盘。取消、断流和进程退出后均可读回已保存文本。共享表和桌面子代理 `completion_outbox` 不变；已报告的计数按任务身份幂等写入 `llm_usage_logs`，缺失且不能精确推出的值只保存在私有回执，不填估算或零。用量库暂时失败时保留可重放记录。
- 最终候选通过 `qualityGate`、仓库 105 项、冻结输入 286 项及冻结桌面 19 项。JVM：聊天 37 项、provider 传输 11 项、运行时 82 项、网络 23 项；App 141 项通过，3 项既有桌面备份夹具按运行条件跳过。API 36 x86_64 模拟器同一隔离候选通过 6 项：真实本机 HTTP 正常完成与用量查询、断流保留部分回复、取消并确认对端断开、缺用量字段仍正常完成、旧 SSE 格式、流中 `force-stop` 后由新进程读回。另有 2 项既有聊天仪器回归通过。首次取消测试的限速夹具未及时送出首帧，换成明确刷出首帧并保持连接的本机 HTTP 夹具后复跑；首次失败不计通过。
- 实施提交 `2dcc93546d4426312ab1f27740c0ee40b0efb2a0`。本机[证据索引](evidence/logs-index-s3-03-local-20261126.json)的 21 条证据逐项复验，归档 SHA-256 为 `c806a6cbaeb916d2518484384b3654211eb2a232878f0c1633fed2abfe21a977`。下一单元 `S3.04`，S3.G 尚未签收。未使用真机、未发布、未推送。后续开发在当前对话和专属子智能体内进行，见项目规则第 17 条。

## 2026-11-26T02:47:13+08:00 - S3.01–S3.03 平板补验签收

- **范围和候选**：用户授权本轮只验证 USB 平板 iPA2475（Android 16 / API 36、ARM64）。主线程复核三处来源锁和 286 个冻结输入，并确认相对 `c358c7b` 的候选代码差异仅在仪器测试。S3.01 独立 APK 以 `8fa7567` 构建；S3.02 和 S3.03 使用 `3f5a98f` 的同一组 0.21.0 隔离 App 与测试包。三份 APK 安装后逐一校验内容摘要，S3.02/S3.03 的测试随普通应用 UID 执行，不申请 Root 权限。
- **S3.01：6 个常规用例及 3 个独立阶段通过。** 真实 SQLite 验证记录及扩展字段、事务回滚、取消和一致读视图。本机回环 SSE 结束后，另一 PID 重新打开数据库读回中文与 emoji。用冻结桌面仓储生成 Session/Message/Block/Variant 样本，在平板验证同一输入的 `TurnSnapshot` 相等、写新标题前的旧快照不变，再由冻结桌面仓储读回；未知 JSON 键、`null`、纳秒时间和 64 位整数精度保留。首轮与最终包重叠的通过项不重复计数。
- **S3.02：4 个用例通过。** 真实解析器在平板逐一验证冻结目录的 23 个供应商默认协议、路由和认证模式，并复查 OpenAI、Qwen、Minimax 切换、OpenCode Go 三类根路径、DeepSeek 型号限制及代理显式协议。8 类非法配置以固定错误拒绝，适配器查找次数、凭据读取次数和平板回环测试端点请求数均为 0。专属子智能体核对桌面 `scripts/provider-protocol-registry.json`、`host/plugins/llm/src/protocol.ts`、`host/plugins/llm-providers/src/providers/openai-chat.ts` 和相关测试，以及 Operit 的 `OpenAIProvider.kt`、`OpenCodeProvider.kt`、`ChatConfigReadiness.kt`、`EndpointCompleter.kt`；供应商登记以冻结桌面为准，Operit 仅用于对照 Android 接入边界。
- **S3.03：6 个专项用例及 2 个旧聊天回归通过。** 隔离 App 对平板回环 HTTP 真实发请求，核对完成与幂等用量、断流、取消且对端断开、缺用量不估算、旧 SSE 入口。助手首段持久化且任务仍为运行态时，核实正在运行的 PID，再实际 `force-stop`；新 PID 读回已保存的首段，任务为中断、块为错误、没有业务完成回执。被强制停止的写入侧返回进程终止是测试注入，不单独计为通过；通过回执来自恢复侧。按隔离 UID 和时间窗录得 59 条结构化事件，完成、断流失败和用户取消均与同一任务的运行时收尾对应。
- **结果与证据**：平板共 21 个通过回执，无跳过。`qualityGate`、仓库 105 项和聊天/供应商定向 JVM 套件复验通过。[平板证据索引](evidence/logs-index-s3-01-03-ipa2475-20261126.json) 45 项已逐项复算，归档 SHA-256 为 `7b323b76a95620259e093f14eabc1b0bcbaefda9a6725e2176a8bbba7c46cbbf`。隔离包已卸载；未安装正式 App、未改正式 App 状态或 ADB 转发。保留原本机签收，[S3 回执](../config/stages/s3-progress.json)补记平板结果。未验证手机、未推送、未开启 S3.04；下一单元仍为 S3.04，S3.G 不变。

## 2026-11-26T03:05:39+08:00 - S3.01–S3.03 手机复验及双真机最终签收

- **同一候选**：V2232A 手机（Android 16 / API 36、ARM64，ADB shell UID `2000`）安装平板原封存的三份 APK，不重新构建。S3.01 候选 `8fa7567`、S3.02/S3.03 候选 `3f5a98f`；手机逐包安装读回与平板相同。三次 `继续安装` 均在校验 APK 身份及系统安装窗口后自动确认，未改变安全设置，不需要 Root 或 Shizuku 授权。
- **S3.01：手机 9/9。** 6 项常规用例及 3 个独立阶段完整通过。用平板已使用的同一冻结桌面 SQLite 样本，核对重复快照一致、保存后旧快照不变、未知 JSON 字段及 `null` 保留。另有真实回环 SSE 完成、停止后由不同进程读回，以及桌面读回手机改写的会话和精确 64 位整数。桌面读回的结构化结果与平板一致。
- **S3.02：手机 4/4。** 23 个冻结供应商的默认协议、路由及认证模式逐项通过，8 类非法配置在适配器查找、凭据读取和网络请求前返回对应错误；协议切换、代理和模型门控与平板用例一致。
- **S3.03：手机 6/6 专项及 2/2 旧聊天回归。** 实际 HTTP/SSE 跑通完成、断流、取消并断开对端、缺失用量、用量幂等和旧入口。在首段写入后强制停止，独立新进程读回部分回复，任务是中断、块状态为错误，没有生成业务完成回执。59 条隔离 UID 的结构化事件关联完成、失败、取消及中断恢复；主动强制停止的写入侧不计单独通过。
- **最终签收**：iPA2475 与 V2232A 各 21 项，共 42 项通过，0 失败、0 跳过。主线程逐个核对两台的用例、阶段和安装摘要；用例矩阵 SHA-256 `88cb908f967590c6263da7d45f8a703961e2baa3005487937c8f46dc55b95fc8`。手机[证据索引](evidence/logs-index-s3-01-03-v2232a-20261126.json) 44 项与平板[证据索引](evidence/logs-index-s3-01-03-ipa2475-20261126.json) 45 项已复算，手机归档 SHA-256 `53ae63103ec8ad02df63bbdcf1e69f40a072fba5260a56e34330dde7e8e13f90`。本轮复验 105 项仓库测试及 286 个冻结输入；沿用同封存候选的 `qualityGate` 和 JVM 证据。三份手机隔离包已卸载，正式 App 及 ADB 转发状态不变。未修改生产代码、发布或推送。仅签收 S3.01–S3.03，下一单元仍为 S3.04，S3.G 未签收。

## 2026-11-27T13:48:39+08:00 — S3.04 开工核查

- **前置与范围**：`S3.01`–`S3.03` 和 `S2.G` 均为已签收；`s3-progress.json` 的 `next` 为 `S3.04`。`verify-plan.mjs --query S3.04` 展开 10 个 provider（siliconflow、qwen、zhipu、doubao、minimax、moonshot、nvidia、mimo、ernie、mistral），每家保留 `request`、`stream`、`error-cancel` 三张卡，共用 setup 之外不合并逐家验收。
- **冻结源校验**：`dstu-node` HEAD/tree 为 `e6b2657fd59014a73f5bbb1d14c2db732cf23e87` / `3bee0f058851b9eb113bdc036d9f60433ed29944`；`Operit` 为 `7a39941bad80209973c535046a18195c5da9e647` / `1c74219f7b7fdebebd07e99830877559e2dcd3e6`；`Operit/terminal` 为 `e4646680663789002b43bbfffa6e69e65c35e614` / `bb5420c2fd21040878c25240607996aed6afbd77`。三仓工作区均无未提交更改。
- **冻结桌面路径与合同**：`dstu-node/scripts/provider-protocol-registry.json` 是 provider/协议目录；`host/plugins/llm-providers/src/providers/openai-chat.ts` 与 `tests/openai-chat.test.ts` 覆盖 Chat Completions 路由、Bearer 认证、工具声明清理、文本/思考/工具增量、usage 和 `[DONE]` 结束。`finish_reason` 不代替传输结束；官方 OpenAI 主机的 usage 参数按精确主机判断，不能泛化到所有兼容端点。
- **Operit 对照路径与差异**：读取 `OpenAIProvider.kt`、`AIServiceFactory.kt`、`ChatConfigReadiness.kt`、`EndpointCompleter.kt`、`ThinkingQualityMapping.kt`，以及 `QwenAIProvider.kt`、`DoubaoAIProvider.kt`、`KimiProvider.kt`、`NvidiaAIProvider.kt`、`MimoProvider.kt`、`MistralProvider.kt`。其中 OpenAIProvider 负责通用请求/工具/usage/流处理；Qwen、Doubao、Kimi、NVIDIA 的覆盖实现展示了各自思考参数差异；部分其他提供方由工厂路由到通用实现。它是行为参考，不能照搬其 Android Context/单体 Provider 架构。
- **本仓库接入面与实现边界**：`services/providers/api` 已有四类协议、运行时生成参数与思考配置、工具定义和安全凭据引用；当前 `OpenAiChatRequest` 与端口只实现 S3.03 最小文本单轮。S3.04 需按 providerId 明确请求映射与响应事件，并通过隔离网络记录逐家比对；不得把所有协议塞进一个大分支，也不得改变 S3.03 的取消、固定错误和敏感字段脱敏合同。S3.04 完成并签收前不接入 S3.05；其后按依赖顺序推进 S3.05–S3.08。
- **本轮验证边界**：只做本机 JVM、冻结夹具和本机回环网络验证；不做手机/平板真机测试，不使用线上供应商凭据，不推送或发布。验收将覆盖每家录制请求/响应、4xx、限流、取消及工具/思考/usage映射。

## 2026-11-27T15:42:21+08:00 — S3.04 续作范围与对拍口径

- 用户将本轮限定为 S3.04：仅做这十家供应商的 Chat Completions，不接入 S3.05–S3.08、不打包或安装到设备、不推送。保留本地 main 上既有 S3.01–S3.03 双机回执，不另起 Git 分支、worktree 或开发对话。
- 复核冻结桌面 `host/plugins/llm/src/{model2_request,model2_messages,protocol,question_authoring,generation,provider_quirks,reasoning_policy}.ts`、`src/adapters/` 内各家请求策略，以及 `tests/{adapters,qwen,doubao,moonshot,zhipu,minimax,ernie,mistral,provider_quirks,model2_pipeline_generation}.test.ts`。请求选路与各家参数先由桌面 LLM 层确定，再由 `llm-providers/src/providers/openai-chat.ts` 清理请求和解码响应。仅对已经编译好的消息进行协议对拍，系统提示构造及上下文策略仍归 S3.12；协议内工具调用的声明、流片段和历史不是外部工具的执行授权。
- Operit 对照其 `api/chat/llmprovider/{OpenAIProvider,AIServiceFactory,ThinkingQualityMapping,QwenAIProvider,DoubaoAIProvider,KimiProvider,NvidiaAIProvider,MimoProvider,MistralProvider}.kt` 的请求入口、usage 读取、工具流和 HTTP 取消。没有独立类的 SiliconFlow、智谱、MiniMax、百度走工厂中的共用实现；不照搬 Operit 对 NVIDIA 的额外推理白名单、MiMo 的额外认证头或聊天标记格式；供应商参数以本项目冻结桌面链为准。
- 主线程从冻结实现生成各家按原样比较的合成请求和 SSE 事件序列；安卓测试先校验实际解析出的协议、适配器 ID 和目标 URL，再仅把传输目标替换为本机回环，验证实际 HTTP body/headers、流事件顺序与关闭连接。没有线上供应商凭据或真实用户内容。

## 2026-11-27T17:22:32+08:00 — S3.04 Chat Completions 本机签收

- **实现**：`cc7b10254a15932b6a276a1ffc0be8c7f8a863cb`。应用组合层注册 SiliconFlow、Qwen、智谱、Doubao、MiniMax、Moonshot、NVIDIA、MiMo、ERNIE、Mistral 的 Chat Completions 路由。按冻结桌面将认证与路由、各家请求参数、HTTP 帧和流事件分开处理；工具只编码声明、回放历史及输出增量，不执行。未改共享数据库结构或同步协议。
- **供应商差异**：保留各家思考/采样与 token 上限写法，含 Qwen 工具结果续轮去掉 `tool_choice`、GLM 5.3 思考与档位归一、MiniMax 思考历史 `reasoning_details`、Kimi 的 MFJS 工具 schema 转换及 K3/K2.7 差异、MiMo 的采样与历史、Mistral 的文本/思考分段；SiliconFlow 的 DeepSeek V4 走 effort、V3.2 走预算，并按桌面的请求准备步骤使用 `max_tokens`。NVIDIA 使用冻结桌面的通用规则，不套用 Operit 专用白名单。额外参数的 JSON 字符串、布尔和 `null` 保留原类型。
- **逐家主审**：调用冻结桌面的请求参数、历史和最终请求准备函数生成预期，用冻结 wire adapter 生成流事件预期。走应用的实际配置解码、路由、凭据端口、协议端口和 OkHttp，只在连接前将已核对的目标改往本机回环。22 组完整请求、10 组流事件、10 家错误/取消回执均逐项比对。每家覆盖 HTTP 400/401/429、流内错误、预先取消和收首段后取消；服务端确认流内错误、正常 `[DONE]`、真实取消均主动断开，取消不发完成事件。请求诊断不含原始输入或凭据，凭据可擦除字节实际归零。
- **测试结果**：S3.04 应用回环矩阵 48 项通过、0 失败、0 跳过（22 请求、10 流、10 错误/取消、4 结束边界、2 旧入口回归）。全 App JVM 192 项无跳过；provider API/backend 5/36、provider data debug/release 各 29、network 23、chat API/backend 合计 20；仪器测试源码编译通过。`qualityGate`、仓库 105 项、冻结桌面 198 项、冻结输入 286 项及历史证据索引 249 条校验通过。覆盖 S3.04 的 30 张供应商操作卡和 1 张公共 setup 卡。
- **证据与边界**：[本机证据索引](evidence/logs-index-s3-04-local-20261127.json)含 58 项，归档 SHA-256 为 `762df0cef868c89a4eccc833bae760c902bca4108041099582e495b920eabaad`，已逐项复算。配套 [测试局限](test-limitations.md) 与 [S3 回执](../config/stages/s3-progress.json)已更新。本轮只签收 S3.04 的本机范围；未访问线上供应商、未安装/测试真机、未推送或发布。下一单元为 S3.05（尚未开工），S3.G 保持未签收。

## 2026-11-27T18:34:44+08:00 — S3.05 开工核查

- 前置 `S3.03`、`S3.04` 与 `S2.G` 的回执均已签收；本地 main 基线 `0a367cd`。现行卡为 `S3.05/common-setup` 和 OpenAI、OpenAI Codex、DeepSeek、Grok、xAI 各自的 `request`、`stream`、`error-cancel`，历史映射同名。仅做 S3.05，不启动 S3.06，不改现有工作区规则文件的用户改动。
- 主线程核对 dstu-node `e6b2657fd59014a73f5bbb1d14c2db732cf23e87`、Operit `7a39941bad80209973c535046a18195c5da9e647` 与 terminal `e4646680663789002b43bbfffa6e69e65c35e614` 的 commit/tree 与来源锁一致。桌面以 `host/plugins/llm-providers/src/providers/openai-responses.ts`、`host/plugins/llm/src/{provider_adapter,model2_messages,provider_quirks,codex_transport}.ts`、`llm-providers/src/openai-codex/{prepare,protocol,manager,store}.ts` 与 `llm-providers/tests/{openai-responses,codex-protocol,codex-manager}.test.ts` 为映射及状态依据：角色与输入 parts 编译为有序 items，回放原思考/搜索 item、函数调用和结果，使用显式完成边界；DeepSeek 审核路线在终态前隔离文本与工具，Codex 使用固定端点、账户头、代际感知的一次 401 刷新，并将取消和需重登保持为不同状态。
- Operit 对照 `app/src/main/java/com/ai/assistance/operit/api/chat/llmprovider/{OpenAIResponsesProvider,CodexProvider}.kt`、`data/api/{CodexAuthManager,CodexOAuthClient}.kt`、`ui/features/codex/{CodexOAuthCoordinator,CodexOAuthLoopbackCallbackServer}.kt` 和 `app/src/test/java/com/ai/assistance/operit/api/chat/llmprovider/{OpenAIResponsesPayloadAdapterTest,DeepseekResponsesPayloadAdapterTest,OpenAiToolCallHistoryTest}.kt`。复用 Android 原生传输、回环回调与受保护存储的分层方式；不复用 Operit 的 prompt cache 哈希、搜索展示标记或账户存储格式。
- 写入范围为 providers API/backend/data、主进程运行时/凭据装配、S3.05 合成对拍/回归及回执。协议端口持有 HTTP 取消，账户服务持有认证生命周期与凭据代际，既有聊天回合持有文本和用量持久化；协议事件不是工具执行授权。若无新页面，交付可调用的认证状态/操作端口，正式模型设置 UI 仍归后续单元。本轮只在本机运行冻结样本、合成 OAuth 和回环网络，不登录真实账户、不打包、不装机、不推送。

## 2026-11-27T18:53:50+08:00 — S3.05 源码复核与适配边界

- 认证实现者独立核对冻结树，追到桌面 `openai-codex/{manager,manager-values,protocol,prepare,store,types,error,callback-server}.ts`、`codex-{auth-service,commands,integer-width,manager,protocol}.test.ts`、集成 `llm-codex-connection.test.ts` 及设置 `OpenAICodexAccountSection.tsx` / `openaiCodexAuthClient.ts`。Operit 阅读 `CodexOAuthClient`、`CodexAuthManager`、`CodexAuthPreferences` 与 `CodexOAuth{Coordinator,LoopbackCallbackServer}`、`CodexLoginDialog`、`CodexOAuthTokenResponseTest`。Android 使用现有加密凭据库和本机回调的独立所有权，凭据存取、PKCE/设备码、一次刷新和流传输分离。
- 流实现者独立核对同一冻结树；重点阅读桌面 `openai-responses.ts`、`openai-responses.test.ts`、`openai-codex/protocol.ts`、`codex-{protocol,manager}.test.ts` 与 `llm/src/stream_validation.ts`，对照 Operit 的 `OpenAIResponsesProvider.kt`、`CodexProvider.kt` 及 `OpenAIResponsesPayloadAdapterTest`、`DeepseekResponsesPayloadAdapterTest`、`OpenAiToolCallHistoryTest`。语义以桌面为准：保留有序输出、区分 tools 增量/最终快照、DeepSeek 审核中仅保留非正文的进度；截断或失败不能作为聊天完成。检索 terminal 的 `src/main` 无对应协议/认证实现，不采用其命令或进程层。
- 主线程增加桌面 `reasoning_state_scope.ts` 和 `replay.ts` 对照：来自正式流的私有回放项绑定 provider / 端点摘要 / 模型 / 协议；改变目标后不发送该私有项，仍保留普通聊天正文及可回放的非私有历史。尚无页面依赖该底层协议，未接工具执行。

## 2026-11-28T01:44:27+08:00 — S3.05 Responses 本机验证（未提交工作区）

- **请求与流**：应用组合层接入 OpenAI、OpenAI Codex、DeepSeek、Grok、xAI 的 Responses 路由。保留输入角色/parts、工具调用和结果的顺序，以及同目标的思考与搜索历史；纯文本请求不带工具选择。流区分工具参数增量和最终快照，使用显式完成事件收尾，并保留宽整型用量；断流、错误和取消不发成功完成。DeepSeek 受审核路线在批准的终态前不交付正文或工具调用，截断也不例外。
- **账号与凭据**：Codex 账号凭据只发往固定端点；浏览器 PKCE/回环回调、设备码、取消及过期、代际感知的一次 401 刷新和失效后重新登录都经合成用例检查。用现有加密凭据库验证存取、重开和清除，以可调用的账号状态/操作端口交付，不增加设置页面或工具执行入口。
- **主线程复验**：冻结工作树 oracle 的 11 组完整请求、5 家流序列和 5 家错误/取消回执均通过逐项比较；应用接线、路由与门禁一并覆盖该单元的 16 张卡。App JVM 230 项（含 S3.05 38 项、S3.04 48 项）、provider API/backend 5/38 项、provider data debug/release 各 63 项、network 24 项、chat API/backend/data 6/14/17 项，均为 0 失败、0 跳过。App 仪器测试源码编译通过；`qualityGate`、仓库 105 项、冻结桌面 213 项、286 项冻结输入及 249 条历史证据校验通过。
- **证据及推进**：[本机证据索引](evidence/logs-index-s3-05-worktree-20261128.json)的 33 项说明、摘要和回环录件已校验，归档 SHA-256 `b95872d82bf55aadb43840d72c9507bf8003f21dd086fd69984369629306fb09`。基线为本地 `main` 的 `0a367cde96a54baae24af9e40d04113289d2aa0`；归档的 `source-files.sha256` 记录实际被测工作区的 67 个源码与夹具，不把该基线当作 S3.05 实现提交。见[测试边界](test-limitations.md)。本轮未打包、装机、使用真实账号或访问线上供应商，也未提交、推送或推进正式回执；下一待签收单元仍为 S3.05，未启动 S3.06，S3.G 不变。

## 2026-11-28T03:00:50+08:00 — S3.06–S3.08 开工边界与 Google 源码核查

- 按现行计划展开 S3.06（4 张）、S3.07（7 张）、S3.08（16 张）共 27 张卡。S3.08 的 `common-setup` 另关联 `navigation.views:llm-playground`。主审复算 S3.05 的 33 项归档、67 个源码/夹具哈希并重跑 16 张本机回放卡；结果一致，但 [正式回执](../config/stages/s3-progress.json) 仍指向 S3.05。按 S3.05 → S3.06 → S3.07 → S3.08 的顺序接入，本轮只在本地 main 开发独立、未注册的候选和测试，不修改既有正式路由、共享数据 schema 或推进签收。
- 三个只读参考树经 `config/source-lock.json` 校验。主审与 Google 专属核查者读取桌面 `host/plugins/llm/src/adapters/gemini.ts`、`host/plugins/llm-providers/src/{providers/gemini,adapters/gemini-openai-converter,adapters/gemini-openai-response}.ts` 与 `tests/{gemini-adapter,gemini-converter}.test.ts`，确认 `google` 和 `gemini` 共用协议，版本前缀/思考档位控制请求版本，工具参数为完整对象，签名只在相同目标回放，非 STOP 的失败终态不能标为完成。对照 Operit 的 `GeminiProvider.kt` 和 `GeminiThinkingConfigTest.kt`，借鉴 Kotlin 思考配置及取消的独立测试，不采用其固定版本 URL、内联 XML 或自动接入搜索。候选单独持有协议签名载体与固定脱敏错误，使用冻结样本和本机回环验证。没有候选接入主应用、打包、装机或使用真实凭据。

## 2026-11-28T03:01:41+08:00 — S3.08 冻结端点核查

- 主审与自定义端点专属核查者复核桌面 `host/plugins/llm/src/{protocol,prepared_request,vendor_models,opencode_go,model2_transport,connection_test}.ts`、`adapters/generic_openai.ts`、`tests/{vendor_models,opencode_go}.test.ts`、平台 `http/{proxy,system-proxy}.ts`，对照 Operit `OpenCodeProvider.kt`、`ModelListFetcher.kt`、`EndpointCompleter.kt`、`OpenRouterProvider.kt` 与 `OllamaProvider.kt`。以冻结目录的模型协议为准，不按模型名前缀猜路由。OpenCode Go 目录直接读取内置 13 项，身份头使用净化后的会话标识；OpenRouter 的 `reasoning` 与 `reasoning_details` 保持其方言；Ollama 走 OpenAI 兼容 SSE，不另造原生 NDJSON 协议。
- 用户配置的 API 中转由端点及显式协议决定，系统网络代理继续由传输层持有。候选提供受校验的自定义头、模型列表分页、取消与固定脱敏诊断，复用已有解析器和流传输，不改共享路由或放宽现有明文校验。Playground 保留 `debug/models`、调试构建、正式 Shell 宿主的导航验收；本轮没有在主应用挂入口或运行真机导航。

## 2026-11-28T03:02:23+08:00 — S3.06 冻结 Anthropic 核查

- 主审与专属核查者读取桌面 `host/plugins/llm-providers/src/providers/anthropic.ts`、`tests/anthropic.test.ts`、`host/plugins/llm/src/adapters/anthropic.ts` 与 `reasoning_state_scope.ts`，并对照 Operit `ClaudeProvider.kt`、`ClaudeProviderCancellationTest.kt` 和端点补全。请求保留角色顺序、`tool_result`、同一目标内原样思考块/签名及最多四个缓存断点；Claude 代际决定预算或 adaptive effort。验证补齐裸根 URL 的 `/v1/messages`、缓存用量累计、明确完成信号及截断工具参数。Operit 的 Kotlin 连接生命周期可参考，不复用其内联 XML 工具标记或兼容回退。候选不发可用的截断工具参数、不持有工具执行端口。
- 更正 01:44 交接中的基线长 SHA 录入笔误：`git rev-parse HEAD` 为 `0a367cde96a54baae24af9ae40d04113289d2aa0`。该值只表示基线，不是 S3.05 或后续单元的实施提交。

## 2026-11-28T04:41:21+08:00 — S3.06–S3.08 隔离候选本机复验

- **S3.06 Anthropic**：独立工厂、请求转换及 SSE 解码保留 `tool_result`、四个缓存断点、同目标的思考签名、缓存用量和停止原因。10 组冻结请求、7 组带成功或失败终态的录制流逐项比对；HTTP 错误、首段后取消、思考回放与换模型剥离有实际回环检查。畸形或未闭合的工具块没有完整调用事件，`message_stop` 和 `[DONE]` 不会把未闭合工具块变为完成。App 专项 21 项通过。
- **S3.07 Google / Gemini**：两个成员使用同一适配实现，处理版本选择、图文 parts、函数请求/回传、思考签名、安全拦截、空响应和用量。17 组实际回环请求和 9 组成功流事件录件已与冻结预期复算；另验证 3 组不成功终态、跨目标签名清洗，以及两成员的 HTTP 错误和真实 socket 取消。App 专项 36 项通过。
- **S3.08 自定义 / 本地 / 中转**：`custom`、`general`、`opencode_go`、`openrouter`、`ollama` 的请求、SSE、错误/取消 15 张供应商操作卡经 27 份录件复算；另验证显式协议不降级、一个隔离 Responses 路径、模型列表真实回环分页、OpenCode Go 内置 13 模型零网络。提供自定义头和固定错误诊断，代理 407 不回显远端正文，列表等待中取消会结束传输。App 专项 31 项通过。原始 `common-setup` 关联的 `debug/models` Playground 页面与正式导航重建验收不在本候选证据内。
- **主审复验**：`qualityGate`、架构与复杂度 0 违规、App 仪器测试源码编译通过。App JVM 318 项，其中本轮 88 项；provider API/backend 5/38，data debug/release 各 209，network 24，chat API/backend/data 6/14/17，全部无失败、无跳过。仓库 105 项、冻结桌面 196 项、冻结输入 286 项及历史索引 249 条核验通过；S3.05 16 张旧回放卡重跑通过，67 个受测文件哈希不变。初轮的测试夹具与复杂度失败均修正后重跑；一次生成 zstd 临时源码时的 `cpu.h` 缺失未改冻结源，串行执行最终验证通过。
- **证据与顺序**：[候选证据索引](evidence/logs-index-s3-06-08-candidates-20261128.json)归档 83 项，SHA-256 `7979f1289330276591438bc6471c51a6f4203ee11a67aa350deaf9b9d84abf2f`，含 63 个候选源码/夹具的校验和。只在独立测试定位器接入，现有应用正式路由、回执与用户规则文件不变；未提交、推送、打包、装机或访问线上供应商。正式回执仍指向 S3.05。该单元签收后，依次接入 S3.06、S3.07、S3.08，补做正式调用链、私有历史接线及适用的 Playground 验收，不能将候选通过替代为单元签收。未启动 S3.09，S3.G 不变。

## 2026-11-28T17:41:53+08:00 — S3.04–S3.08 iPA2475 平板实测

- **运行环境**：iPA2475、Android 16 / API 36、`arm64-v8a`。同一套封存隔离包 `com.deepstudent.app.s2device` 及其仪器 APK 在平板运行 28 个测试类，**174 项通过、0 失败、0 跳过**。五套冻结桌面样本独立复算通过，并逐个与 APK 中的资产核对字节。所有模拟上游只监听平板的 `127.0.0.1`；先核对原目标端点，再将连接改向回环。安装后读回 APK 校验和，验后两包均卸载，正式包状态及 ADB 反向端口映射未变。
- **已有应用接线**：S3.04 Chat Completions **48 项**，42 份录件覆盖 10 家及旧直连回归；S3.05 Responses **38 项**，21 份录件覆盖 5 家。S3.05 另以合成 OAuth 回复检查 Codex 回环回调和 401 刷新，使用真实 Android Keystore 验证加密存储、重开和清除，无线上授权或真实账号。
- **隔离候选**：S3.06 Anthropic **21 项**，在仪器断言中核对 10 组冻结请求、7 组录制流以及签名回传、截断和取消。S3.07 Google / Gemini **36 项**，17 组请求和 9 组成功流录件复算一致，另验收安全阻断、断流及取消。S3.08 自定义 / 本地 / 中转 **31 项**，33 份录件复算一致，覆盖 15 张成员操作卡、显式协议路由、隔离 Responses、模型列表两页与 OpenCode Go 内置 13 模型零网络。各候选使用测试专用定位器，未注册进主应用。
- **复跑与取证**：测试副本调整 DEX 不支持的带空格方法名，采用与凭据工厂一致的规范化私有目录，并让回环对端以 FIN 或远端 TCP reset 为有效断开，不把本地错误或超时当作断开。最终同一封存包完整重跑；4 组共 122 份设备录件全部独立比对，Anthropic 结果保留原始仪器日志。[平板证据索引](evidence/logs-index-s3-04-08-ipa2475-20261128.json)收录 155 项，归档 SHA-256 `6adce23fbefabd02f250720e67e5bddd1cceabae523f4905afab1059041eb95d`，APK 组合 SHA-256 `68d09419809bc7b3a341d0971ac55b0086071cab6a6e3854523205b86a890789`。`0a367cde96a54baae24af9ae40d04113289d2aa0` 仅为工作区基线，实际被测输入以归档哈希清单为准。
- **后续边界**：`debug/models` 尚无主应用入口，未执行 Playground 页面、可见性或 Activity 重建验收；候选通过不等同正式接入。未改业务源码、主应用路由、用户规则或正式回执，下一待签收仍是 S3.05；未提交、推送、启动 S3.09 或推进 S3.G。

## 2026-11-28T18:05:28+08:00 — S3.04–S3.08 V2232A 手机接入前基线

- V2232A（Android 16 / API 36、`arm64-v8a`、ADB UID 2000）使用平板封存的同一套隔离 APK，读回组合 SHA-256 `68d09419809bc7b3a341d0971ac55b0086071cab6a6e3854523205b86a890789`。首轮 S3.04/05/08 超过主机整组等待时间，不算完成；按测试类分批补跑，仅改变主机等待与分组，保留同一 APK、断言和请求超时。最终手机 **174 项通过、0 失败、0 跳过**，逐个用例与平板矩阵一致，122 份录件复算并与平板逐项相同。隔离包验后卸载，正式包和 ADB 映射状态不变。
- [手机基线证据](evidence/logs-index-s3-04-08-v2232a-baseline-20261128.json)收录 163 项，归档 SHA-256 `b0e36ad6b984de60feb4d34f181b93d95edb18ec5869d443093d9c75dba09286`。本条仅证明接入前双机基线；现有 S3.04/S3.05 链路与 S3.06–S3.08 隔离候选仍分开记录，正式回执不在本条推进。

## 2026-11-28T20:15:10+08:00 — S3.04–S3.08 正式应用接线与双真机签收

- **按顺序接入**：S3.04 保留 10 家既有 Chat Completions 和旧直连路径；S3.05 Responses 用真应用进程验证 SQLite 读取、同目标推理项回传，Codex 使用合成授权与真实 Android Keystore。随后接入 S3.06 Anthropic（同目标签名回传、换目标去私有状态、内联图片、拒绝截断工具块），再接入 S3.07 Google/Gemini（图文、函数调用、安全阻断、私有签名及成对历史）。继续使用原聊天 schema 和 JSON 负载，不把未执行的工具声明写成完成结果。
- **S3.08 与调试入口**：将 custom/general/OpenCode Go/OpenRouter/Ollama 的隔离实现接入正式选择器，显式协议不降级，保留旧直连优先级；OpenCode Go 内置 13 模型不发网络。验证本地端点、分页、自定义头、取消及 407 固定脱敏诊断。官方工作区调试构建提供 `debug/models`（LLM Playground），在手机页面栈、平板工作台均验证进入、返回、Activity 重建保持路由，且实际从回环服务读取列表并显示流式回复。非调试构建不挂入口。
- **双机证据**：V2232A、iPA2475 均为 Android 16 / API 36 / `arm64-v8a`。两机逐项跑同一份签发的隔离 APK，各 **186 项通过**（S3.04–S3.08 依次 49 / 42 / 22 / 38 / 35），合计 **372 项，0 失败、0 跳过**。122 对设备录件逐项相同且与冻结桌面预期对照；Anthropic 随原始仪器日志。APK 组 SHA-256 `882a0dd9f5664f1b1de60fde394a6f74d01d67a0e741739b45f8901da581bb52`，用例清单 `519a7ffab91d14ef66b019211cca8aaacba0ed17de224eff1c01043593d08203`。安装读回及卸载核验通过，不改正式应用与 ADB 反向映射。
- **主机复跑**：离线质量门禁、release Kotlin 编译、五套冻结桌面样本复算均通过。App JVM 319 项通过，3 项既有桌面备份夹具未配置而跳过；供应商 API 5、backend 38、data debug/release 各 209，聊天 API/backend/data 6/14/17；网络补测后 26 项（含 2 项 407 HTTP/SSE 脱敏）。前两轮启动框架超时未计入通过；复用系统启动的真实 MainActivity，改验实际 HTTP Host，并补齐传输层的 407 分类，最终重跑所有双机用例。
- **最终回执**：[证据索引](evidence/logs-index-s3-04-08-dual-device-20261128.json)含 375 项，归档 SHA-256 `daeee86f99dce1c2e8b784e8af0bb9616f96dac11e20426151eb34df47f5394f`；源码基线 `0a367cde96a54baae24af9ae40d04113289d2aa0` 仅为构建时 HEAD，被测工作树以归档的输入哈希 `cc2ed44ae38ae6be7c0193b66ff2d5a7d6279387888af7665926c7cf3e5ee5a6` 为准。[正式回执](../config/stages/s3-progress.json)已补 S3.04 双机证据并签收 S3.05–S3.08；下一单元标记为 S3.09，未开工，S3.G 仍未签收。

## 2026-11-28T20:17:34+08:00 — S3.08 代理主机补验确认

- 代理补测文件在双机封存之后增加了两条网络日志首阶段断言；使用最终测试源码重新运行网络 JVM 全套，26 项通过、0 失败或跳过。[主机补验索引](evidence/logs-index-s3-08-proxy-host-20261128.json)收录最终源码校验和与用例摘要。生产代码、正式双机 APK 和已有证据不变。

## 2026-11-29T22:27:09+08:00 — 补齐 S3.05–S3.08 本地提交并正式签收 S3.09

- 按 S3.04–S3.08 已验收源码与证据恢复本地实现历史：S3.05 `349595e83b0e`，S3.06 `27b8e3c960ee`，S3.07 `2df3a8ff4a8c`，S3.08 `4eac16ec6f15`。累计源码与已发布的 S3.08 快照一致，2,081 份非文档/配置输入与双机清单及代理主机补验逐项匹配；保留原双机签收时间，不把构建时的旧 HEAD 写成实现提交。
- S3.09 实现提交 `6eccd94eae87cdf43d7e2d254bce43f47fb7c08a` 仅包含 SSE 帧边界、断流中断落盘与对应回归的 23 个文件，全部与已受测输入字节一致。实际应用流在缺终态或响应体断开时保留部分正文、标记 `INTERRUPTED`，不产生成功事实；HTTP 拒绝、坏帧和用户取消仍独立处理。iPA2475、V2232A 各 23 项实际通过、0 失败或跳过，各另验证 1 次强停后重开；未计被强停的写入方法。两机 APK 组 `80979c6b958bae3998b1eb642fa66aec683bc534a41d0aca0120f8624bb14ea1`、用例总清单 `9f2f333a1806e0f98c54c76b07add57d6a14fa41eb0a66a9428932640f0bec9f`，最终复验为按存档证据取证，本轮未重装或重跑真机。
- 在仅含已验收实现的独立工作树复验：`qualityGate`、App release Kotlin 和 App/聊天数据模块仪器测试源码编译通过；相关 JVM 897 项通过、3 项既有桌面备份夹具未配置跳过；仓库 105 项、286 个冻结输入和五套供应商 oracle 通过。[S3.09 签收证据](evidence/logs-index-s3-09-signoff-20261129.json)只索引本单元设备证据与本轮主机验证（归档 SHA-256 `777e359e43c02508f94a5de6a3ebe29d91ed06dd1aee70037266c10504d8fd3f`）。[S3 回执](../config/stages/s3-progress.json)正式推进至 S3.10；S3.10–S3.14 的隔离实现未合入，S3.G 未签收。

## 2026-11-29T23:46:47+08:00 — S3.10 正式接线与 iPA2475 平板复验（待手机）

- 在从 `4be71f6` 建立的 `integrate/s3-10` 工作树接入 S3.10：实现提交 `18a5acc`，受测候选（含最终仪器夹具）`351fa8dec8dc20d0ec2dedb7eb4820de42cbea71`。复用冻结桌面 `host/plugins/chat-pipeline/src/llm-adapter.ts` 与 `incremental-persistence.ts` 的可见段顺序/按 ID 更新，以及 Operit `OpenAIProvider.kt::processToolCallChunk` 的按槽分片；不采用整请求重试或文本前缀去重。共享 SSE 按显式 ID、类型及载荷过滤同一响应内重投，保留合法重复；正文/思考按本地序号和稳定 ID 写入原 `chat_v2`，旧 anchor 不变，工具声明不变成执行结果。未改共享 SQL/schema，未引入上游续传。
- `qualityGate`、release Kotlin、App 与聊天数据仪器源码编译、隔离 ARM64 双 APK 构建通过；主机 JVM 687 通过、3 项既有桌面夹具按原条件跳过，仓库 105 项、286 份冻结输入及五套供应商 oracle 通过。原平板首轮有一项 Responses 夹具未声明能力而在正式路由校验处拒绝；保留红测记录，修正的是夹具，不改产品校验或原预期。
- iPA2475（Android 16 / API 36，`arm64-v8a`），最终候选同轮 17 项通过、0 失败、0 跳过（S3.10 专项 7、旧任务回归 5、协议接线回归 5）。另实跑真实强停→新 PID 重开：部分正文及思考块均保留、标错、中断无成功事实；强停的写入方法单列流程证据。两轮安装读回一致，验后两隔离包均卸载，正式 App、数据、ADB reverse 未动。**未运行手机**。
- [平板证据索引](evidence/logs-index-s3-10-ipa2475-20261129.json)（22 项，归档 `03a3af67b2ebfd2ddde118217d3b26a63b88c4152016bfcb3bf2b50ee96ed536`）；APK 组 `ef4906c637af1b051017911e6f67a375253442c0f8423468f1f5b379f5830520`，17 项清单 `ac3a45a3c9974e3555824953ef59523dfd54212591f069b172ea39727c3b402c`，手机复跑归档 `d115a29f3003a66eae0dab3f7c0da78fef0008273df88146f17018d069d81e1b`。保留同一字节等待 V2232A 复验；未合入本地 `main`、推送或写 `accepted`，回执 `next` 仍 S3.10；S3.11–S3.14 候选未包括在内。

## 2026-11-29T23:57:20+08:00 — V2232A 同包复验与 S3.10 正式签收

- 手机使用平板封存的两份 ARM64 隔离 APK 原字节，未重建、未使用线上供应商。V2232A（Android 16 / API 36）完成正式四协议/任务块专项 7 项、既有任务回归 5 项、供应商接线回归 5 项：**17 通过、0 失败、0 跳过**。与 iPA2475 按原始事件逐个核对，双机合计 34 项。两台各另有 1 次真实强停后新进程重开通过：正文与思考块及顺序保留、状态 `INTERRUPTED`、没有成功事实；写入端刻意被强停不计为通过。安装读回两份 APK SHA-256 逐一一致，两份隔离包清理完成；正式 App、用户数据、ADB reverse 及系统设置未改。
- 对照 S3.10 原卡：稳定块 ID、四族增量顺序、工具参数分片、合法重复与同一响应显式 ID 重投皆通过；工具声明不成为结果。没有上游跨请求续传、工具执行、线上供应商或跨端同步结论。实现提交 `18a5accf05badafc4bdc90cf6096550b38280299`、受测提交 `351fa8dec8dc20d0ec2dedb7eb4820de42cbea71`（只比实现增加仪器夹具修订）、输入清单 `97f54b1db4a7153413c313c561dd8fa2401ade15e3259c26024eaa682ac5a95a`、APK 组 `ef4906c637af1b051017911e6f67a375253442c0f8423468f1f5b379f5830520`、方法清单 `ac3a45a3c9974e3555824953ef59523dfd54212591f069b172ea39727c3b402c` 已对齐。相关 JVM 687 项通过、3 项既有桌面备份夹具按原条件跳过，仓库 105 项及质量门禁通过。
- [平板证据](evidence/logs-index-s3-10-ipa2475-20261129.json)（22 项）和 [手机及双机对照证据](evidence/logs-index-s3-10-v2232a-20261129.json)（14 项，归档 `3b2184a39545913b08cc7c7822acc7bd79cde2b4309ab150d76912b578d586e6`）已复算。[阶段回执](../config/stages/s3-progress.json)签收 S3.10，下一单元 S3.11，S3.G 未签。旧候选、规则修订与原始测试日志不随本单元集成。


## 2026-11-30T00:48:01+08:00 — S3.11 正式接线与平板红测

- 以 S3.10 已签收的 `07976b0ea98a494528f36f2dc8ee90207a87d1a9` 建 `integrate/s3-11` 工作树；当前只写聊天 API / backend / data、App 正式装配和本单元验收，不动共享迁移、同步、正式 App 或后继候选。iPA2475（API 36、ARM64）是本轮唯一测试设备，手机等最终同字节包。阶段回执仍为 S3.11。
- 主线程复查冻结 `token-budget.ts` 的码点权重及 `tool-loop.ts` 的输入序列化、`budget.ts` 的上限／恢复、`llm-usage-repo.ts` 的日汇总，并对照 Operit `TokenTrackingAIService.kt`、`TokenCostCalculator.kt` 的统计分桶。冻结桌面不算价格或限制金额，Android 按调用方显式价格估算，不引入默认费率。金额与模型调用轮数只存本机扩展；共享 `budget_snapshots` 保留桌面三维 JSON，原 `llm_usage_logs` 写入及 `llm_usage_daily` 派生边界不改。
- 基线仓库验证与 105 项 Node 测试通过。旧生产代码搭配新仪器测试，在平板复现：部分用量和完全缺用量均漏账；同一根限一轮仍发出第二次请求；配置明确费率但入账费用为 NULL。两份基线对照包读回匹配，测试后只移除此次隔离包，正式应用与 ADB reverse 不变。上述为预期失败，不计实机通过。

## 2026-11-30T01:36:49+08:00 — S3.11 平板签收（手机待复验）

- 正式单轮任务用同一聊天库事务保存归一后的来源、终态和已用预算，再由既有用量消费者按任务／代际将账本行幂等写到共享库；日汇总复用冻结 UTC 查询。完整与可精确补全的上报标为 `api`，只有缺失分项才估算为 `mixed` 或 `heuristic`。已有缓存测量保留真实零，未知不改写。预算在发请求前检查；明确配置费率时才估算费用，金额和轮数只在本机保存；三维快照仍符合冻结 `budget_snapshots` 格式。
- `qualityGate`、release Kotlin、隔离 ARM64 App 和仪器包通过；相关 9 模块 JVM 804 项通过、3 项既有备份互操作夹具缺省跳过，仓库 105 项、冻结输入 286 个、五组供应商协议对拍通过。最终 iPA2475 上 29 个常规方法及 1 个独立强停重开方法通过、0 失败、0 跳过。真实回环覆盖成功、失败、取消、拒绝不发包、只读日汇总与回放不重复；有上报的错误行保留缓存读写。另一 PID 重开后保留预算，增大请求的上限无法重置；流中强停后读回部分正文与思考，不伪造成功事实。强停的写入端不计通过。
- 实现提交 `af6d53afabd1f8d5db921385ed33439a5b52856c` 的树 `000b54c9509af0f6e1f1e910a8ddcf5639c9b725` 与 APK 构建输入树一致；测试脚本里的 `07976b0` 仅是当时的 HEAD 基线。[平板归档索引](evidence/logs-index-s3-11-ipa2475-20261130.json) 72 项已逐一校验；安装读回、方法清单、进程证据及手机回放包摘要以 [S3 回执](../config/stages/s3-progress.json) 的 `tabletSignoffs` 为准。仅操作后缀 `.s2device` 的隔离包，正式 App 状态与 ADB reverse 未改。
- 本回执只在平板范围签收 S3.11，后继平板候选沿该提交在隔离验收分支顺序推进；手机必须复跑封存原字节，未把 `units`、双机 `next` 或 S3.G 提前推进，未合入私有 `main` 或推送。各次手机包保留为 `phone-replay.tar.gz`；在仓库外解包后，`LC_ALL=C.UTF-8 node logs/run-tablet-phone-matrix.mjs --serial <USB串号> --model V2232A --candidate candidate --output <新外置目录>`。

## 2026-11-30T02:01:04+08:00 — S3.12 平板签收（手机待复验）

- `integrate/s3-12` 从 S3.11 平板回执 `303f12d` 继续，主线程复核冻结桌面 `execute.ts`、`history-loader.ts`、`repository/compactions.ts`、`prompt-builder.ts`、`context.ts` 及 Operit `AIMessageManager.kt` 的历史与裁剪边界。稳定提示从锁定桌面 `PromptBuilder` 生成原字节，Android 不声明未接入的渲染或执行能力。运行事实一次冻结；本轮查询 → 运行事实 → 按序资源 → 有界、转义的已有记忆片段。记忆检索与摘要生成仍由 S3.24 交付，不凭空制造检索结果。
- 普通模型聊天和配置式供应商入口共用上下文编译，旧无模型 SSE 保持原协议。持久消息与活跃摘要在同一 SQLite 快照取得；显式指向、遗留空指针、跨会话、删除与缺失按冻结规则。裁剪只写请求投影；保留 MIME、有效工具身份和同目标私有回放，剔除本轮重复、未执行工具与失效摘要。超预算在发请求前返回；取消不发布编译结果。用量缺报时采用实际编译输入估算，不把它标成 API 用量。
- 平板旧候选复现正式请求遗漏活跃摘要，新候选以 iPA2475 实跑 35 个常规方法及 1 个独立强停重开方法，0 失败、0 跳过（6 个 S3.12 专项，其余累计回归）。正式 HTTP 观察到有序摘要、历史、资源、记忆及运行事实，持久原文未改；超预算零网络、无会话写入。另证 SQLite 重开、工具配对、图片裁剪保全、边界与真实取消。没有线上供应商或手机测试。
- 实现提交 `fa0aabedea93d7e725581fd87d96d5a7ac025278` 的树 `84dafb3128164f8625f53ee4192db60febfa7790` 与受测源码一致；`303f12d` 仅为构建时 HEAD 基线。质量门禁、release Kotlin、隔离 ARM64 双 APK、相关 9 模块 JVM 816 项（3 项既有备份夹具跳过）、105 仓库测试、286 个冻结输入及 4 组上下文 oracle 通过。[平板证据索引](evidence/logs-index-s3-12-ipa2475-20261130.json) 60 项及手机同包 SHA-256 已复算。回执仅推进平板候选到 S3.13，双机进度仍待手机，未合入 `main`、未发布。

## 2026-11-30T02:53:13+08:00 — S3.13 平板签收（手机待复验）

- 从 S3.12 平板签收 `ff48a63` 建 `integrate/s3-13`。对照冻结 `execute.ts` / `deepseek-documents.ts` 的持久引用与上传归属、`llm/src/deepseek_files.ts` 的官方目标、purpose 与可取消 multipart，及 Operit `ClaudeProvider.kt` / `GeminiProvider.kt` 的内联编码。Android 复用工作台草稿、资源库、PDFium `PdfSession` 和已接入的上下文／供应商端口，不改共享迁移或同步 wire。
- 聊天草稿只保存资源 ID、附件 ID、SHA-256 等元数据；系统文件选择结果只作为导入流，正式发送前重新验证可读性、格式、能力和总预算。有效资源在原路径保留，并按冻结 `active/chat_attachments/<id>/<sha256>` 写入已核验的快照，与 `chat_v2_attachments` 和消息引用可靠关联。文字／PDF 本地提取，图像/音频实写协议部件；文件上传须显式启用且命中精确官方 DeepSeek Flash Responses 配置，未发往真实供应商。冻结跨端验收仍归 S3.28；不把设备内回环写成跨端。
- iPA2475 最终隔离候选 **51 个常规方法 + 1 次强停后新进程重开通过，0 失败、0 跳过**，其中 16 个 S3.13 真机方法。正式草稿确实发送文本、PDFium 提取内容、PNG、WAV，并在真实 SQLite 读到引用；坏图及超限零网络，发送中取消、PDF 页间取消、上传取消和回环拒绝时原资源与草稿保全。前轮夹具复用面板导致错误计数，以及休眠中途中断回归，均保留且不计通过。重跑只唤醒平板及切隔离包到前台，未改系统电源设置；正式应用和 ADB reverse 不变。
- `qualityGate`、release Kotlin、隔离双 APK、相关十模块 JVM 900 项（3 项既有备份夹具跳过）、105 仓库测试、286 个冻结输入和五组供应商 oracle 通过。实现 `5c08f7a118483ea64f69ef2533ea3fe735133b3b` 的源码树与实际候选相符，原脚本记录的 `ff48a63` 仅为构建基线。[平板索引](evidence/logs-index-s3-13-ipa2475-20261130.json) 含 85 项，手机同包已封存校验。只登记平板范围；双机请求队列、正式 `main` 和 S3.G 均不推进，下一平板单元 S3.14。


## 2026-11-30T03:45:11+08:00 — S3.14 平板签收（手机待复验）

- 从 S3.13 平板回执 `52d8868` 继续，核对 `S3.02`、`S3.13`、`S2.G`。主线程复核冻结桌面 `host/platform/native/tokenizer/core.ts`、`src/utils/apiCapabilityEngine.ts`、`src/utils/modelCapabilities.ts` 和 `scripts/model-capability-registry.json`。Android 用锁定 `tiktoken@1.0.22` 的 `cl100k_base` / `o200k_base` 表，保持 8,000 个码点以上按头／中／尾三段采样（每段 2,000 码点，1.1 安全系数）；Operit `app/src/main/java/com/ai/assistance/operit/util/ChatUtils.kt` 的权重法只作对照。离线词表对拍 55 组；目录固定版 `2026-10-05` 的 209 条记录和 42 条规则逐项复算。
- 普通模型聊天和已配置供应商入口共用目录、上下文计数及请求预算。已确认的窗口按实际大小生效；仅规则或默认推断不放行未知模型，用户确认绑定地址、模型与媒体声明。输入预算扣除输出预留及安全余量，显式上限不得超过剩余容量；当前附件图像按原有每张 8,192 的保守估值计入。发送使用实际输出上限，旧无模型 SSE 不改。上下文日志带关联号、耗时和 `precise` / `sampled` / `heuristic` 文本来源，共享用量账本不把这些值标成 `api`。
- iPA2475（Android 16 / API 36，`arm64-v8a`）最终候选 **62 个常规方法 + 1 次强停后新进程重开通过，0 失败、0 跳过**。包括 9 项 S3.14 专项、2 项真实 Playground 及原 51 项累计回归。正式回环验证已登记模型发包及实际输出字段、未知模型确认后发送和草稿重读、目标变更不复用确认、超限零请求，以及同一长文本在 2,400 / 3,800 token 两侧的拒绝／放行。日志分别观测到采样拒绝、采样通过、短文本词表计数和不匹配词表的启发式计数。首轮锁屏遮挡及两次夹具错误留档且不计通过；最终仅临时收起非口令锁屏、使用既有 Responses 回环，未改设置或扩大供应商装配。实测两份 APK 读回一致，验后卸载隔离包，正式应用和 ADB reverse 不变。
- 产品实现提交 `508592fdcf391a127121e390c1b0a87d35969312`；受测源码提交 `2c275b0ebcc001ddce06844dea9a51bc8e818efa`（后两次提交只改仪器夹具）对应树 `c158cb894657f08265b33910d7fac716544240d9`，生产 APK 自实现提交以来字节未变。`qualityGate`、release Kotlin、隔离 ARM64 双 APK、十模块 JVM 924 项（0 失败、3 项既有桌面备份夹具跳过）、仓库 105 项、286 个冻结输入及五组供应商 oracle 均通过。[平板证据索引](evidence/logs-index-s3-14-ipa2475-20261130.json) 125 项，APK 和矩阵摘要见 [S3 回执](../config/stages/s3-progress.json)。
- S3.11–S3.14 的平板回执齐全；四份 `phone-replay.tar.gz` 分别封存在相应外置证据目录。V2232A 按各包原 APK 字节及对应矩阵复跑，不能用最后一轮替代前三轮。运行前解锁手机；仅隔离安装及回环测试。双机 `next` 仍是 S3.11，S3.G 未签收，未合入 `main`、推送或发布。


## 2026-11-30T03:58:27+08:00 — S3.11 双机签收

- V2232A（API 36，ARM64，ADB UID 2000）安装 iPA2475 封存的两份 APK 原字节，逐项重跑相同矩阵。两机各 29 个常规方法及 1 次真实强停后新进程重开通过，各自 0 失败、0 跳过；被强停的写入端不计为通过。正式任务覆盖完成、取消与 HTTP 拒绝，缺用量和缓存读写按规则归账，日汇总与冻结查询一致；费用和轮数在发包前拦截，预算在新进程重开后不能通过提高限额重置。
- [平板索引](evidence/logs-index-s3-11-ipa2475-20261130.json)与[手机索引](evidence/logs-index-s3-11-v2232a-20261130.json)均重新核验，手机归档 38 项。逐项匹配两机的 APK 安装读回、用例名称和终态；实现提交 `af6d53afabd1f8d5db921385ed33439a5b52856c`，受测源码 `af6d53afabd1f8d5db921385ed33439a5b52856c`，实际候选与摘要见 [阶段回执](../config/stages/s3-progress.json)。仅操作隔离包，验后卸载；正式应用、数据与 ADB reverse 保持不变。
- 按同一候选已通过的主机门禁和本轮手机证据正式签收 S3.11，下一单元 `S3.12`；S3.G 仍未签收。


## 2026-11-30T04:03:07+08:00 — S3.12 双机签收

- V2232A（API 36，ARM64，ADB UID 2000）安装 iPA2475 封存的两份 APK 原字节，逐项重跑相同矩阵。两机各 35 个常规方法及 1 次真实强停后新进程重开通过，各自 0 失败、0 跳过；被强停的写入端不计为通过。正式回环收到按序编译的摘要、历史、工具、资源与记忆片段；超上限零请求，SQLite 重开、图片裁剪、工具回放和取消保留原始持久记录。
- [平板索引](evidence/logs-index-s3-12-ipa2475-20261130.json)与[手机索引](evidence/logs-index-s3-12-v2232a-20261130.json)均重新核验，手机归档 44 项。逐项匹配两机的 APK 安装读回、用例名称和终态；实现提交 `fa0aabedea93d7e725581fd87d96d5a7ac025278`，受测源码 `fa0aabedea93d7e725581fd87d96d5a7ac025278`，实际候选与摘要见 [阶段回执](../config/stages/s3-progress.json)。仅操作隔离包，验后卸载；正式应用、数据与 ADB reverse 保持不变。
- 按同一候选已通过的主机门禁和本轮手机证据正式签收 S3.12，下一单元 `S3.13`；S3.G 仍未签收。


## 2026-11-30T04:06:51+08:00 — S3.13 双机签收

- V2232A（API 36，ARM64，ADB UID 2000）安装 iPA2475 封存的两份 APK 原字节，逐项重跑相同矩阵。两机各 51 个常规方法及 1 次真实强停后新进程重开通过，各自 0 失败、0 跳过；被强停的写入端不计为通过。真实草稿发送文本、PDFium 文本、PNG 与 WAV，SQLite 写入可追踪的哈希引用。损坏、超限、取消和回环上传失败时保持原资源及草稿；不向真实供应商上传。
- [平板索引](evidence/logs-index-s3-13-ipa2475-20261130.json)与[手机索引](evidence/logs-index-s3-13-v2232a-20261130.json)均重新核验，手机归档 60 项。逐项匹配两机的 APK 安装读回、用例名称和终态；实现提交 `5c08f7a118483ea64f69ef2533ea3fe735133b3b`，受测源码 `5c08f7a118483ea64f69ef2533ea3fe735133b3b`，实际候选与摘要见 [阶段回执](../config/stages/s3-progress.json)。仅操作隔离包，验后卸载；正式应用、数据与 ADB reverse 保持不变。
- 按同一候选已通过的主机门禁和本轮手机证据正式签收 S3.13，下一单元 `S3.14`；S3.G 仍未签收。


## 2026-11-30T04:11:33+08:00 — S3.14 双机签收

- V2232A（API 36，ARM64，ADB UID 2000）安装 iPA2475 封存的两份 APK 原字节，逐项重跑相同矩阵。两机各 62 个常规方法及 1 次真实强停后新进程重开通过，各自 0 失败、0 跳过；被强停的写入端不计为通过。真实 Playground、两套词表、目录版本及正式发送通过；未知模型需确认、已登记模型可发、目标变更不能沿用确认。窗外零请求，在上限以内按原协议发送；诊断观测到 `heuristic`、`sampled`、`precise`，均不冒充 API 用量。
- [平板索引](evidence/logs-index-s3-14-ipa2475-20261130.json)与[手机索引](evidence/logs-index-s3-14-v2232a-20261130.json)均重新核验，手机归档 71 项。逐项匹配两机的 APK 安装读回、用例名称和终态；实现提交 `508592fdcf391a127121e390c1b0a87d35969312`，受测源码 `2c275b0ebcc001ddce06844dea9a51bc8e818efa`，实际候选与摘要见 [阶段回执](../config/stages/s3-progress.json)。仅操作隔离包，验后卸载；正式应用、数据与 ADB reverse 保持不变。
- 按同一候选已通过的主机门禁和本轮手机证据正式签收 S3.14，下一单元 `S3.15`；S3.G 仍未签收。
- 公开源码随附 [tiktoken MIT 许可](licenses/tiktoken-MIT.txt)，逐字节取自锁定 npm 版本对应的 [上游标签](https://github.com/dqbd/tiktoken/blob/55725574fa6021eaa770cb0cc7d3f025afd82528/LICENSE)；只增加文档，不改两机受测的 APK 或词表。


## 2026-11-30T12:55:32+08:00 — S3.15 开工

- 现行 `S3.15/implementation` 无单列历史场景；`S3.10`、串行前置 `S3.14`、`S2.G` 均已签收。从 `5c07f4a3a0507b290f229766b13f1f6f49f7ee1f` 建 `integrate/s3-15` 独立工作树。本轮写入聊天 API/backend/data、App 运行时接线、相关本机测试与交接；不改变共享迁移、同步 wire，不运行安卓实机，不合并或推送。
- 主线程核对来源锁的两处 HEAD/tree。冻结桌面 `host/plugins/chat/src/{session-branch,variant-actions,variant-retry,retry-actions,variant-context}.ts`、`repository/{messages,compactions,session-state}.ts` 与 `host/plugins/chat-pipeline/src/{variant-run,variant-run-persist,history-loader,history-replay}.ts` 定义稳定助手/变体身份、独立取消、active 指针与重试替换。`tests/{branch,variants,retry-commands,b12-cancel-preparation}.test.ts` 覆盖复制编号、只读/错误场景、保留前缀和取消窗口。分支保全旧会话并复制到截点（含）；编辑原用户消息后删除尾部，普通重试重用助手 ID，变体重试只换目标变体块。Operit `ChatHistoryManager.kt::createBranch/deleteMessageVariant`、`MessageProcessingDelegate.kt::regenerateAiMessageVariant/cancelMessageInternal` 说明 Room 按聊天/时间和索引管理变体、取消以回合为边界；只借鉴生命周期隔离，不替换桌面 ID、块和摘要合同。
- 实现用现有 `chat_v2` 与冻结 JSON，SQLite 负责同事务复核读取版本和落盘，聊天用例负责写入意图；任务账本负责幂等和运行所有权，独立变体复用 S3.10 有序块、现有供应商路由及上下文。S3.15 交付操作端口，完整聊天页面归 S3.27。计划以冻结桌面测试、真实文件型 SQLite 事务/重开、应用任务与回环模型调用验证；不将本机检查写成双机签收。


## 2026-11-30T14:56:47+08:00 — S3.15 实现与本机验证（待真机）

- `ChatConversationPorts` 由 App 运行时提供历史快照、分支、变体切换/删除，以及发送、编辑、整轮/单个/批量变体重试和取消；完整聊天页面仍归 S3.27。聊天用例决定 `active_variant_id` 和回卷策略，SQLite 在写事务内复核快照版本；分支复制到指定消息（含），重映射消息、块、变体和关联附件行 ID，保留源会话、回放列及可用的活跃摘要边界，不复制会话草稿或本机执行任务。附件行共享已存资源路径，不重复制作资产字节。编辑保留用户消息 ID 并截断后续，整轮重试复用助手 ID，变体重试仅重置目标变体和其过期回放数据；兄弟变体、未识别的元数据及不应回卷的后续消息保留。
- `chat.conversation_turn` 由已有应用任务账本管理。每个变体有独立取消域和持久终态，重用 S3.10 块顺序、正式供应商解析与上下文编译。一次改写的消息和附件关联同事务提交；供应商上传在版本校验与变体启动后进行。以会话和请求键实现幂等，账本只记录标识与指纹；同键重提读回原任务，不重复发请求、回卷或入账。中断不自动重发，不捏造成功回执。变体状态保存在原 `variants_json`，本机运行关联和用量队列用 `__android_*` 表；共享 schema 与同步 wire 未变。
- 最终候选的离线 `qualityGate`、`:app:assembleDebug`、`:app:assembleDebugAndroidTest`、`:app:compileReleaseKotlin` 和相关 12 模块 JVM 通过：**996 通过、0 失败、3 项既有桌面备份夹具未配置跳过**。仓库检查、105 项仓库测试、286 个冻结输入、五套协议和词表目录对拍通过；冻结桌面直接运行 61 项通过。JVM 用真实迁移的 SQLite 文件和本机 HTTP 回环验证独立取消且对端断开、回卷与事务回滚、摘要及引用复制、过期版本拒绝、重开后重提零发包、变体用量不重复写、聊天取消不影响其他任务类型。debug APK 的签名、ABI 和 16 KiB 对齐通过静态校验；构建仪器测试包不等于运行仪器用例。
- [本机证据索引](evidence/logs-index-s3-15-local-20261130.json) 14 项已复验，归档 SHA-256 `ce716519e3ef167967a8b85781e562bc20f36644719f93ff1e60143591be8b7d`；APK 原字节另在该归档目录 `apks/`。索引中的 `5c07f4a` 是基线，不是实现提交；本机受测工作树由归档内 47 份源码、测试及构建配置的变更输入清单固定，清单 SHA-256 `5ac60ddba7deaaae40d1ad9642e05d517a35ccfaacae83e1b7e0ffc75d3b32df`。改动保留在 `integrate/s3-15`，未提交、合并或推送。未连接安卓设备；[S3 回执](../config/stages/s3-progress.json)仍指向 S3.15，未写正式签收，覆盖边界见[测试局限](test-limitations.md)。



## 2026-12-01T16:12:46+08:00 — S3.15 双机正式签收

- V2232A（Android 16/API 36、ARM64、ADB UID `2000`）原字节复跑 iPA2475 的两份隔离 APK。两机各通过 **13 个常规方法、1 个新进程读回方法，0 失败、0 跳过**。四个专项通过正式 `DstuApplication.chatConversation()`、Android SQLite 和设备内 HTTPS，核对独立变体取消、同键不重发或重复入账、分支 ID 与父链、编辑回卷、选择/删除 OCC 和单/批变体重试。按冻结桌面 `e6b2657:host/plugins/chat-pipeline/src/history-loader.ts:208–232`、`variant-run-single.ts:153–178`，变体重试保留其他会话轮次，排除目标助手及历史里的原用户，再把原提问作为当前用户发一次；不做整轮回卷。
- 强停前 Android SQLite 已见首块且任务仍 `RUNNING`；不同 PID 重开读到 `INTERRUPTED`、部分内容仍在、无成功事实、同键重提零请求。故意强停的写入端不计通过。手机首次安装读回通过但仪器超时，见[首次尝试](evidence/logs-index-s3-15-v2232a-first-attempt-20261201.json)。同包复验直接读到隔离进程 `frozen=1`，启动隔离 `MainActivity` 后同一 PID 的值恢复为 `0`，首项通过；没有修改系统冻结设置、Root、Shizuku 或系统证书。复跑结束只卸载本次两个隔离包，正式应用包状态和 ADB reverse 不变。
- [本机索引](evidence/logs-index-s3-15-local-20261130.json) 的 47 个实测变更输入逐字节对应实现提交 `22918cbad536e6d3f9da10ef8afe84517f8fc574`。同一实现树和 11 件隔离测试输入固定在 2,528 件构建输入清单中。逐项核对两机的 APK 安装读回、矩阵和原始仪器终态；[平板索引](evidence/logs-index-s3-15-ipa2475-20261201.json) 31 项，[手机索引](evidence/logs-index-s3-15-v2232a-20261201.json) 27 项。复跑包与测试源码补片沿用平板封存件；TLS 信任只针对隔离构建中的 `127.0.0.1` 合成证书。
- 正式签收登记在 `signoff/s3-15-18` 的 [S3 回执](../config/stages/s3-progress.json)，下一单元 `S3.16`；S3.G 仍未签收。未合入 `main`，未推送或发布。


## 2026-12-01T17:01:46+08:00 — S3.16 双机正式签收

- 从 S3.15 签收提交 `c495a5b` 继续；`S3.12`、串行 `S3.15` 与 `S2.G` 均已签收。主线程核对冻结桌面 `e6b2657:host/kernel/agent-tool-descriptors.ts` 的描述元数据与 `host/plugins/agent-skills/src/tools/executor-registry.ts::AgentToolExecutorRegistry` 的执行器注册，及 Operit `7a39941:AIToolHandler.kt` 的登记、注销和描述生成处理。Android 将描述和执行分开，保留严格的同名拒绝；不复制覆盖注册或将历史清单列为现有能力。S0 工具映射复算 129 行、127 项、17 个明确的交付单元；后续工具仍随所属单元交付。
- `DstuApplication.runtime()` 的运行时装配持有唯一的 `ToolRegistry`，只公开不可降型为注册表的 `ToolCatalog`；仅登记已有的 `builtin-script_add` / `builtin-script_echo`，描述不授予执行权限。缺入口的旧候选使 JVM 契约断言失败；初次接线的第八个构造参数被 Detekt 拦下，移入现有装配生命周期后，未调阈值即通过 `qualityGate`、release Kotlin、120 项仓库测试和 286 个冻结输入。受影响模块 JVM **653 通过、0 失败，3 项既有桌面备份夹具跳过**；部分 Gradle 测试任务复用缓存。[本机索引](evidence/logs-index-s3-16-formal-local-20261201.json)保留前后证据。
- iPA2475 与 V2232A 用同一对新隔离 APK 各完成 **3 项、0 失败、0 跳过**。正式运行时验证目录身份、只读边界、策略、版本、schema 和未知项；另外两项独立验证纯 handler 的 JSON/整数边界、不合法入参/溢出和注册冲突，不记作正式分派。安装读回和矩阵逐项一致，验后清理隔离包，未更改正式 App、用户数据、ADB reverse 或系统设置。受测树对应实现 `c2a5c5676816beb014d0cc0d51bd1094f6092d93`；[平板索引](evidence/logs-index-s3-16-formal-ipa2475-20261201.json)、[手机索引](evidence/logs-index-s3-16-formal-v2232a-20261201.json)各 6 项，重放摘要见 [S3 回执](../config/stages/s3-progress.json)。
- 下一单元 `S3.17`；S3.G 未签收。本条签收在 `signoff/s3-16-formal`，尚未合入 `main`、推送或发布。


## 2026-12-01T17:16:05+08:00 — S3.17 正式接线开工

- `S3.16`、`S2.26` 和 `S2.G` 均已签收，从 `0a43bdb` 建 `signoff/s3-17-formal` 独立工作树；移植已有分派/账本与预算修订 `fe73c59`、`63eacde`。主线程复核桌面 `e6b2657:host/kernel/plugin-agent-tools.ts:96–148`、`host/plugins/agent-skills/src/tools/{plugin-tool-executor,external-data-taint,connector-executor}.ts` 及 `host/plugins/chat-pipeline/src/approval-gate.ts:223–248`，保持精确活跃贡献、外部数据与高敏再批准、原序列化预览和幂等申请。Operit `7a39941:app/src/main/java/com/ai/assistance/operit/ui/permissions/ToolPermissionSystem.kt:192–260` 仅对照等待、取消与超时；唯一实际审批仍是已签收的 Broker，不复制浮层或记住批准。
- 正式 App owner 将共用 S3.16 目录/handler、S3.17 Dispatcher 与原 SQLite Broker，为 chat 工具边界、真实 S1 QuickJS 和受信插件贡献提供统一执行入口；不改共享 schema、同步 wire、用户界面、插件加载器或接入实际外部副作用。自动模型续轮归 S3.18。验证将覆盖旧分派矩阵、正式入口与原脚本回归；双机同一新候选才可签收。


## 2026-12-01T18:10:14+08:00 — S3.17 双机正式签收

- 正式 `DstuApplication.runtime()` 的 `MainRuntimeTools` 与现有 App SQLite `CapabilityBroker` 共用同一工具登记和分派。S1 的 `script.ptc_minimal` 改经真实 QuickJS、工具参数与输出预算、APP 实测 UID、每次审批后分派；旧直调路由已移除，保留原脚本结果、账本、取消与重开。聊天工具端口和合成插件贡献以同一父任务持有门禁及同轮污点。插件登记只允许精确 owner、APP、MEDIUM/HIGH、外部来源；准备与执行前都复查信任，不能当普通聊天或脚本工具冒名调用。真实插件加载与自动模型续轮不在本条签收范围。
- 每台 **28 项（S3.16 目录回归 3 项、S3.17 及脚本回归 25 项），0 失败、0 跳过**。正式 QuickJS 首次批准得到 `3`，第二次拒绝无输出或 `authorized`；真实 App 工具端口的合成外部结果保留数据边界，已预备的同轮 HIGH 调用获得新票，旧票不可重用，拒绝零执行。旧矩阵还验证审批过期/撤权零执行、已批准执行超时与取消收据、Connector 合成效果提交前落库、幂等不复做和未知状态不重放。Connector 共用冻结列，合成提交器只在测试源码；未接入实际外部插件或 Connector 服务。
- `qualityGate`、release Kotlin、120 项仓库测试、286 份冻结输入通过；适用 JVM 890 通过、0 失败，3 项既有备份夹具按原条件跳过，部分模块复用 Gradle 缓存。受测真实源码 `71e2e9756568051341efac2083db5a3bbe6ea24e`；[本机](evidence/logs-index-s3-17-formal-local-20261201.json) / [平板](evidence/logs-index-s3-17-formal-ipa2475-20261201.json) / [手机](evidence/logs-index-s3-17-formal-v2232a-20261201.json)归档分别 14/31/33 项，已逐条核验。手机 ADB 曾断开；平板跑完后确认无映射，再仅重启本机 ADB 服务恢复识别，未改设备设置。两机复跑同套 APK 并通过安装字节读回，验后清理隔离包，正式应用、用户数据、ADB reverse 均不变。
- 正式回执推进至 `S3.18`，S3.G 仍未签收；S3.17 暂留本地独立分支，未合入 `main`、推送或发布。


## 2026-12-01T18:39:31+08:00 — S3.18 正式接线开工

- 从 `07c454e` 的 S3.17 双机签收建 `signoff/s3-18-formal`，逐单元移植原本机续轮、分派互斥与完整产物实现；S2.G 已签收。主线程对照桌面 `e6b2657:host/plugins/chat-pipeline/src/{tool-loop.ts:632–685,parallel-exec.ts:50–78,history-replay.ts:37–69,replay-persistence.ts:41–47}` 的取消、有序窗口和原工具 ID，及 Operit `7a39941:OrderedToolResults.kt:15–43` 的同名结果归属，不采用其 XML。复用现有 APP 分派、Broker、聊天历史和附件流，不改共享表、同步或验收合同。
- 正式 `chatConversation()` 的工具续轮，以设备内无凭据回环观察：审批前没有工具结果或下一请求，原调用 ID/声明顺序一致，受控失效和取消不发下一请求。资源顺序和真实 VFS 完整字节已有独立轨道，保留旧矩阵并在新候选重跑；生产 Broker 仍维持每个父任务一次一票，不为测试解锁额外能力。本轮不接线上服务、不发布安装包。


## 2026-12-01T19:48:05+08:00 — S3.18 后端切片本机复验（未签收）

- `ChatGenerationExecution` 已把真实任务作用域传给每个变体，各变体共享父任务审批互斥但保留自己的流和首轮块 ID。`ToolLoop` 在准备之前检查整批声明，按原调用 ID 和顺序发布结果后才发下一模型请求。续轮和工具批存储尚未接入时直接拒绝，不静默放行。App transport 仍走旧的单轮调用，尚未启用正式工具续轮。
- 主线程从 `signoff/s3-18-formal` 当前工作树强制重跑 `:features:chat:backend:test` 和 App 的 `S318FormalWiringTest`，分别 **182/182** 和 **2/2** 通过，无失败或跳过。三项后端专项保留修复前的行为失败与修复后的通过证据，覆盖原 ID 与结果回填顺序、整批拒绝不执行、续轮拒绝不发包；不等同于审批、SQLite 或正式 App 实测。
- 工作仍留在原分支，未暂存或提交。下一步是 SQLite 的预算预占与有序结果事务、正式 App 供应商接线，再用同一候选完成原矩阵和新增正式场景的双机验证。`next=S3.18`，未签收、未合入 `main` 或推送。


## 2026-12-01T20:26:39+08:00 — S3.18 SQLite 持久化本机复验（未签收）

- 续轮只在原活动变体的 SQLite 事务内检查轮数、时间、token 和费用；比较时纳入已观察用量，预占不提前写用量或成本，终态沿原用量收据一次结算。工具调用按冻结余量整批预占，超限无部分执行。有序结果、原调用 ID、入参及有界输出写入现有 `mcp_tool` 列，和消息及变体块引用同事务提交；续轮文本另立块，不覆写前段或重复 `round_text`，不改共享 schema 和同步 wire。
- 主线程独立复跑 `qualityGate`、仓库 120 项、286 个冻结输入及相关 JVM：**623 通过、0 失败，3 项既有桌面备份夹具跳过**。5 项新增 SQLite 测试覆盖关库重开、第二行写入失败时整批回滚、已取消变体不能写、累计用量只结算一次和续轮/工具批预算拒绝。Detekt 首次定位到收集与生命周期职责混在同一方法；分开后，连同标准格式检查通过，未放宽门禁或测试。
- 以上仅是 `signoff/s3-18-formal` 的本机增量；正式 App transport 还未启用工具续轮，新增 Android 正式入口场景与双机同候选实跑待做。回执仍是 `next=S3.18`，未签收、未合入 `main`、未推送。


## 2026-12-01T21:06:11+08:00 — S3.18 正式聊天接线本机复验（未签收）

- `DstuApplication.chatConversation()` 的 transport 已接上原有 `ToolLoop`。聊天和脚本复用应用进程持有的同一 `MainRuntimeTools`、SQLite 任务账本及 Broker。每个变体拥有独立工具会话，共用同一父任务的审批互斥。仅已获认可且声明支持工具的模型广告对象参数工具 `builtin-script_add`；不广告 echo、插件或系统工具。不含工具的请求走原单轮路径。
- 新本机回环用例在旧 transport 上因首包没有工具清单而失败；接线后，真实供应商适配器、Broker 和 SQLite 显示两张票批准前只有首包且没有工具结果，续轮按 `call-A` / `call-B` 回填 `3` / `11`。读取到前后各自独立的可见内容和中间两条结果块；两轮用量为输入 16、输出 5、合计 21，来源 `api`，不重复记账。请求仅发送到本机回环，不读取凭据或调用外部服务。
- 主线程独立复跑 `qualityGate`、App release Kotlin 和 App JVM，**379 通过、0 失败，3 项既有桌面备份夹具跳过**。现有 Android 仪器源码编译通过，不等于运行。下一步移植原设备矩阵并新增正式入口用例，再以同一隔离 APK 双机实跑。`next=S3.18`、S3.G 未签收，本轮未合入或推送。


## 2026-12-01T22:14:40+08:00 — S3.18 平板验证通过，待手机复验

- 第一次平板验证的隔离包 `486b508` 前 40 项通过，第 41 项在正式聊天配置预检被拒，随后进程被冻结，未返回仪器终态；该次不计作通过。[首次尝试](evidence/logs-index-s3-18-formal-ipa2475-first-attempt-20261201.json)保留原始输出。修复使仅 `DEBUG` 且包名为 `com.deepstudent.app.s2device` 的聊天入口接受无认证、无凭据、无自定义请求头的字面 `127.0.0.1` 测试路由。普通入口仍要求 HTTPS；未更改系统冻结行为、网络安全 XML、证书或用例断言。
- iPA2475（Android 16/API 36、ARM64）用修复后的 `62812bd1e67b90691b8a912ca689ea9bf7a3c026`（树 `f899fe02a78c0ccec6cc4525776d4ee93e9cb6e4`）完成 **45 项，0 失败、0 跳过**：S3.16 回归 3 项、S3.17 回归 25 项、S3.18 原有 12 项与正式聊天 5 项。正式回环验证两次真实批准、按原 ID 回填 `3`/`11`、续轮请求到达时两条结果已提交、两轮用量 16/5/21 只记一次，以及待票取消、预算拒绝、LENGTH/EOF 和独立变体共享一条审批通道。原矩阵另验证无 I/O 调度夹具的读并行、同资源写互斥、父取消，以及真实 VFS 完整字节重开读回。[平板证据索引](evidence/logs-index-s3-18-formal-ipa2475-20261201.json)逐项关联仪器终态和 APK 读回。
- 同树 `qualityGate`、release Kotlin、双隔离 APK、120 项仓库测试、286 个冻结输入通过。相关 20 模块 JVM **1442 通过、0 失败、3 项既有桌面备份夹具跳过**，4 个任务实跑、16 个沿用 up-to-date 结果。[本机索引](evidence/logs-index-s3-18-formal-local-20261201.json)保留首次配置预检的 RED/GREEN 和构建证据。
- 验后仅清理两份隔离包，正式包状态和 ADB reverse 不变。设备内回环仅使用合成算术和合成产物；业务没有使用 Root/Shizuku。`phone-replay.tar.gz` 在仓库外封存两份受测 APK、源码修订与输入清单、完整矩阵、复跑脚本及原始平板回执，已逐成员读回校验，SHA-256 `d72778939049970b709450e015dfe411e842a88183e31bc43388276982c29d73`，摘要也在平板索引。手机用封存原字节复跑，不重打包、不减项。手机尚未验证，`next=S3.18`、S3.G 未签收；S3.18 不进入本次 `main` 或远端。



## 2026-12-01T23:30:10+08:00 — S3.18 双机正式签收

- V2232A（Android 16 / API 36、ARM64、ADB UID 2000）经 USB 以封存的 iPA2475 同一对隔离 APK 完整复跑，不重建或减项。两机各 **45 项通过、0 失败、0 跳过**：S3.16 回归 3、S3.17 回归 25、S3.18 专项 17（含正式聊天入口 5）。逐条核对原始开始/通过与结束码、用例矩阵和安装后的两份 APK 摘要，复验结束只卸载本轮两份隔离包；正式包状态与 ADB reverse 不变，不操作正式应用数据。
- 正式聊天续轮验证两次真实审批、按原调用 ID 有序落库后才发下一请求、两轮用量 16/5/21 只入账一次；同时验证待票取消、轮次/工具上限、LENGTH/EOF 和独立变体共用一条审批通道。独立夹具验证读并行、同资源写串行、父取消等待已启动子调用结束和完整 VFS 字节重开读回，不将这些当作生产并行审批或实际插件调用。
- 真正受测提交 `62812bd1e67b90691b8a912ca689ea9bf7a3c026`、树 `f899fe02a78c0ccec6cc4525776d4ee93e9cb6e4`、2,612 项构建输入清单 `9f3dd892eb88ef4dc52d1896b097c75af31ced0493b4a7f191dfa7ade216b2dd` 已逐项比对；APK 组 `4fd07d57b4b010187112f56a0a96768d376dd653d7731d0cfec25f54d0078f68`，方法矩阵 `05b25e09a2e99e973ee30ae9d73bb7ca3b097d22cf25149a061b728c019d3982`。原始证据在仓库外；[本机](evidence/logs-index-s3-18-formal-local-20261201.json)、[平板](evidence/logs-index-s3-18-formal-ipa2475-20261201.json)、[手机](evidence/logs-index-s3-18-formal-v2232a-20261201.json)索引分别核验 29/52/53 项。手机证据索引包含同包校验与双机逐项审查。
- [正式回执](../config/stages/s3-progress.json)登记 S3.18 已签收，下一单元 `S3.19`，S3.G 仍未签收。本条提交只补签收与证据，不改原候选源码或冻结合同；本机和平板沿用前条同包证据。


## 2026-12-02T23:29:51+08:00 — S3.19 工作区与 Agent 编辑双机正式签收

- `S3.17`、`S3.18`、`S2.G` 的签收已核对。冻结桌面 `e6b2657:host/plugins/chat/src/agents-md.ts`、`host/plugins/chat-pipeline/src/prompt-builder.ts` 和 `host/plugins/agent-workspace/src/workspace-change-set.ts` 的显式项目根、稳定清洗及版本复核对应 Android 工作区；Operit `7a39941:WorkspaceRuleFileReader.kt` 仅作显式根读取对照。普通 App 的 `DstuApplication.chatConversation()` 装配受信的 `MainWorkspaceTurnSource`；宿主从 `DstuApplication.agentWorkspace()` 选择会话根和执行审阅，模型通过 Broker 只获得暂存权，不获得批准权。普通包只有既有模型回环例外受隔离 Debug 条件约束，工作区不依赖该条件。
- 两台用相同 R2 首档原包，各 **52 项通过，0 失败、0 跳过**。S3.19 包含 4 个正式入口和 3 个 VFS/OCC 合同方法：已选项目才读取和冻结规则；未选或无工具能力不会广告越权工具；Broker 确认只暂存，第二次独立人审才可写；并发人工更新保留当前文件与原提案，拒绝和取消保全原文。审阅和 VFS 资源版本/收据同事务检查，未变更共享 schema 或同步 wire。均用合成回环，未访问正式 App 数据。
- 实现提交 `68f7395c23c0d99b4e86a3f2b834a662240bab92` 的完整树 `cb8f15f6748e6b868d1ab9090008ab9ccd5ab1c2` 与受测树完全一致，35 路径，2,561 个封存构建输入逐字节核对。复验 `qualityGate`、普通 App release Kotlin、普通 App JVM（380 通过、0 失败、3 项既有备份夹具跳过）、仓库 120 项与 286 个冻结输入；原受测隔离配置另有 12 模块 JVM 845 项通过。索引：[本机](evidence/logs-index-s3-19-r2-formal-review-20261202.json)、[平板](evidence/logs-index-s3-19-22-wired-r2-ipa2475-20261202.json)、[手机](evidence/logs-index-s3-19-22-wired-r2-v2232a-20261202.json)。APK、矩阵与归档摘要在 [S3 回执](../config/stages/s3-progress.json)。
- 本条只签收 S3.19，回执推进至 `S3.20`，S3.G 未签收。后三档的隔离双机通过不是普通包签收；其普通 App 入口仍需补齐并验证。目前只在本地签收分支，未合入 `main` 或推送。


## 2026-12-02T23:53:44+08:00 — S3.20 普通 App 技能宿主已接入，候选待双机

- 以 S3.19 本地签收 `c9a85b6` 为已签前置，`S3.16`、`S2.G` 已核对。独立分支 `signoff/s3-20-formal` 重放 R2 的 40 个 S3.20 路径，复用前轮技能 ZIP、manifest、只读依赖与 digest 授信。主审核对冻结桌面 `e6b2657:host/plugins/chat-pipeline/src/skill-injection.ts:61–139` 的按选中且只在请求中追加，与 Operit `7a39941:SkillManager.kt:78–108` 的元数据分层；不引入自动安装、执行脚本或新的可见入口。
- `agent-33` 交回 `MainSkillEnvironmentInventory.kt` 与 `MainSkillHost.kt`：正式 App 的实际 owner 不再被 Debug/隔离身份短路；普通 release 旧编译产物为返回 null（同一反汇编检查 RED），新产物直接构造原 owner（GREEN）。主审独立核对实际文件和字节码，另有普通 App 的技能 JVM 专项 8 项通过。状态依旧按会话显式选用、私有数据区/无备份授信槽、依赖缺失/篡改/撤销关闭；认证和隔离回环规则均未改。首次 Spotless 只指出表达式折行，按原输出修正格式后完整复跑，保留失败日志。
- 新档 `/home/xutao/deepstudent/artifacts/android-evidence/s3-20-formal-o8hwfHxm/02-s320/s320-dual-device.tar.gz`，归档 SHA-256 `8471ce6b51bc40952176b241778cf730427f79a670d6da882dbe8cf0043f5d19`，APK 组 `648a07e0707ad4fd96b8ebc6f5138b3c832d6bf764cb1d1f8d4db648397430fd`，受测树 `291bfb14fdf69e9bd1ba247f3cd954168f171702`。独立索引从 `c9a85b6` 重放 40 路径、封包成员读回；相对 R2 只改上述两份源码及基线中已经提交的 S3.19 回执。矩阵与 R2 第二档逐字节相同，58 项不增减。`verify:repository`、仓库测试、冻结输入、`qualityGate`、release Kotlin、双隔离 APK 与适用 19 模块 JVM（932 通过、0 失败、3 个已有备份夹具按条件跳过）通过。`host-final/` 和 `wiring-local/` 保留原始证据。
- 本新档尚未上设备；不能复用旧 R2 第二档的双机回执。先在 iPA2475 上跑新封存的 58 项，再让 V2232A 以相同两 APK 和矩阵复验，之后才登记 S3.20。此刻 ADB 仅识别 iPA2475，手机未连接。S3.20 未暂存、提交、签收，未合入或推送；`next=S3.20`（签收分支），S3.G 未签收。


## 2026-12-02T23:59:15+08:00 — S3.20 正式候选平板验证通过，手机待复验

- iPA2475（Android 16/API 36，ARM64）用上一条所列新封存包原字节通过全部 **58 项，0 失败、0 跳过**，含 S3.20 三个技能合同与三个真实宿主/聊天用例、前档 52 项累计回归。逐方法核对开始、通过和正常结束，两 APK 安装读回、非特权 App UID 与清理核验无误；正式包、用户数据、系统设置和 ADB reverse 未改。
- [平板证据索引](evidence/logs-index-s3-20-formal-ipa2475-20261202.json)已核验 64 个成员，归档 SHA-256 `20b01256bde4e759cbe7007eb9c5df019fa3ae14c103a3205b2df51483916c39`。候选根 `s3-20-formal-o8hwfHxm/tablet-result.json` 绑定安装、源码树和方法矩阵；手机用同一归档 `02-s320/s320-dual-device.tar.gz`，双机校验器的 `--tablet` 指向 `tablet-ipa2475-5dSa3Y17/tablet-evidence`。Git 工程仅暂留索引，原始证据在仓库外，重复解包副本已清理。
- USB 仍只识别平板；待 V2232A 接入，以本新封存件完整复跑后再签收。旧 R2 手机回执不是此包证据；没有新增正式签收、实现提交、合入或推送，签收分支 `next=S3.20`，S3.G 未签收。



## 2026-12-03T01:40:58+08:00 — S3.20 技能加载与依赖声明双机正式签收

- V2232A 接回后，以 iPA2475 已测的 S3.20 正式候选原包复验。两机各 **58 项通过、0 失败、0 跳过**：52 项前序回归、3 项技能包合同、3 项正式技能宿主和聊天。逐项核对仪器开始、结果和正常终态，平板原文与归档索引一致，装后两 APK 摘要与方法矩阵一致。手机正常唤醒并收起锁屏，确认的安装弹窗只对应两份隔离包；验后只卸载这两包，正式包状态和 ADB reverse 不变。
- `DstuApplication.agentSkills()` 与 `chatConversation()` 共用活动数据区的技能 owner，复用 manifest / 正文分层和无备份的本机摘要授信。只有已授信且依赖满足的显式会话选择进入该轮合成回环请求，不污染持久化用户正文或其他会话；缺依赖返回计划且不发请求，替换或撤销后旧选择不能泄漏正文。设备另验无效 ZIP、重开后的摘要授信与隔离。不调用线上供应商，不安装依赖或执行技能脚本。
- 实现提交 `3b98f86d10db53d62127a9e135bfd2a96a6cf468` 的完整树 `291bfb14fdf69e9bd1ba247f3cd954168f171702` 与封存受测树一致，40 路径、2,594 个构建输入逐字节核对。普通 App release 字节码复核实际调用技能 owner，普通 App JVM 技能专项 8/8；同树 `qualityGate`、release Kotlin、双隔离 APK、仓库 120 项、冻结输入 286 个及适用 JVM 932 项通过（另 3 项既有备份夹具条件跳过）。[本机](evidence/logs-index-s3-20-formal-local-20261203.json)、[平板](evidence/logs-index-s3-20-formal-ipa2475-20261202.json)、[手机](evidence/logs-index-s3-20-formal-v2232a-20261203.json)分别核验 17 / 64 / 67 个归档成员；手机索引包含双机核对与实现提交绑定。
- [正式回执](../config/stages/s3-progress.json)推进至 `S3.21`，S3.G 未签收。签收提交只登记交接与证据，不改受测源码；本条尚未合入 `main` 或推送。



## 2026-12-03T01:51:33+08:00 — S3.21 正式接线开工

- 从 `ced9758` 确认 `S3.18`、`S1.19`、`S3.20`、`S2.G` 已签收。在 `signoff/s3-21-formal` 精确重放 R2 的 S3.21 增量（38 路径），没有引入 S3.22。主线程对照冻结桌面 `e6b2657:host/plugins/agent-skills/src/tools/{ptc-runtime.ts:357–474,ptc-executor.ts:143–195,229–267}` 和 `tests/ptc-production-wiring.test.ts:80–129`，保留有界调用、子审批隔离、大结果原子物化与分页。Operit `7a39941:QuickJsNativeRuntime.kt:48–79`、`QuickJsNativeHostDispatcher.kt:11–40` 仅作引擎与宿主边界对照。复用已签 S1 QuickJS 与应用 Broker、SQLite，不接任意 I/O、命令或新宿主 API。
- 旧候选普通 release 编译通过，但 `MainRuntimeAuthority.create` 传给运行时的 PTC 参数为 `aconst_null`，同一实参字节码断言 RED。计划将既有 PTC owner 接入普通 App 的可信会话宿主、聊天包络、子任务注册和恢复；不自动启用 PTC，不修改隔离回环、两次审批、预算、取消或分页所有权。待独立本机门禁与同包 64 项双机复验后才签收。



## 2026-12-03T02:04:02+08:00 — S3.21 正式候选封存，待双机复验

- `agent-34` 终态交回四处接线。普通 App 的 `MainRuntimeAuthority` 持有唯一非空 PTC owner，正式聊天复用同一 owner 的 `MainPtcTurnSource`，子任务及原完成/中断恢复注册均已接入。主审核对只有这四处偏离已重放的旧候选，其余 34 路径未变；可信 host 仍只显式为活动会话启用，既有预算、每次子批准、纯 ADD/ECHO、取消及同轮分页不变。无凭据回环许可仍限原隔离 Debug 包。
- 同一实参检查在旧普通 release 上为 `aconst_null`（RED，退出 1），在新普通 release 上确认实际传入构造好的 owner（GREEN，退出 0）；普通 App JVM 专项 12/12 无跳过。首次校验传错 `:app:spotlessCheck`，在任务解析阶段退出，根级 `:spotlessCheck` 复跑通过；保留原失败日志，未降低门禁。新档的 `qualityGate`、release Kotlin、两隔离 APK、仓库 120 项、冻结输入 286 个、25 模块 JVM **1065 通过、0 失败、3 项既有备份夹具条件跳过**。
- 封存 `/home/xutao/deepstudent/artifacts/android-evidence/s3-21-formal-k42R78Rc/03-s321/s321-dual-device.tar.gz`，SHA-256 `64dd3f043685f5301044736804ce421aa28afe10234efceeeba0f1bd9074dd17`，APK 组 `b9b35509aab27d94e87f354b10f8098b15cb53bcbc37d58fdb0a0302cf35845d`。受测源码树 `712bb9e767c618f9ee0bcb87d5b6f32a0912f836`，2,617 构建输入清单 SHA-256 `2b931b9697ca47c18497fa3472a9d17f75b68c3c50f7a7a511a582150218bbb6`。38 路径可从 `ced9758` 独立索引重放；19 个封包成员、APK 签名/ARM64/16 KiB、DEX 名单逐项读回。矩阵与旧 R2 第三档逐字节相同，**64 项**，其中 6 项 S3.21、3 项通过正式宿主和聊天入口。仓外 `wiring-local/` 与 `host-final/` 保留原始证据。
- 新包尚未上设备，不沿用旧 R2 设备回执。下一步用同一封存件依次在 iPA2475 和 V2232A 上跑足 64 项。当前改动保留在 `signoff/s3-21-formal`，未暂存、提交、签收、合入、推送或发布；签收工作树的 `next=S3.21`，S3.G 未签收。



## 2026-12-03T02:31:41+08:00 — S3.21 首包手机复验失败，已验证取消夹具竞态

- `s3-21-formal-k42R78Rc/dual-replay-gWujlOxb/` 保留首包原证据。iPA2475 完整 **64 通过、0 失败、0 跳过**；V2232A 第 27 项 `ScriptRuntimeDeviceTest#cancelKeepsReceiptAndDoesNotAffectAnotherTask` 预期 `CANCELLED`、实际 `FAILED`，其前 26 项通过，余项未运行。隔离进程正常结束；限定在该 PID/UID 的日志显示首个工具调用成功，脚本和任务随后写入 `FAILED`，兄弟任务成功。首次失败未记录更细的失败类型。手机用原字节定向重跑本项三次通过，不能补算第一次全矩阵。
- `agent-34` 交回独立诊断 APK 并恢复原仪器源；主线程在 V2232A 用封存 App 原字节和仅用于诊断的仪器 APK，批准原脚本的首个 `echo`，不发取消，实际从 SQLite 读出 `FAILED / INSTRUCTION_LIMIT`、一个成功调用、一个终态事件，耗时 184 ms。该探针确认无限循环可因既有指令预算先退出，原夹具的 `running` 检查不是保证取消先到的同步点。诊断详见 `s3-21-formal-k42R78Rc/phone-027-instruction-probe-7oo4HvU3/{probe-result.json,phone-evidence/}`，不计入签收。正式 App 状态、ADB reverse 与两机系统设置未改，验后只卸载本次隔离包。
- 下一步只修仪器夹具：第一个真实纯工具批准并执行后，等第二个纯工具进入独立待审状态再取消；继续断言原任务/收据 `CANCELLED`、兄弟任务成功、终态唯一和重开读回，并核对待审批取消且未执行。不开大脚本预算、不改生产代码、不改或删方法矩阵；复验后重新封包并双机各跑完整 64 项。当前首包 2,617 个构建输入全部校验一致，`next=S3.21`；没有实现/签收提交、合入或推送。



## 2026-12-03T02:51:53+08:00 — S3.21 PTC 编排双机正式签收

- `agent-34` 交回两处仪器源码，主审确认其余 2,615 个构建输入均与首包一致。取消回归现在在首个 `echo` 已执行、第二个 `add` 待独立审批时发取消。原有取消/兄弟成功、唯一终态和重开收据断言未减；另验取消原因、无成功结果、首调用是唯一成功 trace，第二票已持久取消且不能再批准。不改产品代码或预算。修正版 App APK 和 64 项矩阵与首包逐字节一致，仅仪器 APK 更新。[首次失败及诊断](evidence/logs-index-s3-21-formal-v2232a-first-attempt-20261203.json)保留 41 个成员，不算通过。
- iPA2475 和 V2232A 对同一修正版各 **64 项通过、0 失败、0 跳过**，含 58 项前序回归和 6 项 S3.21（3 项经正式 `DstuApplication.agentPtc()` / `chatConversation()`、3 项独立引擎与数据合同）。验证获批脚本以真实 QuickJS 调纯工具、子审批独立、完整 JSON 物化并按字节分页重组、同轮跨变体不能读、父预算与白名单拒绝有收据、父取消结清子任务和票且不生成可读产物。只在一次性隔离包和设备内合成回环执行，无线上模型调用，验后隔离包已清理，正式包状态和 ADB reverse 不变。
- 封存件 `s3-21-formal-k42R78Rc/cancel-fixture-e1jalfVc/03-s321/s321-dual-device.tar.gz`，SHA-256 `16b26d5b42cda471ccf12cda95f6b2ab1e58807ee20e2097df1f3ee87fb4714e`。实现 `82ec13fba4a8c755d8529bc07b7e541726f709fc` 的完整树 `852ebfb76236db25430dd104865a5f55888b4469` 与封包一致（40 路径，2,617 输入）；主审核对安装读回、完整矩阵与逐项仪器终态。本机门禁、仓库 120 项、冻结输入 286 个、release Kotlin 与 25 模块 JVM 1,065 项通过，3 项既有备份夹具按原条件跳过。普通 App 装配和 12 项 PTC 专项证据仍适用，因为正式源码未改。
- [本机](evidence/logs-index-s3-21-formal-local-20261203.json)、[平板](evidence/logs-index-s3-21-formal-ipa2475-20261203.json)、[手机](evidence/logs-index-s3-21-formal-v2232a-20261203.json)索引分别核验 19 / 71 / 74 个成员，手机索引含双机和实现提交绑定。[正式回执](../config/stages/s3-progress.json)推进至 `S3.22`；S3.G 未签收。本条不改受测源码，尚未合入 `main` 或推送。



## 2026-12-03T03:00:29+08:00 — S3.22 正式接线开工

- 已核 `S3.18`、`S3.11`、`S3.21`、`S2.G`，从签收 `c057229` 复用隔离工作树 `signoff/s3-22-formal`。在独立临时索引逐档复算 R2 原树后重放 S3.22 的 42 路径。`MainRuntimeResources.kt`、`MainChatConversationRuntime.kt` 的两处文件重叠只叠加子代理实现，保留 S3.21 已签非空 PTC 装配和前档取消回归。普通 release 同一实参检查已确认 PTC 构造、子代理实参为 `aconst_null`（RED）。
- 冻结桌面 `e6b2657:host/plugins/agent-orchestration/src/subagent-executor.ts:199–285,320–395` 和 `host/plugins/agent-workspace/src/workspace/subagent-task.ts:78–192` 提供深度、选中工作区、父取消、结果去重和 SQLite 终态依据；Operit `7a39941:AIAgentTasker.kt:69–119` 是事件派发，相关 `automatic_ui_subagent.js` 只适用于 UI 子代理，不复用外部应用控制。Android 继续使用当前选中工作区、显式宿主启用、已批准父模型和真实父任务额度的单次有界文本请求；不继承文件、工具、历史或新的凭据。沿用现有 SQLite 消费和恢复，不改共享 schema/wire、本阶段验收、普通 App 数据或线上供应商。
- 本轮只补齐普通 App 的子代理 owner、聊天、入口和回收接线。先独立核验普通 release 和普通 App JVM，再封存同一原矩阵的 70 项候选；正式签收须另跑新包双机。



## 2026-12-03T03:12:36+08:00 — S3.22 正式候选封存，待双机复验

- `agent-35` 终态交回四处装配改动；主审核对重放后的其余 38 路径不变。普通 App 的运行时以真实 ledger、所选工作区与原 SQLite owner 同时构造 PTC 和子代理；`agentSubagents()`、正式聊天与启动恢复共用同一子代理 owner。普通 release 的同一实参检查从 PTC 存在、子代理 `aconst_null`（RED）变为两者均实际构造传入（GREEN），BuildConfig 不变。保留可信宿主显式启用、实际父代际与额度、已批准父模型的单次有界文本请求、SQLite 回传去重；不继承工具、文件、父历史，不改变隔离回环鉴权。普通 App 子代理专项 5/5。
- 签收候选 `/home/xutao/deepstudent/artifacts/android-evidence/s3-22-formal-sI5frkuH/04-s322/s322-dual-device.tar.gz`，SHA-256 `28e0c14f5aad774181d5f90f65345324963a87fee121c0c6ab20844a8ce775f8`，APK 组 `04bc44adca53f5aff28a552b4307980b172a82e6cb046bfb5268701443a8c934`。受测树 `2ede94d7cc6d64a2970c439d5417e0f0b181c131`，42 路径、2,649 构建输入清单 SHA-256 `2a0f371ef91d6086c4ac0517b04842bc778d9bbd201225b10a3a408828e2bed8`；独立索引重放和 19 个归档成员、APK 签名/ABI/16 KiB、DEX 与矩阵已校验。70 项名单与 R2 第四档相同，含前档已签的取消时序修正与 S3.22 六项（三条正式链路）。
- 仓库检查、冻结输入、`qualityGate`、release Kotlin、双隔离 APK 及 28 模块 JVM **1,405 通过、0 失败、3 项既有备份夹具条件跳过**，原始证据在仓外 `wiring-local/` 与 `host-final/`。新包尚未上设备；S3.22 未暂存、提交、签收，未合入或推送。下一步用同一封存件在 iPA2475 和 V2232A 上各跑完整 70 项，再按实际源码树登记回执；`next=S3.22`，S3.G 未签收。



## 2026-12-03T03:26:44+08:00 — S3.22 子代理生命周期双机正式签收

- iPA2475 首轮在第 51 项仪器开始前被 `com.vivo.sps:rms`（系统 UID 1000）强停；前 50 项结果保留但不并入签收，[首次中断证据](evidence/logs-index-s3-22-formal-ipa2475-first-attempt-20261203.json)归档 60 个成员。平板用封存原字节从头完整重跑，手机随后以同一对 APK 和矩阵复验；两台各 **70 项通过、0 失败、0 跳过**，含前序 64 项及 S3.22 六项（三条正式入口）。仅正常唤醒、使用隔离包；安装读回及卸载已核对，正式包状态、用户数据、系统设置、ADB reverse 未变。
- 实测 `DstuApplication.agentSubagents()` / `chatConversation()`：可信宿主选择工作区并启用；两次独立批准发起两个有界文本子请求，分别完成、失败，父回合按原调用 ID 收结果并只入账一次，SQLite 投递重放不重复。父取消断开仍打开的子连接，无成功事实或输出投递；额度、深度和伪造模型/工作区在子请求前被拒。另有隔离引擎用例覆盖并发/排队、父取消和状态重开。无工具、文件、父历史或线上供应商调用。
- 42 路径实际实现 `f31f0ea8437fcaec3985f1fe33685f121e6d2165` 的完整树 `2ede94d7cc6d64a2970c439d5417e0f0b181c131` 与封包一致，2,649 构建输入逐字节校验。`qualityGate`、release Kotlin、双隔离 APK、仓库 120 项、冻结输入 286 及 28 模块 JVM 1,405 项通过；另有 3 项既有桌面备份夹具按原条件跳过。普通 App 的子代理/PCT 装配字节码和 5 项专项通过。[本机](evidence/logs-index-s3-22-formal-local-20261203.json)、[平板](evidence/logs-index-s3-22-formal-ipa2475-20261203.json)、[手机](evidence/logs-index-s3-22-formal-v2232a-20261203.json)索引各 18 / 77 / 80 个成员，手机索引内关联同包双机校验和实现提交。
- [正式回执](../config/stages/s3-progress.json)推进至 `S3.23`，S3.G 仍未签收。本条不改受测源码，当前仅本地签收，尚未合入 `main`、推送或发布。


## 2026-12-03T18:03:58+08:00 — S3.23 开工：目标与续轮（仅本机）

- 已查当前卡 `S3.23/implementation` 和 `sync.registry:chat_v2.chat_v2_goals`；`S3.22`、`S2.G` 已签收，`next=S3.23`。从私有 `fd3fa602bf9476016756ac77bc7edb849999259b` 建 `dev/s3-23-local` 与 `.dstu-s323-local`，不搬入或改动 `main` 既有未提交文件。前轮候选增量只到 S3.22。开工基线仓库检查、120 项仓库测试和 Chat backend/data 主机编译/测试通过。
- 冻结桌面 `e6b2657:host/plugins/chat/src/goal-runtime.ts:79–166`、`goal-actions.ts:15–42`、`send-message.ts:182–222`、`goal-steering.ts:4–29` 约定目标续轮、状态、预算、取消和虚拟提示不写为用户消息；`host/plugins/chat/repository/goals.ts:5–56` 是 SQLite 事实；`host/plugins/agent-orchestration/src/goal-executor.ts:90–134` 限定模型工具，`host/plugins/chat-pipeline/src/execution-capabilities.ts:23–78` 累计用量。Operit `7a39941` 的 `api/chat/enhance/ConversationRoundManager.kt` 和 `integrations/tasker/AIAgentTasker.kt` 分别是会话轮展示和系统事件；按 App 源树及目标状态/计数字段查无对应持久目标，不引入其执行链。
- 计划复用已迁移 `chat_v2_goals` 与普通聊天任务/审批/用量。目标状态和续轮权保留本机；只验证主机 JVM、文件型 SQLite、合成回环与代码门禁。未授权设备、合入、推送或发布；开发轮不推进正式回执。


## 2026-12-03T20:20:42+08:00 — S3.23 目标与续轮：本机候选验证完成，待设备验收

- 普通 App 的 `DstuApplication.chatGoals()` 和 `chatConversation()` 共用一个应用级 Goal owner：显式创建或继续后在既有 `chat.conversation_turn` 续跑，暂停只取消该会话的在途续轮。继续与取消收尾重叠时记住一次继续意图，确认旧任务终态后重读目标和预算再发。真实用户回复可唤醒 `waiting_user`；编辑保留在途授权，旧目标工具不能改写或读出变化后的目标，后续轮读取新设置。忙会话和不可写会话不接新目标；准备失败、断流、限流、取消、完成、令牌/20 次续轮上限有各自停止状态。
- SQLite 使用原 `chat_v2_goals` 和本机 task/generation 关联，原子认领、归一用量及秒数随终态幂等写入；边界使用精确整数。目标工具经现有 Dispatcher / Broker；续轮唤醒不产生可同步的用户消息，工具私有数据不写聊天块、物化资源或供应商回放元数据。两套迁移后的本机库验证：助手内容通过真实注册入站端口读回，目标不触发采集、未进入 manifest 校验、入站拒收，接收库不发续轮请求。冻结 schema / wire 不变。
- 主审重新运行普通 App、chat API/backend/data、runtime backend、tools backend、sync data：**879 项通过，0 失败，3 项既有桌面备份夹具跳过**。其中 S3.23 专项 **40 项通过，无跳过**。`qualityGate`、普通 release Kotlin 编译、仓库校验、120 项仓库测试及 286 个冻结输入均通过。主审复核的取消收尾、发请求前失败、会话写入权限和整数溢出的红绿证据一并保留。
- [本机证据索引](evidence/logs-index-s3-23-local-20261203.json)的 13 项已按字节复验，归档 SHA-256 `03a6fed1e12c666b3045b98eb10f487743e6ddd28669cb03e80ed8ac6557d7e0`。`fd3fa602bf9476016756ac77bc7edb849999259b` 是基线而非实现提交；受测 37 个 Kotlin 变更在 `dev/s3-23-local` / `.dstu-s323-local`，测试前后 2,764 个输入逐文件一致（清单 SHA-256 `89def19521155ee7b927758a9a8b2645b971eedef0bfe9cde933e466530b6371`），可重放代码补丁 SHA-256 `37494d2fd6cdd4f9c6b2d239b94f0d6fa81e1a97500b9cad58c2e1c7cb9f6943`。
- 本轮无手机、平板、模拟器、线上模型或真实跨端同步，不提交、不合入、不推送、不发包；[阶段回执](../config/stages/s3-progress.json)仍为 `next=S3.23`，未正式签收。下一轮若获授权，按同一实现候选补正式应用设备验证，并检查真实跨端只同步内容。


## 2026-12-04T03:23:10+08:00 — S3.23 iPA2475 平板验证：前序回归通过，续轮专项受阻

- 本轮仅用 iPA2475（Android 16 / API 36，ARM64）及 `com.deepstudent.app.s2device` / `.test` 隔离包。先确认 S3.22、S2.G 已签收。基线仍是 `fd3fa602bf9476016756ac77bc7edb849999259b`，不是 S3.23 实现提交；上轮 37 个 Kotlin 文件未动。2,765 个本轮构建前输入在设备测试后字节一致，使用独立临时 Git 索引和对象库重放原补片，逐路径读回后受测代码树为 `eefe4589f75a4f2069ea4a7d6ea849dc56315b59`（不含仓外诊断源码）。
- 0.21.0 原样隔离 App APK 摘要 `d9c6e56024cfd8b16314d0fec7b8eab2c9d3d2ed29d9e8f4526427bf7b489352`。用与 S3.22 正式候选字节相同的矩阵，在该 S3.23 App 上运行 S3.16–S3.22 前序回归 **70 通过、0 失败、0 跳过**。逐方法核验实际开始、终态与选择器，装后摘要读回，普通 App UID 执行。仓外诊断只更换仪器 APK，App APK 完全相同；两次都只卸载本轮两份隔离包，正式包状态及 ADB reverse 未变。
- 仓外续轮诊断 **1 通过、1 失败**，不并入前序回归。已登记目录模型经真实目标入口、回环 HTTP/SSE、任务账本、Android SQLite 持久化两条续轮及两段助手正文，原有用户消息数不变，正好 14 tokens 后 `budget_limited`。同一端点、同一未知型号已明确确认的自定义模型首轮成功，却只收到 1 请求、用掉 7/14 tokens 后 `blocked`；第二个任务在 `chat.variant.prepare` 拒绝、未发 HTTP。`app/src/main/kotlin/com/deepstudent/app/runtime/goal/MainChatGoals.kt:235` 的 `forContinuation()` 重建型号时将 `ChatModelConfirmation` 置空，源码和同构建的字节码均可定位；S3.14 的 `MainChatModelPolicy` 因而在续轮正常执行其未确认拒绝，不应降低该门槛。
- 原实现者及用户要求的新会话 `agent-38` 都在工具执行前被模型供应商返回不可重试的 `HTTP 402`；没有正式仪器测试源码落盘。仓外探针只用于复现，不折抵原定 9 个正式专项。后续应交实现者保留同一端点和型号的确认，保留不同端点/型号的拒绝，再完成并跑足 S3.23 设备专项与前序回归。未进行手机或真实跨端验证、未改产品或回执、未提交/合入/推送；仍为 `next=S3.23`，未签收。
- [平板证据索引](evidence/logs-index-s3-23-tablet-ipa2475-20261204.json) 的 91 个成员已读回校验，归档 SHA-256 `ea592fea699d56e5cc2a048daa45d5b494002a03c75c92de14e9924cc7a44cd4`。两组原 APK、运行器、仓外诊断源、逐文件清单及 `tablet-result.json` 保存在私有 `artifacts/android-evidence/s3-23-tablet-R1-zZtx6x4P/`，由其中 `replay-files.sha256` 绑定。


## 2026-12-04T04:26:05+08:00 — S3.23 平板续验：修复已实测，9 项专项全过，累计矩阵仍未通过

- 实现者 `agent-39` 终态交回：`MainChatGoals.kt:235` 续轮只保留当前 `ChatModelConfirmation`，仍清除重试变体 ID，不改变 S3.14 对端点/型号错配的门槛，不持久化或同步授权。新 JVM 红测重现 1 请求、7/14 tokens、`BLOCKED`；修后 2 请求、两次续轮、14/14 tokens、`BUDGET_LIMITED`。错配端点和错配型号仍各 0 请求。普通 release 类字节码确认把原确认传入续轮构造。主审运行 `qualityGate`、普通 release Kotlin 和 8 模块 **942 项 JVM 通过、0 失败、3 项既有桌面备份夹具条件跳过**；仓库 120 项、冻结输入 286 个及冻结来源校验均通过。
- iPA2475（Android 16/API 36、ARM64）在同一对隔离 APK 上，两次各 **9/9 S3.23 专项通过**：真实审批后继续至完成、实际 SQLite 持久化与重开、预算与 20 次上限、暂停及取消的回环客户端断开、限流/断流制止续跑、真实用户回复唤醒，以及同端点和型号的自定义确认延续、双库只传内容。同步用例使用生产 `rowSyncKeys` 驱动 `DatabaseManifestScope` / 发布 / 注册入站；仅勘误误用的 VFS 单列 checksum 接口，目标编辑不改清单，实际注册出站无目标，目标入站拒绝且不留痕。双库均在平板，未运行真实独立两端同步。
- 完整 79 项矩阵保留每轮原始结果，不拼接通过数。首轮 78 通过、1 断言失败：发送已排队、认领未提交时应仍可为 `WAITING_USER`，夹具过早要求 `ACTIVE`；仅修该等待条件，仍断言认领后实际审批时为 `ACTIVE`，App APK 和方法矩阵与首轮字节相同。第二轮 #071 开始后未在 240 秒内返回，原因未确认，原包定向复跑通过。第三轮 #065 的隔离 PID 被系统冻结、没有返回开始/终态；第四轮 #041 在开始回执前被系统 UID 1000 强停，仪器输出 `Process crashed`；最后一轮 **78 通过、0 断言失败、0 跳过、1 未完成**（含 9 项 S3.23），不能作整轮通过。只用正常唤醒和已有 debug 前台宿主，不改冻结/安全/省电策略或正式应用；本轮停止盲重试，下一步补同包无中断整轮再验手机。
- 修正版原包 `/home/xutao/deepstudent/artifacts/android-evidence/s3-23-tablet-R2-U4D0j50G/final/s323-device-replay.tar.gz`（SHA-256 `384ee20424e05b01784f1027c223e2bf705e471db372547bba428245630f16e5`）；16 个成员、装后两 APK 摘要、方法开始/终态及隔离包卸载读回。APK 组 `007be144dcded4a25559b41ff4bff0dcdcf520d89252577adf3e364f2dd17c20`；79 项矩阵 `fb1387bec04877c2e64a582c145fc7edb833becd15933f2d39d233d71f99522c`；2,771 个输入逐路径一致，42 个 Kotlin 变更可从 `fd3fa602bf9476016756ac77bc7edb849999259b` 重放到受测树 `57b2fddb46dbb51fc1ea1c10d567ba2af1df619e`。该 HEAD 是基线而非实现提交。 [平板证据索引](evidence/logs-index-s3-23-tablet-r2-ipa2475-20261204.json) 128 项逐字节复验，归档 SHA-256 `4b16ee180f83634b721f908e08437f12cf696dd3e2e58d317d11391fd91b29b9`。
- 未跑手机、真实供应商或发布流程，未签收、暂存/提交、合入或推送；仍在 `dev/s3-23-local`，回执 `next=S3.23`。只卸载本轮隔离包，正式应用状态、ADB reverse 与 `main` 原有 19 个未提交文件不变。


## 2026-12-05T00:15:32+08:00 — S3.23 同包平板补跑：设备环境仍阻断完整矩阵

- 只在 iPA2475（Android 16/API 36、ARM64）复验。直接解开 [R2 续验证据](evidence/logs-index-s3-23-tablet-r2-ipa2475-20261204.json) 对应的封存件，校验 16 个成员及装后两 APK 的读回摘要；源码树、APK 组与 79 项方法清单不变，没有重打包或改动源码。主审逐方法核对开始、结果与正常结束；各轮彼此独立，不合并通过数。
- **逐项轮 78/79**：70 项前序回归与 8 项 S3.23 专项有完整通过回执，0 断言失败、0 跳过、1 未完成。即使在启动前确认旧进程退出与锁屏解除，第 71 项 `continuesUntilApprovedCompletionWithoutPersistingPrivateInputs` 仍在开始回执前被系统 UID 1000 强停（`forceStopPackageByUid`）；AndroidJUnitRunner 仅报告 `Process crashed`，不能算业务断言失败或通过。此前同 APK 的 S3.23 9/9 专项记录仍有效，不补入本轮整套。
- **按单元批跑**复用原 AndroidJUnitRunner 和完整 79 个选择器，减少反复启动应用进程，两次均只有 S3.16（三项）完整结束。第一次 S3.17 的第 8 个方法开始后进程冻结，第二次启动原包 debug 测试宿主，命令返回成功且核为同一 PID，但未能确认窗口保持前台，随后系统照样冻结，S3.17 的第 10 个方法无终态。两批尚未跑到 S3.18–S3.23；未结束批次里的部分方法完成回执不算批通过。未改系统冻结、省电、安全策略或设备权限；本轮停止盲重跑，完整验证仍需在能让测试进程稳定完成的真机环境中使用原包重跑。
- [补跑证据索引](evidence/logs-index-s3-23-tablet-replay-ipa2475-20261205.json) 共 115 个成员，归档 SHA-256 `3a715c0e7da0686884eeab8ab4da448545ddb0874f62406fa8c9ad80ec04f3a4`；仓库外 `s3-23-tablet-same-bundle-wVoj8GPj/` 保留每轮原始输出、主审回执和执行脚本。隔离两包已卸载，正式应用包状态、ADB reverse、`main` 既有改动未变。未测手机或真实跨端，未签收、暂存/提交、合入或推送，回执仍为 `next=S3.23`。

## 2026-12-05T03:05:29+08:00 — S3.23 修复测试宿主，iPA2475 同包整轮通过

- 补充上条诊断：S3.17 旧宿主曾拿到焦点，但 `AndroidJUnitRunner` 在首个用例开始时主动结束它（`MonitoringInstr: Finishing activity`），约 6.6 秒后系统 `fast_freezer` 冻结隔离进程。逐项轮第 71 项则是 `com.vivo.sps:rms`（系统 UID 1000/PID 3542）强停，未确认其触发规则，两者不混判。
- 只修仓外平板回放：用现有隔离 debug 宿主和 runner 参数 `-e waitForActivitiesToComplete false`，按单元独立发起 instrumentation，并按同一隔离 PID、`RESUMED`、显示焦点验证宿主。旧回执对前台条件为 RED；原 APK 的新定向轮 S3.16 **3/3**、S3.17 **25/25**，S3.17 同一 PID 的焦点观测约 12 秒，为 GREEN。未变更 Android 策略、业务源码、仪器断言或 APK 字节。
- 另开一次完整的安装/测试会话：同一 APK 组 `007be144dcded4a25559b41ff4bff0dcdcf520d89252577adf3e364f2dd17c20` 和矩阵 `fb1387bec04877c2e64a582c145fc7edb833becd15933f2d39d233d71f99522c`，八组原始回执逐项核对开始、通过和正常终态：**79/79、0 失败、0 跳过、0 未完成、0 未运行**，其中 S3.23 **9/9**。定向轮和旧轮不补入。两份实装 APK 的摘要已读回，两隔离包已卸载；正式包状态、ADB reverse 与 `main` 既有改动未变。原受测树仍为 `57b2fddb46dbb51fc1ea1c10d567ba2af1df619e`；封存输入 2,769 个字节一致，另两个交接/局限文档只追加。
- [平板整轮证据索引](evidence/logs-index-s3-23-tablet-foreground-ipa2475-20261205.json)记录 41 个成员，归档 SHA-256 `d2188161d0b2d457412d75939ee9d2e32359e77762d9aa3a9c22a40baf2c6af4`。仓外 `s3-23-tablet-foreground-fix-HUi2aP6r/` 保留 `tablet-result.json`、原始 `tablet-round/` 和回放脚本。把上条原封存包解到该目录下的 `bundle/` 并核对清单；运行 `node run-tablet-foreground.mjs --serial "$SERIAL" --model iPA2475 --candidate "$PWD/bundle/candidate" --output "$PWD/new-tablet-round"`，再用 `node verify-grouped.mjs --verify "$PWD/bundle/candidate" "$PWD/new-tablet-round"`；`--probe` 只跑定向诊断，不作整轮证据。
- 本轮修复的是平板验收运行条件，不宣称阻止厂商强停。待授权后用同一原包在 V2232A 上复验，真实跨设备同步仍未验证。未暂存/提交、签收、合入或推送；回执仍为 `next=S3.23`，S3.G 未签收。


## 2026-12-06T13:08:13+08:00 — S3.23 手机原包复验通过，待补另一设备读回

- V2232A（Android 16/API 36、ARM64、ADB UID 2000）使用 iPA2475 已通过的封存 APK 组，未重建、未改测试用例。两机各独立完成 **79/79**（其中 S3.23 **9/9**），均无失败、跳过、未完成或未运行；对照两机原始开始/正常结束/逐项终态、方法清单与实装 APK 摘要一致。手机 S3.17 同 PID 前台焦点观测 21 次、跨度 11.106 秒；仅按系统安装器识别确认两隔离包，已卸载，无清理失败，正式 App 包状态与 ADB reverse 不变。
- [手机证据索引](evidence/logs-index-s3-23-formal-v2232a-20261206.json) 27 个成员已复核，归档 SHA-256 `4164c1b18d514641db25d60206ffd784d02c151ef0a164081770e28e451d2af8`，含双机逐项对照。原包补片独立重放得受测树 `57b2fddb46dbb51fc1ea1c10d567ba2af1df619e`，42 个工作树源码和测试文件逐字节对应；基线 `fd3fa60` 仍不是实现提交。
- 正式入口实机专项已覆盖完成、预算与次数耗尽、取消、继续和目标排除出入站；本轮同步方法的对端仍是同设备双库，不替代原卡「另一设备只读取内容」。正式签收前另验证隔离 Android 实际产出的聊天内容在独立端读回，目标、续轮状态与私有输入不出站；保留现有同包矩阵，不以局部探针重算 79 项。`next=S3.23`、S3.G 未签收，尚未提交、合入或推送。


## 2026-12-06T13:37:10+08:00 — S3.23 目标与续轮正式签收

- 手机和平板的正式入口在同一对封存 APK 各通过 **79/79**（各含 S3.23 专项 **9/9**）；原始用例开始、通过、正常终态及装后字节逐一匹配。通过实际聊天任务、审批、回环模型和 Android SQLite 验证达成、耗尽、取消等终止，暂停与显式继续、真实用户回复唤醒、自定义模型确认和私有输入隔离。此前中断或定向轮不补算。
- [跨端补测](evidence/logs-index-s3-23-cross-device-20261206.json)使用相同封存 App APK 和独立补测仪器包；手机用正式目标端口生成后，实际全域 `MainSyncFactory` 经隔离 WebDAV 发布。平板以不同设备身份加入同一仓库，正式聊天历史读取同一正文，目标、续轮、聊天任务均为 0，无会话回声。冻结桌面 `e6b2657fd59014a73f5bbb1d14c2db732cf23e87` 解码手机 1 批 7 行，实际持久化同一正文并推进游标，不见目标、续轮或私有目标内容；手机本机目标、续轮及任务终态各保留 1 条。两隔离包和本次临时映射已清理，正式 App、用户数据和原 reverse 未改。首次宿主导入错误和桌面查询列名错误归档，不纳入最终补测。
- 实现提交 `5788a0f60ce41827c4ae1fe2997759acb7f52c04` 的完整 Git 树与双机封存受测树 `57b2fddb46dbb51fc1ea1c10d567ba2af1df619e` 完全相同，42 个 Kotlin 路径；原 `fd3fa60` 仅为构建基线。R2 同树 `qualityGate`、普通 release Kotlin、适用 JVM 942 项（3 个既有备份夹具条件跳过）、仓库 120 项和冻结输入 286 项通过。补测仪器源和原始日志在仓外归档，不进入实现树，不替换原仪器候选或扩大 79 项计数。
- [阶段回执](../config/stages/s3-progress.json)只签收 S3.23，推进到 `S3.24`；S3.G 仍未签收。覆盖边界见[测试局限](test-limitations.md)。


## 2026-12-07T17:06:07+08:00 — S3.24 记忆与压缩本机签收

- 按用户本轮授权，仅在 `codex/s3-24-memory` 的隔离工作树实施、复验和签收。前置 S3.12、S3.18、S2.02、S3.23、S2.G 均已签。普通 App 的聊天发送由正式上下文编译链查询 VFS 记忆；工具读写仍经当前回合的 Broker 审批。超预算时冻结待压缩原文，同一 chat SQLite 事务切换活跃摘要、登记 lineage 和待 flush 分段；在事务外恢复提取并按序把事实/活动落到 VFS。原始消息不删除。发送只接受本事务捕获的同会话版本；并发改写、提交前取消或手动摘要失败保留旧活跃摘要，自动模式的静态降级有明确标记。
- 冻结桌面 `e6b2657:host/plugins/chat-pipeline/src/compaction-run.ts` 和 `host/plugins/memory/src/{extraction-store.ts,daily-log-store.ts,daily-log.ts}` 提供摘要/flush 和活动日记合同；Operit `7a39941:app/src/main/java/com/ai/assistance/operit/api/chat/library/ChatMemoryWindowPlanner.kt` 只参考完整轮边界，在 `app/src/main` 和 `core` 未找到桌面日期日记键。修前本机红测找不到 `__daily_log_<date>__`；修后按本地日追加到同一篇 `学习日志`，按正文去重，超过 4,000 个代码点的上限时淘汰最旧行。Android 以既有 VFS 写事务与笔记版本历史代替桌面并发 CAS 窗口；活动和稳定回执在同一 VFS 事务提交，chat 进度未落即使跨日重开也不重复。未修改冻结共享 schema、迁移、同步 wire 或 Broker；本卡不新增 UI，正式混合检索仍由 S4.27 接入。
- 主审独立跑 `qualityGate`、普通 `:app:compileReleaseKotlin` 和五个受影响模块的 JVM 测试：**757 通过、0 失败、3 项既有桌面备份夹具条件跳过**，含本卡 **23/23**。正式聊天主机回环覆盖记忆落库与召回、压缩后继续发送和历史重开、并发冲突保留旧摘要；文件型 SQLite 覆盖两库重开、提取进度断点、同日去重及多写者不丢活动。仓库检查、120 项 Node 测试、286 个冻结输入校验通过。
- 受测 42 路径已提交为 `7401505d667872c33f7c5743d6d0504cf93bae56`，实际 Git 树 `fe4fffde7ccbafef45638ca0ed98d4ed9530f7bf` 与测试前投影一致，2,800 个输入在测试前后逐字节核对；`310df7e0fb68286be94b07b2b324a78d2c71f31b` 仅为基线。[本机证据](evidence/logs-index-s3-24-local-signoff-20261207.json)的 25 个成员已经逐项校验，含原始 JUnit、红绿结果、源码清单和执行命令。该分支[阶段回执](../config/stages/s3-progress.json)仅签收 S3.24，下一项 S3.25 未开工，S3.G 未签收。未合入 `main`、推送或发布；未测范围见[测试局限](test-limitations.md)。


## 2026-12-07T18:16:01+08:00 — S3.24 记忆与压缩双机正式签收

- 上轮首次平板完整矩阵为 70 通过、13 失败、1 未运行。12 项前序用例在工具广告断言即退出；S3.24 的摘要夹具又把可分块的摘要误定为一次请求。`agent-3` 交回的修订在主审核对后落在四个仪器源码文件：直接适配器仍精确检查 ADD；正式聊天精确检查 ADD 与三个 memory 工具的完整 schema，选中项目或启用 PTC 的用例另断言相应工具及顺序，无工具能力时仍不广告。原审批、取消、预算、工作区 OCC 和落库断言未删减。五个 S3.24 仪器用例常驻仓库，摘要按请求角色与持久化分段校验，不把摘要次数锁为一。
- iPA2475 与 V2232A 均在同一对隔离 APK、同一 84 项清单上各自完整通过，含 S3.24 的 5 项。两机实测经正式聊天发送触发 SQLite FTS 召回、Broker 批准后的记忆写入、分块摘要/活动 flush 后继续回复、换进程后摘要和历史读回、并发编辑保留旧摘要，以及两个 SQLite 文件重开后不重复写入活动。上一轮失败和定向轮不并入通过数。两机已核对实装摘要与卸载，正式应用包状态、用户数据和 ADB reverse 未改。
- 产品实现 `7401505d667872c33f7c5743d6d0504cf93bae56` 是最终受测提交 `47e2e3d873deb73f9e6982e13be040ef3f070ca7` 的祖先；最终树 `352cf7a257657a1de75c50ef323111bb107eb479`、2,802 个输入测试前后字节一致，App APK 与首次平板候选逐字节一致。本机同树覆盖仓库 120 项、冻结输入 286 个、`qualityGate`、普通 Release Kotlin 编译，以及全部登记单测任务（2,194 项通过、0 失败、3 项原有桌面备份夹具条件跳过；一个无用例任务报告 `NO-SOURCE`）。[最终证据索引](evidence/logs-index-s3-24-final-20261207.json)的 85 个成员已校验，含两机逐项证据、本机 JUnit 与首次红测；APK 和回放件仅在仓库外。摘要与受测绑定详见 [S3 回执](../config/stages/s3-progress.json)。
- 只扩大 S3.24 签收范围，不改产品源码、冻结数据合同或 S3.G；仍由 S3.25 续作。本轮执行边界见[测试局限](test-limitations.md)。


## 2026-12-07T21:40:54+08:00 — S3.25 开工核对（本机范围，未签收）

- 核对 `S3.23`、`S2.25`、`S3.24`、`S2.G` 已签收。隔离本机候选以 `dd4128835af9c81d1e14280db1d46b449f04ff68` 为基线，保留 `graph-model → node-execution → schedule-agent → ui-roundtrip`；本轮不碰实体设备、现用数据或公开仓库。
- 冻结桌面 `e6b2657:host/plugins/agent-orchestration/src/{automation-schedule.ts,automation-schedule-json.ts,automation-runtime.ts,headless.ts}` 与 `repository/automation-definitions.ts` 负责调度、持久化与后台授权；`tests/automation-catch-up.test.ts` 固定到期、补一次、错过跳过的判据。查该域的入口、仓储及 `src/features/todo` 工作区，桌面无通用节点 DAG，调度动作为 `notify` 与 `agent_turn`。`mistakes.automation_definitions` 和 `mistakes.automation_runs` 是 `BackupOnly`，沿用其列、计划 JSON、版本和运行回执，不新增同步载荷或写入可能被桌面误执行的 Android 图。
- 冻结 Operit `7a39941:app/src/main/java/com/ai/assistance/operit/data/model/Workflow.kt` 与 `core/workflow/{WorkflowExecutor,WorkflowScheduler,WorkflowWorker}.kt` 提供触发、显式连线和引用依赖、拓扑顺序、条件分支及取消参考；`WorkflowExecutorAndroidTest.kt` 区分一个失败导致全局失败与错误分支仍可运行。Android 以隔离 Kotlin 图层重做，不接 Operit 的工具执行和 WorkManager 宿主，沿用本仓 `RuntimeScheduledWorker`、`ToolDispatcher` 和 `S317CapabilityGate`。本机先查图结构，再测真实 SQLite 重开、手动/计划触发时的授权与取消，并由冻结桌面仓储读回同一份自动化数据。


## 2026-12-07T22:15:46+08:00 — S3.25 图规则增量（未签收）

- 隔离候选新增 `features/workflow/api` 与 `backend`：显式边与节点输出引用合并参与稳定拓扑；只取选定触发可达的节点；拒绝遗漏节点、重复 ID、非法输入边/模式及不可达子图中的环，执行所用集合为冻结快照。两次红绿证据已留存，主审独立跑图用例 6/6、`spotlessCheck`、`verifyDstu` 通过，尚未接入保存与执行。
- 本机基线仓库测试 120/120，App 与工具分发 JVM 合计 478 通过、3 个原有条件跳过；冻结桌面的时钟/迟到/仓储/生命周期用例 83/83 是参照，不是 Android 本卡通过数。仓外 API 36 x86_64 模拟器启动已核验，未安装 S3.25 候选、不涉及实体设备；仍待文件库重开、Agent/授权、调度和界面链路。


## 2026-12-07T23:01:08+08:00 — S3.25 图持久化本机复验（未签收）

- 主候选 `features/workflow/data` 的文件型 SQLite 用例独立复验 3/3：图与条件、类型化引用/参数、位置和节点顺序逐字段读回；旧 revision 尝试更新/删除和环图保存均不改当前值。架构检查与格式校验成功。该库仍是 Android 本机扩展，不向两个共享自动化表写图数据；未接 App 运行或桌面读回。


## 2026-12-07T23:23:01+08:00 — S3.25 节点/调度/保存合测（未签收）

- 在节点隔离检出同一树复跑图 6、节点执行 14、调度规则 30、文件型 SQLite 3 项，全部通过。节点补测证明取消继续传播、显式 JSON null 与缺路径区分，极大截取长度正常截断。调度复验覆盖错过跳过/补一次/分批补齐、单次、月末及夏令时。此轮均未真实派发 App 任务、系统唤醒或用户审批。
- App 运行在该节点检出接正式任务和审批；共享自动化定义/运行账本另在时钟检出实现；Compose 编辑仍在主候选。桌面仓储已能读回合成 SQLite 源夹具，尚无 Android 写回。三个检出均没有远端，不增主仓的工作树登记；主仓 HEAD 及 20 个现有改动的摘要与保护清单一致。


## 2026-12-08T00:51:58+08:00 — S3.25 正式工具审批组件本机复验（未签收）

- 节点检出经文件型 SQLite、正式运行时和统一审批组件复验 3/3：等待期间无成功输出；批准后工具与下游结果落库并在重开后可读；拒绝时下游不运行；等待时取消使旧审批失效。测试由隔离 fixture 组合正式组件，App 启动、工作流面板与 Worker 入口仍未连接，不等同端到端通过。
- 主候选已复验图/执行/时钟 50、图存储 3、Compose 编辑状态 12 项，合计 65/65。共享自动化定义及认领在时钟检出独立复跑 23 项（含 3 项图存储重叠）；补齐同一工作表的错过槽位、重试及桌面往返后再汇入。隔离模拟器预检使用基线 1 项既有仪器用例，只证明测试路径可用，不计入 S3.25；不使用实体设备。


## 2026-12-08T01:28:20+08:00 — S3.25 定义与回执本机桌面互读（未签收）

- 由冻结桌面生产仓储写入周计划和原运行记录。使用 Android `DatabaseFactory.openShared(MISTAKES)` 与正式 `SqlAutomationStore` 打开仓外复制件，把定义从 v1 改名到 v2、认领下一时点并持久完成回执。原运行记录不动；冻结桌面生产仓储读回 v2、两条运行与精确次时点；完整性、外键、24 条迁移历史和所有业务对象的 SQLite 定义一致。原夹具摘要不变，写回文件摘要为 `ee4b9a368fff63e72f5e0232a27954ec993f21413e6f3bb5c78215796826258b`。首次夹具读回误把 Android 既有治理表视为业务差异；按现行 `GovernanceStore` 独立验证该表精确列/主键和冻结 fingerprint，不放过任何其他额外表（另加表负例仍拒绝）。未改共享 schema 或实际用户库。
- 账本补跑在 SQLite 逐槽，不跳过同批未处理时点；重试保留实际投递标记、同定义有 RUNNING 时不重新认领。待办测试验证幂等写入与回执事务回滚，暂未接 OS 通知。App 已注册工作流运行 handler 与启动恢复，经独立 6 项主机复验；工作台、受限 Agent 正链和系统唤醒仍在隔离候选中接线，不称端到端完成。


## 2026-12-08T02:12:16+08:00 — S3.25 工作台本机仪器复验（未签收）

- 使用节点检出的隔离 API 36 x86_64 App 与仪器包实跑 `S325WorkflowWorkspaceTest` 两项，全过。真实工作台创建和保存图、重开后运行，经现有审批页实际点击一次性批准，结果为 `{"sum":5}`；重建 Activity 后同一图 ID、回执与节点值读回。另一项从工作台启动、等待审批、关闭再打开面板，取消同一运行后待批票消失且下游没有执行。前两轮夹具未等持久化、重开未选中图、未把滚动区按钮移入视口造成失败；第三轮仅修正仪器步骤，App APK 与前轮同摘要。格式、架构与复杂度复验通过。
- 仓外 `emulator-instrument-6ZNlY6zb` 留存实际安装字节校验、并行之外的运行日志及卸载结果；两包 SHA-256 分别 `a86ac2383550de2e4c5d427aecac2acec5d2282218492413036c0ccc1e889717` 与 `ed44496a7dd49439f4450ead709bda14af71ff04326f461e4a118d20f6c0033f`。只验证手动工作流和审批；后台唤醒、受限 Agent 及其同候选组合仍未验，不使用实体设备、未提交或签收。


## 2026-12-08T04:05:40+08:00 — S3.25 本机图定时与主机调度复验（未签收）

- 节点隔离检出上一候选经 API 36 x86_64 真实安装同一对隔离 APK，仪器 5/5：通过正式计划端口创建 ONCE 后无需手工重排，WorkManager 自然唤醒，统一审批后 `sum=5` 并关闭单次计划；另两项图定时验证入口可见、已停用计划无任务；两条手动工作台回归也通过。仓外 `emulator-instrument-aUa9sGRd` 记录装包前后校验和、运行及卸载，App `09863ccdbeeeb262e6f631a6ddaf64ad2280750bb9fc1ed7580bad99c840da46`、test `965092826b4a8394a3bb918da6c9258d7db993fd3ac92d8b4a52d23fd40f9a5f`。这版不能证明定时表单真的保存、或仍启用计划收到改期前唤醒无副作用；后续用例需直接观察真实表单和 WorkInfo。
- 共享自动化主机调度的 5 项已独立复验：以真实 SQLite 作认领和取消，显式停用现在先落 `cancelled` 再等待对应任务退出，数据层 40 项无失败/跳过。另一条系统停止路径在同旧调度器复现「父 Worker 已退出，所属动作仍活着」，原始 RED 仍保留，不将其计入通过。后续组合必须同时验证这两种取消。
- 受限聊天回合的实际本机回放已有正常审批、拒绝、取消连接/待批票、命名/隔离会话的实现者证据；主审仍需在组装候选复验。App 通知与待办、模型确认与共享定义本机授权在各自隔离检出接线。冻结 schema/wire 未改；真主仓原 20 处改动和 HEAD 未变；未提交、合并、推进阶段或接触实体设备。


## 2026-12-08T04:22:52+08:00 — S3.25 本机实测中断点（未签收）

- 节点检出修正测试窗口引用后实际装入新隔离包（App `f0252be9f7311248fee87debe8f7f768e3b5dd30ff085b87ebeda76ef419b7d8`、test `2d3e4a277af1a8b89d0856e8ee5a0f9b641ae38127c77afcbfbe83e1b23711e4`）。六项开始且均结束，**5 通过、1 失败**：真实 Worker/原批准与结果、停用旧唤醒、仍启用改期后旧 token 无副作用、工作台保存/审批和取消通过。真实定时表单保存失败；同 App 字节、仅增加真实可见性诊断重跑该方法仍红，`schedule-kind-once` 滚入后在当前布局中不可见，不能进入日期控件。数据与 UI 纯形状测试的通过不能替代表单真实保存。两份日志 `graph-last-proof-emulator/{run,form-confirmation}.log`；模拟器仅隔离包并已退出。
- 主审从封存源四路径独立在真实本机 HTTP/SSE、文件型 SQLite、统一 Broker 跑 **10/10**（S3.25 受限回合 6 条、S3.24 记忆/摘要 4 条），其中网络停止、拒绝/待批票撤回、精确广告、named/isolated 通过。这验证组件，不等于共享计划或图节点已绑定模型。持久 submit 尚未交回句柄与隔离溢出直接判据未闭合。
- 已核对实现子智能体服务 `403 provider.auth_error: insufficient balance`（标记不可重试），在不同连续续工和新的子智能体上反复出现。项目规则需实现者接手剩余跨模块产品行为，不绕开。V 通知宿主保留实际恢复 owner、旧 retryAt 两处红及另一个 Worker 停止 RED；暂未运行真实通知栏+待办。C 本机模型读写 9 项 5 红仍未解决、未正式接线。恢复顺序：真图定时表单可达性；通知的 persist/rehydrate 与父停止；本机模型授权、两路 Agent 和「计划与提醒」用户入口；同一候选完整本机实测与门禁。明确源码/日志镜像在本轮隔离检出与仓外 `s3-25-host-bGJflM5N`，未合并未发布。
- 真正主仓仍 `dd4128835af9c81d1e14280db1d46b449f04ff68`，唯一登记 worktree；原 20 个用户改动逐字节不变，S3 回执 `next=S3.25`。未连接实体设备、未使用生产供应商、未做对外状态变更。中断不等于签收或提交。


## 2026-12-08T13:37:09+08:00 — S3.25 图计划表单与完整矩阵本机通过（未签收）

- 节点隔离候选把计划类型选择由不可达单行改为最多三列可换行布局；在 API 36 x86_64 隔离模拟器真实点击 `ONCE`、填写日期/时间/迟到策略并保存，读回生产 planning SQLite 计划与真实 WorkManager 登记。修复后同一对 APK 的完整 `S325GraphScheduledDeviceTest`（4 项）+ `S325WorkflowWorkspaceTest`（2 项）共 **6/6** 通过，安装字节校验、运行和卸载均成功。App SHA `f8b1bf85cedc4be20bd972226441eb1b9cb30bec7365044240bb849dbd10c3f5`，test SHA `46dd382edaa36e5e84263ae56466a7e219fed521eaa5920dee458d467c88afc2`，日志 `graph-last-proof-emulator/full-row-fix.log`。真实旧唤醒、审批、停用、重开和取消条件继续保留。
- 同候选源码 `spotlessCheck verifyDstu`、architecture、detekt、complexity 通过；该门禁只覆盖节点检出当前源码。共享通知和 Agent 正式接线仍未完成，不把本地 Agent 回放或共享 SQLite 主机 5/5 当作正式 App 共同链路。
- 实现服务仍连续返回不可重试 `403 provider.auth_error / insufficient balance`，导致共享通知/Agent/模型授权剩余接线未交付；不提交、不合入、不改阶段回执。


## 2026-12-08T15:30:57+08:00 — S3.25 通知实测与本机授权专项复验（未签收）

- 接续 13:37 的中断记录：实现服务已恢复。新通知测试按平台真实稳定标签 `reminder:<scheduleId>:<occurrence>` 补齐 `:1`，保留权限、标题、待办、运行回执和旧唤醒去重断言；没有修改生产通知逻辑。主审用 V 检出发布的同一对隔离 APK 独立在 API 36 x86_64 实装并读回 **1/1**（`emulator-instrument-AdlXvqrz`、`automation-notify-main-verified.log`）；实际系统通知和 VFS 待办各一，旧请求重送仍各一，单次计划已停用。App SHA-256 `6fbb6dfebf0fe763449cee6476304bf48024937623ea42591638aa2b12948985`；仪器 SHA-256 `3c267267d268aa941c1306ea3550cea1baa791fad6554d55d4790544cac5ba39`。该版本不包含最终 Agent 和自动化工作台。
- 本机模型选择与定义版本授权三份输入经主审强制重跑 **12/12**，日志/JUnit `model-binding-main-fwvTHMeC/`。已校验 JSON 重开、备份/不同定义或版本不自动取得本机授权、损坏端点拒绝；尚未把此结果等同正在接线的真实后台调用。图与通知候选和授权模型按 `agent-wiring-inputs-applied.json` 汇入 V，后续仍需同一候选组合实测。
- 现行主仓红线由用户更新为单会话最多 12 轮，保持原样；核对其余 19 个原有改动逐字节不变、原 HEAD/唯一登记 worktree 及阶段回执不变。授权仍只限本机合成数据，不提交、合并、推送、发布或操作实体设备。


## 2026-12-08T17:46:02+08:00 — S3.25 工作台表单与备份夹具复验（未签收）

- 自动化表单源码已汇入隔离候选。独立复跑的 31 项覆盖编辑不改变启停、重复点击只写一次、模型换绑后旧许可失效、三种迟到策略、最近运行排序等。原始 JUnit、14 个源码文件的交付及传入 SHA-256 在仓外 `s3-25-host-bGJflM5N/automation-workspace-main-B3-9SuALd9Z/`。该版仪器仅编译；真实「计划与提醒」端口、保存/停用的 WorkInfo、已打开的历史收到新回执，还须在完整候选验证。
- 从冻结桌面重新生成的合成 ZIP/DSBK 经 7 项产物字节校验；原先条件跳过的 3 条已在 Android 主机独立运行，备份兼容专项 14/14、零跳过。`s214-local-oracle-check-vTjCEEPP` 保留原始测试结果；最终全量测试会以同一份夹具重跑。补充 Kotlin 格式预检通过 90 个 Kotlin 源和 6 个 Gradle 脚本，尚不含后台回修，不替代完整门禁。


## 2026-12-08T19:16:38+08:00 — S3.25 账本事务门禁与终态唤醒复现（未签收）

- 验证检出把认领/查询、结算围栏、通知回执分开，不改冻结数据库格式或门禁阈值。主审实际重跑数据 56 项、相关 App 42 项，零失败和跳过；原 418/300 的单类超限在同一门禁下解除。拆分后的 Android SQLite 写回用例重新执行，冻结桌面 `e6b2657` 读回定义 v2 和两条运行，保留原迁移历史、业务 schema 与外键。原始证据目录 `s3-25-host-bGJflM5N/automation-a3-data-main-NdAxVkzK`、`automation-a3-desktop-main-sETEaUEa`；尚待完整候选复验。
- 针对仍未接通的终态通知，用封存的上一版 App 和真实文件 SQLite、仅本机 SSE 复现：Agent 成功、已有 `notification_pending`，但生产重排没有登记该回执的唤醒。原始 JUnit `s3-25-host-bGJflM5N/receipt-worker-baseline-replay-iy0dxyZG`，期望登记 1、实际 0；测试及输入可逐字节恢复，临时检出已清理。补投与自动化工作台按照正式入口收口；本轮不操作实体设备、不提交、未签收。


## 2026-12-08T21:38:59+08:00 — S3.25 完整候选本机实测通过（未签收）

- 同一隔离候选接通工作流图编辑、持久化与运行，图计划和自动化计划都使用现有 WorkManager。受限 Agent 复用正式聊天生成、统一审批及本机模型授权，授权绑定定义版本；历史终态回执使用单独的唤醒键，不会再次执行 Agent。共享 `mistakes` 的 schema、迁移、同步 wire 及 `BackupOnly` 分类不变，Android 专有图和计划仍存本机 `workflow.db`。
- 沿用 `final-host-V0cPDD1L` 的同一份 2,926 文件输入，主审离线运行 **66 个登记任务、2,428/2,428 项通过、零失败或跳过**（含 App S3.25 专项 103、三个 workflow 模块 128、既有备份夹具 14）。仓库测试 120/120、286 个冻结输入、标准质量门禁及新增文件补充格式检查通过，普通 `:app:compileReleaseKotlin` 通过。标准 ARM64 Debug APK 身份、调试签名及 16 KiB ZIP/ELF 对齐校验通过，SHA-256 `fc6c4e4ae86347a863542d718b819050c6265b20b3ef221e3c0b2fe97c2852b2`。
- `final-emulator-8oFDmWdK` 在只读 API 36 x86_64 隔离模拟器真正运行 **8/8**：图计划保存、实际唤醒、改期拒绝旧唤醒、停用、工作台审批/取消和重开、通知与待办各一次，以及自动化表单保存和停用同一个 WorkInfo UUID、空历史不刷新即可读到新运行。两份隔离 APK 安装前后校验并卸载。冷启动红测原因为图在注册时读取尚未绑定的 Agent，改为图节点调用时才读取；修后工作台用逐字节相同的原仪器包通过，定向轮不计入这 8 项。
- 合成本机 HTTP/SSE 与真实 SQLite 验证普通 Agent 同一个 run 重试再投回执、冷库恢复回执不要求复制模型或授权、专用 heartbeat 失败静默、页面退出不取消后台运行。旧版在宿主关闭时可留下两种 RUNNING：已经进入请求、已认领但尚未调度；同一试件均证实修后只结算本 attempt、不越权或补发。`S325AutomationAgentNoticeTest` 暂留内部批量投递入口验证旧组件行为，生产仅经 receipt Worker；自动化调度维护者在旧用例迁到该 Worker 后移除内部入口。
- `final-desktop-roundtrip-xIIv2tAe` 用冻结桌面 `e6b2657fd59014a73f5bbb1d14c2db732cf23e87` 真仓储生成的合成库，Android SQL 仓储读写 **1/1**，由冻结桌面真仓储读回定义 v2 和两条运行，保持既有 schema、迁移及外键；写回 DB SHA-256 `9da8e823c2d52852c13e8bc28cbd1a2022b4d254b22f45b21478615f1cb6bb4a`。
- [本机证据索引](evidence/logs-index-s3-25-local-20261208.json) 归档 38 项并逐项校验，含实装回执、关键 JUnit 和修复前证据。仓外 `s3-25-host-bGJflM5N/sealed-final-AMQYjuGz/` 保全 140 个变更路径，可按 `tested-source-changes.json` 逐文件恢复。三轨同源输入清单 SHA-256 `70e8510f0a03b87ffc822f8acd50bce1bf29d7b08fff05ca07d2d4fc0019d322`；`dd4128835af9c81d1e14280db1d46b449f04ff68` 仅为基线，不是实现提交。本条、证据索引和追加的[测试局限](test-limitations.md)是测试后的记录，不是 APK 输入。未提交、合入、推送、发布或签收，阶段回执仍为 `next=S3.25`。


## 2026-12-09T01:51:32+08:00 — S3.25 iPA2475 平板整轮通过，留存手机复验原包（未签收）

- 平板首轮 87 通过、1 未完成、4 未运行。图计划表单用例开始后，系统返回 Activity 启动中止（102），隔离进程随后被厂商冻结。回放脚本恢复已验证的 debug 前台宿主，未改系统设置。原包第二轮 91 通过、1 超时：工作流已登记审批请求，但平板分栏中的允许按钮不在当前可视区，仪器找到语义标签后未滚动就尝试点击。同一 App 与仪器原包定向重现；只改 `S325WorkflowWorkspaceTest` 一处，先滚到真实按钮并断言可见，再点击，未改成功、落库、重开或取消断言。新仪器定向通过，同任务观测到审批请求、审批提交、成功终态。普通和隔离产品源码未变，实测 App APK 与修正前逐字节相同。
- 从干净安装起，iPA2475（Android 16/API 36、ARM64）以最终同一对隔离 APK 完整执行 **92/92**：S3.16–S3.24 回归 84 项、S3.25 专项 8 项，0 失败、0 跳过、0 未完成、0 未运行。专项实测真实图编辑、审批和取消、重开读回、WorkManager 唤醒、停用及拒绝改期前唤醒、通知与待办各一次，以及自动化表单和运行历史。旧轮和定向轮不拼入计数。两份实装摘要及卸载均已核对；正式应用包状态和 ADB reverse 未变。
- [平板证据索引](evidence/logs-index-s3-25-tablet-ipa2475-20261209.json)逐项校验 87 个成员，归档 SHA-256 `255ea17d92e60299917860ea68e8c677ae76c335ae9f02e47081795fc0590ac0`。最终 2,927 个候选输入在构建与真机测试前后逐字节一致，清单 SHA-256 `d9e199f5536cebd6740efedd471484f64db662c0d9c70255f2471bf0ceb18e2b`；`dd4128835af9c81d1e14280db1d46b449f04ff68` 仍为基线而非实现提交。仪器 Kotlin 格式复验、双 APK 构建、签名、ZIP/ELF 对齐和 92 个 DEX 选择器核验通过。
- 手机复验留存原包 `/home/xutao/deepstudent/artifacts/android-evidence/s3-25-tablet-yiG9e5Sa/s325-phone-replay.tar.gz`，SHA-256 `a9b635510aab76625c15f006830986039205440be9a4b96465eff974431c2238`。解包逐项读回，内含两份实装 APK、回放脚本、用例清单和 `PHONE-REPLAY.txt`。V2232A 尚未实测；主工作区原有 20 个变更不动，无提交、合入、推送或发布，`next=S3.25` 保持不变。覆盖边界见[测试局限](test-limitations.md)。


## 2026-12-09T02:47:20+08:00 — S3.25 工作流与自动化 Agent 正式签收

- 前置 S3.23、S2.25、S3.24、S2.G 已签收。逐卡核对图校验与 SQLite 重开、工具节点统一审批与取消、WorkManager 触发／改期／停用／迟到策略、自动化 Agent 的本机模型授权与运行回执，以及 Compose 编辑保存和冻结桌面读回。主机 2,428 项单测零失败／跳过；本机 API 36 隔离模拟器专项 8 项。手机前的最终代码与主机受测代码仅有两份 Android 仪器源码不同；签收候选的仓库检查、120 项仓库测试、286 个冻结输入、`qualityGate` 和普通 Release Kotlin 编译已复验。桌面 `e6b2657` 的生产仓储读回合成 `mistakes.db` 中 v2 定义和两条运行；没有改变冻结 schema/wire 或 `BackupOnly` 分类。[本机证据](evidence/logs-index-s3-25-local-20261208.json)。
- V2232A 原平板包首轮 90 通过、2 失败。手机软键盘遮住「添加节点」，定向复现后让仪器正常收键盘、滚动至可见再点击。改期测试原包定向可通过；改用 App 自身计划所有者执行创建、改期、删除，不再让测试实例与启动重排并发登记；虚拟时钟仅供旧唤醒重放，保留实装 WorkInfo、旧任务取消、新任务登记、同一计划不消费错时点及不产生运行／审批的判据。一次修正包专项被 vivo 冻结中断，后来只调整回放的进程退出确认与前台宿主交接，未改手机策略。脚本通过 `LC_ALL=C` 固定外部 Git 的诊断语言。
- [iPA2475 平板](evidence/logs-index-s3-25-tablet-ipa2475-20261209.json)和[V2232A 手机](evidence/logs-index-s3-25-phone-v2232a-20261209.json)分别完成 **92/92**：S3.25 专项 8 项与 S3.16–S3.24 回归 84 项，每机零失败、跳过、未完成或漏跑。两机使用逐字节相同的隔离 App 和同一用例清单；手机仅换修正后的测试 APK，签收不声称仪器包也相同。本机构建重打包出现一个原生库字节差异，重打包 App 未装机；采用原平板 App。装入与卸载均读回核对，正式 App、用户数据及 ADB reverse 未动。首轮红项、OEM 未完成与定向结果未拼入通过数。
- 实现提交 `6ac8e984a348f77c35c4efbbb13cd543686034a6`（树 `38b7fbae3ac7ff211af8d1a2a73e70d9bfce1008`）逐文件绑定手机最新版受测清单；扣除四份过程文档／证据索引后 2,924 个输入字节一致。APK 清单记录的旧 HEAD 仅是构建基线，不是实现提交。手机证据归档已独立校验 61 项，最终复验包 `s325-final-phone-replay.tar.gz` 和原平板包仅留仓外。受测来源、摘要和验收结论以 [S3 回执](../config/stages/s3-progress.json) 为准。下一单元 `S3.26`，S3.G 未签；签收范围见[测试局限](test-limitations.md)。


## 2026-12-09T14:04:44+08:00 — S3.26 开工：终端与依赖工具（仅本机）

- 现行卡 `S3.26/implementation` 前置 S3.17、S1.20–S1.22、S2.27、S3.25、S2.G 已签收。隔离分支 `s3-26/terminal-tools` 从 `5aee49a63f7950982545b38dd887cb6783373dee` 起步，不携带主工作区未提交内容。用户只授权本机验证，不操作实体设备或线上服务；不推进签收、主线或远端。
- 只读冻结桌面 `e6b2657fd59014a73f5bbb1d14c2db732cf23e87`：`host/plugins/agent-workspace/src/approval-scope/keys.ts` 将批准范围与实际参数绑定，`host/plugins/agent-skills/src/tools/skill-install-chat-executor.ts` 对缺少的 Python 依赖要求另走用户确认，`host/plugins/browser/src/browser-service.ts` 以显式用户接管阻止自动重夺；Android PRoot/Shizuku 无对应桌面平台实现。Operit `7a39941bad80209973c535046a18195c5da9e647` 的 `core/tools/ToolRegistration.kt`、`StandardTerminalCommandExecutor.kt` 区分会话归属、执行结果、超时与取消；锁定 terminal `e4646680663789002b43bbfffa6e69e65c35e614` 的 `SessionInputRouter.kt` 和测试验证明确指定会话不回落。
- 实施选择：交互聊天的窄工具直接复用现有 ShellRouter、统一 Broker、环境配方和 PTY 所有者。批准绑定实际命令、UID 与平台代次；安装只接受现有 recipe，用同一环境任务回执；用户接管后 Agent 不得再访问原会话。合成本机流程覆盖拒绝/越界/换代零执行、精确任务取消、回执/产物读回与工作台接管。基线 `verify:repository`、仓库测试 120/120 和工具/终端/环境/平台既有端口单测通过；不是 S3.26 候选验收。未改变冻结数据合同。


## 2026-12-10T03:38:57+08:00 — S3.26 同一候选本机验证通过（未签收）

- 交互聊天已接通终端创建、读屏、关闭及工作台「接管终端」，复用同一 PTY 所有者。LINUX/SHIZUKU 命令使用已签收的 ShellRouter 与统一 Broker；审批绑定本任务代次、命令、目标、UID 和平台代次。待批被拒绝、过期、撤权或发现换代时不启动、不回落；运行中撤权会取消本次执行。环境工具只可查看和提交现有 `git`、`project-venv` 配方，审批前冻结计划，安装走原 EnvironmentService，取消只结束本次作业；不自动下载 rootfs、不复制安装器。无头自动化不暴露这些设备工具；未改共享 schema、同步 wire 或冻结输入。
- 主审对同一份 **2,948 个候选输入**独立复验。仓库检查与 Node 测试 **120/120**、286 个冻结输入、42 份实际变更 Kotlin 的补充格式检查、标准 `qualityGate`、普通 Release Kotlin 编译通过；66 个登记 Gradle 测试任务 **2,467/2,467**，其中 S3.26 专项 **39/39**，零失败、错误或跳过。主机覆盖正式 Chat/Broker 与文件型 SQLite 上的合成回放、拒绝、运行中撤权和平台换代、环境作业精确取消和安装回执、VFS 大结果重开逐字节读回。普通 ARM64 Debug APK 身份、签名和 16 KiB ZIP/ELF 对齐校验通过（`4c2d2afd06cbd9ee969d02035b8d99f91510e944dc4d95bfbfc8d875ada8ff10`）。
- API 36 x86_64 隔离模拟器最终 **9/9**：真实工作台把指定 PTY 交给用户后，Agent 不可读/关，用户仍能在同一 ID 得到新输出；已有普通 PTY 的退出码、撤权停进程、Activity 重建后拒绝与正式聊天审批/取消回归同时通过。首轮红项是 Compose 读取早于专用宿主就绪、以及旧仪器的完整工具目录未计入本卡新增项。修正后仍对新旧目录做逐项精确断言，原审批、取消、预算和持久化断言不变。最终模拟器 App 与首轮逐字节一致，仅更换仪器 APK；安装前后读回两包摘要，并完成隔离包卸载。通过数不拼入预检或失败轮。
- [本机证据索引](evidence/logs-index-s3-26-local-20261210.json)的 39 个归档成员逐项校验；候选清单 SHA-256 `1b145ea95b289cc01b130eac56d5e95184f3e085a40a6f7eba999f2ae6ea3c96`。仓外 `s3-26-host-ajd140UH/sealed-local-XVRfpFfD/tested-source-changes.tar.gz` 保全该候选改动可逐文件恢复；`5aee49a63f7950982545b38dd887cb6783373dee` 仅是基线，不是实现提交。本条、索引和追加的[测试局限](test-limitations.md)为验证后记录。实现保留在 `s3-26/terminal-tools` 工作树，未提交、未正式签收、未合入或推送；主工作区原有变更保留，S3 回执仍为 `next=S3.26`。


## 2026-12-10T04:38:36+08:00 — S3.26 平板实测通过，封存手机复验原包（未签收）

- iPA2475 首轮完整回归实证 S3.20 懒加载退化：普通技能聊天的工具探测意外初始化环境所有者。修复让 Linux 命令与依赖计划共用冷探测：无环境时不初始化 PRoot；有原始 journal 与 active 指针时经原所有者恢复，最终仍由现有平台端口判断可用性和代次；显式打开环境行为不变。主审将所有者装配放回既有工厂，解除 `DstuApplication` 301/300 门禁，不改门槛；原 S3.20 断言保留且最终平板 6/6。早期撤权终态和 venv 来源的仪器误判已按既有 `INTERRUPTED`、`venv` 合同纠正，保留停进程、禁止回填、完整回执及版本断言。S3.25 厂商 `single-cleaner` 中止和审批页可见性超时保留为早期证据；最终从干净状态先测审批重建，未将前轮或定向结果拼入最终计数。
- 过 `qualityGate`、普通 Release Kotlin 编译、构建和静态校验（双 APK debug 签名、ARM64、ZIP/ELF 16 KiB）、仓库检查及受影响 App/环境数据层 JVM **57/57**，零失败或跳过。最终候选 **2,952** 个输入在构建、主机验证与真机前后逐字节一致，摘要 `bd06c322e4d6e379f998964f65508b287b0df4847f5386d816f5ec394becc65a`；`5aee49a63f7950982545b38dd887cb6783373dee` 是构建基线，不是 S3.26 实现提交。
- 同一 ARM64 隔离包在 **iPA2475 / Android 16 / API 36** 完成 **105/105**（S3.16–S3.25 回归 92、S3.26 验证 13），另有冻结镜像预置 **1/1**，0 失败、跳过、未完成或未运行。真实 PTY 接管保留同一进程与新输出且 Agent 失去访问；正式聊天与 Broker 下，App owner UID `10283`、PRoot guest UID `0`、Shizuku backend 和实际命令 UID `0` 均分别记录，命令退出码 `7`，Linux 长结果按 SHA-256 从 VFS 完整读回。拒绝无副作用，撤权后父子进程均退出且无后续工具输出。真实 apt Git 回执 `1:2.43.0-1ubuntu7.5`、项目 venv 的 `requests 2.32.3` 与环境任务及聊天记录对得上。系统只对该隔离包给本次 Shizuku 授权，两 APK 装后读回核验、测试后卸载；正式 App、用户数据及 ADB reverse 未变。
- [平板证据索引](evidence/logs-index-s3-26-tablet-ipa2475-20261210.json) 校验了 53 个归档成员，归档 SHA-256 `0b56f834df37a5e7ace023f8384011e5660d29c118aa77e529db2f382eef3d00`。手机包 `/home/xutao/deepstudent/artifacts/android-evidence/s3-26-tablet-Ojs6ouOm/s326-phone-replay.tar.gz`，SHA-256 `b1cb89618e413e69706df7636502ca58ba2d29b99227c0af5d4b94c049c6f7cf`。已解包核对 15 个成员，包含这次实际装机的 APK、仪器包、复验脚本、用例清单与 `PHONE-REPLAY.txt`；源清单与 APK 对应，不重建或换签。V2232A 仍待验证；无提交、合入、推送或发布，回执保持 `next=S3.26`、S3.G 未签。覆盖边界见[测试局限](test-limitations.md)。


## 2026-12-10T05:10:35+08:00 — S3.26 手机复验：双 Shizuku 服务阻塞（未签收）

- V2232A / Android 16 / API 36 / ARM64 从平板封存件解出原 APK；归档、15 个成员、安装前后 App/仪器摘要以及同一用例清单均一致。两轮都完成隔离包卸载，正式应用包状态及 ADB reverse 未变。首轮 102/106：另有 S3.18 一个双变体先进入错误终态、缺一条回环请求；未改源码或断言，用原包连跑该组 5 次，每次 17/17，第二个完整轮也 17/17。该首轮异常未复现，不声称已修复。
- 第二轮 23/24 组、103/106 次检查通过（102 项测试、1 次冻结镜像预置）。失败的 3 项都处于 Shizuku 授权前置，未执行目标命令。手机两个同为 UID `2000` 的 `shizuku_server` 同时向 `com.deepstudent.app.s2device` 发送 Binder；两轮在已核对的授权窗确认后，系统服务均记录 `allowed=true` 后紧接 `no client for uid ... was found`，相应应用一直是 `PERMISSION_REQUIRED`。独立定向轮原包实跑 3/3，有 `READY`、实际 UID `2000`、退出码 `7`、拒绝无落盘、撤权停父子进程，仅用于诊断，未拼入任何完整轮次。
- 两次整轮和相关定向证据仓外索引 `s3-26-phone-6pFweu02/phone-blocked-index.json` 对应 46 个校验成员，归档 SHA-256 `e6e6649ecab1c52c5124d549968a9a85ed1427efe9ca82ffb196573be35230c1`。未停止或重配手机共享权限服务。解除条件：手机恢复单个正常的 Shizuku shell 服务，再安装原封存包，从干净状态跑全矩阵并独立校验。同包、同判据不变。未签收、提交、合入、推送或发布；`next=S3.26`、S3.G 未签。


## 2026-12-10T05:52:48+08:00 — S3.26 终端与依赖工具双机签收

- 前置 S3.17、S1.20–S1.22、S2.27、S3.25 与 S2.G 已签。续上条暂停记录：在 V2232A 通过管理器停止活动服务，只结束核对过的残留 Shizuku 进程，再用原无线调试配对启动一次，复核仅一个 UID `2000` 后端。宿主从已实装的两份摘要、活动仪器进程和当前授权窗确定对象，只授权测试包，未重启设备或改配对。原包定向 3/3 仅用来复核授权链，不计入整轮。
- 最终 V2232A / Android 16 / API 36 与 iPA2475 同用封存的 ARM64 App、仪器 APK 与测试清单，**各 105/105 测试（92 回归、13 专项）和 1 次冻结镜像预置**；零失败、跳过、未完成或漏跑。实际手机 App UID `10560`、Linux guest UID `0`、Shizuku 服务与命令 UID `2000`；Linux 和 Shizuku 非零退出 `7`，拒绝无落盘，撤权停父子进程，不再回填；Linux 大结果由 VFS 逐字节读回，同一 PTY 接管后仍运行。装后读回两包摘要，测试后卸载，正式 App、用户数据、ADB reverse 未变。
- 手机原产品源码、APK 和用例没有改动。两轮全部 JUnit 通过但原脚本末端读取 logcat 间歇缺诊断行；结果和原验证器的非零退出均保留。正式手机证据保留实时/分组日志，并在同一次运行卸载前以隔离 App UID 读回安装账本与 `.venv` 实装元数据。拒绝前后账本逐字节一致，批准后同一镜像 generation 读到 `git 1:2.43.0-1ubuntu7.5` 与 `requests 2.32.3`，分别核对 apt/venv 来源与独立安装任务。原矩阵、调用/回执断言不变；原封存验证器仍因缺拒绝诊断行退出，补充验证器用同轮持久化实证校验这三项，未伪造或混用日志。[手机证据索引](evidence/logs-index-s3-26-phone-v2232a-20261210.json)归档逐项校验 77 个成员，SHA-256 `4dce9016fba6095983ab90bfcac45a1316c1ca9140890be01976cf0a4c8fc5ac`。
- 46 路径实现已提交 `09e952d42bca809288bfb85a172354bb15e3e19c`（树 `9f155852de619b63bed79f36fb1569de7ca8e4dc`）；扣除证据与过程文档，2,949 个受测输入逐文件读回一致。构建基线 `5aee49a63f7950982545b38dd887cb6783373dee` 不是实现提交。最终候选 `qualityGate`、普通 Release Kotlin、受影响 JVM 57/57、仓库 120/120 与冻结输入 286 项通过。签收登记见[阶段回执](../config/stages/s3-progress.json)，下一项 `S3.27`，S3.G 未签；覆盖边界见[测试局限](test-limitations.md)。
