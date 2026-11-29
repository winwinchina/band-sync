# BandSync v0.5 — 智能手表全缓存采集（安卓手动版）

## 这是干嘛的（v0.5 当前版）

手动一次读回手表内**全部缓存**（近 3 天 步数/心率/睡眠 + 原始血压块），原始包全量落 JSON + 尽力解析 + 汇总先行。一批数据两用：**①增量上传 ②存量比对**。只读、手动、不常驻、不触发主动测量。

> 方案权威：`D:\Users\Administrator\Documents\Obsidian知识库\乐华知识库\50 Projects\2026-11-29-BandSync定时主动采集可行性方案.md`（L2）

### v0.5 相比 v0.3 的改动
- 命令从 4 条（A1/A0/A8/D8）扩到 **11 条串行队列**：A7 能力包 / B8 功能开关 / A0 电量 / A8 步数 / D8 统计 / **D1 day0-2 三天历史** / **E0 day0-2 睡眠**。
- **串行状态机**：一条命令收到回包或静默 1.1–1.8s 判结束再发下一条（Veepoo 协议一次只认一条，D1 传输中发别的会 abort）。90s 看门狗防死等。
- **D1 双格式解析 + 标注**：协议两份开源文档互斥（S226 固定帧含步数/心率/卡路里/距离但无血压；APK TLV 流含 B8 血压块但内部布局未展开）——两种都解析、都写进 JSON，血压块**只留原始 hex 待对表，绝不臆造收缩压/舒张压偏移**。
- **原始包全量落盘**：`raw_notify_all` 保底，解析坏了也能离线重解。
- **导出**：新增「4 分享采集 JSON」按钮（FileProvider），可发到微信/文件管理器拿去对表。
- 汇总先行：JSON 的 `summary` 给步数(A8) + 心率 max/min/avg，先跟原厂 APP 主面板对表。

### 🔴 字节布局纪律（11-21 读图翻车教训）
字段名/字节偏移必须**对真实回包 + 原厂 APP 显示**逐字核对，禁止凭记忆编。JSON 里 `parse_notes` 写明了哪些是推测、哪些待对表。

### v0.5 操作步骤
1. 编译出 APK（见下方「路线 A/B」——本机 Dell 无 SDK/Gradle，只能云端或 Android Studio）。
2. 手机装 APK，**彻底退出 H-Band + 系统蓝牙设置里忘掉手表配对**（BLE 独占）。
3. 打开 App，授权蓝牙/附近设备/定位权限，开手机蓝牙，**点亮手表屏幕**。
4. 建议**早晨之后**操作（睡眠过夜才生成）。
5. 点「1 扫描」→「2 读全缓存」→ 等约 15–25 秒日志出「采集完成」。
6. 点「4 分享采集 JSON」把 JSON 发到电脑/微信，看 `summary` 能否对上原厂 APP 主面板；对上了再谈增量/比对落地。
7. 可选：服务端在 ZeroTier 内网时，填地址点「3 上传」（两用途分流是下一步，本版 payload 带 `cache_json`）。

---

## 旧版说明（v0.1，诊断版）
一个最小 Android App：**扫描 → 连手表 → 按 Veepoo 协议握手读数据 → 原始回包 dump + 写 CSV**。
当前是**诊断版**，第一目标是确认你那块 Z06 到底跑不跑 Veepoo/S226 协议，不是成品。

> 设备身份（已联网核实）：Z06 = Makibes Z06，芯片 Nordic NRF52832，配套 APP 正是 **H Band**（Veepoo 系）。链条 Z06 → H Band → Veepoo → F008 服务，与实测"找到 F008"吻合。（2026-11-20 之前误记为 Z60，已更正。）

## 为什么这么写
你的需求演进：截图给 AI 解析 → 太繁琐 → 想一键同步。Z06 无导出功能、APP 缓存读不到（沙箱）、BLE 独占连接，只剩"自己写 APP 直连手表读"这一条路。协议公开，故有此工程。

工程路径（库外，按 AGENTS.md 约定）：`D:\AI-Projects\band-sync`

## 怎么用（两条路，云端最省事）

### 路线 A：云端编译（推荐，本机无需装任何东西）
本机 Dell 没装 Android SDK / Studio，用 GitHub Actions 免费云端编译出 APK：

