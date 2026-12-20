# HyperIsland 1.0

**为澎湃 OS 3/4 打造的超级岛通知增强模块 — 已合并「轻回」快捷回复**

[![Release](https://img.shields.io/github/v/release/007chukong/---HyperOS?label=Release&color=blue)](https://github.com/007chukong/---HyperOS/releases)
[![License](https://img.shields.io/badge/License-GPLv3-green)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%2015%2B-lightgrey)](https://developer.android.com)
[![HyperOS](https://img.shields.io/badge/HyperOS-3%20%2F%204-orange)](https://www.mi.com/hyperos)
[![LSPosed](https://img.shields.io/badge/LSPosed-libxposed%20API%20102-blueviolet)](https://github.com/libxposed/api)

**其他语言**：[English](README_EN.md) · [日本語](README_JA.md) · [Türkçe](README_TR.md)

---

## 📌 这是什么

**HyperIsland** 是一个基于 **libxposed API 102** 的 LSPosed 模块，用于增强小米澎湃 OS 的「超级岛」（HyperIsland）与焦点通知体验。

从 **1.0 版本** 起，模块合并了开源项目 [**轻回（QingHui）**](https://github.com/huiyuanhenzhuai/QingHui) 的快捷回复能力：在通知横幅与超级岛展开页上直接给出一个「回复」按钮，点一下就能弹出小窗回消息，不必再切进 APP 一层层点进去。

本版本基于上游 [1812z/HyperIsland](https://github.com/1812z/HyperIsland) 的 `v3.3.8` 开发，保留其全部原有功能。

---

## ✨ 功能介绍

### 一、上游原有能力（v3.3.8 基线）

| 功能 | 说明 |
| --- | --- |
| 下载管理器拓展 | 为系统下载管理器补齐超级岛与焦点通知展示，显示下载进度、速度与操作按钮 |
| 超级岛 + 焦点通知适配 | 将更多系统事件的焦点通知升级为超级岛呈现，扩展信息密度 |
| 玻璃材质 | 支持超级岛与展开页的玻璃/毛玻璃质感，可随系统主题联动 |
| 常驻岛支持 | 允许将指定应用的通知常驻在岛上，便于快速查看与操作 |
| AI 总结 | 对多条通知做聚合摘要，在展开页给出概览 |
| Toast 拦截 | 把系统 Toast 转为岛内展示，避免打断式弹窗 |

### 二、本版新增：轻回（Quick Reply）

| 能力 | 说明 |
| --- | --- |
| 通知横幅「回复」按钮 | 允许的应用来通知时，横幅右侧直接出现「回复」按钮 |
| 超级岛展开页「回复」按钮 | 展开岛内的通知卡片上同样提供「回复」入口 |
| **两种形态互斥、按应用自动择一** | 该应用在 HyperIsland 里开了超级岛通知 → 按钮挂在**超级岛展开卡片**上；没开 → 挂在**通知横幅 / 下拉面板**上。同一时刻只会出现一种，不会重复也不会冲突 |
| 一键小窗回复 | 点击后由 Root 子进程拉起目标 APP 的小窗并聚焦到输入框，回完即收 |
| **逐 APP 独立开关** | 每个应用单独一个开关，勾选谁就只对谁生效；未勾选的应用完全不受影响 |
| 微信专用高可靠路径 | 微信单独一个高风险开关，走类名白名单 + `dumpsys` 兜底的专用路径 |
| 硬性安全排除 | 金融、支付、社交聊天、绑定支付的电商共 **33 个包名**被硬编码排除，无法开启 |

---

## 🔐 安全边界（请务必先读）

自动化交互对某些应用来说等于「外挂」，**会导致封号**。因此本模块在架构层面做了硬性约束，而不是靠用户自觉：

1. **不向任何业务 APP 进程注入代码。**
   Hook 作用域 `scope.list` 与上游基线**一字未改**，仅 9 个系统包：
   `io.github.hyperisland`、`com.android.settings`、`com.android.providers.downloads`、`com.android.systemui`、`com.xiaomi.xmsf`、`com.miui.screenrecorder`、`com.miui.screenshot`、`com.miui.securitycenter`、`com.milink.service`。
   轻回的所有 Hook 都挂在 `com.android.systemui` 分支里。

2. **硬性排除 33 个包名，写进白名单也不生效。**
   `QuickReplyPolicy.HARD_EXCLUDED` 中硬编码了 **社交聊天 15 个、金融/支付 14 个、绑定支付的电商 4 个**。
   这些应用在设置页里灰显、不可勾选；即使手动改配置文件写进白名单，`QuickReplyPolicy.update()` 读入时也会按包名正则过滤并剔除，`allowed(pkg)` 永远返回 `false`。

3. **`dumpsys` 兜底仅微信可用。**
   `EditorTap.sample()` 第一行就是 `if(!wechat()) return null;`。其它应用只走标准 Accessibility 节点树，不会去读系统 View Hierarchy。

4. **跨进程动作只有「你点了回复」这一条。**
   唯一离开 SystemUI 的动作，是你主动点击「回复」后，由 Root 子进程（`RootWindow`）调整小窗位置并注入点击；这条路径上游本来就有，本次没有新增提权面。

5. **配置被篡改也无害。**
   所有包名在进入判定前都会做形态校验，非法值直接丢弃。

> 换句话说：这个模块**不 hook 任何聊天/金融 APP 进程**，它只在 SystemUI 里判断「这条通知该不该出现回复按钮」，并且把绝大多数高风险应用从源头排除掉。

---

## 📖 使用方法

### 逐 APP 独立开关怎么开

```
模块设置 → 设置拓展 → 轻回
```

页面结构：

| 分区 | 内容 |
| --- | --- |
| 启用前请阅读 | 风险提示（不可跳过，第一次进入会显示） |
| 总开关 | `启用轻回` — 关掉则全局失效 |
| 微信 | `微信` — 单列的高风险开关，默认关闭 |
| 按应用开关 | 列出已安装应用，**每个应用一个独立 Switch**；硬性排除的应用灰显且不可勾选 |

判定顺序（`QuickReplyPolicy.allowed(pkg)`）：

```
总开关 → 微信特判 → 硬性排除 → 逐 APP 白名单
```

再往上还有一层「形态选择」，由 HyperIsland 自己给**每个应用**配的超级岛通知开关决定（`QuickReplyIslands.enabled(pkg, channel)`）：

| 该 APP 的超级岛通知 | 回复按钮出现在 | 负责实现 |
| --- | --- | --- |
| **开启**（包名在「应用上岛」白名单里，渠道没被单独关掉；媒体通知还需媒体岛开关开着） | 超级岛展开卡片 | `IslandReply.java` + `IslandReplyHook.kt` |
| **未开启** | 通知横幅 / 下拉面板 | `ReplyBanner.java`（`QuickReplyHook` 注入） |

两侧使用同一个判定函数，互为否定：开了超级岛就不在通知行重复按钮，没开就不在岛上找位置，因此不会出现两个按钮同时存在。频率极低但存在的特殊情况：系统自带悬浮通知场景下（不算超级岛、也不算面板），两侧都不满足可见条件，按钮不出现。

对应配置键：

| 键 | 含义 |
| --- | --- |
| `pref_quick_reply_enabled` | 总开关 |
| `pref_quick_reply_packages` | 逐 APP 白名单（逗号分隔包名） |
| `pref_quick_reply_wechat` | 微信开关 |

三个键都登记进了 `RemotePrefsRouting.CORE_PREF_KEYS`，改完即时同步到 Hook 侧，无需重启系统。

### 其它设置

模块其余功能（下载管理器拓展、超级岛适配、玻璃材质、常驻岛、AI 总结、Toast 拦截）沿用上游设置界面，详见 [使用文档](https://hyperisland.1812z.top)。

---

## 🔨 构建

需要 JDK 21 与 Android SDK（compileSdk 按 `android/app/build.gradle.kts`）：

```bash
./android/gradlew -p android :app:assembleRelease
```

仓库自带 GitHub Actions：

| Workflow | 触发条件 | 说明 |
| --- | --- | --- |
| `release.yml` | 推送 `v*` 标签 / 手动 `workflow_dispatch` | 构建并发布 Release（需要 `KEYSTORE_BASE64` 等 secrets） |
| `sync-release.yml` | — | 同步上游 Release |
| `telegram-release.yml` | — | Telegram 频道通知 |

> 注意：`release.yml` 的 tag 触发条件是 `v*`，本仓库当前标签是 `1.0`（无 `v` 前缀），因此请用 **Actions → Build & Release → Run workflow** 手动触发。

---

## 📄 许可证与致谢

- 本项目以 **GPLv3** 授权，见 [LICENSE](LICENSE)。
- 合并的 [轻回（QingHui）](https://github.com/huiyuanhenzhuai/QingHui) 同样为 **GPLv3**，两者授权兼容。归因声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 上游基线：[1812z/HyperIsland](https://github.com/1812z/HyperIsland) `v3.3.8`。
- 合并细节（改动文件清单、逐 APP 开关实现、安全边界逐条说明）见 [docs/QINGHUI-MERGE.md](docs/QINGHUI-MERGE.md)，版本变更见 [docs/CHANGELOG.md](docs/CHANGELOG.md)。

### 上游作者

原 HyperIsland 由 [1812z](https://github.com/1812z) 开发。如果这个模块对你有帮助，可以给上游项目点个 Star，或通过上游 README 中的捐赠地址支持原作者。

---

## ⚠️ 免责声明

本项目仅供学习与个人使用。使用 Xposed / LSPosed 模块修改系统行为存在不确定性，请自行评估风险；因使用本模块导致的任何问题（包括但不限于功能异常、数据丢失、账号风控），作者不承担责任。**请勿将本模块用于任何违反应用服务条款的用途。**
