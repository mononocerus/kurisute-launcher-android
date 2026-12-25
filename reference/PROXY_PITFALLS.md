# 内置机场代理（Mihomo）踩坑与避雷清单（给安卓端）

本文整理自 PC 版 `kurisute-launcher` 实测踩过的真实问题，并补充了安卓端落地时必避的 5 个大雷。同目录已附带 PC 版完整参考实现：
- `reference/subscription-parser.js` — 订阅三级解析、去重、日本节点置顶
- `reference/proxy-manager.js` — Mihomo 生命周期、动态端口、节点热切换、分流直连、进游戏自动断开

---

## 一、订阅拉取与解析踩过的坑

1. **机场防火墙校验 `User-Agent`（拉取返回空 / 403 / HTML 假页面）**
   - 同一条订阅链接，普通浏览器 UA 或默认 HTTP 客户端 UA 往往拉不到 Clash 配置，或者直接被 WAF 拦掉。
   - **解法**：内置多 UA 轮询重试，顺序参考：
     1. `ClashforWindows/0.20.39`
     2. `clash.meta`
     3. `mihomo/1.19.36`
     4. `v2rayN/6.60`
     5. 桌面 `Chrome` UA
   - 同时注意：**HTTP 200 不代表成功**，很多机场拦截页会返回 200 HTML，必须拿返回值真的尝试解析出 `proxies.length > 0` 才算成功；失败就继续换下一个 UA。

2. **订阅格式五花八门，必须三级回退解析**
   - 顺序：① Clash / Mihomo YAML（取 `proxies` 数组）→ ② 明文 URI 列表（`vmess://` / `ss://` / `trojan://` / `vless://` / `hysteria2://` / `hy2://`）→ ③ Base64 解码后的 URI 列表（兼容 URL-safe Base64 `-`/`_` 和补 `=`）。
   - **节点重名必须去重**：部分机场会有同名节点，导致 Mihomo 启动或 `/proxies` 切换报错；重复名自动加 ` (2)`、` (3)`。
   - **日本节点置顶**：正则匹配 `(日本|东京|東京|大阪|埼玉|横滨|名古屋|福冈|jp|japan|tokyo|osaka|🇯🇵|\btyo\b|\bkix\b|\bnrt\b)`。

3. **新协议兼容性雷区（`anytls` / `hysteria2` / `vless reality`）**
   - 实测用户机场里有 **`anytls`** 这类新协议，旧版 Clash 内核直接报错起不来。
   - **解法**：务必使用最新版 **Mihomo (Clash.Meta)** 内核；且解析 Clash YAML 时，对 `proxies` 里的每个节点对象**原样透传全部字段**，**切勿手写字段白名单**，否则会把 `reality-opts`、`client-fingerprint`、`alpn`、`sni` 等扩展字段丢掉。

---

## 二、节点切换与 DMM 锁区踩过的坑

1. **Keep-Alive 旧连接残留导致「切换节点后依然锁区」**
   - 调 `PUT /proxies/DMM` 切换节点后，Mihomo 只对**新建连接**生效；浏览器/WebView 之前复用的 HTTP Keep-Alive / HTTP2 长连接仍走旧节点或旧直连出口，结果刷新还是看到「このサービスはお住まいの地域からはご利用になれません」。
   - **解法**：切换节点后必须立刻调用 **`DELETE /connections`** 清空 Mihomo 所有活动连接，并同步关闭/刷新 WebView 连接（PC 版调 `gameSession.closeAllConnections()` 后重载登录页）。

2. **机场后端节点轮换导致「昨天能用今天突然锁区」**
   - 实测出现过老缓存节点突然无法过 DMM 地区限制，但**重新拉取一次订阅**后立刻恢复（机场换了 IP/密码/域名）。
   - **解法**：UI 上务必明显保留**「重新拉取」**按钮，并在检测到地区限制提示页时友好提示用户“尝试重新拉取订阅或换其他日本节点”。

3. **测延迟 URL 不要测 Google**
   - 有的日本节点能连 Google 但被 DMM 屏蔽了 IP。
   - **解法**：测速接口统一测 **`https://www.dmm.co.jp/favicon.ico`**（`/proxies/{name}/delay?timeout=5000&url=https%3A%2F%2Fwww.dmm.co.jp%2Ffavicon.ico`）。

---

## 三、登录鉴权与自动断开时机踩过的坑

1. **登录阶段就必须分流直连游戏静态资源**
   - 仅 DMM 门户和鉴权走日本节点，游戏静态资源域名必须走 `DIRECT`（否则 300+ MB 的 Unity 资源白白烧机场流量且更慢）：
     - `d1yl2keu90rg3.cloudfront.net`
     - `games.mofushippo.com`、`*.mofushippo.com`
     - `localhost`、`127.0.0.1`、`<local>`
   - Mihomo 规则和 WebView 代理 Bypass 列表里**两边都要加上**。

