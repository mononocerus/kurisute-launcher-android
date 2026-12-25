# クリステの遺宝X 安卓轻量登陆器 — 迁移蓝图（SPEC）

本目录是从 PC 版 [kurisute-launcher](https://github.com/mononocerus/kurisute-launcher)（Electron `v1.1.0`）精简导出的**安卓版种子工程**，只保留了跑通游戏与零缺字中文化所需的最小参考文件：

- `reference/zh-missing-dict.json` — 671 条缺失/残留日文假名的中文补全词典（可直接放进安卓 `app/src/main/assets/` 使用）
- `reference/localization-patcher.js` — PC 版已验证可用的 YooAsset / UnityFS / SerializedFile v22 / `scene`/`font`/`table` 二进制补丁完整参考实现
- `reference/game-scripts.js` — PC 版已验证可用的去白边 16:9 CSS 与 FPS/DPR 限帧防发烫注入脚本
- `reference/icon.png` — 应用图标（若存在）

---

## 1. 项目定位与精简边界（MVP 范围）

只聚焦两大核心目标，保持极致轻量：
1. **流畅运行 DMM《クリステの遺宝X》**（横屏沉浸式无白边 16:9 + 防发烫限帧）
2. **零缺字中文化**（激活游戏内置中文 + 内置全字库字体替换 + 671 条缺失词典补全，支持切回日文原版）

**MVP 阶段明确不做**（保持精简）：
- 不做英文 UI 模式、不做 OCR / F8 屏译功能；
- MVP 阶段**不内置 Mihomo 代理核心**——用户直接使用手机现有 VPN/代理软件登录 DMM，进游戏后可自行关闭代理（后续如需要再按需评估 `mihomo` + `ProxyController` 方案）。

---

## 2. 推荐技术栈与工程架构

- **框架**：原生 **Kotlin + Android System WebView**（`minSdk 26`, `targetSdk 35`，单 `Activity` 架构，体积最小、内存开销最低）。
- **核心 Manifest 配置**：
  - `android:screenOrientation="sensorLandscape"`（锁定横屏）
  - `android:largeHeap="true"` 与 `android:hardwareAccelerated="true"`（Unity WebGL 内存与 WebGL 渲染必需）
  - `android:configChanges="orientation|screenSize|keyboardHidden"`（避免切屏/旋转导致 WebView 重建闪退）
- **WebView 关键设置**：
  - **伪装桌面版 Chrome UA**（避免 DMM 拦截移动端 UA）：
    ```text
    Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36
    ```
  - 开启：`javaScriptEnabled = true`、`domStorageEnabled = true`、`databaseEnabled = true`、`mediaPlaybackRequiresUserGesture = false`、`mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE`
  - 开启第三方 Cookie：`CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)`（保证 DMM 登录态与 Unity IndexedDB `UnityCache` 持久化）
  - 沉浸式全屏隐藏系统状态栏与导航栏（`WindowInsetsControllerCompat`）
- **极简 UI**：
  - 屏幕边缘一个可折叠/半透明的小悬浮按钮，点开侧滑极简菜单，仅保留：
    - 语言切换：**简体中文（默认） / 日文原版**
    - 帧率上限：**30 FPS（推荐防发烫） / 60 FPS**
    - 渲染倍率：**1.0x（推荐） / 0.8x 低功耗**
    - 刷新 / 返回主页 / 静音开关

---

## 3. 目标 URL 与页面注入（对照 `reference/game-scripts.js`）

- **游戏入口 URL**：`https://play.games.dmm.co.jp/game/charsapple_x_879635`
- **游戏嵌套域名**：
  - DMM 外壳：`play.games.dmm.co.jp`
  - Gadget iframe：`osapi.games.dmm.com`
  - 游戏本体与 CDN：`games.mofushippo.com`、`*.cloudfront.net`
- **注入逻辑**：
  - 去白边：隐藏 `play.games.dmm.co.jp` 顶栏/侧边栏/白边，让 `#game_frame` 全屏铺满；在 `osapi.games.dmm.com` 和游戏 iframe 中锁定 16:9 居中铺满（`#unity-container` / `#unity-canvas`）。
  - 防发烫省电：在 Unity 创建 WebGL Canvas **之前**锁定 `window.devicePixelRatio`（手机 2x/3x 高分屏锁到 `1.0` 可大幅降低 GPU 像素填充与发热），并包装 `requestAnimationFrame` 实现 30 FPS 软限帧。

---

## 4. 中文化核心机制（完整移植自 `reference/localization-patcher.js`）

### 4.1 资源地址与 Hash 获取
- 资源基址：`https://d1yl2keu90rg3.cloudfront.net/r18/resources/`
- 启动时拉取：
  1. `DefaultPackage.version` → 得到版本号字符串 `<version>`
  2. `DefaultPackage_<version>.bytes` → 二进制搜索以下 3 个目标 bundle 名 ASCII 字节：
     - `scene`: `defaultpackage_assets_localresources_scene.bundle`
     - `table`: `defaultpackage_assets_localresources_table.bundle`
     - `font`: `defaultpackage_assets_localresources_font.bundle`
  3. 解析规则：在 bundle 名末尾偏移 `+4` 处读取 `uint16LE`，若等于 `32`，则 `+6..+38` 即为该 bundle 的 32 位小写 hex hash。

### 4.2 WebView 拦截与 CORS / 缓存防坑（非常重要）
在 `WebViewClient.shouldInterceptRequest` 中拦截 `https://d1yl2keu90rg3.cloudfront.net/r18/resources/<32hex>.bundle`（匹配已解析出的 3 个 hash，需同时处理 `GET` 与 `HEAD` 请求）：
- **必须返回完整 CORS 响应头**：
  - `Access-Control-Allow-Origin`: 请求的 `Origin` 头（无则 `*`）
  - `Access-Control-Allow-Credentials: true`（有 `Origin` 时）
  - `Access-Control-Expose-Headers: ETag, Content-Length, Last-Modified`
  - `Content-Type: application/octet-stream`
  - `Cache-Control: no-cache`
- **关键坑（UnityCache 缓存切换失效）**：
  无论当前是「简体中文」还是「日文原版」，这 3 个目标 bundle **都必须**走拦截器，并返回**不同模式专属的 `ETag` 和 `Last-Modified` 时间戳**（例如 `sc` 用 `1798000001000`，`orig` 用 `1798000004000`）。否则 Unity 的 IndexedDB `UnityCache` 在切换语言后会继续读取旧缓存，导致语言切换无效。

### 4.3 三个 Bundle 的二进制补丁算法
读取 UnityFS（支持 LZ4 block/info 解压）后，写回时**直接采用无压缩 128 KB chunk**（`flags = 0x240`），实现简单且 Unity WebGL 完全兼容：

1. **`scene` bundle（激活内置中文）**：
   - 遍历 `level\d+` 或 `BuildPlayer-*` 节点；
   - 按 4 字节步进寻找特征值 `10001`（`uint32LE`），同时校验前后字段：`server <= 3`, `resource <= 2`, `lang <= 3`, `payment <= 1`, `variant <= 1`, `ssl <= 1`；
   - 将 `i + 4` 处的 `GameConfig.languageType` 改写为 `0`（简体中文；`3` 为繁体中文）。

2. **`font` bundle（零缺字关键！解决中文方框/缺字）**：
   - **Unity WebGL 忽略 `m_FallbackFonts`**，必须直接替换内嵌 TTF/OTF `m_FontData`；
   - 解析 `SerializedFile`（支持 `version >= 22`），遍历 `classID == 128`（`UnityEngine.Font`）对象；
   - 找到游戏自带的全字库字体 **`TIEJILITI`**（覆盖 3,438/3,438 = 100% 简中 + 假名 + ASCII；回退 `KingnamypeYuanmoSC-Regular`），通过 SFNT 文件头 `0x00010000` / `OTTO` 且含 `cmap` 表定位 `m_FontData`；
   - 用 `TIEJILITI` 的 `m_FontData` 替换以下 5 个日文字体（及 `KingnamypeYuanmoSC-Regular`）：
     - `FOT-Skip Std B`
     - `IBMPlexSansJP-Bold`
     - `MaruJP`
     - `DARUMADROPONE-REGULAR`
     - `IBMPlexSans-Bold`
   - 对象payload 保持 **8 字节对齐**，重写 `SerializedFile` 与 UnityFS。

3. **`table` bundle（补全缺失/残留假名中文行）**：
   - 解析 `SerializedFile`，找到 `classID == 49`（`TextAsset`）且名字为 `Language` 的对象；
   - 解析表格二进制格式：`uint32BE count`、`uint32BE columns`，每格 `int16BE byteLen` + UTF-8 字符串；
   - 第 3 行（index 2）是字段名：`ID`、`CN`、`JP`；
   - 从第 5 行（index 4）起遍历每一行：如果 `CN` 为空或包含日文假名（`[\u3040-\u309F\u30A1-\u30FA\u30FC-\u30FF]`），先查 `zh-missing-dict.json`（按 `ID` 匹配替换）；若仍为空则回退填入 `JP` 列，防止空白或报错。
   - 重新序列化 `Language` 并以 4 字节对齐回写 `SerializedFile` 与 UnityFS。

### 4.4 本地缓存策略
- 将补丁后的 bundle 缓存在 App 私有目录 `context.filesDir/patched-bundles/` 下，命名 `<hash>-<kind>-<style>-v1.bundle`；
- 在游戏更新导致 hash 变化时自动重新拉取并清理旧 hash 缓存；二次启动直接秒读本地文件。

---

## 5. 安卓端开发注意事项

1. **子 iframe 注入 JS 的限制**：Android WebView 的 `evaluateJavascript` / `onPageFinished` 默认只作用于顶层文档（`play.games.dmm.co.jp`）。要让 `osapi.games.dmm.com` 和 `games.mofushippo.com` 内的去白边与 `devicePixelRatio` / `requestAnimationFrame` 限帧脚本在 Unity 初始化前生效，可在 `shouldInterceptRequest` 中对这几个域名的 HTML 响应在 `<head>` 后轻量注入 `<script>`（或先用顶层去白边测试是否已满足需求）。
2. **内存与兼容性**：Unity WebGL 在手机上通常需要 **6 GB 以上运存**，务必开启 `android:largeHeap="true"`，并在首次实测中重点观察是否出现 OOM/WebView 渲染进程崩溃。
3. **云端编译打包**：推荐直接配置 GitHub Actions（`ubuntu-latest` + JDK 17 + Gradle）自动构建签名/Debug `.apk` 并发布到 GitHub Releases，省去本地配置重型 SDK 环境；本地连真机调试可直接借助已安装的 Android CLI 插件。
