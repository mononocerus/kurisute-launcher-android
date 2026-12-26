# 自动战斗（活动 / 爬塔 / 重复刷关 + 自动吃体力药）与爬塔满星助手 — PC → Android 实现交接文档

> 本目录同时已同步 PC 端最新源码参考与新图标：
> - `reference/icon.png`（256×256 圆角 PNG，桌面/任务栏图标）
> - `reference/icon-512.png`（512×512 无圆角满画幅 PNG，适合生成 Android Adaptive Icon 前景与各密度 mipmap）
> - `reference/auto-runner.js`（完整混合事件 + 轻量局部像素传感器自动战斗引擎）
> - `reference/tower-helper.js`（爬塔满星编队查询 + 悬浮窗实现）
> - `reference/growth-tracker.js`（无损 Protobuf 背包体力药 / 角色战力 / 关卡体力消耗解析）
> - `reference/game-scripts.js`（无损 XHR/Fetch 二进制协议监听器 + 悬浮窗 CSS 白名单）

---

## 一、底层数据采集：无损 Protobuf 协议监听（核心前置）

游戏所有接口均走 `POST https://games.mofushippo.com/game/`，请求和响应体都是 **未加密的 Protobuf 二进制**，但服务端返回头是 `Content-Type: text/plain`。
- **避坑**：如果直接读 `responseText` 或 CDP 文本响应，非 UTF-8 字节会被破坏为 `\uFFFD`，导致 varint 解码错乱！
- **正确做法**（见 `reference/game-scripts.js` 的 `GAME_PROTO_OBSERVER_SOURCE`）：
  - 在 WebView 注入脚本 Hook `XMLHttpRequest.prototype.send` 和 `window.fetch`；
  - 遇到 `games.mofushippo.com/game` 时直接取 `ArrayBuffer` / `resp.clone().arrayBuffer()`；
  - 读首字节 varint（`u8[0] === 0x08` 后的 field 1 即 `MsgId`）；
  - 命中监听表时转为 Base64，通过 `console.info('__CRYSTAL_PROTO__:' + json)`（Android 端更推荐直接走 `@JavascriptInterface` 回调到 Kotlin，零日志开销）。

### 关键 `MsgId` 与 Unity 控制台事件一览
| 来源 | 标识 | 用途 |
| :--- | :--- | :--- |
| Protobuf | `MsgId = 97` | 活动全难度进度（`E005`/`E006`），提取 `\x1a[\x09\x0b]\n\x07(\d{7})(\x10\x01)?`：`51/96xxx`=Easy、`52xxx`=Normal、`53xxx`=Hard，带 `\x10\x01` 为已通关 |
| Protobuf | `MsgId = 101` | 登录全量快照：玩家所有自有角色 `6xxxxx`（含等级 `f10.f1` 与 packed varint 属性 `f16`）、背包体力药数量（`2412xxxx` 限时、`24110001` 普通小鱼干）、当前体力 `Field 7 -> f7` |
| Protobuf | `MsgId = 1020` | 吃体力药后的最新背包库存包（结构同 `101` 的背包块，每次吃药后实时刷新库存并 `currentStamina += 30`） |
| Protobuf | `MsgId = 3039` / `3053` | 活动/爬塔准备进入关卡，含当前 7 位 `stageId`（如 `5300618` = Hard 3-19、`5300619` = Hard 3-20 Boss） |
| Protobuf | `MsgId = 3031/3033/3035` | 活动关卡进入 / 结算（`3035` 含最新 `currentStamina` 与角色最新 `f16` 战力） |
| Protobuf | `MsgId = 3051/3053/3055` | 爬塔关卡进入 / 结算 |
| Protobuf | `MsgId = 3090` | 爬塔 1~50 层进度（`8800100`~`8800149`），每 5 层 Boss 关携带 5 字节满星完成位掩码（如 `[1,1,1,1,0]`） |
| Unity Console | `eventId:stage_start` / `stage_end` / `stage_result` | 战斗开始 / 结束 / 进入结算界面（战斗期间 **零截图** 静默等待 `stage_result`） |
| Unity Console | `[ActivitySelect] phase=open` | 确认已回到活动选关界面 |

---

## 二、自动战斗引擎架构（事件驱动 + 局部像素传感器）

