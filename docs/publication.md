# 公开源码与私有开发历史

用户于2026-11-23明确要求：**不把旧日志和截图一起公开**。

## 公开内容

公开仓库从独立的 Git 对象库建立，不 clone/fetch 私有仓库历史，不复制 `.git`，不推送旧 refs/tags。
首个提交只有格式比较所需的 Kotlin 源文件及许可证；下一提交导入当前已审阅源码。
它不是私有旧提交的后代。公开目录可正常 clone、开发和提交，新代码继续受固定格式基线约束。

排除 `logs/`、artifact、缓存、截图、签名密钥和发布二进制；只允许两份已审阅的 synthetic legacy
ZIP 测试夹具。`.agent-memory/` 和 `.workspace-recovery/` 只供本机使用，即使误加入 Git，导出和仓库检查也会拒绝。Git 中的证据索引仅提供路径/大小/摘要，不公开归档正文。
索引中的私有绝对存储路径在导出时替换为 `PRIVATE_ARTIFACT_ROOT`；需要原始证据时由持有者自行设置
`DSTU_EVIDENCE_ROOT`，不从公开仓库获取它们。

## 双目录工作流

- 私有开发目录：`/home/xutao/deepstudent/dstu-android`，保留完整旧历史，不设置公开远端。
- 公开推送目录：`/home/xutao/deepstudent/dstu-android-public`，只保存独立的源码历史。

提交私有源代码后，显式导出：

```bash
node tools/publication/export.mjs /home/xutao/deepstudent/dstu-android-public
```

导出器要求两个目录不包含彼此、工作区干净；既有目标必须是本工具生成的公开目录，
有本地改动时拒绝覆盖。后续导出生成新的源码快照提交，保留同一个公开格式基线。
**该命令不推送。** 在公开目录执行检查后再 `git push origin main`；不要在私有目录添加公开origin或使用mirror push。

`npm run verify:repository` 在公开目录还会扫描所有可达提交的文件树，拒绝raw logs、截图、未审阅归档等。
索引允许，归档正文不允许；公开目录不使用对象alternates来引用私有对象库。

## 没有旧历史时的校验

`config/publication/s0-inputs.json` 记录冻结S0的286份源码/合同及249份私有证据的大小/SHA-256，
清单整体SHA-256固定在`tools/publication/frozen-inputs.mjs`中。唯一附带的旧正文是**功能计划源文档**，
不是日志、截图或验收报告。其字节再受原S0摘要校验，用于现有计划修订合法性检查。

- `verify:repository`、`test:repository`、`qualityGate`和当前构建/测试不要求私有Git祖先。
- `node tools/s1/frozen-inputs.mjs` 在有原始 Git 历史时逐项比对，否则使用摘要锁定的公开清单。两条路径都检查 286 份冻结输入和 249 条历史证据索引。独立命令只读本仓，输出的 `verificationSource` 标明依据，`sourceCheckouts` 为空。完整 S0 重放和 `verify:s1` 则另行校验同级桌面仓、Operit 和 terminal 的提交、文件树及已跟踪文件状态。
- `npm run verify` 是完整历史S0重放。公开仓库必须显式提供`DSTU_PRIVATE_HISTORY`指向保留的私有仓库。
  缺少历史时退出失败并说明要求，不虚报通过，也不自动下载私有历史。
- `verify:progress` / `verify:s1` 等历史回执验证仍要求持有私有artifact。
  不把仅校验索引摘要称为已复跑当年的真机验收。

发布前在实际公开目录执行：

```bash
npm run verify:repository
npm run test:repository
node tools/s1/frozen-inputs.mjs
node tools/s1/gradle.mjs qualityGate
```

公开默认许可证为AGPL-3.0-only，第三方原许可保持不变。源码发布不附带APK/AAB、rootfs或私有证据资产。

## 公开构建与私有对拍

日常仓库检查、质量门禁、Android 构建及 PR 均使用仓内输入与锁定的公开依赖。发布工作流的签名凭据仍由受保护环境管理。公开导出只带 Android 已采用的图标路径、必要许可文本、合成坏 PDF 样本和公开包元数据，保留冻结摘要校验。禁止导出桌面源文件、完整桌面依赖树、缓存和原始证据。

1. **验证源码快照**：按上方四条命令执行。显式获取公开包、原生工具链与调试 APK 的步骤见[构建入口](../README.md)。复核独立性时，在没有同级 `dstu-node/` 和 `Operit/` 的目录完整克隆公开历史，使用公共工具缓存，禁用 Gradle 构建缓存重跑生成器，避免旧产物掩盖漏项。
2. **核对冻结桌面来源**：在可信工作区按[来源锁](../config/source-lock.json)准备同级 `dstu-node/`、冻结的 npm 依赖和 Chromium。执行 `npm run verify:desktop-inputs`，核对设计、内容、PDF、FSRS 参考源，并运行 S3.28 桌面和设备脚本的工具回归。两套脚本会间接导入桌面端的 `lossless-json.ts`，因此归入这项检查。缺输入或摘要不符时按锁恢复后重试。
3. **重放历史**：私有 Git 祖先和归档按上节单独准备。公开输入校验、源码对拍、历史重放和[阶段设备验收](device-acceptance-prerequisites.md)各自记录结果。
