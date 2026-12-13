# Android 工程质量与 CI

## 检查入口

在仓库根执行：

```bash
npm run verify:repository       # 模块与覆盖范围、公开与冻结输入、证据索引、计划、导出边界
npm run test:repository         # 仓库、归档、CI 合同与工具回归
npm run quality                # 格式、模块、架构/复杂度、build-logic 测试、覆盖率
node tools/ci/unit-tests.mjs jvm
# 下面的 Android 分片先按「原生构建输入与证据」准备资源与引擎
node tools/ci/unit-tests.mjs android
bash tools/ci/device-tests.sh   # 已启动的专用测试设备；不要选择日常使用设备
```

本机 Gradle 缓存/SDK 由 `node tools/s1/gradle.mjs` 配置；直接运行分片或设备脚本时
显式设置 `ANDROID_HOME`、`GRADLE_USER_HOME`，多设备时设置 `ANDROID_SERIAL`。
设备脚本只运行 DataSpaceAndroidTest、NetworkAndroidTest、AndroidKeystoreDeviceTest，
不执行进程死亡、SAF picker、真实 Shizuku Binder 或用户生物识别操作。

## Pull request 与发布检查

`android.yml` 对 `main`、`release/**` 的 push/PR 运行，也支持手动调用与 release 复用。
PR 与主线均执行四组检查：`contracts` 仓库合同与工作流语法，`static` 格式、架构、build-logic 及资源生成，`unit` JVM/Android 单测、JaCoCo 与 APK 核验，`device` API 26/36 模拟器仪器测试。
`Android required checks` 要求四组结果齐全且全部为 `success`。失败、取消、跳过或缺失均阻止通过。
仓库管理员应把该名称设为分支保护必需检查（本次只修改仓库代码，不修改 GitHub 账号设置）。
普通 CI 只读源码；PR 缓存只读，禁止使用 `pull_request_target` 或向 PR 注入桌面访问凭据、签名密钥。私有桌面源码对拍由持有者在可信环境[单独执行](publication.md)。
所有 job 有超时；PR 新提交取消旧 CI，主线和发布不自动取消。

JUnit4 保留；同步流水线的新回归测试使用 Truth 1.4.5，避免整仓测试框架迁移。
单测分片从显式登记模块生成，实际模块数以当次分片清单为准。新插件类型无法分类时检查失败。
独立桌面备份 oracle 依赖 `S214_DESKTOP_FIXTURES`/Node 24，现有 3 个可选互操作用例
缺少该输入时仍会按原合同跳过；CI 报告会显示 skipped，不代表桌面整体验收。

## 门禁范围

- **格式**：Spotless 8.12.0 / ktlint 1.8.0，规则见 `.editorconfig`。
  固定 ratchet 基线在 `config/quality/format-baseline.txt`。从该提交之后变更的文件全部受检，
  包括已经合并到 main 的变更；不使用当前 HEAD/origin/main 作为默认比较目标，防止空 diff 绕过。
  第一次接入不重写历史全仓；`spotlessApply` 可修复当前变更。
- **覆盖率**：JaCoCo 0.8.13 按模块统计全部 `main` 类的行覆盖率。[范围与门槛](../config/quality/coverage.properties)必须与 [JVM 单测分片](../tools/ci/modules.mjs)一致。新增 JVM 测试模块时同步登记并提交测试。执行 `node tools/s1/gradle.mjs coverageReport verifyCoverage`，逐模块查看 `build/reports/jacoco/test/` 下的 XML 和 HTML。
  - 扩围基准为 40 个 JVM 测试模块。29 个模块执行至少 60% 的行门槛，包括原有 `:core:common`、`:services:backup:backend`、`:services:providers:backend`。其余 11 个首次纳入的模块按各自实测值设置防回退线；补测达标后转入常规门槛。新模块默认 60%。
  - 任一模块不足都失败，不能靠其他模块的高覆盖率抵消。漏项、重复登记、无效阈值或缺执行数据均须排查。Android 本地单测和仪器测试单独报告，不合入这个分母。
- **模块登记**：保留 reviewable 显式 `include`；双向检查扫描 app/core/services/features/platform/engines/benchmark，
  拒绝漏登记、无构建文件的登记以及重复登记。可选 `:benchmark:startup` 仍只由
  `-Pdstu.benchmarkApp=true` 启用；校验并不擅自启用它。
- **仪器测试**：API 26 和 36，x86_64 default 镜像，自动执行平台测试并上传 JUnit/XML、设备属性、logcat。
  执行条目检查拒绝空套件或全部 skipped。基础平台套件只覆盖上述三个测试类。S4 起普通单元在模拟器上执行该单元适用用例；每个阶段 `.G` 汇总后在同一集成候选上分别验收手机和平板，见[设备测试规则](device-acceptance-prerequisites.md)。

## 原生构建输入与证据

CI 使用[环境脚本](../.github/actions/android-environment/action.yml)配置 Node.js 24、JDK 17/21、SDK 36 与 build-tools 36。仓库检查核对已提交的 [Android 构建输入](../config/publication/build-inputs/)，无需访问私有桌面仓。`node tools/s1/content-fetch.mjs` 准备锁定的公开 npm 包；设计和内容检查会核对来源摘要、字体与许可。终端使用仓内审阅过的来源。

Android 单测与 release 另准备固定 NDK 29.0.13846066 rc3、Rust 1.99.0、FSRS Cargo.lock 下载，
配置工具链后运行 `node tools/ci/native-inputs.mjs` 和 `node tools/s1/pdf-fetch.mjs` 准备固定 QuickJS/Zstd/PDFium 源码和 Cargo 缓存，构建脚本校验摘要并离线编译。重型 PDFium 冷构建会更慢。
CI 报告保留 14 天，release artifact 保留 30 天；长期验收需归档到持久 artifact 存储并提交索引。
原始 `logs/` 永不提交，历史日志查找和校验见 `docs/evidence/README.md`。

## 签名与发布

管理员创建 GitHub Environment **android-release**，设置审批规则，并添加：

- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

`vMAJOR.MINOR.PATCH` 标签触发 `android-release.yml`；手动运行也必须选择现有版本标签。
版本仍走 `tools/baseline/version.mjs` 唯一映射，拒绝早于 0.21.0 的发布。
先调用完整 Android CI，再进入受保护的签名 job。缺任一签名输入直接失败，不回退 debug key。
密码只从环境变量传入 Gradle，临时 keystore 在退出时删除；不写入源码、报告或构建参数。
签名后校验 APK 包名/版本/SDK/ABI/16KiB 对齐和 release 非 debuggable、APK v2 签名，
以及 AAB 的 JAR 签名；上传 APK/AAB/SHA256SUMS，创建 **草稿** GitHub Release。
人工审阅后才公开，流水线不自动发布到商店。

本地可不提供签名环境直接构建 unsigned release；若要试签名，请使用专用测试 keystore。
本次签名流程实测使用已删除的一次性密钥，产生的测试签名包不是可分发正式版本。

## 2026-11-23 公开仓库兼容

公开源码使用独立历史和固定的纯源码格式基线，不上传旧logs/截图提交。
计划与冻结输入校验改用摘要锁定的源码副本/清单，仍可在不持有私有历史时运行当前CI；
完整S0历史重放要求显式`DSTU_PRIVATE_HISTORY`，详情见`docs/publication.md`。