不依赖整屏重型 OCR 或盲目死等定时器，而是 **「网络/Console 事件定大状态 + 5ms 极小矩形像素采样定 UI 界面」**。
所有坐标 `(rx, ry)` 均基于 **16:9 游戏 Canvas 视口** 归一化（`0.0 ~ 1.0`），在 Android WebView 上直接映射到 Canvas 实际 `Rect` 后通过 `MotionEvent.obtain` 派发触摸/滑动事件即可。

### 1. 关键归一化坐标（`COORDS`，详见 `reference/auto-runner.js`）
- **活动难度标签**：`Easy (0.469, 0.160)` / `Normal (0.572, 0.165)` / `Hard (0.694, 0.160)`
- **活动 3 槽位选关列表**（`rx = 0.510` 精准避开右侧掉落物图标和兑换所）：
  - `Slot 1 (0.510, 0.295)` / `Slot 2 (0.510, 0.455)` / `Slot 3 (0.510, 0.625)`
  - 上滑触底：`(0.510, 0.680) -> (0.510, 0.180)`（连续 6 次，每次间隔 260~320ms + 惯性停稳 800~1200ms）
  - 微调步进 1 格：上滑 `(0.510, 0.600) -> (0.510, 0.420)` / 下滑 `(0.510, 0.340) -> (0.510, 0.520)`
- **活动选关页体力 `+` 按钮**：`(0.301, 0.742)`
- **爬塔 4 槽位 + Start**：`Slot 1~4` 在 `rx=0.680, ry=0.285/0.405/0.525/0.645`，`Start (0.819, 0.784)`
- **编队与出击**：`出击红蜡印 (0.915, 0.770)` / `出击确认红勾 (0.585, 0.815)`
- **剧情跳过**：`再生按钮 (0.500, 0.735)` / `右上角跳过 (0.918, 0.055)` / `跳过确认 (0.500, 0.775)` / `首通奖励关闭 (0.790, 0.605)`
- **结算画面**：`下一关 ▶▷ (0.768, 0.500)` / `再来一遍 ↻ (0.686, 0.600)` / `返回 << (0.768, 0.600)` / `战败放弃 (0.433, 0.815)` / `战败再战 (0.610, 0.815)`
- **体力界面弹窗**：
  - 第 1 行 3 个体力药红勾：`Slot 0 (0.373, 0.542)` / `Slot 1 (0.548, 0.542)` / `Slot 2 (0.720, 0.542)`
  - 数量确认弹窗右下角红勾（默认数量为 `1`）：`(0.610, 0.770)`
  - 右上角关闭红 `X`：`(0.780, 0.143)`

### 2. 轻量局部像素传感器（`REGIONS` + RGB 分类器）
在 Android 端可通过 `PixelCopy` 或截取 Canvas 对应极小矩形的 `Bitmap` 采样像素占比（6 种特征色：`isWoodBrown`、`isDeepRed`、`isParchment`、`isCreamArrow`、`isGoldRibbon`、`isLosePurple`，具体 RGB 阈值直接复用 `auto-runner.js`）：
- **`STAMINA_MODAL`（体力界面）**：优先检测！`staminaCloseX(0.755,0.115,0.052,0.068)` 红色占比 `> 0.30` 且羊皮纸/金带占比 `> 0.15` 且 `confirmRedBtn` 红色 `< 0.15`。
- **`BATTLE_CONFIRM`（出击确认）**：`modalParchment > 0.45 && confirmRedBtn.red > 0.30`。
- **`BATTLE_PREP`（出击准备）**：`prepPlaque.wood > 0.35 && prepWaxSeal.red > 0.35 && modalParchment < 0.30`。
- **`STORY_CONFIRM`（剧情再生）**：`modalParchment > 0.45 && storyBrownBtn.wood > 0.25 && confirmRedBtn.red < 0.15`。
- **`WIN_READY` vs `LOSE_READY`**：检测顶部横幅 `winBanner(0.375,0.070,0.270,0.160)`：
  - 紫色占比 `> 0.14` → `LOSE_READY`；
  - 非紫色且金色 `> 0.10` 或木色 `> 0.15` 且浅色字 `> 0.18` → `WIN_READY`；
  - 检测到 `WIN_READY` / `LOSE_READY` 后 **额外等待 1.5s** 再点按钮（防动画未结束误点）；
  - 若超过 3.5s 未检测到（如玩家升级 Rank Up 弹窗挡住横幅），自动点左上安全空白区 `(0.150, 0.200)` 消掉弹窗。
