# 文档入口

## 当前执行

先按[开工阅读清单](../AGENTS.md)完成首读。下面按开发时要回答的问题导航。

| 要确认什么 | 从哪里查 |
| --- | --- |
| 当前做到哪里、哪一项已签收？ | [主线 S4 回执](../config/stages/s4-progress.json)的 `units`、`readyUnits`、`next` 和 `s4GateAccepted`；[S4 交接](handoff-s4.md)列出开工条件与写入边界 |
| 本单元交付什么、代码放在哪里？ | [功能与单元验收合同](unit-contracts.md)、[分层与并行执行计划](plans/2026-11-16-native-modular-execution-plan.md)、[派工与收尾](plans/2026-11-16-native-modular-execution-plan.md#agent-workflow) |
| S4 起哪些单元能一起做？ | 查[滚动派工与写入冲突](plans/2026-11-16-native-modular-execution-plan.md#parallel)，各阶段列出首派、补位和汇合点。按 `--query` 的 `dependencies` 对照主线签收记录，再核对文件和设备占用。 |
| S4 起何时测模拟器、手机、平板？ | 开发前查[设备差异与代码分支](plans/2026-11-16-native-modular-execution-plan.md#device-design)，按[设备测试规则](device-acceptance-prerequisites.md)在单元验模拟器、各阶段 G 汇总验手机和平板 |
| 哪些结果能复用、还缺什么证据？ | [测试局限与复验条件](test-limitations.md)、[S3.27 聊天回放说明](s3-27-test-package.md)、[证据归档与索引](evidence/README.md) |

在仓库根用主线回执的 `next` 查询单元前置、现行卡与历史场景映射，或查看阶段出口的前置清单。出口签收状态以阶段回执为准：

```bash
unit=$(node -p "require('./config/stages/s4-progress.json').next")
case "$unit" in
  *.G) node -e 'console.log(require("./config/execution-plan.json").stageExits.find(x => x.id === process.argv[1]))' "$unit" ;;
  *) node tools/planning/verify-plan.mjs --query "$unit" ;;
esac
```

在隔离分支上先核对 `git show main:config/stages/s4-progress.json`，再用主线的单元 ID 查询。校验器汇总的 `next` 来自当前工作树的 S4 回执；并行派工按主线 `readyUnits` 逐项复核。

## 工程与验证

- [CI、质量门禁和签名发布](ci.md)：仓库检查、单测分片、平台仪器测试及发布要求。`npm run verify:repository` 包含文档和冻结引用校验；`npm run test:repository` 运行仓库工具回归。
- `node tools/s1/gradle.mjs verifyArchitecture verifyComplexity` 检查 Android 架构与复杂度。`npm run verify` 回放只读 S0 快照，`npm run verify:s1` 检查当前工程。设备验收按各单元的适用矩阵单独执行。
- [公开源码与私有历史](publication.md)：独立公开目录、证据脱敏与冻结输入兼容校验。

## 历史交接与阶段入口

- [S0 交接归档](archive/handoff-s0.md)：冻结基线与 [S0.G / M0 签收](../config/s0-g-main-review.json)。
- [S1 交接归档](archive/handoff-s1.md)：S1.01–S1.27 的实现与验收记录及 [S1.G / M1 签收](../config/stages/s1-progress.json)。
- [S2 交接归档](archive/handoff-s2.md)：S2.01–S2.31 与 [S2.G / M2 签收](archive/handoff-s2.md#s2-g-signoff)，含[补测闭环与后续验收](archive/handoff-s2.md#s2-final-test-coverage)。
- [S3 交接归档](archive/handoff-s3.md)：S3.01–S3.29、[S3.G 签收](archive/handoff-s3.md#s3-g-signoff)与[阶段回执](../config/stages/s3-progress.json)。

四份归档均校验字节数与 SHA-256。S0、S1 的旧相对引用按原位置理解；S2 原文中的下一阶段链接对应上方 S3 归档。

## 计划版本与冻结依据

[活动计划登记](../config/planning/active-plan.json)关联唯一执行计划、单元合同、历史编号映射、当前交接和冻结引用。合同覆盖 305 个主单元和 10 个出口。S4–S9 共 193 个单元按依赖并行，前一阶段出口签收后开放，主智能体逐项集成。

2026-11-23 插入 S2.16–S2.18 三项兼容补修，旧 S2.16–S2.28 顺延为 S2.19–S2.31。[冻结历史队列](../config/execution-plan.json)保留 302 个主单元、10 个出口、1,774 张卡和 3,198 个场景。S0.G 绑定的原计划字节与行号从 Git `36511a1ba27ef2db7c45636162575a2b1c6564e8` 读取并校验。参考源码修订按[来源锁](../config/source-lock.json)定位。
