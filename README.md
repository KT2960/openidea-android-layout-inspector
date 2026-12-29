# Android Layout Inspector (OpenIDEA plugin)

English · [简体中文](README.zh-CN.md)

An [OpenIDEA](https://github.com/l0ng-ai/openidea) plugin that inspects Android **View hierarchies** on connected physical devices or emulators using Android Studio's **official Layout Inspector v2 agents** — real in-process `View` instances via JVMTI, not `uiautomator dump`.

- **No Android Studio installation required**: reuses a local Android Studio when present, otherwise downloads only the needed official agent jars and device binaries from Google (HTTP Range partial ZIP extraction, pinned SHA-256 verified).
- **Packaged as a self-contained OpenIDEA plugin**: Rust WebAssembly component (`wasm32-wasip2`) + sandboxed React web views + a local Java 17+ protocol bridge (JDK 17+, not bundled).

## Features

- **Official v2 View tree**: real `View` instances (`DecorView` down), class names, `resource-id`, `text`, layout resource, absolute bounds and layout flags via `layoutinspector.view.inspection`.
- **Screenshot preview with accurate overlays**: `screencap` PNG aligned to screen coordinates, hover highlight, click-to-select (deepest/topmost hit testing), pan, zoom, `Screenshot` / `Borders` / `All` toggles, multi-window selector.
- **Rotated & scaled view outlines (`Bounds.render` Quad)**: non-axis-aligned views are drawn along the official protocol's `Quad` polygon and hit-tested with point-in-polygon, so clicking an empty bounding-box corner does not select a rotated view.
- **Attributes on demand**: `GetPropertiesCommand` grouped into Layout Parameters / Declared / All Attributes, color swatches, boolean badges and attribute filtering.
- **Live mode**: `StartFetchCommand(continuous = true)` streams hierarchy updates as the app redraws.
- **Save / open `.oialayout` snapshots**: export the tree, quads, PNG screenshot and cached attributes to a shareable `.oialayout` file. Double-click it in the Project view to open the **Layout Snapshot** `customEditors` tab — renders **purely offline with zero Java bridge startup and zero WASM messages on load**. Also supports `Open…` inline inside the tool window (`OFFLINE` mode, `Back to Device`).
- **Jump to Source**: searches the open project's `res/layout*/*.xml` for the view's `layout_resource` and `@id`/`@+id` and opens the XML line (works from offline snapshots too).
- **Isolated device footprint**: uses its own `/data/local/tmp/openidea_li_<hash>` directory and `OpenIdeaTransport<hash>` abstract socket, never touching Android Studio's `/data/local/tmp/perfd` or `AndroidStudioTransport`. Cleans up the device daemon, port forward and directory on shutdown, Reconnect or WASM idle reclaim.

## Compatibility

| Component | Version |
| --- | --- |
| `plugin.toml` `engines.openidea` | `^1.26` |
| Prebuilt Release packages | Built with the official OpenIDEA SDK **tag `v0.1.63`** (plugin API **1.26**) |
| Runs on OpenIDEA **0.1.63** (plugin API **1.26**) | Yes |
| Runs on OpenIDEA **0.1.64+** (plugin API **1.27** and later 1.x) | Yes — hosts accept `built_for <= host` and link older-minor WIT imports by semver compatibility |

Note on building from a source checkout: a `.wasm` component's required API version comes from the **SDK / WIT used at compile time**, not `engines.openidea`. Pinning `openidea-plugin` to `tag = "v0.1.63"` in `Cargo.toml` ensures ordinary `cargo build --target wasm32-wasip2` always emits an API 1.26 component.

## Requirements

1. **Java 17+** on `PATH` (or any `java` executable chosen in Settings → Plugins → Layout Inspector → Permissions). No JDK bundling is done by the plugin.
2. **ADB and an Android device** with USB debugging enabled and authorized (`adb` from SDK platform-tools, `ANDROID_HOME`, `PATH`, or the `adbPath` setting).
3. **A debuggable target app** (`android:debuggable="true"`, e.g. a debug build). JVMTI attach via `cmd activity attach-agent` requires a debuggable app — same restriction as Android Studio.
4. **Agent runtime**: either an existing Android Studio installation (auto-detected, or set `studioHome`) or a one-time ~40 MB download from Google (plus ~5 MB per device CPU ABI) into the plugin's private cache.

## Permissions and why they are requested

- **`process:java` (required, High risk)** — used to launch the local JDK 17+ Java bridge process. The bridge loads Android Studio's official v2 protobuf/gRPC agent classes, drives `adb` (push agent, `cmd activity attach-agent`, port forward, `screencap`) and streams results to the WASM host. The plugin does **not** download or execute unverified executables: any agent jars/binaries fetched when Android Studio is absent are verified against pinned SHA-256 hashes before use. The IDE pins the exact `java` executable file hash after you approve it.
- **`project.read` (optional, Low risk)** — only used by **Jump to Source** to find and read `res/layout*/*.xml` in your open project. Inspection, Live mode and offline snapshot viewing all work without it.

To approve Java once, run the palette command **Layout Inspector: Approve Java Executable**, or choose `java` under Settings → Plugins → Layout Inspector → Permissions.

## Installation

Each GitHub Release contains two package variants — pick the right one for your setup:

| File | Signed? | When to use it |
| --- | --- | --- |
| `kt2960.layout-inspector-<version>.oiplugin` | Unsigned | **Install right now** via **Settings → Plugins → Install from Disk…** (works before the publisher is listed in the official registry; OpenIDEA shows an "unsigned" notice for you to review and confirm). |
| `kt2960.layout-inspector-<version>-signed.oiplugin` | Signed (`kt2960`) | For submission to the official marketplace registry (`l0ng-ai/openidea-plugins`), or once publisher `kt2960` is in your configured marketplace index. |

**Why signed packages are refused before registry listing**: OpenIDEA's host code treats a signature problem as worse than no signature ("A signature that doesn't hold is worse than none") — if a package has `SIGNATURE.json`, its `publisher` must exist in the marketplace index cached on your machine. While `kt2960` is not yet registered in [l0ng-ai/openidea-plugins](https://github.com/l0ng-ai/openidea-plugins), installing a `kt2960`-signed package fails with `refusing kt2960.layout-inspector: unknown publisher "kt2960"`. Unsigned packages bypass signature verification and install from disk with the normal permission consent screen. Once this plugin is merged into the registry, `kt2960` becomes a known publisher and the signed package installs directly.

- **From Marketplace**: once listed in [l0ng-ai/openidea-plugins](https://github.com/l0ng-ai/openidea-plugins), install it directly from Settings → Plugins → Available (or point Settings → Plugins marketplace URL at a custom index that lists publisher `kt2960`).
- **Development link**: `./openidea-plugin link .` then enable it in Settings → Plugins.

Upgrade note: early development builds used the id `openidea.android-layout-inspector`. Release builds use **`kt2960.layout-inspector`**; uninstall any older `openidea.android-layout-inspector` copy before installing a release so only one Layout Inspector tool window is registered.

## Usage

1. Connect your phone and bring a debuggable app to the foreground.
2. Open the **Layout Inspector** tool window at the bottom (or run **Layout Inspector: Open**).
3. Choose device and target process — it captures automatically (or click **Refresh**).
4. Click a view in the tree or preview to inspect attributes; rotated views highlight along their true rotated quad. Double-click a tree item (or click **Jump to Source**) to open layout XML.
5. Toggle **Live** to stream UI changes while interacting with the app.
6. Click **Save** to export a `.oialayout` snapshot. Open it later via the Project view (custom editor tab) or via **Open…** in the tool window (**Back to Device** returns to live inspection).

Settings (`settings.schema.json`): `studioHome` (optional Android Studio override; empty = auto-detect local Studio or use plugin's downloaded runtime cache), `adbPath` (optional `adb` override).

## Build from source

Prerequisites: **JDK 17+** (`java`, `javac`, `jar` on PATH), **Rust stable** with `wasm32-wasip2` (`rustup target add wasm32-wasip2`), **pnpm**, **Node.js 24+** (for native TypeScript unit tests) and the **`openidea-plugin` CLI** (download `openidea-plugin` from an OpenIDEA release, or `cargo install --locked --git https://github.com/l0ng-ai/openidea ide-host --bin openidea-plugin`).

**Android Studio is not needed to build.** When Android Studio is not found, `bridge/build.sh` uses the bridge's own `RuntimeDownloader` to fetch only the five official compile-time proto jars from Google and verifies their pinned SHA-256 hashes before invoking `javac`.

```sh
# Clone
git clone https://github.com/KT2960/openidea-android-layout-inspector.git
cd openidea-android-layout-inspector

# One-command build, test, check and pack (unsigned test package in dist/):
bash build.sh

# Build and pack with publisher signing (for releases):
bash build.sh --key /path/to/kt2960.key --publisher kt2960
```

Individual steps if you prefer:

```sh
bash bridge/build.sh                 # -> bridge/bridge.jar (skips download when Studio is installed)
pnpm --dir web-src install --frozen-lockfile --ignore-workspace
pnpm --dir web-src run build         # -> web/index.html and web/snapshot.html
node --test web-src/src/model.test.ts web-src/src/snapshotFile.test.ts
cargo test --locked
cargo build --locked --release --target wasm32-wasip2
mkdir -p dist && cp target/wasm32-wasip2/release/openidea_android_layout_inspector.wasm dist/plugin.wasm
openidea-plugin check .
openidea-plugin pack .
```

## CI and releases

`.github/workflows/build.yml` runs on every push and PR: builds Java bridge, web and WASM on `ubuntu-24.04` without Android Studio, runs unit tests and `openidea-plugin check`, and uploads an unsigned package artifact.

For tag releases (`git push origin v*`), the workflow also attaches an unsigned package, a signed package when `OPENIDEA_PLUGIN_KEY` is set, and bilingual (中文 / English) release notes to a GitHub Release. Add the repository secret `OPENIDEA_PLUGIN_KEY` containing the **base64-encoded contents** of your private Ed25519 key file (generated with `openidea-plugin keygen`, publisher `kt2960`):

```sh
openidea-plugin keygen kt2960.key     # keep kt2960.key SECRET, never commit it
base64 -w0 kt2960.key                 # paste output into GitHub -> Settings -> Secrets -> Actions -> OPENIDEA_PLUGIN_KEY
```

### Listing in the official OpenIDEA marketplace

Marketplace listing PR: [l0ng-ai/openidea-plugins#1236](https://github.com/l0ng-ai/openidea-plugins/pull/1236) (adds `publishers/kt2960.toml` and `plugins/kt2960.layout-inspector.toml`). For subsequent versions, publish the signed `.oiplugin` on a GitHub Release and open a pull request to [l0ng-ai/openidea-plugins](https://github.com/l0ng-ai/openidea-plugins) adding a `[[versions]]` entry (`version`, signed package URL, SHA-256) to `plugins/kt2960.layout-inspector.toml` while keeping earlier version tables for older IDEs.

## Architecture

```text
Web tool window (web/index.html)          Custom editor (web/snapshot.html)
React 19 + TS, sandboxed iframe           React 19 + TS, sandboxed iframe
    | window.openidea.postMessage              | document.get / onChange (offline)
    | saveFile / openFile (native dialogs)     | Save As via saveFile
    v                                         v
WASM component (src/lib.rs, openidea-plugin SDK, API 1.26 WIT)
  - extracts embedded bridge-<hash>.jar to fs.plugin_dir()
  - starts BridgeLauncher via host::start (process:java capability, pinned java)
  - relays JSON lines; lines > 1 MiB split into bridge-raw-part chunks
  - open-source searches project XML via project.read (no Java bridge needed)
    | JSON Lines over stdin/stdout
    v
Java bridge (bridge/src -> bridge/bridge.jar, JDK 17+)
  - BridgeLauncher: local Studio classpath, or cached official runtime bundle
  - RuntimeDownloader: HTTP Range partial ZIP extraction + pinned SHA-256 checks,
    lazy per-ABI device binaries, no 1.4 GB full Studio download
  - DeviceTransport: isolated remoteDir/socket, adb forward, Netty gRPC channel
  - BridgeMain / InspectorSession: ATTACH_AGENT -> CreateInspectorCommand
    (layoutinspector.view.inspection) -> StartFetchCommand / GetPropertiesCommand,
    live updates, exportSnapshot (.oialayout), clean device teardown
```

### `.oialayout` file format

UTF-8 JSON with `format = "openidea.layout-inspector.snapshot"` and `version = 1`: `snapshot` (nodes including `quad`, PNG screenshot base64, window info, package, timestamp) plus `properties` (a map of `viewId` to cached attribute sets present at export time). Views without a cached attribute entry still render in tree and preview. Bare `Snapshot` JSON (`{ "nodes": [...] }`) is also accepted by the tool window's **Open…**.

## Privacy and legal

- All inspection traffic stays between your machine and your device over local `adb` forwarding. The plugin has no analytics or telemetry.
- Network access from the Java bridge occurs only when fetching missing official agent runtime files from Google's servers (`dl.google.com`, `edgedl.me.gvt1.com`) and Guava from Maven Central mirrors (`maven-central.storage-download.googleapis.com`, `repo.maven.apache.org`), verified by SHA-256.
- This project is not affiliated with or endorsed by Google LLC. Android Studio and Android are trademarks of Google LLC. Uses Google's official Layout Inspector v2 agent binaries at runtime (fetched from your local Android Studio installation or Google's official distribution).

## License

Licensed under the [Apache License 2.0](LICENSE).
