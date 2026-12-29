# Android Layout Inspector（OpenIDEA 插件）

English: [README.md](README.md) · 简体中文

一个用于 [OpenIDEA](https://github.com/l0ng-ai/openidea) 的插件：基于 Android Studio **官方 Layout Inspector v2 代理**检查连接的真机或模拟器上的 Android **View 视图层级**——通过 JVMTI 读取进程内真实的 `View` 实例，而不是 `uiautomator dump`。

- **无需安装 Android Studio**：本机装有 Android Studio 时直接复用；未安装时只从 Google 下载所需的官方代理 jar 和设备二进制文件（HTTP Range 分段 ZIP 提取，固定 SHA-256 校验）。
- **自包含的 OpenIDEA 插件形态**：Rust WebAssembly 组件（`wasm32-wasip2`）+ 沙箱隔离的 React Web 视图 + 本地 Java 17+ 协议桥接进程（需要 JDK 17+，不内置打包 JDK）。

## 功能特性

- **官方 v2 View 树**：从 `DecorView` 往下读取真实的 `View` 实例，显示类名、`resource-id`、`text`、布局资源、绝对坐标 bounds 与布局标志（基于 `layoutinspector.view.inspection`）。
- **截图预览与精准高亮叠加**：将 `screencap` PNG 按屏幕坐标对齐，支持悬停高亮、点选（最深层/最上层命中测试）、平移缩放、`Screenshot` / `Borders` / `All` 显示切换以及多窗口选择器。
- **旋转与缩放视图的真实轮廓（`Bounds.render` Quad）**：非轴对齐视图按官方协议的 `Quad` 多边形绘制高亮轮廓并做点在多边形内命中测试，点击旋转视图包围盒的空白角落不会误选中它。
- **按需读取属性**：通过 `GetPropertiesCommand` 按 Layout Parameters / Declared / All Attributes 分组展示，带颜色色块、布尔值徽章和属性过滤。
- **实时模式（Live mode）**：`StartFetchCommand(continuous = true)` 在应用界面重绘时持续推送层级更新。
- **保存 / 打开 `.oialayout` 快照**：把视图树、Quad 轮廓、PNG 截图和已缓存的属性导出为可分享的 `.oialayout` 文件。在项目视图里双击即可在独立的 **Layout Snapshot** 标签页（`customEditors`）中打开——**完全离线渲染，启动时零 Java 桥接进程、零 WASM 消息**。工具窗口内也支持 **Open…** 内联打开（`OFFLINE` 模式，可一键 **Back to Device** 回到设备）。
- **跳转源码（Jump to Source）**：在当前打开的项目里搜索 `layout_resource` 和 `@id`/`@+id` 对应的 `res/layout*/*.xml` 并打开到对应行（离线快照中同样可用）。
- **设备端隔离干净**：使用独立的 `/data/local/tmp/openidea_li_<hash>` 目录和 `OpenIdeaTransport<hash>` abstract socket，绝不占用 Android Studio 的 `/data/local/tmp/perfd` 或 `AndroidStudioTransport`。在关闭、重连或 WASM 空闲回收时自动清理设备端守护进程、端口转发和目录。

## 兼容性

| 项目 | 版本 |
| --- | --- |
| `plugin.toml` 的 `engines.openidea` | `^1.26` |
| Release 预编译包 | 使用官方 OpenIDEA SDK **tag `v0.1.63`** 编译（插件 API **1.26**） |
| OpenIDEA **0.1.63**（插件 API **1.26**） | 支持 |
| OpenIDEA **0.1.64+**（插件 API **1.27** 及后续 1.x） | 支持——宿主允许 `built_for <= host`，并按语义化版本兼容链接旧 minor 版本的 WIT 接口 |

关于源码构建的说明：`.wasm` 组件要求的 API 版本由**编译时所用的 SDK / WIT** 决定，而不是 `engines.openidea`。在 `Cargo.toml` 中把 `openidea-plugin` 固定为 `tag = "v0.1.63"`，可确保普通的 `cargo build --target wasm32-wasip2` 始终产出 API 1.26 的组件，同时兼容 0.1.63 和 0.1.64+。

## 环境要求

1. **Java 17+**（在 `PATH` 中，或在 Settings → Plugins → Layout Inspector → Permissions 里选择任意 `java` 可执行文件）。插件不捆绑 JDK。
2. **ADB 和一台 Android 设备**（开启并授权了 USB 调试）：支持从 SDK platform-tools、`ANDROID_HOME`、`PATH` 或 `adbPath` 设置中找到的 `adb`。
3. **可调试的目标应用**（`android:debuggable="true"`，例如 debug 构建）。通过 `cmd activity attach-agent` 附加 JVMTI 代理要求应用可调试——这与 Android Studio 的限制相同。
4. **代理运行时**：本机已有的 Android Studio 安装目录（自动检测，或设置 `studioHome`），或者一次性从 Google 下载约 40 MB 的运行包（外加每个 CPU ABI 约 5 MB 的设备二进制）到插件私有缓存。

## 权限说明及申请原因

- **`process:java`（必需，高风险）**——用于启动本地 JDK 17+ Java 桥接进程。该桥接进程加载 Android Studio 官方 v2 protobuf/gRPC 代理类，驱动 `adb`（推送代理、`cmd activity attach-agent`、端口转发、`screencap`），并把结果以 JSON Lines 流式传回 WASM 宿主。插件**不会下载或执行未校验的可执行文件**：在未安装 Android Studio 时下载的代理 jar/二进制文件在使用前都会按固定的 SHA-256 哈希逐一校验。IDE 会在你批准后固定该 `java` 可执行文件的文件哈希。
- **`project.read`（可选，低风险）**——仅用于**跳转源码**时在打开的项目中查找并读取 `res/layout*/*.xml`。视图检查、实时模式和离线快照查看不授予该权限也能正常使用。

一次性批准 Java：运行命令面板中的 **Layout Inspector: Approve Java Executable**，或在 Settings → Plugins → Layout Inspector → Permissions 中选择 `java`。

## 安装

每个 GitHub Release 提供两种包——请按你的场景选择：

| 文件名 | 是否签名 | 适用场景 |
| --- | --- | --- |
| `kt2960.layout-inspector-<version>.oiplugin` | 未签名 | **现在立刻手动安装**（**Settings → Plugins → Install Plugin from Disk…**）。在发布者被官方市场收录前可直接安装（IDE 会弹出“未签名”提示供你确认）。 |
| `kt2960.layout-inspector-<version>-signed.oiplugin` | 已用 `kt2960` 签名 | 提交官方市场收录（`l0ng-ai/openidea-plugins`），或当你的市场索引里已经包含 `kt2960` 发布者后使用。 |

**为什么收录前签名包会被拒绝**：OpenIDEA 宿主代码认为“签名有问题比没有签名更糟”（*A signature that doesn't hold is worse than none*）——只要包里有 `SIGNATURE.json`，它的 `publisher` 就必须存在于本机缓存的市场索引中。在 `kt2960` 合并进 [l0ng-ai/openidea-plugins](https://github.com/l0ng-ai/openidea-plugins) 之前，安装 `kt2960` 签名的包会报错 `refusing kt2960.layout-inspector: unknown publisher "kt2960"`。未签名包不走签名校验，通过磁盘安装时的常规权限确认界面即可装上。等本插件合并进官方注册表后，`kt2960` 成为已知发布者，签名包即可直接安装。

- **从市场安装**：在 [l0ng-ai/openidea-plugins](https://github.com/l0ng-ai/openidea-plugins) 收录后，直接在 Settings → Plugins → Available 中安装（或在 Settings → Plugins 把市场 URL 指向已包含 `kt2960` 的自定义索引）。
- **开发链接模式**：`./openidea-plugin link .` 后在 Settings → Plugins 中启用。

升级提示：早期开发版使用 `openidea.android-layout-inspector` 作为 id。正式 Release 使用 **`kt2960.layout-inspector`**；安装正式版前请先卸载旧的 `openidea.android-layout-inspector`，避免同时注册两个 Layout Inspector 工具窗口。

## 使用方法

1. 连接手机，并把一个可调试（debuggable）的目标应用切到前台。
2. 打开底部 **Layout Inspector** 工具窗口（或运行命令 **Layout Inspector: Open**）。
3. 选择设备和目标进程——插件会自动抓帧（也可以点击 **Refresh** 手动刷新）。
4. 在视图树或预览图中点击某个 View 查看属性；旋转视图会按真实 Quad 多边形高亮。双击树节点（或点击 **Jump to Source**）可打开对应的布局 XML。
5. 打开 **Live** 开关，即可在操作手机时实时流式查看 UI 变化。
6. 点击 **Save** 导出 `.oialayout` 快照。之后可在项目视图中双击打开（custom editor 标签页），或在工具窗口点 **Open…** 打开（点 **Back to Device** 返回实时设备）。

设置项（`settings.schema.json`）：`studioHome`（可选的 Android Studio 路径覆盖；留空则自动检测本地 Studio，找不到时使用插件下载的运行时缓存）、`adbPath`（可选的 `adb` 路径覆盖）。

## 从源码构建

前置要求：**JDK 17+**（`java`、`javac`、`jar` 在 PATH 中）、带 `wasm32-wasip2` target 的 **Rust stable**（`rustup target add wasm32-wasip2`）、**pnpm**、**Node.js 24+**（用于 Node 原生 TypeScript 单测）以及 **`openidea-plugin` CLI**（从 OpenIDEA Release 下载 `openidea-plugin`，或执行 `cargo install --locked --git https://github.com/l0ng-ai/openidea ide-host --bin openidea-plugin`）。

**构建也不需要安装 Android Studio。** 找不到本机 Android Studio 时，`bridge/build.sh` 会调用桥接器自带的 `RuntimeDownloader` 从 Google 获取五个编译期 proto jar，并在调用 `javac` 前校验固定的 SHA-256。

```sh
# 克隆仓库
git clone https://github.com/KT2960/openidea-android-layout-inspector.git
cd openidea-android-layout-inspector

# 一键构建、测试、check 并打包（在 dist/ 生成未签名测试包）：
bash build.sh

# 构建并使用发布者私钥签名打包（用于发版）：
bash build.sh --key /path/to/kt2960.key --publisher kt2960
```

如果想分步执行：

```sh
bash bridge/build.sh                 # -> bridge/bridge.jar（已安装 Studio 时跳过下载）
pnpm --dir web-src install --frozen-lockfile --ignore-workspace
pnpm --dir web-src run build         # -> web/index.html 和 web/snapshot.html
node --test web-src/src/model.test.ts web-src/src/snapshotFile.test.ts
cargo test --locked
cargo build --locked --release --target wasm32-wasip2
mkdir -p dist && cp target/wasm32-wasip2/release/openidea_android_layout_inspector.wasm dist/plugin.wasm
openidea-plugin check .
openidea-plugin pack .
```

## CI 与发版

`.github/workflows/build.yml` 在每次 push 和 PR 时运行：在 `ubuntu-24.04` 上无需 Android Studio 构建 Java 桥、Web 前端和 WASM，执行单元测试与 `openidea-plugin check`，并上传未签名包 artifact。

打 tag（如 `git push origin v0.1.1`）时，release 任务还会在有 `OPENIDEA_PLUGIN_KEY` secret 时额外打出签名包，并把未签名包和签名包一起挂到 GitHub Release，自动生成中英文双语发版说明。Secret `OPENIDEA_PLUGIN_KEY` 填私钥文件的 **base64 编码内容**（用 `openidea-plugin keygen` 生成，发布者 `kt2960`）：

```sh
openidea-plugin keygen kt2960.key     # 私钥务必保密，绝不要提交进仓库
base64 -w0 kt2960.key                 # 把输出粘贴到 GitHub -> Settings -> Secrets -> Actions -> OPENIDEA_PLUGIN_KEY
```

### 收录到官方 OpenIDEA 市场

官方收录 PR：[l0ng-ai/openidea-plugins#1236](https://github.com/l0ng-ai/openidea-plugins/pull/1236)（新增 `publishers/kt2960.toml` 与 `plugins/kt2960.layout-inspector.toml`）。以后发新版本时，在仓库 Release 挂出签名包后，向 [l0ng-ai/openidea-plugins](https://github.com/l0ng-ai/openidea-plugins) 提 PR 在 `plugins/kt2960.layout-inspector.toml` 里追加一个 `[[versions]]` 表（`version`、签名包 URL、SHA-256），保留旧版本表即可让旧版 IDE 继续安装适配它的版本。

## 架构

```text
Web 工具窗口 (web/index.html)             自定义编辑器 (web/snapshot.html)
React 19 + TS，沙箱 iframe               React 19 + TS，沙箱 iframe
    | window.openidea.postMessage              | document.get / onChange（纯离线）
    | saveFile / openFile（系统原生对话框）      | 另存为走 saveFile
    v                                          v
WASM 组件 (src/lib.rs, openidea-plugin SDK, API 1.26 WIT)
  - 把内嵌的 bridge-<hash>.jar 解压到 fs.plugin_dir()
  - 通过 host::start 启动 BridgeLauncher（process:java 权限，java 哈希已锁定）
  - 转发 JSON Lines；超过 1 MiB 的行拆成 bridge-raw-part 分块
  - open-source 通过 project.read 在项目内搜索 XML（不需要 Java 桥）
    | 基于 stdin/stdout 的 JSON Lines
    v
Java 桥 (bridge/src -> bridge/bridge.jar, JDK 17+)
  - BridgeLauncher：本地 Studio classpath，或缓存的官方运行时包
  - RuntimeDownloader：HTTP Range 分段 ZIP 提取 + 固定 SHA-256 校验，
    按 ABI 懒加载设备二进制，无需下载 1.4 GB 完整 Studio 包
  - DeviceTransport：独立 remoteDir/socket、adb forward、Netty gRPC 通道
  - BridgeMain / InspectorSession：ATTACH_AGENT -> CreateInspectorCommand
    (layoutinspector.view.inspection) -> StartFetchCommand / GetPropertiesCommand、
    实时更新、exportSnapshot (.oialayout)、干净的设备端清理
```

### `.oialayout` 文件格式

UTF-8 JSON，包含 `format = "openidea.layout-inspector.snapshot"` 和 `version = 1`：`snapshot`（含 `quad` 的节点列表、base64 PNG 截图、窗口信息、包名、时间戳）以及 `properties`（导出时已缓存的 `viewId` 到属性集的映射）。导出时未缓存属性的 View 在离线快照里仍能正常显示在树和预览图中。工具窗口的 **Open…** 也兼容裸 `Snapshot` JSON（`{ "nodes": [...] }`）。

## 隐私与法律

- 所有检查流量只通过本机 `adb` 转发在你的电脑和手机之间传输。插件没有任何统计或遥测上报。
- Java 桥的网络访问仅发生在补齐缺失的官方代理运行时文件时，来源仅为 Google 官方服务器（`dl.google.com`、`edgedl.me.gvt1.com`）和 Maven Central 镜像（`maven-central.storage-download.googleapis.com`、`repo.maven.apache.org`），且全部经过固定 SHA-256 校验。
- 本项目与 Google LLC 无隶属或官方背书关系。Android Studio 和 Android 是 Google LLC 的商标。运行时使用 Google 官方 Layout Inspector v2 代理二进制（取自你本机的 Android Studio 安装或 Google 官方分发包）。

## 许可证

基于 [Apache License 2.0](LICENSE) 开源。
