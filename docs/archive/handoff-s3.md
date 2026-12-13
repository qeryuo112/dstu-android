# S3 交接归档：对话、模型与 Agent

**S3.01–S3.29 及 S3.G 已签收。** [阶段回执](../../config/stages/s3-progress.json) · [测试局限](../test-limitations.md) · [下一阶段交接](../handoff-s4.md)

<a id="s3-g-signoff"></a>

## S3.G 阶段出口 · 2026-12-13T22:04:16+08:00

- **审查范围与依据**：按[单元合同](../unit-contracts.md#s3)及[分层出口](../plans/2026-11-16-native-modular-execution-plan.md#s3)，在 `main@56e56d47a089` 核对 [S2.G](handoff-s2.md#s2-g-signoff) 和 29 个已签单元。29 项实现均在主线；102 张卡、637 条场景引用、108 条现行前置和回执所列 121 条前置全部对齐。复算 62 份 S3 归档的 3,914 个条目。设备结论按单元和受测候选复核，S3.25 的两台设备使用相同应用包、不同仪器包。原交接可由 `git show 56e56d47a089:docs/handoff-s3.md` 还原，原文 SHA-256 `b18aa9408eb9804dfa600847d1bebdf51fd5e2f2f6bec3175752138d0250c39c`。以下单元保留各自签收时的接续状态。
- **验证与接续**：[出口证据索引](../evidence/logs-index-s3-g-20261213.json)收录 17 份材料。23 个提供方的 69 张操作卡中，64 张有专属录件，Anthropic 3 张用冻结回放，Google 与 Gemini 2 张错误取消卡按两组输入验证。双机各 186 项，122 份录件逐项一致。聊天和工作流通过 `MainRuntimeTools`、`ToolDispatcher`、`S317CapabilityGate` 进入同一 `CapabilityBroker`，核对有序回填、拒绝与撤权、父子取消、目标续轮和本机授权。`S327FakeChatPorts`、`FakeWorkflowStore` 和 `FakeOperations` 支持脱离模型与终端验证 UI。S3.28 双机及手机独立候选的桌面读回、S3.29 每台 33 次强停重开均已核实。主机本轮 66 个任务 2,522/2,522、仓库 125/125、跨端工具 14/14、冻结输入 286 项及 `qualityGate` 通过；93 个模块、224 条依赖无环，聊天、提供方、Agent 与工作流无跨域实现层依赖。S4 首派见[当前交接](../handoff-s4.md)。

## 归档口径

时间为 Asia/Shanghai。单元记录按[规则](../rules/rules.txt)归并，提交、输入摘要和分设备结论见回执。桌面、Operit、终端依据[来源锁](../../config/source-lock.json)及[共享 schema 锁](../../config/schema/final-lock.json)。S2 的[核验教训](handoff-s2.md#s2-verification-lessons)和[后续验收](handoff-s2.md#s2-follow-up-acceptance)保留在原归档中。

<a id="s3-29"></a>

## S3.29 测量长对话与故障 · 已签收

- **合同与关键实现**：实现 `2f86949`，`S3.29/implementation` 与 `navigation.views:chat-v2-test`。冻结桌面 `host/plugins/chat/repository/messages.ts:289–305` 定义消息顺序，`src/features/chat/core/middleware/eventBridge.ts:1508–1564` 处理结束、中断与去重；Operit `services/core/MessageProcessingDelegate.kt:531–608` 在取消时保留快照、释放任务。隔离调试页 `debug/chat` 复用聊天面板，覆盖自检、草稿重建和返回。正式聊天链路用固定 343 字节 SSE、7 字节分片检查重复 ID 去重、不同 ID 同文保留及历史读回。长会话交替打开 512 条与 2 条消息，恢复测试在思考与正文块持久化且任务仍运行时强停应用。
- **验证与接续（2026-12-13T21:16:23+08:00）**：[本机记录](../evidence/logs-index-s3-28-29-404248338438-local-20261213.json)对应 `404248338438`。[iPA2475 实测](../evidence/logs-index-s3-29-4845bd8ccc42-ipa2475-20261213.json)使用候选 `4845bd8ccc42`（`893c519` 加 44 项输入，其中 14 项为 S3.29），应用 `04b03f41…`、仪器 `a29af8d7…`。8 个独立方法全部通过；强停与重开配对 33/33，逐任务读回两个块、中断状态及空完成凭据。流式、长会话、重开各预热 3 次、正式 30 次。P50/P95（ms）：首个非空回复状态 163.26/246.78，每轮最长更新帧 30.53/42.66，末条自动可见 431.67/545.55，进程重开 1737.01/1747.05。另用同包复核 90 帧[系统期限与测量边界](../test-limitations.md#s3-29)。2026-12-13T21:37:24+08:00 签收：[V2232A 与集成回归](../evidence/logs-index-s3-29-4845bd8ccc42-v2232a-20261213.json)同包同清单，8/8 独立方法、33/33 强停重开通过。手机同口径 P50/P95（ms）：首个非空回复状态 218.00/253.90，每轮最长更新帧 31.96/59.08，末条自动可见 549.62/716.35，进程重开 2772.40/2970.53。集成回归通过质量门禁、2,522 项主机测试（零跳过）、125 项仓库测试、14 项跨端专项和 286 项冻结输入校验。

<a id="s3-28"></a>

## S3.28 聊天跨端同步 · 已签收

- **合同与关键实现（2026-12-12 至 12-13）**：`S3.28/implementation`，实现 `3f54b54`。冻结桌面 `host/plugins/chat/src/user-message-builder.ts:45–79` 的附件可缺 Android `resourceId`，`host/plugins/sync/src/asset-manifest.ts:24–90`、`asset-sync.ts:99–146` 单独传资产。Operit `data/model/MessageVariantEntity.kt:8–39` 按时间和索引存变体；跨端按桌面消息、块与变体 ID。`MainSyncFactory` 通过 `ChangeTransfer` 在应用行前安装校验附件，发布预留前校验本地字节与远端清单，重发沿用预留报文。仅过滤同批、同库表记录最终删除覆盖的空增改，保留全量回执。历史重试区分聊天、文件和资源 ID，按消息归属、大小和摘要读取；分支在事务外复制，事务内复核版本并改写 ID、路径，失败清理副本。`ChatVariantRow` 每个版本独立成组，按消息区宽度折行。
- **验证与接续（2026-12-13T20:55:10+08:00）**：[本机过程](../evidence/logs-index-s3-28-29-404248338438-local-20261213.json)先后修正沙箱硬链接、分支复用源路径、桌面收到空块和笔记摘要误判。19:51 [旧平板候选](../evidence/logs-index-s3-28-404248338438-ipa2475-20261213.json) 在 400 dpi 横屏切回 B 三次超时。修复后 `4845bd8ccc42` 在 [iPA2475](../evidence/logs-index-s3-28-4845bd8ccc42-ipa2475-20261213.json) 和 [V2232A](../evidence/logs-index-s3-28-333f48a36773-v2232a-20261213.json) 同包通过。手机初次后台冻结超时，诊断轮恢复前台后完成。正式合入从 44 项提取逐字节相同的 30 项 S3.28 实现和测试，14 项 S3.29 调试及测量文件留在隔离工作树。独立候选 `333f48a36773` 在手机完整复跑 10 阶段，桌面读回 4 条消息、6 个块、2 个附件，重复接收稳定；质量门禁、2,518 项单测、125 项仓库测试、14 项跨端专项、286 项冻结输入通过。[回执](../../config/stages/s3-progress.json)接续 S3.29；复验条件见[测试局限](../test-limitations.md#s3-28)。

<a id="s3-27"></a>

## S3.27 聊天 Compose 纵切 · 已签收

- **合同与关键实现（12-10 至 12-12）**：`S3.27/implementation` 前置 S3.10、S3.15、S3.17、S1.11、S1.12、S3.26、S2.G 均已签。由 `WorkspaceChatEntry` 接入既有聊天、变体、工具审批与账本端口。桌面 `BlockingApprovalBar.tsx:175–251` 提供摘要、详情与一次性决策语义；Operit `ChatScreenContent.kt` 参考分区布局。早期[正式发送缺票、输入不可见](../evidence/logs-index-s3-27-local-reverify-20261210.json)与[短横屏审批不可见](../evidence/logs-index-s3-27-completion-checkpoint-20261210.json)在[续验](../evidence/logs-index-s3-27-local-reverify-20261211.json)后收敛：`2355d4f` 固定输入、发送/停止和票据操作；`5e7c358` 显式启动测试宿主；`9afa6ed` 保持软键盘切换中的输入区；`6756c65` 在 UI 审批用例替换原值。[共享输入夹具](../evidence/logs-index-s3-27-ime-047f16c4-20261212.json) `047f16c41523` 落在 `e3bcae4`。12-12 20:52，按用户反馈在 V2232A 截图确认：紧凑面板给设置区只留 16 dp，服务地址仅露 48/195 px，原交集判据漏检。新断言在旧 App 两处复现。`16b08d3` 按实际余高分配展开视口，获焦字段随视口变化自动滚入，收起后保留固定消息与审批操作。两条正式路径共用[六项用例与完整可见判据](../s3-27-test-package.md)。
- **验证与接续（2026-12-12T22:52:03+08:00）**：12-11 的[本机通过](../evidence/logs-index-s3-27-final-local-20261211.json)属于 `2355d4f`，[平板两组各 6/6](../evidence/logs-index-s3-27-tablet-ipa2475-20261211.json)属于 `5e7c358`。12-12 13:01 已更正隔离分支的局部 `next=S3.28` 与回执草稿混用旧结果的问题，正式状态看主线。`6756c65` 的[模拟器四组和 V2232A 两组](../evidence/logs-index-s3-27-6756c65-phone-v2232a-20261212.json)各 6/6，iPA2475 同包默认三轮均 4/6，`S327FormalChatDeviceTest.kt:157`、`S327FormalChatUiApprovalDeviceTest.kt:192` 等待 15 秒超时。仓外 `s3-27-phone-verify-20261212-092002-0hZU1S/tablet-default-6756c65{,-r2,-r3}/` 存 `default.log` 和 `receipt.json`，同级 `tablet-ime-diagnose-6756c65` 为诊断。高窗同 App 改正强制缩高假设后 4/6 → 6/6；`047f16c4` 双机旧用例虽通过，地址栏缺陷另按截图修正。中间候选 `9847dedd` 的平板宿主和旋转采集异常已保留，稳定配置后两组通过；收敛布局参数后以[最终候选 `2a11b5bb9fdb` 与归档](../evidence/logs-index-s3-27-2a11b5bb-20261212.json)为准。构建基线 `e3bcae4` 加四文件补丁与实现提交 `16b08d3` 一致。质量门禁、902 项单测、模拟器五组 30/30 通过；同一对 ARM64 APK 在手机和平板各重建、外部旋转 6/6，32 次输入均回读。手机首组缺 UID 日志，按同包整组复跑计入。审批前后同票据、授权与执行各一次、拒绝和取消无工具副作用，返回后会话和 SQLite 账本一致。双机隔离包已清理，方向、输入法与 ADB reverse 已复核。[回执](../../config/stages/s3-progress.json)接续 S3.28 聊天跨端同步。

## 已签单元的证据口径

- **聊天基础**：2026-11-26 03:05:39，[平板](../evidence/logs-index-s3-01-03-ipa2475-20261126.json)与[手机](../evidence/logs-index-s3-01-03-v2232a-20261126.json)同包各 21 项，共 42 项。前三个单元下列时间为本机登记时间。
- **供应商协议**：2026-11-28 20:15:10，[双机各 186 项](../evidence/logs-index-s3-04-08-dual-device-20261128.json)，共 372 项，122 对录件一致。保留[平板首轮](../evidence/logs-index-s3-04-08-ipa2475-20261128.json)、[手机接入前基线](../evidence/logs-index-s3-04-08-v2232a-baseline-20261128.json)及[隔离候选](../evidence/logs-index-s3-06-08-candidates-20261128.json)。11-28 01:44 记录的基线更正为 `0a367cd`；11-29 22:27 按受测字节补齐 Responses 至端点适配的四个实现提交。
- **流与上下文**：11-29 的[主机切片](../evidence/logs-index-s3-09-10-local-20261129.json)、[上下文等隔离候选](../evidence/logs-index-s3-12-14-isolated-20261129.json)、[平板首轮](../evidence/logs-index-s3-09-14-ipa2475-20261129.json)、[平板补测](../evidence/logs-index-s3-09-14-ipa2475-supplement-20261129.json)与[手机对照](../evidence/logs-index-s3-09-14-v2232a-20261129.json)保留候选过程。增强包每台 197 项；逐单元正式接线后的签收范围见下文。强停恢复只计新进程读回成功，写入端按设计中断。

## S3.01 聊天模型、仓储与 TurnSnapshot

- **合同与实现**：`190daa2` 对照 `host/plugins/chat/repository/{sessions,messages,blocks,load-session}.ts`，映射会话、消息、块与原位变体 JSON。冻结快照，保留未知字段、显式 null 和数字精度。
- **验证**：11-25 22:11:47 [本机](../evidence/logs-index-s3-01-local-20261125.json)；双机各 9 项，含 SQLite 互读、重复快照一致、停止后跨进程读回及桌面精确 64 位整数读回。

## S3.02 供应商接口与配置解析

- **合同与实现**：`58244e5` 对照 `llm/src/{protocol,config_resolution,adapters/registry}.ts`。解析供应商、模型、能力与凭据引用，非法配置在适配器查找、凭据读取和发包前拒绝。
- **验证**：11-26 00:51:48 [本机](../evidence/logs-index-s3-02-local-20261126.json)；双机各 4 项，逐一比对 23 家默认协议、路由和认证模式，8 类非法配置零访问。

## S3.03 单轮流式持久管线

- **合同与实现**：`2dcc935` 对照 `chat-pipeline/src/{execute,incremental-persistence,final-persistence,token-usage}.ts`。`chat.turn_stream` 统一增量保存、终态与用量幂等。
- **验证**：11-26 01:43:46 [本机](../evidence/logs-index-s3-03-local-20261126.json)；双机各 6 项专项、2 项旧入口回归。断流、取消与强停恢复保留部分回复，终态区分成功与中断。

## S3.04 Chat Completions

- **合同与实现**：`cc7b102` 对照 `scripts/provider-protocol-registry.json`、`llm-providers/src/providers/openai-chat.ts` 和 Operit `OpenAIProvider.kt`。十家路由分别处理思考、采样、工具历史与用量。
- **验证**：11-27 17:22:32 [主机回环](../evidence/logs-index-s3-04-local-20261127.json) 48 项；双机各 49 项，覆盖请求、流事件、错误、限流、取消及旧入口。

## S3.05 Responses

- **合同与实现**：`349595e` 对照 `openai-responses.ts`、`openai-codex/protocol.ts` 和 `reasoning_state_scope.ts`。保留工具调用次序和宽整型用量；切换目标时剥离私有回放项。
- **验证**：11-28 20:15:10 双机各 42 项，覆盖 SQLite 读回、同目标回放、合成 Codex 授权与真实 Android Keystore。保留[早期工作区验证](../evidence/logs-index-s3-05-worktree-20261128.json)。

## S3.06 Anthropic

- **合同与实现**：`27b8e3c` 对照 `llm-providers/src/providers/anthropic.ts` 与 `llm/src/adapters/anthropic.ts`。独立处理工具结果、缓存断点、思考签名和流停止原因。
- **验证**：11-28 20:15:10 双机各 22 项；验证同目标签名、跨目标清洗、内联图片、截断工具块拒绝和取消。

## S3.07 Google / Gemini

- **合同与实现**：`2df3a8f` 对照 `gemini.ts`、`gemini-openai-converter.ts`。两个成员共用适配器，按版本与思考档位生成图文、函数及成对历史。
- **验证**：11-28 20:15:10 双机各 38 项；覆盖工具回传、签名隔离、安全拦截、空响应、错误与连接取消。

## S3.08 自定义、本地与中转端点

- **合同与实现**：`4eac16e` 对照 `vendor_models.ts`、`opencode_go.ts`、`generic_openai.ts`。保留显式协议与直连优先级，OpenCode Go 内置模型离线可用，`debug/models` 仅挂调试构建。
- **验证**：11-28 20:15:10 双机各 35 项；真入口列表、流式回复、导航重建、分页、取消及代理 407 脱敏通过。[代理主机补验](../evidence/logs-index-s3-08-proxy-host-20261128.json) 26 项，[公开前复核](../evidence/logs-index-s3-08-publication-20261129.json)另记。

## S3.09 SSE 与流边界

- **合同与实现**：`6eccd94` 对照 `host/platform/util/sse-buffer.ts`、`stream_validation.ts`。`SseDecoder` 区分显式 ID 与继承游标，跨 UTF-8 切片按完整帧交付；缺终态时保留部分正文并结算 `INTERRUPTED`。
- **验证**：11-29 22:27:09 [正式签收](../evidence/logs-index-s3-09-signoff-20261129.json)；每台 23 项及 1 次强停重开，坏帧、HTTP 拒绝与取消单独判定。

## S3.10 块增量与事件顺序

- **合同与实现**：`18a5acc`，受测 `351fa8d`。按 `chat-pipeline/src/{llm-adapter,incremental-persistence}.ts` 保持稳定块 ID、正文与思考顺序、工具参数分片及合法重复，区分同响应显式 ID 重投。
- **验证**：11-29 23:57:20 [平板](../evidence/logs-index-s3-10-ipa2475-20261129.json)、[手机](../evidence/logs-index-s3-10-v2232a-20261129.json)各 17 项及 1 次强停重开，覆盖四协议、任务与供应商接线。工具声明与实际结果分开。

## S3.11 用量归一与预算

- **合同与实现**：`af6d53a` 对照 `usage.ts`、`token-budget.ts`、`budget.ts`、`llm-usage-repo.ts`。同事务保存预算快照，按任务与代际幂等入账，区分真零、缺报与估算。旧实现漏账及轮数越界见[独立合同](../evidence/logs-index-s3-11-kickoff-20261129.json)、[候选](../evidence/logs-index-s3-11-isolated-candidate-20261129.json)。
- **验证**：11-30 03:58:27 [平板](../evidence/logs-index-s3-11-ipa2475-20261130.json)、[手机](../evidence/logs-index-s3-11-v2232a-20261130.json)各 29 项及 1 次重开；UTC 日汇总、取消与拒绝、预算恢复和发包前拦截通过。

## S3.12 上下文编译

- **合同与实现**：`fa0aabe` 依 `context-compiler.ts`、`history-loader.ts`、`prompt-builder.ts` 读取同一快照的历史和有效摘要。裁剪限于请求投影，保留工具身份与原始引用。
- **验证**：11-30 04:03:07 [平板](../evidence/logs-index-s3-12-ipa2475-20261130.json)、[手机](../evidence/logs-index-s3-12-v2232a-20261130.json)各 35 项及 1 次重开；回环核对顺序，超限零请求，取消保留原记录。

## S3.13 附件与多模态

- **合同与实现**：`5c08f7a` 对照 `upload-file.ts`、`canonical-image-payloads.ts`、`deepseek-documents.ts`。草稿保存持久引用，发前重验资源、格式、能力与预算；复用 `PdfSession` 和协议适配器。
- **验证**：11-30 04:06:51 [平板](../evidence/logs-index-s3-13-ipa2475-20261130.json)、[手机](../evidence/logs-index-s3-13-v2232a-20261130.json)各 51 项及 1 次重开；实测 PDFium、PNG、WAV、回环上传与失败保全，跨端验收归 S3.28。

## S3.14 分词与能力目录

- **合同与实现**：`508592f`，受测 `2c275b0`。对照 `tokenizer/core.ts`、`model-capability-registry.json`。两套词表来自锁定的 `tiktoken@1.0.22`（[许可](../licenses/tiktoken-MIT.txt)）；未知模型确认绑定地址、型号及媒体声明。
- **验证**：11-30 04:11:33 [平板](../evidence/logs-index-s3-14-ipa2475-20261130.json)、[手机](../evidence/logs-index-s3-14-v2232a-20261130.json)各 62 项及 1 次重开。精确、采样与启发式估算分别标记，换目标重新确认，超窗零请求。

## S3.15 变体、分支、编辑与重试

- **合同与实现**：`22918cb` 依 `session-branch.ts`、`variant-actions.ts` 和 `history-loader.ts` 复用有序块。SQLite 同事务核对版本，任务账本持有幂等与独立变体运行权。[本机](../evidence/logs-index-s3-15-local-20261130.json)核对仓储和端口。
- **验证**：12-01 16:12:46 [平板](../evidence/logs-index-s3-15-ipa2475-20261201.json)、[手机](../evidence/logs-index-s3-15-v2232a-20261201.json)各 13 项及 1 次新进程读回；覆盖取消、分支父链、编辑回卷、冲突与重试。[手机首轮超时](../evidence/logs-index-s3-15-v2232a-first-attempt-20261201.json)后核对同进程恢复前台再复跑。

## S3.16 工具注册与 schema 目录

- **合同与实现**：`c2a5c56` 按 `agent-tool-descriptors.ts` 与 `executor-registry.ts` 分开描述和执行。运行时持有唯一 `ToolRegistry`，只公开只读 `ToolCatalog`，同名注册拒绝。[本机](../evidence/logs-index-s3-16-formal-local-20261201.json)验证正式装配。
- **验证**：12-01 17:01:46 [平板](../evidence/logs-index-s3-16-formal-ipa2475-20261201.json)、[手机](../evidence/logs-index-s3-16-formal-v2232a-20261201.json)各 3 项，覆盖运行时目录、纯处理器边界和注册冲突。

## S3.17 工具分派与审批

- **合同与实现**：`71e2e97` 对照 `plugin-agent-tools.ts`、`external-data-taint.ts` 和 `connector-executor.ts`。脚本与聊天共用 `MainRuntimeTools` 和 SQLite `CapabilityBroker`，执行前复核信任、参数和预算。[本机](../evidence/logs-index-s3-17-formal-local-20261201.json)核对接线。
- **验证**：12-01 18:10:14 [平板](../evidence/logs-index-s3-17-formal-ipa2475-20261201.json)、[手机](../evidence/logs-index-s3-17-formal-v2232a-20261201.json)各 28 项，含 25 项分派与脚本回归。验证真实 QuickJS 审批、拒绝、撤权、超时与取消；插件和 Connector 使用合成输入。

## S3.18 工具循环与有序并行

- **合同与实现**：`62812bd` 对照 `tool-loop.ts`、`parallel-exec.ts` 和 Operit `OrderedToolResults.kt`。按调用 ID 有序写入后续轮，用量只计一次。[本机](../evidence/logs-index-s3-18-formal-local-20261201.json)覆盖事务回滚及预算；[平板首轮](../evidence/logs-index-s3-18-formal-ipa2475-first-attempt-20261201.json)暴露隔离回环配置预检问题。
- **验证**：12-01 23:30:10 [平板](../evidence/logs-index-s3-18-formal-ipa2475-20261201.json)、[手机](../evidence/logs-index-s3-18-formal-v2232a-20261201.json)各 45 项，含 17 项专项。正式聊天验证审批、取消、限额和异常终止；独立夹具覆盖并行读、同资源串行写与 VFS 完整读回。

## S3.19 工作区与 Agent 编辑

- **合同与实现**：`68f7395` 按 `agents-md.ts` 与 `prompt-builder.ts` 只读取已选项目规则。Broker 批准仅暂存，二次人工审阅后按同一事务核对资源版本、写入和回执。[正式链路复核](../evidence/logs-index-s3-19-r2-formal-review-20261202.json)。
- **验证**：12-02 23:29:51 [平板](../evidence/logs-index-s3-19-22-wired-r2-ipa2475-20261202.json)、[手机](../evidence/logs-index-s3-19-22-wired-r2-v2232a-20261202.json)各 52 项，含 4 项正式入口、3 项资源与并发合同；拒绝、取消及并发编辑均保全原文。

## S3.20 技能加载与依赖声明

- **合同与实现**：`3b98f86` 对照 `skill-injection.ts` 和 Operit `SkillManager.kt`。正式技能宿主和聊天共用本机摘要授信；仅已选、已授信且依赖满足的技能进入当轮请求。[本机](../evidence/logs-index-s3-20-formal-local-20261203.json)复核普通 App 接线。
- **验证**：12-03 01:40:58 [平板](../evidence/logs-index-s3-20-formal-ipa2475-20261202.json)、[手机](../evidence/logs-index-s3-20-formal-v2232a-20261203.json)各 58 项，含 6 项专项。覆盖坏包、缺依赖、重开、撤销与会话隔离；缺依赖返回计划。

## S3.21 PTC 编排

- **合同与实现**：`82ec13f` 对照 `agent-skills/src/tools/ptc-runtime.ts`，在普通 App 构造真实 PTC 服务，脚本和子工具独立审批。[本机](../evidence/logs-index-s3-21-formal-local-20261203.json)核对装配；[手机首轮](../evidence/logs-index-s3-21-formal-v2232a-first-attempt-20261203.json)遇指令预算先终止，夹具改在第二票待审时取消。
- **验证**：12-03 02:51:53 [平板](../evidence/logs-index-s3-21-formal-ipa2475-20261203.json)、[手机](../evidence/logs-index-s3-21-formal-v2232a-20261203.json)用修订后的同包各 64 项，含 6 项专项；验证 QuickJS、完整结果、子审批、取消、唯一终态和重开。

## S3.22 子代理生命周期

- **合同与实现**：`f31f0ea` 按 `subagent-executor.ts`、`subagent-task.ts` 约束工作区、父代际、深度与额度。子请求仅有界文本，SQLite 按调用去重。[本机](../evidence/logs-index-s3-22-formal-local-20261203.json)复核普通 App 构造和恢复。
- **验证**：12-03 03:26:44 [平板首轮被系统强停](../evidence/logs-index-s3-22-formal-ipa2475-first-attempt-20261203.json)后整轮重跑；[平板](../evidence/logs-index-s3-22-formal-ipa2475-20261203.json)、[手机](../evidence/logs-index-s3-22-formal-v2232a-20261203.json)各 70 项，含 6 项专项，覆盖父取消、子失败、投递去重和越权拒绝。

## S3.23 目标与续轮

- **合同与实现**：`5788a0f` 对照 `goal-runtime.ts`、`goal-actions.ts`、`goal-steering.ts`。本机持有续轮权；修复同目标模型确认丢失，换端点或型号仍拒绝。保留[本机](../evidence/logs-index-s3-23-local-20261203.json)、[平板初测](../evidence/logs-index-s3-23-tablet-ipa2475-20261204.json)、[续测](../evidence/logs-index-s3-23-tablet-r2-ipa2475-20261204.json)和[前台宿主中断](../evidence/logs-index-s3-23-tablet-replay-ipa2475-20261205.json)。
- **验证**：12-06 13:37:10 核对宿主进程、前台焦点与生命周期后，[平板](../evidence/logs-index-s3-23-tablet-foreground-ipa2475-20261205.json)、[手机](../evidence/logs-index-s3-23-formal-v2232a-20261206.json)各 79 项，含 9 项专项。[独立跨端补测](../evidence/logs-index-s3-23-cross-device-20261206.json)验证平板和冻结桌面读回正文，目标、续轮权与私有内容留在本机。

## S3.24 记忆与压缩

- **合同与实现**：`7401505` 对照 `compaction-run.ts`、`daily-log-store.ts`，复用 SQLite FTS 和 VFS。事务切换活跃摘要、记录来源和待写分段，事务外可恢复写入；并发冲突保留旧摘要与原消息。[主机候选](../evidence/logs-index-s3-24-host-candidate-20261207.json)与[本机签收](../evidence/logs-index-s3-24-local-signoff-20261207.json)分列。
- **验证**：12-07 18:16:01 [最终受测 `47e2e3d`](../evidence/logs-index-s3-24-final-20261207.json)。首轮工具清单和分段摘要断言失配，按完整 schema 与持久分段修订后双机各 84 项，含 5 项专项。覆盖召回、审批写入、重开、冲突与跨库幂等。

## S3.25 工作流与自动化 Agent

- **合同与实现**：`6ac8e98` 对照 `automation-schedule.ts`、`automation-runtime.ts` 与 Operit `WorkflowExecutor.kt`。图校验、工具审批、调度、通知和运行回执共用正式所有者；修复冷启动装配次序。[本机](../evidence/logs-index-s3-25-local-20261208.json) 2,428 项，模拟器 8 项，冻结桌面读回 Android 更新的定义与两条运行。
- **验证**：12-09 02:47:20 [平板](../evidence/logs-index-s3-25-tablet-ipa2475-20261209.json)、[手机](../evidence/logs-index-s3-25-phone-v2232a-20261209.json)各 92 项，含 8 项专项。手机首轮键盘遮挡和改期竞态经收键盘、滚动及复用正式调度入口纠正。两机 App 与清单相同，手机仪器包有修订，保留该历史差异。

## S3.26 终端与依赖工具

- **合同与实现**：`09e952d` 按 `agent-workspace/src/approval-scope/keys.ts` 绑定命令、目标、身份与代际。复用 ShellRouter、Broker、环境配方和 PTY；接管后收回 Agent 访问权。修复工具探测意外初始化环境。[本机](../evidence/logs-index-s3-26-local-20261210.json)复验受影响 JVM 57 项。
- **验证**：12-10 05:52:48 [平板](../evidence/logs-index-s3-26-tablet-ipa2475-20261210.json)、[手机](../evidence/logs-index-s3-26-phone-v2232a-20261210.json)同包各 105 项，含 13 项专项，另各 1 次镜像预置。手机双服务冲突处理后核对 Shizuku UID `2000`；原验证器缺日志的非零退出保留，以同轮安装账本与环境元数据补证。撤权停止、接管和大结果读回通过。

### 历史集成记录

公开快照及对应 CI：[协议适配](https://github.com/qeryuo112/dstu-android/commit/6fef9b3dba97b937fa73366bfef0a116e2b6f223) / [CI](https://github.com/qeryuo112/dstu-android/actions/runs/46175719169)、[流边界](https://github.com/qeryuo112/dstu-android/commit/79ac0ca1c2d2413c528c3506d4737ea158576cbe) / [CI](https://github.com/qeryuo112/dstu-android/actions/runs/46273484296)、[块增量](https://github.com/qeryuo112/dstu-android/commit/3dc5bf842bfc9df4d4c8ea929327678a6c93c7be) / [CI](https://github.com/qeryuo112/dstu-android/actions/runs/46281541833)、[工具分派](https://github.com/qeryuo112/dstu-android/commit/60e0d7dcfbf9996c27f31bca60120ff2a5c565bb) / [CI](https://github.com/qeryuo112/dstu-android/actions/runs/46669335348)、[工具循环](https://github.com/qeryuo112/dstu-android/commit/a9d44c013f9204c160e98000891babf93b41ad86) / [CI](https://github.com/qeryuo112/dstu-android/actions/runs/46681678981)。这些历史运行的远端 Android 验证受私有桌面基线访问条件限制。现行流程见[公开源码说明](../publication.md)。