1. 把整个 `band-sync` 目录推到 GitHub 一个新仓库（公开或私有都行，私有每月也有 2000 分钟免费额度，够用）。
2. 进仓库 → Actions 标签 → 左侧点 `Build BandSync APK` → 右侧 `Run workflow` → 再点一次绿色按钮。
3. 等 2–5 分钟跑完（变绿），页面底部 `Artifacts` 里下载 `bandsync-debug-apk`，解压得到 `app-debug.apk`。
4. 把 APK 传到安卓手机安装（debug 版自带签名，直接能装）。

⚠️ 已修好的坑（别再改回去）：
- `gradle.properties` **必须** `android.useAndroidX=true` —— v0.5 引入 `androidx.core:core`（FileProvider）后，不开会在 `checkDebugAarMetadata` 直接 fail（含原生 Activity 也要开，FileProvider 是 ContentProvider 不冲突）。
- `build.gradle` 里**不能有** `allprojects { repositories }` —— 与 `settings.gradle` 的 `FAIL_ON_PROJECT_REPOS` 冲突，会构建失败。仓库统一在 settings.gradle 声明。
- 本工程**缺 `gradle-wrapper.jar`**，所以 workflow 里删掉 wrapper 目录、改用 `setup-gradle` 云端装 Gradle 8.2 + `gradle assembleDebug`，**不跑 `./gradlew`**。
- AGP 8.1.4 需 **JDK 17**（不是 8），workflow 已配 `setup-java@v4` + temurin 17。
- 如果国内 `git push` 超时但网页能开，可用镜像 `git push https://ghfast.top/https://github.com/<用户>/<仓库>.git`；或用 GitHub Contents API 逐文件上传触发构建。

### 路线 B：本地编译（需装 Android Studio）
1. Android Studio 打开本目录（AGP 8.1.4 / compileSdk 34 / minSdk 21），Studio 会自动补齐 wrapper 并下载依赖。

### 装上手机后的操作步骤（两条路线通用）
2. **先彻底退出 H-Band**，系统蓝牙设置里"忘记此设备"解除配对 —— BLE 独占，不清干净连不上。
3. 打开 App，授权蓝牙/附近设备/定位权限，打开手机蓝牙。
4. 点亮手表屏幕（唤醒广播）。
5. 点「1 扫描」等 10 秒 → 设备列表按信号强度列出。
6. 点「2 连接并同步」→ 看日志区输出。
7. 点「复制日志/CSV 路径」拿到 CSV 位置（在 App 外部私有目录 `files/bandsync.csv`）。

## 怎么判读日志（关键）
| 日志出现 | 结论 | 下一步 |
|---|---|---|
| `没有 F008 服务` | ❌ 不是 Veepoo 协议 | 把打印出来的服务 UUID 列表发给 AI，换协议重写 |
| `找到 F008 服务` | ✅ 协议对上了 | 往下看握手 |
| `握手状态：…成功 ✅` | ✅ 密码 0000 有效 | 能读到数据 |
| `步数A8=...` 有非零值 | ✅ 步数命令确认 | 可正式做同步 |
| `没收到任何 notify` | ⚠️ H-Band 没退干净 / 表没唤醒 / 密码非0000 | 逐项排查 |

## 协议出处（承重墙，已联网核对）
- 项目：github.com/Grumbel/S226 —— `PROTOCOL.md` + `VeePoo_HBand_BLE_Protocol.md`
- 两源一致：服务 `f0080001-…`、写特征 `f0080003-…`、通知特征 `f0080002-…`；握手 `A1` 包带当前时间，默认密码 `0000`。
- **两源有分歧（代码里两种都试 + 原始包全 dump）**：
  - 电量：`A0 00`，一源说回包 `[4]` 是 0–4 档，另一源说 `[2]` 是 `0x80|百分比`。
  - 步数：一源用 `A8`（`[1..4]` 大端），另一源用 `D8`（今日统计，逐字节布局未公开）。
- 命令间隔 ~120–200ms（官方 App 节奏，太短会丢包）；每包固定 20 字节补齐。

## v0.3 修复说明（2026-11-20 三次实测后 · 真凶）
- v0.2 日志出现 `写跳过：gatt/写特征为空`，且 CCCD(status=0)、订阅全成功但命令一条没写出去。
- 🔴 **真正根因（我 v0.2 诊断错了一层，认）**：`connectBestAndSync()` 里 `dev.connectGatt(...)` 的返回值**从未赋给成员 `gatt`**。服务发现/CCCD 订阅全走回调参数 `g`，所以一路绿灯；但 `writeRaw()` 检查的是成员 `gatt`（恒 null）→ 四条命令在 v0.1 静默 return、v0.2 打"写跳过"。**跟 Write Request/Write Command 无关**，v0.2 改的写类型是无害的保留项。
- 修复：`gatt = dev.connectGatt(...)` + 在 onConnectionStateChange / onServicesDiscovered 回调里用参数 `g` 二次赋值兜底。加 `connectGatt 返回值=有效✅` 日志。版本升 v0.3。