- **`hasNextBtn`**：检测 `resultNextBtn(0.725,0.465,0.088,0.070)` 木色占比 `> 0.25`，用于判断 Normal/Hard/爬塔是否还有下一关。

### 3. 三种自动模式流程
1. **活动自动推关（Easy → Normal → Hard）**：
   - 解析 `MsgId=97` 找出首个未全通难度并切换标签；
   - 根据当前已解锁数 `unlocked` 选卡槽：`1 -> Slot1`、`2 -> Slot2`、`>=3 -> 上滑触底点 Slot3`；
   - 点击卡槽后用视觉传感器分支：
     - **剧情关**：点再生 → 等跳过图标 → 点跳过 → 点确认（提前监听 `activity_select_open`，若重放已通剧情无首通奖励框则跳过点关闭）；
     - **战斗关**：出击准备 → 点出击（若弹出 `STAMINA_MODAL` 自动吃药后重试）→ 点出击确认红勾 → 静默等 `stage_result` → 判胜负（战败按 `retryOnDefeat` 与 `maxConsecutiveDefeats` 决定再战或放弃）；
     - Easy 含剧情关，每场胜利后点 `<<` 返回选关；Normal / Hard 纯战斗关，胜利后只要 `hasNextBtn` 存在就直接连点 `▶▷` 下一关（点下一关会自动进下一关编队准备，缺体力时点出击自然触发 `STAMINA_MODAL`）。
2. **爬塔自动推关（1~50 层）**：
   - 解析 `MsgId=3090` 得出已通关层数 `cleared`（`0..3 -> Slot1..4`，`>=3 -> 上滑触底点 Slot4`），再点 `Start`；
   - 爬塔全是战斗关，全程连点 `▶▷` 下一关直到 `hasNextBtn` 消失（登顶）或达到最大连败上限。
3. **重复战斗（纯按体力药刷完 + 自动补药 + 闭环找回原关卡）**：
   - **4 状态无缝启动**：在「出击准备 / 出击确认 / 战斗中 / 结算页」任意位置均可直接点启动；
   - **去掉胜利次数上限**，改为纯按用户设定的 **「最多使用限时体力药」+「最多使用普通体力药」** 刷完所有体力为止（界面实时显示背包库存并自动限制输入框最大值，同时换算预计可打场次）；
   - **体力药槽位精准映射（绝不误点钻石 + 999 防溢出）**：
     - 从 `MsgId=101`/`1020` 读取 `2412xxxx`（限时小鱼干，按 ID 升序即按最快过期排在槽位 `0..k-1`）和 `24110001`（普通小鱼干，排在槽位 `k`）；
     - 优先吃限时药（槽位 0），达上限或吃完后吃普通药（槽位 `k`，且严格校验 `slotIdx <= 2` 绝不碰钻石）；
     - 每次吃药前校验 `currentStamina + 30 <= 995`，防止超过 999 体力上限导致溢出消失；
     - 在「出击准备」点出击弹 `STAMINA_MODAL` 时，一次性连续吃够 `min(剩余药水预算, floor((990 - curStamina) / 30))` 个再点 `X` 关闭。
   - **结算页点「再来一遍」缺体力的处理（关键坑点）**：
     - 在 `WIN!!` 页面点 `↻` 缺体力时，游戏**不会**弹 `STAMINA_MODAL`，只会弹文字提示 `体力不足，请先进行体力恢复`！
     - 此时若仍有体力药预算：自动点 `<<` 退回活动选关界面 → 点体力条 `+` `(0.301, 0.742)` → 等 `STAMINA_MODAL` → 按预算与 999 上限批量吃药 → 点 `X` 关闭 → **精准找回刚才刷的关卡**：
       - 根据 `MsgId=3039` 记下的 `repeatStageId`（如 `5300618`）切回对应难度标签（`51/52/53`）；
       - **快速通道**：对照 `MsgId=97` 若为本难度最后一关（Easy/Hard 最后 Boss），直接滑到底点 `Slot 3`（零 OCR）；
       - **通用闭环通道（任意中间关如 `3-18`/`3-19` 或中途 `Boss`）**：截取 3 个卡槽左侧标签区 `(0.435, 0.215, 0.180, 0.500)`，用系统自带轻量 OCR（Android 端可用 **ML Kit Text Recognition** 或轻量数字模板匹配）读出 3 个槽位文字，匹配正则 `/([123])\s*[-–—ー一−‐‑·・.]\s*(\d{1,2})/` 或 `/\bboss\b/i`；普通关直接命中关号，中途 Boss 匹配紧邻 `X-(N-1)` 下方或 `X-(N+1)` 上方的 `Boss` 槽位；没命中则按当前数字大小单步上/下滑微调，直到精准命中并重新进关续刷！

