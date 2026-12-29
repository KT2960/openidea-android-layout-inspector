<!-- bilingual-release-notes -->
# OpenIDEA Layout Inspector __TAG__

English: jump to [English section](#english) · 中文：见下方「[简体中文](#简体中文)」

## 简体中文

基于 Android Studio **官方 Layout Inspector v2 代理** 的 Android 视图层级检查插件（真实进程内 `View` 实例，非 `uiautomator dump`）。

### 兼容性
- 插件 API **1.26**（`engines.openidea = "^1.26"`）：同时兼容 OpenIDEA **0.1.63（API 1.26）** 和 **0.1.64 及以上（API 1.27+）**。
- 需要 **JDK 17+**、ADB 和开启了 USB 调试的 Android 设备（目标应用需为 debuggable）。**无需安装 Android Studio**（未安装时会从 Google 下载官方代理文件并按固定 SHA-256 校验）。

### 该下载哪个包？

| 文件 | 是否签名 | 使用场景 |
| --- | --- | --- |
| `kt2960.layout-inspector-__VERSION__.oiplugin` | 未签名 | **现在立即手动安装**：在 `kt2960` 发布者被官方市场收录前，用它通过 Install from Disk 安装（会弹出未签名与权限确认框）。 |
| `kt2960.layout-inspector-__VERSION__-signed.oiplugin` | 已用 `kt2960` 签名 | 官方市场收录后从市场安装，或当你的市场索引已包含 `kt2960` 发布者时使用。若本 Release 未列出该文件，说明发布时未配置 `OPENIDEA_PLUGIN_KEY` secret。 |

> 为什么未收录前签名包会被拒？OpenIDEA 对带 `SIGNATURE.json` 的包会强制检查发布者是否在本机缓存的市场索引中，不在则报 `unknown publisher "kt2960"` 并直接拒绝（无确认按钮）；未签名包走常规磁盘安装确认流程即可正常安装使用。

### 安装步骤（Install from Disk）
1. 下载 `kt2960.layout-inspector-__VERSION__.oiplugin`（未签名版）。
2. 打开 OpenIDEA：**Settings → Plugins → ⚙ → Install Plugin from Disk…**，选中刚下载的文件。
3. 确认未签名提示与权限说明：`process:java`（启动本地 Java 17+ 桥接进程与 `adb`，必需）和 `project.read`（可选，仅用于跳转布局 XML 源码）。
4. 连接手机，把可调试应用切到前台，运行 **Layout Inspector: Open** 或打开底部 **Layout Inspector** 工具窗口。

### 说明与文档
- 完整中文文档：[README.zh-CN.md](https://github.com/KT2960/openidea-android-layout-inspector/blob/main/README.zh-CN.md)
- 官方市场收录进度：[l0ng-ai/openidea-plugins#1236](https://github.com/l0ng-ai/openidea-plugins/pull/1236)
- 若已安装早期 id 为 `openidea.android-layout-inspector` 的旧版，请先卸载再安装，避免工具窗口重复。

### SHA-256 校验值
- `kt2960.layout-inspector-__VERSION__.oiplugin`: `__UNSIGNED_SHA256__`
- `kt2960.layout-inspector-__VERSION__-signed.oiplugin`: `__SIGNED_SHA256__`

---

## English

Android View hierarchy inspector built on Android Studio's **official Layout Inspector v2 agents** (real in-process `View` instances via JVMTI, not `uiautomator dump`).

### Compatibility
- Plugin API **1.26** (`engines.openidea = "^1.26"`): works on OpenIDEA **0.1.63 (API 1.26)** and **0.1.64+ (API 1.27 and later 1.x)**.
- Requires **JDK 17+**, ADB and a USB-debugging-authorized Android device with a debuggable app. **No Android Studio required** (missing official agent files are fetched from Google and verified against pinned SHA-256 hashes).

### Which package should I download?

| Asset | Signed | When to use |
| --- | --- | --- |
| `kt2960.layout-inspector-__VERSION__.oiplugin` | No | **Install from Disk right now** before publisher `kt2960` is merged into the official registry (OpenIDEA shows an unsigned/capabilities consent prompt). |
| `kt2960.layout-inspector-__VERSION__-signed.oiplugin` | Yes (`kt2960`) | After marketplace listing (or once `kt2960` is in your marketplace index). Omitted from a release when `OPENIDEA_PLUGIN_KEY` is not configured. |

OpenIDEA refuses *signed* packages whose publisher is not yet in the cached marketplace index (`unknown publisher "kt2960"`), which is why the standard filename serves the unsigned build until listing completes.

### Install from Disk
1. Download `kt2960.layout-inspector-__VERSION__.oiplugin` (unsigned).
2. In OpenIDEA: **Settings → Plugins → ⚙ → Install Plugin from Disk…** and select the file.
3. Confirm the unsigned notice and capabilities (`process:java`, `project.read`).
4. Connect your device, bring a debuggable app to the foreground, and run **Layout Inspector: Open**.

Full English docs: [README.md](https://github.com/KT2960/openidea-android-layout-inspector/blob/main/README.md)