## v0.2 修复说明（2026-11-20 二次实测后 · 非根因）
- 第一次实测日志：F008 服务✅、CCCD 订阅 `onDescriptorWrite status=0`✅、握手包字节正确✅，但 0 notify、且全程无 `onCharacteristicWrite` 回调。
- 定位：Veepoo/S226 协议原文（Grumbel/S226 PROTOCOL.md）明确——命令用 **Write Command（无应答，WRITE_TYPE_NO_RESPONSE）**，CCCD 才用 Write Request。原代码未设 writeType，Android 默认成需应答的 Write Request，设备不回 response，导致命令回调永不触发、也不回数据。
- 修复：① `writeRaw()` 显式设 `WRITE_TYPE_NO_RESPONSE`；② 握手包 offset[13] 由 0 改为 0x04（H-Band 抓包原文 `01 01 04`）；③ 加长命令间隔、finishSync 延到 5.5s；④ 写返回值/writeType 全打日志。
- 源码出处：https://github.com/Grumbel/S226 （PROTOCOL.md + VeePoo_HBand_BLE_Protocol.md）。

## 已知约束
- 手表 BLE 只认一个 central：H-Band 必须退干净，否则连不上（即使广播还在）。
- 采集端必须常驻手表旁边（BLE ~10m），手机带走就断。
- 消费级参考数据，非医疗级。
- 密码非 0000 的情况本版未处理（需从改造包/抓包拿）。

## 服务端（ZeroTier 内网限定）

### 🔴 数据主路径：H-Band 导出明细长图（v0.2 口径变更，2026-11-21）

BLE 直读手表**给不了明细**——手表对外协议没有血压历史，步数/心率只能实时读、无逐条历史。
用户从 H-Band App 导出的明细长图才是全量数据源：
**步数**(每半小时一条)、**心率**(每半小时一条)、**血压**(每 10 分钟一条)、**睡眠**(跨夜结构：深/浅睡/苏醒/质量)。

操作流程（详见 `server/SCREENSHOT_OCR_PROMPT.md`，含四条读图提示词）：
1. 从 H-Band App 导出明细长图（步数/心率/血压）+ 睡眠详情（当天早上出前一晚的）。
2. 分别发给多模态 AI（豆包 / WorkBuddy），附对应提示词 → AI 输出逐条时间序列 JSON。
3. 合并成上传 JSON（`details` 放逐条明细、顶层放汇总），让 AI 直接调 MCP 或 `POST /api/upload`。**睡眠单独一条、按入睡日期存**，不与当天步数合并。
4. 按 (device, stat_date) 唯一，同一天重复上传 = 修正覆盖，不堆数据。

BLE 采集端（App 的扫描/连线/上传按钮）保留为兼容，不再投入开发。

### 三件套（内网免鉴权）
- **Web 查询**：浏览器开 `http://192.168.195.90:8770/`（Dell 测试）或走反代 `.133:9443`；页面上方是每日健康快照（点某天展开逐条明细），下方是 BLE 原始包（兼容）。
- **MCP**（供 WorkBuddy 等 AI）：streamable-http，端点 `http://192.168.195.90:8770/mcp`，无需 header。主路径工具：`daily_details`（逐条明细）/ `list_daily` / `get_daily` / `daily_trend`；兼容工具：`list_sessions` / `get_session` / `query_steps` / `search_raw` / `stats`。
- **上传 API**：`POST /api/upload`（带 `stat_date` = 健康快照；不带 = 旧 BLE 包）。

服务端规格 `server/SPEC.md`，部署：一步到位 `server/DEPLOY.md`；先 Dell 测试再迁 server100（反代切 upstream）`server/TEST_DEPLOY.md`。

> 安全：整套只监听 ZeroTier 内网地址，公网不可达；应用层再加 IP 白名单。无 token / 账号——前提是这个 ZT 网络里只有可信设备，任何入网设备都能无凭证访问。

## 下一步
攒够几天截屏数据后，用 MCP 的 `daily_trend` 做趋势分析。血压只有面板显示值（App 历次现场测量），无手表历史接口，这是消费级参考数据、非医疗级。
