# S3.27 聊天 Compose：共用测试包与回放

签收候选和失败日志见[单元交接归档](archive/handoff-s3.md#s3-27)，判据见[测试局限](test-limitations.md)。按[设备测试规则](device-acceptance-prerequisites.md)选目标，真机操作须有本轮授权。

## 一份清单，按目标传参

模拟器、手机和平板共用下列六项。封包时从本节生成一份 `selectors.txt`，每行一个方法，保留末尾换行；三个目标复用同一文件。修改清单时核对候选源码中的测试方法，并重新封包。每组在同一仪器进程执行。

```text
com.deepstudent.app.workspace.S327ChatSurfaceDeviceTest#surfaceRendersBlocksDecidesOnlyThisTaskAndKeepsBuiltInInput
com.deepstudent.app.workspace.S327FormalChatDeviceTest#formalWorkspaceSendsOneTurnAndKeepsTheSessionAfterBack
com.deepstudent.app.workspace.S327FormalChatApprovalDeviceTest#oneApprovalRunsTheFixtureToolAndSurvivesActivityRecreate
com.deepstudent.app.workspace.S327FormalChatApprovalDeviceTest#deniedApprovalHasNoToolSideEffect
com.deepstudent.app.workspace.S327FormalChatApprovalDeviceTest#cancelBeforeApprovalStopsExecutionAndContinuation
com.deepstudent.app.workspace.S327FormalChatUiApprovalDeviceTest#chatSurfaceSendsApprovesOnceAndKeepsTheTicketAcrossRecreate
```

依次验证：模拟数据下的界面与输入、正式入口发送及返回、批准后单次执行、拒绝无副作用、取消撤回审批、正式 UI 发送与批准后的票据和账本。审批用例在待批时分别触发 Activity 重建和外部旋转。

| 目标 | 环境参数 | 必测模式 |
| --- | --- | --- |
| API 36 x86_64 模拟器 | 窄窗和宽窗，确认硬件键盘配置允许软键盘显示 | 每个窗口各重建、旋转一次 |
| V2232A 手机 | ARM64，覆盖短横屏 | 重建、旋转各一次 |
| iPA2475 平板 | 与手机同一对 ARM64 APK，记录实际可用宽高和输入方式 | 重建、旋转各一次 |

使用设备内回环 HTTP/SSE、合成模型和实际 Android SQLite。正式发送和 UI 审批共用 `S327ChatInput`。点击前滚动并重取唯一可用字段，确认设置展开、字段聚焦和软键盘可见。对服务地址、模型和窗口三个单行字段，在布局连续两次稳定时及整段替换后，要求整个字段位于可用窗口内，裁剪前后边界与尺寸相差至多 1 px，底边不超过消息栏顶部。获焦后由产品自动带入视口，测试不代替用户补滚；仅普通消息保留按需滚动。收起键盘后复核值、设置、输入及发送。

按隔离应用 UID 保留 `S327Input` 的阶段、状态及几何信息，核对 `fieldHeight`（可见/原高）、`fullyVisible`、`messageTop` 与 `visibleBottom`。只露边框也会满足窗口交集和语义写入，判为遮挡。诊断时在合成地址获焦、键盘稳定及回读时截取隔离应用画面，确认光标与输入文字可读，图片只存仓外。

复现高度假设时，给 API 36 模拟器附加 `1600×2400 / 160 dpi` 高窗参数，运行同一清单的重建模式。对照 `field_ready_before_ime`、`layout_stable_with_ime`、`replacement_readback` 和 `settings_value_and_composer_restored`。结合 `ime`、`imeBottom`、`chatHeight`、`composerHeight` 判断是否实际发生布局切换。此参数用于回归定位，手机和平板仍分别执行表内两种模式。

## 封包和安装核对

1. 在仓库外保存 `SOURCE_REVISION`（40 位源码提交）、`selectors.txt`、两份 APK 及相对文件名清单 `SHA256SUMS`。若包来自未提交工作树，`SOURCE_REVISION` 仅标记基线；用 `CANDIDATE.json` 的 `candidateId`、`SOURCE_FILES.sha256` 和证据归档中的对应补丁共同定位实际输入。先校验 APK 摘要与清单，再把候选标识和安装读回结果写入本次记录。主机和模拟器结果查 `local-results.json`，真机结果按设备单独留证。
2. 每种 ABI 各自核对。在封包目录执行 `sha256sum -c SHA256SUMS`。用 SDK build-tools 36.0.0 的 `aapt`、`apksigner`、`zipalign -c -P 16 4` 核对 ABI、v2 签名、同一证书及对齐。`app-debug.apk` 是 `com.deepstudent.app.s2device`；`app-debug-androidTest.apk` 是 `com.deepstudent.app.s2device.test`，目标为前者。
3. 确认设备序列号、型号、API、ABI 和目标用户。下例只适用于已核对的用户 `0`。保留正式 App 包、UID、ADB reverse、方向与输入法配置基线。若已有同名隔离包，先查明归属。只安装本轮隔离包，读回两份 `base.apk` 摘要并与封包逐一核对。

## 两种模式共用执行入口

从仓库根执行。先设置已核对的设备序列号 `serial`、封包绝对路径 `candidate` 和仓库外全新的结果目录 `out`。每个目标和窗口使用独立目录，重跑另开目录。默认组和旋转组分别留日志。

```bash
set -euo pipefail
: "${serial:?}" "${candidate:?}" "${out:?}"
selection=$(paste -sd, "$candidate/selectors.txt")
runner=com.deepstudent.app.s2device.test/androidx.test.runner.AndroidJUnitRunner
replay() {
  local mode=$1
  shift
  adb -s "$serial" shell -n am instrument --user 0 -w -r \
    -e class "$selection" "$@" "$runner" | tee "$out/$mode.log"
}
replay default
```

默认组在待审批时重建 Activity。旋转组在同一终端继续执行以下命令；另开终端观察隔离 App UID 的 `S327Rotation` 标签。

```bash
replay rotation -e s327Rotation external
```

出现 `stage=await_rotation` 后，在 **45 秒内**触发实际方向变化，保留 `stage=rotation_observed`、方向及 `widthDp`、`heightDp`。若旋转锁阻止切换，按授权处理前置并完整复跑。仅重建 Activity 不计为旋转。

两组都要确认重回聊天页后同一票据仍为 `WAITING_APPROVAL`，没有提前授权或工具结果，输入、停止、批准和拒绝可见可用。批准后必须 `COMPLETED`，只执行一次、授权一次，用量和 SQLite 记录一致。另行体验长详情、模型设置、返回和阅读。

## 结果校验与清理

在仓库根一次核对两个日志。先比对封包与本页清单，再检查每组的实际方法和终态；旋转方向证据单独核验。

```bash
node --input-type=module - "$candidate/selectors.txt" "$out/default.log" "$out/rotation.log" <<'NODE'
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { parseInstrumentResults } from './tools/s2/s2-16-18-results.mjs';
const [selectors, ...logs] = process.argv.slice(2);
const source = readFileSync('docs/s3-27-test-package.md', 'utf8');
const expected = source.match(/```text\r?\n([\s\S]+?)```/)[1].trim().split(/\r?\n/);
const wanted = readFileSync(selectors, 'utf8').trim().split(/\r?\n/);
assert.deepEqual(wanted, expected);
assert.equal(wanted.length, 6);
assert.equal(new Set(wanted).size, 6);
assert.equal(logs.length, 2);
for (const log of logs) {
  const actual = parseInstrumentResults(readFileSync(log, 'utf8'), wanted.join(','), 6);
  assert.deepEqual(actual, [...wanted].sort());
  console.log(`${log}: 6/6 passed`);
}
NODE
```

失败、跳过、漏跑和诊断轮独立留证。无论结果如何，核对安装摘要后仅卸载本轮安装的两份隔离包，恢复本轮改变的设备设置，回读正式 App 和 ADB reverse 基线。按[归档说明](evidence/README.md)保全原始结果和 APK，核对索引后再登记覆盖范围。
