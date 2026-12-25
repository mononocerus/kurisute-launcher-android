# クリステの遺宝X 安卓轻量登陆器

基于原生 **Kotlin + Android System WebView**（`minSdk 26`, `targetSdk 35`）的轻量登陆器，从 PC 版 [kurisute-launcher](https://github.com/mononocerus/kurisute-launcher) 精简迁移而来。

## 已实现功能

- **横屏沉浸式无白边运行**：隐藏 DMM 外壳顶栏与白边，锁定 16:9 居中铺满 `play.games.dmm.co.jp` / `osapi.games.dmm.com` / `games.mofushippo.com` 游戏画面，保留桌面版 Chrome UA、第三方 Cookie 与 Unity `IndexedDB` 缓存。
- **防发烫与画质控制**：
  - 帧率上限：**30 FPS（默认省电） / 60 FPS（流畅）**，切换即时生效无需重载。
  - 渲染倍率：**1.0x（清晰，基准 1280×720） / 0.8x（低发热，基准 1024×576）**，通过动态 `devicePixelRatio` 适配高分屏手机与平板，兼顾文字清晰度与 GPU 功耗。
- **零缺字简体中文（可切回日文原版）**：
  - 自动拉取/拦截 `DefaultPackage_<version>.bytes` 并解析 `scene` / `table` / `font` 三个目标 bundle hash；
  - 激活 `GameConfig.languageType = 0`（简体中文）；
  - 使用内置全字库字体 `TIEJILITI` 替换日文 UI 字体 `m_FontData`（解决 Unity WebGL 忽略 `m_FallbackFonts` 导致的中文方框/缺字）；
  - 使用 `app/src/main/assets/zh-missing-dict.json`（701 条）补全缺失及残留日文假名的中文条目，叠加 `zh-overrides.json`（20 条强制精校覆盖）并自动补齐技能距离与威力标签，未收录的空行自动回退日文原文；
  - **免重装双层热更新**：启动时静默及菜单手动「检查词典 / 版本更新」，优先通过 `cdn.jsdelivr.net`（回退 `raw.githubusercontent.com`）拉取最新 `zh-missing-dict.json` 与 `zh-overrides.json`，按 SHA-256 指纹自动刷新 `ETag`/`Last-Modified` 穿透 `UnityCache` 并清理过期缓存；同时通过 GitHub Releases `/latest` 重定向检测新版本 APK（零 API 限流）。
  - 无论中文还是日文模式都通过拦截器返回专属 `ETag` 与 `Last-Modified`，确保 Unity `UnityCache` 在切换语言后立刻生效。
- **极简悬浮侧滑菜单**：可拖动、自动贴边半透明化的悬浮按钮（`≡`），支持语言切换、帧率、渲染倍率、刷新、回主页、静音开关。
- **内置 Mihomo 登录代理（可选，默认直连）**：
  - 支持用户粘贴自己的机场订阅链接（多 UA 轮询防 WAF）、Clash YAML 或节点 URI（支持 `anytls`、`vless reality`、`hysteria2`/`hy2`、`trojan`、`vmess`、`ss`）；
  - 通过 AndroidX `ProxyController` 仅代理 WebView 登录鉴权流量（**无需系统 VPN 权限**），游戏静态资源全程走直连；
  - 进入游戏本体后**自动断开代理并彻底结束 `mihomo` 子进程**（0 后台残留、0 额外流量）；
  - 切换节点自动清空 Keep-Alive 长连接（`DELETE /connections`），测速统一测 `www.dmm.co.jp/favicon.ico`；
  - 同时打包 **`arm64-v8a`**（手机）与 **`x86_64`**（雷电模拟器 9 等电脑模拟器）内核，由 GitHub Actions 自动从 `MetaCubeX/mihomo` 最新 Release 拉取并封装，不提交二进制进 Git。
- **稳定性增强**：开启 `largeHeap` + 硬件加速 + 防休眠 + WebView 渲染进程崩溃自动恢复 + 一键复制诊断日志。

> 本 MVP 版本**不包含**：英文模式、繁体转换、OCR 屏译、公共内置节点。

## 使用说明

1. 安装 `.apk`（Android 8.0+，建议运存 **6 GB+**；也支持 **雷电模拟器 9** 等 x86_64 安卓模拟器，建议分配 4 GB+ 内存并保持系统 WebView 较新）。
2. 登录 DMM：默认 **直连模式**（继续使用手机现有代理），或切到 **内置代理** 填入自己的订阅链接/节点（进游戏后自动断开切直连）。WebView 内优先使用 DMM 邮箱密码登录。
3. 首次进入中文模式时，应用会在本地缓存补丁后的资源包（位于私有目录 `files/patched-bundles/`），二次启动直接秒读；游戏更新导致 hash 变化时会自动清理旧缓存并重新补丁。

## GitHub Actions 自动编译打包

本仓库已配置 `.github/workflows/build-apk.yml`：

1. 将本目录推送至 GitHub 仓库的 `main` 或 `master` 分支；
2. GitHub Actions 会自动运行：
   - `gradle testDebugUnitTest`（单元测试）
   - `gradle assembleDebug assembleRelease`（构建 Debug 与 Release APK）
3. 在 **Actions → Build Android APK → Artifacts** 下载 `kurisute-launcher-android-apk`（含 `release` 与 `debug` 两个 `.apk`）；
4. 推送 `v*` 标签（如 `v1.0.0`）时，会自动创建 GitHub Release 并附上 `.apk` 文件。

### 可选：配置正式签名密钥

未配置签名密钥时，Release 构建会自动回退使用 Debug 签名以便直接安装测试。如需正式签名，请在仓库 **Settings → Secrets and variables → Actions** 中添加：

- `KEYSTORE_BASE64`：`base64 -w 0 release.jks` 的输出
- `KEYSTORE_PASSWORD`：keystore 密码
- `KEY_ALIAS`：密钥别名
- `KEY_PASSWORD`：密钥密码

## 目录结构

```text
├── .github/workflows/build-apk.yml        # GitHub Actions 云端自动构建与发布
├── app/
│   ├── build.gradle.kts                   # 应用构建配置与依赖
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/zh-missing-dict.json
│       │   ├── java/com/kurisute/launcher/
│       │   │   ├── MainActivity.kt        # WebView 宿主、沉浸全屏与极简菜单
│       │   │   ├── LauncherPrefs.kt       # SharedPreferences 配置持久化
│       │   │   ├── GameScriptBuilder.kt   # 全帧 document-start JS 注入
│       │   │   └── patcher/
│       │   │       ├── BinaryIO.kt        # 大小端二进制读写工具
│       │   │       ├── Lz4Decoder.kt      # 纯 Kotlin LZ4 块解压
│       │   │       ├── UnityFsCodec.kt    # UnityFS 解读与流式无压缩写出
│       │   │       ├── SerializedFileCodec.kt # SerializedFile v22 解析与 8 字节对齐回写
│       │   │       ├── BundlePatchers.kt  # 清单 / scene / font / table 补丁逻辑
│       │   │       └── LocalizationPatcher.kt # WebView 拦截、CORS、ETag 与磁盘缓存
│       │   └── res/                       # 暗色极简布局、矢量图标与中文文案
│       └── test/java/com/kurisute/launcher/patcher/
│           └── PatcherCodecTest.kt        # 补丁编解码单元测试
├── reference/                             # PC 版参考脚本（保留不改动）
└── SPEC.md                                # 迁移蓝图（保留不改动）
```
