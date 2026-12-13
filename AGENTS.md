# dstu-android 开工阅读清单

这里集中登记开工要读的路径，不另立项目规则。主线程和每位专属子智能体均按以下顺序执行。开发、续作、排查、测试、打包、文档维护或清理工作区，都从第一批开始。

## 第一批：只读项目红线

- **唯一文件：[docs/rules/rules.txt](docs/rules/rules.txt)**。在外层工作区可直接读 `dstu-android/docs/rules/rules.txt`，本机绝对路径是 `/home/xutao/deepstudent/dstu-android/docs/rules/rules.txt`，不必先查路径。
- 第一项且唯一的操作是单独完整读取该文件。读完前禁止做任何其他事：不发进度说明，不列目录或搜索，不查 Git，不建待办或启动子智能体，不运行命令，不改文件，不与其他工具并行。分页时只续读同一文件；无法完整读取就停止并告知用户，不用摘要或记忆代替。
- `rules.txt` 是项目红线。不得违反其中规则

## 第二批：核对计划、交接和前置

按本轮范围读取以下资料。所有路径均相对 `dstu-android` 仓库根目录。

- 主智能体用 [执行计划 §4.1](docs/plans/2026-11-16-native-modular-execution-plan.md#agent-workflow) 开工、派工和收尾。子智能体完成独立首读后，先读任务单给出的绝对路径：本轮共享记忆的 `index.md` 和指定事实；没有共享记忆则按以下清单定向查阅。
- 子智能体核对本轮、单元和版本后，可复用探索者或主智能体已查证的背景，按任务定向补读，不再通读同一批资料。项目红线、适用的 `AGENTS.md`、直接影响本人改动或用例的源码仍要亲读；主智能体仍直接核对计划、前置和决定方案与断言的关键源文件。

1. [config/planning/active-plan.json](config/planning/active-plan.json)：确认生效计划、现行编号与历史编号映射、当前交接路径。阶段切换后以登记为准，不继续使用旧一阶段的入口。
2. [分层与并行执行计划](docs/plans/2026-11-16-native-modular-execution-plan.md)：读 §4.1、§4.2 和本单元所在段；S4 起按 [§4.5 并行派工](docs/plans/2026-11-16-native-modular-execution-plan.md#parallel)核对阶段出口、实际依赖和写入范围。查[单元合同](docs/unit-contracts.md)核对交付物与验收条件，[冻结索引](config/execution-plan.json)仅查历史卡与场景。
3. 读 [S4 回执](config/stages/s4-progress.json)的 `readyUnits`、`next`、已签单元及其前置，再读 [S4 交接](docs/handoff-s4.md)。阶段入口核对 [S3 回执](config/stages/s3-progress.json)与 [S3.G 签收](docs/archive/handoff-s3.md#s3-g-signoff)。上游基础端口查 [S2 回执](config/stages/s2-progress.json)。S2 的[核验教训](docs/archive/handoff-s2.md#s2-verification-lessons)和[后续验收](docs/archive/handoff-s2.md#s2-follow-up-acceptance)见归档；更早的前置查 [S1 回执](config/stages/s1-progress.json)、[S0.G 主审回执](config/s0-g-main-review.json)与对应归档。
4. [config/source-lock.json](config/source-lock.json)：确定只读参考仓库、冻结提交和 terminal 子模块。涉及共享 schema 时查 [config/schema/final-lock.json](config/schema/final-lock.json) 及适用的补充锁；涉及同步、资产、备份等合同，从计划定位对应的 `config/contracts/`、冻结输入与夹具。
5. 涉及界面或系统能力，方案和用例设计前先读[设备差异设计](docs/plans/2026-11-16-native-modular-execution-plan.md#device-design)和[设备测试规则](docs/device-acceptance-prerequisites.md)。S4 起按普通单元模拟器、各阶段 `.G` 手机与平板集中实测安排共用用例、参数和专项。实际操作真机以本轮授权为准。
6. 按任务补读：[docs/README.md](docs/README.md) 是资料导航；构建和打包查 [README.md](README.md) 及 [docs/ci.md](docs/ci.md)；核验证据、整理日志查 [docs/evidence/README.md](docs/evidence/README.md)；判断覆盖范围查 [docs/test-limitations.md](docs/test-limitations.md)。公开源码或发布另查 [docs/publication.md](docs/publication.md)，读到说明不等于获准发布。

读完规则后，可用 `node tools/planning/verify-plan.mjs --query <现行单元 ID>` 查当前卡、前置和历史映射，并核对适用证据。计划校验器从本地 S4 回执读取 `next`。隔离工作树按 `git show main:config/stages/s4-progress.json` 核对可并行单元及集成顺序。前置未签收时仅做规则允许的隔离准备，不接正式调用链、不推进签收。

## 第三批：新单元或新功能的冻结源码

- 冻结仓库按 `config/source-lock.json` 定位：`/home/xutao/deepstudent/dstu-node`、`/home/xutao/deepstudent/Operit`；涉及终端时再查 `/home/xutao/deepstudent/Operit/terminal`。只读冻结修订，不追新上游；进入具体目录时再读适用的 `AGENTS.md`（如有）。
- 按 `rules.txt` 第 6、7、13 条分工。子智能体查指定源码与测试，只交位置、调用事实、差异和实际搜索范围；主智能体亲读关键路径，把来源、合同、采用方式和差异追加到当前交接。主智能体独立定方案和测试用例，再向编码者交付写入范围、步骤、预期与证据要求。
- 向用户简要说明本轮交付和验证；涉及目标取舍或权限边界，先由用户决定。并发安排、复验及签收遵循 `rules.txt` 和执行计划 §4；未授权的真机、推送或发布不执行。