---

## 三、爬塔满星编队查询悬浮窗（`reference/tower-helper.js`）

全部数据直接从本地已缓存的 `table` 资源包实时解析，**未来爬塔换期自动适配，无需热补丁**。

### 1. 本地 `table` 包解析规则
- **自动定位最新爬塔表**：全文搜索 `/Tower_v(\d+)/g`，取版本号最大的 `Tower_vN` 作为起始偏移；
- **提取 Boss 层 5 星条件**：匹配 `/Bosspass01\x00[^\x00]+\x00\x07(880\d{4})\x00[\s\S]{1,120}?((?:[1-4],\d+(?:,\d+)*;){2,5})/g`：
  - `floor = parseInt(stageId.slice(5), 10) + 1`（注意：`slice(5)` 而非 `slice(4)`，否则会多 100 层！）；
  - 分号拆出 5 条挑战条件：
    - `1,X`：`X` 回合以内通关
    - `2,X`：`X=0` 无人战斗不能 / 否则战斗不能 ≤ `X` 名
    - `3,101,105...`：**职业限制**（`101=骑士, 102=浪人, 103=创造, 104=佣兵, 105=猎人, 106=魔导士, 107=武者, 108=诡计, 109=术法`）
    - `4,X`：`X=0` 不使用必杀技 / 否则必杀技 ≤ `X` 次
- **提取全角色元数据（星级 / 职业 / 中日双语名）**：
  - 本名（4 位 `60xx`）：`[jaName][zhName][6xxxxx][6xxx]`（日语本名紧挨在中文名之前，注意 `锻之助之助 -> 锻之助` 清洗）；
  - 称号（6 位 `6xxxxx`）：`CTitleName(6\d{5})\x00{3}[^\x00](zh)\x00[^\x00](ja)\x00`；
  - 星级与职业：`CTitleName(6\d{5})\x00\x04(6\d{3})\x00\x01([1-5])\x00\x01\d\x00\x02\d{2}\x00\x01([1-9])\x00`（最后一位 `1..9` 对应 `jobId = 100 + n`）。

### 2. 结合玩家实时数据过滤与排序
- **自有角色战力与等级**（`MsgId=101` / `3035` / `3055`）：
  - 提取所有 `6xxxxx` 角色块：`f10.f1 = level`，`f16` packed varints 中 `hp = f16[0]/10`，`attrSum = sum(f16[2..9]/10)`，估算战力 `power = round(hp + attrSum * 8.15)`（与游戏内排序完全一致）。
- **每层 5 星完成度过滤**（`MsgId=3090`）：
  - 匹配 `/\n\x07(880\d{4})(?:\x10([\x00-\x05]))?\x18\x01(?:\x92\x03\x05([\x00\x01]{5}))?/g`；
  - **自动隐藏已满 5 星的层**，每层只突出显示 **未达成的条件**（尤其是带职业限制的条件用黄色高亮），已达成条件折叠显示在下方；
  - 若本层存在职业限制，筛选玩家自有角色中符合该职业的角色按战力降序展示（显示：`本名 · 称号`、`★星级`、`[职业]`、`Lv.等级`、绿色战力值）；无职业限制则展示高战力前 12 名。

### 3. 悬浮窗展示与 Android 适配建议
- PC 端是直接注入 WebView 顶层 `div#__crystal-tower-helper`（左上角可拖动、`z-index: 2147483647`，且必须在无白边 CSS 中加入 `:not(#__crystal-tower-helper)` 防止被隐藏）。
- **Android 端更灵活**：既可以直接复用 `buildTowerOverlayScript()` 注入 WebView（支持触摸 `touchstart`/`touchmove` 拖动），也可以直接用原生 Kotlin `BottomSheetDialog` / 悬浮 `CardView` 渲染，横屏手机上体验更好！
