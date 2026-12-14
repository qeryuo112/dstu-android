# S4 交接：文档、媒体、检索与学习引擎

**当前阶段：S4 首批待派工，已签收 0/32。** [S3.G 已签收](archive/handoff-s3.md#s3-g-signoff)。[S4 主线回执](../config/stages/s4-progress.json)的 `next` 指向 S4.01，`readyUnits` 列出可并行启动的单元。首批三个单元均未派工。

## S4 启动前的工程治理 · 2026-12-14T00:31:34+08:00

- **范围与入口**：`5217b44` 将 S4 起的设备验收调整为普通单元验模拟器、阶段出口验手机和平板。`827f93f` 将 JaCoCo 扩至全部 40 个 JVM 测试模块。`af151fa` 将构建所需的公开输入与冻结桌面源码对拍分开，`7d2c02a` 接入 PR 和主线[四组必跑检查](ci.md)。日常从[构建入口](../README.md)开始；实际对拍另按[私有专项](publication.md)准备。
- **本机复验**：57 份设计文件、124 份内容资源与原链路的路径和字节逐项一致。仓库测试 171/171、JVM 840/840、Android 本地单测 1,682/1,682 通过；本机提供了桌面备份夹具。桌面设计与 S3.28 工具回归分别为 7/7、14/14。调试 App 和仪器包构建成功，App 的签名和 16 KiB 对齐通过。S4 首批仍从下表选取。
- **CI 环境复验 · 2026-12-14T10:17:55+08:00**：[公开仓 `0254cdc` 的五个任务](https://github.com/qeryuo112/dstu-android/actions/runs/49136673496)都因 `setup-android@v3` 默认安装旧包 `tools` 而中断。[共享配置](../.github/actions/android-environment/action.yml)改为显式指定 `platform-tools`。在空 SDK 目录用 `sdkmanager` 16.0 复现原错误后，按新配置成功安装 `platform-tools`、Android 36 和 Build Tools 36.0.0；[工作流回归](../tools/ci/workflows.test.mjs)先失败、修复后 6/6 通过。待推送后核对新一轮 `Android required checks`。

## 开工检查

1. 按[开工清单](../AGENTS.md)先读[规则](rules/rules.txt)，再核对[活动计划](../config/planning/active-plan.json)、[S4 单元合同](unit-contracts.md#s4)与[分层执行计划](plans/2026-11-16-native-modular-execution-plan.md#s4)。从集成基线读取[上阶段回执](../config/stages/s3-progress.json)和本阶段回执，逐项核对 `dependencies`、实现目录和公共文件的写入者。
2. 按[来源锁](../config/source-lock.json)核实现有实现、调用链和冻结源码。沿用已签收的共享 schema、资源标识、任务取消与授权端口。先确定每个用例的输入、动作、预期和验证层级，再按[派工流程](plans/2026-11-16-native-modular-execution-plan.md#agent-workflow)登记基线和独立工作树。
3. 涉及平台能力或界面时，按[设备差异设计](plans/2026-11-16-native-modular-execution-plan.md#device-design)列出触发条件、分支与回退。单元签收在 Android 模拟器执行适用用例，在“验证结论与接续”记录结果、[证据索引](evidence/README.md)、S4.G 待验用例 ID 与参数。S4.G 汇总去重，同一候选在手机和平板分别实测。适用条件和缺证处理见[设备测试规则](device-acceptance-prerequisites.md)与[测试局限](test-limitations.md)。

## 首批并行单元

三项共用前置 S3.G。开工前在仓库根执行 `node tools/planning/verify-plan.mjs --query <单元编号>`，核对当前卡及来源映射。

| 单元 | 其余前置 | 写入边界和验收重点 |
| --- | --- | --- |
| S4.01 建引擎来源与构建矩阵 | S0.14、S1.01 | 独占引擎构建清单和公共构建配置。按 `engineId` 核对版本、许可、运行资源、目标 ABI 与可重建摘要，逐项验证来源和独立构建。 |
| S4.23 实现分块与资源文本抽取 | S1.13 | 在 `features/search/` 复用文档模型，核对页、偏移、类型、质量过滤、UTF-8 边界和引用回链。 |
| S4.28 完善 FSRS 记忆模型 | S1.18 | 在 `engines/fsrs/` 实现数值算法与向量测试。按参数版本对拍固定与随机向量，核对非法参数和边界值。 |

按[补位和汇合点](plans/2026-11-16-native-modular-execution-plan.md#s4)逐项集成，依赖以主线签收为准。公共配置由 S4.01 统一处理，调度和训练分别归 S4.29、S4.30。

## 从 S3 接续

- [S3.G 复核记录](archive/handoff-s3.md#s3-g-signoff)与[出口证据](evidence/logs-index-s3-g-20261213.json)区分本机回归和各单元双机实测。聊天、工作流的 UI 通过端口验证；引擎句柄、进程与预算由适配层持有。
- S3.24 已用 SQLite FTS 完成记忆检索。S4.27 接入混合检索时沿用查询端口，复验召回、引用、摘要与取消行为。S3.28 的聊天附件往返和 S3.29 的长会话测量可作集成回归基线；每个引擎的语料、故障和预算按 S4.03 及对应操作卡取证。
- 单元开工后在本页按“合同与关键实现”“验证结论与接续”归并记录，时间使用 Asia/Shanghai。签收时关联实现提交、受测候选与证据，更新主线回执及可派工清单。