2. **断开代理的时机：既不能太早，也不能永不断开**
   - **太早断**：刚打开 `play.games.dmm.co.jp` 或 `osapi.games.dmm.com` 时还没完成账号鉴权，这时候断会直接掉线或锁区；
   - **永不断**：早期只靠单一条件检测，结果进游戏后代理一直没关。
   - **稳妥解法**：
     - 主触发：监听控制台/日志/请求中真正进入游戏本体的信号（PC 版是 `login_game_success` / `init_game_success`）；
     - 兜底触发：启动游戏页后挂一个 **90 秒安全定时器**，防止日志格式变化导致代理一直挂着；
     - 触发后立刻切直连 **并彻底终止 `mihomo` 子进程**，做到 0 后台代理进程、0 额外流量；
     - 同时监听 DMM 登录/鉴权页重定向，必要时自动重新拉起登录代理；手动切换代理时不要被自动断开误关（PC 版用 `phase = 'manual-proxy'` 区分）。

3. **Google OAuth「此浏览器不安全」拦截**
   - 在内嵌 WebView 里点 Google 第三方登录时，Google 会检测容器指纹并提示「浏览器不安全 / 要求密钥」。
   - **解法**：伪装最新桌面 Chrome UA，尽量去掉暴露内嵌壳的请求头（如 `X-Requested-With`、带品牌信息的 `Sec-CH-UA`）；安卓端如仍被 Google 拦，建议在 UI 提示用户**优先使用 DMM 邮箱密码登录**（最稳）。

---

## 四、端口冲突与隐私红线

1. **禁止写死 `7890` / `9090`**：用户手机或电脑上很可能已开了 Clash/FlClash/Mihomo，写死端口必冲突。启动前**动态探测空闲端口**（例如从 `17890+` 和 `19090+` 起找），且务必设置：
   - `bind-address: 127.0.0.1`
   - `allow-lan: false`
2. **启动就绪检测**：`spawn` 后不要 `sleep` 盲等，轮询 `GET http://127.0.0.1:<controllerPort>/version`（每 200ms 一次，最长 6 秒），超时立刻 `kill` 并清理。
3. **隐私红线**：机场订阅链接、节点 YAML、Cookie 只能写在 App 私有目录（如 `context.filesDir`），**严禁提交到 Git、打进 APK/Release，也不要打印完整订阅 URL 到日志**。

---

## 五、安卓端额外必避的 5 个大雷

1. **Android 10+ `W^X` 安全策略（禁止执行 `filesDir` 里的二进制）**
   - 在安卓 10 及以上，`Runtime.exec` / `ProcessBuilder` **不能**执行放在 `context.filesDir` 或 `cacheDir` 的 `mihomo` 可执行文件（会直接报 `Permission denied` / `EACCES`）。
   - **唯一稳妥做法**：把 `mihomo-android-arm64-v8` 重命名为 **`libmihomo.so`**，放进 **`app/src/main/jniLibs/arm64-v8a/libmihomo.so`**，并在 `AndroidManifest.xml` `<application>` 中配置 **`android:extractNativeLibs="true"`**（同时 Gradle 里 `packaging { jniLibs { useLegacyPackaging = true } }`）。运行时从 **`File(applicationInfo.nativeLibraryDir, "libmihomo.so")`** 启动。

2. **优先用 `androidx.webkit.ProxyController`，不要搞 `VpnService`**
   - `VpnService` 需要弹窗申请全局 VPN 权限、写 TUN 转发、还会**顶掉用户手机自己正在用的代理软件**。
   - **更优解**：使用 `androidx.webkit.ProxyController`（先用 `WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)` 判断）：
     - 登录期：`setProxyOverride` 指向 `127.0.0.1:<mixedPort>`，并用 `addBypassRule` 排除 `d1yl2keu90rg3.cloudfront.net`、`*.mofushippo.com`、`localhost`、`127.0.0.1`；
     - 进游戏后：一行 **`clearProxyOverride`** 秒切直连，不弹窗、不影响手机其他 App。

3. **`OkHttpClient` 不受 WebView `ProxyController` 影响**
   - 这是把双刃剑：
     - **好处**：`LocalizationPatcher` 用 OkHttp 拉取游戏大资源包天生直连，不走机场代理、不烧流量；
     - **注意**：拉取机场订阅本身也走 OkHttp 直连；如果某机场订阅域名被墙，要做好多 UA + 提示用户先开系统代理拉取一次，或支持**直接粘贴/导入本地 Clash YAML 文本**作为兜底。

4. **生命周期防僵尸进程与端口泄漏**
   - 切直连、`Activity.onDestroy()`、进程重启前务必调用 `process.destroyForcibly()` 并清空端口状态；同时确保工作目录（`-d`）指向 `File(context.filesDir, "mihomo")`，不要尝试写只读的 `nativeLibraryDir`。

5. **GitHub Actions 动态拉取内核，不要把 `libmihomo.so` 提交进 Git**
   - 在 CI（`build-apk.yml`）里用 `GITHUB_TOKEN` 请求 `https://api.github.com/repos/MetaCubeX/mihomo/releases/latest`，下载 `mihomo-android-arm64-v8-*.gz`，解压后放到 `app/src/main/jniLibs/arm64-v8a/libmihomo.so`（并在 `.gitignore` 中忽略它），保持仓库清爽。
   - 注意核对实际资源文件名（部分版本带 `-compatible` 或区分 `arm64-v8` / `armv7`），仅打包手机主流的 `arm64-v8a` 即可大幅减小 APK 体积。
