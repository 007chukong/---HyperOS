# 轻回（QingHui）合并说明 — HyperIsland 1.0

本文说明 `huiyuanhenzhuai/QingHui` 如何并入 `1812z/HyperIsland`（基线 `v3.3.8`），以及合并后
每个 APP 独立开关的实现方式与安全边界。

## 一、安全边界（最高优先级）

1. **作用域没有扩大。** `android/app/src/main/resources/META-INF/xposed/scope.list` 与基线完全一致
   （9 个包），新增 Hook 只挂在 `com.android.systemui` 分支。
2. **不注入任何业务 APP 进程。** 轻回的全部 Hook 都在 SystemUI 内；唯一跨进程的动作是用户主动
   点击「回复」后，由 Root 子进程（`RootWindow`）调整小窗与注入点击，这条路径原本就存在于 HyperIsland。
3. **硬性排除 33 个包名。** 金融 / 支付 / 社交聊天 / 绑定支付的电商在 `QuickReplyPolicy.HARD_EXCLUDED`
   里硬编码，写进白名单也不生效；设置页里灰显且不可勾选。
4. **`dumpsys` 兜底仅微信可用。** `EditorTap.sample()` 首行即 `if(!wechat()) return null;`，
   其它 APP 只走标准 Accessibility 节点树，不再读系统 View Hierarchy。
5. **配置被篡改也无害。** `QuickReplyPolicy.update()` 读入时按包名形态正则过滤，并剔除硬性排除项与微信。

## 二、逐 APP 开关的实现

| 层 | 位置 | 作用 |
| --- | --- | --- |
| 配置键 | `pref_quick_reply_enabled` / `pref_quick_reply_packages` / `pref_quick_reply_wechat` | 总开关 / 白名单 csv / 微信高风险开关 |
| 策略 | `kotlin/.../quickreply/QuickReplyPolicy.kt` | 唯一判定入口：`allowed(pkg)` = 总开关 → 微信特判 → 硬性排除 → 白名单 |
| App 侧 | `compose/page/settings/QuickReplyPage.kt` | 设置 → 设置拓展 → 轻回，逐应用 `Switch` |
| 读写 | `compose/data/FlutterPrefsRepository.kt` | `quickReplyPackages()` / `setQuickReplyEnabled()` / `setQuickReplyPackagesEnabled()` |
| 配置分发 | `data/RemotePrefsRouting.kt` | 三个键登记进 `CORE_PREF_KEYS`，保证 Hook 侧读到最新值 |
| 配置分组 | `compose/data/ConfigSectionRegistry.kt` | 新增分节 `ext_quick_reply`（前缀 `pref_quick_reply_`） |
| SystemUI 侧 | `kotlin/.../quickreply/QuickReplyHook.kt` | 用 `ConfigManager` 灌入 `QuickReplyPolicy`，注入通知行 / 展开页 Hook |
| 通知判定 | `java/.../ReplyBanner.java` | `accepts()` 里按包名逐个校验 `QuickReplyPolicy.allowed(pkg)` |

微信走专用高可靠路径（`WECHAT_PAGE` 类名白名单 + `dumpsys` 兜底），其它 APP 走通用的
`ReplyFocus` / `EditorTap` 节点路径；`Geometry` 的跨进程线格式升到 `D2/`，把目标包名一起带过去，
在 `WakeReceiver.deliver()` 里再复核一次。

## 三、改动文件清单

### 新增
- `android/app/src/main/java/io/github/hyperisland/quickreply/*.java`（14 个，自 QingHui 迁移）
- `android/app/src/main/kotlin/io/github/hyperisland/quickreply/QuickReplyPolicy.kt`
- `android/app/src/main/kotlin/io/github/hyperisland/quickreply/QuickReplyHook.kt`
- `android/app/src/main/kotlin/io/github/hyperisland/compose/page/settings/QuickReplyPage.kt`
- `docs/QINGHUI-MERGE.md`（本文件）

### 修改
- `xposed/HyperIslandModule.kt` — 注册 `QuickReplyHook`（`com.android.systemui` 分支）
- `compose/page/settings/SettingsPage.kt` / `compose/navigation/AppShell.kt` — 设置页入口与路由
- `compose/data/FlutterPrefsRepository.kt` — 轻回读写辅助
- `compose/data/ConfigSectionRegistry.kt` / `data/RemotePrefsRouting.kt` — 配置登记
- `res/values/strings.xml` / `res/values-zh/strings.xml` — 各 10 条文案
- `android/app/src/main/AndroidManifest.xml` — `.quickreply.ReplyService`、`.quickreply.WakeReceiver`
- `android/gradle.properties` — `appVersionName=1.0`、`appVersionCode=2026122001`
- `docs/CHANGELOG.md`、`THIRD_PARTY_NOTICES.md` — 更新日志与 GPLv3 归因

## 四、本地仓库状态

- 分支 `main`：单个无父提交（目标仓库原为空），提交信息见 `git log`
- 标签：`1.0`（annotated）
- 文件数：663（与磁盘一致，已逐 tree 校验）

## 五、未完成项

- **没有编译过。** 本机没有 JDK 21 / Gradle / Android SDK，未产出 APK。
- **尚未推送。** 需要 GitHub token：`GH_TOKEN=... python3 /root/push_github.py`。
