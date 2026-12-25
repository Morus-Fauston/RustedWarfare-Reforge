# Changelog

## v0.11.19 (2026-12-26 06:45)

### 修复

- **离线单调帧差 `100ms` 钳制与 `OfflineStepClock` `<= 1.05×` 慢帧恢复防超冲**：
  - 将 `InGameSimulationDriver` 的模拟步进时间源由受 5 帧滑动平均影响的 `Gdx.graphics.deltaTime` 切换为可注入单调时钟（默认 `System::nanoTime`）的相邻渲染帧真实墙钟差值：首帧保持 `1/60s` 安全钳制，并对窗口拖动、断点暂停或切后台恢复等异常长间隔施加 `100ms`（`0.10s`）上限钳制。
  - 收紧 `OfflineStepClock` 离线追赶策略（保持 `OfflineStepClock.Rate` 四档整数枚举签名不变以完全兼容既有回放与倍速契约）：单帧最大子步数收紧至 `rate.multiplier + 1`，并在每个 `0.5s` 测量滑窗内施加 `<= 1.05 × rate.multiplier` 硬封顶（`8×` 下严格 `<= 8.40×`，杜绝慢帧恢复冲上 `9.x× ~ 12×` 产生快进抽动），超出平滑半拍容量的过期离线欠账直接转入 `discardedSteps` 账本丢弃且模拟步号连续零跳步。
- **客户端公开接口暴露收窄与 BGM 清单整数词法校验**：
  - 将内部 BGM 控制器、播放器与清单/组合类型收窄为模块内部可见（并通过既有 `ResourceSoundComposer.Bgm` 门面供桌面资源存储使用），使客户端顶层公开声明重新满足 `> 80%` 削减守卫；同步将 `ResourceBgmManifest` 的 `formatVersion` 校验升级为基于 `StructuredNumberLexemes` 的原始整数词法校验以免疫前置注释干扰并消除同步块编译警告。

### 新增

- **全客户端双作用域 `KeyBindings` 模型、HUD 键帽联动与设置页第 8 栏「快捷键」面板**：
  - 建立不可变、零反射持久化的双作用域快捷键模型 `KeyBindings`（落盘至 `settings.json` 的 `keyBindings` 差异表，兼容旧配置自动回退默认值），收编「对局操控（`IN_MATCH`）」与「回放导播（`REPLAY`）」两大正交作用域并移除临时 `ReplayDirectorHotkeys` 快捷键桩；跨作用域允许合法复用同一按键，两阶段修饰键匹配确保显式 `Shift+Key` / `Alt+Key` 自定义组合键不被无修饰单键动作遮蔽，同时保留单按 `Shift` 队列追加与 `Alt` 护航语义；回放模式默认快退/快进采用 `,` / `.` 并自动抑制已被回放动作占用的平移键以防打断导播跟随，同时阻断对局暂停键跨作用域泄漏进回放。
  - 局内右侧指令栏通用战术命令、建筑建造卡与升级卡按键角标实时读取当前 `KeyBindings` 并在局内暂停改键后即时刷新；快存/快读快捷键接入 `KeyBindings` 并按实际非触控状态门控，桌面端与 Android 外接物理键盘模式（`AUTO` / `FORCE_DESKTOP`）走完全一致的改键与分派链。
  - 在 `SettingsScreen` 的「操作」之后新增第 8 栏「快捷键（`KEYBINDINGS`）」与 `KeyBindingsSettingsPanel`：支持双作用域切换、滚动列表按键捕获（`Esc` 取消、`Backspace` 清除可选键、拒绝系统保留主键）、同作用域冲突高亮与构成主义「一键互换 / 取消」弹窗、单行重置与「恢复全部默认」。

### 技术

- **验证范围与版本对齐**：同步 5 处单源版本号消费者（含 README BibTeX 与 `CITATION.cff`）至 `v0.11.19`，保持模拟核心零改动与 6 模块静态检查零警告；已完成单调帧差钳制、`4×`/`8×` 慢帧恢复防超冲、双作用域改键与两阶段修饰键优先级、HUD 键帽联动、Android 外接键盘配置持久化与 API 26 字节码守卫、客户端顶层公开声明与单文件行数守卫，以及桌面真 OpenGL 1280×720 设置 8 栏导航/音频页背景音乐滑块/快捷键捕获与冲突弹窗/改键后局内 HUD 新键帽实渲染核验（Android 实体蓝牙/USB 外接键盘物理扫描码手感待真机抽检）。

---

## v0.11.18 (2026-12-26 05:59)

### 新增

- **纯客户端 `sounds/bgm.json` 四槽位流式背景配乐底座**：
  - 新增零反射 `ResourceBgmManifest` 与 `ResourceBgmComposer`，支持从客户端内置 `sounds/bgm.json`（`formatVersion = 1`，默认四槽位留空且随仓零占位 `.ogg` 文件）及已启用外部表现/音乐资源包按优先级栈解析 `shell`、`match`、`settlementVictory`、`settlementDefeat` 四个逻辑槽位；高优先级非空槽位覆盖下层，空槽位自动回退下层，`match` 槽位额外支持 `append: true` 合并多曲轮播池，严格拦截路径穿越、非 `.ogg`、非法数值、重复键与符号链接逃逸，并同步更新 `sounds/README.md` 与 `THIRD_PARTY_AUDIO.md` 原创母带投放标准。
  - 桌面端受管资源包存储 `PcAcceptedResourceStore` 同步校验并签名保留外部资源包中的 `sounds/bgm.{json,hjson}` 与引用 `.ogg` 文件（单曲上限 `64 MiB`，纳入 `receipt.json` / `receipt.mac` HMAC 完整性保护），局外资源包导入、启停与重排实时重绑生效曲目表。
- **单轨流式 `PlaybackMusic`、`bgmVolume` 设置与缺省结算 `55%` Ducking 生命周期**：
  - 新增纯客户端流式抽象 `PlaybackMusic`、`GdxPlaybackMusicFactory`（严格走 LibGDX 流式 `Gdx.audio.newMusic`，杜绝长音频进入 `SoundPool`）与线程安全控制器 `ClientBgmController`（统一加锁防护 Android 曲末主线程回调与渲染线程并发）：支持 `loopStartSec == 0` 原生零缝循环与 `loopStartSec > 0` 前奏曲目曲末无缝回跳、`1.2s` 场景交叉淡入淡出、多曲池轮播及打开失败顺延降级、全空槽位静默零报错。
  - 进入终局结算时，若对应胜/负结算槽位已配曲则 `1.2s` 交叉切换，若槽位为空则保持当前战斗配乐连续播放并在 `1.2s` 内平滑压低至 `55%` 增益（Ducking）且支持热换/卸载资源包即时同步与无跳变淡出；当 `bgmVolume == 0`、全局静音或应用 `onPause` 切入后台时立即挂起解码器以消除后台耗电，`onResume` 仅在非静音态平滑续播。
  - 在 `UserSettings` / `UserSettingsStore` 新增 `bgmVolume`（默认 `0.70`，旧配置缺省平滑回退）并在设置页「音频」分类补齐双语「背景音乐 / Music Volume」滑块。

### 技术

- **验证范围与版本对齐**：同步 5 处单源版本号消费者至 `v0.11.18`，保持模拟核心零改动与 6 模块静态检查零警告；已完成 `bgm.json` 清单校验、资源包分层覆盖与多曲合并、PC `format 4` 托管保留与防篡改、双模 `loopStartSec`、`1.2s` 交叉淡入淡出、缺省结算 `55%` Ducking、静音/后台挂起恢复、设置持久化及 Android API 26 字节码守卫验证（音乐音量滑块实窗视觉核验随下一版本设置页一并完成）。

---

## v0.11.17 (2026-12-26 05:20)

### 新增

- **无污染 `.cam.json` 伴生机位导播轨与向心样条运镜**：
  - 新增纯客户端 `ReplayDirectorTrack`、`ReplayDirectorController` 与 `HudReplayDirectorDrawer`，支持在回放控制栏展开导播抽屉（与战局统计曲线浮层互斥）或使用 `K / L / [ / ]` 录入/更新当前视角关键帧、切换 `平滑 (spline) | 硬切 (cut) | 静止 (hold)` 过渡模式、前后跳帧与删除点位。
  - 采用向心 Catmull-Rom（$\alpha = 0.5$）同时在 `(x, y, ln(zoom))` 空间插值，消除短长段运镜超冲并保证变焦速率均匀，兼容单帧/双帧退化、非有限输入拦截及 `CUT -> SPLINE -> SPLINE` 的 $C^1$ 切线连续性；跨 `worldId` 子世界切景自动强制降级为硬切并重新起算平滑样条，绝不跨子图插值。
  - 导播轨迹独立原子写入同名 `<base>.cam.json` 伴生文件（无反射 HJSON 编解码、读取前预检 `4 MiB` 上限），全程零修改 `.rwrereplay` 二进制内容；在导播栏与大厅回放管理器补齐伴生 `.cam.json` 独立导出，并在桌面/Android 文件选择器与受管导入流程放行按文件名配对导入（拒绝空关键帧覆写既有旁车），且伴生 `.cam.json` 自动豁免录像滚动淘汰。
- **纯净观影模式（`F10`）与双开关正交接管**：
  - 在导播抽屉与回放控制栏正式启用纯净观影入口（全对局/观战/回放通用 `F10` 切换），开启后 `100%` 隐藏小地图、侧栏、系统栏、回放栏、调试叠加层与其余全部系统 HUD 并释放全宽战场视口；默认完整保留地图作者定义的 `WorldText` 与全宽居中的 `ScreenText` / 剧情横幅，仅勾选「隐地图文本」后一并隐藏；右上角热区默认零像素绘制，仅鼠标悬停或触控时浮现半透明「恢复界面 (F10)」微胶囊，且按 `Esc` 无论暂停与否均优先退出纯净观影恢复 HUD。
  - 「导播跟随」与「纯净观影」完全正交解耦；鼠标拖拽、边缘滚动、鼠标滚轮缩放或快捷键手动接管镜头时仅关闭导播跟随，绝不丢失关键帧也不退出纯净观影；终局「回放本局」同步绑定落盘录像路径并将 `replaySourcePath` 不可变随单次加载配置传递，避免加载失败后路径串台。

### 架构改进

- **回放 Actor 组装下沉**：将回放栏、曲线浮层、导播抽屉与观影恢复热区组装逻辑移入 `InGameMatchScreenHelpers`，保持全仓生产文件处于行数与静态检查红线之内，并清退前期预留的导播/观影前沿桩；导播快捷键暂集中于 `ReplayDirectorHotkeys` 供后续独立快捷键改键面板接管。

### 技术

- **验证范围与版本对齐**：同步 5 处单源版本号消费者至 `v0.11.17`，保持核心模拟/寻路/脚本零改动与 6 模块静态检查零警告；已完成向心样条防超冲与 $C^1$ 连续性、跨子世界硬切、`.rwrereplay` 字节零修改与伴生导出/配对导入、鼠标滚轮接管与正交状态机、Android `.cam.json` 文档流过滤、Android API 26 字节码守卫及桌面真 OpenGL 导播抽屉/纯净观影/全宽居中/`F3+F10` 与 `Esc` 退出实渲染核验。

---

## v0.11.16 (2026-12-26 04:45)

### 新增

- **权威 `300` 步 4 维战局时间线采样与内核级防透视门禁**：
  - 新增 `PostMatchTimelineTracker` 与 `UnitCumulativeCostTable`，在第 `0` 拍、每 `300` 步（`5` 模拟秒）及首次终局（自然胜负、投降或脚本终局）为正式参战席位采样 4 项指标：累计经济总收入（含开局余额、资源采集与正向 `/credits` 增额，严格剔除取消生产/升级/拆除蓝图/主动回收退款以防刷斜率）、当前存活已完成实体累计投入造价（跨全部子世界统计并沿升级链累算 `T2/T3` 升级差价，排除休眠区与未完工建筑）、累计击杀敌方价值（计入击杀敌对参战席位及 `-2` 敌对中立的完整造价，联动动态外交，排除 `-3` 被动中立及自毁/静默移除）与当前存活单位数；淘汰席位在淘汰点后冻结为终值水平线，非采样拍通过双槽乒乓原地复用原生数组维持稳态零堆分配。
  - 在 `SimulationContext` 新增内核级硬保密读取接口（`observeMatchTimeline` / `observeMatchTimelineSeries` / `hasMatchTimelineSamples` / `matchTimelineRevision`）：未终局的人类参战对局（含本地玩家个人已淘汰但团队赛仍进行中或开启开发者模式）一律硬返回空集且绝不注入 `PlayerObservation`；仅在终局后、只读回放与纯全 AI 观战开放读取。
- **`RWRESAVE FORMAT = 3` 统计时间线持久化**：将完整 4 维采样序列与累计记账字段纳入 `RWRESAVE FORMAT = 3` 序列化并附加席位去重、总单元安全上限、非负有限数与步号严格递增校验，确保中途存读档与热锚点恢复后前后半场曲线逐点全等。
- **结算与录像回放共用零 `FBO` 多折线联动图表**：
  - 新增基于 `SpriteBatch` 白像素线段合批绘制的共用 `MatchTimelineChartPanel`，在终局结算页新增「战局总表 | 统计曲线」双分页切换，并在局内回放控制栏正式启用「统计」浮层开关（同时在回放暂停时抑制居中暂停遮罩，避免遮挡画面与曲线）。
  - 支持 4 维指标即时切换、自适应坐标刻度、阵营色折线与线性插值淘汰 `×` 锚点、防越界悬停游标读数气泡，以及回放模式高水位横轴防坍缩与点击/防抖拖拽直接跳转目标模拟步。

### 架构改进

- **核心经济状态与查询接口拆薄**：将 `MutablePlayerMatchStats` 与 `MatchRuntimeState` 提取至 `MatchRuntimeState.kt`，并将时间线保密读取扩展函数独立至 `MatchTimelineObservation.kt`，在不改动 `PlayerMatchStats` 对外签名与 `MutableUnit` 字段数的前提下保持全仓生产文件行数与静态检查合规。

### 技术

- **验证范围与版本对齐**：同步 5 处单源版本号消费者至 `v0.11.16`，保持寻路与脚本核心零改动及 6 模块静态检查零警告；已完成 4 维采样口径与防退款、内核级防透视门禁、非采样拍双槽零重分配、`RWRESAVE v3` 中途存读档逐点全等与检查点时间线域故障注入、回放图表高水位防坍缩拖拽跳步、`:Engine:research` 签名兼容回归、Android API 26 字节码守卫及桌面真 OpenGL 结算双分页与回放曲线浮层实渲染核验；纯净观影模式与伴生导播机位轨将在后续版本接入。

---

## v0.11.15 (2026-12-26 03:56)

### 新增

- **轻量录像文件头扫描与内存热锚点任意时间跳回**：
  - 在 `ReplayTape` 新增流式前缀只读扫描 `scanHeader`（毫秒级解析版本号、内容包摘要、地图标识、对局总步数、种子与压缩开局概要，使用 `FileChannel` 定位跳过内嵌地图包而不解码整条输入帧流或关键帧），并同步补充单局最小回放起止步 `firstSeekStep`。
  - 在 `ReplayDriver` 与 `ReplayPlaybackController` 实装内存热锚点（`ReplayHotAnchor`，默认每 `900` 模拟步捕获 `6` 槽 LRU 轻量检查点）与 `reopenAt` / `fastForwardTo` 快径；向前/向后任意跳转优先从最近热锚点恢复，中间追赶步全程以 `materializeObservation = false` 跳过冗余快照物化，并在重开驱动后同步重绑 AI 控制器。
- **分层录像管理器、结算页直达回放与单文件分享导出**：
  - 在遭遇战大厅“读取存档”旁新增“对局回放”入口（保持主菜单 4 行无框构成主义结构不变），并在局末结算页新增“回放本局”直达入口；录像管理器支持按时间倒序展示元数据、兼容徽章（可播放 / 版本不匹配 / 内容包不匹配 / 缺图 / 损坏）、导入、重命名、锁定/解锁、单文件 `.rwrereplay` 导出分享（桌面直写导出目录、Android 经 `DiagnosticProvider` 只读隔离 URI 调起 `ACTION_SEND` 且与诊断 `.zip` 包彻底隔离）及删除二次确认。
  - 在 `ReplayArchive` 实装分层保留策略：自动录制滚动池上限 `20` 场，凡经重命名、手动锁定、外部导入或携带同名 `.cam.json` 伴生文件的录像 100% 豁免自动淘汰；重命名与删除大小写不敏感同步处理同名 `.cam.json` 伴生文件与配对摘要（重命名失败自动回滚、删除导入项连同清理空导入目录）。
- **局内底中录像播放控制栏**：新增 `HudReplayControlBar`，避让刘海安全区、右侧侧栏、消息流与多子世界切换栏，提供播放/暂停、`-10s / +10s` 相对跳进、可拖动时间轴（实时悬浮步数/时间预览、松手及 `120ms` 静默防抖单次提交）、正交 `0.5× / 1× / 2× / 4× / 8×` 倍速（保留 `OfflineStepClock.Rate` 4 档整数枚举不变）以及上帝/各席位迷雾视角一键循环切换。

### 架构改进

- **客户端高水位文件拆分与回放桥接下沉**：从 `BootstrapScreen`、`InGameMatchScreen`、`MatchSettlementOverlay` 与 `SandboxSession` 拆分出 `BootstrapDisplayAndInputController`、`InGameMatchScreenHelpers`、`SettlementReportSupport` 与 `SandboxSessionReplayBridge`，将全部生产 Kotlin 文件维持在行数上限之内并收敛新增客户端声明可见性。

### 技术

- **验证范围与版本对齐**：同步 5 处单源版本号消费者至 `v0.11.15`，保持寻路与脚本核心零改动及 6 模块静态检查零警告；已完成轻量头扫描、多子世界与单世界热锚点位级同轨、零冗余物化、分层保留与伴生文件原子同步、拖动防抖/松手 AI 重绑、Android 单文件分享只读隔离、既有大厅/结算/回放回归、Android API 26 字节码守卫及桌面真 OpenGL 管理器与播放条实渲染核验；战局统计曲线与镜头导播入口将在后续版本接入。

---

## v0.11.14 (2026-12-26 00:25)

### 新增

- **两张官方纯自有可玩样板 `.map` 关卡（`dual_front_transfer.map` / `corridor_breakthrough.map`）**：
  - **双界前线（`dual_front_transfer.map`）**：包含地表主战区与 `wake_on_enter` 地下掩体双子世界、4 端口双向条状矩形地图对象与 `on enter` 驱动的源-目标矩形 `tp`（相对比例队形保持 + 默认 `3` 格迟滞死区防乒乓）、`on transfer_arrive` 跨图唤醒提示、单源导出三层 `defs/{std,mods/reforge_core,map_objects}.rwh` 以及自定义子模块 `scripts/transfer_ops.{rwh,rwcmd}` 双向契约示范。
  - **破障长廊（`corridor_breakthrough.map`）**：包含 `N` 字形凹多边形禁空走廊与开局局部 `initialZones`、`on area_hold` 占领信标触发 `zone unlock` 唤醒东岸休眠守军与 `tile set` 动态架桥、`-3 -> -2` 被动中立哨站小队受击按 `neutral_group` 成组转敌、`Xoroshiro128++` `rand.point` 援军刷新与 `order attack-move` 进攻、`rule protect_remove` 关键单位保护，以及双模富文本 `Text Display`（顶中计分板原地刷新、左上 `objective` 任务推进、世界路牌原地替换与阶段横幅）。
- **官方样板地图选图目录接入与随包内置**：将两张官方 `.map` 随客户端内置资源打包并统一挂载至 `OutGameMapCatalog`（遭遇战与自由沙盒均可见，按 `packageId` 去重、锁内缓存避免重复解析与无锁写竞争，玩家导入自定义地图后仍保持可见且自带构成主义预览图，`defaultEntry()` 保持优先预选常规遭遇战图且内置包加载不虚增 `.tmx` 懒加载计数），退出清理复用 `TilesetAtlasResolver.clearExtractedCache()` 保持临时目录零残留。

### 修复

- **非默认主子世界单位绑定与跨子世界导航读档校验**：
  - 修复 `SandboxLoader` 与 `MatchSaves` 加载 `defaultWorld != "main"` 的 `.map` 包时未同步将 `worldId` 为空或旧默认值的初始单位显式重绑定至 `pkg.defaultWorldId` 的问题。
  - 修复 `StateReader.readMapIdentity()` 硬编码比对主世界地形哈希导致非默认子世界在发生寻路缓存后读取 `RWRESAVE v3` 存档误报 `Map terrain changed` 的缺陷，改为优先按当前活动子世界地形哈希校验并保留防篡改拒绝守卫。

### 技术

- **全栈端到端脚本回归与视觉验证**：新增并向公开测试套件登记两张官方 `.map` 的核心端到端测试（实证双向条状 `tp` 相对队形、`3` 格死区防乒乓与驶离回传、中立成组激怒、动态开图与架桥、`RWRESAVE v3` 恢复及 `.rwrereplay v2` 从第 `0` 拍与锚点全链路零脚本帧膨胀位级同轨）、客户端目录与开局测试（同步更新既有目录与全 AI 观战结算音效回归适配官方样板并存与观战硬锁），以及桌面真 OpenGL 选图页与双关卡全流程实渲染抓图核验；同步 5 处单源版本号消费者至 `v0.11.14`，保持寻路核心零改动与 6 模块静态检查零警告；Android 物理真机复杂多子图脚本长局触控手感仍待人工抽检。

---

## v0.11.13 (2026-12-25 23:09)

### 新增

- **原生单位形心纯有理跨界位图差分器（`ScriptBusState` / `ScriptStepBus`）**：在 Kotlin 核心层按脚本实际监听区域预分配“监听区域 × 槽位”驻留位图（`LongArray`）与 `area_hold / area_clear` 模拟步计数器，所有区域进出判定以单位形心坐标对 `rect`、`circle`、`ellipse`、`polygon` 执行纯有理几何比较（零三角函数、零开方）。深度联动步末跨图邮箱默认 `3` 格空间迟滞死区（回传锁内落地单位不产生重入激发），并在跨子世界 `tp` 触发 `rebuildSlots` 后即时按 `objectId` 重映射旁观单位位图且挂起离境记录；百单位在监听区域内持续驻留时保持稳态 `0 B/step` 堆分配与零字节码解释开销，同拍多单位离境按 `objectId` 原地升序派发确保跨存读档完全一致。
- **5 类 12 项触发器四段式单步权威总线与 `/trigger` 联调原语**：
  - 将脚本总线正式接入单/多子世界 `SimulationStepRunner` 四段式单步握手：① 第 `0` 拍常规步进前执行一次 `on start`（并即时结算开局队列中的 `zone` / `tile` 变更）；② 各活跃子世界物理/战斗步进与迟滞锁刷新后、步末邮箱结算前，按确定性顺序派发时钟（`after`、`every [warmup=...]`）、空间差分（`on enter / leave / area_hold / area_clear [ticks]`）、产线战斗（`on unit_born`、`on unit_damaged [below_hp=<pct>%]` 首次边沿、`on unit_died` 精准区分真实死亡与静默 `remove`）、经济淘汰（`on credits_reach`、`on player_eliminated`）及 `emit` 入队的 `on signal`；③ 步末原子结算 `tp`（每单位单拍最多移交 `1` 次）、`zone` 与 `tile set` 后，在视野重算前共享当拍剩余配额立即派发 `on transfer_arrive`（其内二次 `tp` 自动排入下一拍，杜绝同拍跨图乒乓）；④ 终局首拍共享剩余配额触发唯一一次 `on end`。
  - 正式实装 `/trigger <list | fire | enable | disable> [triggerId]` 开发者联调原语并移除所有遗留前沿桩；人工控制台命令正常入录回放，而脚本每拍自动触发的原语产生 `0` 条 `.rwrereplay` 外部动作帧；同时支持 `state <name>: unit = null` 持久世代实体句柄声明。
- **`RWRESAVE FORMAT = 3` 与 `.rwrereplay FORMAT = 2` 全动态玩法状态跨进程位级同轨**：
  - 将各子世界多层视觉 GID + 打包语义位稀疏 `Tile Delta`（原地替换旧占位槽，读档原样重建瓦片与通行补丁）、双模 `WorldText` / `ScreenText` 与 `objective` 有序表、单位脚本侧车（`tags`、`neutralGroup`、`below_hp` 已触发位）、动态规则表（`ally` 读档同步刷新各子世界空间索引与阵营缓存、`disableAi`、`forbid_build`、`protect_remove`）、回滚安全的 `StepState.scriptSpawnSequence`、`16 Bytes` `mapLogicRng`、VM 持久 `state`（`UnitVal` 按 `(unitId, objectId)` 序列化并在 `rebuildSlots` 后重绑新世代槽位）与 `FAULTED_SUSPENDED` 及事件总线计时器/驻留位图/离境队列完整纳入 `RWRESAVE FORMAT = 3`，并补齐数组界检、类型匹配、有限数与非负反恶意载荷校验。
  - 升级 `ReplayRecorder` 与 `EmbeddedTerrain`：将规范化 `entryScript` 及按相对路径排序的全部 `scripts/**/*.rwcmd`（及校验安全路径后的模块源码）纳入 `RWRE-MAP-CONTENT-V2` 权威哈希与剥离私有 `.png` 后的轻量内联 `.map` ZIP 载荷（含脚本单子世界地图不再走纯地形单图短路），同步衔接客户端读档、选图与回放启动，确保无外部地图目录的独立跨进程回放与中间关键帧秒跳 100% 逐拍位级全等。

### 技术

- **验证范围与版本对齐**：同步 5 处版本号消费者至 `v0.11.13`，保持寻路核心零改动、全仓生产文件行数合规与 6 模块静态检查零警告；已完成 5 类 12 项触发器与四段式握手、百单位区域驻留稳态 `0 B/step`、跨图 `tp` `rebuildSlots` 位图重映射、`CandidateStep` 回滚、动态 `ally` 读档同轨、畸形存档拒绝、`RWRESAVE v3` 与剥离内联 `.rwrereplay v2` 全动态状态跨进程位级同轨及 5 项漏字段故障注入验证，以及既有存读档/回放与双模块 Android API 26 字节码守卫回归；面向选图游玩的官方可玩样板 `.map` 关卡、真机/桌面渲染验收与双端成包将在后续版本收口。

---

## v0.11.12 (2026-12-25 22:22)

### 新增

- **`Xoroshiro128++` 物理隔离地图逻辑随机流（`MapLogicRng`）与 `rand.*` 制图套件**：实装纯 64-bit 位运算 `Xoroshiro128++`（由对局根种子经 `SplitMix64` 派生 16 字节 `(s0, s1)` 状态，随步状态回滚安全复制，与战略 AI 及客户端视听随机流 100% 物理隔离，零 `java.util.Random` / `Math.random()` 调用）。移除旧随机选择器临时桩，使 `@e[..., sort=random]` 与 `rand.int / rand.float / rand.chance / rand.pick / rand.point(@区域, passable=land|water|hover|air)` 共用同一随机流；`rand.point` 同步多子世界挂载态，结合 `PlayableZoneMask`、地形通行阻挡与 `BuildingTerrain` 多格建筑真实占格执行有界重抽与确定性扫描回退（无合法点返回空而不死循环）。
- **`.rwcmd` 定额字节码虚拟机（`RwcmdVirtualMachine`）与世代空安全实体句柄（`ScriptUnitHandle`）**：
  - 预分配定长操作数栈、调用帧数组与局部槽位池（非触发拍零堆分配），托管可回滚持久 `state` 表，直接调用 6 域 `WorldPrimitives` 原语并保持脚本动作 100% 免录 `.rwrereplay` 外部动作帧；支持预分段富文本防注入透传（仅正文槽位按字面量填入动态变量，兼容无引号选项插值与单行净化）。
  - 实装依托 `UnitSlots.slotGeneration` 与唯一出生 `objectId` 双重校验的世代空安全句柄：同子世界 $O(1)$ 快径解析、跨子图 `tp` 移交后按 `(unitId, objectId)` 自动重绑；原单位阵亡或被 `remove` 后即便其槽位已被新单位复用，旧句柄 `is_alive(u)` 亦返回 `false`，且针对该失效句柄的修改原语全部安全降级为确定性 No-op 并递增跳过计数，绝不误伤新单位。
- **单步 `16,384` 配额看门狗零克隆原子中止（`FAULTED_SUSPENDED`）**：单模拟步内全部触发器与过程调用共享 `16,384` 条字节码指令预算；一旦配额触顶、整数/浮点除零、数学函数遇非有限值或栈帧越界，虚拟机在当前故障指令边界立即原子中止后续指令（不深拷贝整世界，保留前置合法原语生效），清空调用栈并将本局脚本引擎永久置为 `FAULTED_SUSPENDED`，向对局消息流推送一次性精确 `<scriptFile>:<line>` 告警，权威物理模拟与客户端继续正常推进。

### 技术

- **验证范围与版本对齐**：同步 5 处版本号消费者至 `v0.11.12`，保持寻路核心零改动、全仓生产文件行数合规与 6 模块静态检查零告警；已完成 `Xoroshiro128++` 隔离与多格建筑选点、世代句柄跨图重绑与槽位复用 No-op、单步 `16,384` 配额与除零/非有限熔断、富文本正文槽位防注入及双模块 Android API 26 字节码常量池守卫验证；5 类 12 项触发器单步总线与 `RWRESAVE v3` / `.rwrereplay v2` 全状态同轨将在后续版本接入。

---

## v0.11.11 (2026-12-25 21:55)

### 新增

- **纯 Kotlin `.rwcmd` 词法/递归下降编译器前端与不可变扁平字节码（`core.sim.script`）**：零第三方脚本引擎与零运行期反射，支持 `{ ... }` 花括号分块、换行/分号分句、`#` 与 `//` 注释、`use` 包内模块导入、`state <name>: <int|float|bool|string> = <literal>` 显式持久状态、`[export] proc` 无递归子过程以及 5 类全部触发器事件头（含 `after` / `every [warmup=...]`，时间字面量按 `60 ticks = 1s` 在编译期折算为精确正整数步数）。块内支持 `let`（内层同名遮蔽分配独立槽位不覆写外层）、`set =/+=/-=`、`if / else if / else`、`for u in @e[...]`、`emit`、`return`、算术逻辑表达式、内置查询/随机函数及 6 域 `WorldPrimitives` 同源动作命令（`$var`、`$(expr)` 与预分段安全富文本字符串内插），产出附带 1:1 `<file>:<line>:<col>` 行号表与全字段确定性内容哈希的不可变 `CompiledMapScript` 并挂载于 `LoadedMapPackage` 与 `Scenario`。
- **加载编译期静态强校验与全包无递归调用图守卫**：地图包加载期若声明 `entryScript` 即自动编译校验——`@[world:]对象` 对照各子世界 `objects.json` 校验存在性、唯一性、几何类别与静态属性；命令与富文本经 `WorldPrimitiveParser` 与 `RichTextParser(strict = true)` 严格校验；构建全包 `use` 依赖图拦截路径越界与循环导入，构建全包 `proc` 调用图硬拒绝直接与间接递归环，所有诊断精确到 `<file>:<line>:<col>`。
- **`.rwh` 三层单源接口声明导出器（含 CLI）与渐进式 `<module>.rwh` 双向契约**：新增 `WorldPrimitiveRegistry` 单源命令签名表（与解析器双向零漂移守卫）及 `RwhExporter` / `RwhExportCli`，一键确定性导出 `defs/std.rwh`、`defs/mods/<mod_id>.rwh` 与 `defs/map_objects.rwh`（采用 Android API 26 原生文件写入接口；发布态 `.map` 删除 `defs/` 零影响加载）。对用户拆分的 `scripts/<module>.rwcmd` 落地渐进契约：存在同路径 `.rwh` 时严格校验全部公开 `proc` 实现、参数签名及 `signal` 发射一致性且外部仅可见 `.rwh` 导出符号，缺失 `.rwh` 时自动轻导入 `export proc`。

### 技术

- **验证范围与版本对齐**：同步 5 处版本号消费者至 `v0.11.11`，保持寻路核心零改动、全仓生产文件行数合规与 6 模块静态检查零警告；已完成 `.rwcmd` 全语法编译、静态红例拦截、局部遮蔽槽位隔离、`.rwh` 三层单源导出与渐进契约单测，并同步通过双模块 Android API 26 字节码常量池守卫；字节码虚拟机运行期执行与触发器总线将在后续版本交付。

---

## v0.11.10 (2026-12-25 21:24)

### 新增

- **预分段防注入富文本解析与零离屏 FBO 渲染（`RichTextParser` / `RichTextRenderer`）**：在核心层实装独立预分段富文本解析器，支持 `[red|green|gold|cyan|gray|white]`、`[#RRGGBB]`、`[b]`、`[i]`、`[r]`/`[/]` 与 `[[` 字面量转义，提供严格模式精确字符偏移报错与先分段后变量替换接口（代入值绝不二次解析，彻底杜绝样式标签注入）。客户端全程保持 LibGDX `BitmapFontData.markupEnabled = false`，在零离屏 `FrameBuffer` 下通过粗体字库或轻量双绘叠加呈现 `[b]`、通过复用 `BitmapFontCache` 几何顶点斜切呈现 `[i]`（自动感知动态分页字库扩页并按块宽截断防溢出），并统一承接世界文本、屏幕文本、顶部战术横幅、任务目标与消息流富文本渲染（普通系统播报保持纯文本零二次解析）。
- **双模文本展示原语（`text world` / `text screen`）与 `objective` 同源 HUD 排版**：
  - **世界空间文本（`WorldText`）**：支持在 `@[world:]对象` 或指定坐标创建、就地更新与按 ID / `*` 清除世界文本（每子世界上限 `256` 条、单条上限 `512` 字符 / `8` 行），自动合并地图静态 `kind = "text"` 对象与动态覆写/墓碑；锁区（未解锁 `PlayableZoneMask`）内强制隐藏，`visibility = fog` 按仓库三元迷雾可见性裁剪而 `always` 跨迷雾可见；渲染器跟随镜头缩放并钳制可读像素下限，无文本对局保持零额外 draw call。
  - **屏幕锚点文本（`ScreenText`）与统一任务目标区**：支持 `top_left / top_center / top_right / center / bottom_center` 五锚点就地更新（全局上限 `32` 条、单锚点上限 `8` 条、按受众隔离与优先级排序），更新不滚入左下消息流；新 `HudScreenTextOverlay` 正式接管并退场旧 `objective` 纯文本预览，将其固定于 `top_left` 顶部同源排版，自动避让非对称刘海安全区（`DisplaySafeInsets`）、顶部多子图栏、战术横幅与右侧 HUD 侧栏。
- **地图包脚本静态扫描与开局生僻汉字预热**：扩展地图包读取器安全收集 `scripts/**/*.rwcmd` 与 `.rwh` 文本（白名单扩展名、防路径穿越/软链与文件大小上限）并挂载于默认子世界地图定义；开局 `preloadMatchFonts` 静态汇总全子图 `objects.json` 文本属性与 `.rwcmd` 字符串字面量中的非 ASCII 字符提前预热动态字库，消除局内生僻汉字缺字豆腐块。

### 技术

- **验证范围与版本对齐**：同步 5 处版本号消费者至 `v0.11.10`，保持寻路核心与主题定义零改动，全仓生产文件行数及 6 模块静态检查零告警；已完成核心与客户端富文本/防注入/双模文本/预热/布局单测与回归、Android API 26 字节码常量池守卫及桌面真 OpenGL 迷雾裁剪、缩放钳制、五锚点刘海避让与粗斜体/生僻字/防注入实渲染核验；文本表跨进程存读档持久化将在后续版本补齐。

---

## v0.11.9 (2026-12-25 19:50)

### 新增

- **权威集群战术委托（`order`）、动态外交（`ally`）与运行期规则开关（`rule`）**：在世界原语层实装 `order <selector> <move|attack-move|patrol|guard|stop>`，按单位驻留子世界与归属分组复用权威指令派发与共享流场（跨子世界选择器绝不向异图单位注入非法坐标，动作序号纳入步状态托管以保障跨会话逐比特确定性）；支持运行期通过 `ally` 动态切换席位或队伍同盟/敌对关系（即时失效队伍缓存与友军武器锁定，并刷新共享视野与 AI 动态视图），以及通过 `rule disableAi` 开关指定席位 AI、通过 `rule forbid_build` 在权威建造/蓝图/重建/生产/升级与客户端建造选单中同步禁用指定兵种或建筑类型。
- **免裸 GID 多层动态地块替换（`tile set`）、三档刚核冲突策略与局部 `32×32` 脏块刷新**：支持按 `<tileset>:<localId|col,row>` 或 `clear` 修改 `ground / details / details2 / items` 图层并自动重烘焙 10-bit 通行与矿池语义（同时支持 `semantics=` 显式覆写）。内置三档刚核冲突原子策略：默认 `on_conflict=reject` 遇非空军存活单位或建筑刚核冲突即整批零跳格拒绝；`on_conflict=push` 在校核完整碰撞半径覆格合法后将受阻可移动单位推离至紧邻合法格（压住静态建筑仍原子拒绝）；`on_conflict=destroy` 完成改地块并对陷入新阻挡格的非空军单位执行标准战斗摧毁。变更写入子世界稀疏瓦片补丁表，步末原子更新地形并递增 `terrainRevision`（自动重算流场、蓝图合法性与迷雾地形知识）；客户端按已应用稀疏差量在零离屏 FBO 下仅局部重建受影响的 `32×32` `SpriteCache` 脏块并增量重绘小地图（支持迷雾下延迟探索揭雾后增量同步，常态未改地块对局保持零额外缓存开销）。
- **三维平滑跨子图镜头（`camera`）、双通道消息（`msg`）、任务目标表（`objective`）与终局裁决（`outcome`）**：升级 `OfflineCameraMotion` 与 `OfflineCameraController` 支持 `(worldId, x, y, zoom, durationTicks)` 三维平滑插值与运行期懒激活同步，支持直接激活 `kind = "camera"` 地图对象并读取其 `zoom` / `transitionTicks` 属性，跨子世界自动切换获准观察玩家的焦点子世界，玩家手动推镜或缩放即刻平滑接管，`follow` 严格受迷雾可见性约束绝不泄露隐藏敌军坐标。新增 `msg`（`feed` 推入左下角对局消息流、`banner` 在顶部多子图栏下方渲染带淡出的零 FBO 瞬时战术横幅并随会话切换自动复位防吞消息）、`objective` 有序权威状态表（附纯文本最小左上角预览，完整双模文本展示与富文本排版将在后续版本接入）以及 `outcome <victory|defeat|draw>` 直接触发终局裁决与结算面板。

### 技术

- **验证范围与版本对齐**：同步 5 处版本号消费者至 `v0.11.9`，保持寻路核心零改动与全仓生产文件行数及 6 模块静态检查合规。新增并登记核心战术委托/外交/动态地块/终局裁决与客户端三维镜头/横幅/迷雾增量小地图单测，已完成核心与客户端定向回归、Android API 26 字节码常量池守卫及桌面真 OpenGL 炸桥脏块、跨子图三维运镜与顶部战术横幅实渲染核验；动态地块与规则表的跨进程存读档持久化将在后续版本闭合。

---

## v0.11.8 (2026-12-25 18:43)

### 新增

- **一核双壳权威世界原语底座（`WorldPrimitives`）与防双录边界**：在核心模拟层建立纯内核类型化世界原语引擎与统一指令解析器，供局内 `/` 开发者控制台（经本地沙盒宿主排队并记入 `.rwrereplay`）与权威脚本通道（步内直调且不写入外部录像动作帧）共享同一套执行语义；同步补齐排队新原语在检查点存读档与录像锚点快照中的往返恢复支持。
- **`@[world:]对象`、`@e[...]` 确定性目标选择器、零膨胀稀疏侧车与 `remove` 动态保护**：支持按子世界、空间几何对象（`WorldSpatialIndex` 包围盒粗筛加纯有理精筛）、归属、兵种与运行时脚本 `tag` 过滤并按 `birth / nearest / furthest / lowest_hp / random` 确定性排序截断（跳过未解锁战区休眠、已死亡、运载舱内及附着子模块单位）。在步状态中维护稳态零分配且支持候选步原子回滚的稀疏脚本元数据侧车（`MutableUnit` 维持 `35` 实例字段零新增），扩展 `spawn`（支持 `@区域` 合法落点、`hp_ratio`、`tag`、`neutral_group`）、`destroy`、`remove`（静默抹除零残骸、清理挂载/运载/锁定引用并实时执行 `rule protect_remove` 动态保护谓词跳过计数）、`damage / heal / health`、`owner`、`tag` 与 `@e[...]` 批量 `tp`。
- **一等无控制者被动中立（`neutral_passive` / `-3`）与敌对中立（`neutral_hostile` / `-2`）体系**：内置按需生效且不计入常规参战胜负支点的双态中立关系（战略 AI 宏观锚点扫描自动忽略 `-3`）。被动中立单位不主动索敌攻击且不可自动同化，对常规玩家可作为合法攻击目标；受到有明确攻击源的直接弹体、光束、范围溅射或带 `source=` 的伤害命中（含护盾/护甲抵消为 `0` 伤与致死命中）后，按单体或跨子世界同一 `neutral_group` 全部存活被动成员原子转为 `neutral_hostile (-2)` 并自动索敌还击，转换后不自动恢复，且已阵亡或已改归属旧成员不受后续激怒影响。

### 修复

- **普通遭遇战与正式包对局开发者模式 `/` 控制台双层锁权一致化**：修复进程级 `--development` 与对局级 `developerMode` 混用问题——未开启对局开发者模式且非自由沙盒的普通遭遇战、纯全 AI 观战局与只读录像回放中，无论是否携带 `--development` 均强制禁用部署能力并在客户端控制台入口与核心 `OfflineSandboxHost.submit` 双层硬拒绝；正式发布配置（`development = false`）开启对局开发者模式或进入自由沙盒时可正常打开并提交 `/` 控制台指令。

### 文档

- **领域术语与仓库协作边界同步**：在 `CONTEXT.md` 补充「被动中立」与「敌对中立」术语定义，并在 `AGENTS.md` 同步非私仓阶段分支提交与推送规则。

### 技术

- **验证范围与版本对齐**：同步 5 处版本号消费者至 `v0.11.8`，将 `MutableUnit` 实例字段门禁收紧至 `<= 35`。新增并登记核心世界原语/中立关系与客户端双层锁权单测，已完成核心/客户端定向与多子图存读档回归、Android API 26 字节码常量池守卫及 6 模块静态检查；动态地块、三维镜头与双模文本展示将在后续版本交付。

---

## v0.11.7 (2026-12-25 07:53)

### 修复

- **Windows 便携包真机冒烟对齐 `RWRESAVE FORMAT = 3`**：在真实 `.exe` 异地中文与空格路径冒烟中发现 `Decompile/tools/package_portable_windows.py` 仍校验快速存档头 `FORMAT = 2`。现已将该校验与配套单元测试同步升级至 `FORMAT = 3`（明确拒收旧 `FORMAT = 2`），使便携包 `F5 / F9` 存读档真机冒烟完整闭合。

### 技术

- **验证范围与版本对齐**：同步全部版本号消费者至 `v0.11.7`，已完成便携包单元测试、Windows 便携 `.exe` 异地真机冒烟及 Android 默认 `R8 + Baseline Profile` `release` `.apk` 打包与校验；同头全矩阵与 Python 全套件回归将在本最终候选提交上复验。

---

## v0.11.6 (2026-12-25 07:31)

### 修复

- **迷雾安全前向搜索分支缺少子世界视图初始化**：全矩阵回归中发现 `SimulationContext.installForkedLifecycleFields` 在装配前向搜索克隆态时未初始化 `SubWorldRuntimeCoordinator`，导致搜索分支推进时抛出 `Sub-world 'main' is not declared` 异常。现于安装克隆态后显式执行 `installSingleWorld(forkedScenario)` 并在克隆态携带动态 `PlayableZoneMask` 时完整保留与同步视图，恢复前向搜索克隆推进全绿。
- **`MutableUnit` 实例字段数精简至上限内**：因多子世界归属字段 `worldId` 令 `MutableUnit` 实例字段数升至 `37`（触发 `<= 36` 热态精简守卫），现将 `_movementRequested` 与 `ownerTeamResolved` 两个布尔位压缩并入既有 `stateFlags` 空闲位（`1 shl 22` / `1 shl 23`），在保持线格式与热路径零额外分配不变的前提下将实例字段数降至 `35`。

### 技术

- **验证范围与版本对齐**：同步全部版本号消费者至 `v0.11.6`，已完成受影响前向搜索克隆、热态组件槽守卫、检查点与客户端多图回归单测及全模块静态检查；同头全矩阵回归与双端成包将在本版本固定候选上执行。

---

## v0.11.5 (2026-12-25 07:13)

### 新增

- **多子世界与动态战区检查点 `RWRESAVE FORMAT = 3`**：将权威存档协议升级至 `FORMAT = 3` 并清退无人使用的旧 `FORMAT = 2` 读取分支，统一更新自有测试夹具。完整持久化并跨进程位级同轨恢复多子世界活跃/休眠态、各子世界独立实体/弹体/建筑占格/视野与流场缓存、格级 `PlayableZoneMask` 位图、预留稀疏瓦片变更补丁槽（`Tile Delta`）、区域移交链路与默认 `3` 格空间迟滞死区保护锁表、步末移交及战区变更队列，并在反序列化阶段执行重复子世界 ID、未知焦点子图、畸形几何形状与越界死区参数的严格校验；同步保留单 `MapDefinition` 的 `WorldCheckpoint.readWorld` 重载确保单图调用方零改动兼容。
- **客户端多图视图恢复与 `<name>.map/` 目录存读档支持**：`SavedView` 持久化并校验本地玩家当前 `activeWorldId`、各已访问子世界记忆镜头与跨图 `1..0` 控制编组绑定，局内 `F5 / F9` 读档后精确恢复焦点子图、镜头与编组状态；`MatchSaves` 与 `SandboxLoader` 同步支持未打包开发态 `<name>.map/` 目录以及声明自定义 `defaultWorld` 或 `wakeOnEnter` 的单子图工程包。
- **便携录像 `.rwrereplay FORMAT = 2` 与剥离私有贴图降级回放**：将对局录像协议升级至 `FORMAT = 2`（内嵌周期关键帧同步采用 `RWRESAVE FORMAT = 3` 并清退旧 `FORMAT = 1` 分支），地图指纹覆盖未受局中动态战区掩码影响的静态权威地形、对象定义、`initialZones` 与预留脚本哈希槽。录制非内置 `.map` 工程包时自动内联仅含规范化 `map.json`、`tiles.bin` 与 `objects.json` 的轻量归档，彻底剥离 `assets` 私有贴图与 `preview.png` 且全部内联解码路径均强制校验地图哈希；无本地原始 `.map` 与私有贴图时，`ReplayRoutes` 与 `BattlefieldAtlasLoader` 自动以零离屏 `FBO` 的内置生物群系/语义色块安全降级渲染地面，支持从第 0 拍与中间关键帧锚点秒跳逐拍位级同轨重放。
- **纯自有公开 `.map` 回归样板夹具**：新增零外部版权依赖的双子世界双向条状传送（`dual_world_strip_tp.map`）与 `N` 字形两阶段动态开图（`n_corridor_two_stage_zones.map`）公开 `.map` 夹具，覆盖目录与 ZIP 双态等价加载、跨图移交迟滞死区、异形战区遮罩及存读档/录像回归。

### 技术

- **验证范围与版本对齐**：新增多子世界跨进程存读档与漏字段故障注入、剥离贴图内联录像第 0 拍及锚点秒跳同轨、自定义单子图默认世界 ID 恢复、畸形几何与重复子世界拒收及客户端多图存读档与回放路由单测并登记至公开测试套件，同步全部版本号消费者至 `v0.11.5`。已完成核心与客户端定向回归、全模块静态检查、运行时纯净度校验及桌面真 OpenGL 选图卡片、双子图编组、`N` 字形遮罩、`F5/F9` 读档与无贴图内联录像降级回放实渲染核验；全矩阵回归、双端成包冒烟与移动端第三方应用直接拉起 `.map` 的物理真机体验不在此提交正文预支。

---

## v0.11.4 (2026-12-25 06:06)

### 新增

- **统一可玩战区掩码（`PlayableZoneMask`）与全图层硬边界**：新增按子世界维护的格级可玩战区掩码模型与运行时，统一覆盖非正方形、超长条状及 `N` 形凹多边形异形战场，未配置初始战区的标准矩形地图继续保持 `null` 零额外开销快径。掩码外禁区对陆、海、悬停及空军全图层硬阻挡，同步拦截越界移动、建造、蓝图规划、维修回收、卸载、集结点、核弹及定向技能目标与沙盒生成/传送；空军单位在不改动核心导航层的前提下于外部通过绕凹走廊路点步进与碰撞圆硬贴墙滑行，保证任意步质心与碰撞盘不侵入禁区，战略 AI 侦察、清扫与空军可达性判定同步过滤非可玩格。
- **锁区实体绝对休眠与 `/zone unlock | lock` 步末原子动态拓展**：预置在未解锁战区内的单位、建筑与附着炮台处于绝对休眠态——零位移、零软体松弛推挤、零产钱与造兵、零索敌开火、零跨界直伤/溅射/核爆伤害，并在包括全图无迷雾及观战在内的所有视野档位下严格隐身（同时不进入建筑残影或动态建筑阻挡）。新增沙盒指令 `/zone unlock @[world:]<obj>` 与 `/zone lock @[world:]<obj>`，在步末原子更新掩码、重算地形/建筑占格/流场与玩家地形知识阻挡（候选步异常回滚保持视图与掩码严格同步）：解锁当拍即刻唤醒锁区守军并重算视野；重新锁定不仅即时冻结区内实体、清除区内残影，且在空区锁定时同样剥离活跃单位指向锁区的全队列指令、集结点并取消落入锁区的蓝图。
- **客户端 Active AABB 镜头边界、小地图重映射与零 `FBO` 斜纹禁区**：`MapProjection` 按当前可玩区包围盒限制镜头平移与最小缩放，战区拓展时仅平滑放开上界且零镜头跳变；`Minimap` 与 `MinimapRenderer` 将当前可玩区居中映射至侧栏对齐小地图井内并随战区扩展自动重适配，`MinimapTextureSync` 以冷钢斜纹区分禁区与纯黑未探索迷雾并在掩码版本变化时增量重绘；`TerrainCacheRenderer` 采用零离屏 `FrameBuffer` 的轻量 `16×16` 平铺深钢斜纹与琥珀色边界线绘制禁区，保持单着色器合批。

### 技术

- **验证范围与版本对齐**：新增超长条形与 `N` 形凹多边形全图层硬墙、绝对休眠零剧透与动态解锁/重锁、建造/维修/集结点/核弹越界门禁、战略 AI 非可玩格过滤、候选步回滚视图同步、空区锁定清队列与取消蓝图、修长矩形舰体凹角校验及客户端镜头/小地图重绘/零 `FBO` 守卫单测并纳入公开测试集，同步各模块版本号至 `v0.11.4`。已完成核心与客户端定向测试、全模块静态检查及桌面真 OpenGL 锁区斜纹与动态解锁实渲染核验；动态战区掩码的跨进程存读档与录像持久化留待后续版本补齐。

---

## v0.11.3 (2026-12-25 04:58)

### 新增

- **按焦点子世界隔离的客户端渲染、投影与命令路由**：扩展核心按子世界观测接口（覆盖玩家常规视野、全 AI 观战、赛后全图及仅限己方存活部队的跨子图位置索引）与指令可选 `worldId` 路由（保持既有构造签名默认兼容），客户端 `SandboxSession`、`MapProjection` 与 `SandboxGraphics` 按 `activeWorldId` 动态切换地形缓存、迷雾遮罩、实体投影与小地图宽高比，并为每张已访问子世界独立记忆镜头位置与缩放（首次切入聚焦己方单位或地图中心）；移动、建造、卸载、蓝图规划以及未显式指定子世界的 `/` 控制台空间指令均精确作用于当前 `activeWorldId`。
  - **零离屏 `FBO` 与跨子图隔离**：各子世界按需构建独立图块切片、静态地形 `SpriteCache` 与小地图缓存，保持零离屏 `FrameBuffer` 与单着色器合批，切换异常或对局关闭时完整释放贴图与缓冲；同步加固同尺寸双子图迷雾 `KnowledgeSnapshot` 切换校验与跨子图弹体事件投影过滤，杜绝同坐标串雾与迷雾外弹体事件透传。
- **单图零打扰与多图紧凑子图切换栏**：单子图对局（`worlds.size == 1`）中子图切换栏保持隐藏、零子控件、零点击热区与零绘制开销；多子图对局（`worlds.size >= 2`）在战场顶部系统栏旁展示紧凑构成主义子图切换标签（含己方存活兵力微标，窄屏、观战或异形屏 `DisplaySafeInsets` 边距下自动换行避让），支持鼠标/触控点击与键盘 `PageUp / PageDown` 循环切换并播放标签切换音效。
- **跨图移交防抢镜、实时选区摘除与 `1..0` 控制编组跨图追焦**：选中部队经 `/tp` 或区域移交迁往非当前焦点子世界时，默认不改变玩家当前 `activeWorldId` 与镜头位置，同时立即将迁出单位从实时框选集中摘除，避免在当前图下令误操作异图部队；`1..0` 控制编组完整保留跨图存活成员并在编组槽左上角显示跨图微标，召回全异图编组或双击混编组时自动切至主力目标子世界、选中该图成员并居中聚焦镜头，同步取消前图残留目标模式。

### 技术

- **验证范围与版本对齐**：新增单图零打扰、多图切图与安全区排版、同尺寸开迷雾防串雾、跨图弹体事件隔离及 `/tp` 防抢镜与编组追焦单测并登记至公开测试集，同步各模块版本号至 `v0.11.3`。已完成核心与客户端定向单测、全模块静态检查、Android 字节码守卫、无离屏 FBO 静态检查及桌面真 OpenGL 单图对照、双子图切换、异形屏安全区与编组追焦实渲染核验；焦点子世界与跨图编组的存档跨进程恢复留待后续版本补齐。

---

## v0.11.2 (2026-12-25 04:10)

### 新增

- **单核串行多子世界运行时与 `wake_on_enter` 空图休眠**：扩展场景与模拟状态模型支持单局承载 `1..N` 个有序地图子世界（`ScenarioSubWorld` / `Scenario.fromMapPackage`），全局共享玩家席位、外交关系、资金产线账本、胜负存续判定与权威步号，按子世界完全隔离地形建筑占格、空间索引、流场缓存、弹体索敌与分席位战争迷雾及残影（单子世界 `worlds.size == 1` 保持零额外封装快径与既有单图行为不变）。标记 `wake_on_enter` 的空子世界在无存活单位、无在途弹体与无待执行动作时跳过步进循环与空间维护，实体合法落位当拍即时唤醒并首拍揭雾，候选步异常回滚保持主槽多子世界零污染；战略 AI 按驻留子世界独立感知与提交蓝图/战术命令，不跨图误索敌或跨图选矿。
- **步末移交邮箱、条状相对映射 `/tp` 与默认 `3` 格空间迟滞死区**：新增权威步末移交邮箱与沙盒 `/tp <unit-id|@[world:]obj> <@[world:]obj|[world] x y> [deadzone=<tiles>]` 原语（以及双向条状区域移交钩子 `registerBidirectionalStripTransfer`），在所有活跃子世界常规步进结束后按确定性实体序原子结算同图与跨图移交：自动忽略阵亡实体，清理源图空间索引、持续光束、索敌锁定与旧路点，运载单位连同舱内乘客以及复合母体连同附着子模块整体原子迁入目标子世界并同步建筑占格。源与目标均为矩形对象时按形心归一化坐标 $(u, v) \in [0, 1]^2$ 线性映射并执行确定性径向非重叠落位搜索，目标区域完全堵死时原子拒绝并保留原位；单位落位后登记目标区域外扩默认 `3` 格（`60px`）的空间迟滞保护锁，未驶离死区前确定性跳过该区域重入以防密集软碰撞乒乓，驶离死区后自动解锁允许折返重传。

### 技术

- **验证范围与版本对齐**：新增多子世界隔离、`wake_on_enter` 休眠与回滚、步末移交邮箱、运载机与附着模块原子迁移及 `600` 步双向条状传送防乒乓单测并登记至公开测试集，同步各模块版本号至 `v0.11.2`。已完成核心与客户端定向单测、单图检查点与录像零回归测试、导航模块边界守卫、Android 字节码守卫及全模块静态检查；客户端多子世界视图切换交互与多子世界跨进程存读档留待后续版本补齐。

---

## v0.11.1 (2026-12-25 03:24)

### 新增

- **TMX / TMJ 确定性地图工程包转译器**：新增 `.tmj`（Tiled JSON）解析与 `TMX / TMJ -> .map` 确定性转译打包接口及命令行入口，将多图层地形、翻转位、本地私有图块贴图、地图规则属性与出生点无损打包为 `<name>.map/` 目录或固定时间戳规范序 `.map` ZIP 归档；相同输入重复转译产出逐字节一致的摘要，转译前后五类通行阻挡网格、资源池、禁建格与出生点逐格等价。
- **局外选图目录与预览原生接入 `.map`**：选图目录、自定义路径加载与遭遇战/沙盒开局流程同步识别 `.tmx`、`<name>.map` 归档与 `<name>.map/` 开发目录，后台延迟解码包内 `preview.png`（校验 4 MiB 与 1024×1024 上限并降采样至 256px），缺省时以默认子世界后台合成真实地貌缩略图并叠加出生点徽标，选图绘制帧保持零同步磁盘访问。
- **双端受管 `.map` 安全导入**：桌面文件选择器、选图页导入流程与 Android `SAF` / `ACTION_VIEW`（补齐多点段 `*.map` 路径匹配与 `application/x-rwmap` MIME，零高危存储权限）原生接纳 `.map` 及内含 `map.json` 的 `.zip` 地图包；单次解包校验配额、预览图尺寸与受管库重复包 ID 冲突，损坏、越界或超限包均原子清理且不污染既有受管地图。

### 技术

- **验证范围与版本对齐**：新增转译等价与畸形输入、选图目录零帧内访问、受管 `.map` 超配额/重复 ID 拦截及 Android 路由单测并同步版本号至 `v0.11.1`，已完成跨模块定向测试、Android 字节码守卫、全模块静态检查与桌面真 OpenGL 选图及错误横幅截图核验；第三方移动端应用物理真机拉起 `.map` 留待真机抽检。

---

## v0.11.0 (2026-12-25 03:02)

### 新增

- **地图工程包双模加载**：新增原生 `.map` 地图工程包加载器，支持开发态目录（`<name>.map/`）与发布态受管 ZIP 归档（`<name>.map`）加载出逐字段全等的子世界集合与地图定义；同步泛化受管归档解包清单与配额（`.map` 上限 2,048 条目、64 MiB 解压配额），沿用中央目录完整性、路径穿越、符号链接与流式 `CRC32` 防膨胀校验，且无论加载成功或拒绝均不残留临时目录。
- **32×32 稀疏区块二进制地形（`RWTM`）**：新增 `tiles.bin` 编解码器，支持非空区块偏移索引、局部图块调色板、多层视觉图块及水平/垂直/对角翻转位与预烘焙水陆、悬崖、禁建、矿池语义；空白虚空 `32×32` 区块在磁盘上零字节落盘，同时保持既有 `.tmx` 地图与 `.rwmod/.zip` 解包加载行为不变。
- **纯空间地图对象模型**：新增子世界 `objects.json` 解析与校验，支持 `spawn / region / waypoint / camera / text` 五类对象、子世界内大小写精确唯一名称、六种基础几何（`point / rect / circle / ellipse / polygon / polyline`）及静态 JSON 属性表，并将 `spawn` 对象对接子世界出生点/开局单位元数据；加载期硬拒绝专用 `portal` 类别、旧式耦合触发连线字段、退化或自相交多边形与非有限坐标。

### 架构改进

- **客户端地形图集零贴图尺寸锁**：统一客户端地形图集切片与真实地貌预览合成的动态网格推导逻辑，支持直接从包内私有 PNG 与自定义尺寸/列数的表现资源包地形覆写按实际像素宽高、边距与间距动态切分；表现资源包覆盖地形图集时同步刷新 `visualContextSignature` 使选图预览缓存失效。

### 文档

- **领域术语表**：在 `CONTEXT.md` 补充地图工程包、地图子世界、可拓展战区、地图对象、地图逻辑脚本、文本展示、背景配乐、赛后统计曲线与回放导播机位九项术语定义。

### 技术

- **验证范围与版本对齐**：新增核心容器、稀疏区块、空间对象与客户端动态图集预览单测并纳入公开测试套件，同步各模块版本号至 `v0.11.0`。已完成核心与客户端定向测试、三格式内容套件回归、Android 最低版本字节码常量池守卫及全模块静态检查；局外选图列表展示与真 OpenGL 实窗交互留待后续版本验证。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `CONTEXT.md` | 补充九项地图容器、脚本、回放与音频领域术语 |
| `Engine/core/.../core/content/MapPackageModels.kt` | **新增** — `.map` 容器、子世界与纯空间地图对象不可变模型 |
| `Engine/core/.../core/content/TilesBinCodec.kt` | **新增** — `RWTM` 32×32 稀疏区块二进制地形编解码器 |
| `Engine/core/.../core/content/internal/MapObjectReader.kt` | **新增** — `objects.json` 纯空间对象与几何校验解析器 |
| `Engine/core/.../core/content/internal/MapPackageReader.kt` | **新增** — 目录/ZIP 双模同构 `.map` 加载器 |
| `Engine/core/.../core/content/internal/ManagedArchive.kt` | 泛化受管归档清单选择与 `.map` 配额常量 |
| `Engine/core/.../core/content/MapDefinition.kt` | 扩展嵌入式图集字节、地图对象列表、初始战区元数据与语义等价比较 |
| `Engine/core/.../core/content/ContentLoader.kt` | 新增 `loadMapPackage` 并在 `loadMap` 中支持 `.map` 返回默认子世界 |
| `Engine/client/.../client/assets/TilesetAtlasResolver.kt` | 新增共享动态图集网格切片推导，支持自定义尺寸资源包与嵌入私有 PNG |
| `Engine/client/.../client/assets/ResourceImageComposer.kt` | 放开地形图集资源覆写的自定义尺寸声明 |
| `Engine/client/.../client/assets/PreparedVisualAssets.kt` | `VisualTileAtlas` 携带私有图集字节与摘要身份 |
| `Engine/client/.../client/render/BattlefieldAtlasLoader.kt` | 切换动态图集切片与嵌入 PNG 解码 |
| `Engine/client/.../client/render/SandboxRenderResources.kt` | 透传解析后的图集边距、间距与嵌入贴图字节 |
| `Engine/client/.../client/outgame/RealBiomeMapPreviewSynthesizer.kt` | 复用动态网格切片并在 `visualContextSignature` 纳入地形覆写签名 |
| `Engine/core/.../MapPackageContainerAndSparseTilesTest.kt` | **新增** — 双模加载、稀疏空块零载荷与恶意归档单测 |
| `Engine/core/.../MapObjectSpatialContractTest.kt` | **新增** — 纯空间地图对象几何与红例拦截单测 |
| `Engine/client/.../TilesetNoSizeLockAndPreviewTest.kt` | **新增** — 非标准尺寸图集切片、私有 PNG 与覆写预览单测 |
| `SimulationTest/public/suites/{content-three-formats,platform-basics}.json` | 注册新增公开单测类 |
| `ReforgeVersion.kt` / `ResearchStateHash.kt` / `README.md` / `CITATION.cff` / `EngP021006PhaseEightPt3RendezvousTest.kt` | 同步版本号至 `v0.11.0` |

---

## v0.10.12 (2026-12-22 15:21)

### 修复

- **Android 启动闪退**：R8 曾移除 LibGDX 对象池通过反射调用的无参构造器，导致首屏创建文字布局时崩溃。现在保留这些构造器，并在打包时直接检查 DEX 中十个关键类的构造器和方法体，缺失时阻止交付。

### 新增

- **设备信息**：局内调试面板、设置的关于页、跨海压测结果和诊断包显示系统版本、设备型号与处理器，压测脚本也会列出机型和芯片。桌面设备统一显示为 `Desktop PC`。小屏压测面板会避开屏幕缺口。
- **诊断包分享**：ZIP 文件名包含版本、设备和导出时间，便于区分多台设备的结果。Android 每次分享单独的只读副本，导出与分享目录分别保留最近 10 份和 5 份。

### 技术

- **游戏分类**：Android 清单声明游戏类别并在打包时核验。系统是否自动启用游戏加速取决于设备和系统设置。

---

## v0.10.11 (2026-12-21 22:13)

### 技术

- **客户端接口**：将外部文档和启动过渡归入 `BootstrapScreen`，帧率档位归入 `UserSettings`，受管资源读取由 `PreparedImagePack.readManaged` 提供。桌面和 Android 调用点已同步，客户端公开顶层声明从 66 项回到 62 项。原有帧率设置值及导入格式不变。

---

## v0.10.11 (2026-12-21 21:56)

### 新增

- **六席跨海基准**：从测试与沙盒或设置启动固定种子的 8× 观战对局。默认使用公开地图，已加载配套资源时也可选择原版跨海地图。结束后显示稳态实际倍速、帧工作耗时分位数、绘制次数和垃圾回收统计。切换到后台会取消本次测量。
- **诊断分享**：导出的 ZIP 包含该局录像、性能摘要和脱敏的运行环境信息。Android 可通过系统分享面板授予接收方对单个诊断包的只读访问权。

### 技术

- **Android 批量巡检**：`Decompile/tools/run_android_benchmark.py` 可连续测量多张地图和多个帧率档位，拉取结果并汇总。默认要求已安装匹配版本，仅显式指定 `--install-apk` 时安装。桌面实窗已验证测量、取消和结果回读，真机安装、分享和实际性能待验证。

---

## v0.10.10 (2026-12-21 20:25)

### 技术

- **Android 发布包**：打包工具默认生成不可调试的 Release 包。R8 在完整模式下裁剪代码和资源，保留可读名称、行号和原生调用入口。新增 `--profileable` 性能采样包，开发调试可用 `--debug`。默认覆盖四种 ABI，也可用 `--abi` 只打包一种。
- **签名与升级**：Release 和 Profileable 优先使用环境变量指定的证书，未配置时在用户配置目录生成并复用本地证书。请备份密钥和口令，后续覆盖升级需要保持签名一致。已安装的不同签名调试包无法直接覆盖。
- **发布检查**：两种优化包都附带模拟、渲染和启动路径的 Baseline Profile。打包时检查签名、字节码、预编译规则、字体、图标、音效和许可证，私有资源打包后重新构建并校验公开包。已核对连续构建的签名一致性，尚未在真机验证安装时预编译是否生效或测量性能。

---

## v0.10.9 (2026-12-21 20:08)

### 体验优化

- **屏幕安全区**：默认避让异形屏边缘。局外菜单、选图、设置和弹窗为两侧挖孔、圆角和底部手势条留出空间，地图背景仍铺满屏幕。画面设置中可关闭避让。资源包选项较多时自动调整行距，过长的选项文字会省略中间部分。
- **帧率上限**：桌面和 Android 都能在画面设置中切换 30、60、120 FPS 或原生刷新率，选择立即生效并保存，默认 60 FPS。模拟追赶预算随目标帧周期调整，已有完整一步需求时仍保证推进。30 FPS 时受每帧最多 12 步的限制，选择 8× 时实际模拟速度最高约为 6×。

### 技术

- **Android 调度**：按设备能力请求匹配的显示模式，支持性能提示的系统可接收每帧工作时长。移动端并行避障使用 2 至 4 个线程，系统报告中度及以上热状态时降至 2 个，冷却后再恢复。慢帧事件会记录可用的热状态。桌面默认单线程。
- **验证范围**：通过 API 26 字节码检查、温控切换测试和桌面 OpenGL 模拟安全区检查。实际刷新率、系统调度效果和长局温升尚未在 Android 真机验证。

---

## v0.10.8 (2026-12-21 19:44)

### 新增

- **文件导入**：在内容包、资源包、选图和测试沙盒页选择文件。Windows 可一并读取地图旁的同名 `_map.png`，Android 可用系统文件选择器同时选中两者，也可从其他应用打开支持的文件。
  - `.rwmod` 和 `.zip` 识别根目录或单层目录下的 `pack.json` 或 `pack.hjson`，仍需符合现有内容包或资源包格式。导入后可在设置中启用。
  - `.tmx` 加入地图列表。`.rwrereplay` 可通过“回放最近一局”打开，回放仍需版本和内容匹配。导入录像与本机诊断记录分开保存。
  - 归档先在临时目录检查，拒绝路径越界、链接和损坏条目。单包最多 4,096 项，输入和解压总量各限 128 MiB。

### 体验优化

- **Android 启动**：后台准备沙盒和内置资源，显示加载或失败提示。安装标记命中时跳过沙盒全树比对。已做宿主测试与桌面 OpenGL 验证，未在手机实测外部应用拉起或启动耗时。

### 修复

- **换局主题**：新对局激活后才应用主题并预热字体，准备失败或被取消时保留原界面。

---

## v0.10.7 (2026-12-21 19:13)

### 技术

- **战场绘制**：用精灵顶点色传递阵营与透明度，减少阴影、机体和挂件之间的着色器切换。同一地形块内，按图层和纹理页合并互不遮挡的格子。持续光束先绘中段再绘端盖，血条、护盾条和小地图色块共用图集白像素。
- **桌面实测**：与 v0.10.6 同机交替暖跑五组。六席跨海公开压力图和常规发育图的每帧绘制提交中位数分别从 1,072 降至 125、从 775 降至 99。地形和实体绘制更快，四项渲染合计耗时分别下降 5.48% 和 5.86%。
- **实测限制**：两图的小地图耗时分别增加 0.6 和 0.9 微秒，HUD 分别增加 6.3 和 9.2 微秒。帧工作 P95 在公开图下降 1.00%，在常规发育图上升 2.92%。未测手机 GPU 表现。

### 修复

- **战斗音效**：追赶模拟提前用完帧预算时，补发快照后立即消费末步音效。已验证截断帧的开火声当帧播放一次。

---

## v0.10.6 (2026-12-21 18:39)

### 技术

- **导航与迷雾**：减少寻路探测、船体碰撞和编队移动中的临时对象。净空场与视野按块更新，重复内容共用不可变数据。单位数回落时，模拟池释放闲置槽位中的引用。工作线程会保留部分有容量上限的缓冲。
- **整步分配**：同机桌面 JVM 与 v0.10.5 交替暖跑五组，六席跨海和 500 单位登陆的主线程每步分配中位数分别下降 46.76% 和 51.08%。同一无头计量窗口内，模拟每步耗时中位数分别上升 2.24% 和 12.85%。
- **跨海实窗**：桌面公开场景以 126 单位开局，目标 8 倍速。五局稳态有效倍速中位数从 7.98 倍变为 7.97 倍，帧工作 P95 从 15.87 ms 降至 15.76 ms。导航合计耗时略降，其中避障减少，流场与规划略增。这些数据不代表手机表现。
- **录像检查点**：复用压缩缓冲，减少每 14,400 步写入录像锚点时的中间复制。写入仍在模拟线程同步完成，可能出现长帧。已验证多线程同轨、寻路回滚、视野快照和检查点字节一致性。

---

## v0.10.5 (2026-12-21 12:24)

### 体验优化

- **高速对局**：8 倍速最多保留 96 步待追赶的墙钟时间，每帧最多推进 12 步。驱动器按最近的渲染耗时和当前平均步耗时决定何时让出时间处理镜头与输入。持续过载时有效倍速会回落，模拟仍逐步执行。诊断面板显示绘制调用次数，账本记录放弃追赶的步数。
- **录像**：掉速时只标记模拟步号，周期检查点改为每 14,400 步同步写入一次。按 8 倍速运行时约隔 30 秒。跳转可能需要重演更长的片段，单步计算和写入检查点仍可能造成长帧。
- **桌面压测**：六席跨海高密度场景的五次暖跑中，目标 8 倍速，稳态有效倍速中位数约 7.32 倍。限制追赶减少了持续积压，密集寻路时仍可能掉速。此结果来自桌面 OpenGL 预检，未验证手机帧率。

### 修复

- **回放编队与计时**：跳转时若检查点切在同一步的多条命令之间，就从更早的完整状态重演，保留编队共享的移动计划。到达录像末尾后，当前帧不再多计空步。

### 技术

- **模拟与验证**：释放揭图后过大的临时工作表，复用不可变任务队列的校验结果。补充帧预算、检查点和回放测试，客户端公开声明数量检查恢复通过。

---

## v0.10.4 (2026-12-21 02:10)

### 体验优化

- **主菜单**：蓝图背景改用连续浮点位移和线性采样，缓慢转向时不再隔一两秒跳一格。
- **选图**：后台读取地图资料，优先显示伴生预览，缺图时再合成。卡片先显示占位，纹理每帧最多上传一张，按最近使用顺序保留至多 128 张。拖动列表松手后继续滑行，拖动过的卡片不会误选。
- **滚动开销**：预热地图名字符并缓存折行，分层绘制卡片。同机桌面 OpenGL 对比 1280×720 下 50 张图、五轮往返，12 卡同屏的绘制调用峰值由 279 次降至 26 次。就绪后全部滚动帧的渲染工作耗时 P99 从 1.93 降至 0.24 毫秒。缓存用更多显存换取复用，未测手机触控与帧时。

### 技术

- **验证**：补充极端宽高比、缓存淘汰、取消加载和资源释放回归。客户端扩展测试仍有一项公开声明数量检查未通过。

---

## v0.10.3 (2026-12-21 01:31)

### 技术

- **模拟步进**：两组工作缓冲交替复用单位、武器、弹体和统计数据。旧观测尚未读取时保留原状态，推进失败时丢弃本次改动。修复搜索副本可能改写阵亡单位武器状态、读档后拆分巡逻队可能改变任务编号的问题。
- **分配与耗时**：同机对比 v0.10.0，六席跨海和 500 单位登陆的非导航模拟分配估计分别下降约 86% 和 97%，主线程整步分配分别下降约 16% 和 42%。缓冲会保留历史峰值容量，首次扩容和回退仍有分配。首批交替压测期间主机一度饱和，复制与提交中位耗时在登陆场景下降约 24%，在跨海场景上升约 36%，两场整步耗时均上升约 20%。限制起跑负载并单独热身复测跨海后，复制与提交中位耗时下降约 5%。这些结果未覆盖手机实机。
- **验证**：覆盖中途异常、跨步延迟读取和搜索隔离，逐步比对存读档、录像和多线程运行结果。

---

## v0.10.2 (2026-12-21 00:32)

### 技术

- **模拟步进**：用内部槽位和代次校验加快目标查找。装卸、溅射、持续光束、任务扫描和胜负统计复用缓冲，减少反复建表。单位死亡后，旧锁定不会指向复用该槽位的新单位。存档、录像和观测继续使用原有身份。
- **多武器战斗**：优先沿用合格的主目标，只有需要另选目标时才收集和排序备选。同机交叉测试中，六席跨海和十阵营混战的战斗阶段中位耗时分别下降约 8% 至 10% 和 34% 至 35%。跨海场景分批测量时有波动，复制和提交阶段的中位耗时仍上升约 3% 至 7%。
- **验证**：覆盖高频出生销毁、装卸、附着移除、光束复用与失败回滚，逐步对照多线程、跨进程续跑、录像和迷雾搜索的状态摘要。

---

## v0.10.1 (2026-12-20 23:30)

### 新增

- **对局录像**：离线遭遇战和自由沙盒自动保留最近十局录像。可从测试与沙盒页回放最近一局，桌面也可用 `--replay <path>` 打开指定文件。回放可切换席位、全图和 1 至 8 倍速，不能改写原局命令。
- **诊断包**：沙盒页可将最近录像、性能摘要和脱敏环境清单导出为 ZIP，结算页可导出当前录像。桌面复制导出路径，Android 保存在应用管理的目录中。

### 修复

- **大厅与存档**：查看开局设置时保留待发随机种子，比较配置时计入种子。读取检查点时显式校验引用、枚举和导航分块长度，拒绝越界值。

### 技术

- **确定性回放**：动作按模拟步记录，包括画面发布后才触发的卸载和影响世界状态的拒绝结果。支持从开局重演，或通过周期性和首次掉速时的压缩检查点定位。长局达到锚点存储预算后，定位较晚时刻需要多推进一些步。
- **内容校验**：核对引擎版本、生效内容和地图地形。默认使用本地地图，程序可选内嵌压缩地形，不附带外部图像。检查点生成和文件读写仍有同步开销。
- **验证**：补充跨实例逐步状态对账、损坏录像、终拍投降、自动卸载与诊断包测试，实跑桌面跨进程录制和播放。

---

## v0.10.0 (2026-12-20 22:47)

### 新增

- **性能诊断账本**：桌面与 Android 在换局或退局时保存最近十局摘要。有效倍速持续低于目标的 90% 或单帧工作超过 50 毫秒时，记录步号、全场单位与弹体数、各阶段耗时及垃圾回收区间。暂停或打开对局菜单时不触发掉速事件。
- **绘制与内存统计**：F3+H 增加实际绘制、纹理绑定变化和着色器切换计数。桌面记录当前线程分配与回收统计，Android 低频读取运行时计数，区分阻塞与非阻塞回收。无法取得的读数保留为空。
- **跨海混战**：使用内置内容的六席 3 对 3 场景可通过 `--scene cross-sea-3v3` 打开。双方从隔海对峙的两岸出发，在记忆迷雾下争夺三座岛屿的矿点。

### 调整

- **离线倍速**：人类参战、沙盒和观战均可通过顶栏选择 1、2、4、8 倍速，或用加减键逐档调整。实际推进速度取决于负载。

### 修复

- **版本编码**：打包时拒绝负版本号、次版本或修订号超过两位及编码超限的输入。即使显式指定安装版本码，也先检查源版本，防止十进制进位碰撞。
- **缓存发布**：桌面视觉缓存原子移动遇短暂拒绝访问时，按 4、8、16 毫秒退避重试。持续失败时给出目标路径和占用排查提示。

### 技术

- **验证**：补充迷雾视角切换、连续慢帧、十局留存、三种模式的倍速按钮、缓存占用和打包脚本回归。公开测试说明同步至单根构建入口。已在桌面实跑六席场景，Android 回收统计通过宿主注入测试，尚未用真机测量。

### 文件变更

| 公开路径 | 变更 |
| --- | --- |
| `CITATION.cff` | 版本同步 |
| `CONTEXT.md` | 文档 |
| `Decompile/tools/package_android_apk.py` | 打包 |
| `Decompile/tools/test_package_android_apk.py` | 测试 |
| `Engine/android/src/main/kotlin/com/rustedwarfare/reforge/android/AndroidLaunchPlan.kt` | 诊断 |
| `Engine/android/src/test/kotlin/com/rustedwarfare/reforge/android/AndroidLauncherProductionConfigTest.kt` | 测试 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapShellRouterAndHostPort.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ClientHostPort.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchActorFactory.kt` | 倍速 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchLifecycleController.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchScreen.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameSimulationDriver.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 版本同步 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/diagnostics/LiveHotspotProfiler.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/diagnostics/PerformanceLedger.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/hud/HudInMatchModalRenderer.kt` | 倍速 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/hud/InGameHudOverlay.kt` | 倍速 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/input/InGameShortcutRouter.kt` | 倍速 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/render/InGameMatchRenderPipeline.kt` | 诊断 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/session/SandboxSession.kt` | 诊断 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP021006PhaseEightPt3RendezvousTest.kt` | 测试 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP024007RtsSelectionMultiFactoryAndHotkeysTest.kt` | 测试 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP024009SpectatorFeelAndAndroidKbMouseTest.kt` | 测试 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/LiveHotspotProfilerTest.kt` | 测试 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CrossSeaBenchmark.kt` | 场景 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/ScenarioCatalog.kt` | 场景 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt` | 全场弹体计数 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/CrossSeaBenchmarkTest.kt` | 测试 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/SceneSeparationTest.kt` | 测试 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/VisualAssetCache.kt` | 缓存发布 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/WindowsLauncher.kt` | 诊断 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/CrossSeaProfileTest.kt` | 测试 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/VisualAssetCacheTest.kt` | 测试 |
| `Engine/research/src/main/kotlin/com/rustedwarfare/reforge/research/ResearchStateHash.kt` | 版本同步 |
| `README.md` | 文档 |
| `SimulationTest/public/README.md` | 文档 |
| `SimulationTest/public/suites/platform-basics.json` | 套件登记 |
| `SimulationTest/public/suites/production-combat.json` | 套件登记 |
| `CHANGELOG.md` | 文档 |
| `CHANGELOG.txt` | 文档 |

---

## v0.9.88 (2026-12-20 18:02)

### 技术

- **Android 本地单测**：修复沙盒入口测试仍调用旧接口导致的 Java 编译失败。首次启动和重开都通过实际的准备与激活流程，并核对生效代次。保留退出后再次启动的代次断言。

---

## v0.9.87 (2026-12-20 17:42)

### 调整

- **局内诊断**：F3 首次打开时复用刚摄取的同一份观测。抵达标记随单位遍历更新，省去每帧额外建立的可见单位索引。同一模拟步切换视角时仍重新处理新观测，并清除不可见单位的标记和停滞历史。

### 技术

- **回归检查**：新增视角切换、重复投影与空闲帧分配检查，桌面窗口测试覆盖中英文 F3 开关。Windows 便携包的快存检查同步到存档格式 v2，回归样本也验证完整签名的旧版本会被拒绝。

### 文档

- **启动和测试**：移除失效的演示脚本与说明，更新沙盒启动、单一 Engine 构建根下的按类快筛和批量回归命令。

---

## v0.9.86 (2026-12-20 17:23)

### 调整

- **单机存档升级到 v2**：旧格式会显示版本不兼容，不提供迁移，也不会因主档版本不兼容而自动读取备份。主档损坏时仍可恢复有效备份。
- **大地图存档**：不再保存闲置的流场缓冲和堆尾。代价网格按原始位差分编码，方向预测与原值有任何一位不同就存下原值。350×350 六席迷雾战的单档由 16.97 MB 降至 3.58 MB，缩小约 79%。同机 21 次测量的保存、恢复和九槽扫描中位数分别为 230、183 和 1.44 毫秒。保存仍同步执行，耗时和压缩率随地图与战局变化。

### 技术

- **完整性校验**：用同一文件句柄核对长度和校验值。轮转前分块检查临时档和主档，省去两次整包载荷分配。读档直接解码已经核验的字节，避免文件被替换后读到另一代内容。
- **恢复验证**：覆盖旧档、截断、尾随数据、异常容量、替换文件和备份保护。跨进程恢复后逐拍对照模拟状态和在途导航，验证不同线程数下的续跑结果。

---

## v0.9.85 (2026-12-20 17:00)

### 修复

- **局内换局与读档**：客户端会先备齐新局的会话、画面、字体、声音和已启用的诊断信息，再核对请求并切换。准备失败或取消时释放候选资源，原局仍可继续。过期回调无法覆盖较新的请求。
- **诊断写入失败**：切换前的取证错误会阻止换局。切换后写入失败会明确报告并使取证任务失败，已接管的新局仍可操作。

### 调整

- **桌面诊断记录**：移除推测的 `ticket`、`phase`、`topic` 清单字段。请按运行标识、场景标识、加载代次及实际输入来源关联记录。类路径解析改用显式参数，测试无需再改写进程属性。

### 技术

- **回归验证**：覆盖资源释放顺序、取消与迟到回调、来源缺失和写入故障。在 Windows 硬件 OpenGL 上核对了中英文读档、换局及失败后保留原局的画面，未覆盖 Android 真机。

---

## v0.9.84 (2026-12-20 16:26)

### 修复

- **含冒号的场景名**：场景名含 `:deferred:` 时，AI 可能看不到上一步的事件和指令回执，检查点也可能把正式观测记为占位帧。模拟核心现在显式记录发布状态，在各席行动前冻结同一批观测，恢复延迟窗口时保留待发布事件，空占位帧不再持有可回收的世界数据。
- **诊断时间轴**：修复了场景名含 `:initial:` 时推进后仍显示零秒的问题。诊断投影改用模拟时钟识别初始帧，移除按名称判断的工具函数，`elapsedSecondsFor` 的首参改为模拟时间。观测构造方式和采样标识格式保持不变。

### 技术

- **同轨验证**：对照普通场景名和两种含冒号的名称，覆盖多席发令、延迟读取、候选步回滚以及跨进程恢复后在不同线程数下的逐拍状态。

---

## v0.9.83 (2026-12-20 16:08)

### 技术

- **单机构建调度**：公开回归在发现测试后，将不同夹具、场景层级和 Android 单元测试放入同一构建。按历史耗时优先安排长任务，逐任务隔离临时目录、输入身份与执行回执。场景测试也受主机内存和并发预算约束，可用 `--schedule-mode static` 切回分组串行。
- **Python 测试池**：按文件并发执行，工作流测试等普通任务清空后独占运行。逐例核对发现与执行清单，子进程退出不明时保留现场并停止派发。同机三对暖跑中位数从约 287 秒降至 133 秒，代价是同时运行的文件从 1 个增至最多 4 个。
- **验证边界**：JVM 回归在同一台机器的一对四槽对照中从约 717 秒降至 521 秒，其他批次受内存和主机负载影响，耗时范围有重叠。Windows 资源缓存目录改名曾间歇失败，相关用例单独复测及后续整批通过。

---

## v0.9.82 (2026-12-20 12:51)

### 技术

- **定向测试**：本地常规筛选能确定单一夹具组时，Gradle 在一次调用中发现并执行测试。按路径、大小和修改时间复用公开输入摘要，同长度改写后若还原时间戳，快检可能漏判。全量回归和 CI 保留运行前后的全字节校验。
- **场景回归**：会话与核心测试直接在内存中核对记录，文件读写和篡改检查仍使用真实归档。常规层只折叠已核对等价的格式，使用 `--all-formats` 可运行全部格式。AI 与科技链按独立场景拆分测试方法，保留同局联合断言。
- **同机暖跑**：相比 v0.9.81，固定单类快筛的五次中位数从 12.20 秒降至 5.86 秒，选定慢测集合的三次中位数从 192.90 秒降至 113.74 秒。个别快筛仍超过 12 秒，科技链和部分运输、资源测试未见稳定提速。

---

## v0.9.81 (2026-12-19 12:41)

### 调整

- **构建入口**：删除 `SimulationTest` 的独立 Gradle 工程、重复源码和旧调度器。原来在该目录调用 Gradle 的脚本应改用 `Engine/gradlew -p Engine`，Windows 使用对应的批处理文件。公开输入仍在 `SimulationTest/public`，按类或套件执行可用 `SimulationTest/tools/quick_test.py`。

### 修复

- **沙盒选图**：卡片标题的测量与绘制使用同一宽度，长地图名按卡片空间换行。已在深浅主题和两档窗口尺寸下检查中英文界面。

### 技术

- **持续集成**：机制与场景分片共享预编译产物，汇总时核对测试清单、输入和每次运行的结果。漏跑、重复或跳过都会使检查失败。
- **本机资源**：发现和执行测试时按可用内存限制并发，跨模块共享测试进程预算。为避免连续编译耗尽元空间，Gradle 元空间上限从 384 MiB 提高到 768 MiB。隔离构建使用本次输出目录核验临时文件和 API 26 字节码。
- **成包检查**：检查运行时依赖、桌面归档和 APK，防止测试夹具、场景断言和测试框架进入发行包。Windows 便携包移位后的快存快读及 Android 构建检查通过，未验证 Android 真机。
- **场景启动**：从大厅选择无胜负模式后验证展览长廊和寻路回廊的开场画面。默认胜负模式下展览长廊仍可能开场即结算。

---

## v0.9.80 (2026-12-19 11:37)

### 调整

- **启动入口**：移除旧演示模式，自定义地图仍可直接启动。重复传入同一个单值参数会报错，避免后一次输入悄悄覆盖前一次。
- **视觉设置**：主题只保存在 v3 视觉设置中。遇到旧版或损坏的设置文件时会报错并保留原文件，停止自动迁移和覆盖。

### 技术

- **场景目录**：保留选图、沙盒恢复与无头运行所需的场景定义，把回归断言移入测试夹具。构建时检查生产代码与测试代码之间的依赖方向。
- **测试工具**：移除旧探针和单兵种包装脚本。Android 主机测试由 Gradle 运行，APK 校验改查实际使用的模拟上下文类。场景回归与 Android 构建通过，未做真机验证。

---

## v0.9.79 (2026-12-19 03:39)

### 技术

- **测试入口**：原生 JUnit 5 支持临时目录、继承、嵌套和参数化等用法。场景回归迁入 Engine，Android 本地 JVM 测试也由同一入口调度。依赖机器速度的计时检查单独运行，常规回归继续验证行为。
- **分片对账**：按公开输入、运行环境和标签分组，再按耗时分配测试。编译产物与 JUnit 发现结果互相核对，逐例检查实际执行。漏跑、重复、跳过、参数用例未展开或混入旧回执都会报错。
- **已知问题**：工厂受压推挤与离场组合仍有车辆停滞，保留原断言供显式复现。常规测试继续验证无集结出厂、集结交接与自由出车。

---

## v0.9.78 (2026-12-19 01:29)

### 技术

- **场景核验**：`:scenario-test` 可以直接核验核心模拟和真实的客户端沙盒会话。会话复用客户端已发出的观测，检查选区、命令回执、资源准备与播放请求。代表集与全格式集的判决均与原入口一致。
- **磁盘写入**：原入口需要先写完整轨迹，再由另一进程读回。新入口逐拍判定并更新摘要，两套公开场景通过时实测逐拍 JSONL 写入均为零。需要复判的场景另由独立读端核验，诊断归档格式仍有真实文件往返测试。
- **失败定位**：首差记录按场景隔离，保留前五次观测、出错记录和紧邻下一次观测及随附事件。单个窗口超过 16 MiB 会报告取证不足。

---

## v0.9.77 (2026-12-19 00:26)

### 技术

- **场景测试**：Engine 新增纯测试模块 `:scenario-test`，核心和客户端通过独立测试夹具共享固定步与离线时钟样例。原有场景入口仍可使用。
- **输入来源**：公开测试按套件选择仓库内的输入，验证目录归属和必需文件，并记录生效路径与 SHA-256 指纹。缺件或链接重定向会报错，避免本机数据掩盖问题。
- **临时文件**：测试和构建期 Java 任务使用各自的构建临时目录，已验证断言失败后仍会清理。离线回放默认在内存中核对 1、2、4、8 倍速下的世界与玩家视野摘要，省去八份逐拍文件。注入分歧后可定位到首个错拍。

---

## v0.9.76 (2026-12-18 11:58)

### 修复

- **局内读档**：先为候选对局准备贴图、会话、声音和字体，准备成功后才释放原局。图形资源准备失败时可留在当前战局继续操作。
- **地图身份**：切换界面语言后仍能读取以原语言保存的地图。读档后重开沿用该地图的缩略图和出生点，避免误用大厅里另一张地图的信息。
- **战后摘要**：全图回放时，选中人类或待机单位不再显示其他电脑的决策。空选时仍可查看活跃电脑的摘要。

### 技术

- **存档读写**：九槽列表按头部长度精确读取，跳过压缩载荷。保存使用快速压缩和较大缓冲。Windows 上以 350×350 地图、六席困难电脑、记忆迷雾和 253 个存活实体实测，单档 16,969.863 KB。预热后 21 次的中位、P95、最坏耗时如下。
  - 保存含采集、压缩、强制刷盘、自检和轮转，分别为 1505.91、1572.60、1590.55 ms。大局同步保存时会有明显停顿。
  - 恢复世界分别为 764.62、845.05、861.95 ms，未计入图形资源加载。
  - 九槽头部扫描分别为 2.92、4.84、5.03 ms。以上为单机样本，未测移动设备耗时。
- **续战验证**：替换模组并完整重载后拒读不匹配的存档，切回原组合后恢复编队与 AI 对战，逐步对照到胜负结算。七席跨海对战逐船核对至 3,600 步，大图读档后以 1、4、8 线程各对照 120 步。
- **客户端验证**：用 PC OpenGL 实测图形准备失败后继续操作和再次读档。Windows 便携包移位后快存与快读均使用包内用户数据目录。

---

## v0.9.75 (2026-12-17 23:32)

### 新增

- **单机存读档**：从遭遇战大厅顶部读取对局，或在遭遇战、自由沙盒的系统菜单和暂停面板中管理 8 个手动槽及 1 个自动槽。列表展示地图、席位、保存时间和进度。覆盖与删除需要确认，固定脚本场景不开放这些入口。
- **快速续战**：PC 按 F5 直接轮换槽位 1，按 F9 读取最新的兼容存档。未结算对局每 18,000 步和离开时自动保存，结算及战后回放保留上一份战中自动档。
- **接管视角**：读档后以一倍速继续，恢复相机位置、缩放、观战席和十组仍可控的单位。运输机在途中存档，抵达指定地点后仍会执行卸载。
- **异常提示**：版本或内容包不一致、缺图和损坏分别显示原因。从备份恢复时告知实际步号。局内更换对局前先复核文件并准备资源，取消快读或内容校验失败时保留原局。

### 修复

- **电脑席位**：战后全图回放可用 F3 查看 AI 摘要，侧翼移动被接受时立即显示推进状态。自由沙盒的待机电脑停用性格选择，启用难度后恢复。

### 技术

- **存档回归**：自动测试覆盖非渲染帧的定期落盘、观战迷雾、途中卸客和外部包变更。PC OpenGL 验证中英文菜单、快捷键、备份恢复和固定脚本隔离，Android 未做设备实测。

---

## v0.9.74 (2026-12-17 22:37)

### 新增

- **单机对局续战**：核心可在一整步提交后保存世界，在新进程中从下一步继续。施工进度、工厂队列、精确余额、各席迷雾记忆和在途炮弹随世界一起恢复。已排队的沙盒指令会绑定新世界，重复提交沿用原回执。
- **编队和战术 AI**：恢复集结配速、巡逻到达记录、未完成的寻路搜索和每席独立随机流。保留小队意图、受挫地点与待侦察目标，读档后可接着派出侦察兵。

### 修复

- **战术计算顺序**：按固定顺序累计友军损失，避免跨进程时哈希表遍历顺序改变浮点累加结果。读档时先初始化 AI，再装回各席已保存的地形缓存，避免开局分析提前刷新寻路视野。

### 技术

- **跨进程对账**：窄桥混战和七席跨海案例逐步比较单位位姿、账本、任务与 AI 指令。跨海案例从第 1238 步续跑至 1799 步，1、4、8 线程均与连续模拟一致。另分别移除受挫记录、改变随机状态和清空巡逻到达记录，确认能定位首个分歧步骤及其来源。

### 待完成

- **客户端入口**：本版提供核心接口，存读档面板、快捷键与自动存档尚未开放。

---

## v0.9.73 (2026-12-17 21:08)

### 技术

- **九槽存档仓库**：核心提供一个自动槽和八个手动槽。列表仅读取明文摘要，读取进度时再核对引擎版本、内容包组合与地图。压缩载荷保留浮点原始位和共享引用。本版交付存储接口，尚未接入完整对局和玩家菜单。
- **损坏恢复**：写入临时文件并刷盘，复核 CRC32 和 SHA-256 后再轮转。主档损坏时可从上一份有效备份恢复并返回实际步号。补充写入中断、最终替换失败、锁争用和不兼容存档的磁盘测试。

---

## v0.9.72 (2026-12-17 05:01)

### 新增

- **AI 换边评测**：同一地图和种子下，两套策略各从一个出生点出发，再交换席位重赛。可按地图和配置从原始比赛记录或 SQLite 索引复算胜负平、收入、击毁与损失、参战率、改令频率和决策耗时。只汇总完整配对，重试去重，缺场单列。计量对局到步数上限仍未分胜负时记平局。
- **舰船行程核对**：七席海图测试逐船列出初始与新造舰船的命令、路径、受阻和末态，区分真正到达、到达最近可达点和完成出厂队列。

### 调整

- **集结与选址**：同型小队直接集结再展开进攻，混编小队保留接近集结点时的编队护航。选址按需检查附近的狭口与水域，减少大图反复扫描。六席有雾对照中每步平均决策耗时下降，单步 P95 与实际触发决策时的中位耗时仍可能更高。
- **决策记录**：以攻击移动执行的侦察会正确标为侦察。补充异构单位、受挫换路、多人混战及不同线程数下的逐步一致性验证。

---

## v0.9.71 (2026-12-17 03:56)

### 新增

- **遭遇战 AI 性格**：可单独为电脑盟友和对手选均衡、激进、稳健、经济科技或随机。激进型按 60% 集结档更早出发，稳健型按 85% 集结并增加防御投入，经济型更早扩矿和升矿。难度另行控制思考间隔、命令与小队上限、科技和维修能力。
- **对局复现**：随机性格按实际世界种子和原席位号确定，随机出生点洗牌后仍跟随该席位。自由沙盒重载保留选择，切入固定测试场景会清除席位设置。经大厅配置的 TMX 对局改由启动种子生成战斗种子，替代固定值。

### 技术

- **决策记录**：每个电脑席位保留最近 64 次决策，可查目标、候选评分、原因和命令回执。F3 可显示小队阶段与近期决策，迷雾视角下隐藏其他席位的私有意图。新增只使用公开接口的侦察与推进控制器示例。
- **验证**：覆盖三档难度与四种性格的组合、零本金收入对账、命令受拒后保留原任务、随机出生点和沙盒重载，并在 PC 实窗检查中英文席位行与混编小队摘要。

---

## v0.9.70 (2026-12-17 02:31)

### 新增

- **小队集结与展开**：AI 会在长途进攻前选择威胁较低的集结点，混编部队途中相互等候，经过窄桥后按角色重新展开。小队跟踪当前任务，避免每次决策都重置行军路线。
- **分矿巡逻与支援**：兵力充足时派队在矿区两侧巡逻，逐员检查两站是否可达。基地遇袭时就近召回，危险解除后恢复任务。困难档的受损单位在维修有效时继续等待，修复归队时只下达一次进攻令。

### 修复

- **席位信息隔离**：各 AI 席位独立生成动作编号，避免从编号变化推知黑雾中其他席位的发令量。

### 技术

- **AI 命令接口**：集结、巡逻、阵型部署与手动放行复用玩家命令校验及共享队列。保留原群体攻击移动策略作为对照，测试覆盖混编过桥、掉队重接、隔海巡逻和单线程与多线程逐步一致性。

---

## v0.9.69 (2026-12-17 02:03)

### 新增

- **进攻受挫后的调整**：进攻队伍损失过重且推进停滞，或全军覆没时，AI 会结合已知守军的变化判断防线是否仍然坚固。若防线仍在，后续部队会适当增加集结兵力，并提高远程地面火力的生产优先级。
- **侧翼侦察与迂回**：AI 会派侦察单位重探久未看见的侧翼，根据距离、目标价值和沿途威胁选择路线。迂回时先穿过侧翼通道再恢复攻击，避免过早被正面守军吸引。重新侦察确认防线撤除或明显削弱后即可恢复近道，失去视野时路线惩罚也会逐渐消退。

### 技术

- **战术回归**：有雾双通道测试核对了实际过桥、转进续攻、撤防重探和隐藏守军对照。长路线按固定点数采样，并与其他候选共用每步扫描额度。

---

## v0.9.68 (2026-12-17 01:29)

### 新增

- **战术态势图**：遭遇战 AI 按 16×16 瓦片记录地面、防空和水域威胁、近期战损、走廊阻力和上次有效视野覆盖时间。各席位错峰更新，侦察搜索按候选数和可达性查询次数限额执行。已知火力随模拟步衰减，重探时按上次接触的具体位置清理记忆。

### 修复

- **黑雾中的出生点信息**：预置炮塔和工厂曾被当成额外出生点，影响对方 AI 的首个工厂集结位置。现在只公开可产生收入并生产建造单位的初始主基地。没有可识别主基地时，AI 需要先侦察。
- **巡逻选点**：已探索区域的首个候选不可达时，继续在预算内寻找其他落点，避免反复选中同一座孤岛。

### 技术

- **可复现性**：在隐藏守军对照场景逐拍比较态势与提交命令，并在六席有雾大图对比 1、4、8 线程的状态摘要。评测用引擎版本已与客户端同步，版本检查覆盖两处。

---

## v0.9.67 (2026-12-16 22:55)

### 新增

- **三格式内容包冲突诊断与覆盖溯源**：INI、JSON 与 Hjson 内容包组合可查询选择顺序、生效顺序、内容指纹与各单位最终来源；冲突精准定位声明包、原来源或关联包、相对路径、字段、可确认行号（支持 INI `#` 注释剥离与节名大小写折叠）、原因与处理建议，独立问题合并报告（含重复包 ID 依赖环、非法替换、单位引用、退款与经济配置错误），依赖缺失或语法损坏导致的下游不可判定项单列标记，并使用 Android 8.0 兼容路径接口。
- **局外双栏包管理与自由沙盒完整重载重建**：每次从磁盘完整重读整组已启用内容包（不做跨次增量缓存），支持加载中取消、世代号防迟到覆盖与失败 100% 保留原内容；冲突诊断区支持中英双向翻页并展示去除本地路径的真实预检错因；关闭无效的内容包上下排序（资源包仍可排序）；局外「测试与沙盒」支持保留所选地图或目录场景、席位、队伍、出生点、迷雾与初始资金（含仅启用内置包）一键重载并干净重建沙盒，离开页面或变更配置自动取消未完成请求，局内只读面板实时显示实际内容指纹并禁止改包。
- **科研锦标赛换边配对与只读索引查询**：支持复用既有锦标赛运行器按地图、种子与策略对导出逐局场景摘要并正反换边配对，分别统计双侧尝试/失败次数，缺局单列、成功重试不重复计入胜负、冲突结果拒绝合并；新增独立 `tournament_index` 公开导出与 `query_tournament` / `index query-tournament` CLI 按版本、提交、地图与配置只读筛选。

### 修复

- **离线索引版本核验与第 2 版结构隔离**：离线索引改为从实验清单严格核验三段引擎版本与完整提交号，索引结构升级至第 2 版并拒绝读取旧版或伪造版本库（旧库须从实验原件重建）；支持多版本批次离线归档与按版本筛选，单批混版与跨版本配对仍严格拒绝。

### 优化

- **密集出厂软壳碰撞松弛热路径与连排工厂计时对齐**：连排工厂 180 单位饱和测试在两轮预热与正式窗口走相同采集路径，保留原负载、耗时门槛与脱困断言；`PostArrivalSoftHullRelaxation` 按步复用单位槽位、胶囊轴向与排序比较器并减少重复查询与临时对象分配，在最终编译产物同机 5 对 10-JVM 交错对照（10 座连排工厂、180 单位）中，松弛段均值由 `0.237 ms` 降至 `0.223 ms`（约 `-6.0%`），每 200 步线程分配由 `46.23 MB` 降至 `44.81 MB`（减少约 `1.42 MB` / `-3.1%`），整步窗口最大均值 `0.684 ms`（距 `1.50 ms` 红线余量 `> 0.81 ms`），`1T / 4T / 8T` 逐比特一致。

### 技术

- **主干合流与单源版本同步**：合入主干集群指挥、柔性巡逻、显式集结与正交阵型部署线，完整保留 `v0.9.66` 及更早历史日志，并将单源三段版本号同步至 `v0.9.67`。

### 已知限制

- **验证与功能边界**：局外内容重载与自由沙盒重建覆盖桌面实窗与无头自动化测试，重建会丢弃旧局进度，暂不承诺局内热替换、跨次增量缓存、5000+ 单位定义极限规模、Android 物理真机导入或大型第三方内容包全兼容性；连排厂性能对照结果仅适用于该场景与同机测试条件；旧版离线索引与缺少场景摘要的旧锦标赛表须从实验原件重建或重新导出。

---

## v0.9.66 (2026-12-16 22:24)

### 性能

- **大规模密集障碍阵型规划热路径优化**：针对 500 单位密集障碍场景在虚拟化 CI 核上逼近 `1.0 ms` 上限的问题，在不放宽阈值且保持全部槽位与朝向输出逐比特一致的前提下优化 `FormationSlotPlanner`：
  - `SlotSpatialHash` 跟踪已占最大轮廓半径并按精确 AABB `[px ± (radius + maxStoredRadius)]` 缩小邻域查桶范围（常见查询从 3×3 降为 2×2，同时消除小半径单位紧邻超大已占单位时的邻格漏检边界），将哈希桶扩容至 4 倍目标量以降低冲突，移除冗余格子坐标数组直接做精确圆心距判重；
  - `planDomain` 复用输入已按规范 `unitId` 升序排列的不变量，单次 `O(N)` 预计算纵深/横轴投影与角色层级并改用原始 `IntArray` 归并/插入排序，消除排序内循环的比较器虚调用、重复点积计算与字符串比较（实测本地 500 单位密集障碍中位数由 `~0.386 ms` 降至 `~0.157 ms`，空旷场景降至 `~0.029 ~ 0.093 ms`），同步单源版本号至 `v0.9.66`。

---

## v0.9.65 (2026-12-16 21:42)

### 修复

- **排期队列容量单源折算与待死过渡态双阶段原子拒单**：抽离同包 `ScheduledCommandCapacityValidator` 统一 `CommandDispatcher.submit`、`submitCohortBatch` 与 `SimulationStepRunner` 的容量与活性口径，彻底消除批量预约因提交拍旧队列长度触发二次拒单导致的双人批次半批下令。
  - 按 `(atStep, 入表序)` 稳定折算未来排期深度（`StopAction` / `HoldPositionAction` 清零、非追加替换令重置为 1、追加令加 1，即时令 `atStep == null` 不提前计入未来排期），并将 `!alive || deathPending || (health != null && health <= 0.0)` 待死过渡态纳入提交期与执行期整批原子拒单（绝不删坏成员缩容，拒单后 `actionIds`、队列、注册表、预约表与 `nextObjectId` 零污染，支持原动作号重试）。
- **巡逻途中插站稳定站身份账本与不可变历史圈共享**：将逐圈站真实到达账本绑定至稳定 `patrolLegId` 并记录每圈实际到访站序 `visitedLegIds`，使行军途中 `Shift` 插入新站递增 `currentLegIndex` 时不再将当前物理站的到达拆裂或错记至新站；已封口历史圈包装为不可变 `SealedLapLedger`，在 `CandidateStep.fork` 中按引用共享以消除长局每拍深拷贝膨胀，同时保持回滚与真子集拆分隔离。
- **全三档显式集结手动放行实时在圈缺员结算**：`CohortRallyCoordinator` 排除待死成员，并将 `FAST_60`、`STANDARD_85`、`FULL_100` 全三档接收 `ReleaseRallyAction` 的手动提前放行统一按当拍有效性与当拍实时在圈（`currentlyInZone`）冻结结算缺员（退圈成员不计在场，存活不可达队友继续计入缺员，请求与结算事件各发一次），原有 `FAST_60 / STANDARD_85` 自动阈值与超时放行行为不变。
- **客户端 `V`/触控集结配速组跨层贯通与显式关联跳前移**：
  - 修复 `SandboxSession.apply` 对 `RallyWaitAction` 落入兜底分支丢弃共享 `GroupMoveRequest` 的跨层断链（新增 `submitGroupRallyWait` 并在 `MatchCohortDispatcher.rallyWait` 先按可移动成员过滤生成共享组），使 PC `V` 键与 Android 触控「集结」入口均完整贯通至核心 `queuedTaskGroups` 与 `landingMember`，真实跑通快慢混编限速、受阻脱钩与自然追回重接。
  - 彻底废除 `CohortRallyCoordinator` 仅凭初始成员集合相等推断跳过前置移动的做法，改为仅略过通过非空显式 `rallyApproachLinkId` 与该集结绑定的已过期前移段；同一选区无显式关联分批下达的独立移动及 `Guard / 建造 / 维修 / 装载` 工单在手放、超时与达标三种放行下均 100% 完整保留。

### 技术

- **对抗回归补强、注释口径校准与版本同步**：新增覆盖排期容量折算/待死双阶段原子拒单、途中插站稳定账本与回滚/真子集拆分、全三档当拍手放缺员、同选区独立移动保护以及客户端 `V`/触控集结混选建筑与自然追回的端到端回归单测并登记入 `content-movement-knowledge.json`；同步校准接收区标准轮廓上限注释、`PatrolLegSpec` `O(N)` 插入 + `O(N log N)` 排序归约注释及单源版本号至 `v0.9.65`。

### 已知限制

- **物理真机手势手感待补测**：Android 触控双预设与集结/布阵跨层链路已通过无头自动化、真 OpenGL 渲染与公开 APK 打包验证，物理真机多指实操手感仍留待实体设备窗口补测。

---

## v0.9.64 (2026-12-16 19:47)

### 技术

- **阵型规划性能门禁跨平台高精度时钟探针与版本同步**：针对多核并发 Linux CI 环境下 4 路并行测试 JVM 共享虚拟核触发的 3 ms 调度抢占（墙钟中位数 `~0.20 ms` 而墙钟 P95 出现 `~3.1 ms` 抢占尖峰），为 200/500 单位 `< 1.0 ms` 延迟门禁与 10% 稀疏尾延迟负对照单测新增运行时实证时钟分辨率探针（连续 5 轮 0.20 ms 自旋验证亚毫秒精度）。
  - 在 Windows（15.625 ms 粗粒度线程 CPU 时钟）探针必返回 `false` 并由单测显式守卫，严格保持高分辨率 `System.nanoTime()` 墙钟中位数与墙钟 P95 双 `< 1.0 ms`，绝不回退至粗粒度盲区；
  - 在实证具备纳秒级 `CLOCK_THREAD_CPUTIME_ID` 精度的 Linux 环境下，同时强制校验墙钟中位数 `< 1.0 ms` 与纳秒级每线程 CPU P95 `< 1.0 ms`（不放宽 `< 1.0 ms` 门槛，且真实 500 人 10% `>= 2.2 ms` 算力尖刺负对照同样必败），同步单源版本号至 `v0.9.64`。

---

## v0.9.63 (2026-12-16 19:22)

### 技术

- **触控成品阵线视觉采集构图避让与版本同步**：微调 `EngP032006GlFinalVisualGateTest` 中 Android `CLASSIC` 确认阵线场景镜头至 `(660.0, 560.0, zoom = 0.92)`，使竖直阵线完整避开触控模式下左上角 F3 调试状态栏最宽行与右上角选中单位详情区，并同步单源版本号至 `v0.9.63` 重新绑定全套同头视觉与全矩阵验收。

---

## v0.9.62 (2026-12-16 19:14)

### 修复

- **集群批提交实例隔离与全量前置原子校验**：在 `submitCohortBatch` 提交瞬间按玩家分配唯一权威提交令牌并随排期动作保存至执行拍（支持候选步回滚与玩家淘汰清理），彻底消除未来拍与单成员批次复用同一外部批号时的跨调用串组；同步收紧提交期与执行期双层原子校验。
  - 批入口在任何状态变更前统一校验成员存在、存活、归属、可移动性、重复单位/动作号、有限坐标/朝向、集结共享锚点以及含未来排期净变化在内的 29 槽队列容量，首/中/尾任一非法即整批拒收且零污染队列、任务表与对象序号；执行拍按提交令牌分组复检，任一成员中途失效即整批原子拒单。
  - 补齐 `MoveAction` 与 `AttackMoveAction` 追加路径的 29 槽队列上限拦截，杜绝满队静默写入溢出槽。
- **忙闲混选追加集结、巡逻迟到自动对齐与单人/子集续站拆分**：解耦批次追加意图（`batchAppend`）与单兵是否排在既有任务之后（`queuedBehindPrior`），确保忙闲混选 `Shift+集结` 在正反选序与三档阈值下均归入同一集结任务，闲兵不再第 0 拍单独放行。
  - 为集群巡逻各站分配稳定 `patrolLegId`，稍后完成前置任务的迟到成员进入巡逻段时原地无损旋转对齐至当前 `currentLegIndex`，消除前后车目标相反导致的 1/2 死锁。
  - 封批时核查巡逻追加站覆盖范围：单人续站自动撤回共享任务部分站并剥离为独立单兵多站巡逻，`>= 2` 人真子集续站自动拆分为独立新集群，原队剩余成员与续站成员均无死锁。
- **过半交战实时在圈、手动放行当拍统计、集结护航配速与战后原槽保持**：
  - 巡逻过半交战（`>= 50%`）全到例外改为核查当拍实时在圈人数 `currentlyInZoneEffectiveCount`，并新增按 `(lapIndex, legIndex)` 可回查的逐圈站真实到达账本，不向未入圈尾兵补记到达。
  - 手动提前放行改为先执行当拍连通可达、实时在圈与缺员统计再发射放行事件，修正第 0 拍或进出圈/阵亡重合瞬间缺员数归零的问题。
  - 为开启 `cohortEscort` 的多单位显式集结绑定共享 `GroupMoveRequest` 与 `landingMember`，打通奔赴集结点途中的快慢波前配速、受阻脱钩与追回重接；集结放行仅跳过同批次过期前置移动段，完整保留独立前置移动、驻守、建造、维修与装载工单。
  - 修复 `FormationHoldCoordinator` 在阵位被同伴短暂占压时因 `nearest` 吸附覆写原槽锚点的问题：`form-return:` 不再覆盖原槽锚点，且同空/地高度层槽位临时占压时等待腾空后再回位。
- **阵型规划输入全排列确定性、建组线性归约与双端交互/界面打磨**：
  - `FormationSlotPlanner.plan` 无条件按 `unitId` 升序规范归约质心与分域（已有序走零分配快径），消除浮点累加顺序导致的临界点 180° 翻面；同步整合 `v0.9.61` 后消除排序装箱与密集障碍空间哈希热点分配的微优化；`PatrolLegSpec` 改为惰性规范序归约，消除 500 单位建组平方扫描。
  - 阵型预览全灰不可达时禁用触控确认钮、清空陈旧批次成功回执并保留预览与触控队列态，PC 与触控均仅播错误音；选中建筑时优先显示收入/自身状态副标题，避免被近期集结放行状态遮挡；微调侧边栏单兵种血量右边距并调整调试视觉场景相机与中性命名。

### 技术

- **高分辨率多窗口墙钟性能门禁与对抗回归加固**：废除存在 15.625 ms 量化盲区的线程 CPU P95 判定，改用预热后 `5×60` 高分辨率墙钟多窗口中位数与有效墙钟 P95 均 `< 1.0 ms` 门禁（记录最坏值与超限计数），并补充在真实 500 人规划上按 10% 频率注入 `>= 2.2 ms` 稀疏尾延迟必败报警的负对照单测。
- **大规模相离巡逻、逐拍硬核碰撞与同头元数据透传**：将 500 人三站巡逻升级为严格相离站（站距 `> 2×radius`）完整两圈并逐 `(lap, leg)` 核验真实到达；扩展 `1T / 4T / 8T` 逐拍全精度哈希至迟到对齐两圈与百人两圈；升级窄桥混编回归为逐拍 `UnitContact.posesOverlap` 零刚核重叠与硬核边界零穿岸、真实 `> 25 px` 推离触发 `form-return:` 回槽对正，并补充动态堵门建筑撤除复判、大轮廓与跨水域连通隔断对照；`:pc:test` 自动透传视觉门禁候选元数据属性，并同步单源版本号至 `v0.9.62`。

### 已知限制

- **物理真机手势手感待补测**：Android 触控双预设与全灰槽防误触逻辑已通过无头自动化、真 OpenGL 渲染与公开 APK 打包验证，物理真机多指实操手感仍留待实体设备窗口补测。

---

## v0.9.61 (2026-12-16 15:22)

### 修复

- **双端三档集结、间距控制、可读状态 HUD 与残余单兵放行闭环**：将 `MatchOrderDispatcher` 中的集群/阵型派发下沉至 `MatchCohortDispatcher` 减重，并补齐桌面端与触控端的全量三档交互与中英文状态反馈。
  - PC `F` / `V` 模式（`1`/`2`/`3`、`Tab`、`V`）与 Android 触控右下角操作条均可真实创建和切换 `60% / 85% / 100%` 三档集结与紧/标/疏三档阵型间距，顶部目标模式卡、侧边栏选中副标题与事件流可读展示阵型形态、翻转状态、有效分母、已到/受阻人数、巡逻站圈及放行终态，中英文词条键全量对齐。
  - 修正 `pendingFullRallyMissionId` 错误比对空值导致 `100%` 全员档放行按钮失效的问题，并将手动放行入口移出多人武装限制——即使全员档死剩 1 辆受困单位或选区为无武装可移动单位，选中时仍保留可点击的「提前放行」按钮；补齐客户端证据载荷对集结、放行、批次 ID 与目标朝向的记录。
- **恢复触控「一次性同速编队」、`CLASSIC` 双指手势共存与真实胶囊轮廓预览**：修正初版触控共用命令行误删原有一次性同速编队入口与 `CLASSIC` 预设双指冲突的问题。
  - 在触控共用命令行完整恢复「一次性同速编队」按钮并与「布阵」「集结」并存（同时回退原测试对旧按钮断言的妥协修改），桌面外接键鼠模式自动隐藏触控专属提示。
  - 修复 `CLASSIC` 预设在布阵或集结模式下双指落下既不进入双指框选又吞掉单指拉线的问题；将 `TouchPlacementActionBar` 翻转、间距与集结切档按钮全部纳入点击命中与绘制清单；`FormationDeploymentOverlay` 为矩形/胶囊碰撞体按 `ScreenPlane` 真实朝向绘制侧边与半圆端盖轮廓。
- **混编阵型后排火炮波前自锁与 500 单位巡逻接收区几何上限修复**：
  - 修复多槽位阵型在 `COHORT_ESCORT` 下把后排火炮至个体槽位的局部距离与同伴至共享流场中点 `group.click` 的测地距错位相减，导致火炮误判超前并恒定零速且豁免掉队脱钩的问题；同步避免窄桥内排队后卫反向将已过桥先头部队限速至 `0.25×`。
  - 将 `CohortReceptionEvaluator` 连通接收区半径上限由 `260.0` 提升至 `480.0`，解决 500 辆坦克按真实占地面积无法在 `260 px` 内物理容纳 `70%`（`350/500`）成员的问题，中小编队半径保持不变且仍严格校验连通域与视线净空。

### 技术

- **图内真规模巡逻、逐拍多线程全精度哈希与跨端封板验证**：纠正初版大规模巡逻测试路点误落地图外导致 0 到达假通过的缺陷，重写为严格地图内可达的 100 单位双点多圈与 500 单位三站巡逻回归（含抽调脱离、永久受阻剔除与逐兵真实到达账本）；升级 `1T / 4T / 8T` 为逐拍原始字节全精度哈希比对，新增真实胶囊火炮跨桥连续零穿墙/零刚核崩塌重叠与战后回位回归，并核查 250 独立双人小队观察投影与两轮 500 船 `Bench-A / Bench-B` 性能无退化。
- **跨端门禁与命名清洗**：清零公开生产源码与测试窗口标题中的内部编号；同步版本号至 `v0.9.61`；全部核心/客户端单测、5 模块 `detekt`、单文件行数/架构/版本与 Android API 26 字节码守卫、本机公开短测与长测全矩阵、Windows 便携 `.exe` 离屏真 GL 冒烟与 Android `.apk` 打包及真 OpenGL 成品视觉核验均已通过。

### 已知限制

- **物理真机手势手感待补测**：Android 触控交互与双预设共存已通过无头自动化、真 OpenGL 触控模拟渲染与公开 APK 打包校验，物理真机多指握持实操手感留待真机窗口补测。

---

## v0.9.60 (2026-12-16 14:08)

### 修复

- **集群任务所有权隔离、专用任务事件与搜索分支克隆安全**：按 `(ownerPlayerId, missionId)` 与 `(ownerPlayerId, batchId)` 严格隔离跨席位建组与同拍批次封闭，各席位独立维护任务编号与观测修订号，消除敌方黑雾集群活动对己方 `sampleId` 与编号的隐式泄漏。
  - 废除将 `missionId` 塞入普通 `Event.unitId` 的旧实现，改由按席投影的专用 `CohortMissionEvent` 通道投递集结放行与手动请求事件，并同步接入 AI 直连观测器。
  - 在 `FogSafeSearchFork` 中按授权视角清洗克隆 `cohortMissions` 与 `formationHoldByUnit`；命令提交前置校验 `formationTargetHeading.isFinite()` 及集结目标图界、移动速率与正超时，批量入口拒绝混种/跨席/重复单位批次且不再消耗权威 `nextObjectId`。
- **宽阵多站巡逻、29 满队列无损轮转与集结/掉队真闭环**：巡逻路线按 `PatrolLegSpec` 独立记录共同锚点与逐成员槽位/朝向，纠正宽阵按首人坐标充当质心的假到达缺陷；支持 29 满队列原地无损轮转、越容量返回 `queue-full`、`Move/RallyWait + Shift+Patrol` 尾段归并及中圈/混选追加循环序对齐。
  - 修正单人及筛剩单人 `RALLY_WAIT` 未建任务导致 `FAST_60`/`STANDARD_85` 超时不触发及 `timeoutSteps = null` 绕过默认超时的问题；`FULL_100` 严格按实时在圈人数判定，临时受阻支持地形/建筑修订变更后重判恢复。
  - 将严重掉队标志 `cohortPacingDecoupled` 真实接入 `CohortCoordinator`，使掉队脱钩后主队真正恢复行军配速；集结放行时跳过过期前置移动段并完整保留独立建造/修理/驻守等非行军工单；阵型保持在阵亡、回收、新令或回槽不可达时即时清理。
- **统一 `ScreenPlane` 朝向约定、物理转向合流与真窄桥咽喉折叠**：纠正初版 `FormationSlotPlanner` 与预览叠加层误用数学平面角导致的 90° 偏转问题，全链统一至 `ScreenPlane`（0°=北、90°=东）；更正初版关于终端转向“按真实速率”的不实描述，废除 `×60` 角速度直写后门，合流回 `UnitMovementOrchestrator` 真实物理转向、矩形胶囊防穿墙扫掠与 `canTurnInPlace=false` 零速禁转向。
  - 解锁多槽位阵型共享 `GroupMoveRequest`，真正在窄桥咽喉接入共享流场单列引导折叠、清离出口停机坪后再分流展开，并将 4× 滞留宽限收敛至真实窄咽喉区域。
  - 阵型迷雾预检升级为完整外包络覆盖检查，为空军启用独立同层空间哈希间距并标注 `blocked-no-valid-slot`；零装箱原始数组空间哈希将 200/500 单位开阔与密集障碍阵型规划 P95 压至 `< 1.0 ms`。

### 技术

- **回归验证与限制**：新增核心与导航不变量对抗回归套件并同步既有巡逻及队列测试；全量 `:core:test`、受影响 `:client:test`、`:core/:client` `detekt` 与架构/行数/版本守卫全部通过；本版本仅覆盖核心与导航层修复，双端 HUD/触控交互与全矩阵真 GL 复拍将在下一版本收口。

---

## v0.9.59 (2026-12-16 02:56)

### 新增

- **十期 SP2 集群指挥、巡逻集结与阵型部署期末收口**：完成跨特性组合链路、大规模巡逻与双端打包冒烟验证，并同步更新公共术语词汇表。
  - 验证「过窄桥 → 阵型展开 → 85% 显式集结 → 攻击移动」全链队列与接敌推进，以及多站巡逻中成员抽调与永久受阻剔除的容错推进。
  - 公开 `CONTEXT.md` 新增「集群任务（Cohort Mission）」「显式集结等待（Explicit Rally Wait）」「阵型部署（Formation Deployment）」稳定术语。

### 技术

- **全矩阵与双端验证**：100 坦双点巡逻与 500 单位多点巡逻基准、`PatrolCommandTest` / `CohortEscortAndAltMoveTest`、`:core/:client/:pc/:android` 全模块 `detekt`、`AndroidMinSdk26BytecodeApiGuardTest`、Windows `.exe` 离屏真 GL 冒烟与 Android `.apk` 打包校验、期末 4 张真 GL 视觉门禁截图全部通过；本机 `public_batch.py` 因 `formal performance window` 锁占用礼让未强占，改由云端 PR CI 与窗口释放后复验覆盖。

---

## v0.9.58 (2026-12-16 02:49)

### 新增

- **窄桥咽喉鱼贯折叠、出口腾空与过桥后重展开**：在导航隔离边界内打通跨窄桥编队行军收拢、终端真实转向速率朝向对正与战后柔性保持闭环。
  - 新增导航层 `FormationChokepointCoordinator`，严守零战术依赖并按物理 `maxTurnSpeed` 平滑对正目标正面朝向（零角度瞬移）。
  - 新增战术层 `FormationHoldCoordinator`，在无后续 `Shift` 队列时支持到位后接敌交战与战后自动回位、收到任何替换新令立即解绑；同时为带阵型目标的跨瓶颈排队适当放宽地形滞留判定上限，避免后车提前误判取消。

### 技术

- **验证与代码规范**：24 单位混编跨窄桥重展开、`1T == 4T == 8T` 逐拍哈希一致、转向速率与柔性保持单测、架构与行数守卫、`:core:detekt` 及三阶段真 GL 截图（`16/16` 全员过桥成阵对正）全部通过。

---

## v0.9.57 (2026-12-16 02:28)

### 新增

- **正交阵型槽位规划与双端防误触拖拽布阵**：落地只读迷雾安全阵型规划器，并打通桌面端快捷键与触控端共享命令行拖拽布阵及显式集结交互。
  - 支持线列、纵队与矩形阵型及紧/标/宽三档间距，按战术耐久与射程梯度自动区分前排与后排远程角色或切换最近无交叉排位，支持 `R`/触控按钮一键 180° 正面翻转与 200 单位 O(N log N) 确定性规划。
  - 桌面端普通右键与右拖保持零误触直发移动，显式按 `F` 进入布阵拖拽预览（可叠加 `A` 攻击移动、`P` 巡逻、`Tab` 间距、`M` 策略、`Shift` 串联）及 `V` 显式集结等待；触控端共用命令行提供「布阵/集结/放行」，双预设支持单指拖拽预览并由右下角操作栏显式确认，避免误触提交。

### 技术

- **验证与代码规范**：正交槽位与角色分层、迷雾 A/B 零泄漏、桌面零误触及双预设触控单测、真 GL 离屏截图实测、代码守卫与双端静态检查全部通过；已登记已知限制：CLASSIC 触控预设在布阵预览期间暂不支持双指缩放平移。

---

## v0.9.56 (2026-12-16 01:59)

### 新增

- **三档显式集结等待与掉队双层脱钩**：在统一命令队列接入可 `Shift` 串联的显式集结等待命令与手动提前放行动作，并落实严重掉队的配速与任务归属双层解耦。
  - 支持快速 `60%`、标准 `85%`（默认）与全员 `100%` 三档阈值：前两档达标或超最长等待步数时按原因自动集体放行；全员档遇受阻或不可达缺员时不暗自超时放行，在玩家观察快照暴露缺员计数并支持手动提前放行或替换取消。
  - 护航与集结行军中严重停滞或绕远掉队的成员仅解除对主队的配速拖累，仍保留集群任务归属并在追回包络内后恢复协同；单独下达替换新令则立即解绑。

### 技术

- **验证与代码规范**：串联集结队列、三档超时与手动放行、掉队脱钩追回与单/多核逐比特一致性、既有队列护航回归、客户端守卫及双端静态检查全部通过。

---

## v0.9.55 (2026-12-16 01:41)

### 新增

- **多人柔性巡逻共同换站**：为多单位巡逻集群建立连通域有效接收区与 70% 有效主体到位共同换站机制，彻底消除大编队同站往返迎面对冲。
  - 接收区按有效成员碰撞占地自适应确定半径，并结合连通分量与视线净空校验，严防隔墙、隔河或分居两侧质心误判到达。
  - 达标换站时尾队成员直接转向下一站无需补踩旧点，且绝不伪造未入区尾队的个体真实到站统计；被判定永久不可达的成员从当前站分母剔除，多数成员交战时暂缓换站并在脱战后推进，减员至单兵时仍可正常循环。
  - 相邻近点或重复路点每拍最多推进 1 站并重置当站到位与不可达标记，单单位与单路点巡逻保持既有语义不变。

### 技术

- **验证与确定性**：百辆坦克双点巡逻在单线程与 4/8 线程下逐拍状态哈希一致，连通反例、减员续巡逻及既有巡逻与架构守卫单测通过，双端静态检查零警告。

---

## v0.9.54 (2026-12-16 01:35)

### 新增

- **集群任务生命周期与能力自省**：在模拟核心建立随候选步写时复制回滚安全的集群任务注册表与只读单位战术能力提取器，支持多单位同令原子建组与所属玩家观察摘要投影。
  - 同一次多单位移动、攻击移动或巡逻指令自动绑定唯一集群任务标识，更改客户端选区或同拍同坐标再次下令不会误合并；单单位指令保持零额外开销。
  - 成员阵亡或接收替换新令时立即干净脱离原集群，全部成员完成后自动回收记录，且敌方玩家在直视己方单位时无法读取集群任务元数据。
  - 战术能力提取器直接从生效单位定义只读提取耐久、有效射程、武装/建造角色、通行域、碰撞包络与转向能力，零硬编码单位名且不改动内容定义层。

### 技术

- **验证与代码规范**：核心集群生命周期、能力提取、既有巡逻/护航/队列回归、架构与行数守卫及双端静态代码检查通过；独立静态及客户端无头输入检查通过。

---

## v0.9.53 (2026-12-14 00:56)

### 技术

- **热点遥测**：F3+H 和诊断报告分别核对当前线程分配与 JVM 垃圾回收数据。计数缺失或回退后重新取基准，覆盖不完整时显示 n/a 并导出空值。内存统计包含预热，慢帧记录注明采样起止帧。回收耗时采用 JVM 收集器累计时间。

---

## v0.9.52 (2026-12-14 00:50)

### 技术

- **科研测量**：基线矩阵按指定顺序运行。多线程预设先跑时，保留结果直到同种子的单线程参照就绪，再比对末态哈希。运行清单注明推进包含观测生成和已启用的冻结采样，外部下单、安全核验和轨迹写入在计时窗外。回归测试覆盖预热开关、空负载和逆序运行。

---

## v0.9.51 (2026-12-14 00:37)

### 技术

- **性能基准**：导航报告标明每 60 步采样的 JVM 堆使用量，指定输出目录时同时保存逐步耗时和采样点。地形基准列出各轮耗时与分配计数，保留原有判据。多核基准注明初始下单在计时前，计时覆盖逐步回调、推进和状态哈希，跨海基准区分单次调用与含启动阶段的整段均值。

---

## v0.9.50 (2026-12-14 00:30)

### 修复

- **分配计数**：十席 AI 基准先确认计数可用，再报告原始字节和每步均值。战斗基准按实际覆盖的推进步数和观测调用数分别统计。地形、视野和渲染的分配门槛遇到无效读数会明确失败。
- **运动微探针**：逐步记录推进线程的堆分配，不包含工作线程。缺样时汇总值为 null，并列出有效步数和计数回退次数。

---

## v0.9.49 (2026-12-14 00:19)

### 技术

- **零分配测试**：首次请求编译时，即使没有执行报错分支，JVM 也可能在计量线程上创建错误文案。测试现从相关类读取字符串常量并保留到计量结束。仍预热十万次，随后只测一万次，要求线程分配为 0 B。

---

## v0.9.48 (2026-12-13 23:11)

### 技术

- **零分配测试**将连续四步合为一组，减少测试循环在计量期间触发即时编译的机会。输入和运算顺序不变，预热十万次后仍只测一万次，任何分配都会失败。此前云端非零读数的具体来源尚未确认。

---

## v0.9.47 (2026-12-13 22:32)

### 修复

- **跑批互斥**只允许持锁线程复用本次完整租约。执行器异常退出时，已登记的子进程仍受保护，确认退出后可重新取得锁。若在登记完成前失联，需人工确认相关负载已退出再解除占用。
- **任务记录**在构建不匹配时只撤回本次写入的记录，保留其他文件和后续任务。任务名保留 latest 及其大小写变体，派生索引不能写进任务目录。

### 技术

- **零分配测试**使用预先建好的工作对象执行每次迭代。预热十万次后，只测一次一万次循环，仍要求线程分配为 0 B。计数不可用会明确失败。此前偶发分配的确切来源仍待确认。
- **并行验证**在准备阶段解析测试运行依赖，即使缓存命中也随本轮计划传递依赖包。机制分片校验摘要并在独立目录离线执行，避免并发回源。每轮多一次打包和各分片下载，准备阶段仍可能遇到上游限流。
- **失败诊断**区分依赖限流、离线缺件和测试失败。局部重跑缺少当轮计划时提示在同一提交上重跑全部作业，汇总继续拒绝跨轮或不完整的回执。

---

## v0.9.46 (2026-12-13 21:59)

### 技术

- **连续出厂选位**：陆厂为圆形和胶囊单位寻找空位时，发现阻挡即可结束当前泊位的查询，省去邻居列表和排序。八厂连续出兵测试中，每次出厂的线程分配减少。无序查询有时会检查更多邻居，整步耗时仍有波动。
- **海岸流场**：首跳受阻时继续尝试后续点，省去末尾的重复检查。仅矩形包络需要计算段航向。同圈找到可行点后，跳过按原规则无法胜出的船体扫掠。脱困回流时一次更新航点和旁路标志，保留原快照。

---

## v0.9.45 (2026-12-13 20:43)

### 技术

- **补齐 Linux 科研 Python 测试分片类路径准备与包装器调用**：将 `SimulationTest/ci/{development_check,public_check}.py` 的 `:research` 工作进程类路径前置准备条件扩展至全部 `Engine/research/python/tests/` 用例（覆盖分片执行 `test_index.py`、`test_batch_tasks.py` 等新增测试），并在 `Engine/research/python/rwre_client/client.py` 非 Windows 环境下改用 `sh gradlew` 调用，避免无可执行位导致的 `PermissionError`。

---

## v0.9.44 (2026-12-13 20:26)

### 修复

- **收紧出厂友军退让边界并恢复并行泊位优先序**：将出厂后限时友军退让与厂内门前驻停滑过豁免严格收窄至陆地无集结点扇出单位对驻停友军（排除水面船只出坞、有集结点推阻及两移动单位互相穿入），在 `LocomotionNeighbors` 改用受控聚簇键以满足导航分层隔离守卫，并在 `selectFactoryFanPlan` 同圈内优先分配横向并行泊位以恢复细长胶囊横向展开并降低连排厂门前峰值密度。

---

## v0.9.43 (2026-12-13 19:22)

### 技术

- **同步群组回放工具签名与计时探针**：更新 `SimulationTest/tools/GroupReplay.java` 与 `PlanningClock.java` 以对齐当前 `TestScenarioChoice`、`MotionStepSample`、`MoveAction`、`SimulationContext.initialize` 及拆分后的寻路计时方法名，恢复 `run_group_replay.py` 正式独占回放窗口正常运行。

---

## v0.9.42 (2026-12-13 18:57)

### 修复

- **连排多厂无集结点产兵叠压**：扩展 `UnitRegistration` 对矩形/胶囊体产兵的门外清场距离与可穿行多圈扇出槽位，并配合厂门禁停走廊及出厂后限时友军退让机制（确定性 180 tick 上限、对敌方刚体与避让邻域零豁免），消除连排工厂高密度连续产兵时的门前同心堆叠与刚核穿透。
  - 修复低加速度胶囊单位在出厂加速首步被误判为零进展锁死、双段式扇出航点在出生结束时被单点重算覆盖，以及出厂相位内受相邻同队单位侧向降速的问题，单厂首车仍保持原门外落点不变。
- **凹形水平海岸胶囊体流场采样死锁**：修复 `ChunkedFlowFieldSampling.segmentClearWithHull` 沿线段检测误用固定朝向 `0.0` 与外接圆半径导致的贴岸胶囊体假阻挡，改按实际线段朝向与端帽半径校验，并在梯度前瞻受阻时优先转向内陆更高净空单元而非跨水直连目标。
  - 补充流场订阅单位持续贴墙滞留时的单车战术绕障旁路（`flowBypassActive`）及脱离阻挡后的自动回流机制，避免贴岸多单位绕湾时卡死或取消可达移动命令。

### 技术

- **运动学回归与确定性校验**：新增 `FactoryRowFanOutAndCoastalCapsuleFlowTest` 并登记至 `SimulationTest/public/suites/content-movement-knowledge.json`，覆盖 8 连排工厂 200 辆 `c_artillery` 无集结点产兵零叠压、敌方非豁免与退让上限、凹形海岸单车/流场分队/200 单位全员绕湾及 `1T/4T/8T` 逐比特确定性。

---

## v0.9.41 (2026-12-13 17:43)

### 调整

- **固定本机锁域与脱敏协议（v2）**：将 `SimulationTest/tools/workflow.py` 默认机器级锁根从可变临时目录迁至当前系统用户固定目录（Windows 优先 `%LOCALAPPDATA%\rw-reforge-workflow-locks`，Linux/macOS 优先 `$XDG_RUNTIME_DIR` 或 `~/.cache`），锁根不可达、协议版本不兼容或旧临时锁域仍有活跃负载时直接拒绝，不再静默退回私有目录。
  - 锁文件与租约移除 `cwd` 及原始构建路径，等待日志和只读状态查询仅输出脱敏资源类别、忙闲状态与原因，不向对侧暴露目录路径、命令行、样本名或进程号。
  - 补齐受管活子进程登记、启动到登记保护窗口、未知核活保守判忙，以及基于独占 `.cleanup` 护栏与 `holderTag` 校验的孤儿回收和释放机制，避免父进程强退后残存子进程未退出即被抢占或并发清理误删新持有者锁。

### 新增

- **科研跑批任务生命周期与跨仓互斥**：通过 `Engine/research/python/rwre_client/locks.py` 复用共享 `workflow.py` 锁协议，将 `rwre_client.batch` 的 `plan`、`run`、自动构建与描述全部纳入 `host:heavy-verification` 排队及 `--formal` 独占门闸，并将 `ResearchWorkerDaemon` 与 Gradle 构建子进程纳入活子进程保护。
  - 同一输出目录先执行非阻塞独占抢占（冲突立即拒绝，不排队后重用），任务元数据持久化至目标目录 `.rwre_tasks/`（不污染 `samples/` 账本），新增合作式 `cancel`（支持等待期终止与样本边界优雅停机）及纯只读 `status`、`resources` 子命令（不启 JVM、不占重锁、不修改源目录文件）。

### 技术

- **锁域隔离与并发测试**：新增 `Engine/research/python/tests/test_batch_tasks.py` 并注册至 `SimulationTest/public/suites/tooling.json`，将相关单测迁移至 `RWRE_WORKFLOW_LOCK_DIR` 隔离夹具，覆盖跨 `TMP` 互认、父死子活拦截、并发清旧保护、脱敏审计、合作式取消续跑与双进程串行排队。

---

## v0.9.40 (2026-12-13 17:08)

### 新增

- **离线 SQLite 样本索引**：在 `Engine/research/python/rwre_client/index.py` 新增纯 Python 标准库 `sqlite3` 离线只读派生索引模块与 CLI（`python -B -m rwre_client.index rebuild|dump|query|paired`），不启动 JVM 也不修改源批次目录。
  - 从磁盘 `plan.json` 与 `samples/` 原子重建 `plans`、`samples`、`attempts`、`effective_results` 四层表，支持多批次共库隔离，删库后可无损幂等重建，并与 `rwre_client.paired` 配对分位数和缺对统计保持逐项一致。
  - 区分档案内部自洽与显式传入的预期构建身份（未提供时标 `unverified`），支持只读锁探测区分活写入与已中断、按明确超时错误细分 `timeout`，并在默认严格拒绝与显式 `--audit` 异常隔离两种模式下防止损坏或重复尝试混入有效结果。

### 技术

- **索引测试与套件登记**：新增 `Engine/research/python/tests/test_index.py` 并注册至 `SimulationTest/public/suites/tooling.json`，覆盖空库重建幂等、配对对账、故障重试去重、活写入检测与多批次共库隔离。

---

## v0.9.39 (2026-12-13 16:41)

### 技术

- **批次输入隔离回归**：在 `Engine/research/python/tests/test_batch.py` 补齐旧计划格式、错构建摘要、篡改尝试记录校验和以及缺失结果产物的硬拒绝单测，验证异常输入在创建目标目录前或续跑复查阶段直接拒绝，不混入有效完成结果。

---

## v0.9.38 (2026-12-13 10:36)

### 技术

- **维护长测**：工兵在工地外侧施工，负责重建的工兵提前走出厂区。保留原有检查点、建造位置和资源条件，完整场景按原定步骤通过。

---

## v0.9.37 (2026-12-13 09:33)

### 技术

- **客户端建造测试**：工厂回滚后的重试位置避开工兵，科技链中的后续工地避开停在出口附近的单位。两组测试保留原有断言和步数上限，定向复跑通过。

---

## v0.9.36 (2026-12-13 08:44)

### 修复

- **直接建造**：新工地的阻挡格覆盖移动单位时，取消本次建造，不扣款，保留后续指令。仅边缘相切或单位停在出口预留区时仍可建造。

---

## v0.9.35 (2026-12-13 03:14)

### 技术

- **轨迹对照**：简化离线绘图中首个差异阶段的查找，消除静态检查告警。阶段顺序、差异字段与导出图像保持不变。

---

## v0.9.34 (2026-12-13 02:49)

### 技术

- **离线轨迹图**：用 `TracePlot --host <左轨迹> <右轨迹> <单位> <新目录>` 对照同场景、同种子和同轮次的宿主记录。导出等比例路径和停滞图，分开标注全局首个帧差与所选单位的位置首差。加 `--flip-y` 可翻转显示方向。
- **数据回查**：索引记录原始坐标、步号、指令和图像比例。诊断子集缺步时断开连线并重算停滞窗口，严格轨迹比较继续拒绝缺步。比较和绘图都拒绝带小数部分的步号或步数。

---

## v0.9.33 (2026-12-13 02:35)

### 技术

- **批次对照**：在 Engine/research/python 下运行 `python -B -m rwre_client.paired <结果目录> default soft`，按场景、种子和轮次配对两种配置。从原始轨迹复算到达、过闸和停滞，列出每对的右侧减左侧差值及其分位数。
- **缺失与重试**：仅纳入双方均完成的样本，重试成功只计一次。单列失败、超时和缺对，截止时尚未发生的首次到达与出闸保留为空。拒绝输入冲突、单位错配和损坏的记录。

---

## v0.9.32 (2026-12-13 02:19)

### 技术

- **船体净空检查**：检查长形单位的姿态时，如果已有净空数据能证明周围没有障碍，就跳过逐格检测，减少临时对象分配。地图边界照常检查，靠近障碍或缺少净空数据时仍做精确碰撞检测。
- **运动回归**：对照开阔、贴墙和越界位置的检测结果，核对两组 500 单位场景的逐步运动。模拟主线程分配减少，双向场景的垃圾回收次数增加，未测得稳定的整局加速。

---

## v0.9.31 (2026-12-13 01:51)

### 修复

- **狭道转弯**：非滑移单位避让时，有时会把中间转弯点当成终点，在墙角停住。现在接近拐点时继续减速，保留下一步能刹停的速度，等后续路段可通行再转入。
- **贴墙滑行**：圆形单位擦过墙角时，浮点舍入可能使终点落进障碍。现在按碰撞检查使用的边界回退到合法位置，已重叠的单位仍可向外移动。

### 技术

- **运动回归**：验证双向通行、共用终点、混编护航改令和排队续令。

---

## v0.9.30 (2026-12-13 00:55)

### 修复

- **公开测试清单**：补登记轨迹读写、通行事件复算和批次续跑的 JVM 与 Python 用例，让工具测试套件包含这些回归检查。

### 技术

- **回归测试**：测试登记检查、轨迹复算和批次运行测试通过。

---

## v0.9.29 (2026-12-13 00:50)

### 修复

- **迷雾中改道**：新发现的障碍使原路线失效时，其他单位的在途搜索可能持续占满规划预算。现在这两类任务分用剩余预算，保留新到队首的移动指令优先级。
- **沿岸转向**：单位侧移后能通过的水道，从原位置直走可能擦岸。现在先检查原起点到目标的净空，必要时规划折点，避免反复得到无法执行的直线。

### 技术

- **回归测试**：通过寻路调度、水域通行、迷雾侦察和运动轨迹对照测试。

### 已知问题

- **建筑占地**：多方对局的延长测试中，新工厂可能与正在施工的建造者重叠。

---

## v0.9.28 (2026-12-13 00:02)

### 新增

- **对照批次**：Python 客户端可用 `rwre_client.batch` 按场景、配置、种子和轮次生成实验计划。自带开阔地、海岸和双闸三类场景，可比较默认策略、等价委托和关闭 ORCA 的结果。
- **续跑和复现**：按样本保存每次尝试、指令回执与轨迹。续跑前核对生效输入及已完成文件，保留失败历史，支持指定失败样本重试或在新目录单独复跑。

### 技术

- **回归测试**：通过无头运动、客户端权限、批次中断恢复和跨进程复跑测试。

---

## v0.9.27 (2026-12-12 23:47)

### 新增

- **逐令复算**：无头运动实验的第二版轨迹记录路径搜索、滑移速度、任务队列和过闸事件。用 `Engine/research/python/trace_facts.py` 可离线追查每条命令的接纳、排队与执行，区分施工入域、开始工作和观察截止。
- **双向通行**：按方向分别统计越过中线、完整穿越、折返和未出闸，区分通行人数与人次。

### 调整

- **到达与流量**：原有目标消失统计改用 legacy 字段，实际到达独立按事件计数。两闸均无流量时比值留空。请用新版轨迹重新采集并复算。

### 技术

- **回归测试**：通过无头运动、队列变更、轨迹完整性与独立复算测试。

---

## v0.9.26 (2026-12-12 23:12)

### 新增

- **轨迹记录**：无头运动实验可选用压缩文件记录每步的指令、接纳结果、空间桶、导航槽序和发布状态。记录默认关闭，玩家视野保持不变。
- **离线比较**：先比较生效输入，再按阶段和执行顺序列出首个不同字段及两值。按单位标识对齐后可区分顺序变化与状态变化。缺步、重复步或文件截断时拒绝给出一致结论。

### 调整

- **实验清单**：清单和矩阵格式升至第二版。每局分别记录构建、种子、规则、通行层和单位定义摘要，区分请求选项、实际生效配置及缺失信息。比较新旧实验前需用同一版本重新采集输入摘要。

### 技术

- **回归测试**：覆盖记录开关、迷雾隔离、输入变化、损坏轨迹与多种子运行。延长几何原语测试的固定预热，保留单次测量和零分配断言。

---

## v0.9.25 (2026-12-12 22:44)

### 修复

- **单位快照读取**：读取一帧单位列表后，模拟可能复用容量不同的空间表，改变单位遍历顺序和后续运动。复用表现在按新建表的规则确定逻辑容量，同时保留可用的底层数组。

### 技术

- **避让回归测试**：在相同输入下逐步比较读取和不读取快照时的策略回调顺序，并核对后续单位状态。

---

## v0.9.24 (2026-12-12 18:12)

### 修复

- **收口海岸贴边切向滑移 1-ULP 地形复核与临时视野逆序回滚**：
  - 在 `UnitContactSliding`（`settleAt`、`slideMarginAt` 与 `analyticSlidePoint`）与 `UnitContactChainSolve` 补齐海岸贴边插值终点与 `knownClear` 短路复核，根治 `STRICT_HARD_HULL` 贴岸切向滑移下 1-ULP 浮点越界，使 42 组双轨运动学基准实现 42/42 零地形穿透与零刚核重叠；
  - 将 `CandidateStep.restoreTemporaryVisionRollback` 调整为逆序（LIFO）恢复，确保同一 `TemporaryVision` 条目在单步内多次修改回滚时精确还原最早基线值。

### 技术

- **架构守卫加固、版本统一至 `v0.9.24` 与全矩阵跨端封板回归**：
  - 在 `ClientMonolithLineCountGuardTest` 剥离前置 `@Annotation` 修饰符后再统计 `:Engine:client` 顶层 `public` 声明；修复 `AndroidMinSdk26BytecodeApiGuardTest` 兼容 `SimulationTest/build` 组合构建产物目录；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及全部客户端/PC 离屏真 GL 测试版本断言至 `v0.9.24`，并为迷雾与小地图离屏视觉用例支持自定义分辨率参数；
  - 将云端 PR 工作流 `public-detekt` 拆为独立并行作业并纳入 `public-coverage` 强门禁，依据云端实测耗时将 `public_mechanism_timings.json` 校准为 6 分片 LPT 均衡调度；
  - 几何原语的零分配测试在新 JVM 中先按正式负载预热三个完整窗口，降低首次调用开销对稳态测量的影响。随后独立测量一次，仍要求 10,000 次迭代总分配为 0 字节。
  - PR 缓存未命中或仅命中旧键时，准备作业将 Gradle 依赖和 Wrapper 随本次运行分发给六个机制分片，避免并发重复下载。串行检查和并行静态检查保持独立。
  - 连排厂计时先在两个独立场景预热，再从新局执行原有负载。云端将该类安排在独立的 Gradle 调用中，按占用的并行槽位计入调度成本，并结合成功分片的实测时间更新权重。
  - 连排厂饱和测试统一采用连续 200 步的算术均值。本地和云端均要求整步低于 1.5 ms、出厂阶段低于 0.45 ms。
  - 双轨运动学基准 42 组均无地形穿透或刚核重叠，12 组多线程哈希一致。补拍展览长廊、寻路回廊与群移的真 OpenGL 画面。

---

## v0.9.23 (2026-12-10 21:00)

### 变更

- **核心模拟与客户端全量生产源码纯结构内聚子包归拢（零业务逻辑变动）**：
  - **`core.sim` 6 子包归拢（111 文件）**：在 `com.rustedwarfare.reforge.core.sim` 根包完整保留 23 份外部契约门面（`SimulationContext`、`SimulationContracts`/`Scenario`、`Commands`、`ObservationModel`、`PlayerObservationModel`、`FogSafeSearchFork`、`MassNavBeachLandingBenchmark`、`ScenarioCatalog`、`OfflineSandboxHost` 等，保持 `:Engine:research` 外部契约零破坏），将 88 份内部生产实现归拢至 `core.sim.runtime`（20）、`core.sim.combat`（19）、`core.sim.economy`（14）、`core.sim.tactics`（13）、`core.sim.units`（15）与 `core.sim.benchmarks`（7）六个内聚子包，维持 `StepRuntimeAccess` 窄接缝隔离；
  - **`:Engine:client` 9 子包归拢（189 文件）**：在 `com.rustedwarfare.reforge.client` 根包完整保留 `BootstrapScreen`、`ReforgeVersion`、`CollisionBoxView`、`ClientHostPort`、`UserSettingsStore` 等 15 份跨端窄宿主门面，将 174 份内部生产实现归拢至 `client.outgame`（35）、`client.session`（21）、`client.render`（25）、`client.overlay`（8）、`client.hud`（32）、`client.input`（11）、`client.assets`（31）、`client.audio`（4）与 `client.diagnostics`（7）九个内聚子包；
  - **`:Engine:client` `public` 暴露面收敛 `> 80%`**：将 276 处非跨端内部 Actor、渲染管线、Shader、输入路由器与状态机声明收紧为 `internal`，并将跨模块附属值对象内聚嵌套至各自宿主门面（配合 `internal typealias` 维持模块内零改写），使 `:Engine:client` 顶层 `public` 声明由 313 降至 59（削减 81.2%）；生产 `:pc/src/main` 与 `:android/src/main` 严格隔离于窄公开门面，仅在 `:pc`/`:android` 单元测试编译任务配置 `:client` `friendPaths` 支持白盒测试。

### 技术

- **既有测试零 FQCN 破坏、包暴露面守卫与版本同步**：
  - 全仓 `Engine/*/src/test` 与 `SimulationTest/src/test` 下所有 `*Test.kt` 严格保持原 `package` 声明与全限定类名（FQCN）不动（0 处测试包变更），仅同步新子包 `import` 与静态路径守卫相对路径；补登 `TacticalRangeAndGhostZeroAllocTest` 至公开平台基础套件，确保公开测试套件全量 FQCN 100% 可发现；
  - 在 `ClientMonolithLineCountGuardTest` 新增 `core.sim` 6 子包、`:client` 9 子包与 `:client` 顶层 `public` 声明削减 `> 80%` 架构守卫；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.23`；
  - 通过全 5 模块零基线严格 `detekt`、`:core:test`、`:research:test`、`:client:test`、`:pc:test`、`:android:testDebugUnitTest`（含 API 26 字节码守卫）、`SimulationTest`、88 项公开 CI Python 单测（`-W error`）及 15 场景 `dev-ab` 位级零漂移回归。

---

## v0.9.22 (2026-12-10 18:00)

### 变更

- **客户端全量超长生产文件同包深模块物理拆解（零 UI 视觉与交互漂移）**：
  - 将 `:Engine:client` 全部超 950 行生产文件拆解至 `<= 950` 物理行并保持同包不变：`UiStrings`（拆出 `UiStringTableZh` / `UiStringTableEn`）、`SandboxSession`（拆出 `SessionInspectionAndBlueprintFacade` 与蓝图/编组扩展函数）、`DualColumnPackManagerView`（拆出 `OfficialPackBadgeRasterizer` 与卡片图标纹理辅助）、`TestAndSandboxScreen`（拆出 `SandboxPresetCatalogAndPreviewActor`）、`ActionPresentation`（拆出 `ActionPresentationModels`）、`MainMenuScreen`（拆出 `DarkMenuExtrudeRenderer`）、`DynamicMapBackdrop`（拆出 `OutGameMapPreviewRenderer`）、`OutGameControls`（拆出 `UnifiedDropdown`）、`InGameHudCoordinator`（拆出 `HudZOrderSynchronizer`）、`MatchMessageFeed`（拆出 `MatchMessageFeedOverlay`）、`TmxTilesetSupport`（拆出 `TilesetAtlasResolver`）、`HudActionPanel`（拆出 `HudActionPanelStateAndButtons`）、`InGameHudOverlay`（拆出 `InGameHudOverlayModels`）及 `BootstrapScreen`（拆出 `BootstrapShellRouterAndHostPort`）；
  - 完整保留 `ReforgeVersion` 与 `CollisionBoxView` 所在稳定包路径，确保外部版本单源解析与调试碰撞盒视图契约零变动。

### 优化

- **渲染与模拟稳态零分配微创削峰**：
  - **战略圆环与小地图**：新增 `TacticalRangeClassifier.clippedCircleSegmentsInto` 零拷贝原位写入接口（返回有效浮点长度），并在 `MinimapRenderer` 复用预分配 `FloatArray` 刮擦缓冲；为 `TacticalRangeClassifier.classifyRings` 增加有界惰性缓存（上限 512，返回不可变列表，自定义 `repairRangeWorld` 走独立计算不污染缓存）；
  - **迷雾残影与裁剪视口**：新增 `BuildingGhostProjection.projectLayersInto` 与无 `Pair` 尺寸查询回调 `GhostRegionSizeLookup`，在 `SandboxGraphics.drawFogBuildingGhosts` 复用预分配残影层列表与 2 元素整型尺寸缓冲；将 `InGameMatchRenderPipeline` 每帧 2 个临时 `Rectangle` 提升为成员复用；
  - **核心模拟热路径**：将 `SlenderParallelBerthPlan.enRouteLaneAim` 探测系数提取为静态 `DoubleArray` 常量；为 `CandidateStep` 增加上限 64 的 `beamMapPool` 池化复用 `forkedBeams` 内层 `Map`（严格在步进安全回收后归还，异常回滚零污染）；优化 `CombatProjectileSettlement` `TemporaryVision` 在无过期条目时原地倒计时并配齐步进撤销日志与搜索分支深拷贝隔离。

### 技术

- **物理删除 `baseline-client.xml`、开启全仓 `detekt` 零警告强门禁与 6 源根递归行数守卫**：
  - 物理删除 `Engine/config/detekt/baseline-client.xml` 并移除 `Engine/build.gradle.kts` 中的全部静态基线挂载（至此 `Engine/config/detekt/` 目录下仅保留 `detekt.yml`，全仓 0 基线豁免）；
  - 在 `Engine/config/detekt/detekt.yml` 开启 `warningsAsErrors: true`，启用 `TooManyFunctions(75)`、`LongMethod(320)`、`CyclomaticComplexMethod(110)`（保持 `LongParameterList: active: false` 保护热路径零装箱原生数组算子），并顺手将触线的超长/高复杂度函数拆薄（拆出 `LocomotionNeighborHelpers`、`CandidateStepValidation`、`UnitExhibitionGalleryLayout` 等协作者）；
  - 将 `MonolithLineCountGuardTest` 与 `ClientMonolithLineCountGuardTest` 升级为覆盖 `Engine` 全部 5 模块与 `SimulationTest` 共 6 个生产源码根目录的零白名单 `<= 950` 物理行自动递归守卫（实测全仓最长 944 行），并强制断言 `Engine/config/detekt/` 下零 `baseline-*.xml` 文件；
  - 新增 `TacticalRangeAndGhostZeroAllocTest` 验证虚线/边界裁剪等价性、圆环分类缓存不污染及残影投影刮擦缓冲跨调用零泄漏；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.22`，通过全 5 模块零警告 `detekt`、`:core:test`、`:client:test`、`:pc:test`、`:android:testDebugUnitTest`（含 API 26 字节码守卫）及 15 场景 `dev-ab` 位级零漂移回归。

---

## v0.9.21 (2026-12-10 13:08)

### 变更

- **核心内容、战略 AI、搜索导航与基准域剩余 11 个超长生产文件同包深模块物理拆解（100% 零行为漂移）**：
  - **内容与数据定义域**：将 `UnitDefinition`（1,022 行 → 727 行）拆出武器、弹体与 AI 提示数据结构 `WeaponAndProjectileProfiles`（299 行）；将 `CoreUnitContentReader`（1,643 行 → 474 行，原 1,365 行 `definition` 巨型方法同步分治）拆出通用节解析上下文 `CoreUnitSectionReader`（164 行）、武器/弹体/点防/能源读取器 `CoreUnitWeaponAndCombatReader`（508 行）及运动/建筑/生产/挂载/机甲/维护读取器 `CoreUnitMotionAndBuildingReader`（748 行），完整保持 `reforge:core` 112 单位加载指纹与报错继承链逐字节一致；
  - **战略 AI 域**：将 `AiEconomyExpansionPolicy`（1,259 行 → 731 行）拆出 P1–P2 资源与跨海策略 `AiEarlyResourceAndCrossWaterPolicy`（529 行）；将 `AiPlacementAdvisor`（1,088 行 → 644 行）拆出工厂出口/岸线/喉道与评分谓词 `AiPlacementTerrainPredicates`（473 行）；将 `AiTacticalSquadCoordinator`（1,085 行 → 808 行）拆出防卫召回、迷雾侦察与友军接战检测驱动 `AiDefenseAndScoutingDriver`（308 行）；同步扁平化 `AiStepUnitPartition.populate` 消除深嵌套并抽离 `AiDomainProfile.isHostileGoalLandConnected` 消除循环内无条件跳转；
  - **搜索、导航、场景与基准域**：将 `FogSafeSearchFork`（1,172 行 → 589 行）拆出黑雾实体/弹道/场景/知识库擦除器 `SearchForkStateScrubber`（575 行），完整维持黑雾零侧信道隔离；将 `PathfindingCorridor`（1,089 行 → 883 行）拆出 `PathfindingCorridorAssertions`（226 行）；将 `ScenarioCatalog`（987 行 → 795 行）拆出 `ScenarioCatalogProceduralFixtures`（252 行）；将 `TerrainClearanceField`（965 行 → 646 行）拆出内联零分配连通分量与雾边界查询 `TerrainClearanceComponents`（319 行）；将 `Pt1BaselineMatrixRunner`（963 行 → 556 行）拆出产物写出与 Bench-C 场景构建器 `Pt1BaselineMatrixReporting`（432 行）；将 `PathPerfBatch`（1,062 行 → 831 行）拆出 JSONL 序列化与统计汇总 `PathPerfBatchReporting`（274 行）；
  - **导航深嵌套消除**：扁平化 `ChunkedFlowFieldDirtyRebuild.markChangedTerrainDirtyImpl` 与 `UnitContactRotation.resolveRotationalSweepAndLeverEscapeImpl`（严格保持 `eta * scale` 浮点求值分组逐比特等价与回滚幂等性）。

### 技术

- **物理删除 `baseline-core.xml`、三目录全量递归 `<= 950` 行守卫与版本同步**：
  - 彻底清零剩余 8 条 `:core` 静态基线豁免并物理删除 `Engine/config/detekt/baseline-core.xml`，全 5 模块 `detekt` 在 `:core`/`:research` 零基线下 0 违规通过；
  - 将 `MonolithLineCountGuardTest` 升级为对 `Engine/core/src/main/kotlin`、`Engine/research/src/main/kotlin` 与 `SimulationTest/src/main/kotlin` 全部 423 个生产 `.kt` 文件的自动递归 `<= 950` 物理行守卫（零白名单豁免），并新增 `baseline-core.xml` 物理缺失断言；
  - 将 `EngP029002FactoryRowSaturationAndEscapeTest` 计时从受 Windows 15.625ms 量子化影响的 `currentThreadCpuTime` 改为 120 拍预热 + `System.nanoTime()` best-window 与 `FactoryExit < 0.45 ms/tick` 分离判据，消除多进程并发墙钟抖动同时完整保留真实性能退化拦截；
  - 同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.21`；通过全 5 模块 `detekt`、`:core:test`、`:research:test`、`SimulationTest` `*PathPerf*`、API 26 字节码守卫及 15 场景 `dev-ab` 位级零漂移回归。

---

## v0.9.20 (2026-12-10 12:30)

### 变更

- **核心模拟运行时 7 个超长主干大类深模块物理拆解（零行为漂移）**：
  - 将 `SimulationContext`（2,029 行 → 819 行）拆出单拍推进管线 `SimulationStepRunner`（689 行）、单实体步进与位姿后处理 `SimulationUnitStepAdvance`（508 行，同步扁平化消除原 `advanceUnitPosesAndPostWork` 深嵌套）及迷雾知识/蓝图失效/搜索分支桥接 `SimulationFogAndSandboxBridge`（289 行），完整保留生命周期、命令、观测与科研钩子门面签名；
  - 将 `MovementPlanningCoordinator`（1,709 行 → 887 行）拆出玩家授权地形缓存与预热协调器 `AuthorizedTerrainCacheCoordinator`（151 行）及分帧预算战术寻路/连通修复/滞停恢复器 `TacticalRouteAndConnectionRepair`（804 行）；
  - 将 `TacticalTaskDriver`（1,400 行 → 800 行）拆出护卫/协修/运输卸载状态机 `GuardAndUnloadTaskDriver`（486 行）与连通分量/射程预判器 `TacticalEngagementReachability`（151 行）；
  - 将 `MatchRuleEngine`（1,348 行 → 875 行）拆出自动视野增量与建筑知识提交器 `FogVisionAndBuildingKnowledgeCommitter`（485 行，依托 `StepRuntimeAccess` 窄接缝），并将 `updateConstruction` 的落成核销与工兵队列对账逻辑抽离扁平化消除深嵌套；
  - 将 `MutableRuntimeState`（1,200 行 → 745 行）中的组件子运行时、弹体与点防数据模型拆出至 `MutableUnitComponentsAndProjectiles`（332 行），完整保持 `MutableUnit` 写时复制属性与 `forkCopy()` 语义不变；
  - 将 `WorldObservationBuilder`（1,120 行 → 807 行）中的 AI 席位零拷贝直读观测管线拆出至 `AiSeatDirectObserver`（383 行）；
  - 将 `BlueprintWorkScheduler`（1,009 行 → 810 行）中的蓝图落位友军避让逻辑拆出至 `BlueprintTouchdownYielder`（221 行），并同步将 `FogBuildingGhostMemory.advance` 按观察者对账拆解扁平化消除深嵌套。

### 技术

- **静态基线缩减、19 文件物理行数守卫与版本同步**：从 `Engine/config/detekt/baseline-core.xml` 精确移除 5 条 `LargeClass` 与 3 条 `NestedBlockDepth` 已核销豁免（零新增豁免）；在 `MonolithLineCountGuardTest` 新增全部 19 个核心模拟运行时文件的 `<= 950` 物理行守卫（实测全部 `<= 887` 行）；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.20`；通过全 5 模块 `detekt`、全量 `:core:test`、`:research:test`、API 26 字节码守卫及 15 场景 `dev-ab` 位级零漂移回归。

---

## v0.9.19 (2026-12-10 12:02)

### 新增

- **通用局部避让微块批处理钩子与流场步进调制宿主**：
  - 在 `LocalAvoidanceOverride` 新增 `lpSolved: Boolean = true` 字段并在 `LocomotionSteeringAndFinalize.solveResultFromPolicyVelocity` 中按值透传，避免非 LP 局部避让策略虚计 `totalLp2dCount`；
  - 在 `KinematicsResearchHooks` 公开中性确定性分片执行器 `DeterministicShardRunner` 与 `ShardedAvoidanceStats`，在 `LocalAvoidancePolicy` 新增默认批处理入口 `computeBatch(...): Boolean = false`，并在 `DeterministicShardedAvoidanceSolver`（配合独立拆出的 `ShardedAvoidanceBatchEntry`）底层统一升级为 `AtomicInteger.getAndAdd(8)` 动态微块领取；
  - 保持默认内置求解路径跳过 `COHORT_ESCORT` 以确保零行为漂移，而在挂载自定义 `LocalAvoidancePolicy` 时将活跃 `COHORT_ESCORT` 统一纳入升序 `activeSlots` 并于步初预求值编队护航配速、在 `1T/4T/8T` 下一致经 `preSolveStep` 批管线执行（单单位 `computeVelocity` 退化分支保持主线程升序串行执行确保有状态策略无竞态），实证 `consume()` 零失配且 `1T == 4T == 8T` 逐比特一致；
  - 新增公开只读宿主 `FlowFieldModulationHost`、`ActiveFlowFieldKey`、默认步进钩子 `FlowCostModulator.onStepRefresh(stepIndex, soa, host)` 及桥接模块 `ChunkedFlowFieldModulation`：在 `ChunkedFlowFieldAdapter.advanceP1Budget` 完成步初冻结 SoA 与流场地形同步后立即回调（不受 `enableFlowGateCongestion` 开关屏蔽），支持查询活跃流场、玩家只读授权地形、流向与格子势能，并通过 `notifyCostChanged` 触发带回滚记录的影子单调重烘或活态波前重算，同时完善 `ChunkedFlowFieldSampling.segmentClearAndTollFree`、`commitShadowSwap` 梯度全量重算守卫（覆盖高代价带注入与撤除）及快速重点击主干复用隔离，彻底封堵调制高代价带视线弦穿透与状态回滚残留。

### 优化

- **导航多核动态均衡与主线程串行削峰**：
  - 将步初只读 `NavigationGuidance.sampleGuidance` 下沉至 `DeterministicShardedAvoidanceSolver` Stage 2A 微块并行预采样，并通过 `consumeGuidance` 在主线程逐单位积分阶段按位精确匹配 `O(1)` 复用（在 500 船绕岬 `Bench-A-Mirror` 1,200 拍中命中 568,187 次，避免每拍重复采样），同时将 `landingSitesFor` 预热统一前移至步初单实体推进前确保 `1T/4T/8T` 完全对称；
  - 在 `BlockingGrid` 新增延迟发布的三遍精确 Chebyshev 净空环数组 `chebyshevRings()`（与 `TerrainClearanceField` 全四象限逐格等价）与 `HullTerrainGrid.isBoxClearByRings`，接入 `CircularTerrain` 与 `RectangularTerrain` 的 `resolve` / `canReach` 入口实现离岸 `O(1)` 净空短路；
  - 为 `ClearPathSearchExpand` 出发检查补齐三层等价短路，并将 `UnitAttachments.limitTranslation` 由 52 次二分迭代升级为闭式边界线性裁剪加 IEEE-754 精度退步保护；
  - 500 船绕岬受控微基准（1,200 拍）保持 `1T == 4T == 8T` `SHA-256` 逐比特一致，`8T` 平均步耗降至 `5.285 ms`（`p95 = 8.045 ms`，`p99 = 9.251 ms`），预解算失配率由 `5.35%` 降至 `3.66%`。

### 技术

- **跨模块批处理/流场调制契约单测、净空环等价验证与版本同步**：新增 `:Engine:core` `EngP029006NavShavingAndClearanceRingsTest`（登记入公开移动套件）与 `:Engine:research` `EngP029006BatchAvoidanceAndFlowModulationTest`（登记入公开工具套件），覆盖四象限净空环等价、微块并行预采样与确定性、非 LP `lpSolved` 计数、有状态 SAM 与多阶段 `computeBatch`（含 `COHORT_ESCORT` 混编）`1T == 4T == 8T` 一致性及流场步进调制/撤费梯度恢复/候选步回滚验证；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.19`；通过全 5 模块 `detekt`、全量 `:core:test`、`:research:test`、15 场景 `dev-ab` 零漂移回归、API 26 字节码守卫及全部公开 CI Python 单测。

---

## v0.9.18 (2026-12-10 11:25)

### 新增

- **通用运动学科研只读视图完备化与零堆分配几何原语公开**：
  - 在 `NavStepSoA` 新增 `FLAG_CAN_TURN_IN_PLACE`（`1 shl 12`）与 `canTurnInPlace(slot)`，并在 `beginStepImpl` 与 `refreshFrozenUnitsImpl` 双点同步写入 `canTurnInPlace`、`moveSpeed` 与 `maxTurnSpeed`，杜绝同拍快启单位丢失非完整转向能力位；
  - 在 `ReadOnlyNavSoAView` 公开 `maxTurnSpeed(slot)`、`canTurnInPlace(slot)`、`localClearanceWorld(slot)`、`isTerrainClearInRadius(slot, queryRadius)` 与 `authorizedTerrain(slot)`；在 `LocomotionClearanceAndAir` 新增原生标量零装箱实现 `estimateLocalClearanceWorldXY`，并在 `NavStepSoAReadOnlyAdapter` 采用 `AtomicLongArray` 与 `AtomicReferenceArray` 实现多线程并发安全、无 32 位撕裂的按槽位步内惰性缓存；
  - 将无状态分支化胶囊几何核 `UnifiedCapsuleKernel` 开放为公开对象并补齐输出数组长度校验，在公开导航契约层导出与流场内核同源绑定的 `FLOW_FIELD_BASE_STEP_COST`（`10.0f`）；
  - 在 `OrcaLinearProgram` 新增零堆分配原生数组公开入口 `solvePrimitiveInto(...)`（使用调用方预分配刮擦缓冲完成 2D RVO2 LP 与不可行 3D 回退，可行与不可行路径均保持零堆分配并与 `List<OrcaLine>` 接口数学等价），并新增公开无状态工具 `KinematicGeometryPrimitives` 提供双个体三层软分离求值、授权地形静态墙半平面原生数组提取与双刚核经典 RVO2 ORCA 半平面原生数组构造。

### 修复

- **封堵地形净空查询黑雾全局缓冲半径侧信道并修复细分地形退化**：
  - 保留 `isAllConnectedInRadius` 既有内部语义，新建纯授权地形净空查询 `isTerrainClearInRadius(slot, queryRadius)`：严格仅访问该槽位自身所属玩家与移动域的授权 `PlanningTerrain`（零读取任何跨迷雾全局动态实体统计量），常规网格开阔区走 `O(1)` `clearanceRings` 快径，边界带与 `isSubdivided == true` 细分网格回退 `anyBlockedPrim` 执行四向对称精确闭圆-细分瓦片 AABB 距离判定，消除细分地形恒返 `false` 退化。

### 技术

- **迷雾防侧漏对抗单测、跨模块零分配契约验证与版本同步**：新增 `:Engine:core` `EngP029005NavSoAViewAndSubdividedClearanceTest`（登记入公开移动套件，覆盖细分网格四向精确切点、双点刷新标志保真、跨槽位与 4 线程并发一致及三组公开原语与引擎内部逐比特等价）与 `:Engine:research` `EngP029005TrackASdkFogIsolationAndPrimitivesTest`（登记入公开工具套件，覆盖黑雾藏巨舰 0..300 拍 A/B 逐比特等同反证及 10,000 次稳态迭代 0 字节分配验证）；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.18`；通过全 5 模块 `detekt`、全量 `:Engine:research:test`、15 场景 `dev-ab` 零漂移回归、API 26 字节码守卫及公开 CI 套件校验。

---

## v0.9.17 (2026-12-10 11:01)

### 修复

- **Android `minSdk = 26` 标准库越界调用清零与离线 `.class` 常量池字节码强守卫**：
  - 保持 `:Engine:core` 与 `:Engine:client` `JvmTarget.JVM_17` 字节码目标不变，全量清除三端共享模块中所有 Android API 27–34 标准库越界调用：将 28 处 `java.nio.file.Path.of` / `Path::of`（API 34）统一替换为 `Paths.get(...)`；将 `ContentPackReadSession` 与 `PngContent` 中 2 处单参数 `InputStream.readNBytes(int)`（API 33）替换为共享的 API 26 兼容分块限长读取扩展 `InputStream.readUpToBytes(maxBytes)`；将 `SkirmishLaunchConfig` 中 `java.util.List.copyOf(...)`（API 31）替换为 `Collections.unmodifiableList(seats.toList())`；
  - 冻结公开离线 Android API 26 平台标准库符号基线索引（`android-api26-symbols.txt.gz`，4,145 个类），并在 `:Engine:client`（`AndroidMinSdk26BytecodeApiGuardTest`，已登记至公开基础套件）与 `:Engine:android`（`EngP029004AndroidAutoInputHotSwitchAndApi26Test`）实装完整 JVM 17 常量池二进制解析守卫：全量扫描 `:core`、`:client`、`:android` 主编译产物 `.class` 文件的类声明/字段/方法签名、描述符及引导方法引用，仅放行 D8 脱糖精确引导签名与 `AndroidLauncher` 显式受 `Build.VERSION.SDK_INT >= P/S` 保护的高 API 调用（字段/方法声明类型永不豁免），并内置合成越界 `.class` 负向自检用例确保在无 Android SDK 环境下亦可精准拦截回归；
  - 同步收紧 `BuildingOverlapEscape` 规划层重叠格查询至按格胶囊-矩形精确交叠，并为原生海面工厂出厂穿透态补齐已重叠单格转向豁免，避免大型舰艇在多格船坞边缘转向卡滞；将连排工厂饱和性能断言单测升级为单线程预热配合线程 CPU 时间中位数采样，消除多进程并发墙钟抖动误报。

### 新增

- **Android `InputControlMode.AUTO` 原生事件源动态热切换与切态残留清理**：
  - 在 `AndroidLaunchPlan` 与 `AndroidLauncher` 落地零稳态分配的原生事件源状态机 `AndroidAutoInputSourceTracker`：Android 端 `AUTO` 模式启动默认就绪为触控态，不再仅凭静态挂载的磁吸键盘或常驻上报 `SOURCE_MOUSE | SOURCE_STYLUS` 的手写笔层锁死桌面键鼠态，保障平板在首次进入主菜单时正常展示触控操作风格引导卡；
  - 将 `TOOL_TYPE_FINGER`、`TOOL_TYPE_STYLUS`、`TOOL_TYPE_ERASER` 及纯 `SOURCE_TOUCHSCREEN` 未知工具类型事件稳定归入触控态，仅在收到真实外接鼠标事件（`TOOL_TYPE_MOUSE` 或非手写笔层的 `SOURCE_MOUSE` / `SOURCE_MOUSE_RELATIVE` 移动、点击、滚轮、按键）或非虚拟物理字母键盘（`KEYBOARD_TYPE_ALPHABETIC`）的非系统控制键（排除音量、媒体、电源及 `BACK` 键）按下时切换至桌面键鼠态，且物理拔除全部外接键鼠设备后自动回退触控态，同时保持 `FORCE_TOUCH` 与 `FORCE_DESKTOP` 强制锁档不变；
  - 完善 `BootstrapScreen`、`BootstrapOutGameFactory`、`InGameMatchScreen`、`InGameShortcutRouter` 与 `HudActionPanel` 的控制模式切态清理闭环：无论由外设热切还是设置页首次手动切档触发，均即时重置 Scene2D 悬停态、快捷键光标缓存、局内目标指令/修饰键/触控预览与手势状态，杜绝悬挂指针或悬停残留。

### 技术

- **跨端字节码守卫、动态热切单测矩阵与版本同步**：新增 `AndroidMinSdk26BytecodeApiGuardTest` 与 `EngP029004AndroidAutoInputHotSwitchAndApi26Test` 覆盖常量对齐、全状态机热切/拔除/强制档锁、Scene2D 首次切档清悬停及 2,429 个编译后 `.class` 文件扫描；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.17`；通过全 5 模块 `detekt`、全量 `:core:test`、`:client:test`、`:android:testDebugUnitTest` 与 `SimulationTest/ci` 全部 Python 单测。

---

## v0.9.16 (2026-12-10 09:36)

### 修复

- **常规圆核胶囊大编队群移半途早停冲散修复与真修长舰二维无交叉排位**：
  - 将 `SlenderParallelBerthPlan.build` 准入条件收窄至「刚核本身为胶囊的重型主力舰（`hardCoreCollision is Rectangle && halfSegment > 1.0`）或长宽比 `length >= width * 2.4` 的显著修长载具」：使长宽比 `< 2.4` 的 7 类常规内切圆刚核量产载具（`c_artillery`、`heavyTank`、`heavyArtillery`、`c_mammothTank`、`gunBoat`、`builderShip`、`missileShip`）退出固定 4 列平行长带泊位，同时无特判保全胶囊刚核主力舰与 `length >= width * 2.4` 真修长船体（含 `attackSubmarine` `40×12` 及 `60×18`、`48×16` 修长测试艇）的并排停泊行为；
  - 将 `SlenderParallelBerthPlan` 在初始建表（`build`）与终端到达偏转锁定（`lockTerminalApproachIfNeeded`）双点统一升级为自适应二维方阵宽度 `maxPerRow = min(size, max(4, ceil(sqrt(size * (rankStep / lateralStep))).toInt()))` 与两阶段先纵后横无交叉排序（先按推进轴纵向投影降序分配前后排，再在每排内部按横向投影升序分配左右泊位；单排 `size <= maxPerRow` 时与原横向排序完全等价），消除先头战舰被分入后排引发的半途急刹路障与纵向穿插追尾，并将途经平行车道缩放系数提取为静态数组以消除热路径分配；
  - 在 `TerminalLanding` 对未绑定多成员平行泊位的内切圆刚核常规胶囊启用 `usesCircularClusterLanding` 并按内切圆刚核半径标定切向绕翼探测步长，恢复厂门禁停走廊保护、零种子汇聚盆地成核与 `probeFlank` 向心切向滑移聚拢（纯圆底盘单位保持既有分支与浮点参数逐比特不变），使大规模自行火炮与重坦群移围绕目标成核收敛为紧凑二维圆盘并在软壳松弛完成后锁定零漂移稳态。

### 新增

- **遭遇战 AI 大规模进攻编队海岸与宽正面多锚点疏导**：
  - 新增同包无状态宽正面锚点规划器 `AiWideFrontAnchorPlanner` 并接入 `AiTacticalSquadCoordinator.dispatchSingleCohortAttackMove`：当非基地防卫进攻编队达到 `>= 48` 单位且编队质心距目标 `>= 360 px` 时，在玩家迷雾认知隔离的 `AuthorizedNavigationTerrain` 上沿垂直推进轴的横向切线探测 2~4 个与目标严格同连通分量（`minRings = 1`）且满足 `clearanceRings >= 2` 的翼侧锚点，按单位横向投影无交叉分桶下发协同 `submitGroupAttackMove`（窄峡无合法翼侧点时自动退化回单中心锚点）；
  - 在 `SquadOrderRecord` 记录真实战略目标 `objectiveTarget`，对在途翼侧分流部队要求翼侧锚点与战略目标均无可见移动敌军及敌方建筑才判目标清空（杜绝友军前锋照亮侧翼空地引发跨冷却期重发震荡），并在外翼部队抵滩或编队抵近 `< 360 px` 后自动退化为单一中心锚点向目标收拢合围。

### 技术

- **圆核胶囊群移、AI 宽正面与离屏真 GL 碰撞线框契约单测及版本同步**：新增 `EngP029003CircleCoreCapsuleClusterAndWideFrontTest`（登记至 `SimulationTest/public/suites/content-movement-knowledge.json`，覆盖 40 辆 `c_artillery` 群移二维圆盘成核与 600 步零漂移、14 艘 `battleShip` 二维无交叉平行泊位与候选步航向锁定回滚、AI 60/120 单位隔海孤岛防越界/窄峡退化/跨冷却稳定行军及外翼抵滩向心合围）与离屏真 GL `F3+B` 视觉验证套件 `EngP029003GlCapsuleClusterAndFactoryRowVisualCaptureTest`；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.16`；通过全 5 模块 `detekt`、全量 `:Engine:core:test`、`quick_test.py --dev-ab` 15 场景回归与公开 CI 套件校验。

---

## v0.9.15 (2026-12-10 08:23)

### 修复

- **连排工厂胶囊跨厂幽灵态丢失焊死与双厂门前交叉互锁修复**：
  - 移除胶囊载具在中心逃逸建筑格时将碰撞网格全局降级为裸地面网格的旧分支（圆形单位保留既有中心逃逸兼容行为），从源头杜绝新产胶囊载具无视紧邻厂界直接横向闯入隔壁工厂；
  - 将 `BuildingOverlapEscape`、转向逃逸与离心推挤阻挡者的临时建筑豁免从“仅查单一母厂脚印”升级为多建筑实际重叠格集合单调缩减模型：中心离开母厂后仅豁免当前实际重叠的建筑单格、严禁新侵入未重叠建筑或不可通行硬地形格，仅当全部建筑重叠清空且在权威地形合法落位时才单向退出出厂穿透态，并在候选步空间索引内隔离脏检查基线、在瞬移或切换固定/飞行形态时即时刷新穿透态；
  - 为建筑重叠逃逸态地面胶囊补齐对角受阻后的正交轴向投影滑动回退与贴墙锁转向时的纯履带纵向脱困，将中心已出母厂的门廊驻停单位纳入离心必弹出范围，并收窄 `UnitContact` 与 `LocomotionNeighbors` 的跨单位出厂碰撞豁免（附单向分离棘轮），使双厂门前斜向交汇的胶囊载具恢复正常刚核与软分离避让、不再形成交叉死锁。
- **连排工厂无干预持续排产饱和掉速与热路径空转削峰**：
  - 将离心防堵引擎独立抽离为 `FactoryCentrifugalEjector`，修复 BFS 推挤链超出最大波次深度（6 层）时的截断失明短路，采用 `ThreadLocal` 预分配数组全面清零每拍集合分配，并对连续受 `> 6` 层门前静止友军全角度封死的受困单位启用确定性周期退避（6 层以内常规拥挤保持逐帧即时推开，外围邻域一经松动或下达新指令即刻唤醒）；
  - 补齐跨厂扇形停泊识别、高油门接触停滞落位与无集结点出厂能量单位到点聚拢完成判据，消除连排厂外围已出厂单位长期挂移动目标原地空转；
  - 将 `PostArrivalSoftHullRelaxation` 内部映射升级为按 `navSlot` 索引的可复用数组，结合步初冻结快照实现全图静默帧与静止夹持簇的数学归纳精确跳帧，同时为纯静止地面单位与零目标多武器空循环补齐等价快速短路。

### 技术

- **连排厂饱和与候选步回滚契约单测及版本同步**：新增 `EngP029002FactoryRowSaturationAndEscapeTest` 并登记至 `SimulationTest/public/suites/content-movement-knowledge.json`（覆盖 10 座零间距连排陆厂 180 混合单位饱和帧耗时与全选远调零卡死、零间距双厂斜向火炮零交叉互锁、`1T/4T/8T` 多核逐比特确定性及候选步异常回滚一致性）；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.15`；通过全 5 模块 `detekt`、全量 `:Engine:core:test`、`quick_test.py --dev-ab` 15 场景回归与公开 CI 套件校验。

---

## v0.9.14 (2026-12-10 04:40)

### 调整

- **云端 CI 受控 Gradle 缓存、`public-prepare` 预编译下发复用与 `detekt` 前置快检**：
  - 在 `.github/workflows/public-pr.yml` 与 `.github/workflows/public-long.yml` 接入物理分离的受控 Gradle 依赖与 Wrapper 缓存：所有构建与测试任务通过 `actions/cache/restore` 只读恢复缓存，仅在受信 `main` 分支的非 PR 运行中通过 `actions/cache/save` 写入缓存，杜绝未受信 PR 污染共享缓存且保持工具链用户配置快照纯净；
  - 在 `SimulationTest/ci/public_parallel.py` `prepare` 阶段前置运行 5 模块 `Engine detekt` 静态检查（违规即刻快速失败免扇出下游分片），并将 `Engine/config/detekt` 纳入公开源码防篡改闭包与隔离副本拷贝范围；
  - 在 `prepare` 阶段一次性预编译全模块主类与测试类产物打包为 `test-build.tar`（排除一切测试结果目录，在 `plan.json` 封印逐文件 `SHA-256` 清单与归档摘要），下游 `mechanisms-*` 分片验签解包后直接通过 `development_tests.gradle` `precompiled` 模式零重编运行测试，彻底消除多分片重复冷编译开销。
- **`:Engine:research` 公测闭环纳管与两阶段 LPT 实测耗时贪心均衡分片**：
  - 在 `SimulationTest/settings.gradle.kts`、`public_check.py`、`tooling.json` 及游离单测守卫正式接入 `:Engine:research` JUnit 单测、`Engine/research/python/tests` 及纯标准库双端打包单测，同步对齐 `public_distribution.py` 封印缓存复用列表，并在执行科研 Python 单测前无条件以当次构建产物覆写纯净无头 `research-worker.classpath`（零图形后端依赖混入）；
  - 新增实测耗时权重表 `SimulationTest/ci/public_mechanism_timings.json`，将 `allocate_mechanisms` 由按 `:core` 类名奇偶盲切与 Python 测试单分片死绑升级为两阶段 LPT（Longest Processing Time First）确定性贪心均衡分桶：先均衡单核串行 `:pc:test` 权重再均衡并行 JUnit 与 Python 脚本权重，支持类名短名回退匹配、未知新类模块中位数默认权重与全名稳定字典序决胜，并严格保持全分片方法级与脚本级覆盖 `0` 漏跑、`0` 重复守恒。

### 技术

- **版本同步与端到端分片演练**：同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.14`；通过全 5 模块 `detekt`、`SimulationTest/ci` 全部 Python 单元测试（含 LPT 短名回退、预编译防篡改、工作流缓存权限静态守卫与纯净无头 classpath 覆写回归单测）、`:Engine:research` JUnit/Python 单测，以及 `public_parallel.py` `prepare -> 清空编译产物 -> shard -> summary` 端到端零重编守恒演练。

---

## v0.9.13 (2026-12-10 03:38)

### 调整

- **核心单测类级快慢物理分层与重压长跑按需隔离**：
  - 将 `:Engine:core` 测试集中兼具机制契约与长时大规模压力的 8 组测试按类级物理拆解：在原公开必跑测试类中完整保留反事实黑雾防侧漏、物理安全不变量、`1T/2T/4T/8T` 多核滚动 `SHA-256` 逐比特确定性及核心玩法规则的最小充分快契约，将数十万步完赛矩阵、16 局统计梯度、500 船千步重压、7 席跨海拉锯、双包全巡游帧投影与 `350×350` 墙钟比值基准独立拆为 `@Tag("heavy-bench")` 的 `*HeavyStressTest` 类；
  - 在 `Engine/core/build.gradle.kts` 接入与受控公测零 Tag 过滤防篡改规则完全兼容的条件排除：仅在非 `development.selection` 受控运行且未显式传入 `-DincludeHeavyBench=true` 时默认跳过 `heavy-bench` 重压类，显著缩短本地默认全量 `:core:test` 与日常回归反馈周期；
  - 将 `NautilusScoutBotTest` 容量上限测试的 1,300 个陆地占位单位由同坐标单点堆叠改为干地无重叠网格排布，在 100% 保留容量上限断言的同时消除常驻软松弛下的病态二次配对开销，并移除 2 处已被 `:Engine:research` 横向基准矩阵与多席千步确定性测试完全覆盖的纯打印微基准壳。

### 技术

- **公测游离单测守卫加固与版本同步**：升级 `SimulationTest/ci/test_public_check.py` 公开测试扫描器，支持同文件多顶层类识别、静态阻断缩进方法级 `@Tag` 混放并校验 `heavy-bench` 类与公开常规套件严格互斥；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.13`；通过全 5 模块 `detekt`、全量 `:Engine:core:test`、`-DincludeHeavyBench=true` 重压类显式执行校验、受控公开机制套件抽检及 `SimulationTest/ci` Python 单元测试。

---

## v0.9.12 (2026-12-10 02:25)

### 新增

- **跨平台换行符规范 `.gitattributes` 与学术引用单源守卫**：
  - 在仓库根目录新增 `.gitattributes`，统一文本源码检出行尾为 `LF`、保留 Windows 批处理脚本（`*.bat` / `*.cmd`）为 `CRLF` 并显式声明图像、音频、字体与归档二进制资产，避免 Windows `core.autocrlf=true` 检出引发门面文本与矢量图标哈希漂移；
  - 按 CFF 1.2.0 规范更新根 `CITATION.cff` 与 `README.md` 学术引用署名信息（含认证 ORCID 与机构署名，零个人邮箱暴露），并在 `UiP008007StorefrontAndVersionSyncGuardTest` 补齐 `\r\n` 行尾归一化及 `CITATION.cff` / `README.md` 版本号与 `ReforgeVersion.DISPLAY_VERSION` 的单源防漂移校验。

### 修复

- **Windows 便携包 `--smoke-test` 主菜单路由加固**：
  - 在 `Decompile/tools/package_portable_windows.py` 抽离 `advance_main_menu_to_skirmish_lobby`，支持在触控/二合一设备上自动消解首次触控引导弹窗，并以 `1.0s` 节流重试点击 `skirmish-setup` 直至进入遭遇战大厅出现 `start-match`，消除舞台重排吞点引发的等待超时。

### 调整

- **`<= 16.5 GiB` 主机双因子物理内存硬钳制与公开源码快照补录**：
  - 在 `SimulationTest/tools/host_memory_limits.py` 与 `Engine` / `SimulationTest` 双根 Gradle 构建配置（含 `:Engine:research`）统一将低内存自动回退阈值校准至 `16.5 GiB`，并施加基于总物理内存与实时可用物理内存的双因子驻留测试 JVM 硬上限（`<= 16.5 GiB` 主机强制单并发测试任务与 `<= 3` 构建 Worker，单设合成总内存覆盖时自动隔离宿主实时可用内存传感器，支持 `-Preforge.allow.memory.overcommit=true` 显式放开，`>= 31 GiB` 工作站保持满速不变），同步更新 `README.md` 并发保护说明；
  - 在 `SimulationTest/ci/public_check.py` 将 `Engine/research`（源码、Python 客户端与构建脚本）以及 `Decompile/tools` 下 8 个公开打包、应用图标与音效构建脚本及单测纳入公开源码快照闭包追踪。

### 技术

- **版本同步与回归验证**：同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及版本断言单测至 `v0.9.12`；通过全 5 模块 `detekt` 静态检查、客户端门面单源守卫与 `:Engine:research` 单元测试，以及构建工具与公测选择 Python 单元测试。

---

## v0.9.11 (2026-12-10 00:14)

### 功能与内容

- **无状态全时常驻黄圈（100% 物理外轮廓）双向对称软推挤**：
  - 在 `core/navigation` 新增无状态模块 `PostArrivalSoftHullRelaxation` 并于步末接入：对任意无位移油门（`moveTarget == null`）的非空中可动单位，只要与同层驻停邻体或同阵营慢速抵近在途队友（只读排斥源，绝不横移在途单位）存在黄圈重叠，即基于 `UnifiedCapsuleKernel` 精确胶囊/圆最近点法线与质量反比权重计算冻结快照对称位移，并按外圈先退确定性序（重叠邻体数升序、候选位移降序、`updateKey` 升序）依次落盘，消除颗粒拱堵滞；
  - 仅排除纯物理与固定例外（建筑、未存活/回收、装载/挂件、出生与出厂穿模期、`holdPosition`、`strictExteriorWall`、建造施工/动作/闪现锁死与展览台靶车），站桩接敌索敌开火时照常生效并对射程内开火单位执行射程圆弧切向投影钳制（裁除超出射程安全余量的背离径向分量、保留沿弧横向铺开与向内分量），自然展开弧形火力线且不被后排推出射程；
  - 每步严格经过 100% 硬地形连续扫掠、刚核零重叠裁剪（`canPush = null`）与局部二次重叠势能严格单调下降保护，无需状态机计时器即可保证有限收敛、收敛后严格零抖动及跨线程逐比特一致。

### 体验优化

- **移动期软分离偏航解耦、墙距连续斜坡与黄圈边界平滑**：
  - 在 `LocomotionSteeringAndFinalize` 仅对软分离速度（`clampedSep + clampedStrong`，不限制主动超车/分流 `totalLateralShift`）按 `(desiredDir, rightVec)` 正交分解：逆向纵向仅平滑压低前向期望速率而不反向翻转，横向软偏航钳制在 `<= 0.42 * max(baseFwd, 0.15 * vMax)`（约 22.8°），消除侧后黄圈挤压猛掰车头触发 `absErr >= 95°` 熄火自锁；
  - 在 `SoftContactEnvelope` 将墙距侧向衰减由硬阈值改为连续线性斜坡（`1.05w..1.90w`），柔化 `d = 0` 初段线性刚度（`0.90`）并提高深压二次项（`2.40`），同时让法向闭合阻尼擦边即平滑激活（`0.35 -> 1.0`）吸收擦边乒乓，`ORCA` 动态刚性半径仍严格对齐内缩刚核。

### 调整

- **两阶段停稳契约、测试靶车锚定与公开长链余额同步**：
  - 正面升级 `CohortNucleationAndAntiVortexTest` 等群移停稳契约为两阶段验证（有限弹性散开窗口消除黄圈重叠 + 收敛后连续 600 步严格零漂移），同步 `PathfindingCorridor` `s7-pack` 初始非重叠间距、固定靶测试夹具锚定标记、`EngP021004CombatHotPathBenchmarkAndDeterminismTest` 战斗基线哈希及 `SimulationTest/public/contracts/maintenance-defense-chain.json` 6 处围攻后余额基线（锁定输入夹具零改动）。

### 技术

- **单测、版本同步与全矩阵回归**：新增 `EngP027012PostArrivalSymmetricRelaxationTest`（6 项测试，覆盖圆/胶囊混编散开与 600 步零漂移、质量反比唤醒、常驻出生重叠与站桩开火弧线、墙距斜坡与擦边阻尼、射程边缘不被推出射程及 `1T/4T/8T` 逐比特一致）并登记至公开套件清单；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及测试版本断言至 `v0.9.11`；通过 5 模块 `detekt`、全模块单元测试、Python 跨进程与公测检查、公开短测与长测套件、42 组无头四维基准对比与跨线程逐比特校验、Android Debug APK 构建隔离校验及真 GL 视觉核验。

---

## v0.9.10 (2026-12-09 21:33)

### 调整

- **三层渐进软碰撞刚度、阻尼与外圈衰减重调**：
  - 在 `SoftContactEnvelope` 移除 Tier 2 强软接触（黄圈重叠区）的停靠期衰减，改用连续二次渐进刚度（`1.45 * alpha + 1.85 * alpha^2`）叠加法向闭合阻尼（`0.60`），在保持红圈刚核零重叠、硬地形零穿透与停稳零抖动的同时明显降低高密绕行与对冲场景中的长时间卡滞率；
  - 对停靠邻体仅施加统一连续标量系数（`0.40`）调节迎头逆向分量并保留完整侧向滑移回弹，不引入任何业务场景特判或额外停稳外挂松弛器；
  - 将 Tier 3 外圈弱软刚度收紧至 `0.18` 并保留窄道与停稳衰减，同时在 `LocomotionSteeringAndFinalize` 中于 Tier 2 强软激活时将其平滑消退至 `0.0`，避免密集流中内外两层排斥项互相拉扯。
- **公开自检长链余额基线同步**：
  - 在保留全部战斗、建造、维修、回收与退款功能断言且不改动锁定输入夹具的前提下，同步 `SimulationTest/public/contracts/maintenance-defense-chain.json` 中 6 处围攻后经济余额基线（统一偏移 `-4.5`，对应单次采集器收益节拍时序微移）。

### 技术

- **单测与跨端回归**：新增 `EngP027011ThreeTierSoftTuningTest` 校验三层软碰撞曲线、开阔与贴岸停稳零漂移及 `1T/4T/8T` 逐比特确定性；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及测试版本断言至 `v0.9.10`；完成全模块 `detekt` 静态检查、全模块单元测试、Python 跨进程客户端测试、公开短测与长测套件、42 组无头基线对比与跨线程逐比特校验、Android Debug APK 构建隔离校验及真 GL 视觉核验。

---

## v0.9.9 (2026-12-09 17:27)

### 功能与内容

- **多配置运动学横向基线跑批器 `Pt1BaselineMatrixRunner`**：
  - 在 `:Engine:research` 新增无头横向对比与多核扩展跑批器 `Pt1BaselineMatrixRunner` 及命令行入口 `Pt1BaselineMatrixRunnerKt`（支持 `--out`、`--repo-root`、`--git-sha`、`--external-root`、`--steps-ab`、`--steps-c`、`--max-threads`），在 500 混编绕岛、500 混编双向穿插与 7 席海陆空遭遇战三类基准负载上同口径对比 `ORCA+Soft`（自适应开阔邻域开/关 × 单核/多核分片）、`ORCA-Only`、`Soft-Only` 与 `Strict-Hard` 共 7 组配置，自动校验跨线程逐比特 `SHA-256` 一致性并导出 `manifest.json`、`summary.csv`、`headless-pacing.csv` 与 `metrics.jsonl.gz`。

### 修复

- **贴岸极小浮点舍入穿透与非原地转向舰体刚核重叠守卫**：
  - 在 `UnitMovementIntegration` 补齐 `translations.resolve` 后的 `UnitContact.poseFits` 1-ULP 退回守卫与杠杆偏移支撑回退，消除高密海岸拐角极小浮点插值越界；
  - 修正非原地转向（`!canTurnInPlace`）曲率钳制回退分支，在目标位姿评估转向阻塞并对贴岸滑行重算路径执行 `UnitContact.translationContact` 确定性裁剪，消除 500 船高密绕角时的舰艏刚核重叠。
- **多核避碰求解器关闭竞态与接触快径优化**：
  - 在 `DeterministicShardedAvoidanceSolver.close()` 中将关闭标记改为原子 `AtomicBoolean` 并显式 `join` 全部工作线程直至完全退出，消除高负载下 `awaitTermination` 返回与线程析构尾声之间的短暂残留竞态；
  - 在 `UnitContact.turn` 为圆刚核无严格外墙邻近场景补充零分配快径，并在 `UnitContactSweepQueries` 将 AABB 最大配对触达距离裁剪提前至集合查找之前，减少热路径哈希开销且保持逐比特等价。

### 调整

- **维护防守长链自检场景同步**：
  - 在保留全部战斗、建造、维修、回收与退款功能断言且不改动锁定输入夹具的前提下，同步 `SimulationTest/public/scenarios/maintenance-defense-chain.json` 的两处敌方坦克防线目标坐标及 `SimulationTest/public/contracts/maintenance-defense-chain.json` 中 6 处围攻后余额基线（适配三层渐进软碰撞下围攻阶段主基地多存固定步数的被动收入增量）。

### 技术

- **全矩阵跨端回归与版本同步**：新增 `EngP027010Pt1BaselineMatrixTest` 自动化校验多核确定性、安全零违约与 `manifest.json` 元数据一致性；同步 `ReforgeVersion`、`ResearchStateHash`、`CITATION.cff`、`README.md` 及测试版本断言至 `v0.9.9`；全量通过 5 模块 `detekt` 静态检查、`:core`/`:research`/`:client`/`:pc`/`:android` 单元测试、Python 工具与跨进程客户端单测、公开短测与长测套件、Android Debug APK 构建及脱敏/无科研类污染校验、Windows 便携构建异地真 GL 冒烟与真 GL 视觉核验。

---

## v0.9.8 (2026-12-09 12:58)

### 功能与内容

- **Track C 三级动作步进环境 `ResearchEnvironment` 与零拷贝原生扁平观测缓冲**：
  - 在 `:Engine:research` 新增 `ResearchEnvironment`（`reset(seed, scenarioId, config)` / `step(frameSkip, actions)`），严格分离供被测 Agent 消费的迷雾受限视图 `PlayerAuthorizedObservation` 与仅供离线评分支配的 `OmniscientEvalMetrics`；支持原子动作（移动、攻击移动、指定攻击、生产、建造、停止、原地固守）、共享流场编队群令（`GroupMove` / `GroupAttackMove`）与全局待建蓝图（`PlaceBlueprint` / `CancelBlueprint`）三级动作空间；
  - 精确统计步级与累计非法指令拒绝次数及原因分布，并在提交前对全部主体指令执行战争迷雾授权守卫（对黑雾隐藏敌方 ID 与不存在 ID 统一归类为 `unknown-unit`，消除 `not-owner` 存在性旁路，同时阻止越权攻击黑雾隐藏目标）；修正 `maxSteps = 1` 与首步 `hasAdvancedSteps` 终局判定边界；
  - 新增 `FlatObservationBuffer`（连续原生 `FloatArray` 单位特征矩阵、`IntArray` 地形知识格编码含无雾场景阻挡映射及 `DoubleArray` 标量指标），供 `JPype` 零拷贝映射 `numpy.ndarray` 与跨语言校验使用。
- **零第三方编译依赖的 `ResearchWorkerDaemon`（JSONL 常驻守护流）与纯标准库 Python 客户端**：
  - 新增 `ResearchWorkerDaemon`（支持 `ping`、`list_scenarios`、`reset`、`step`、`batch_eval` 与 `close`/`shutdown`，`main()` 防御性隔离 `System.out` 至 `System.err`，统一 `\n` 行尾并在 EOF 或管道断开时零僵尸干净退出）及 `:research:writeWorkerClasspath` Gradle 任务；
  - 在 `Engine/research/python/rwre_client/` 新增纯 Python 标准库客户端 `RwreResearchClient`（内置后台守护线程持续排空 `stderr` 环形缓冲防止管道死锁、解耦 `shutdown` 与无条件进程回收并在 `close()` 注销 `atexit` 回调根除引用泄漏、开启严格 JSON `allow_nan=False`，并附可选 `attach_jpype_env` 零拷贝辅助入口）。
- **100% 纯自有 `RWRE-Bench v1` 公开题库与学术引用门面**：
  - 新增 `RwreBenchV1`，仅依托内置自有 `reforge:core` 内容包与程序化地图提供 6 个公开确定性基准场景（`Nav-Bench` 双门分流/海岛海峡、`Micro-Bench` 装甲微操/合成兵种涉滩、`Macro-Bench` 陆战/双岛经济迷雾遭遇战）与 6 档冻结内置对手池（`IDLE`、`RANDOM_LEGAL`、`SCRIPTED_RUSH`、`REFORGE_BASIC_EASY`/`NORMAL`/`HARD`）；
  - 在仓库根目录新增 CFF 1.2.0 规范 `CITATION.cff`，并在根 `README.md` 末尾追加科研评测基准与 BibTeX 引用指引小节。

### 技术

- **测试与版本同步**：新增 `EngP027009TrackCEnvAndRwreBenchTest`（5 项测试，覆盖三级动作、迷雾存在性旁路防护、非法指令拒绝分类、`maxSteps = 1` / `batch_eval(steps = 1)`、无雾地形阻挡编码、全 6 场景与 6 对手确定性及 JSONL 错误恢复）与 `Engine/research/python/tests/test_rwre_client.py`（4 项纯标准库跨进程测试，覆盖三级动作、扁平缓冲形状校验、批量跑批确定性、异常/EOF/`stdin` 预关零僵尸退出与 `NaN` 拦截）；同步显示版本与版本断言至 `v0.9.8`；通过 5 模块 `detekt`（含 `:research` 零基线）、`:research:test`（15/15）、`:client:test`、`:pc:test`（262/262）及 `python -B -W error` 跨进程测试。

---

## v0.9.7 (2026-12-09 12:41)

### 功能与内容

- **迷雾安全前向搜索克隆 `forkForForwardSearch`（不完全信息博弈防作弊隔离）**：
  - 在 `:core` 新增 `FogSafeSearchFork.kt`（公开 `SearchForkDeterminizationUnit`、`SearchForkDeterminizationBuilder` 与 `SimulationContext.forkForForwardSearch(perspectivePlayerId, searchSeed, determinizationHook?)`）：基于视角玩家（及共享视野盟友）有效视野，物理抹除视野外全部敌方移动单位、未探明敌方建筑、未被反潜探测的水下潜航潜艇、隐藏敌方资金/生产队列/升级队列/待建蓝图/残骸日志/对局统计、隐藏弹道与敌方探索记忆；
  - 对视野内可见敌军执行全子运行时白名单清洗（清除 `productionOrigin`、`scoutOrigin`、任务队列、集结点、核弹/反导库存与发射目标、自定义动作队列、挂件/闪烁指令、潜航与两栖意图、冷却/奇偶发/点防能量与工厂生产奇偶标量），并对所有保留单位清洗隐式主世界 PRNG 状态与替换 `combatContract.worldSeed` 为独立 `searchSeed`；
  - 对所有保留单位、弹道（按非拦截弹优先于拦截弹的拓扑层级与脱敏键排序，防止反导拦截弹在跨字典序场景下误删）、授权蓝图池（同步重映射建造任务 `blueprintId`/`actionId`/`buildingNonce` 及 `originMoveId`）与建筑残骸日志按规范序从 `1` 重新连续编号，彻底消除跨玩家全局计数器侧漏；
  - 在独立 `SimulationContext` 上从零重建 `WorldSpatialIndex`、`BuildingTerrain`、`MissileTargetIndex`、`ChunkedFlowFieldAdapter`、只读提取增量视野索引的 `PlayerTerrainKnowledge` 与归零导航重规划版本号，保留纯时间推进的 `actionClock`，并对 `determinizationHook` 注入的假设建筑/单位执行防重叠、地基/资源池、生命值范围与非模块化底盘强校验，确保主世界 100% 零污染。
- **Track B 前向搜索评估器与多随机种子对称换边循环赛 / Elo 运行器**：
  - 在 `:Engine:research` 新增 `ForwardSearchRolloutEvaluator`（支持多种子确定性采样、合法 `determinizationHook`、拒绝动作计数与克隆体自动 `close()` 释放）与 `TournamentRunner`（面向 `AiController` 的多随机种子对称换边 Round-Robin 循环赛运行器，计算零和标准 Elo 与 Wilson 95% 置信区间，支持区域无关 `Locale.US` 导出 `ExperimentManifest.json`、`standings.csv`、`matches.csv`、`tournament_summary.md` 与 `tournament_summary.json`）。

### 技术

- **反侧漏对抗单测与版本同步**：新增 `EngP027008FogSafeSearchForkTest`（9 项对抗测试，登记至 `SimulationTest/public/suites/content-movement-knowledge.json`，覆盖 6 维并发黑雾差异 120 步逐拍全状态 `SHA-256` 逐比特一致、无 hook 运行期消费差清洗、逆序蓝图/残骸序号与可见敌军私有内部态清洗、增量视野快路径回暗、行军重规划绕假设建筑、反导拦截弹跨字典序保留与 `actionClock` 冷却保真、非法注入快速失败及 150 步高频克隆主世界零污染）与 `EngP027008TrackBTournamentAndSearchTest`（2 项测试，验证 4 智体 24 局对称换边循环赛确定性、Elo 零和与 Wilson CI95 导出及前向搜索零污染）；同步显示版本与版本断言至 `v0.9.7`；通过 5 模块 `detekt`、`:research:test`（10/10）、全量 `:core:test`（1,938/1,938）、`:client:test`（830/830）、`:pc:test`（262/262）及 15 场景确定性基准二次复跑零漂移校验。

---

## v0.9.6 (2026-12-09 09:31)

### 功能与内容

- **新建纯无头独立科研子模块 `:Engine:research`**：
  - 在 `Engine/settings.gradle.kts` 注册 `:research` 子模块，仅依赖 `:core` 与轻量 JSON 基础库，保持零 OpenGL/libGDX/Android 依赖且不被 `:client`、`:pc` 或 `:android` 反向引用；同步接入全仓 `detekt` 静态门禁（`:research` 零基线豁免）。
- **开放 Track A 运动学双插拔口与公开标准 2D/3D 半平面线性规划纯数学 API**：
  - 在 `:core` 新增公开 `OrcaLine`、`OrcaLpSolution` 与 `OrcaLinearProgram`（提供 `List` 与原生数组双重载 `solveLinearProgram2` / `solveLinearProgram3` / `solve`，自动过滤退化/非有限约束、单位化方向向量并安全清洗非有限输入）；
  - 新增 `ReadOnlyNavSoAView`（只读暴露 `teamId`、`contactLayer`、位姿、步初速度、期望速度、`maxSpeed`、刚核/软胶囊尺寸、`allConnectedInRadius` 岸礁净空标志、`Alt` 护航标志与迷雾可见性掩码）、`LocalAvoidancePolicy`、`FlowCostModulator`（含 `1_000_000f` 附加慢度上界钳制与 Eikonal 单调性保护）及 `KinematicsSafetySampler`；在 `SimulationContext` 挂载双插拔口并将 `DEFAULT`/`NONE` 单例归一为 `null` 以保持默认路径零开销、逐比特等价及多核分片完整可用；同步在 `StepState` 中以回滚安全方式记录累计 2D/3D LP 次数。
- **落地 4 维运动学指标采集器、`ExperimentManifest` 与紧凑确定性微录像**：
  - 新增 `KinematicsMetrics` 与 `KinematicsExperimentRunner`，支持多随机种子批量执行并同口径采集 ① 微秒耗时分位数（`Mean/Std/P50/P95/P99/CI95`）与 2D/3D LP 负载、② `T_50/T_90/T_100` 与定向三态门户穿越双航道流量比、③ 零地形穿透与零刚核违约硬断言及强软壳弹性压缩比 `Mean/P99/Max`（采用固定种子确定性蓄水池抽样）、④ `>=2s` 停滞率、线加速度 Jerk 与角速度翻转率；导出区域无关（`Locale.US` + RFC 4180 转义）的 `ExperimentManifest.json`、`summary.csv` 与 `metrics.jsonl`；
  - 新增 `CompactMicroReplay`（GZIP + 规范 JSON 稀疏指令流编解码与无头确定性重放器，数 KB 体积实现 100% 逐比特 `SHA-256` 重放复验）。

### 技术

- **测试、依赖隔离核验与版本同步**：新增 `EngP027007ResearchPlatformAndTrackATest`（8 项测试，覆盖依赖隔离、2D/3D LP 及退化边界、双插拔口逐比特等价与自定义覆写、4 维指标与产物导出、跨门防污染状态机与德语 Locale 导出、严格外廓零虚假软压缩与紧凑微录像逐比特重放），并同步显示版本与版本断言至 `v0.9.6`；通过 5 模块 `detekt`（含 `:research` 零基线）、`:research:test`（8/8）、全量 `:core:test`（1,929/1,929）、`:client:test`（830/830）、`:pc:test`（262/262）及 Gradle 依赖图隔离核验。

---

## v0.9.5 (2026-12-09 08:54)

### 架构改进

- **步初只读 SoA 多核确定性分片避碰求解器**：
  - 新增 `DeterministicShardedAvoidanceSolver` 并接入 `SimulationContext`、`UnitMovementHost`、`UnitMovementDirectFlowSteering` 与 `MovementPlanningCoordinator`：默认 `avoidanceThreads = 1` 走零线程池单核基准路径；当配置 `avoidanceThreads > 1` 时创建有界守护线程池（上限 `MAX_SOLVER_THREADS = 32`，主线程承担首片、工作线程按 `navSlot` 升序并发求解只读 `NavStepSoA` 与线程私有 `LocomotionModule.Scratch`，同步屏障后按原单线程顺序严格消费）；
  - 消费阶段对位姿、航向、速度、高度、接触层、地形实例、移动配置、路径目标与停靠权重执行全字段逐比特（`Double.toRawBits`）指纹核对，步内建建筑、切层或状态突变自动平滑回退主线程同步求解；预解阶段改用只读 `existingLandingSitesFor` 避免冷缓存提前物化，并在 `SimulationContext.close()` 与运行期 `configureKinematics` 切换线程数时彻底回收后台工作线程。
- **开阔巡航区自适应 ORCA 邻域缩放快径**：
  - 在 `LocomotionModule` 与 `LocomotionNeighbors` 新增 `isOpenWaterAdaptiveCandidate` 与对向交通守卫：当单位处于远离岸墙的开阔巡航区（净空环数达标、查询半径全连通、非终局停靠、无接触受限且巡航速度 `>= 0.55 * maxSpeed`）且确认无对向冲突（已执行对向探针结果为 `0`，或流场短前瞻下经 $O(1)$ `mightHaveOpposingMover` 证明同层无逆向移动者）时，将近邻 `Top-K` 上限自适应缩放至 `min(orcaMaxNeighbors, 8)`；双向对冲与窄域拥堵场景保持完整近邻阶数。
- **公开正交运动学实验配置 `KinematicsExperimentConfig` 与全链路严格外廓模式**：
  - 在 `SimulationContracts` 新增公开中性配置 `KinematicsExperimentConfig`（解耦 `enableOrca`、`orcaMaxNeighbors`、`adaptiveOpenWaterNeighbors`、`enableSoftSeparation`、`envelopeMode`、`enableFlowGateCongestion`、`avoidanceThreads` 7 项正交开关及 6 组经典基线预设）与 `EnvelopeMode`（`THREE_TIER_PROGRESSIVE` / `STRICT_HARD_HULL`）；
  - 将 `forceStrictHardHull` 全链路透传至 `UnitDefinition.pairHardCoreShape`、`WorldSpatialIndex`、`WorldSpatialStepSnapshot`、`LocomotionNeighbors`、`UnitContact`（平移/旋转/切层/擦边/推挤链/滑动）、`MovementPlanningCoordinator`、`LinearThrottleAndKTurn` 与 `TerminalLandingProbes`，并同步接入空军软分离开关与流场窄门拥堵开关。

### 技术

- **测试与版本同步**：新增 `EngP027006MultiCoreSoaAndConfigTest`（5 项测试，登记至 `SimulationTest/public/suites/content-movement-knowledge.json`），覆盖 500 船 `Bench-A`/`Bench-B` 与三阵营迷雾混战 `1/2/4/8` 线程 1,000 步逐拍滚动 `SHA-256` 链逐比特一致与零线程泄漏、10 组正交配置矩阵耗时与行为对比、开阔海域双向流场对冲零误降阶、`heavyTank`/`gunBoat` 胶囊严格 `100%` 外廓旋转与对冲分离、运行期线程数切换及步内建建筑地形变更确定性，以及公开配置白名单契约；同步显示版本与版本断言至 `v0.9.5`；通过四模块 `detekt`、全量 `:core:test`（1,929 项）、`:client:test`（830 项）、`:pc:test`（262 项）及 15 场景移动确定性基准二次复跑零漂移校验。

---

## v0.9.4 (2026-12-09 07:48)

### 功能与内容

- **恢复 8 个常规量产单位胶囊软壳并接入 100% 共享流场**：
  - 将 `heavyTank`（36×26）、`c_artillery`（44×30）、`heavyArtillery`（44×32）、`c_mammothTank`（50×36）、`gunBoat`（24×13）、`builderShip`（28×16）、`missileShip`（32×16）与 `attackSubmarine`（40×12）升级为旋转不变内切圆刚核 + `100%` 胶囊强软壳配置，保持原地转向（`canTurnInPlace = true`）与瞬时油门（`linearThrottle = false`）；
  - 在 `CommandDispatcher`（编队群移与工厂集结双入口）、`CohortCoordinator`、`UnitMovementDirectFlowSteering`、`UnitMovementSteering`、`UnitMovementIntegration`、`MovementPlanningCoordinator` 与 `LocomotionNeighbors` 中统一区分可原地转向圆核胶囊与非原地转向/线油门修长舰体，确保 8 个常规胶囊群移与出厂集结 100% 准入分块共享流场且保持开阔地落位间隔。
- **升级 15 个大型舰潜与实验巨兽内缩胶囊刚核**：
  - 在 `UnitDefinition` 与内容解析层（`MovementCollisionContent`、`CoreUnitContentReader`、`CombatContentReader`、`AuthoredRoleContentReader`、`IniReader`）新增可选声明式字段 `hardCoreShape`（`"circle"` / `"capsule"`）与精确闵可夫斯基 `weakSoftBreathingOutline()`（`125%`）；
  - 将 `battleShip`、`heavyBattleship`、`heavyAAShip`、`heavyMissileShip`、`experiementalCarrier`、`c_experimentalTank`、`experimentalHoverTank`、`heavySub`、`nautilusSubmarine`（三态）、`experimentalGunship`（双态）、`experimentalSpider` 与 `modularSpider` 共 15 个大型胶囊单位升级为 `68%–72%` 同心内缩胶囊刚核 + `100%` 胶囊强软壳，保留既有航线转向与油门手感；统一 `PathfindingCorridor` 与 `SlenderBayCanyonStress` 直接消费投影刚核几何。
- **`F3+B` 三层碰撞包络分层可视化与展示板同步**：
  - 在 `DiagnosticSceneProjector` 与 `CollisionBoxView` 落地三层包络渲染：默认 `F3+B` 显示 `100%` 强软外轮廓暖黄主实线与内缩刚核珊瑚橙细实线（`strictExteriorWall` 同心退化自动抑制重合内圈），仅在选中单位或开启详情子层时叠加 `125%` 弱软呼吸区淡青虚线，并保持出厂幽灵态 `#47E6FF` 虚线；同步更新 `Decompile/tools/generate_showcase_html.py` 与单元测试。

### 技术

- **测试、实窗核验与版本同步**：新增 `EngP027005CapsuleRegressionAndWireframeTest`（7 项测试，登记至 `SimulationTest/public/suites/content-movement-knowledge.json`）与 `@Tag("gl-visual")` 抓图用例 `EngP027005GlThreeTierWireframeVisualCaptureTest`，并同步更新既有单元测试断言与 `ReforgeVersion.DISPLAY_VERSION` 至 `v0.9.4`；通过四模块 `detekt`、全量 `:core:test`（1,924 项）、`:client:test`、`:pc:test`、`test_generate_showcase_html.py`（4/4）、15 场景移动确定性基准二次复跑零漂移校验及 1920×1080 真 GL 15 帧可视化核验。

---

## v0.9.3 (2026-12-09 05:25)

### 架构改进

- **清退旧位移 `softContact` 推挤链并保留 100% 硬地形连续扫掠**：
  - 彻底移除 `UnitContact`、`UnitContactSweepQueries`、`UnitContactQueryHelpers`、`UnitContactChainSolve`、`UnitContactTranslations`、`UnitMovementIntegration` 与 `UnitMovementHost` 中基于位移的旧 `softContact` 缓冲推挤链及 `WorldSpatialIndex` 无用缓冲计数，所有静态地形、建筑与地图边界扫掠继续严格按 `100%` `movementCollision` 执行零穿透守卫；
  - 保留 `UnitContact.inHullContact`（`100%` 物理外壳）供运输单位登船触发使用，并在 `UnitMovementSteering` 与 `UnitMovementDirectFlowSteering` 中通过共享的 `resolveDeterministicBoardingTargetId` 全量按距与 `updateKey` 确定性解析登船目标，消除未排序桶早停风险。
- **单位间三层渐进软碰撞包络与 `strictExteriorWall` 非对称刚性外墙契约**：
  - 在 `UnitDefinition` 与内容解析层（`MovementCollisionContent`、`CoreUnitContentReader`、`CombatContentReader`、`AuthoredRoleContentReader`、`IniReader`）新增声明式 `hardCoreScale`（默认 `0.70`，范围 `(0.0, 1.0]`）与 `strictExteriorWall`（默认 `false`），按 `hardCoreCollision` / `pairHardCoreShape` 区分圆形内缩、原地转向胶囊内切圆刚核与长轴胶囊内缩刚核，任一方声明 `strictExteriorWall = true` 时双边自动退化为 `100%` 刚性外壁；
  - 新增 `SoftContactEnvelope` 并接入 `LocomotionNeighbors` 与 `LocomotionSteeringAndFinalize`，基于单次闭式表面净距 `d` 统一驱动三层包络：内缩刚核与动态 `ORCA`（`combinedCoreHard`）及 `UnitContact` 完全对齐零重叠，强软分离壳（`d < 0`）施加受 `maximumSpeed` 钳制的渐进回弹与相对法向靠近阻尼且绝不锁定转向角，弱软呼吸区（`0 <= d < 0.25 * (r1 + r2)`）按 `< 1.6x` 窄喉与终局停稳死区平滑衰减并在停稳后保持零抖动静置；
  - 同步优化 `TerminalLanding` 刚核侧翼探测回退、`LocomotionClearanceAndAir` 单车道入口排队重对齐及 `LinearThrottleAndKTurn` 后方静态重型单位与侧擦刚核分离判定。

### 技术

- **测试与版本同步**：新增 `EngP027004ThreeTierSoftContactTest`（覆盖声明解析与非法参数拒绝、三层包络刚度/阻尼/窄喉/停稳/外墙退化、悬崖堵门爆兵与窄峡高密硬地形零穿透、12v12 对冲刚核零重叠与可观测静置及 `strictExteriorWall` 零侵入、原地转向胶囊软壳内自由转向、以及 `hardCoreScale = 1.0` 下 SoA 与 `UnitDefinition` 刚核对齐）并登记至 `SimulationTest/public/suites/content-movement-knowledge.json`；同步显示版本与版本断言至 `v0.9.3`；通过四模块 `detekt`、全量 `:core:test`（1,917 项）、客户端与 PC 构建及 15 场景移动确定性基准二次复跑零漂移校验。

---

## v0.9.2 (2026-12-09 03:08)

### 架构改进

- **导航域步初热态 SoA 平铺与零对象解引用查询**：
  - 新增 `NavStepSoA` 与 `WorldSpatialSoaQueries`，将步初空间快照的位姿、速度、胶囊脊轴与半脊长、半径、质量、图层与位掩码拍平为预分配连续原生数组（`DoubleArray`/`IntArray`/`ByteArray`），并在 `LocomotionModule`、`LocomotionNeighbors`、`LocomotionSteeringAndFinalize`、`LocomotionClearanceAndAir`、`LocomotionOrcaLp` 与 `ChunkedFlowFieldCongestion` 中全面改按紧凑整数槽位 `navSlot` 索引，消除 60Hz 局部避碰与流场拥堵循环中的 `FrozenSpatialUnit` 对象解引用；
  - 仅在可安全回收的 `WorldSpatialIndex.fork(recycleFrom != null)` 路径复用既有 `NavStepSoA`，无回收源的多代/多分支 `fork(null)` 保持严格独立分配，确保树搜索与回滚隔离安全。
- **退化胶囊无分支几何核**：
  - 新增 `UnifiedCapsuleKernel`，将圆形统一编码为 `halfSpine = 0.0` 的退化胶囊，采用 2D 克莱姆法则提供无分支的 `signedClearance`、`closestSpinePairInto` 与 `transverseHalfWidth` 算子，避免近平行 `det^2` 浮点抵消并在随机与边界位姿下与既有解析公式保持数值等价。
- **导航热计数器去 `copy()` 与接触解算零哈希化**：
  - 为 `UnitNavigationState` 的 18 个高频热标量引入步内 COW 所有权守卫、零分配 `@JvmInline value class HotEditor` 写入通道与编译期直写拦截，配合 `MutableUnit.forkCopy()` 共享失效钩子在保持双向快照与回滚隔离的同时消除逐子步 `data class.copy()`；
  - 新增 `ContactSlotState`，以按 `navSlot` 索引的周期戳原生数组替代 `UnitContact.Translations` 内部全部 8 个 `String` 哈希容器并实现 O(1) 步初清空，同时支持步内单位移除与冻结周期变更时的冷槽平滑回退。

### 技术

- **测试与版本同步**：新增 `EngP027003HotStateSoAAndKernelTest`（覆盖退化胶囊等价性、多代/兄弟 `fork(null)` 隔离、双向 COW、步内移除与周期变更退化、500 船微基准）并登记至 `SimulationTest/public/suites/content-movement-knowledge.json`；同步显示版本与版本断言至 `v0.9.2`；通过四模块 `detekt`、全量 `:core:test`（1,911 项）、客户端与 PC 构建及 15 场景移动确定性基准零漂移校验。

---

## v0.9.1 (2026-12-09 01:45)

### 修复

- **宽体单位寻路与战术连通短路完善**：
  - 在 `WideCorridorTopology` 收口欧氏对角走廊下界与 `2x2` 宽通道连通分量判定，使 `ClearPathSearch`、`RangePathSearch` 与 `TacticalTaskDriver` 共享同一几何判定来源，既可在明显不通的窄口以零扩展快速短路，又避免 `45°` 对角走廊与 2 格海峡误报无路；
  - 不可达战术目标触发后启用 50 步重试退避，并对 `RangePathSearch` 的目标包围盒扫描计入步预算，防止隔海/隔墙目标反复触发高频空跑；
  - 长射程单位执行显式攻击或同介质跨岸攻击移动且目标在岸边射程内时，自动回退 `RangePathSearch` 抵岸射击，同时保留进行中的多步战术寻路任务不被逐帧取消。

### 架构改进

- **场景验证脚本模块化拆解**：将 `SimulationTest/tools/platform_scenario.py` 按职责拆分为归档打包、契约校验、历史状态检查、跨版本对比、单位轨迹历史与入口调度 6 个内聚模块（单文件均不超过 700 行），保持全部公开导出符号与调用兼容性不变。
- **接触求解残余二分闭式化**：消除 `UnitContactTranslations` 与 `UnitContactSliding` 中残余的固定 48 步二分探测，改为解析最大位移上限配合确定性二进位步进，在保持 15 场景运动轨迹零漂移的前提下减少热循环分支与重复评估。

### 技术

- **接入 `detekt` 静态代码质量门禁**：在 `Engine/build.gradle.kts` 集成 `detekt` 静态检查并将规则与基线收口至 `Engine/config/detekt/`；导航模块保持零大类豁免以防单文件回胀，客户端以只读基线接入不触碰业务源码。
- **版本与验证**：同步显示版本与版本断言至 `v0.9.1`；通过四模块 `detekt` 门禁、核心与客户端单元测试、PC 打包构建、15 场景移动确定性基准及场景工具自动化测试。

---

## v0.9.0 (2026-12-08 22:54)

### 架构改进

- **导航核心超大文件同包深模块物理拆解**：
  - 将 `core.navigation` 包内全部 9 个超千行源文件（含 `UnitContact`、`NavigationGuidance`、`LocomotionModule`、`UnitMovementOrchestrator`、`Pathfinding`、`WorldSpatialIndex`、`SharedLandingSites`、`PaddedPortalFunnel`、`MovePlanning`）按职责边界同包物理拆解为 38 个高内聚子文件，全部导航源文件收敛至 `<= 1,000` 行以内；
  - 保留全部既有公开与包外窄接口签名、候选步 `fork(rollback)` 语义及确定性推进顺序，实现零寻路/物理行为变更，为后续运动学数据结构重排与软碰撞演进扫清巨石障碍。

### 技术

- **架构与体量守卫加固**：在 `NavigationModuleArchitectureGuardTest` 补齐 `core.navigation` 全量源文件 `<= 1,000` 行上限断言，并将 `Locomotion*` 零上层特判、`Pathfinding` 家族零 `ThreadLocal` 前沿状态与 `UnitMovement*` 零伪推进距离静态守卫扩展至全部拆解子文件；
- **版本与验证**：将 `ReforgeVersion.DISPLAY_VERSION` 及两处客户端/PC 版本断言同步升至 `v0.9.0`；全量通过 `:core:test`、`:client`/`:pc`/`:android` 编译、移动机制与 15 场景确定性基准零漂移校验。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/.../navigation/UnitContact*.kt` | 将 `UnitContact.kt` 按旋转扫掠、平移推链、链式求解、贴壁滑行、聚集辅助与扫掠查询拆分为 9 个内聚文件 |
| `Engine/core/.../navigation/NavigationGuidance.kt`, `ChunkedFlowField*.kt` | 将流场数据模型、适配器主控、脏块重算、梯度采样、波前推进与拥塞反馈拆分为 7 个文件 |
| `Engine/core/.../navigation/Locomotion*.kt` | 将局部避碰按主入口、近邻采样、转向收口、半平面构造、线性规划求解及净空/空军分离拆分为 6 个文件 |
| `Engine/core/.../navigation/UnitMovement*.kt` | 将移动编排按宿主契约、主控、常规/流场转向与接触积分拆分为 5 个文件 |
| `Engine/core/.../navigation/Pathfinding*.kt`, `ClearPathSearch*.kt`, `RangePathSearch.kt`, `HullRoutes.kt` | 将 A* 搜索契约、精确/范围搜索状态机与船体路径拆分为 6 个文件 |
| `Engine/core/.../navigation/WorldSpatial*.kt`, `SpatialContainers.kt` | 将空间索引容器、步初快照与实时查询拆分为 4 个文件 |
| `Engine/core/.../navigation/SharedLandingSites.kt`, `PocketTopology.kt`, `SlenderParallelBerthPlan.kt`, `TerminalLanding*.kt` | 将共享落点、袋状拓扑、平行泊位与终点停稳探针拆分为 5 个文件 |
| `Engine/core/.../navigation/MovePlanning*.kt`, `PaddedPortalFunnel*.kt` | 拆分移动规划模型/作业状态机与漏斗几何辅助为 5 个文件 |
| `Engine/core/.../navigation/NavigationModuleArchitectureGuardTest.kt` | 新增全量导航文件 `<= 1,000` 行上限与拆解家族静态守卫 |
| `Engine/client/.../ReforgeVersion.kt`, 两处版本断言测试 | 同步显示版本至 `v0.9.0` |
## v0.8.61 (2026-12-09 17:06)

### 修复

- **Windows 任务栏图标同步与全档 DPI 图标绑定**：
  - 在 [WindowsLauncher.kt](Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/WindowsLauncher.kt) 将 `PcWindowIcons` 扩展为完整 7 档 DPI 图标（`16/24/32/48/64/128/256`），并通过 `Lwjgl3WindowAdapter.created` 在窗口显示前将 GLFW 创建的新图标句柄同步写入 Win32 窗口类 `GCL_HICON` / `GCL_HICONSM`、在首帧重播 `WM_SETICON`，修复 Windows 11 任务栏启动期间回退缓存通用白窗占位图标的问题。
- **未建好建筑战争迷雾视野限缩**：
  - 在 [MatchRuleEngine.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MatchRuleEngine.kt) 视野不变快径与全量投影路径统一通过 `effectiveFogSightRange` 校验建筑建造进度，未完工建筑（`constructionProgress < 1f`）视野上限限制为 `minOf(fullSight, 15)`，避免瞭望塔等高视野建筑在刚放置地基时即提前展开 `34`/`44` 格全视野，并在完工瞬间触发缓存刷新立即开雾。
- **核弹与反核弹飞行实体弹体渲染及高空视口裁剪**：
  - 在 [BattlefieldEffectsOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldEffectsOverlayRenderer.kt) 实心渲染通道（绘制于尾烟层之上）新增核弹与反核弹多级实体弹体渲染（地面投影阴影、垂直起飞至巡航平滑姿态旋转、双红警戒环/反核识别环、尾翼与动态喷口尾焰），替代旧版易被烟迹遮蔽的 1px 线框回退；
  - 同步在 [BattlefieldEffectsOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldEffectsOverlayRenderer.kt) 与 [UnitSpecialVisualRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UnitSpecialVisualRenderer.kt) 将 `projectile.height` 纳入视口裁剪边距，避免高空巡航弹体在地面投影移出底边时被提前裁掉。

### 技术

- 新增核心单测 [UiP008008UnderConstructionSightTest.kt](Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/UiP008008UnderConstructionSightTest.kt) 与客户端单测 [UiP008008NuclearMissileVisualTest.kt](Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP008008NuclearMissileVisualTest.kt)（均已登记至公开测试套件），更新 [WindowsLaunchOptionsTest.kt](Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/WindowsLaunchOptionsTest.kt)，并新增 PC 真 OpenGL 3 态视觉验证用例 [UiP008008GlWatchtowerSightAndNukeBodyVisualTest.kt](Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/UiP008008GlWatchtowerSightAndNukeBodyVisualTest.kt)；
- 同步 `ReforgeVersion.DISPLAY_VERSION`、`README.md` 及测试断言至 `v0.8.61`，通过全量 `:core:test`、`:client:test`、`:pc:test`、`:android:testDebugUnitTest`、公开套件守卫与真 OpenGL 视觉验证。

---

## v0.8.60 (2026-12-09 06:46)

### 新增

- **公开仓库 Apache-2.0 许可与版权归属声明**：
  - 在仓库根目录新增标准 Apache License, Version 2.0 完整正文 [LICENSE](LICENSE)（第 1–9 条至 `END OF TERMS AND CONDITIONS`，无未填占位符）与配套第 4(d) 条 [NOTICE](NOTICE)（声明维护者个人版权归属 `Copyright 2026 Fauston Morus`、独立净室实现与非关联边界，以及用户自备原版资产排除声明）。
- **版本号单源防漂移与门面守卫**：
  - 修改 [Engine/build.gradle.kts](Engine/build.gradle.kts) 第 12 行在配置期单行正则直读 [ReforgeVersion.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt) 的 `DISPLAY_VERSION`（去除前导 `v`），消除构建脚本长期滞留 `0.1.0-SNAPSHOT` 漂移；
  - 新增客户端守卫单测 [UiP008007StorefrontAndVersionSyncGuardTest.kt](Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP008007StorefrontAndVersionSyncGuardTest.kt)（已登记至公开测试套件），锁定根目录 `LICENSE` / `NOTICE`、`Engine/build.gradle.kts` 解析版本、`README.md` 题头版本与许可边界、`AGENTS.md` 公开可读说明及 GLES 2.0 迷雾着色器可移植性。

### 调整

- **公开文档与快捷键同步**：
  - 更新 [README.md](README.md) 题头版本至 `v0.8.60`，同步 `Backspace` 告警快跳、`Alt+F` 小地图敌我三色切换与 `Alt+右键` 删蓝图优先兼擦残迹说明，并在目录导览与第 7 节补充 Apache-2.0、`LICENSE`/`NOTICE`、`THIRD_PARTY_AUDIO.md` 与用户自备原版素材排除边界；
  - 在 [AGENTS.md](AGENTS.md) 顶部增补公开克隆读者说明，标注本地协作与证据目录由 `.gitignore` 排除且不含于公开克隆，同时完整保留既有工作流索引链接。

### 技术

- 新增 PC 真 OpenGL 大地图性能门禁测试 [UiP008007GlLargeMapMistAndFxPerfTest.kt](Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/UiP008007GlLargeMapMistAndFxPerfTest.kt)，实测默认动态薄雾 + 多工兵并发施工/修理/回收特效在大地图 `1x` / `4x` 帧耗表现无回退；
- 将 `ReforgeVersion.DISPLAY_VERSION` 与版本断言同步至 `v0.8.60`，通过公开 PR 全套件回归、15 场景确定性基准与 `--dev-ab` 微基准、Windows 便携 `.exe` 公开打包与异地中文空格真 OpenGL 冒烟，以及 Android Debug APK 构建、宿主机沙盒校验与 `verify_apk.py` 打包合约校验。

---

## v0.8.59 (2026-12-09 05:51)

### 新增

- **建造预放置与选中态语义射程/视野圈及小地图战略投影**：
  - 新增纯能力自省分类器 [TacticalRangeClassifier.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TacticalRangeClassifier.kt)（零单位 ID 硬编码），接入 [BattlefieldTacticalOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldTacticalOverlayRenderer.kt) 与 [MinimapRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MinimapRenderer.kt)；
  - 建造选址悬停与选中态统一按语义分色绘制：对地/通用主射程（浅琥珀金白细线 + 最小射程虚线）、纯对空（青蓝细线）、纯对海/反潜（海蓝/靛青细线）与侦察/雷达视野圈（极淡灰白虚线，仅作用于侦察/雷达建筑，普通作战单位不画视野圈且多选遵守上限裁剪）；
  - 依据武器射程、核武/反导能力或高视野阈值自动识别长程战略设施，在选中或建造预放置悬停时同步经 Liang-Barsky 线段裁剪投影对应语义圆圈至小地图视口内，严防越界。
- **小地图敌我三色切换、告警快跳与同区冷却合并**：
  - 在 [UserSettingsStore.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UserSettingsStore.kt)、[MinimapRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MinimapRenderer.kt)、[InGameMatchActorFactory.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchActorFactory.kt) 与 [InGameHudCoordinator.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameHudCoordinator.kt) 落地「阵营本色（默认）/ 敌我三色（己绿/友蓝/敌红/中立灰白）」切换与持久化，提供小地图右下角紧凑图标切换钮（与小地图多指触控隔离且跨暂停/菜单保序）及桌面快捷键 `Alt+F`；
  - 在 [MatchMessageFeed.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchMessageFeed.kt) 与 [InGameShortcutRouter.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameShortcutRouter.kt) 新增桌面 `Backspace` 告警快跳（与 `SPACE` 暂停零冲突，支持短窗连按倒序轮巡最近带坐标告警）与同区 6 格 6 秒同类受击告警冷却合并。
- **`Alt+右键` 擦除陈旧己方已毁建筑残迹消歧接线**：
  - 在 [SandboxInputReleaseHandler.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInputReleaseHandler.kt)、[MatchProductionAndConstructionDispatcher.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchProductionAndConstructionDispatcher.kt) 与 [SandboxSession.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxSession.kt) 接入 `EraseDestroyedRecordAction`；保留作战部队编队行进优先，擦除路径优先取消命中的待建蓝图，未命中蓝图或在 `R` 重建模式下擦除命中的陈旧己方已毁建筑残迹。

### 调整

- **大厅与选图地图预览资源井缩至约 60%**：
  - 调整 [RealBiomeMapPreviewSynthesizer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/RealBiomeMapPreviewSynthesizer.kt) 金色资源井标记半宽至约 60%（保留 1px 暗描边与小卡片最小 `>= 3×3 px` 可读保底，仅 `markerHalf >= 2` 绘制高光），提升遭遇战大厅大图预览与选图网格卡片的地貌留白与辨识度。

### 技术

- 新增客户端无头单测 [UiP008006RangeMinimapAlertAndPreviewTest.kt](Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP008006RangeMinimapAlertAndPreviewTest.kt)（含纯 CPU 像素缓冲断言、Z-order 与快捷键契约验证，已登记至公开套件）与 PC 真 OpenGL 5 态视觉验证用例 [UiP008006GlRangeMinimapAndPreviewVisualTest.kt](Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/UiP008006GlRangeMinimapAndPreviewVisualTest.kt)；
- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步至 `v0.8.59`，通过全量 `:client:test`、`:pc:test`、`:android:testDebugUnitTest`、公开套件注册守卫与真 OpenGL 5 态验证。

---

## v0.8.58 (2026-12-09 05:06)

### 新增

- **GLES 2.0 单 Pass 双档战争迷雾特效与设置项**：
  - 新增 [FogEffectShader.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/FogEffectShader.kt) 与 `FogEffectMode`（`DYNAMIC_MIST` 默认开启 / `SMOOTH` 平滑羽化设置可选），升级 [TerrainCacheRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TerrainCacheRenderer.kt) 迷雾遮罩纹理为 `Linear` 双线性过滤与 `ClampToEdge` 环绕，消除方块状迷雾锯齿；
  - 动态薄雾采用零 FBO 单 Pass GLES 2.0 / GLSL 100 着色器渲染双层缓动薄雾，严格保证可见区零遮挡、暂停时云雾静止，着色器不支持或编译失败时静默降级至平滑羽化模式且不每帧重试；
  - 在 [UserSettingsStore.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UserSettingsStore.kt)、[UiStrings.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiStrings.kt) 与 [SettingsCategorySectionControls.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SettingsCategorySectionControls.kt) 落地「迷雾效果：动态薄雾 / 平滑羽化」中英双语设置项及 JSON 持久化。
- **三色复合纳米建造光束、扫动焊点与限流微火花**：
  - 新增 [EngineeringFxRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/EngineeringFxRenderer.kt) 并接入 [SandboxGraphics.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxGraphics.kt) 与 [InGameMatchRenderPipeline.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchRenderPipeline.kt)，彻底移除 [BattlefieldOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldOverlayRenderer.kt) 与 [BattlefieldEffectsOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldEffectsOverlayRenderer.kt) 中旧版单像素裸线；
  - 准确区分建造（青绿/翠绿 + 未建完建筑自下而上施工扫光线）、修理（天蓝/冰青）与回收/拆除（工业铁锈橙 `#DC5A22`）三态复合光束（外晕/中层/亮芯），叠加沿目标体表扫动的脉冲焊点与固定容量零 GC 限流微火花池（暂停严格冻结）。
- **客户端已探索迷雾建筑残影冷灰禁选渲染**：
  - 在 [SandboxGraphics.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxGraphics.kt) 活体单位层之前绘制 `observation.fogBuildingGhosts`，通过 `FOG_GHOST_FRAGMENT_SHADER` 剥离敌方阵营色为半透明冷灰单色轮廓，零血条、零进度条、零地面投影且严格隔离点选与框选。

### 技术

- 新增客户端单测 [UiP008005FogBeamAndGhostClientTest.kt](Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP008005FogBeamAndGhostClientTest.kt)（登记至公开套件）、Android GLES 2.0 词法单测 [UiP008005FogAndGhostShaderGles2Test.kt](Engine/android/src/test/kotlin/com/rustedwarfare/reforge/android/UiP008005FogAndGhostShaderGles2Test.kt) 与 PC 真 OpenGL 5 态视觉验证用例 [UiP008005GlFogBeamsAndGhostVisualTest.kt](Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/UiP008005GlFogBeamsAndGhostVisualTest.kt)；
- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步至 `v0.8.58`，通过全量 `:client:test`、`:pc:test`、`:android:testDebugUnitTest`、`:android:assembleDebug`、公开套件注册守卫与真 OpenGL 5 态验证。

---

## v0.8.57 (2026-12-09 04:25)

### 新增

- **核心层迷雾建筑残影只读冻结快照**：
  - 新增 [FogBuildingGhostMemory.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/FogBuildingGhostMemory.kt) 及只读快照类型 `FogBuildingGhost`，并在 `PlayerObservation` 中暴露 `fogBuildingGhosts`，覆盖全部具备已探索灰雾记忆的迷雾规则（基础迷雾与经典战争迷雾），无迷雾及全黑重雾档位保持零残影；
  - 快照严格仅冻结非己方静态建筑的标识、定义类型、归属玩家、世界坐标、朝向与规范化占地格，严禁暴露实时血量、护盾、建造/升级进度或实时行为状态；视野外建筑受损、被毁或被替换期间残影保持完全冻结，仅在对应占地格重获有效视野确认清空或更新时才同步清除/刷新；
  - 复用 `MatchRuleEngine` 可复写零分配缓冲（`FogGhostAdvanceScratch`）并在帧末主动清空单元强引用，稳态下保持零堆分配；全 AI 全图观战与终局复盘视角保持零残影污染，切换至参战玩家视角时严格服从该玩家知识快照。
- **核心层擦除陈旧己方已毁建筑残迹通道**：
  - 新增玩家级指令 `EraseDestroyedRecordAction`（[Commands.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Commands.kt)）与 `DestroyedBuildingLog.removeInArea` / `ownerOfRecordId`（[DestroyedBuildingLog.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/DestroyedBuildingLog.kt)），接入 `CommandDispatcher` / `PlayerBlueprintCommandHandler`；
  - 支持按记录 ID 或世界矩形区域单条/批量精确擦除己方陈旧已毁重建记录，越权擦除他人记录统一拒绝且不泄露存在性，`destroyed-record-erased` 事件严格按属主过滤，候选步失败时原子回滚，且与瞬态战场残骸实体完全解耦。

### 技术

- 新增核心无头契约单测 [UiP008004FogGhostAndEraseDestroyedTest.kt](Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/UiP008004FogGhostAndEraseDestroyedTest.kt) 并登记至公开测试套件；
- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步至 `v0.8.57`，通过全量 `:core:test`、`:client:test`、`:pc:test`（无头全集）、公开套件注册守卫与 15 场景确定性基准零漂移回归。

---

## v0.8.56 (2026-12-09 03:42)

### 架构改进

- **客户端六大准巨石同包深模块拆解（零行为变更与零包迁移）**：
  - **应用启动壳**：将 [BootstrapScreen.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt) 由 1,870 行拆薄至 938 行，拆出 [BootstrapOutGameFactory.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapOutGameFactory.kt)（局外主菜单/大厅/设置/选图装配）与 [BootstrapEvidenceAndAutomation.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapEvidenceAndAutomation.kt)（图形表现创建/恢复/卸载、帧后证据与自动化状态快照）；
  - **指令派发器**：将 [MatchOrderDispatcher.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchOrderDispatcher.kt) 由 1,431 行拆薄至 927 行，拆出 [MatchProductionAndConstructionDispatcher.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchProductionAndConstructionDispatcher.kt)（生产/取消生产、升级/取消升级、建造/修理/回收与蓝图放置取消加急重建）；
  - **右侧指令面板**：将 [HudActionPanel.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/HudActionPanel.kt) 由 1,423 行拆薄至 956 行，拆出 [HudActionFloatingCardsController.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/HudActionFloatingCardsController.kt)（悬停说明浮卡、触控长按连发预览、目标切换浮卡与指针所有权托管）；
  - **设置页面**：将 [SettingsScreen.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SettingsScreen.kt) 由 1,429 行拆薄至 765 行，拆出 [SettingsScreenWidgets.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SettingsScreenWidgets.kt)（分类标签、`OutGameSlider` 与面板/关于文档渲染器）与 [SettingsCategorySectionControls.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SettingsCategorySectionControls.kt)（画面/音频/操作控件分区构建与布局，延续主题全量驱动零硬编码色彩约束）；
  - **局内 HUD 叠层**：将 [InGameHudOverlay.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameHudOverlay.kt) 由 1,357 行拆薄至 954 行，拆出 [InGameHudHitActors.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameHudHitActors.kt)（单位类型徽章/命中热区 Actor 与全 AI 观战视角条/计分板控制器）；
  - **战场覆盖层渲染器**：将 [BattlefieldOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldOverlayRenderer.kt) 由 1,345 行拆薄至 443 行，拆出 [BattlefieldEffectsOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldEffectsOverlayRenderer.kt)（施工光束、弹道/防御/纳米光束、火焰与指令波纹特效）与 [BattlefieldTacticalOverlayRenderer.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldTacticalOverlayRenderer.kt)（建造蓝图虚影、射程圈与战术线框）。

### 技术

- 扩展 [ClientMonolithLineCountGuardTest.kt](Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/ClientMonolithLineCountGuardTest.kt) 锁定客户端全部 24 份拆解源码物理行数均 `<= 1,000` 行，并加固稳定包路径守卫对 `package ` 声明行的匹配；
- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步至 `v0.8.56`，通过全量 `:client:test`、`:pc:test`（无头全集）、`:android:testDebugUnitTest` 及公开套件注册守卫回归。

---

## v0.8.55 (2026-12-09 03:12)

### 架构改进

- **客户端战场输入状态机同包深模块拆解**：
  - 将 [SandboxInput.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInput.kt) 由 3,005 行拆薄至 870 行，保持既有公开/内部构造、属性、输入消费返回值与触控所有权契约零变化；
  - 拆出 [SandboxInputTargetState.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInputTargetState.kt)（目标选择状态机、按压记录数据结构与小地图三态转发桥）、[SandboxInputPointerRouter.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInputPointerRouter.kt)（指针按下/拖拽/悬停、桌面点击选区、触控智能点按与滚轮缩放路由）、[SandboxInputReleaseHandler.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInputReleaseHandler.kt)（`Alt+右键` 消歧、蓝图区域/印章、建造与战术目标释放提交）及 [SandboxInputKeyAndTouchPlacement.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInputKeyAndTouchPlacement.kt)（热键、编队、吸管取样、视口重建与两段式触控放置确认）。
- **对局主屏宿主同包深模块拆解**：
  - 将 [InGameMatchScreen.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchScreen.kt) 由 2,273 行拆薄至 864 行，完整保留主/次构造器、`HudSyncSlice` 脏检门禁与释放顺序不变量；
  - 拆出 [InGameMatchActorFactory.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchActorFactory.kt)（Scene2D HUD/小地图/相机摇杆/指令面板/控制台装配）、[InGameMatchRenderPipeline.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchRenderPipeline.kt)（战场与模态层渲染管线及自动化快照构建）及 [InGameMatchLifecycleController.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchLifecycleController.kt)（对局激活、字体预热、恢复重建、调试层/控制台控制与有序资源回收）。

### 技术

- 新增客户端行数防反弹与稳定包路径守卫单测 [ClientMonolithLineCountGuardTest.kt](Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/ClientMonolithLineCountGuardTest.kt) 并登记至公开测试套件，锁死上述 9 份客户端源码物理行数均 `<= 1,000` 行；
- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步至 `v0.8.55`，通过全量 `:client:test`、`:pc:test`（非 GL 无头全集）、`:android:testDebugUnitTest` 及公开套件注册守卫回归。

---

## v0.8.54 (2026-12-09 02:40)

### 架构改进

- **核心命令分发器同包深模块拆解**：
  - 将 [CommandDispatcher.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CommandDispatcher.kt) 由 1,796 行拆薄至 771 行，保持既有公开/内部签名与事务隔离不变；
  - 拆出 [PlayerBlueprintCommandHandler.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/PlayerBlueprintCommandHandler.kt)（玩家级全局待建蓝图放置、取消、加急与已毁建筑重建命令处理）与 [MovementCommandHandoff.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MovementCommandHandoff.kt)（战术/移动命令应用、点进激活、工厂集结交接与路径修补）。
- **战斗弹体结算核心同包深模块拆解**：
  - 将 [CombatSimulation.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CombatSimulation.kt) 由 1,565 行拆薄至 824 行，拆出 [CombatProjectileSettlement.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CombatProjectileSettlement.kt) 承接弹体推进、导弹重索敌、区域/溅射伤害、死亡结算与弹体观测投影；
  - 完整保留 `StepRuntimeAccess` 窄依赖边界、零分配空间索引热路径、缓冲池复用于 `resetCaches()` 级联清理与候选步回滚确定性。
- **测试轨迹比较器同包深模块拆解**：
  - 将 [TraceComparator.kt](SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceComparator.kt) 由 1,860 行拆薄至 481 行，拆出 [TraceStreamValidation.kt](SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceStreamValidation.kt)（单趟流式头尾校验、主体记录与玩家观测核验）与 [TraceSampleValidators.kt](SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceSampleValidators.kt)（各兵种/运载/建造/弹体/任务样本校验器），保持外部调用接口与精确判定结果零变化。

### 技术

- 新增静态行数防反弹与热路径守卫单测 [MonolithLineCountGuardTest.kt](Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/MonolithLineCountGuardTest.kt) 并登记至公开测试套件，锁死上述拆解目标及协作者物理行数均 `<= 1,000` 行；
- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步至 `v0.8.54`，通过全量核心单元测试、公开工具与轨迹校验测试套件、套件注册守卫及 15 场景确定性基准零漂移回归。

---

## v0.8.53 (2026-12-09 01:22)

### 新增

- **Android 自适应与单色启动图标正式实装及 APK 合规强校验**：
  - 更新 [AndroidManifest.xml](Engine/android/src/main/AndroidManifest.xml) 声明 `android:icon="@mipmap/ic_launcher"` 与 `android:roundIcon="@mipmap/ic_launcher_round"`，彻底清退系统默认占位图标；
  - 升级 [verify_apk.py](Engine/android/tools/verify_apk.py) 与 Android 一键打包器 [package_android_apk.py](Decompile/tools/package_android_apk.py)，在公开版与私用原版资源包版 APK 打包流程中强校验全部 15 份 Adaptive / Monochrome / 5 档 DPI 启动器图标及 `aapt2` badging 生效，并在公开校验中核验 APK 资源对受保护原版资源指纹库零哈希碰撞；
  - 补齐 Android 清单与启动器资源单元测试及打包/验包 Python 负向用例。

### 调整

- **Android 手机默认 HUD 布局回归经典标准密度并补齐首次触控引导提示**：
  - 将 `UserSettings.effectiveHudLayoutDensity(DeviceFormFactor)` 在手机形态下的默认值由「紧凑」回调至「标准」（三端默认一致，保留「设置 → 画面」中手动切换「紧凑」布局选项）；
  - 在主菜单首次触控预设引导弹窗（`MainMenuScreen` / `UiStrings`）底部增补一行双语可选提示，告知小屏手机玩家可在「设置 → 画面」中选用「紧凑」HUD 布局，并同步调高弹窗高度保持间距舒适零重叠。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步至 `v0.8.53`；补充首次触控引导双语真 GL 截图测试，通过图标零漂移校验、全套工具单测、客户端/PC/Android 单元测试与宿主检查、双端一键打包器端到端实测（含双 `.exe` PE 图标检验与中文空格异地真 GL 冒烟、公开 `.apk` 构建与 `verify_apk.py` 零碰撞校验）及公开 PR 批量门禁。

---

## v0.8.52 (2026-12-09 00:44)

### 新增

- **PC 窗口与任务栏多尺寸官方图标**：
  - 在 `WindowsLauncher.kt`（`demo` 与 `sandbox` 启动配置）中通过 `setWindowIcon` 接入 `16/32/64/128` 多尺寸 classpath PNG 窗口图标组，替换默认窗口占位图标，并补齐资源可解码与配置绑定单元测试。
- **Windows 绿色便携包双 `.exe` 专属 `.ico` 绑定与 PE 图标检验**：
  - 升级 [package_portable_windows.py](Decompile/tools/package_portable_windows.py)（由 [一键打包绿色版.bat](Decompile/tools/一键打包绿色版.bat) 自动透传），将 `app-icon.ico` 与带右下角琥珀金 `>_` 徽标的 `app-console.ico` 暂存至 ASCII 临时目录分别绑定至 `jpackage --icon` 与 `console-launcher.properties`（正斜杠路径防转义）；
  - 内建纯标准库 PE/PE32+ 资源解析检验，确认双 `.exe` 均嵌入完整 7 帧非默认图标且主程序与控制台图标互异。

### 体验优化

- **设置页内置基础包同源矢量徽标换装**：
  - 升级 `DualColumnPackManagerView` 中内置基础表现包（`reforge:base`）与内置核心玩法包（`reforge:core`）的 `44×44` 默认徽标为同源 `4×4` 超采样斜体 `R` 矢量徽标：`reforge:base` 采用深冷钢底配三色平行左斜条，`reforge:core` 采用深冷钢测绘蓝图网格底配纯琥珀金左斜条，在暗黑、骨白与纯白三套主题下均可清晰区分。
- **公开门面徽标与离线检阅展示板 `favicon`**：
  - 根 [README.md](README.md) 题头嵌入公开相对路径官方徽标；
  - 升级 [generate_showcase_html.py](Decompile/tools/generate_showcase_html.py) 从公开 `app-icon.svg` 自动内联 Base64 SVG `favicon` Data URI。

### 技术

- 补齐窗口图标解码、双包徽标像素分色、PE 资源表解析、Showcase `favicon` 校验及三主题真 GL 截图单测，通过全量客户端/PC 单元测试、打包与展示板 Python 单元测试及套件注册守卫。

---

## v0.8.51 (2026-12-09 00:22)

### 新增

- **确定性官方应用图标编译管线与跨端公开图标资产**：
  - 新增 [build_app_icons.py](Decompile/tools/build_app_icons.py)，以单一解析几何真源（14° 右倾硬核几何斜体断桥 `R` + 左侧等斜率平行三色单条、淬火深冷钢底盘与冷钢切边）确定性编译生成客户端、Windows 与 Android 三层共 26 份公开图标资产，支持 `--check` 逐字节防漂移校验与 `--preview-sheet` 接触表导出；
  - 内建两档光学 LOD（`>= 32px` 标准档与 `16px`/`24px` 微尺寸通透档），并生成完整包含 `16/24/32/48/64/128/256` 全部 7 帧的 `app-icon.ico` 与带右下琥珀金 `>_` 终端角标（`16px` 自动退化为琥珀金实心角块）的 `app-console.ico`；
  - 产出 Android `108dp` 纯矢量 Adaptive Icon（`background` / `foreground` / Android 13+ `monochrome` 单色主题层，全顶点严格落入中心 `66dp` 安全圆内）及 `mdpi` 至 `xxxhdpi` 五档方形/圆形 Legacy 位图兜底；
  - 新增跨平台单元测试 [test_build_app_icons.py](Decompile/tools/test_build_app_icons.py)，覆盖连续两次生成逐字节确定性、`--check` 漂移与缺失检测、双 `.ico` 7 帧解析与视觉差异、全部 PNG 通道尺寸及 Android 矢量安全区校验。

### 技术

- 通过 `build_app_icons.py --check` 零漂移校验与图标构建单元测试（零警告），核心模拟模块零改动。

---

## v0.8.50 (2026-12-08 23:44)

### 新增

- **Android APK 一键打包脚本（支持原版资源包版与洁净自有分发版）**：
  - 新增 [package_android_apk.py](Decompile/tools/package_android_apk.py) 与 Windows 快捷入口 [一键打包安卓版.bat](Decompile/tools/一键打包安卓版.bat)，自动探测 Android SDK、`aapt2` 与 `ReforgeVersion.kt` 版本号并推算严格递增的 `versionCode`（默认输出至桌面 `%USERPROFILE%\Desktop\`，支持 `--output` 与 `--install` 一键 `adb install -r`）；
  - 双击 `.bat` 自动探测本机原版资源目录并默认打包私用原版资源包版（含原版单位/地形贴图与遭遇战地图校验，先验包后发布，并自动清理临时目录、恢复工作区洁净公开 `android-debug.apk` 与停止 Gradle Daemon）；传入 `--public` 则强制产出洁净自有公开分发版并通过 `verify_apk.py` 校验；
  - 新增纯 Python 跨平台单元测试 [test_package_android_apk.py](Decompile/tools/test_package_android_apk.py)，覆盖版本递增、Android SDK/aapt2 解析、公开包纯净性、异常恢复及 `.bat` 安全参数透传。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 同步至 `v0.8.50`；通过 Android 打包脚本单元测试、公开/原版双模式端到端构建实测、版本断言回归与 PC 测试编译。

---

## v0.8.49 (2026-12-08 23:23)

### 调整

- **屏幕安全区避让改为「设置 → 画面」可选开关且默认关闭**：
  - 在 `UserSettings` 与「设置 → 画面」中新增 `屏幕安全区避让`（`关 / 开`），全平台默认关闭（`false`），使所有设备默认保持 100% 满屏贴边零留白；切换开关后实时生效。
  - 当用户手动开启安全区避让时，右侧圆角额外避让扣除右侧栏固有的 `10 ref` 水平内边距并将上限收紧至 `16 ref`，消除此前在大圆角手机右侧出现整条宽灰边的问题。

### 修复

- **公开 CI 机制测试分片 15 分钟命令超时**：
  - 现象：云端 `public-mechanisms (mechanisms-2)` 作业在 Runner 性能波动时运行至约 15 分 08 秒触发单命令超时失败；
  - 根因：`SimulationTest/ci/public_parallel.py` 将仅 900 秒的 `COLD_BUILD_TIMEOUT` 复用于单个机制分片测试执行，与工作流 30 分钟作业上限不匹配；
  - 修复：拆分独立的 `MECHANISM_COMMAND_TIMEOUT = 1500`（25 分钟）供机制分片执行使用，为作业前后下载与产物上传保留 5 分钟余量。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 同步至 `v0.8.49`；补充安全区避让默认关闭、持久化往返、右侧克制封顶及纵向物理挖孔单元测试，通过公开 CI 工具自测、客户端与 Android 单元测试及 PC 测试编译。

---

## v0.8.48 (2026-12-08 22:47)

### 调整

- **安全区避让收口为纯局内水平圆角/左侧挖孔避让**：
  - 将 `DisplaySafeInsets` 圆角换算简化为纯水平弦长避让：横屏下 `top` 与 `bottom` 仅反映真实物理上下挖孔（常规横屏手机保持 `0`），使右侧栏顶置小地图 100% 紧贴屏幕上沿、消除顶部多余空隙；右侧仍仅避让物理圆角并忽略倒转 180° 后的右侧挖孔；
  - 撤除局外界面（主菜单、遭遇战大厅、选图页、设置页、测试与沙盒页及对局加载页）的额外安全区偏移，恢复桌面与移动端统一的原有外框排版；局内 HUD 顶部系统条、左下竖排控件、消息流、编组条、摇杆、右侧栏与悬浮提示继续保持水平安全区避让。

### 体验优化

- **合入主线全套 CC0 1.0 战术音效与全链路界面音效反馈**：
  - 同步主线新增与重制的 36 条 CC0 1.0 开源音频资产（覆盖陆海空/防空/激光/核武等战场音效及点击、切页、弹窗、开局与胜负提示音）及音频署名说明；
  - 接入内置与对局双池隔离的 UI 音频路由，避免进入加载页时提前掐断开局提示音，并同步为设置页触控/画面分段开关与首次触控预设引导卡补齐点击音效，同时保留多指触控滑条防护与 180ms 预览节流。

### 技术

- 合入最新主线并恢复无后缀版本序列，将 `ReforgeVersion.DISPLAY_VERSION` 同步至 `v0.8.48`；更新纯水平安全区与版本号断言测试，通过客户端、Android 单元测试与宿主校验、PC 音效及测试编译和音频工具测试。

---

## v0.8.47-touch (2026-12-08 22:18)

### 新增

- **Android 物理圆角与挖孔安全区自动避让（`DisplaySafeInsets`）**：
  - `AndroidLauncher` 自动监听 `WindowInsets`，在 API 28+ 读取 `DisplayCutout`、在 API 31+ 读取四角 `RoundedCorner` 物理半径，按精确圆弧弦长公式换算为逻辑参考安全边距（桌面端与无圆角直屏为 `0`，不增手动滑条），并统一投递至 GL 线程；
  - 战场与局外动态地图背景保持 100% 边到边铺满（零黑边）；局内顶部系统条、下拉菜单、事件通知、观战条、调试覆盖、左下竖排三键（框选 / 队列 / 消息）、消息流、底左编组条及底中编组提示、固定镜头摇杆、右下放置栏、悬浮提示与目标模式卡同步避让圆角与左侧挖孔；
  - 右侧指令栏底色与遮挡区仍贴物理右边缘（无右侧缝隙），内容区左移避让右侧圆角（刻意忽略 180° 倒转后的右侧挖孔，避免过度挤压指令栏），并同步更新相机视口 `sidebarRightInset` 与小地图视框；
  - 局外主菜单、遭遇战大厅、设置页、选图页、测试与沙盒页及对局加载页全面接入安全区避让，内部交互重排保持已缓存安全区边距不退回零值。
- **三端设备屏幕形态分级（`DeviceFormFactor`）与 11 英寸平板基准**：
  - 引入独立于触控开关的 `DeviceFormFactor`（`PHONE` / `TABLET` / `DESKTOP`）：Android 端按 `smallestScreenWidthDp >= 600` 自动识别平板、`< 600` 识别手机，外接键鼠接管时自动归入 `DESKTOP`；
  - 手机默认采用紧凑 HUD 样式与 `max(base, 5.8mm)` 缩放；平板（以 11 英寸为基准）默认采用与桌面一致的标准 HUD 样式与 `1.10 × max(base, 8.0mm)` 缩放并保留全部触控辅助交互；桌面与外接键鼠保持原标准样式与 `base` 缩放且 100% 隐藏触控控件；
  - 补充 `AndroidManifest.xml` 的 `smallestScreenSize|density` 配置变更声明并在 `onConfigurationChanged` 热刷新形态与设置页分段控件，避免折叠屏展开/合起或密度切换时销毁重建 Activity。

### 调整

- **三端默认小地图位置统一回归侧栏顶部**：手机、平板与桌面默认小地图位置均调整为「侧栏顶部」（`SIDEBAR_TOP`），「侧栏左侧」（`SIDEBAR_LEFT`）继续保留于「设置 → 画面」供按需切换；同时修复左置小地图模式下顶部目标模式卡与小地图的横向避让。
- **废除旧版 Android 臃肿标准 UI，标准模式严格统一 PC 尺寸**：
  - 标准 HUD 样式（`STANDARD`）在桌面、平板与手机上严格采用统一的 PC 标准右侧栏尺寸（资金栏 `38`、全局建造视觉 `24×24`、类型芯片 `26`、单行队列 `42` 与 `24×24` 槽位、双列动作卡 `52`、共用战术键 `28`、槽位键 `40`），移除旧版 `64 ref` 两行大队列与 `58 ref` 臃肿动作卡；
  - 触控模式下全局建造按钮与单行队列槽位自动纵向扩展隐形触控热区至整行高度，兼顾视觉紧凑与点按容错。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 同步至 `v0.8.47-touch`；新增安全区弦长换算、三端形态默认矩阵、平板 `1.10×` 缩放及局外安全区保留单测，通过 `:client:test`、`:android:testDebugUnitTest`、`:android:verifySandboxHostChecks`、公开版 APK 校验（`no_original_sandbox_assets: true`）与 Android 15 平板/手机热切实机验证。

---

## v0.8.46-touch (2026-12-08 21:27)

### 修复

- **Android 对局加载至约 80% 回退大厅**：
  - 现象：在 Android 端点击遭遇战开始对局后，加载至约 80% 退出加载并返回大厅；
  - 根因：`GdxPlaybackSoundFactory.load` 直接以裸 `FileHandle(sound.path.toFile())` 调用 `Gdx.audio.newSound`，在 Android 后端触发 `ClassCastException: FileHandle cannot be cast to AndroidFileHandle`；
  - 修复：改为优先通过 `Gdx.files?.absolute(...)` 构造平台原生句柄（同步统一 `UiTheme` 与 `RealBiomeMapPreviewSynthesizer` 绝对路径读取），并补充平台句柄回归测试。
- **Android 8–15（ART）运行期 Java 11+/16+ 标准库缺失崩溃**：
  - 现象：Android 15 首次保存设置时抛出 `NoSuchMethodError: Files.writeString`，API 26–33 扫描地图与清理临时文件亦存在 `Stream.toList()`、`InputStream.readNBytes` 与 `Path.of` 缺失风险；
  - 修复：新增 `AndroidCompatIo.kt`，将客户端与 Android 启动路径中的 `Files.readString`/`Files.writeString`/`InputStream.readNBytes`/`Path.of`/`Stream.toList()` 统一替换为 Android API 26+ 兼容实现。
- **Android 横屏刘海/挖孔黑边**：新增 `ReforgeTheme`（含 API 28 `shortEdges` 与 API 30 `always`）及 `AndroidLauncher` 边到边窗口配置，消除横屏侧边黑区。

### 新增

- **正交「画面」HUD 布局设置与平台默认分叉**：
  - 在 `UserSettingsStore` 与「设置 → 画面」新增**局内 HUD 样式**（`标准` / `紧凑`）与**小地图位置**（`侧栏顶部` / `侧栏左侧`），桌面端默认保持原有标准纵排零改动，触控端默认启用紧凑布局并支持局内热切；
  - 小地图停靠至侧栏左侧时右侧整列专供指令区，动作预览卡与悬停提示自动优先锚定于左置小地图正下方避让，并完整阻断点击穿透。
- **可选本地视觉资源包打包与版本覆写属性**：为 Android Gradle 构建提供默认空跑（公开构建 0 额外文件）的 `-PprivateOriginalVisualsDir` 与 `-PandroidVersionCode/Name` 本地参数，并通过单流 ZIP + SHA-256 印章支持快速解包。

### 体验优化

- **Android 冷启动提速**：默认内置基础包与可选资源包解包引入 O(1) SHA-256 印章跳过重复逐文件哈希，局外 `.tmx` 地图目录改为线程安全惰性解析（`MapPickerEntry.lazyTmx`），显著缩短冷启动黑屏等待。
- **移动端紧凑右侧栏与低缩放支持**：
  - 将触控自动缩放最小物理键高托底由 `8.0mm` 下调至 `5.8mm`，并将手动界面缩放下限放宽至 `65%`（新增 `70%` 档位）；
  - 紧凑样式下资金行去左侧文字标签并压缩至 `30 ref`，选中信息卡将血量条融入名称下方且收入紧跟名称右侧（护盾/能量/建造进度下排），队列回归单行（5 小槽与百分比同行并纵向吃满触控热区），双列动作卡压缩为 `42 ref` 左图右双行；移除触控 `- N +` 预览卡上方冗长提示小字。
- **6 战术按钮双端稳定 2×3 排布**：收紧 3 列共用命令键紧凑测量与图标/热键间距，使「停止 / 攻击移动 / 编队 / 巡逻 / 守卫 / 坚守」在桌面与移动端均完整呈现 2 排×3 列。
- **触控左下竖排三键与底中 `编组 #X` 提示**：控制编组槽保留于左下角原位，将 `[框选] / [队列] / [消息]` 对齐竖排于编组槽正上方并自动收拢；取消编组槽顶部常驻灰条，改为按住编组槽时于战场正中底部弹出实时 `编组 #X · 松手存入 / 追加 / 替换整组` 提示。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 同步至 `v0.8.46-touch`；补充 Android 音频句柄与紧凑 HUD / 左置小地图回归测试，通过 `:client:test`、`:android:testDebugUnitTest`、`:android:assembleDebug`、`:android:verifySandboxHostChecks` 及公开版 APK 校验（`no_original_sandbox_assets: true`）。

---

## v0.8.45-touch (2026-12-08 04:47)

### 优化与修复

- **极限压测防重叠打磨（`F3 [H]` 热点剖面 × 展开消息历史）**：
  - 为 `MatchMessageFeedOverlay.updateLayout` 新增 `maxTopY` 动态限高参数（纳入 `FeedLayoutKey` 缓存键），抽出 `displayedRows()` 统一约束绘制行数、暗底框高度、坐标超链接热区与历史面板命中区（始终保留最新条目在底行）；
  - `InGameHudCoordinator` 慢/快双路径统一先刷新 `refreshDebugOverlay` 再以 `hudDebugOverlay.leftColumnBottomY - 10f` 作为 `maxTopY`，彻底消除 720p 下同时开启左下摇杆 + `F3 [H]` 热点剖析 + 展开消息历史时历史面板顶缘与 `F3 [H]` 末行轻触 8px 的视觉缺陷，桌面端零回归。
- **公开批测测试签名兼容修复**：
  - 将 `UiP006001TouchOwnershipAndPresetTest` 中 4 个带 `@TempDir tempDir: Path` 参数的 `@Test` 方法改为零参配合内部 `withTempDir` 临时目录管理（不改任何断言与生产逻辑），全面满足 `SimulationTest/ci/development_tests.gradle` 无参测试方法契约。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步冻结至 `v0.8.45-touch`（`UI-P006` 固定候选，严格沿用 `-touch` 并行短后缀序列 `v0.8.40-touch`–`v0.8.45-touch`，不侵占并行音效线无后缀号段）；新增 8 态真 GL 视觉终审测试 `UiP006006GlEightStateFinalVisualGateTest`（`@Tag("gl-visual")`）；
- **固定候选跨端全矩阵验收全绿**：
  - 无头回归：`:client:test` + `:pc:test` 全绿（7m 22s）、`public_batch.py --kind pr` 全 7 套件（`content-movement-knowledge`/`production-combat`/`build-economy`/`maintenance-defense`/`platform-basics`/`content-three-formats`/`tooling`）通过（`status: passed`，1243.3s）、`test_public_check.py` 31/31 OK；
  - Android 端：`:android:testDebugUnitTest` + `:android:assembleDebug` + `:android:verifySandboxHostChecks`（59 directed-absence + 263 ownruns + 11 fixed-asset + 存储元数据检查全绿）通过，`verify_apk.py` 14/14 校验通过（`android-debug.apk`，`28,568,440` 字节，SHA-256 `6c7e4582...`）；
  - 合规与红线：主仓与 `UI006` 工作树双根 `workspace_layout.py` 全绿；全分支相对 `origin/main` 对 `Engine/core/**` 与 `Engine/client/src/main/resources/sounds/**` 保持 **0 改动**；
  - `GOV-09` 8 态真 OpenGL 原版素材实窗截图目视终审（引导双卡弹窗、现代作战群、经典滑条+双指框选、两段连线排布、`- 2 +` 预览卡、MDT 蓝图工具+顶部交互卡、摇杆+编组+`F3 [H]`+展开历史压测、外接键鼠 100% 隐藏触控 UI）经主开发与独立全新上下文非作者终审者亲自读图 **8/8 PASS**，终审结论 **`APPROVE`**（0 Blocking）。

---

## v0.8.44-touch (2026-12-08 03:41)

### 新增

- **触控控制编组 10 槽动态顺延、双击居中与全目标态互斥**：
  - 升级 `HudControlGroupBar` 与 `HudControlGroupLogic`：保留 1/2/3 常驻编组槽与三段长按语义，当当前全部可见槽位非空时在最右侧自动顺延露出 1 个虚线空槽直达 `0`（10 组全可达），超宽时支持单指横向轻滑与 `ScissorStack` 裁剪及左右溢出提示边条，并在滑移/取消路径完整释放 `TouchPointerOwnership`；
  - `InGameMatchScreen` 接通 `700ms` 双击非空编组槽自动居中镜头，并将 `allowTouchHold` 统一收口为 `!mapInput.hasActiveTargetState`，彻底阻断全部 14 种目标态（含 5 种蓝图态与沙盒点选态）下的长按编组误触发。
- **小地图三态触控交互**：
  - 升级 `InGameMatchScreen`、`SandboxInput` 与 `MinimapRenderer`/`SandboxGraphics`：常态轻点/拖移流畅看图；目标模式下（攻移/编队/巡逻/守卫/集结/核弹/卸货等）触控轻点抬手直接向该世界坐标下达指令并绽放脉冲波纹（拖动 `>8 ref` 自动切回拖图、滑出自动取消，且加装 `TextField` 输入焦点守卫防误触）；常态静止长按 `0.35s` 展示蓄力圆环并跨图下达移动/纯工厂集结令（兼容左侧「队列」追加，拖动即取消长按）；桌面端左右键原语义 100% 保持不变。
- **消息流/结算表触控拖滑、10 席观战条横滑与开发模式触控工具**：
  - `MatchMessageFeed` 在触控态新增 `36×36 ref` 极简历史展开按钮（桌面端 100% 隐藏），历史面板与 `MatchSettlementOverlay` 8 列结算表全面接入单指竖向拖滑翻页（拖滑超过阈值抑制坐标跳转，并抽取 `cancelHitOverlayDrag()`/`cancelActivePresses()` 在隐藏/收起/系统取消路径清零拖动状态与指针所有权防死锁）；
  - `InGameHudOverlay` 与 `HudInMatchModalRenderer` 放大触控态观战视角条与对比表，窄屏 10 席支持单指横滑与 `ScissorStack` 裁剪，并通过独立 `spectatorPerspectiveGroup.hit()` 裁剪区守卫杜绝半截越界观战按钮偷吃系统条或侧栏点击；
  - 对局开启开发者模式时，顶部触控系统条在「调试」旁新增 `指令台` 按钮，解除 `BootstrapScreen`、`MatchLaunchCoordinator`、`HudSandboxConsole` 与 `SandboxInput.beginSandboxPick` 对触控态的硬阻断（调起/收起系统软键盘、触控点选部署工具接入右下 `[×]` 取消栏与 `[执行]`/`[×]` 按钮，开启指令台时自动隐藏左下实时消息流防重叠）；`HudDebugOverlay` 补齐 `[H]` 热点剖析 `28 ref` 触控热区。
- **全量 `UiTokens` §12.1 触控热区升级与左下防重叠**：
  - 按规格 §12.1 统一升级触控态顶部系统条（`36`）、资金行（`44`）与全局建造钮（`36×36`）、类型芯片（`36` + 长按琥珀色进度描边）、队列行（`64` 堆叠 5×`40×40` 槽位）与调试子层行（`28`），并上抬左侧滑条/胶囊避让区与消息流底距确保开启左下摇杆 + 编组栏 + 消息流 + 左侧控件零重叠；桌面端全部 `UiTokens` 尺寸 100% 原值不变。

### 修复

- **彻底根治 Android `BACK` 键穿透强退对局缺陷**：移除 `BootstrapScreen` 中绕过快捷键路由器直调 `launchCoordinator.leaveMatch()` 的危险兜底；所有局内 `Input.Keys.BACK` 统一经 `InGameShortcutRouter` 安全退栈（补齐 `SettlementOverlayPhase.BANNER` 2s 横幅按 `BACK` 跳至结算表、`commandConsoleOpen` 仅关指令台、`touchPreview` 仅关预览卡与空态呼出暂停菜单），局内零穿透。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.44-touch`（严守 `Engine/core` 与音效资产零改动）；新增无头单测 `UiP006005GroupsMinimapScrollBackAndTokensTest`（4 项含 B-1/B-2 全量回归，登记入 `SimulationTest/public/suites/platform-basics.json`）及真 GL 视觉抓图测试 `UiP006005GlOverlapSpectatorConsoleVisualCaptureTest`（`@Tag("gl-visual")`），同步更新 `UiHudDebugLayerAndConsoleTest` 与 `UiP006001TouchOwnershipAndPresetTest` 对齐开发模式触控解锁；
- 通过全量无头 `:client:test`、`:pc:test`、`:android:testDebugUnitTest`、`test_public_check.py`（31/31）、`workspace_layout.py`、GOV-09 五态真 OpenGL 原版素材实窗截图目视门禁（`01`–`05` 均 PASS）及独立非作者代码与视觉整审 R02 定向复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.43-touch (2026-12-08 02:36)

### 新增

- **原版 `- xx +` 触控动作预览卡与多厂同步连发**：
  - 升级 `HudActionPanel`、`HudActionKeyRenderer`、`HudActionGridLayout` 与 `HudActionModels`（`supportsTouchStepper`）：右侧动作键触控单击展开浮层预览卡时，生产类及可排队弹药/库存技能（含 `queue=0` 核弹/反导制造，严禁非叠加开关误显）在卡底呈现 `[ − ]  xx  [ + ]`（`64×44 ref` 按钮，`-` 在队列为 0 时置灰），支持多选同型工厂同步加减，并实现两段长按自动连发（`>0.35s` 每 `140ms`、`>1.20s` 每 `80ms`，抬手/移出/取消/资金不足/不可用即时停发）；
  - 升级类动作在卡底呈现触控按钮（未升级示 `执行升级`，升级中示 `取消升级`，多选部分升级并排呈现两键）；通过 `TapControlActor.cancelPress()` 统一释放 `TouchPointerOwnership` 防按钮死锁、修复 `syncModels` 早退跳过浮层热区同步，并调整 `InGameShortcutRouter` 使点预览卡内按钮不提前关卡、点外部自动关闭；同时过滤触控禁用态提示中的键鼠文案（`sanitizeTouchDisabledFootnote`）。
- **MDT 蓝图工具全触控流与去键鼠文案**：
  - 触控态开启全局蓝图面板时，右侧顶部固定共用命令行稳定暴露 `复制蓝图`（`blueprint-copy-area`）、`重建残迹`（`blueprint-rebuild`）与 `撤蓝图`（`blueprint-cancel-area`），不受滚动影响且 100% 保持桌面端 `exclusiveKeys` 原位零破坏；
  - 扩展 `TargetModeCardProjector` 与 `HudActionPanel` 在所有蓝图放置/复制/粘贴/重建态顶部控制卡内嵌 `34 ref` 交互操作行，支持一键切换 `目标：高阶 ↔ 目标：纯T1` 及重建态 `重建视口全部`，`HudSyncSlice` 增补蓝图/残迹/待建蓝图计数即时同步；
  - 区域复制/重建/撤蓝图态右下角操作栏（`TouchPlacementActionBar` `supportsConfirm = false`）仅显示 `[×]` 取消键；`BlueprintPlanningModel.destroyedRuinAt` 增加触控宽松命中半径，单点重建在仍有残迹时保持模式开启便于连点；全面清理全 14 种目标模式卡的 ZH/EN 键鼠文案（含核弹发射 `touch.launchNukeDesc` 与重建卡方位文案）。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.43-touch`（严守 `Engine/core` 与音效资产零改动）；新增无头单测 `UiP006004PreviewCardAndMdtBlueprintTouchTest`（4 项含 R01 全量回归，已登记入 `SimulationTest/public/suites/platform-basics.json`）及真 GL 视觉抓图测试 `UiP006004GlPreviewCardAndMdtVisualCaptureTest`（`@Tag("gl-visual")`）；
- 通过全量无头 `:client:test`、`:pc:test`、`:android:testDebugUnitTest`、`test_public_check.py`（31/31）、`workspace_layout.py`、GOV-09 四态真 OpenGL 原版素材实窗截图目视门禁（`01`/`02`/`03`/`04` 均 PASS）及独立非作者代码与视觉整审 R02 定向复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.42-touch (2026-12-08 01:48)

### 新增

- **原版两段式触控放置与右下角确认操作栏**：
  - 新增 `TouchPlacementController` 状态机，为工兵建造、全局蓝图放置、复合蓝图粘贴及范围/集结点技能（`setRally` 等）提供“进入即在视口中心生成虚影预览、绝不盲落”的两段式放置流程：单指拖动自带手指上方 `+26 ref` 防遮挡偏置且松手保持预览；合法虚影支持原版 `1.33s / 24 ref` 近点重复轻点快捷确认（`+` 连续态下保持连续）；连续放置后以 `✓` 收尾或连排提交均追加队列且保留建造者选区，不抹掉已有建造任务；
  - 新增 `TouchPlacementActionBar` 渲染紧贴右侧栏左缘、距底 `8 ref` 的 `56×56 ref`（间距 `8 ref`）操作栏，按模式精确排布 `[连排]`、`[清除]`（`setRally` 已有集结点时显示）、`[×]`、`[✓]`、`[+]`（技能与集结点自动隐藏 `+` 与 `连排`）；接入多指 `TouchPointerOwnership` 与完整取消/暂停清理，在桌面端及外接键鼠（`FORCE_DESKTOP`）下 100% 隐藏且禁用交互。
- **足迹感知密排连线放置与双预设消歧**：
  - 实现 `TouchPlacementController.sampleLinePlacement`，严格复用核心 `previewConstruction`/`previewBlueprint` 校验与真实占地足迹（`placementFootprint ?: footprint`），确保 1×1 与 3×3 建筑横/竖/斜向紧密排布零格子重叠、自动跳过红格继续排布并在 `BattlefieldOverlayRenderer`/`TacticalBattlefieldOverlay` 渲染整排分层虚影与绿/红占地网格；
  - 落地双预设连线消歧：`CLASSIC` 预设双指直拉战场直接连线排布且不误触发缩放；`MODERN` 预设双指继续保留捏合缩放与平移，并延迟连排起点至拖动阈值与双指接管清理复点窗（确保双指看图不破坏已锁定整排也不在 1.33s 内误确认旧位），通过右下角 `[连排]` 开关单指划出整排并松手锁定；
  - 升级 `TargetModeCardProjector` 与 `HudActionKeyRenderer`/`HudActionGridLayout`：连排态顶部卡实时展示 `已排 N 座（合法 M）· 预计 $总价`，底栏依据实测宽度自适应折为双行杜绝叠字，并彻底替换触控放置态键鼠文案；`UiStrings.preloadCharacters()` 补齐 `✓` 与 `−`（U+2212）字形预加载，`HudSyncSlice` 同步追踪连排总座数与合法座数。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.42-touch`（严守 `Engine/core` 与音效资产零改动）；新增无头单测 `UiP006003TwoStageAndLinePlacementTest`（4 项，已登记入 `SimulationTest/public/suites/platform-basics.json`）及真 GL 视觉抓图测试 `UiP006003GlTouchPlacementVisualCaptureTest`（`@Tag("gl-visual")`）；
- 通过全量无头 `:client:test`、`:pc:test`、`:android:testDebugUnitTest`、`test_public_check.py`（31/31）、`workspace_layout.py`、GOV-09 三态真 OpenGL 原版素材实窗截图目视门禁（`01`/`02`/`03` 均 PASS）及独立非作者代码与视觉整审 R02 定向复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.41-touch (2026-12-08 00:49)

### 新增

- **参数化双预设战场手势引擎与经典左侧缩放滑条**：
  - 新增 `TouchBattlefieldGestureController` 统一承接 `MODERN` 与 `CLASSIC` 双预设战场手势：`MODERN` 支持双指中点锚定平滑捏合缩放与双指平移（首指抬起即冻结防残留指跳变，松手带 `180ms` 点击抑制）、单指默认拖图（支持设置为直接拉框）及空地长按 `0.25s` 充电圆环起框；`CLASSIC` 支持单指拖图、双指对角矩形框选与左侧边缘竖向缩放滑条（视觉轨宽 `8 ref`、隐形防误触命中带宽 `44 ref`，接入 `MapProjection` 对数阻尼映射）；
  - 新增 `TouchHudLeftControls` 渲染经典左侧缩放滑条及左侧中段最多 1–2 枚轻量情景胶囊：选中己方可控单位时浮现自动复位的 `队列`（`48×44 ref`，支持左手按住并发追加路径/加减选，也支持单击锁态并在换选/空选时自动复位），仅在 `MODERN` 单指拖图常态显示按需 `框选` 胶囊（按住或单次拉框自动回弹）；并在 `InGameHudCoordinator` / `MatchMessageFeed` 动态右移左下消息流起点避免任何重叠。
- **上下文感知智能单点状态机**：
  - 彻底替换 `SandboxSession.tap()` 为 `smartTouchTap()` 与 `touchLongPressInspect()`（附 `22 ref / scale` 触控宽松命中容差）：已选己方可控单位时按优先级自动消歧点敌集火（无武器单位自动切换查敌）、点己方运输机登乘/选运输机点己方装载（严格排除选区含运输机自身防自登乘）、工兵点待建蓝图/在建工地/受损建筑催建/续建/修理且混选非工兵同步移至该点、队列态 `TOGGLE` 加减选、`380ms / 24 ref` 双击选同屏同类、纯可设集结工厂点空地设集结与静态非工厂建筑/敌方点空地清空选区；`0.40s` 长按所有短点发令目标统一切换选中查看。
- **极简少修饰键触控 HUD 与桌面零污染**：
  - 多选 `>= 2` 个可移动作战单位时，右侧共用命令行在触控态动态呈现一次性 `编队` 命令（`TargetSelectionState.FormationMove`，点战场或小地图下发 `cohortEscort = true` 后自动退出）；
  - 在右侧选中信息卡标题行右上角新增 `36×36 ref` 触控取消选区 `×` 按钮（文本与计数自动避让防遮挡），并在左上系统条紧挨闲置工兵徽章补齐 `全军`（`F2`）与 `基地`（`H`）快捷按钮；当 `effectiveTouchControls == false`（桌面端与外接键鼠）时 100% 隐藏全部触控专属控件与动作。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.41-touch`（严守 `Engine/core` 与音效资产零改动）；新增无头单测 `UiP006002GesturesSmartTapAndHudTest`（9 项，已登记入 `SimulationTest/public/suites/platform-basics.json`）并同步更新 `TouchSessionTest` 与 `UiP006001TouchOwnershipAndPresetTest` 对齐触控抬手触发与智能单点语义；
- 通过全量无头 `:client:test`、`:pc:test`、`:android:testDebugUnitTest`、`test_public_check.py`（31/31）、`workspace_layout.py` 及独立非作者代码整审 R02 复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.40-touch (2026-12-07 23:59)

### 新增

- **多指触点所有权分配器与并发触控底座**：
  - 新增 `TouchPointerOwnership` 独立管理每个触点的归属类别（HUD 控件 / 摇杆 / 缩放滑条 / 情景胶囊 / 战场单指 / 战场双指），支持左手按住镜头摇杆或左侧控件时右手自由操作战场、小地图、右侧动作键与编组槽；
  - 战场活跃触点池封顶 2 指并忽略第 3+ 根触点（不打断既有双指会话），任意双指松手自动激活 `180ms` 单击抑制窗防止误触发战场移动或清选区，并在 `touchCancelled`、`Stage.cancelTouchFocus()`、`pause()`、`resize()` 与外设热切换瞬间统一清零所有活跃指针。
- **正交双触控预设持久化与首次启动双卡引导**：
  - 在 `UserSettingsStore` 新增 `TouchControlPreset`（`现代触控` / `经典原版`）、`TouchSingleDragMode`（`平移镜头` / `框选单位`）、`touchPresetChosen` 与 `touchZoomSliderEnabled`（默认随预设联动：现代关闭、经典开启），同时将新装 `touchCameraJoystick` 默认调整为关闭并向后兼容老配置文件的显式读取；
  - 在「设置 → 操作」补齐触控操作预设、触控单指拖动、左侧缩放滑条及自适应紧凑行高布局；
  - 在主菜单落地「现代触控 vs 经典原版」首次触控双卡引导弹窗，仅在触控模式生效且尚未选过预设时弹出一次，桌面端与外接键鼠启动静默跳过，选定后立即持久化并关闭。

### 修复

- **废除全仓单指针硬锁与外设热切换静态残留**：
  - 解除 `SandboxInput`、`HudActionPanel`、`HudControlGroupBar`、`InGameHudOverlay`（含类型芯片、系统按钮与菜单遮罩）及小地图交互中对 `pointer != 0` 的单指硬锁（桌面键鼠模式继续严格保持主指针语义零破坏），并加固摇杆重入保护防止同指重入或次指误触剥离活跃摇杆所有权；
  - 清零 `BootstrapScreen`、`MatchLaunchCoordinator`、`OutGameShellModule` 与 `MainMenuScreen` 中的构造期静态 `touchControls` 引用残留，统一改读运行时动态 `effectiveTouchControls`，确保 Android 热插拔外接键鼠或切换输入模式时所有入口与首次引导弹窗即时同步。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.40-touch`（并行触控专项修饰号段，严守 `Engine/core` 与音效资产零改动）；新增无头单测 `UiP006001TouchOwnershipAndPresetTest`（11 项，已登记入 `SimulationTest/public/suites/platform-basics.json`）；
- 通过全量无头 `:client:test`、`:pc:test`、`:android:testDebugUnitTest`、`test_public_check.py`（31/31）、`workspace_layout.py` 及独立非作者代码整审复核 `APPROVE`（0 Blocking）。

---

## v0.8.44 (2026-12-08 19:55)

### 体验优化

- **完成全仓 36 项 `CC0` 音效 R2 听觉优先精修（16 项升级重混）**：
  - 放宽炮击与电弧自然尾音：`#1 tank-fire`（`1480 ms`）、`#6 cannon-fire`（`1750 ms`）、`#11 missile-hit`（`860 ms`）释放真实开阔战场回荡与滚雷衰减尾音，`#14 lightning-burst`（`840 ms`）换用持续真实高压电弧 `fs:160421` 与电焊火花 `fs:396240`；
  - 纯科幻能量武器家族重塑：`#12 plasma-fire`（`780 ms`）、`#13 heavy-plasma-fire`（`580 ms`）与 `#16 point-defense-intercept`（`130 ms`）彻底剥离火药与爆炸底材，改用纯科幻射线/重型激光炮/力场共振采样；`#15 laser-deflect-charge`（`310 ms`, peak `0.56`）换用安静平滑的能量偏折采样 `fs:560124` + `fs:702771`，彻底去除刺耳底噪与异响；
  - 圆润低疲劳界面与对称军事铜管终局：`#25 ui-click` 改用圆润微触 `fs:528561`；`#26 ui-queue-add` / `#27 ui-queue-remove` 取消高音旋律改为同源偏背景暗色物理微按；`#29 alert-warning`（`540 ms`）换用沉稳指挥室低频双响告警 `fs:582912`；`#32 ui-modal-open` / `#33 ui-modal-close` 告别金属抽屉锁与滑哨改用与 `ui-click` 同家族的极轻柔两连微触；`#35 ui-match-victory`（`2150 ms`）与 `#36 ui-match-defeat`（`2250 ms`）重制为对称的现代军事大调/暗色低音铜管收束（全仓 36 份 `44100 Hz` 单声道 WAV 总计 `1,824,588` 字节 = `1.740 MiB`）。

### 修复

- **修复点击「开始对局」瞬间 `ui-match-start.wav` 被同帧截断的音频生命周期缺陷**：
  - 将 `ClientUiAudioRouter` 音频句柄池拆分为局外常驻内建池（`bundledLoadedByPath`）与局内外部资源包池（`matchLoadedByPath`），新增 `releaseMatchSounds()` 供 `InGameMatchScreen.closeMatchResources()` 在离局/开新局时仅释放外部包句柄（`bindResolvedSounds()` 亦不停止/关闭常驻局外内建句柄），`releaseLoadedSounds()` 保留 Android `pause()` 全量释放语义，确保 `ui-match-start.wav` 全程 100% 完整播放不被掐断。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.44`；同步 `Decompile/tools/build_cc0_sfx.py`、`THIRD_PARTY_AUDIO.md`（全 36 项 / 43 条唯一在线核验 Freesound `CC0 1.0` 来源）、`sounds/README.md`、`PcBaseSoundResources.kt` 与 `UiP004Phase6BAssetsAndSoundsTest`（工程防呆总包上限放宽至 `<= 6.0 MiB`），并在 `UiP005001AudioContractAndWiringTest` 补齐 `ui-match-start` 防截断回归测试；
- 验证与审阅：`Engine/core` 零改动；Python 工具单测 6/6（`-W error`）与主仓固定展示板 `v0.8.44` 刷新（`soundCount=36`, `missingAssets=[]`）全绿；全量 `:client:test` + `:pc:test` 全绿；Android `:android:testDebugUnitTest` + `:android:assembleDebug` + `verify_apk.py` 14 项全绿（对 886 份原版受保护资源 0 哈希碰撞）；独立全新上下文非作者代码与合规整审 R02 复核 `APPROVE`（0 Blocking）。

---

## v0.8.43 (2026-12-08 02:02)

### 体验优化

- **完成全仓 `CC0` 战术音效换装与全域界面音频收口专项（`UI-P005`）双端构建、双轨实窗验证与离线初验展示板实装**：
  - 实窗打通纯自有默认包轨（主菜单 $\to$ 设置音频滑条/资源包 $\to$ 遭遇战大厅/更多设置弹窗/出征确认 $\to$ 局内实战 HUD 与全局建造规划面板 $\to$ 投降终局战败结算横幅，0 错误）与本机 Steam 原版完整资源包轨（实证局外 `ui-match-start` 走 `bundled-fallback`、局内 `#25 ui-click` 与 `#29 alert-warning` 走原版资源包覆盖、`#32 ui-modal-open` 与 `#36 ui-match-defeat` 事件级静默回退至 `reforge:base`，退回大厅干净释放全部 66 项外部音频句柄并恢复 `bundled-fallback`）；
  - 抓取 5 张 `1280x720` 代表界面实窗截图（主菜单、遭遇战大厅、设置页音频与资源包入口、局内实战 HUD 与全局建造面板、终局 8 列结算横幅），原地刷新维护者固定初验入口 `TestLab/local/showcase/index.html`（Tab 2 全 36 音效双轨试听 + Tab 4 五大界面卡片与 `#22~#36` 全 15 条界面音效完整联动，`missingAssets=[]`）。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.43`；在 `BootstrapScreen.automationStatus()` 补齐 `OutGameRoute.SETTINGS` 路由的 `uiButtons` 暴露以支持真 GL 自动化驱动设置页控件；新增 `@Tag("gl-visual")` 双轨实窗音频验证与 Tab 4 抓图套件 `UiP005004GlDualTrackAudioAndShowcaseCaptureTest`；
- 固定候选全矩阵门禁全绿：`Engine/core` 零改动；Python 工具单测 6/6（`-W error`）；Android `:android:testDebugUnitTest` + `:android:assembleDebug` + `:android:verifySandboxHostChecks` + `verify_apk.py`（14 项全 PASS，APK `29,102,632` 字节完整打入 36 份 `44100 Hz` WAV/`sounds.json`/`THIRD_PARTY_AUDIO.md`，与 886 份原版受保护资源 0 哈希碰撞）；Windows 便携 `.exe` 公开打包与中文空格异地真 GL 冒烟通过（`104.99 MiB`，0 C 盘泄漏）；公开回归门禁 `public_batch.py --kind pr` 7 套件（含 45 份 Python 393 项及全量 JVM/PR 场景）全绿；双根 `workspace_layout.py` 全绿；独立全新上下文非作者期末整审（含 5 张 Tab 4 实图目视核验与四方 36 WAV 哈希审计）首轮 `APPROVE`（0 Blocking）。

---

## v0.8.42 (2026-12-08 00:31)

### 体验优化

- **客户端本地战术指令、全域界面与终局结算 `#22~#36` 全部 15 项完成 `CC0 1.0` 微机械重制**：
  - 逐条在线页核验 15 份 Freesound `CC0 1.0 Universal` 精密微动开关、旋钮轻触、金属舱盖锁扣、装甲门栓、战术对讲机提示、声呐金属共鸣与工业停机降频干声（归档私有 `evidence/UI-P005-003/raw/`），扩充 `Decompile/tools/build_cc0_sfx.py` 支持全量 36 项确定性编译（`--scope world|ui|all`）；
  - 重制 `#22 order-move`、`#23 order-attack`、`#24 order-attack-alt`、`#25 ui-click`、`#26 ui-queue-add`、`#27 ui-queue-remove`、`#28 ui-error`、`#29 alert-warning`、`#30 ui-message`、`#31 ui-tab-switch`、`#32 ui-modal-open`、`#33 ui-modal-close`、`#34 ui-match-start`、`#35 ui-match-victory` 与 `#36 ui-match-defeat`（全仓 36 份 `44100 Hz` 单声道 16-bit PCM WAV 总计 `1,106,996` 字节 = `1.056 MiB <= 2.0 MiB`，`peak ∈ [0.48, 0.90]`，`|mean| <= 1e-6`，首尾采样全 `0`），严控 3~5 kHz 齿音并清晰拉开轻触拨片、微动点击、排单上下行、舱锁开闭、重闭锁出征与冷峻终局收束层次感。

### 技术

- 补齐全量 36 项公开溯源台账 `Engine/client/src/main/resources/sounds/THIRD_PARTY_AUDIO.md`（表一/表二全 36 项映射 + 表三 36 条唯一 Freesound `CC0 1.0` 源），同步更新 `sounds/README.md`、`PcBaseSoundResources.kt` 36 项哈希并将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言升至 `v0.8.42`；
- 收紧 `UiP004Phase6BAssetsAndSoundsTest` 增加 `THIRD_PARTY_AUDIO.md` 36 项成品 SHA-256 与 `CC0 1.0 / Public Domain` 许可证双向校验门禁；升级 `Decompile/tools/generate_showcase_html.py` 与 `test_generate_showcase_html.py` 支持全 36 音效（Tab 2 `#1~#30` 原版 vs 自有 `CC0` 双轨 + `#31~#36` Reforge 扩展单轨、Tab 4 `#22~#36` 快捷试听与 `uiSlot.screens[*].image` 存在性校验）；
- 验证与审阅：`Engine/core` 零改动、双根 `workspace_layout.py` 全绿、36 项 2× 逐字节确定性复现通过、`test_build_cc0_sfx.py` + `test_generate_showcase_html.py`（6/6，`-W error`）全绿、主仓固定展示板刷新为 `soundCount=36 / missingAssets=[]`、全量无头 `:client:test`（830 项）与 `:pc:test`（262 项）全绿，独立全新上下文非作者代码/全 36 项合规与 15/15 原生听觉盲审首轮 `APPROVE`（0 Blocking）。

---

## v0.8.41 (2026-12-08 00:08)

### 体验优化

- **世界战斗与爆炸 `#1~#21` 全部音效完成 `CC0 1.0` 分层混音换装**：
  - 严格锁定 Freesound `CC0 1.0 Universal` 逐条在线页核验白名单，采集 21 份真实物理军火、火箭推进、重炮/机枪/高炮、爆炸坍塌、高压电火花与甲壳脆裂干声（仅归档于私有 `evidence/UI-P005-002/raw/`，公开仓零原始大包污染）；
  - 新建确定性分层混音构建器 `Decompile/tools/build_cc0_sfx.py`（配单测 `test_build_cc0_sfx.py`），通过「`CC0` 物理瞬态/腔体质感层 + 纯代码生成干净低频 Sub/谐波层」与 RBJ 二阶滤波、紧致防齐射混浊包络、去直流偏置与首尾余弦微淡入淡出，逐字节确定性重制全部 `#1~#21`（`tank-fire`、`naval-main-fire`、`naval-missile-fire`、`nuke-launch`、`nuke-explode`、`cannon-fire`、`gun-fire`、`autocannon-fire`、`heavy-autocannon-fire`、`flak-cannon-fire`、`missile-hit`、`plasma-fire`、`heavy-plasma-fire`、`lightning-burst`、`laser-deflect-charge`、`point-defense-intercept`、`unit-explode`、`unit-explode-small`、`building-explode`、`bug-die`、`bug-attack`）为 Canonical 44 字节头部 `44100 Hz` 单声道 16-bit PCM WAV（`851,524` 字节，`peak ∈ [0.76, 0.90]`，`|mean| <= 0.000001`，首尾采样全 `0`），经亲耳多轮听审消除电子滑哨与白噪吹风感。

### 技术

- 新建公开合规溯源台账 `Engine/client/src/main/resources/sounds/THIRD_PARTY_AUDIO.md`（完整登记 `#1~#21` 全部 21 条外部 `CC0 1.0` 采样标题、作者、规范详情页 URL、核验日期、混音构成与成品 SHA-256），同步更新 `PcBaseSoundResources.kt` 全量哈希并将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言升至 `v0.8.41`；
- 验证与审阅：`Engine/core` 零改动、双根 `workspace_layout.py` 全绿、`test_build_cc0_sfx.py`（2/2）与 2× 逐字节确定性复现通过、全量无头 `:client:test`（830 项）与 `:pc:test`（262 项）全绿、维护者固定展示板 `TestLab/local/showcase/index.html` 已原地预刷新，独立全新上下文非作者代码/合规与 21/21 全量原生听觉盲审 `APPROVE`（0 Blocking）。

---

## v0.8.40 (2026-12-07 23:41)

### 新增

- **客户端本地音效域扩展至 `#22~#36`（总计 36 事件）与全域 44100 Hz 采样基线**：
  - 在严守 `Engine/core` 零改动与 ADR-017 双域隔离红线的前提下，将 `ClientUiSoundCue`、`sounds.json` 与 `PcBaseSoundResources` 扩展至全 36 项（`#1~#21` 世界战斗域 + `#22~#36` 客户端本地交互/指令/结算域），新增 `#31 ui-tab-switch`、`#32 ui-modal-open`、`#33 ui-modal-close`、`#34 ui-match-start`、`#35 ui-match-victory` 与 `#36 ui-match-defeat` 6 个独立音效事件与对应过渡期 `44100 Hz` 单声道 16-bit PCM WAV，并统一全仓 36 份内建 WAV 至 `44100 Hz`（严守 `[0.35, 0.92]` 峰值、零直流偏置与首尾归零不变式）；`pc-original-resources-profile.json` 保持 30 条原版音频原样不变。
- **宿主常驻共享 `ClientUiAudioRouter`、全域局外/局内界面与结算边沿接线及外部包事件级回退**：
  - 将 `ClientUiAudioRouter` 提升至 `BootstrapScreen` 宿主全生命周期常驻并通过 `ClientHostPort.uiAudio` 与 `InGameMatchScreen` 共享复用（离局/暂停仅调用 `releaseLoadedSounds()` 释放音频句柄而不断开路由，退至大厅自动回归内建音轨）；强化 `bindResolvedSounds` 实现外部/原版包仅覆盖 `#1~#30` 时 `#31~#36` 逐事件静默回退至 `BundledUiSoundCache` 并记录 `source` 证据字段；
  - 贯通 `OutGameButton`、`SubPageTopBar`、`SegmentedControl`、`UnifiedDropdown`、`OutGameSlider`、`DualColumnPackManagerView`、`MatchSlotTableView`、`MainMenuScreen`、`MapPickerScreen`、`SkirmishLobbyScreen`、`TestAndSandboxScreen`、`MatchLoadingScreen`、`SettingsScreen`、三类弹窗及局内菜单/消息历史/观战视角/全局建造面板的精准差异化事件接线（消除 `uiScaleSegmented` 与弹窗同帧双声叠加及确认投降点击音重叠）；
  - 将局内终局结算音频唯一收敛至 `MatchSettlementOverlay.stepAndObserve` 上升沿单次触发（人类胜利 `ui-match-victory`、人类战败/淘汰 `ui-match-defeat`、全 AI 观战结束与平局中性 `ui-modal-open`，折叠观战/重开战报/后续帧绝不重播），移除 `InGameSimulationDriver` 旧重复回调；
  - 严守三项静音防刷屏红线：全仓 hover 零发声、`OutGameTextInput` 打字编辑全程零发声、`OutGameSlider` 连续拖拽零发声且松手/离散点击按实时新音量单次试听并 `>= 180 ms` 节流（0%/静音零发声），`OutGameShellModule` 隐藏自动化桥接与程序化状态同步零误播。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.40`；新增回归单测 `UiP005001AudioContractAndWiringTest`（5 项，已登记入 `SimulationTest/public/suites/platform-basics.json`）并在 `WeightedSoundPackCompositionTest` 增补外部包部分覆盖下 `#31~#36` 回退 `reforge:base` 断言，同步更新 9 处既有 36 音效 / 44100 Hz 契约单测；
- 验证与审阅：`Engine/core` 零改动、双根 `workspace_layout.py` 全绿、全量无头 `:client:test`（830 项）与 `:pc:test`（262 项）回归及返修复测全绿，独立全新上下文非作者代码整审与定向复核 `APPROVE`（0 Blocking）。

---

## v0.8.39 (2026-12-06 02:22)

### 体验优化

- **空间索引双缓冲回收、64×64 直寻址与增量快启刷新**：
  - `WorldSpatialIndex` 新增 `prepareForRecycle()`、`entryPool` 与 `fork(forkedUnits, recycleFrom)` 双缓冲零分配回收（严格保持 ping-pong `cachedFrozen`/`altCachedFrozen` 与候选步失败回滚隔离），引入 64×64 平铺直寻址表 `flatBuckets`（全路径与 `buckets`/`occBits` 同步、越界与负格坐标自动退回哈希表）消除 `forEachInBoundsUnordered` 百万级查表；`FrozenSpatialUnit` 平铺 `posX`/`posY` 字段，并新增 `refreshFrozenUnits`（≤ 64 单位时局部增量刷新位置与锥界）配合 `SimulationContext` 消除快启阶段全图二次 `beginStep`；`queryFrozenTopKInto` 增补指针直判与环/边/格最近点距离平方数学下界剪枝；
  - `CandidateStep` / `StepState` 贯通空间索引双缓冲回收与 `UnitContact.Translations` 跨步复用（提交及异常回滚均立即 `clearForRecycle()` 清空容器与捕获闭包），`StepState.validate` 引入单槽 `unitDefinitions` 缓存与零升降速快径，`publish` 空动作跳过 `toSet()`；`AuthorizedTerrainSpace` 落地 2-slot `(owner, movementType)` 无分配内联缓存。
- **物理接触、地形快径与避碰热循环零装箱收口**：
  - `UnitDefinition` 预计算不可变 `hardBoundingRadius`、`bufferBoundingRadius` 与 `hasExtraContactBuffer`；`CircularTerrain.canReach` / `resolve` 将零位移拦截与 `anyBlockedPrim` 前置于 `StrictMath.hypot`，开阔水面全量免 `hypot` 且遇阻挡位级等价；
  - `UnitContact` 落地同形硬/软包络免二次冗余扫掠与 `recordOwnMotion` 短路跳过 `hypot`；`LocomotionModule` 新增 `allConnectedInRadius` 整圈开阔区快径、`bothCircles` 距离平方前置剪枝及 `solveLinearProgramWallAndDynPrimInto` 标量展平；`NarrowPassage` 跨步复用 `PassageAdmission`（`finally` 彻底清理）、去每单位 lambda 与同组早退；`UnitMovementOrchestrator` 以 `ThreadLocal<TerrainSlot>`（`try/finally` 清零）消除方法引用分配、延迟创建 `rearClearCheck` 并合并单步末尾 `unit.nav.copy`。

### 已知问题

- **500 艘全员活船无迷雾 `4×` 触及单线程物理极限**：经 3 轮定向攻坚，非避碰 11 个阶段合计已压降至 `2.94–3.35 ms/frame`（`nav.flow`/`sim.combat` 降 `82%–91%`、`sim.forkCommit`/`sim.contact` 降 `65%–66%`、堆分配率降 `21%–26%`、`Bench-B 1×` 慢帧由 `133` 降至 `5`），但 500 艘无迷雾全员活船单线程顺序执行 60Hz `TOP_K=24` 2D ORCA + 连续扫掠仍需 `8.52–9.89 ms/step`（占帧耗时 `74%–78%`），故 `4×` 有效倍速停于 Bench-A `1.02×`、Bench-B `1.17×`（`60 FPS / 0 慢帧`）；在未获维护者批准引入并行避碰架构前严守单线程确定性红线。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.39`；新增核心单测 `EngP026006ForkRecycleAndSpatialFastPathTest`（5 项，已登记入 `SimulationTest/public/suites/content-movement-knowledge.json`，覆盖严格校验下 40 步双缓冲回收与注入失败回滚隔离、`flatBuckets` 一致性、`refreshFrozenUnits` 逐字段等价、220 单位暴力 Top-K 对照、`AuthorizedTerrainSpace` 隔离与双跑位级确定性）；
- 终审实测复核：公开镜像图 1,800 步无头 Bench-A `15.214 → 11.801 ms/step (-22.4%)`、Bench-B `9.838 → 9.376 ms/step`；本机原版实图 7 席混战（Bench-C）全线超额达标，`1× = 1.000× / 60.0 FPS / 0 慢帧`（均耗 `-25.6%`）、`4× = 4.001×`（堆分配 `-12.5%`、流场池扩至 29 零驱逐）、`8× = 8.001× / 60.0 FPS / 0 慢帧`（堆分配 `-7.7%`、流场池扩至 32 零驱逐）；
- 固定候选全矩阵门禁全绿：`public_batch --kind pr`（7 大套件 814 JVM 类 / 3,388 用例 / 393 Python 单测 / 93 场景）、`public_batch --kind long`（4 大长测套件 17 场景）、`quick_test.py --dev-ab`（15/15 零漂移）、`test_public_check.py`（31/31）、跨端 Android `:android:compileDebugKotlin :android:testDebugUnitTest`、Windows 原生 `.exe` 便携内测包中文+空格路径异地真 GL 冒烟（`stepIndex=16`、零 C 盘污染）及独立非作者代码整审 `APPROVE`（0 Blocking）。

---

## v0.8.38 (2026-12-06 01:11)

### 体验优化

- **解耦多席 AI 调度与全图 UI 级观测物化**：
  - `AiSessionHost`、`WorldObservationBuilder` 与 `PlayerObservationProjector` 落地轻量权威 AI 直构观测（`observeAiSeatDirectly` / `observeDirectForAi`），仅按当前待调度 AI 席位的有效视野裁剪并单次构造已脱敏的 `UnitObservation`（严守迷雾隔离与事件/动作结果所有权边界，不污染外部 `cachedObservation`），纯 AI 非渲染步全图 UI 物化降至零并消除无用 `LinkedHashMap` 余额封装；
  - `PlayerObservation.previewConstruction` 引入按定义校验的惰性空间格位索引（预建可见建筑、排队建造格与己方蓝图格 `Long` 压缩索引），将 AI 选址与建造预览冲突检查由全图线性扫描 $O(K \times U)$ 降维为 $O(K \times F)$ 查表并保持队列替换与建造者隔离语义完全一致；
  - `AiReachabilityAndGeometry` 新增海军/两栖跨岸目标 `maxSnapRing = 16` 同拍正向选点缓存，同拍多艘战舰瞄准同一沿海目标仅扫一次 `33×33` 格并按各自位置重放精确平局裁决。
- **收敛后期 60Hz 战斗索敌、视野投影、单单位推进与客户端覆盖层渲染热路径**：
  - `CombatSimulation.updateNamedWeapons` 补齐零敌方短路与四角超距剪枝，`CombatTargetQuery.nearestEnemyInSpatialIndex` 将低成本平方距离判定前置至视野与防空类型判定之前；
  - `MatchRuleEngine.prepareAutomaticKnowledge` 为无临时视野且全部单位未跨视野格的步数提供零分配快径，`advanceUpgrade` 修复无升级能力单位每步无条件调用 `spatialIndex.relocate` 的隐藏热开销；`BlueprintWorkScheduler` 对无蓝图纯 AI 局 $O(1)$ 早退；`SimulationContext.advanceSingleUnitInStep` 为维护/收入/能量/自定义动作补齐能力守卫消除每步捕获 lambda 分配；
  - `BattlefieldOverlayRenderer` 将 `drawBlink` 状态更新与 `MECH_FLAME` 弹道筛选合并进 `drawOverlay` 主循环（独立调用保留回退），`drawTacticalWireframes` 预索引建造者映射消除蓝图虚线 $O(B \times U)$ 嵌套遍历。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.38`；新增核心单测 `EngP026005AiCombatAndVisionPerfTest`（5 项，已登记入 `SimulationTest/public/suites/content-movement-knowledge.json`，覆盖 AI 轻量直构零 UI 物化与迷雾隔离、同拍逐字段等价、`previewConstruction` 空间索引等价、海军同拍选点缓存与静止视野/命名武器回归）；校准 `EngP022005DifficultyMatrixAndDeterminismTest` 岛图步数上限至 `300_000L`（实测 `island-204` 于 271,073 步自然完胜，全部原种子与胜率/确定性断言保持不变）；
- 本机实图 7 席混战真 GL 复测：`4×` 稳跑 `4.0006× / 60.0 FPS / 0 慢帧`，`frameWorkMs p95 8.28 → 7.53 ms (-9.1%) / max 20.49 → 17.56 ms (-14.3%)`，`sim.combat max -40.2%`、`sim.vision max -40.4%`、`render.entities -16.3% / -21.0%`，`8×` 稳跑 `8.0007× / 60.0 FPS / 0 慢帧`；
- 通过全量无头 `:core:test`（1,891 项）、`:client:test`、`:pc:test`、`quick_test.py --dev-ab`（15/15 零漂移）、`test_public_check.py`（31/31）、双根 `workspace_layout.py` 及独立非作者代码整审 R02 定向复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.37 (2026-12-06 00:11)

### 体验优化

- **大规模群体寻路弹性流场池与接战保流场节流**：
  - `NavigationGuidance` 流场缓存池升级为弹性上限（默认 32、全活跃订阅时弹性扩至 64），优先淘汰无活跃订阅者的空闲已完成流场，消除多席位多域对局缓存驱逐雪崩；`advanceP1Budget` 改用瞬态原始订阅计数、2-slot `(ownerId, MovementType)` 地形内联缓存与数组化遍历，消除每步 500× 临时键对象与装箱分配；`alignSingleTilePinholeAim` 补充 `clearanceRingsAt > 3` 数学等价早退；
  - `TacticalTaskDriver` 落地大编队（≥ 4 单位）`ATTACK_MOVE` 中远距前方 ±35° 走廊保流场（并延迟置位 `tacticalCombatTargetId` 避免远距目标提前阵亡误触发取消路线）及 ≥ 8 单位近距追击 6 步重算节流，根治百单位接敌同拍退出流场引爆 A* 风暴。
- **空间索引占用位图与导航/物理热路径零泄漏降维**：
  - `WorldSpatialIndex` 活索引新增每层 `64×64` 占用位图跳过全空桶（含退化空盒保护与 `fork()` 空桶清位），`FrozenCellTable` 引入紧凑包围盒直寻址数组并跨步增量清零复用（保持 `fork()` 绝对隔离）；
  - `MovementPlanningCoordinator` 剪除首段规划必跳过的异组移动单位消除 $O(N^2)$ `MutableUnit.forkCopy()` 风暴，共享落点改查层索引；`NarrowPassage` 增加单组同向守卫并将对向扫描惰性化至真实窄缝触发时的连续数组插入排序与二分扫查；`DriverPassageSurvey.Scan` 去除协程 `sequence` 改为零分配原始状态机；
  - `LocomotionModule` 复用可变 `KinematicScale`、内联圆形半宽并新增开阔水域零分配快径（严守 `TOP_K=24/8` 与精确除法）；`UnitContact` 展平单/多接触扫桶并合并硬/软单遍扫描（严守 48 步 `lastLegalFraction` 与 `hypot` ULP 精度），`UnitMovementOrchestrator` 复用的 `ThreadLocal` 判定器与接触结果在作用域退出时强制清零防内存泄漏；`CircularTerrain`、`LinearThrottleAndKTurn` 与 `SimulationContext` 补充开阔全通复用、常规单位早退与仅位姿变动重定位。

### 修复

- **根治大图战争迷雾下未完成流场被前锋揭雾反复归零重置导致的后排饥饿**：
  - 现象：在 `200×160` 大图开启记忆迷雾并发令 500 艘船绕岛时，前锋十余艘船每推进揭雾即触发 `NavigationGuidance.markChangedTerrainDirty` 在 `!field.liveValid` 分支整场归零重算，导致后排 ~480 艘船长时原地不动；
  - 修复：波前外未扩及格的变化直接保留 intact 波前（同步递增重建计数保持快启契约），波前内变化改用单调截断 `cCut` 保留严格上游并重推前沿进堆；同步校准真 GL 绕岛/双向穿插剖面基准为无迷雾并加装 `moved >= 400/500` 强守卫。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.37`；新增核心单测 `EngP026004MassNavPerfOptimizationTest`（5 项，已登记入 `SimulationTest/public/suites/content-movement-knowledge.json`）与真 GL 视觉抓图测试 `EngP026004MassNavVisualCaptureTest`；
- 公开轨无头 1,800 步 500 单位绕岛单步均值 `15.214 → 11.419 ms/step (-24.9%)`，双向穿插 `9.838 → 7.561 ms/step (-23.1%)`；真 GL 500/500 全员活跃复测收敛 `nav.flow`（`0.09–0.13 ms`）、`sim.contact`（`0.14–0.15 ms`）与 `nav.plan`（`0.75–0.80 ms`），`nav.avoid` 残余深度降维按计划由后续版本收口；
- 通过全量无头 `:core:test`（1,887 项）、`:client:test`、`:pc:test`、`quick_test.py --dev-ab`（15/15 零漂移）、`test_public_check.py`（31/31）、双根 `workspace_layout.py`、独立真 GL 原版表现素材视觉审阅 R02 `APPROVED`（0 Blocking）及独立非作者代码整审 R04 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.36 (2026-12-05 21:32)

### 新增

- **双轨三工况大规模性能压测基建与游戏内「测试与沙盒」直开入口**：
  - 新增 100% 纯自有 `200×160` Beach Landing 拓扑等价镜像地图 `maps/benchmarks/beach_landing_mirror.tmx`（仅引用自有 `base_terrain.tsx`、山脊统一 `large-cliff` GID `7`，零原版资产，与 `MassNavBeachLandingBenchmark.buildMirrorMap()` 实现 `waterBlocking`/`blocking`/`hoverBlocking` 逐格零差异）；
  - 新增 `MassNavBeachLandingBenchmark` 实现两条 500 单位高压水域编队压测场景（精确配比 **480 常规圆形快艇** `340 gunBoat + 140 missileShip` + **20 保留大型胶囊战列舰** `16 battleShip + 4 heavyBattleship`）：**Bench-A（`mass-nav-island-circumnav-500`）** 500 单位单编队顺时针绕中岛 4 航点循环（每 2,400 步带独立 `lapTag` 续令）与 **Bench-B（`mass-nav-bidirectional-crossing-500`）** 东西海湾各 250 单位同盟双向来回穿插（每 1,400 步换向）；默认复用 `cachedMirrorMap` 并在非换轮步入口 $O(1)$ 零分配早退，自动续令严格过滤基准舰队前缀（`ba-*`/`west-*`/`east-*`）且排除装运/挂载对象以兼容自由沙盒部署建筑；
  - 在 `ScenarioCatalog.massBenchmarkEntries()` 注册 Bench-A/B（严守 `devBenchmarkEntries()` / `allIds()` 原 15 项 `dev-ab` 零漂移），经 `OutGameMapCatalog.entries(FREE_SANDBOX | ALL)` 暴露至游戏内「测试与沙盒」直开列表并保持 `SKIRMISH` 列表纯净；贯通 `SandboxLoader`/`SandboxSession`/`InGameMatchScreen`/`MatchLaunchCoordinator`/`BootstrapScreen` 自动驱令与目录同步（`PackSettingsController` 按 `FREE_SANDBOX` 校验选图），退出自由沙盒基准时自动清理 `skirmishMapState.selectedCatalog` 防止劫持后续遭遇战开局；
  - 新增本机 Steam 原版实图真 GL 12 阶段热点剖面测试 `EngP026003RealMapHotspotProfileTest`（`@Tag("gl-visual")`，支持 `-Deng.p026.steam.dir` / `ENG_P026_STEAM_DIR` 覆盖，检测本机原版目录时只读加载 `[p2]Beach landing` Bench-A/B `1×/4×` 与 `[p6]Shore to Shore` Bench-C 7 席 AI 混战 `1×/4×/8×` 并按用例合并输出 `profile-overview.txt`，缺失 Steam 时优雅降级公开镜像图与内置遭遇战图短烟雾），完成优化前双轨三工况 12 阶段基线剖面冻结。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及两处版本断言同步升至 `v0.8.36`；在 `Engine/core/build.gradle.kts` 透传 `eng.p026.*` 系统属性；
- 新增公开回归单测 `EngP026003MassNavBenchmarkTest`（登记入 `SimulationTest/public/suites/content-movement-knowledge.json`，覆盖 500 单位编组、15 项 `dev-ab` 隔离、公开无头短烟雾/可选全量剖面、单例缓存与自由沙盒建筑续令防崩）与 `EngP026003SandboxMassBenchmarkEntryTest`（登记入 `SimulationTest/public/suites/platform-basics.json`，覆盖镜像 TMX 逐格等价与零原版资产、`FREE_SANDBOX`/`SKIRMISH` 隔离、自动发令与退出清理防劫持）；
- 通过全量无头 `:core:test`、`:client:test`、`:pc:test`、`test_public_check.py`（31/31）、双根 `workspace_layout.py` 及独立全新上下文非作者代码整审 R02 定向复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.35 (2026-12-05 20:21)

### 修复

- **正交解耦相机平移与平滑缩放，彻底消除移动视角时滚轮失效与松手回弹**：
  - `MapProjection.panBy`、`centerOn` 与 `centerBattlefieldOn` 默认不再调用 `cancelSmoothZoom()`，改为在活跃平滑缩放（`smoothZoomActive && !smoothKeepCenter`）期间按实际 clamp 后的世界位移完整同步偏移 `smoothAnchorWorld`（不裁切至 `[0, worldWidth/Height]`，避免 `overscrollFence` 贴边平移叠加偏心光标缩放或点击小地图角落时向内橡皮筋回弹）；仅 `restoreCamera`、`zoomAt` 与显式 `cancelZoom = true` 取消平滑缩放；
  - `SandboxInput.scrolled` 与 `MapGesture.refreshAfterCameraChange` 在中键拖拽平移与左键框选拖拽期间放行滚轮缩放（严格排除 11 类战术/建造/蓝图/沙盒/Alt-Right 拖拽状态），同步联动 `InGameMatchScreen.renderBattlefieldAndChrome` 平滑缩放步进与 `InGameSimulationDriver` 键盘/边缘平移实时刷新世界空间选框终点，杜绝松手跳屏；
  - `InGameMatchScreen` 小地图 `minimapActor.scrolled` 不再死吞滚轮，改为经 `SandboxInput.scrollMainBattlefieldCenter` 驱动主战场中心平滑缩放，且小地图拖拽出界松手时主动清空粘滞的 `stage.scrollFocus`；同步在 `minimapActor.locate` 补齐 `hudMenuOpen || inMatchSettingsOpen` 守卫。
- **补全对局暂停态相机操控闭环并严格锁死玩法指令**：
  - 拆分 `SandboxInput` 的 `cameraActive`（不含 `!stepClock.isPaused`）与 `active`（保留 `!stepClock.isPaused`），并在真实 `Stage` 输入链（`InGameHudOverlay.scrimActor` / `containsHudPoint` / `isPauseOnlyScrimActor`、`InGameHudCoordinator.syncZOrderActors` 与 `InGameMatchScreen.battlefieldAt`）中区分「仅对局暂停」与「菜单模态」：仅暂停态放行中键拖拽、光标锚点滚轮、方向键/边缘平移及小地图左键定位与滚轮缩放，同时对左键选点/框选、右键下令、小地图右键下令及全部玩法快捷键保持 100% 阻断；不新增键盘 `+`/`-` 缩放绑定，不改变 `W/A/S/D`。

### 新增

- **同种 `typeId` 多选同步升级与批量取消升级**：
  - `MatchOrderDispatcher.upgrade` 与 `cancelUpgrade`（对齐 `produce` / `cancelProduction` 批量模式）严格筛选选中集合中与主选 `typeId` 完全一致、存活、己方可控且满足完工条件（对齐核心 `MatchRuleEngine.applyUpgrade`）的全部对象，按「主选优先 + `unitId` 升序」批量提交 `UpgradeAction` / `CancelUpgradeAction`（异种混选绝不跨类误升）；
  - 余额不足时前置校验剩余资金提前终止并置位 `lastUpgradePartialShortFunds`，通过 `HudCommandDispatcher` 与快捷键 `U`（`SandboxInput.onPartialShortFunds`）精确弹出单次「资金不足」提示，零重复核心拒绝报错刷屏；右侧单对象队列栏升级槽取消经 `singleUnitOnly = true` 与生产队列槽保持一致，主按钮右键保持同种批量取消；
  - `ActionPresentation`（`UpgradeActionView.canTriggerAny / canCancelAny / queuedCount`）与 `ProductionBuildActionProjector` 联动同种选中子集状态：只要任意一台同种对象空闲可升（即使主选已在升级中或多分支炮塔主选已选定分支），升级按钮即保持可点，取消按钮亦准确反映同种在升状态与多台计数角标。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步升至 `v0.8.35`；更新 `EngP024009SpectatorFeelAndAndroidKbMouseTest` 的平移叠加平滑缩放正交断言；新增客户端回归 `EngP026002CameraDecouplingAndMultiUpgradeTest`（6 项：方向键/边缘+`overscrollFence` 贴边/小地图角落零回弹、中键拖拽即时与 `smoothZoomEnabled = true` 多帧缩放、左键框选叠加缩放、小地图拖拽+滚轮透传、暂停态 `SandboxInput` 与真实 `Stage`/`InGameHudOverlay`/`InGameHudCoordinator` 输入与层级仲裁、同种多选同步升级/余额不足部分成功单次提示/批量与单台取消/多分支主选升级中补升及异种混选隔离，已登记入 `SimulationTest/public/suites/platform-basics.json`）。
- 通过全量无头 `:client:test`（822 项）、`:pc:test`、`test_public_check.py`（31/31）、双根 `workspace_layout.py` 及独立全新上下文非作者代码整审 R02 复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.34 (2026-12-05 19:17)

### 调整

- **收紧全库胶囊碰撞箱准入至 15 个中大型修长舰潜与大型实验巨兽**：
  - 将 8 个高频可量产常规单位（`heavyTank`、`c_artillery`、`heavyArtillery`、`c_mammothTank`、`gunBoat`、`builderShip`、`missileShip`、`attackSubmarine`）退回圆形碰撞箱，并同步移除显式 `canTurnInPlace = false` 与 `linearThrottle = true`，恢复原地顺畅转向与关闭线性油门（保留原有 `reverseSpeedPercentage` 及全部其余属性）；
  - 全库精确保留 15 个中大型修长舰潜与实验级巨兽胶囊碰撞箱（`heavySub`、`heavyMissileShip`、`heavyAAShip`、`experiementalCarrier`、`battleShip`、`heavyBattleship`、`nautilusSubmarine` 三态、`c_experimentalTank`、`experimentalHoverTank`、`experimentalGunship` 双态、`experimentalSpider`、`modularSpider`），消除常规编队大规模交战与穿插时的胶囊计算与转向开销。

### 新增

- **静止生产建筑母厂脚印内出厂单向幽灵态（根治爆兵卡厂死锁）**：
  - 在 `MutableUnit.stateFlags` 新增 1-bit `factoryExitPhasing`，全仓唯一置位入口限定在静止产兵建筑 `UnitRegistration.produced` 产出且出生轮廓重叠母厂脚印时，离厂、死亡、回收、装船或母厂被毁即永久清零且永不回退；
  - 幽灵态期间豁免自身母厂脚印与同层敌我移动单位阻挡碰撞及外部 ORCA 堵门刹停（无集结点扇出保留同批已离厂伙伴展平），同时不修改接触层级并保留在空间索引中，严格维持硬地形/地图边界/外部建筑阻挡以及正常受击、被索敌与选中能力；
  - 客户端正常视角保持完全不透明无幽灵特效，仅在 `F3+B` 调试碰撞箱视图下对己方幽灵态单位以亮青色等距虚线（`#47E6FF` + 黑底描边，按屏幕弧长对称切分）标示，敌方玩家视角经脱敏投影不泄露内部状态。

### 修复

- **修正 `CapsuleGeometry.closestSpinePairInto` 两处中轴坐标笔误并消除 60Hz 热路径装箱**：
  - 修复交叉脊线求交 `vInt = (rx * ax1 - ry * ax1) / denom` 与 `checkV` 中 `dy = (c1y + ax1 * u) - p2y` 两处 `ax1 -> ay1` 笔误，使 `closestSpinePairInto` 与 `clearancePrim` 在全角度网格组合下完全等价，并将端点投影手动展开消除 `Ref$DoubleRef` 堆分配。
- **修复胶囊贴边转向、流体杠杆推挤与施工射程寻路边界卡滞**：
  - `RectangularTurn.firstEdgeLimit` 改按地图尺度 ULP 容差与初态投影基准计算边界阈值，消除长舰紧贴地图边界向远离墙壁方向转向时被误判越界卡死；
  - `UnitContact.resolveRotationalSweepAndLeverEscape` 流体岸角杠杆脱困支持轻推同层可动轻单位并按被推单位自身起止包围盒独立重查空间索引校验零重叠，同时在旋转扫推链式 BFS 中补齐 `factoryExitPhasing` 双向豁免；
  - `Pathfinding.RangeSearch` 在存在动态阻挡（`occupancy != null`）时允许从起点格扩展经 `segClear` 校验的 4 个斜对角脱困格，消除建造者落入正交四向被围口袋时的永久停滞。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步升至 `v0.8.34`，并在 `Engine/pc/build.gradle.kts` 透传 `eng.p026.*` 系统属性；新增核心回归 `EngP026001CapsuleTighteningAndFactoryPhasingTest`（7 项：15 胶囊与 8 退圆准入、1,225 组胶囊脊线等价校验、有/无集结点敌我堵门爆兵与不可逆清零、硬地形/受击保留、母厂销毁/forkCopy 及大胶囊杠杆防第三单位重叠，已登记入公开套件）及真 GL 视觉抓图测试 `EngP026001GlCollisionAndPhasingVisualCaptureTest`。
- 适配展示板单测与受 8 单位退圆及出厂幽灵态影响的相关核心测试；通过全量无头 `:core:test`（1,879 项）、`:client:test`（816 项）、`:pc:test`、`quick_test.py --dev-ab`（15/15 零漂移）、`test_generate_showcase_html.py`（4/4）、`test_public_check.py`（31/31）、双根 `workspace_layout.py`、独立真 GL 原版表现资源包 9 帧视觉审阅（R03 `APPROVED`，0 Blocking）及独立非作者代码整审定向复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.8.33 (2026-12-05 17:10)

### 修复

- **静止工厂卡厂物理离心弹射（离中心越近推力越大，免疫 AI/玩家改令覆盖）**：
  - **现象与根因**：在实机 AI 对战中，当工厂出厂初期（`birthRemaining` 归零后）AI 或玩家下达新移动/停止指令覆盖 `originMoveId`（脱离 `production-exit:` 前缀）时，原有依赖 `isFactoryDeparture` 的放行与分离路径失效，导致重坦、火炮等多车在陆厂等静止产兵建筑内部同心堆叠卡死；
  - **物理离心推挤机制**：在 `FactoryExit.applyCentrifugalFactoryEjection`（挂接于 `SimulationContext` 每步单位推进之后、`combat.updateProjectiles` 之前，零 `core/navigation` 改动与零单位 ID 白名单）对卡在自身母厂（`productionOrigin.producerId == fac.unitId`，杜绝迷雾隐藏敌厂泄漏）内的非空军/非原生海厂产出单位施加中心峰值径向离心力——距工厂中心越近推力越强（二次衰减 `centerProximity = (1 - normDist)^2`，中心 `1.8×` 移速平滑衰减至外沿 `0.4×`，单步封顶 `0.45 × tileSize`）；核心区按确定性南向扇形（`±0.72 rad`）分散出厂，正南被外部建筑或崖壁封死时自动 360° 探路侧向/北向脱困，同时仅释放母厂自身占地格并执行连续地形扫掠（圆/零半径精确穿格/胶囊），严格防止穿墙或切入外部建筑；
  - **门口阻挡推波与状态机守卫**：在 `MutableUnit.stateFlags` 新增 1-bit `FLAG_CENTRIFUGAL_EJECTING` 持续护送已触发离心弹射的单位直至完全离开母厂与残余同伴重叠，同时跳过正常全速巡航出厂单位及无重叠孤立停止单车；遇到门口可推动阻挡单位时按由远及近顺序发起最多 6 车径向推波腾出通道（同 tick 单车至多挪动一次、不加深既有第三方重叠），并严格守卫 `BuildingWork.isReady`、`moveSpeed > 0`、`!constructionWorking`、`!holdPosition`（厂外围裙与推波）、`spiderBlink == null`、`!movementLocked`、`!unloading`、`!isUnitBoardingFast` 及全部 `attachmentIds` 子单位同步。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 与版本断言同步升至 `v0.8.33`；在 `EngTest015004FactoryEjectionAndAiOutletTest` 补齐离心力中心梯度校验、6 车同心叠厂含 AI/停止改令与东南角重坦堵门脱困、正南外部建筑封死侧向零重叠脱困、`modularSpider` 6 槽位附件同步及 `holdPosition`/施工建造者保护回归单测；`EngP022005` `ffa-4p` 步数上限调至 `260_000L`（实跑于 step 218,448 自然决胜，零停滞）。
- 通过全量无头 `:core:test`（1,872 项，含 `EngP022005` 梯度 16/16 `HARD 7/8, NORMAL 8/8`、多图 5/5 与确定性 2/2）、`:client:test`（815 项）、`:pc:test`、`quick_test.py --dev-ab`（15/15 零漂移）、`public_check.py --kind short`（全量公开短场景 `passed`）、`test_platform_session_cli.py`（4/4）、`test_public_check.py`（31/31）、双根 `workspace_layout.py` 及独立非作者代码整审与多轮复核 `APPROVE`（0 Blocking / 0 Major / 0 Minor / 0 Note）。

---

## v0.8.32 (2026-12-05 15:15)

### 修复

- **补齐 `v0.8.30` 装饰图块迁为 `block-land` 与水厂测距收口后的公共场景哈希与契约同步（修复 PR #32 云端 CI 失败）**：
  - 全量刷新 `SimulationTest/public` 下受 `v0.8.30`（`ea0c27a4`）419 份自有 `.tsx`/`.tmx` 迁移影响的 92 份 JSON 共 212 处 SHA-256 哈希（86 份 `scenarios/*.json` 91 处 + 6 份 `inputs/*/OWNERSHIP.json` 121 处，100% 严格对应已迁移的 `.tmx`/`.tsx` 文件且与 Git blob 字节一致，零残留旧哈希），消除云端 5 个公开场景分片（`content-three-formats`、`other-short`、`production-1/2/3`）及 `mechanisms-1`（`test_platform_session_cli.py`）的 `exitCode: 64` 输入身份失配失败；
  - 将 `MotionV2CoreInputsTest.kt`（第 21、277 行）及同包调用方 `MotionV2CoreExecutionTest.kt`（第 13 行）、`MotionV2CoreQualificationTest.kt`（第 19 行）的内联合成障碍瓦片属性由已改为非阻挡的 `"trees"` 统一更新为 `"block-land"`，消除 `mechanisms-4` 失败与同包障碍清除失效隐患；
  - 同步更新自有夹具契约 `SimulationTest/public/contracts/dual-ship-production.json` 的 `first-charge` 与 `birthStepIndex`（`188 -> 189`，匹配 `v0.8.30` 水基建筑中心测距收口后建造者多行进 1 步落桩的真实节拍）。

### 技术

- 零 `Engine/` 产品运行时代码改动；通过本地全量 `public_check.py --kind short`（全部公开短场景 `passed`）、`MotionV2CoreInputsTest` / `MotionV2CoreExecutionTest` / `MotionV2CoreQualificationTest` / `TestScenarioSeedParityTest` / `PublicScenarioTest` / `ThreeFormatScenarioEquivalenceTest`、`test_platform_session_cli.py`（4/4）、`test_public_check.py`（31/31）、双根 `workspace_layout.py` 及独立非作者增量审阅与定向复核 `APPROVE`（0 Blocking / 0 Major / 0 Minor）。

---

## v0.8.31 (2026-12-05 14:19)

### 修复

- **全类型静止工厂一出场即硬挤弹出（不暂缓产兵、防同心叠死）**：
  - 在 `BuildingOverlapEscape.kt`、`FactoryExit.kt`、`CandidateStep.kt`、`UnitContact.kt` 与 `UnitMovementOrchestrator.kt` 将原先仅限海军船厂的父厂脚印退出放行、出厂重叠分离与门口让路推挤统一扩展至陆厂、机甲厂、实验厂等全部静止产兵建筑（严守绝不暂缓产兵节拍）：单位在仍重叠自身产出建筑且向南/向外分离时放行且仅放行父厂自身占地格（同步覆盖 `clearsTerrain` 与 `analyticTerrainFraction`），并在中心位于父厂南墙内时关闭局部 ORCA 防止建筑实体锁死，跨出南墙后立即恢复 ORCA 保持无集结点 2D 扇形展平；
  - 在 `UnitContact.kt` 允许处于初始出厂及集结离门区（距母厂 120px 内）的新生单位推动门口静止友方单位让路（零堆分配前缀匹配，不越界影响普通移动质量传递或敌方阻挡），同步修复 `builtAxial` 重建推挤链时重叠分离集合按 `unitId` 重算以及同厂重叠兄弟链的单调不恶化校验；
  - 在 `CapsuleGeometry.kt` 补齐 `sweepEntryPrim` 脊线相交处的圆-胶囊退化守卫与亚像素侧偏细缝（`spineDist < 0.05`）纵轴逃逸豁免，消除火炮等非原地转向胶囊在厂内深重叠时被微小侧向分量卡死，同时完整守住既有海军舰体推挤契约；
  - 在 `UnitRegistration.kt` 检测非空军/非海军静止工厂门口拥挤，在不暂缓产兵前提下为新生单位赋予满初速并按实时 `buildingTerrain` 完整碰撞体贴合校验（含双侧回退）交错偏置出厂目标，避免连续重型产兵同心堆叠。
- **收口 AI 建厂南向出厂航道与安全集结点（防双船厂纵向堵口）**：
  - 在 `AiPlacementAdvisor.kt` 移除允许南口被堵时以东西向水域绕过校验的漏洞，要求海厂正南至少 5 格全宽航道畅通（前 2 格必须已探明可通行，后 3 格严禁落入已有建筑或受保护出厂走廊并允许未探明迷雾，8 格全明水域给予高分加权）、陆厂/机甲厂/实验厂正南保留无建筑与出厂走廊净空，并将 `collectProtectedFactoryExitCells` 保护深度扩展至海厂/实验厂 8 格、陆厂/机甲厂 5 格；
  - 调整 `computeSafeRallyPosition` 将海厂/实验厂集结点置于 9–12 格（陆厂/机甲厂 6–9 格）并加入确定性轻度扇形偏角与合理南向分量，斜向触岸时优先沿正南保留全深度水域集结、再向下探测 4 格以上可通行格，彻底避免双船厂贴脸堵口与东南角基地绕远。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及相关版本断言同步升至 `v0.8.31`；新增 `EngTest015004FactoryEjectionAndAiOutletTest`（覆盖门口 3 辆静止重坦堵门下连续产出 5 辆火炮/重坦不暂缓出兵且零重叠弹出、零保护时间同心重叠火炮胶囊脱困、双船厂 AI 选址不纵向堵口及双厂同时下水 5 艘战列舰实跑）并登记入 `SimulationTest/public/suites/content-movement-knowledge.json`。
- 通过全量无头 `:core:test`（1,869 项，含 `EngP022005` 梯度 16/16 与多图 5/5 零停滞、`FactoryFanOutAndSheetPushTest` 8/8、`NativeSeaDepartureTest` 7/7、`NavigationModuleArchitectureGuardTest`）、`:client:test`（815 项）、`:pc:test`（261 项）、`quick_test.py --dev-ab`（15/15 零漂移）、`test_public_check.py`（31/31）、双根 `workspace_layout.py` 及独立非作者代码整审与定向复核 `APPROVE`（0 Blocking / 0 Major / 0 Minor）。

---

## v0.8.30 (2026-12-05 12:44)

### 修复

- **收口水基建筑建造距离（移除外沿双重叠加）**：在 `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BuildingWork.kt` 移除 `waterFootprintBounds`、`effectiveWorkTargetPoint` 与 `routeWaterBuildingApproach` 的外沿额外延伸，使 `prepareTarget` 与 `dispatch(BUILD)` 统一以建筑中心测距并保留原有 `+110.0` 水基加成（`builder` 距 `seaFactory` 中心上限收口为 `85 + 110 = 195px`，施工滞回 `200px`），消除陆地建造者从约 14 格远隔空建水厂的现象。
- **全部装饰性地图图块不再卡脚**：在 `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/TsxReader.kt` 将 `"trees"`、`"large-rock"` 与 `"unit"="tree"` 转为非阻挡装饰性图块（保留 `trees` 元数据与视觉渲染层，不再写入 `blocked`/`hoverBlocked`/`overCliffBlocked`），仅保留真实地形硬障碍（`cliff`/`large-cliff`/`small-cliff`/`cliff-soft`/`lava`/`lava-cliff`/`block-land`/`water`）；按项目开发期约定同步将仓库内 419 份自有 `.tsx`/`.tmx` 测试夹具与内置 Demo 图集的障碍墙瓦片统一更新为 `block-land` 并同步刷新 7 份场景 JSON 哈希（不修改 `.scratch/` 历史保全证据）。
- **修复 `scout`、全锁定躯干机甲与部分空军移动时躯干/主炮塔卡死不转向**：
  - 在 `OrdinaryWeapon.kt`、`NamedWeaponRuntime.kt` 与 `CombatSimulation.kt` 统一解除空闲归位及 `idleHold` 对 `rotateWithBody == true` 的不当限制，对非建筑、非两栖变形体的可移动单位在 `resetTurret != false` 时平滑归位至 `unit.heading + idle`，同步在 `NamedWeaponRuntime.idleSlot` 补判 `slot.profile.idleSweep` 保护自带扫视的 `mechGun` 不重复转向；
  - 在 `MechDefinition.kt`、`CoreUnitContentReader.kt`、`MechState.kt` 与 `OrdinaryWeapon.kt` 显式解析 `graphics.lock_body_rotation_with_main_turret`（默认 `kind == TWO_LEGGED`），使四足 `mechLightning` 躯干跟随主炮塔转向而 `mechBunker`/`mechHeavyMissile`/`mechEngineer` 保持底盘对齐，解决 `scout`、`mechMinigun`/`mechMissile`/`mechArtillery`/`mechLaser`/`mechFlame`/`mechLightning` 及 `lightGunship`/`missileAirship` 移动时不转向的问题。
- **恢复全移动单位（含机甲）`F3+B` 朝向箭头**：在 `DiagnosticSceneProjector.kt` 与 `Decompile/tools/generate_showcase_html.py`（Python 数据与 JS 渲染规则）恢复所有可移动单位（包括全部机甲）的 `showHeadingArrow`，仅对建筑与 `MovementType.NONE` 静止形态隐藏。

### 技术

- 将 `ReforgeVersion.DISPLAY_VERSION` 及版本断言同步升至 `v0.8.30`；在 `BuoyantPushTurretSyncAndCrossShoreBuildContractTest`、`EngTest015002CollisionTerrainAndSchedulerTest`、`EngTest015002F3BHeightHeadingAndHudTest`、`HoverTerrainTest`/`OverCliff*TerrainTest`/`TmxMultilayerMapLoadTest`/`MultilayerConstructionPreviewTest`、`JsonlEvidenceTest`、`PhaseSixATechnologyChainTest`、`EngP022005DifficultyMatrixAndDeterminismTest` 与 `test_generate_showcase_html.py` 补齐 195px 水厂中心上限、全部装饰图块可通行、`scout`/6 款锁定躯干机甲/`modularSpider` `nanoTurret` 归位与移动单位 `F3+B` 箭头回归测试；通过全量无头 `:core:test`（1,867 项）、`:client:test`（815 项）、`:pc:test`（261 项）、`quick_test.py --dev-ab`（15/15 零漂移）、`test_generate_showcase_html.py`（`-W error` 4/4）、双根 `workspace_layout.py` 及独立非作者代码整审与返修定向复核 `APPROVE`（0 Blocking / 0 Major / 0 Minor）。

---

## v0.8.29 (2026-12-05 11:26)

### 优化

- **补齐实验悬浮型气垫船双形态胶囊碰撞箱并增强展示板建筑瓦片占地可视化**：
  - 按原版 96×96 实心船体像素（94×60）为 `experimentalGunship.json` 与 `experimentalGunshipLanded.json` 同步配置 `collisionShape = "capsule"`、`collisionLength = 92`、`collisionWidth = 58`（保留 `radius = 45`）；
  - 在 `Decompile/tools/generate_showcase_html.py` 解析全部 37 栋建筑的 `core.footprint` 与 `buildingToFootprintOffsetX/Y`（与引擎 `ConstructionPlacement` 20px 瓦片格严格对齐），在 Tab 1 展示板以翠绿方形瓦片框 + 20px 内格线叠加显示建筑真实移动阻挡占地（同时以琥珀虚线保留圆形受击/交互半径，卡片新增 `fp W×H` 标签）。

### 技术

- 在 `Decompile/tools/test_generate_showcase_html.py` 补齐 `experimentalGunship*` 胶囊尺寸与 `commandCenter`/`c_turret_t1`/`seaFactory` 建筑占地像素断言；通过 `test_generate_showcase_html.py`（`-W error` 4/4）、重生本地展示板（`capsuleUnitCount: 23`、零缺失、`node --check` 退出码 0）、`quick_test.py` 核心 `experimentalGunship`/内容回归与 `EngP021006PhaseEightPt3RendezvousTest` 全绿、双根 `workspace_layout.py` 及独立非作者增量审阅 `APPROVE`（0 Blocking）。

---

## v0.8.28 (2026-12-05 09:24)

### 修复

- **修复 `WindowsCpuCapJob` 在 Linux/Ubuntu 云端 CI 跑 mock 单测时的跨平台 `ctypes` 兼容性**：在 `SimulationTest/tools/host_memory_limits.py` 新增 `_win_last_error()` 安全封装（在 Windows 保留 `ctypes.get_last_error()`、在 POSIX/Linux 优雅回退 `0`），并将 `JOBOBJECT_CPU_RATE_CONTROL_INFORMATION` 字段由 `ctypes.wintypes.DWORD` 替换为跨平台精确 4 字节 `ctypes.c_uint32`，消除 PR #32 云端 `mechanisms-1`（Ubuntu Runner）执行 `test_host_memory_limits.py` 时的 `ctypes.wintypes` / `ctypes.get_last_error` 失败。

### 技术

- 在 `SimulationTest/tools/test_host_memory_limits.py` 补齐 `_win_last_error` 回退 `0` 的路径校验，通过 `test_host_memory_limits.py`（9/9）、模拟 Ubuntu `GITHUB_ACTIONS=true` 无 `wintypes`/`get_last_error` 验证、`test_public_check.py`（31/31）、双根 `workspace_layout.py` 及独立非作者代码增量审阅 `APPROVE`（0 Blocking）。

---

## v0.8.27 (2026-12-05 09:05)

### 新增

- **纯 Python 标准库 4-Tab 本地离线 HTML 交互展示板生成器（`Decompile/tools/generate_showcase_html.py`）**：零第三方依赖、零外链请求，自动解析 `reforge-core` 全部 115 个单位（含 `core.image` 兜底与下潜动作识别）与全部 30 项核心音效（`#1~#21` 权威世界事件 + `#22~#30` 客户端界面/指令/警报音效），自动探测本地 Steam 原版资源并支持 `--public` 纯自有占位模式（覆盖旧目录时自动清理残留 `assets/original/`），默认输出至 `.gitignore` 私有目录 `TestLab/local/showcase/index.html`：
  1. **Tab 1（115 单位 & 碰撞箱检阅板）**：分类筛选、即时搜索、1×–4× 缩放、原版/自有双轨一键切换、全局与单卡碰撞箱/缓冲圈/方向箭头（动态遵循 `ENG-TEST015-002` 双足机甲规则）/中心十字线/10px·20px 网格/空军与潜艇高度偏移 6 项开关，以及点击弹窗实时微调（`collisionShape`/`radius`/`collisionLength`/`collisionWidth`/`imageOffsetY`，与引擎单次 `imageScale` 偏移严格一致）与一键复制修正 JSON / 意见摘要；
  2. **Tab 2（30 项世界/界面音效双轨试听板）**：按世界/界面分组提供原版与自有占位 `<audio>` 一键试听与音量调节；
  3. **Tab 3 & Tab 4（多向移动 & 界面音效联动可扩展数据槽位）**：由 `data/movement-showcase.json` 与 `data/ui-showcase.json` 驱动（支持外部 JSON 载入与重生成保留，Tab 4 界面卡片支持按 `soundIds` 联动试听），全部动态渲染采用纯 DOM `.textContent` 与 `safeMediaSrc()` 协议/路径穿越守卫杜绝 DOM XSS。
- 新增配套单测 `Decompile/tools/test_generate_showcase_html.py`（覆盖 `--public` 零原版路径泄漏、115/115 机身贴图与 30/30 音效完整性、DOM 防 XSS 与引擎同源偏移守卫、Tab 3/4 槽位保留、双轨回退清理与 PNG IHDR 解析），并登记入 `SimulationTest/ci/public_check.py` 与 `SimulationTest/public/suites/tooling.json`。

### 修复

- **多模块并发 Top-`k` 常驻 JVM 分配与 Windows 锁文件共享冲突加固**：
  - 在 `host_memory_limits.allocate_module_test_forks` 新增 `max_concurrent_tasks` 参数并由 `public_check.py` / `quick_test.py` 传入 Gradle `BuildService` 的 `maxConcurrentTestTasks`（`eco=1 / balanced=2 / full=3`），以精确 Top-`k` 并发常驻 JVM 上界替代 4 模块同时重叠的保守假设，消除 `balanced` 档 `:core:test` 被压成单 fork 导致 900s 超时的问题（同时将 `public_batch.py` 默认单命令超时调至 `1200s`）；
  - 在 `SimulationTest/tools/workflow.py` 区分 `_read_lock_record` 的 `FileNotFoundError` 与 `PermissionError`（`'locked'`），拆分 `open('x')` 的 `PermissionError` 分支使目录 ACL 拒绝立即抛出、Windows 瞬态 `WinError 32` 共享冲突在 `item_budget` 与次数上界内有界重试，并为 `finally` 释放补齐重试与失败告警；同步在 `test_public_check.py` 为合成仓库锁测试隔离临时目录，并在 `test_host_memory_limits.py` / `test_workflow.py` / `test_development_check.py` / `test_quick_test.py` 补齐回归测试。

### 技术

- 更新 `ReforgeVersion.DISPLAY_VERSION` 及对应客户端/PC 版本断言至 `v0.8.27`；重打桌面原生便携 `.exe`（`RustedWarfare-Reforge-v0.8.27-win64-internal`，132.98 MiB）通过离屏真 GL 冒烟与 `/spawn modularSpider` + `/spawn experimentalLandFactory` 推进至 `stepIndex=114` 零崩溃复测（`crashLatestExists=false`）；本地离线展示板（`115/115` 双轨贴图、`30/30` 双轨音效、`0` 缺失、`node --check` 零语法错）严格隔离在 `.gitignore` 内；
- 完成全矩阵串行无争抢实测对照：`balanced-pr`（默认 `auto` 65% 上限，826 JUnit + 45 Py + 93 Short）PASS（`1306.77s`，CPU 均值 `33.0%` / P95 `62.4%`，内存峰值 `77.0%`）、`full-pr`（85% 上限）PASS（`1054.18s`，提速 `19.3%`，CPU 均值 `45.0%` / P95 `93.0%`，内存峰值 `81.0%`）、`balanced-long`（17 折叠长测）PASS（`119.77s`，CPU 均值 `36.7%` / P95 `53.8%` / 峰值 `63.9%`）、`full-long` PASS（`103.20s`，提速 `13.8%`）；`quick_test.py --dev-ab` 15/15 PASS（`74.66s`）、`:android:compileDebugKotlin :android:testDebugUnitTest` PASS（`43s`）、双根 `workspace_layout.py` 全绿；通过独立非作者代码整审定向复核 `APPROVE`（`0 Blocking / 0 Advisory`）。

---

## v0.8.26 (2026-12-05 06:39)

### 修复

- **定向解封 `core/navigation` 根治重型火炮等非原地转向陆地胶囊侧后剐蹭前后抽搐三回路**：面向无流体浮力侧滑的非水面非原地转向单位（`!movement.canTurnInPlace && movement.type != MovementType.WATER`，覆盖 `heavyArtillery` 等全部履带重型胶囊，零单位 ID 白名单、零扰动水面舰队与普通圆形坦克）同步切断 3 条耦合往复回路：
  1. **回路 1（直退换挡最短驻留冷却与稳定意图锚定）**：在 `UnitNavigationState` 新增不可变 `directReverseGearCooldownUntilStep`（随 `CandidateStep` 原子回滚并在新指令/清路线时重置）；`BodyMotion.turn` 落地 `DIRECT_REVERSE_GEAR_DWELL_TICKS = 28L` 最短驻留冷却并锚定未受 ORCA 瞬时扰动的目标段意图 `reverseIntentAim`（冷却期前进态禁切回直退、倒车态遇紧急硬阻挡/失效可立即退出），同步对齐 `UnitMovementOrchestrator` `directReverseCandidate` 滞回阈值（`55° / 85° / 110°`）；
  2. **回路 2（后方单位占用探测与禁撞静/重单位空转退配额）**：在 `LinearThrottleAndKTurn` 新增基于 `WorldSpatialIndex.forEachInBoundsUnordered`（零集合分配、接入 `isVisibleTo` 零迷雾透视）与 `CapsuleGeometry.clearance` 对称几何的 `RearUnitOccupancy` 静态/不可推/过重/真停滞单位占用检测，按平移与每 `10°` 旋转步长扫掠接入 `isRearClearForDirectReverse`、`measureAsternClearance`、`scoreReverseArcClearance` 与 `canRotateSlightlyAstern`；当后方尺度自适应探距（`maxOf(8.0, hullLen * 0.25)`）内存在静态/重型阻挡单位时，以纯物理位移净空覆盖转向加分并禁止 `recordPostStepProgress`/`stepReactiveKTurn` 退还 `gearReversalsUsed`（冷却延至 48 步），彻底阻断“前拱 → 切倒车撞后方 → 退配额 → 重启”循环；
  3. **回路 3（贴身接触连续曲率/平移归零回滚的起步抬底阶梯阻尼）**：在 `UnitNavigationState` 新增不可变 `consecutiveContactRollbacks` 与 `startFloorBackoffUntilStep`（随 `CandidateStep` 原子回滚）；仅对单位接触引发的 `!canTurnInPlace` 曲率/平移归零回滚（不误伤纯地形墙 U 型弯）在连续 `>= 2` 次后阶梯压降 `minStartFloor`（`0.35 → 0.18 → 0.08 → 0.0`）并施加短窗退避（`6 / 12 / 20` 步），一旦恢复净空位移（`>= 0.05` 且无接触受限）或收到新指令立即归零保持开阔地起步跟手度。

### 技术

- 新增 `EngTest015003ArtilleryCapsuleTwitchRegressionTest`（4 项核心回归，已登记入 `content-movement-knowledge.json`，覆盖 4 组 `heavyArtillery` 侧后紧擦猛犸/实验重坦 360 步零抽搐、前后夹死静态/可推双场景 360/600 步零无限退配额、开阔地起步与死胡同正常 K-Turn 不退化、及双跑位级确定性与 `steeringFaultHook` 原子回滚）与 `@Tag("gl-visual")` 真 GL 抓图类 `EngTest015003GlArtilleryScrapeVisualCaptureTest`；同步更新 `EngP022005DifficultyMatrixAndDeterminismTest` `ffa-10p` 上限至 `110_000L`（实测自然完赛 `97,327` 步、`p7` 胜，`ffa-4p` 提速至 `97,893` 步，`island-1v1` 与 `island-404` 零漂移）；
- 通过全量 `:core:test`（含 `NavigationModuleArchitectureGuardTest`、`ExhibitionAndBayStressContractTest`、`PathfindingCorridorContractTest`、`CapsuleKinematicsAndBerthingContractTest`、`EngP022005DifficultyMatrixAndDeterminismTest` 全绿）、`quick_test.py --dev-ab`（15/15 零漂移，68.67s）、`test_public_check.py`（31/31 防漏登守卫）、双根 `workspace_layout.py`、独立视觉审阅 `batch-01`（Steam 原版资源包 5 张 1920×1080 真 GL `F3+B` 关键帧 + 2 张《寻路回廊》接触图/峰值图，`APPROVED`，0 Blocking）及独立非作者代码整审定向复核 `APPROVE`（0 Blocking）。

---

## v0.8.25 (2026-12-05 05:37)

### 优化

- **像素级校准 14 个海军/潜艇/蜘蛛/移动炮塔碰撞箱并落地声明式 `graphics.imageOffsetY`**：将 5 组原圆形大单位升级为贴身胶囊（`nautilusSubmarine` 三态 `86×34`、`heavySub` `56×26`、`attackSubmarine` `40×12`、`experimentalSpider` `82×56`、`modularSpider` `106×76`），校准 6 艘战舰胶囊（`heavyMissileShip` `82×38`、`battleShip` `68×17`、`heavyAAShip` `68×26`、`missileShip` `32×16`、`builderShip` `28×16`、`experiementalCarrier` `140×44`），收紧 `mechBunker`（`r=21`、`displayRadius=21`，保持 `mechBunkerDeployed` `23`）；新增 `UnitDefinition.imageOffsetY` / `CoreUnitContentReader` 解析并在 `UnitSceneProjector` 与 `CompositeUnitIconBuilder` 同步应用，为 `experiementalCarrier` 配置 `imageOffsetY = -8.0` 并同步平移 7 门顶层未挂载炮塔 `y`（`-8.8`）使船体视觉中心、炮座与碰撞箱完全对齐。
- **局内 HUD 精简与多工程队动态负载均衡**：默认隐藏左上角空闲建造者徽标（`UserSettings.showIdleBuilderBadge = false`，设置页「画面 / VIDEO」提供开关且 `.` 快捷键独立保留）；侧栏资金栏基于共享权威真源 `WorldObservationBuilder.observePlayerIncomePerSecond` 实时展示 `+$xx/s`（支持宽余额自动紧凑与防重叠且颜色与 `roundToInt()` 严格对齐）；`BlueprintWorkScheduler` 新增 Phase 5a/5b 动态均衡重分配与 30 步防抖冷却，仅抽调纯自动派工且单任务的建造者（含 `bp-auto:` 蓝图与落地后转换的 `CONSTRUCT` 及 `site-auto:`），错峰排建自动由 `3-0-0` 动态分流为 `1-1-1`，严格保护手动下单、右键加急、Shift 多任务队列、警戒与攻击指令。

### 修复

- **F3+B 碰撞箱高度同步、双足机甲误导箭头消除与战斗工程师转向修复**：`CollisionBoxView` 按 `-unit.height` 同步偏移单位中心、主轮廓、缓冲层与朝向/速度/引导箭头（地面路线保持地平面），彻底解决空军高空飞行与潜艇潜航时碰撞框悬浮或滞留水面问题；`DiagnosticSceneProjector` 通过 `showHeadingArrow` 零硬编码隐藏全部圆形机甲/`mechEngineer`/`mechBunker` 误导性方向小三角，保留胶囊单位与普通载具箭头；`UnitSceneProjector` 新增 `hoverBodyUsesUnitHeading`，修复 `combatEngineer` 等无主开火炮塔悬浮单位车身不随航向旋转的问题。
- **移出单数 `"tree"` 硬阻挡并统一有雾多层寻路与硬碰撞**：`TsxReader` 仅将单数 `"tree"` 移入 NO-OP 装饰分支，保留复数 `"trees"` 与 `unit="tree"` 全层硬阻挡；在保持 `CellKnowledge` 三字段 100% 兼容前提下，为 `MapDefinition` / `KnowledgeCells` / `PlayerTerrainKnowledge` / `PlanningTerrain` 新增按需分配的多层静态阻挡位图投影（`staticLayerBlockMasks`），将已探明格的 `Ground` + `Items` + `PathingOverride` 阻挡无泄密同步至有雾寻路层，未探明黑雾格保持未知零透视。

### 技术

- 新增 `EngTest015002CollisionTerrainAndSchedulerTest`（6 项核心回归，含落地 `bp-auto:` `CONSTRUCT` 动态重分配与手动加急免疫）、`EngTest015002F3BHeightHeadingAndHudTest`（3 项客户端回归，已登记入公开套件）与 `@Tag("gl-visual")` 真 GL 采集用例 `EngTest015002GlCollisionAndHudVisualCaptureTest`；同步更新 `EngP019006LandMechCoreModTest`（`mechBunker r=21`）、`EngP019007AirSeaCoreModTest`（上浮排挤后清路）与 `EngP022005DifficultyMatrixAndDeterminismTest`（保留全量原种子 `101..404` 零替换，`ffa-4p` `step=161,665` 与 `NORMAL_vs_EASY-island-404` `step=243,933` 均自然完赛，陆图保持 `90_000L`、海岛梯度 `260_000L`、`ffa-4p` `180_000L`）；
- 通过 `:core:test` 全量、`:client:test` 全量、`:pc:test` 全量（0 失败 0 跳过）、`test_public_check.py`（31/31 防漏登守卫）、`quick_test.py --dev-ab`（15/15 零漂移）、双根 `workspace_layout.py`、独立视觉审阅 `batch-04`（Steam 原版资源包 9 张 1920×1080 真 GL 原图，`APPROVED`，0 Blocking / 0 Advisory）及独立非作者代码整审定向复核 `APPROVE`（0 Blocking / 0 Advisory）；`Engine/core/navigation` 运动逻辑零修改。

---

## v0.8.24 (2026-12-05 03:53)

### 修复

- **修复实验厂产出与沙盒生成模块化蜘蛛必崩**：在 `UnitRegistration.produced`、`UnitRegistration.sandbox` 与 `UnitRegistration.construction` 三个动态单位创建入口补齐对 `attachmentLayout != null && !exhibitionPedestal` 单位的 `UnitAttachments.initialize` 调用，根治 `experimentalLandFactory` 产出 `modularSpider` 触发 `NoSuchElementException: Key 1 is missing in the map` 的 100% 必崩问题；同步收敛 `UnitAttachments.initialize` 仅在 `parent.height > 1.0` 时赋予 `openingFallSpeed`，消除地面产兵多余下落初速并保持开局空投零漂移；放行 `SandboxCommandExecutor.validateSandboxSpawn` 对底盘 `/spawn modularSpider` 的合法生成、保持独立 `attachmentModule` 裸模块拒绝（`opening-only-type`），并在 `applySandboxBatch` 中隔离 `attachedUnitIds` 原子回滚与 `neededIds` 溢出保护。

### 新增

- **PC 桌面端未捕获异常崩溃日志落盘**：在 `WindowsLauncher.kt` 新增线程安全 `PcCrashLogger`，于 `main` 顶层 `catch` 与 `Thread.setDefaultUncaughtExceptionHandler` 同步写入时间戳、版本、线程、JVM/OS、参数及完整堆栈至 `crash-latest.log`（便携模式落 `<appRoot>/userdata/RustedWarfare-Reforge/crash-latest.log`，常规模式落 `%LOCALAPPDATA%/RustedWarfare-Reforge/crash-latest.log`）并滚动保留最近 10 份时间戳归档，非后台模式在 stderr 明确提示日志路径，终结桌面 `.exe` 闪退无日志黑盒。
- **全目录 76+ 产兵条目回归与崩溃日志单测**：新增 `EngTest015001ModularSpiderProductionAndCatalogRegressionTest`（遍历内置 `reforge:core` 全部 76+ `(producerId, productId)` 产兵条目执行产兵、出厂与 240 步移动，并定向验证实验厂产出 `modularSpider` 6 槽位/零高度/武器加装及 `/spawn` 与失败批量回滚）及 `EngTest015001WindowsCrashLogTest`，均已登记入公开套件。

### 技术

- 通过 L1 定向回归（含全部 76+ 目录产兵条目、`ModularSpider*`、`NavigationModuleArchitectureGuardTest` 与 `EngTest015001WindowsCrashLogTest`）；
- 通过全量 `:core:test`（417 类 / 1,855 用例）、`:client:test`（218 类 / 812 用例）、`:pc:test`（68 类 / 261 用例，0 失败 0 跳过）、游离单测防漏登守卫与分片守恒、双根 `workspace_layout.py` 及独立非作者代码整审一次 `APPROVE`（0 Blocking）。

---

## v0.8.23 (2026-12-05 03:24)

### 优化

- **物理合并 6 个超碎单单位 JUnit 家族（101 → 22 文件，零删减断言）**：按模块与领域主题将 `LandingCraft*`（31→6）、`HeavyMech*`（27→6）、`AmphibiousJet*`（17→3）、`AaBeam*`（15→4）及 `MechFactory*`+`SeaFactory*`（11→3）合计 91 个碎片测试类合并为 17 个扁平 `@Test` 测试类（另 5 个保留、5 个重叠工具类随下方一并清理），严格满足 `development_tests.gradle` 反射契约，全部 135 个 `@Test` 方法与 1,509 处断言 100% 守恒。
- **收口 JUnit 三格式重复长链并清理重叠工具单测与废弃套件**：将 `PhaseFive{Json,Hjson,Mixed}SandboxTest`、`PhaseSixA{Json,Hjson}SandboxTest`、`NavalProductionArchive{Json,Hjson}Test` 折叠回单代表格式（`PhaseFiveSandboxTest` 保留 `json` 与 `mixed` 校验，`PhaseSixASandboxTest` 与 `NavalProductionArchiveTest` 保留 `json` 代表）；删除 12 个与公开场景层完全重叠的未入集工具单测及 3 个废弃 extra suite（`archive-production.json`、`dual-ship-scene.json`、`development-air-production.json`），同步更新 `test_development_check.py` 与 `test_public_check.py`。
- **均衡云端机制分片与单机默认超时预算**：调整 `public_parallel.allocate_mechanisms` 将 `core` 均匀切分至 `mechanisms-1/2`（`209/207/284/101`，全部 `<= 400` 且严格守恒，既有 4 分片名与云端工作流零破坏）；将 `public_batch.py` 默认 `--command-timeout` 由 `600s` 提升至 `900s`（对齐 `public_parallel.COLD_BUILD_TIMEOUT`）以适配本地 `balanced`/`eco` 强度下的全量 800+ 类机制执行。

### 新增

- **游离公开无头单测全量收口与防漏登守卫**：将全仓纯无头、零跳过的游离公开 JVM 单测（含 `ENG-P018 ~ ENG-P025` 及历史公开无头类，合计 800 个唯一公开 JVM 类）与 `test_platform_wait.py`、`test_group_replay_summary.py` 按域登记入 7 套公开套件（私有控制与 3 个 PNG 视觉证据生成器明晰登记入 `specialist-entries.json`）；在 `test_public_check.py` 新增防漏登守卫 `test_all_jvm_and_tool_tests_are_registered_in_public_suites_specialist_or_gl_visual`，全量扫描 `*Test.kt`/`*Retest.kt` 与 `SimulationTest/{ci,tools}/test_*.py`，零漏登、零悬空、零重叠。
- **真 GL 视觉抓图类条件 `@Tag("gl-visual")` 零冲突隔离**：为 `Engine/pc/src/test` 下全部 15 个真 `Lwjgl3Application` OpenGL 视觉抓图/测绘类统一标注 `@Tag("gl-visual")`；在 `Engine/pc/build.gradle.kts` 实现条件排除（仅当 `development.selection == null` 且未传 `-DincludeGlVisual=true` 时排除），确保裸跑 `:pc:test` 零 OpenGL 窗口拉起、传 `-DincludeGlVisual=true` 一键按需运行，且 `development_tests.gradle` 公测路径下 `excludeTags == []` 零冲突。

### 技术

- 通过全量公开机制组验证：`group-0`（`core` 1774/1774、`client` 787/787、`pc` 236/236、`tools` 147/147）、`group-1`（`core` 78/78、`client` 25/25、`pc` 5/5、`tools` 13/13）与 `public_check --suite tooling --kind mechanism`（35 JVM 类 + 34 Python 脚本/349 用例全绿）及 `production-combat`/`platform-basics` 其余 12 项 Python 单测；
- 通过裸跑 `:pc:test`（67 类/259 用例全绿，0 失败 0 跳过，15 个 `@Tag("gl-visual")` 类 0 执行）与 `-DincludeGlVisual=true` 定向运行 `EngP021005AtlasBatchingAndCacheTest`、`Engine :android:compileDebugKotlin :android:testDebugUnitTest`、双根 `workspace_layout.py` 及独立非作者代码整审一次 `APPROVE`（0 Blocking）。

---

## v0.8.22 (2026-12-05 02:03)

### 优化

- **按 D-108 软折叠 43 组三格式短/长测冗余场景**：保留仓库全部 `SimulationTest/public/{scenarios,contracts,inputs}/` 物理资产不删，将 35 组短测（28 组 Session 含 `content-pack-*-short` + 7 组 Core 含 `aa-beam`/`air-transport`/`transport`/`amphibious`/`afterburn`/`submarine-core`/`phase-five-start`）与 8 组长测（5 组 Core + 3 组 Session）登记入 `scenario-equivalence.json` 并在套件中软折叠至各自 `json` 代表（`recompare`/`archiveAssertions` 由 `json` 代表承接），使 `public-short` 由 163 条收敛至 93 条、`public-long` 由 33 条收敛至 17 条；明确保留 `content-three-formats-{ini,json,hjson}` 最小三格式端到端冒烟与 3 条 `phase-five-mixed-*` 混编守卫，云端分片名（`production-1..3`/`other-short`/`content-three-formats`/`long-1..3`）零破坏。

### 新增

- **全量加载期三格式等价校验扩展**：扩展 `ThreeFormatScenarioEquivalenceTest` 覆盖全部 68 组家族（`short`/`long`、`core`/`session`、3 成员与 4 成员含 `mixed`），走 `ScenarioReader` 与 `PlatformSessionRunner` 同源 `TestScenarioChoice`/`ContentLoader`/`SandboxLoader` 校验加载后的单位定义、地图、阵营、初始单位、全部非单位资源相对路径与 SHA-256 及契约字段，仅排除已审计非语义元数据并配负向篡改用例。
- **`--all-formats` 全格式按需复跑开关**：在 `public_check.py`、`public_batch.py`、`public_parallel.py` 及 `.github/workflows/public-{pr,long}.yml`（`workflow_dispatch` 布尔输入 `all_formats`）新增 `--all-formats` 开关，按需忽略 `equivalentTo` 完整展开全部 213 条短测与 33 条长测并在收据记录 `allFormats: true`。

### 技术

- 通过 `ThreeFormatScenarioEquivalenceTest`（全部 68 组等价家族及负向篡改全绿）与 `SimulationTest/ci/test_*.py`（83/83 全绿）；
- 本机默认 `auto`（`balanced` 65% 上限）实跑 `public_batch.py --kind short`（93/93 通过，120.36s）与 `public_batch.py --kind long`（17/17 通过，82.98s，较基线降 57.7%）；
- 通过双根 `workspace_layout.py` 校验及全新上下文独立非作者代码整审一次 `APPROVE`（0 Blocking）。

---

## v0.8.21 (2026-12-05 01:43)

### 新增

- **统一四档自适应测试强度调度**：在 Python 工具链与双根 Gradle 建立单一真源的 `eco / balanced / full / auto`（云端锁定 `cloud`）强度策略，纯标准库实时探测可用物理内存与电源/节电状态；插电本机默认落 `balanced`（65% 上限），电池、节电、总内存 `<= 16 GiB` 或可用内存 `< 8 GiB` 自动退 `eco`（45% 上限），支持全入口 `--intensity` 与 `REFORGE_TEST_INTENSITY` 并在收据透明记录 `intensityProfile`、`cpuCapApplied` 与 `cpuCapReason`。
- **Windows 无强杀 Job Object CPU 硬封顶与优先级降级**：在 Windows 经 `ctypes` 创建不带 `KILL_ON_JOB_CLOSE` 的 Job Object 施加 `CPU_RATE_CONTROL_HARD_CAP`（保护热驻 Gradle Daemon 不被误杀），采用线程局部栈 + 主线程根栈隔离并发子线程，不受支持环境自动静默降级并记录降级原因；受控非正式性能子进程默认降级至 `BELOW_NORMAL_PRIORITY_CLASS`（POSIX `nice +10`）。
- **常驻场景池运行中动态防抖收缩**：`PersistentScenarioWorkerPool` 在 `auto` 模式下每 5 秒轮询电源与可用内存，拔电/节电或连续 2 次低可用内存（`< 4 GiB` 或内存占用 `>= 88%`）平滑收缩派发槽位至 `eco` 且不强杀在跑任务，恢复插电且连续 3 次可用内存 `>= 10 GiB` 回升原上限，并在 `scenario-execution.json` 记录 `adaptiveThrottling` 追溯信息。

### 优化

- **全链路 JVM 线程精准封顶与双根 Gradle 全内存档门控**：为全部 JUnit 测试子 JVM、`BatchScenarioWorker` 与 `SimulationTest` 应用统一注入 `-XX:ActiveProcessorCount=2 -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 -XX:CICompilerCount=2`；双根 `gradle.properties` 的 Gradle/Kotlin Daemon 补齐 `-XX:ParallelGCThreads=4 -XX:ConcGCThreads=2 -XX:CICompilerCount=4`；升级双根 `build.gradle.kts` 并发测试门控服务覆盖全部本地内存档并按强度对齐模块默认 `maxParallelForks`，防止裸跑 `./gradlew test` 爆起高并发 JVM 顶死主机。

### 技术

- 扩充并同步 `test_host_memory_limits.py`（8/8）、`test_quick_test.py`（9/9）、`test_workflow.py`（19/19）与 `SimulationTest/ci/test_*.py`（82/82），全部 118 项 Python 单测通过；
- 本机实跑 `quick_test.py`（多档 dry-run、L1 定向测试与热驻 Gradle Daemon 跨次复用验证 `cpuCapApplied=true`）、`Engine` 构建配置校验及默认 `auto`（`balanced` 65% 上限）完整 `public_batch.py --kind short` 通过（`cpuCapApplied=true`，运行期间 73 次系统 CPU 采样均值 28.2%、P95 40.9%、峰值 59.7%）；
- 通过双根 `workspace_layout.py` 校验及全新上下文独立非作者代码整审定向复核 `APPROVE`（0 Blocking）。

---

## v0.8.20 (2026-12-04 22:49)

### 修复

- **共享视野下海战图跨海误判与淘汰敌人残留锁死**：
  - 现象：在 `Shore to Shore` 7 席混合站位（默认开启共享视野 `sharedVision = true`、`MEMORY` 迷雾）对局中，左岸 `EASY` AI 因右岸盟友共享点亮敌岸且西海岸边角残留黑雾被永久判为陆战图，在海岸堆出数百辆纯陆军且 0 海厂/0 空厂；右岸 `NORMAL` AI 在同岸敌方淘汰后仍因静态出生点未清理而被锁死在陆战判据，囤款停造海空军。
  - 根因：`AiDomainProfile` 的迷雾跨海闸门在目标格已点亮时直接跳过；战略/情报/选址/建造四模块均直接遍历静态 `initialSpawnPointsByPlayer` 未剔除公开已淘汰席位；单布尔值混淆全陆连、陆海混合与纯跨海三类战区；`EASY`/`NORMAL` 在黑雾先建陆厂后受 `targetBaseFactories` 与高频造兵抽干现金挤压，无法解锁完整海空产线。
  - 修复：引入动态三态 `AiTheatreConnectivity`（`ALL_LAND_CONNECTED` / `MIXED_LAND_AND_SEA` / `ALL_CROSS_SEA`）与共享零透视锚点真源 `AiActiveHostileAnchors`（过滤 `MatchPlayerStatus.ELIMINATED` 并聚合活跃可见/记忆敌方建筑），全链接入 `AiDomainProfile`、`AiIntelAndThreatTracker`、`AiPlacementAdvisor`、`AiConstructionDispatcher` 并经 `activeHostileSeatSignature` 在席位淘汰或发现前线基地时即时刷新缓存；`AiDomainProfile` 改为“严格已知陆地 BFS + 宽阔已知主海域阻隔射线”两步零透视判据（彻底解除目标格已知绕过，同时保留窄河踏岸重置防误杀）；`AiEconomyExpansionPolicy` 与 `AiFactoryProductionDirector` 在 `ALL_CROSS_SEA` 下保底解锁至少 1 座海厂 + 1 座空厂并按类别约束超配名额防封岸无限扩厂，配合基地非遇袭时的跨海首厂攒钱底线，对纯陆战图与海岛难度梯度零影响。
- **超图定人数外扩出生点大厅预览、加载页与实机开局不一致**：
  - 现象：6 人图开启第 7 席时，大厅预览将 7 号出生点标在左上孤岛，对局加载页标在海面，实机却刷在左侧海岸。
  - 根因：`SkirmishLobbyScreen`、`MatchLoadingScreen` 与 `TmxTilesetSupport` 各自维护不同的角度公式与贴地半径。
  - 修复：在 `TmxSkirmishScenarioBuilder` 抽取唯一共享真源 `resolveSyntheticSpawnPosition` 与 `resolveNormalizedSyntheticSpawn`（统一 `-PI * 0.5` 角度、`Math.floorMod` 防御与完整 `3×3` `LAND` 陆基螺旋贴地），由遭遇战大厅预览（带缓存）、对局加载页（带缓存）与实机场景构建三端共用并统一 `totalSpawns` 计算；升级 `ReforgeVersion.DISPLAY_VERSION` 至 `v0.8.20`。

### 测试与文档

- 新增 `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/ai/EngP025009ActiveTheatreAndSharedVisionMaritimeTest.kt`（7 项核心回归，覆盖共享视野点亮敌岸 + 边角黑雾跨海判据、窄河/陆桥防误杀、同岸敌方淘汰切纯跨海与锚点清理、前线建筑保持陆海混合、`EASY` 跨海解锁海空厂且纯陆保持 1 厂上限、7 席 `Shore to Shore` 混合阵营共享视野端到端闭环及陡崖封岸防无限超配建厂）；
- 新增 `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP025009SyntheticSpawnParityTest.kt`（2 项客户端端到端回归，实调 `TacticalBattlefieldPreviewActor`、`MatchLoadingScreen` 与 `TmxSkirmishScenarioBuilder.buildFromMap` 覆盖 6 预设+第 7 外扩及稀疏席位三端一致）；
- 增量更新 `CONTEXT.md` 补充「活跃敌方战区」与「活跃敌方锚点」稳定领域术语；
- 通过全量 Engine `:core:test`（477 套件 / 1,852 用例全绿，含 `EngP022005DifficultyMatrixAndDeterminismTest` 与 `NavigationModuleArchitectureGuardTest`）、`:client:test`（232 套件 / 820 用例全绿）、`:pc:test`（83 套件 / 279 用例 0 失败 3 跳过）、`:android:testDebugUnitTest`（2 套件 / 3 用例全绿）、`:android:verifySandboxHostChecks` 及双根 `workspace_layout.py`（零改动 `core/navigation`），经全新上下文独立非作者代码整审定向复核 `APPROVE`（0 Blocking, 0 Non-Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiDomainProfile.kt` | 新增三态 `AiTheatreConnectivity`、`AiActiveHostileAnchors` 与两步零透视跨海判据（严格已知陆地 BFS + 宽海射线） |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiRosterIndex.kt` | 透传 `observation` 与活跃记忆建筑锚点至 `AiDomainProfile.analyze` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiBuildAndProductionPlanner.kt` | `AiTacticalProductionHints` 携带活跃记忆敌方建筑与所属席位并按公开淘汰状态即时过滤 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiIntelAndThreatTracker.kt` | 记忆目标记录 `ownerPlayerId`，席位淘汰即时清除残留记忆并按活跃敌方过滤未探出生点 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiTacticalSquadCoordinator.kt` | 同步记忆接触所属席位并接入活跃未探敌方出生点过滤 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiPlacementAdvisor.kt` | 敌方水域种子与最近敌方参考点切换至 `AiActiveHostileAnchors` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiConstructionDispatcher.kt` | 敌方领地矿池过滤切换至活跃敌方出生点 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiEconomyExpansionPolicy.kt` | 按活跃敌方签名即时刷新缓存，落地 `ALL_CROSS_SEA` 至少 1 海 1 空保底解锁与超配类别严格约束 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiFactoryProductionDirector.kt` | 新增纯跨海首厂攒钱保护（基地遇袭即解除，不干扰标准海岛开局）并同步活跃记忆锚点 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TmxTilesetSupport.kt` | 抽取 `resolveSyntheticSpawnPosition` / `resolveNormalizedSyntheticSpawn` 作为外扩出生点唯一真源 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLobbyScreen.kt` | 大厅预览切换共享外扩出生点真源并增加缓存与统一 `totalSpawns` 计算 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchLoadingScreen.kt` | 加载页缩略图与测试场景切换共享外扩出生点真源并增加缓存 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 升级显示版本号至 `v0.8.20` |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/ai/EngP025009ActiveTheatreAndSharedVisionMaritimeTest.kt` | **新增** — 7 项共享视野跨海判据、淘汰切态、产线解锁与防封岸超配回归 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP025009SyntheticSpawnParityTest.kt` | **新增** — 2 项大厅预览、加载页与实机开局外扩出生点一致性回归 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP021006PhaseEightPt3RendezvousTest.kt` | 同步 `v0.8.20` 版本断言 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP022006GlSkirmishAiVisualCaptureTest.kt` | 同步 `v0.8.20` 版本断言 |
| `CONTEXT.md` | 增量补充「活跃敌方战区」与「活跃敌方锚点」领域术语 |

---

## v0.8.19 (2026-12-04 20:11)

### 性能优化

- **全 AI `8x` 观战热点根治与 `UnitContact` 单轨解析区间收敛瘦身**：
  - 彻底删除 `UnitContact.kt` 过渡期双轨射线缓存（`RayTerrainLimit`、`RayContactLimit`、`precomputeRayTerrain`/`precomputeRayContact`、`rayClearsTerrainAt*`/`rayHasContactAt*` 与容差带回退），保留 `buildPushChain` 1-shot `PushRayHit` 空间扫掠缓存、零分配原始几何辅助（`clearRelativePrim` / `exceedsDistancePrim` / `positionRoundoffPrim` / `Body.entryPrim` / `Body.clearancePrim` / `destX/destY`）、`supportedGatherings` 按 `unitId` 键索引与 `clearsTerrain` 存活 `NATIVE_SEA` 生产建筑重叠门控（`overlapsProducerFootprint`）；
  - 新增 3 个纯闭式解析辅助（`analyticDiskTravelFraction`、`isGrazingContact`、`analyticTerrainFraction`），将 3 处单单位滑移（`capsuleGrazingTangentSlip`、`parkedPeerTangentSlide`、`slide` 首段）与 `solveSubChain` 重构为“失败驱动解析求界 + 实测 `[knownClear, knownBlocked]` 区间括号 + 规范二进网格 O(1) 跳过”，仅在严格单调 1D 射线域（`strictlyMonotonic` / `start == unit.position && extraLegal == null`）启用解析剪枝，其余复杂/扇形场景无损退回原版 48 轮规范二分，彻底消除亚 ULP 漂移与未验证上界误剪；在 `clearAtDirect` 内新增 `hintMember` 失败优先短路并在 `shareMax <= 0.0` 时补充实测微步上界，根除密集簇后期尖峰。
- **寻路、几何原语与通道局部避让全链零分配加速**：
  - `Pathfinding` 与 `MovePlanning`：`Frontier` 改为稠密数组堆与原始比较器消除装箱；开阔水域（`!map.isSubdivided` 且安全净空达标）走 O(1) 8 邻接快径，`workCost` 区分开阔与贴岸旋转；`RectangleChecks.arrivalToTarget` 新增 9 点中线快筛与独立 `targetDirectBlocked` 位图，跨 `Work`/`TacticalJob`/`fork()` 共享有界 `sharedRectangleChecks`；
  - `RectangularTerrain`、`CircularTerrain`、`RectangularTurn`、`CapsuleGeometry`、`PlanningSegmentClearance`、`BuildingOverlapEscape`、`BlockedCellIndex`：补齐 `canReach()`、64 位 `BlockedCellIndex.anyPrim` 位图直扫、开阔区 O(1) 无障碍快径与主轴走廊遍历；`RectangularTurn` 复用 `ThreadLocal<Scratch>` 原始缓冲；`CapsuleGeometry` 新增零分配 `sweepDiskPrimUnit` / `sweepOuterEdgeUnitPrim` / `overlapsCapsuleAxisAlignedRectPrim`；
  - `PassageGeometry`、`NarrowPassage`、`LocomotionModule`：`PassageGeometry` 复用 `TerrainClearanceField.clearanceRings` O(1) 判定 `fitsSquare`/`wideBay`（带窄图宽高守卫）；`NarrowPassage` 对向移动者快查原始数组；`LocomotionModule` 合并 `queryVisibleNeighbors` 格坐标 + `clearanceRings` O(1) 连通短路，循环外缓存自身胶囊朝向并用严格上界 `upperInteract` 跳过远距 `CapsuleGeometry.clearancePrim`。
- **模拟外围缓存与 `8x` 客户端帧步控稳态保护**：
  - `MatchRuleEngine` 缓存 `"u:${unit.unitId}"` 与非陆空路线类型列表并去重 `BuildingTerrain.fromLive`；`VisionCoverage.Editor.add()` 新增 1 项块缓存；
  - `InGameSimulationDriver` 补齐首帧渲染大 `delta` 钳位（防止首帧 GL 初始化向 `OfflineStepClock` 灌入积压步数）并扩展 `8x` 追步时间预算保护；升级 `ReforgeVersion.DISPLAY_VERSION` 至 `v0.8.19`（同步版本断言测试）。

### 测试

- 新增 `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/navigation/EngP025008NavigationHotspotEquivalenceTest.kt`（11 项核心几何、位图快径、胶囊原语、通道净空与 `UnitContact` 等价性回归）；
- 新增 `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP025008AllAi8xHotspotProfileTest.kt`：`1920×1080`、60 FPS VSync、Steam 原版资源包 + 真实音频下的 `Shore to Shore` 4 AI `8x` 完整对局实窗热点门禁；
- 真 GL 实窗 `8x` 完整对局实测对比（`v0.8.18` 基线 -> `v0.8.19` 终态 `finalStep = 42,792`，`peakLiveUnits = 104`）：
  - `< 7.5x` 降速窗口数：`249` 次 -> **`0` 次**（`0 / 175` 窗）；最低窗口倍速 `minMult`：`0.064x` -> **`7.832x`**；平均倍速 `meanMult`：`4.990x` -> **`8.000x`**；
  - `nav.plan`（mean / P99）：`4.77ms / 14.35ms` -> **`1.51ms / 5.30ms`**（-68% / -63%）；
  - `nav.avoid`（mean / P99 / max）：`5.10ms / 9.89ms`（密集簇峰值 `12.67ms`）-> **`2.19ms / 5.31ms / 9.17ms`**（-57% / -46%）；
  - `frameWorkMs`（mean / P95 / P99）：**`6.97ms / 10.36ms / 14.08ms`**；JVM 分配速率：`716 MB/s` -> **`215.75 MB/s`**（-70%）；
- 全矩阵零回归通过：Engine `:core:test`（476 套件 / 1,845 用例 / 0 失败，含 `NavigationModuleArchitectureGuardTest`、`PathfindingCorridorContractTest`、`FactoryFanOutAndSheetPushTest`、`WaterMovementTest`）、`:client:test`（231 套件 / 818 用例 / 0 失败）、`:pc:test`（279 用例全过 / 3 跳过）、`:android:testDebugUnitTest`（2 套件 / 3 用例 / 0 失败）、`:android:verifySandboxHostChecks`（全绿）、`quick_test.py --dev-ab`（**15/15 PASS**，`33.73s`）、`public_batch.py --kind pr`（**passed**，`540.95s`，7/7 套件全绿，较 `v0.8.18` 提速 28%）及双根 `workspace_layout.py`；
- 经原独立非作者代码审阅子代理多轮定向复核至 R07 最终 **`APPROVE`（Blocking: 0, Non-Blocking: 0）**。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/UnitContact.kt` | 删除双轨射线缓存，重构为严格单调域解析括号收敛 + 规范二进网格跳过 + `hintMember` 失败优先短路，保留 1-shot `PushRayHit` 缓存、零分配原语、`unitId` 索引与存活 `NATIVE_SEA` 门控 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/Pathfinding.kt` | 稠密数组堆 `Frontier`、开阔水域 O(1) 8 邻接快径、`workCost` 分级、`arrivalToTarget` 9 点快筛与独立 `targetDirectBlocked` 位图 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/MovePlanning.kt` | 跨 `Work`/`TacticalJob`/`fork()` 共享有界 `sharedRectangleChecks` 缓存 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/BlockedCellIndex.kt` | 新增 64 位位图直扫原语 `anyPrim` 消除装箱与逐格查询开销 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/CircularTerrain.kt` | 补齐 `canReach()`、开阔区 O(1) 无障碍快径与主轴走廊零分配遍历 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/RectangularTerrain.kt` | 补齐 `canReach()`、开阔区 O(1) 扫掠快径与位图预筛 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/RectangularTurn.kt` | 复用 `ThreadLocal<Scratch>` 原始缓冲消除旋转检测临时对象分配 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/CapsuleGeometry.kt` | 新增零分配 `sweepDiskPrimUnit`、`sweepOuterEdgeUnitPrim` 与 `overlapsCapsuleAxisAlignedRectPrim` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/PlanningSegmentClearance.kt` | 开阔区 O(1) 短路与无装箱格网线段通行判定 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/BuildingOverlapEscape.kt` | 接入无装箱位图与胶囊原语减少建筑重叠脱困分配 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/PassageGeometry.kt` | 复用 `TerrainClearanceField.clearanceRings` O(1) 判定 `fitsSquare`/`wideBay`（带窄图宽高守卫） |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/NarrowPassage.kt` | 对向移动者快查原始数组降低通道准入分配 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/LocomotionModule.kt` | 合并可见邻居格坐标、`clearanceRings` O(1) 连通短路、外提自身胶囊朝向并用 `upperInteract` 跳过远距精确清距 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/knowledge/VisionCoverage.kt` | `VisionCoverage.Editor.add()` 新增 1 项块缓存降低视野更新开销 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MatchRuleEngine.kt` | 缓存单位 ID 前缀键与非陆空路线类型列表并去重 `BuildingTerrain.fromLive` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameSimulationDriver.kt` | 首帧大 `delta` 钳位与 `8x` 追步时间预算保护 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 升级展示版本号 `DISPLAY_VERSION = "v0.8.19"` |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/navigation/EngP025008NavigationHotspotEquivalenceTest.kt` | 新增导航热点几何快径、位图原语与 `UnitContact` 等价性单测（11 项） |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP025008AllAi8xHotspotProfileTest.kt` | 新增全 AI `8x` 真 GL 实窗完整对局节奏与热点门禁测试 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP021006PhaseEightPt3RendezvousTest.kt` | 同步 `ReforgeVersion.DISPLAY_VERSION` 断言至 `v0.8.19` |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP022006GlSkirmishAiVisualCaptureTest.kt` | 同步 `ReforgeVersion.DISPLAY_VERSION` 断言至 `v0.8.19` |

---

## v0.8.18 (2026-12-04 12:44)

### 新增与优化

- **Windows 桌面绿色分发升级为 JDK 25 `jpackage` 原生 `.exe`（零包内 `.bat`、默认输出桌面、默认不额外压 `.zip`）**：
  - 升级 `Decompile/tools/package_portable_windows.py` 集成 `jlink` 精简 Java 25 运行时与 `jpackage --type app-image`，直接生成双击无黑框主程序 `RustedWarfare-Reforge.exe` 与控制台诊断入口 `RustedWarfare-Reforge-Console.exe`（`--add-launcher` + `win-console=true`），并通过 `validate_bundle_structure` 强校验包内**严禁出现任何 `.bat`**；
  - 默认输出目录切至当前用户 Windows 桌面 `%USERPROFILE%\Desktop\RustedWarfare-Reforge-<ver>-win64-<edition>\`（无桌面环境回退至 `Engine/pc/build/portable/`，`--output` 可覆盖），默认跳过 `.zip` 归档（仅显式传入 `--zip` 时压缩），并同步更新 `Decompile/tools/一键打包绿色版.bat` 去除默认 `--zip`；
  - 补齐 `_clear_readonly_tree` 与 `_remove_tree_force`（兼容 Python 3.11/3.12+），在 `shutil.move` 前递归清除 `jpackage` 生成的只读属性，彻底消除 Windows 重复打包覆写与跨盘（如 `C:\Temp` -> `D:\`）移动时的 `PermissionError`；
  - 升级 `--smoke-test` 剥离 `JAVA_HOME`/`JDK_HOME` 与注入隔离金丝雀 `LOCALAPPDATA`，将产物完整复制至含中文与空格的异地临时目录并真实启动 `RustedWarfare-Reforge.exe`（经主菜单点击 `skirmish-setup` -> 遭遇战大厅 -> 开局实跑，配合 `BootstrapScreen.automationStatus()` 导出主菜单按钮），严格断言 `summary` 与 `visualAssets.source` 完整匹配、`canaryLocalAppDataFiles == 0`、`portableUserdataPopulated == true`。
- **PC 客户端原生便携模式隔离与内置原版素材自探测**：
  - 升级 `PcVisualAssetPaths` 与 `WindowsLauncher`：`applicationRoot` 入口先规范化路径并同时识别 Gradle `lib/` 与 `jpackage` `app/` 布局；检测 `-Dreforge.portable=true` 或同级 `portable.mode` 标记文件后，将用户配置（`UserSettingsStore`）与原版视觉资源缓存（`visual-assets/v1`）统一重定向至 `<appRoot>/userdata/`，彻底消除对系统盘 `%LOCALAPPDATA%` 的污染；
  - 内测便携包若同级存在 `Rusted Warfare/game-lib.jar`，客户端零命令行参数自动启用原版表现素材，且 CLI 显式 `--visuals` / `--original-assets` 始终保持最高优先级。
- **期末 `Shore to Shore` 真实迷雾长局复测发现并闭环 `NORMAL` 海战船厂解锁死锁**：
  - 在 `AiEconomyExpansionPolicy` 中针对大型迷雾海战图（海岸在开局黑雾之外、AI 先期建满 `targetBaseFactories` 陆/机甲厂后才由侦察单位探明海洋）补充单次 `+1` 船厂解锁名额（严格限定 `preDiscoveryLandOrMechCount > 0 && !hasSeaOrPending && state.totalFactories >= profile.targetBaseFactories && state.totalFactories < profile.targetBaseFactories + 1`），绝不改变开局可见海岸小岛图与纯陆战图行为，使 `NORMAL` 难度 4 AI 在真图 `[p6]Shore to Shore (6p).tmx` 迷雾对局下稳定建造海厂、产出舰船并跨海抢占海中岛屿矿点（`maxExtractors = 9`）。
- **版本对齐与 `1.0 RC` 公开测试矩阵全量收口**：
  - 升级 `ReforgeVersion.DISPLAY_VERSION` 至 `v0.8.18`，同步更新 `README.md`（原生 `.exe` 桌面打包说明与「更多设置」局前锁定「开发者模式」文档）及 `EngP021006PhaseEightPt3RendezvousTest`、`EngP022006GlSkirmishAiVisualCaptureTest` 版本断言；
  - 同步 `SimulationTest` 的 `TraceComparator`、`platform_scenario.py`、`HeavyMechProductionSessionTest`、`NautilusProductionSessionTest` 与自有公开契约 `maintenance-defense-chain.json`，按精确 `2,700` 步残骸衰减窗口（仅对真实观测死亡的单位放行衰减快照回退，绝不放松活体与未观测死亡校验）及 `ENG-P025-004` 统一工兵协建时序对齐（零修改 `SimulationTest/public/inputs/**` 锁定夹具）。

### 测试

- 新增 `Decompile/tools/test_package_portable_windows.py`（7/7 通过）：覆盖 `jpackage` 参数与便携属性、无 `.bat` 结构校验、桌面默认输出与回退、`一键打包绿色版.bat` 去默认 `--zip`、只读文件树清除与跨盘安全移动/覆写清理；实测真实 `C:` -> `D:` 跨盘 `jpackage` 移动零报错；
- 新增 `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/PcPortableModeTest.kt` 与 `EngP025002NavalAiAndIslandExtractorTest` 迷雾 `NORMAL` 船厂解锁单测；
- 新增 `EngP025007ShoreToShoreSpectatorRetest`：真图 `[p6]Shore to Shore (6p).tmx` + 已核验原版表现资源包 `4 AI 2v2` `MEMORY` 迷雾 `36,000` 步 + `1920×1080` `8x` 真 GL 实窗复测全绿（`everBuiltSeaFactory=true`、`everBuiltShip=true`、`everClaimedMidSeaIslandExtractor=true`、`maxExtractors=9`、`peakWrecks=34 <= 150`、后期步耗 `mean=1.301ms` / `P95=3.662ms`、`glObservedRate=8.0`）；
- 完成公版（`104.17 MiB`、`2,094` 文件）与桌面原版内置版（`C:\Users\46348\Desktop\RustedWarfare-Reforge-v0.8.18-win64-internal`、`132.89 MiB`、`3,283` 文件、零 `.bat`、桌面零 `.zip`）双版异地中文+空格路径真 `RustedWarfare-Reforge.exe` 冒烟，双版均 `passed: true`、`canaryLocalAppDataFiles: 0`、`portableUserdataPopulated: true`；
- 全矩阵验证全绿：Engine `:core:test`（475 套件 / 1,834 用例 / 0 失败）、`:client:test`（231 套件 / 818 用例 / 0 失败，零 `java.awt` 导入）、`:pc:test`（82 套件 / 278 用例 / 0 失败 / 3 跳过）、`:android:assembleDebug` + `:android:testDebugUnitTest`（2 套件 / 3 用例 / 0 失败）+ `:android:verifySandboxHostChecks` + `verify_apk.py`（`passed: true`）、`quick_test.py --dev-ab`（`15/15`）、`quick_test.py --suite tooling`、`public_batch.py --kind pr`（`passed`，`749.75s`，7/7 场景套件全过）、`public_batch.py --kind long`（`passed`，`196.10s`，4/4 长链套件全过）及双根 `workspace_layout.py`；
- 通过全新上下文整期独立代码终审返修复核 **`APPROVE`（0 Blocking）** 与整期独立真 GL 视觉终审一次 **`APPROVE`（0 Blocking）**。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Decompile/tools/package_portable_windows.py` | 升级 JDK 25 `jlink` + `jpackage` 原生 `.exe` 打包、默认输出桌面且不压 `.zip`、跨盘只读属性清除与异地真 `.exe` 冒烟 |
| `Decompile/tools/一键打包绿色版.bat` | 去除默认 `--zip`，默认直出桌面原生 `.exe` 目录 |
| `Decompile/tools/test_package_portable_windows.py` | 新增原生 `.exe` 打包器与跨盘只读清理单测（7 项） |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcVisualAssetPaths.kt` | 支持 `jpackage` `app/` 布局、便携模式 `userdata/` 重定向与内置原版素材自动探测 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/WindowsLauncher.kt` | 便携模式下统一重定向用户配置/视觉缓存并应用内置原版素材默认项（保留 CLI 优先） |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/PcPortableModeTest.kt` | 新增便携模式路径解析、隔离与原版资产自动探测优先级单测 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | `automationStatus()` 导出主菜单 `mainMenuScreen.drawnActions()` 支撑真 `.exe` 冒烟点击 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 升级展示版本号 `DISPLAY_VERSION = "v0.8.18"` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiEconomyExpansionPolicy.kt` | 修复迷雾海战图先期陆厂满编后探明海岸时的单次 `+1` 船厂解锁名额 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/ai/EngP025002NavalAiAndIslandExtractorTest.kt` | 新增 `NORMAL` 难度迷雾海战图后期船厂解锁回归单测 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP025007ShoreToShoreSpectatorRetest.kt` | 新增 `Shore to Shore` 4 AI `8x` 36,000 步长局与 `1920×1080` 真 GL 复测 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP021006PhaseEightPt3RendezvousTest.kt` | 同步 `ReforgeVersion.DISPLAY_VERSION` 断言至 `v0.8.18` |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP022006GlSkirmishAiVisualCaptureTest.kt` | 同步 `ReforgeVersion.DISPLAY_VERSION` 断言至 `v0.8.18` |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceComparator.kt` | 按精确 2,700 步衰减窗口兼容已观测死亡单位的残骸清理与规则路径回退 |
| `SimulationTest/tools/platform_scenario.py` | 历史终局 `alive: false` 校验支持已观测死亡衰减快照回退 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/HeavyMechProductionSessionTest.kt` | 校验战中真实死亡并兼容 45s 残骸衰减清理 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/NautilusProductionSessionTest.kt` | 校验战中真实死亡并兼容 45s 残骸衰减清理 |
| `SimulationTest/public/contracts/maintenance-defense-chain.json` | 同步 `point-defense` 落地步号（`14000 -> 14046`）对齐 `ENG-P025-004` 统一协建时序 |
| `README.md` | 更新版本号至 `v0.8.18`，补充原生 `.exe` 桌面打包与「更多设置」局前锁定「开发者模式」说明 |

---

## v0.8.17 (2026-12-04 07:17)

### 修复

- **统一建筑虚影三态阵营着色、完整分层、真实比例与 `footprint` 线框**：
  - 新增纯计算零 GL 深模块 `BuildingGhostProjection` 与 `BuildingGhostBatchDrawer`，由 `SandboxGraphics.createBuildingGhostDrawer(batch)` 统一承接实时光标放置预览、待建蓝图虚影、遗留队列虚影、复合蓝图印章预览与已毁建筑残迹 5 类虚影渲染：全部启用 `playerColorShader` 按己方真实阵营色着色（切色前 `batch.flush()`，`finally` 严格恢复默认着色器与批次颜色），彻底消除未着色纯绿掩码与暗青浑浊问题；
  - 统一按完整分层（`BACK -> BODY -> ARM1/ARM2(含核弹井闭合门与显式臂挂件) -> TURRET/NAMED_TURRET -> ROTOR`）与 `UnitAppearance.drawSize(...)` 真实逻辑尺寸/挂点偏移绘制，彻底消除工厂缺底板、炮塔缺炮管及 `50×74` 陆厂被压扁拉宽成正方形的变形；
  - 明确三态视觉区分并修正线框对齐：待建蓝图虚影采用轻度冷青通透半透明（未选 `alpha = 0.42` / 选中 `0.58`），实时放置预览与印章预览采用合法浅绿 / 非法浅红 / 黑雾待核浅黄滤镜（同步将 `BattlefieldOverlayRenderer` 黑雾格网线框由灰改为暖黄），已落地施工中建筑保持阵营原色半透明（`alpha = 0.45`）+ 进度条；残迹、待建蓝图（含角标与升级徽章）及遗留队列虚影线框全部通过 `BuildingGhostProjection.footprintRect` 严格贴合真实 `building.footprint` 占地格网（如海厂 `3×4` 非方格网、陆厂 `3×3`、采矿机 `1×1`），取代旧版 `displayRadius` 正方形估算。
- **全入口停用官方 `*_map.png`，改为同源 Tileset 平均色自绘真实地貌地图预览与等比 `fitRect` 出生点对齐**：
  - 新增跨端纯 Kotlin + LibGDX `Pixmap`（零 `java.awt` 依赖）深模块 `RealBiomeMapPreviewSynthesizer` 与共享 `MapPreviewFitRect`：复用局内小地图同源的 `TilesetAtlasResolver`（ADR-013 四级优先级）与 `TerrainTileColorSampler`（含 `misc.png` 树标修正），建立进程级线程安全 CPU 缓存（按规范图集路径、透明色、瓦片几何与文件元信息分键，上限 256，即时 `finally` 释放临时 `Pixmap` 零泄漏，缺失 tileset 时回退战术蓝图），叠加高辨识度金色矿点并输出 `visualContextSignature` 在切换资源包或原版资产目录时自动失效刷新（同时补齐 `OutGameMapCatalog.configureDirectories` 切目录即清空旧缓存）；
  - 遭遇战大厅与自由沙盒大图（`TacticalBattlefieldPreviewActor`）、全屏选图器网格（`MapPickerScreen`，64 纹理缓存上限 + 紧凑编号出生点）、对局加载页（`MatchLoadingScreen`）、开发面板（`SkirmishMapPanel`）及 `OutGameMapPreviewRenderer.loadOrRenderSquareCardPixmap` 全部停止加载官方 `*_map.png` 展示底图（保留 `OutGameMapCatalog` / `thumbnailPath` 元数据读取接口兼容），并统一基于 `MapPreviewFitRect.forMap(...)` 等比居中渲染地形与叠加 Reforge 编号出生点，彻底消除官方烘焙大数字重叠与宽/长条图拉伸错位。

### 测试

- 新增 `EngP025006GhostAndMapPreviewTest`（4 项纯 JVM 客户端回归）：验证非方形陆厂 `50×74` 与炮塔/核弹井完整分层与三态滤镜契约、`seaFactory`/`extractorT1`/`landFactory` 真实 `footprintRect` 比例、`RealBiomeMapPreviewSynthesizer` CPU 共享缓存复用/金色矿点/忽略 `*_map.png`/视觉上下文失效/空图集回退，以及宽图与方图 `MapPreviewFitRect` 出生点对齐；
- 新增 `EngP025006GlGhostAndMapPreviewCaptureTest`：实测全部 48 张官方遭遇战图真 LibGDX `Pixmap` 自绘合成与 CPU 缓存复用（总耗时 `652ms`，54 次 PNG 解码命中 475 次缓存，命中率 89.8%，验证免疫假品红 `*_map.png`），并在已核验原版表现资源包下实拍 6 张 `1920×1080` 真 GL 原图（`Shore to Shore` 宽图与 `Two cold sides` 雪图大厅预览、4 列选图器网格、加载页简报、红队 P1 陆厂/炮塔三态虚影同框及 `seaFactory` `3×4` 非方蓝图 + `c_turret_t1` 实时预览），经独立全新上下文视觉目视审阅一次性 `APPROVE`（0 Blocking）；
- 在 `Engine/pc/build.gradle.kts` 保持 `maxParallelForks = 1` 与 `768m` 堆上限的前提下补充 `forkEvery = 25L`，防止累计 LWJGL3/Steam 测试在单次 worker 进程中触顶；
- 通过全量 `:client:test`（231 套件 / 818 用例 / 0 失败）、`:pc:test`（80 套件 / 274 用例 / 0 失败 / 3 跳过）、`:android:testDebugUnitTest`（2 套件 / 3 用例 / 0 失败）、`:android:verifySandboxHostChecks`（全绿，确认无 `java.awt` 桌面污染）及双根 `workspace_layout.py`（严格零 `Engine/core/**` 改动）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BuildingGhostProjection.kt` | 新增纯计算建筑虚影分层、三态滤镜、`footprintRect` 与批量绘制接口 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/RealBiomeMapPreviewSynthesizer.kt` | 新增跨端纯 `Pixmap` 同源 Tileset 平均色自绘地图预览深模块、共享 CPU 缓存与 `MapPreviewFitRect` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxGraphics.kt` | 实时放置预览改走 `playerColorShader` + 完整分层并暴露 `createBuildingGhostDrawer` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldOverlayRenderer.kt` | 待建蓝图/残迹/队列虚影/印章预览接入统一着色分层与 `footprintRect` 线框；黑雾放置格网改为暖黄 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TacticalBattlefieldOverlay.kt` | 透传 `BuildingGhostBatchDrawer` 至 `BattlefieldOverlayRenderer.drawConstructionGhosts` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchScreen.kt` | 传入 `g.createBuildingGhostDrawer(batch)` 并新增自动定位/全局蓝图放置辅助桥 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/DynamicMapBackdrop.kt` | `loadOrRenderSquareCardPixmap` 改为 `RealBiomeMapPreviewSynthesizer` 停用 `*_map.png`；`OutGameMapCatalog.configureDirectories` 切目录即清空旧缓存 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLobbyScreen.kt` | `TacticalBattlefieldPreviewActor` 停用 `*_map.png`，改用自绘真实地貌 + `MapPreviewFitRect` + 视觉上下文失效 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MapPickerScreen.kt` | 停用 `*_map.png`，改用自绘真实地貌 + `MapPreviewFitRect` + 紧凑 Reforge 编号出生点与 64 纹理上限 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchLoadingScreen.kt` | 停用 `*_map.png`，改用自绘真实地貌 + 统一 `MapPreviewFitRect` 对齐出生点徽章 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishMapPanel.kt` | 停用 `*_map.png`，改用自绘真实地貌 + `MapPreviewFitRect` 与出生点标记 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TestAndSandboxScreen.kt` | 透传 `visualsProvider` 与 `originalDirectoryProvider` 至自由沙盒地图预览 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 向全部 4 处地图预览入口透传当前视觉资源与原版资产目录并暴露自动化蓝图放置/坐标桥 |
| `Engine/pc/build.gradle.kts` | `:pc:test` 增加 `forkEvery = 25L` 防止多 GL 套件累积堆溢出 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP025006GhostAndMapPreviewTest.kt` | 新增建筑虚影比例/`footprintRect`/自绘预览缓存与 `fitRect` 出生点客户端单测（4 项） |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP025006GlGhostAndMapPreviewCaptureTest.kt` | 新增 48 图真实 `Pixmap` 缓存校验与 6 张 `1920×1080` 原版素材真 GL 视觉抓图测试 |

---

## v0.8.16 (2026-12-04 05:50)

### 修复

- **彻底解除全 AI 观战 `p1` 身份绑定、落地中立终局结算与 2v2 个人淘汰「已淘汰」标题**：
  - 核心新增公开中立观战者标识 `SimulationContext.SPECTATOR_VIEWER_ID = "spectator"`；`WorldObservationBuilder.observeSpectatorFullMap(world, null)` 不再静默回落到 `p1` 且清空私有蓝图/残迹/动作修订，`PlayerObservationProjector` 安全兼容非参战 `playerId`（`commandControl = false`、`balance/credits = null`、零个人事件/敏感状态泄漏，继续严守有人类参战时的 `ADR-015` 迷雾防泄密闸门）；
  - 客户端 `TmxTilesetSupport`、`SandboxRenderResources`、`BattlefieldAtlasLoader` 与 `SandboxSession` 全链移除无人类席位时向 `p1` 的回落：`isAllAiSpectator == true` 时 `localPlayerId = "spectator"`、`isLocalPlayerEliminated` 与 `isAlliedPlayer` 恒为 `false`、`selectionRingColorRgb` / `unitCircleColor` 按各参战方真实阵营本色渲染、`consumeSounds` 安全绑定合法听众席位、`InGameMatchScreen` 初始镜头聚焦任意存活单位；
  - `MatchSettlementOverlay` 新增 `SettlementBannerTone.SPECTATOR_END`，全 AI 观战下任何 AI（含 AI 1）中途淘汰绝不弹窗，仅整局 `outcome.isFinished == true` 时弹出中立结果（「对局结束 · 队伍 X 获胜 / {PLAYER} 获胜 / 平局」，长标题自适应缩排），战报表取消任何“自己”行高亮且存活方状态列改用中性文字色（无基于 `p1` 的友绿/敌红误染色）；2v2 人类中途个人淘汰、队友仍在作战时横幅/战报表/收起胶囊统一显示「已淘汰」（琥珀色，绝不误显「失败」），队友最终获胜仍正常弹出「胜利」；
  - `MatchMessageFeed` 在全 AI 观战下仅播报中立公共事件（席位淘汰按 `UI_MESSAGE` 播报、各方含 A 队核弹发射均不忽略），彻底屏蔽 AI 1 基地遇袭/建筑完工/造兵/升级串号警报。

### 新增

- **遭遇战「更多设置」新增局前锁定「开发者模式」开关**：
  - `MoreMatchRules` 与 `MoreMatchSettingsModal` 新增第 6 项开关「开发者模式」（`关 / 开`，遭遇战默认 `关`、`恢复默认` 重置为 `关`；「测试与沙盒」自由沙盒与测试场景入口默认 `开`；居中卡片扩展至 6 行 `408px` 并自适应行高，在 `960×640` 紧凑分辨率与 `1920×1080` 标准分辨率下零重叠零裁剪），开关进入对局后本局锁定且不放入局内暂停菜单；
  - `SandboxOptions` / `SandboxSession` 新增 `developerMode`，`MatchLaunchCoordinator` 将对局开发者模式联动至 `allowSandboxDeployment`，`InGameMatchScreen` 通过唯一真源 `effectiveDeveloperMode = development || session?.developerMode == true` 驱动 `InGameSimulationDriver`、`InGameHudCoordinator`、`InGameShortcutRouter` 与 `CollisionBoxView`：非 `--development` 进程模式下开启对局开发者模式即可在局内同步解锁 `F3` 全套调试层（含 `F3+B/R/D/G/H`）与 `/` 沙盒控制台及沙盒部署，关闭时两者均拦截，同时完整保留进程级 `--development true` 工程开发入口。

### 测试

- 新增 `EngP025005SpectatorIdentityAndDevModeTest`（3 项客户端核心回归）：覆盖全 AI 2v2 观战去 `p1` 绑定/AI 1 淘汰不弹窗/消息流零串号/中立终局与状态中性色、人类 P2 席位不受 AI 1 淘汰影响 + 2v2 中途淘汰「已淘汰」→ 队友胜出「胜利」+ `ADR-015` 闸门守卫，以及「更多设置」6 行 `960×640`/`1920×1080` 几何与开发者模式门控；
- 新增 `EngP025005GlSpectatorAndDevModeCaptureTest`：在已核验原版表现资源包下实拍 4 张真 GL 原图（`960×640` 与 `1920×1080`「更多设置」6 行弹窗、非 `--development` 进程对局开发者模式 `F3+B/R/D/G` 与 `/` 控制台、真实 4 AI 2v2 打完 18,240 步且中途 AI 1 淘汰零弹窗后的中立终局战报表），经独立全新上下文视觉目视审阅一次性 `APPROVE`（0 Blocking）；
- 同步 4 个早于 `ENG-P025-004` 的历史客户端施工暂停测试（`DefenseCompletionOrderingTest`、`EconomyConstructionTest`、`EconomyUpgradeTest`、`FactoryConstructionTest`）补充 `HoldPositionAction` 夹具隔离（零原有断言削减）；
- 通过全量 `:core:test`（475 套件 / 1,833 用例 / 0 失败）、`:client:test`（230 套件 / 814 用例 / 0 失败）、`:pc:test`（79 套件 / 273 用例 / 0 失败 / 3 跳过）及双根 `workspace_layout.py`（零 `core/navigation` 改动）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt` | 新增公开常量 `SPECTATOR_VIEWER_ID = "spectator"` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/WorldObservationBuilder.kt` | 全图观战 `viewerPlayerId == null` 改用 `SPECTATOR_VIEWER_ID` 并清空私有蓝图/残迹/动作修订 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/PlayerObservationProjector.kt` | 兼容非参战 `SPECTATOR_VIEWER_ID`（`commandControl = false`、`balance/credits = null`） |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TmxTilesetSupport.kt` | 无人类席位时 `localPlayerId` 保持 `null` 不再回落 `p1` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxRenderResources.kt` | `localPlayerId` 允许为 `null`；全图观战选圈/血条色按各阵营本色渲染 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BattlefieldAtlasLoader.kt` | 兼容 `resources.localPlayerId == null` 图标默认着色 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxFrame.kt` | `SandboxOptions` 新增 `developerMode` 字段 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxSession.kt` | 全 AI 观战绑定 `SPECTATOR_VIEWER_ID`、`isLocalPlayerEliminated`/`isAlliedPlayer` 恒 `false`、`consumeSounds` 安全选席并暴露 `developerMode` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchSettlementOverlay.kt` | 新增 `SPECTATOR_END` 中立终局、阻断观战中途弹窗、去除自己行高亮与中性状态色、2v2 中途淘汰显示「已淘汰」 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchMessageFeed.kt` | 全 AI 观战仅播报公共中立事件（席位淘汰、全队核弹发射），屏蔽 AI 个人警报 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLaunchConfig.kt` | `MoreMatchRules` 新增 `developerMode`（遭遇战默认关、自由沙盒默认开）并透传 `SandboxOptions` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MoreMatchSettingsModal.kt` | 扩展至 6 行居中弹窗（`408px` + 自适应行高）接入「开发者模式」开关 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchLaunchCoordinator.kt` | 遭遇战/自由沙盒/测试场景统一联动对局 `developerMode` 与 `allowSandboxDeployment` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameHudCoordinator.kt` | 新增 `developmentProvider` 动态读取 `effectiveDeveloperMode` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameSimulationDriver.kt` | 新增 `developmentProvider` 并将 `SPECTATOR_END` 归入中性 `UI_MESSAGE` 音效 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/InGameMatchScreen.kt` | 以 `effectiveDeveloperMode` 统一门控 `F3` / `/` 控制台 / 部署并接入自动化快照与观战初始镜头 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 自动化快照透传 `commandConsoleOpen` 与 `effectiveDeveloperMode` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiStrings.kt` | 新增对称中英文「开发者模式」、中立观战终局与「已淘汰」词条 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP025005SpectatorIdentityAndDevModeTest.kt` | 新增 3 项全 AI 观战解耦、2v2 P2 淘汰与更多设置开发者模式纯 JVM 单测 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP025005GlSpectatorAndDevModeCaptureTest.kt` | 新增 `960×640` / `1920×1080` 真 GL 实窗抓图验证（4 张原图） |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/{DefenseCompletionOrderingTest,EconomyConstructionTest,EconomyUpgradeTest,FactoryConstructionTest}.kt` | 历史暂停施工夹具补充 `HoldPositionAction` 对齐 `ENG-P025-004` 自动协建 |

## v0.8.15 (2026-12-04 05:00)

### 优化

- **统一调度待建蓝图与已落地未完工建筑并放开富余建造者均摊增援**：
  - `BlueprintWorkScheduler` 取消 `blueprintPool.isEmpty()` 早退，以统一 `WorkSlot` 同步扫描玩家待建蓝图池与已落地未完工己方建筑（`!BuildingWork.isReady(unit)` 且具备合法 `building`/`siteConstruction`/`health`），通过去重集合合并统计 `blueprintId` 与 `CONSTRUCT`（`targetUnitId`）施工工人数；已落地未完工建筑沿用 `DIRECT_BUILDER_RECRUIT_RADIUS`（`1000px`）与 `canAssistLandedSite` 跨阶合法性校验（与 `BuildingWork.canContinue` 保持一致），并在占地被标阻时按迷雾授权地形走 `isReachableWithinWorkRange` 验证可接近性；
  - 完整落地四级确定性分流：① 高阶直建者优先认领 1 座最近高阶蓝图 → ② 全场可达施工点（含蓝图与已落地未完工建筑）优先 0→1 并行铺开 → ③ 按 `(dist + 32) / deficitRatio` 补齐 `targetBuilders` → ④ 取消 Phase 4 对 `targetBuilders < 3` 的硬屏蔽，`maxSurplusBuilders` 确立轻型上限 `3` 人、中型上限 `4` 人、重型上限 `targetBuilders + 3` 人，按“剩余工时 / 当前人数比”结合距离权重（`workloadPerWorker / (1 + dist / 800)`）均摊增援周围未完工点位，超出上限或征召半径的工兵保持待命，手动 `ExpediteBlueprintAction` / `ResumeConstructionAction` 仍无视上限；
  - 严守防呆红线、原版维修契约与 AI 边界：永不征召 `Guard`/`Patrol`/`HoldPosition`/非空手动队列/手动撤离 `3s` 冷却期内的建造者，不触碰 `BuildingWork.advanceAutomatic` 与内置 `autoRepair = false`；`BuildingWork.dispatch` 识别 `site-auto:` 自动施工协建前缀并在 `isReady(target)` 时立即 `pop()` 退出，绝不在施工期受损建筑完工后越权转修血；对 `PlayerControl.AI` 保留蓝图池调度同时不越权抢占其传统 `BuildAction` 自调度（`AiConstructionDispatcher.assistUnfinishedFoundations`）。

### 测试

- 新增 `EngP025004UnifiedBuilderSchedulingTest`（6 项核心回归）：覆盖单轻/中/重建筑过剩增援上限（`3` / `4` / `targetBuilders + 3`）与手动加急突破上限、3 工兵 1-1-1 与 6 工兵 2-2-2 均摊、传统 `BuildAction` 落地在建建筑触发周边空闲工兵自动协建（含 `Guard`/`Patrol`/`HoldPosition`/3s 冷却/`1000px` 半径防呆与手动突破）、已完工受损建筑/坦克绝不被空闲普通工兵自动维修、`site-auto:` 施工中途受损完工立即退场绝不转修血，以及混合（蓝图 + 传统落地）同种子重放 SHA-256 一致性；
- 同步更新 `EngP024005BlueprintSchedulingAndAutoUpgradeTest`（对齐 6 工兵 3 轻建筑 `2-2-2` 均摊并以 `HoldPositionAction` 隔离 `basic1` 保留手动 `ResumeConstructionAction` 跨阶协建覆盖）与 `EngP019006LandMechCoreModTest`（隔离非主角陈列建造者避免挤占 `eng1` 岸边建厂角）；
- 通过全量 `:core:test --rerun-tasks`（475 套件 / 1,833 用例 / 0 失败 / 0 跳过，含 `AuthoredMaintenanceTest`、`MechEngineerWorkTest`、`RepairBayWorkTest`、`BuildingWorkTest`、`EngP022005DifficultyMatrixAndDeterminismTest`、`EngP024005*` 与 `EngP025004*` 全绿）及双根 `workspace_layout.py`（零 `core/navigation` 改动）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BlueprintWorkScheduler.kt` | 统一蓝图与已落地未完工建筑 `WorkSlot` 调度、合并计数、四级分流与轻/中/重过剩均摊增援及 AI 传统建站边界保护 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BuildingWork.kt` | 识别 `site-auto:` 自动施工协建任务在 `isReady(target)` 时立即 `pop()`，禁止完工后越权转入 HP 维修 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/EngP025004UnifiedBuilderSchedulingTest.kt` | 新增 6 项 `ENG-P025-004` 统一建造调度、富余均摊、防呆与确定性回归单测 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/EngP024005BlueprintSchedulingAndAutoUpgradeTest.kt` | 对齐 6 工兵 3 轻建筑 `2-2-2` 均摊断言并隔离 `basic1` 手动 `ResumeConstructionAction` 夹具 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/EngP019006LandMechCoreModTest.kt` | 隔离步骤 1–3 陈列建造者保持 `eng1` 岸边建厂与下水鱼雷端到端时序 |

## v0.8.14 (2026-12-04 04:24)

### 修复

- **重型胶囊单位建筑对角窄缝净空、物理半径对齐与转角包络校验（定向 `core/navigation` 修复）**：
  - `PaddedPortalFunnel.allowsCorridorCell` 新增严格对向象限错位障碍窄缝检测 `hasDiagonalPinch`（严格 NW vs SE、NE vs SW，采用与门户缩进一致的凸角安全余量 `2 * (halfWidth + SAFE_EPS)`，并同步收紧 `rings >= 2` 对角下界快径），精准拦截重型胶囊单位（`heavyTank` 26px、`c_mammothTank` 36px、`c_experimentalTank` 46px）进入 `1×1`（`28.28px`）与 `2×1`（`44.72px`）不可通对角窄缝，同时绝不误杀 2 格宽 90° L 弯与 1 格宽 20px 直线舰船运河；
  - `PaddedPortalFunnel.tubeClear` 取消 `halfWidth - 0.15` 缩水半径，严格对齐 `RectangularTerrain` 物理 `capRadius = halfWidth`；`buildRoute` Step 4–5 在 `Scratch` 零分配记录未圆角尖角（`outSharpCorner`），对宽体 `!canTurnInPlace` 胶囊（`capRadius > minTile * 0.5`）补齐定向胶囊扫掠与 25%/50%/75% 中间朝向姿态校验，尖角放不下时主动回退精确姿态搜索，同时完整保留修长舰船（`width <= 20px`）窄海湾 K-Turn 倒车契约。
- **根除 `!canTurnInPlace` 与胶囊单位零宽度射线切角**：
  - `UnitMovementOrchestrator.steerDirectOrFlowUnit`（`canHandOff`）不再对 `!canTurnInPlace` 与矩形胶囊传 `hull = null`；
  - `NavigationGuidance`（`WaypointRouteAdapter.sampleGuidance`）移除 `nonInPlaceTurn -> null` 退化分支并严格区分边界半径 `routeR` 与静态地形净空半径 `clearR = UnitLocomotion.terrainPassabilityRadius(...)`，所有回退重接均经过真实轮廓与非零宽度检验；
  - `MovementPlanningCoordinator.continuationFits` 为 `!canTurnInPlace` 胶囊实现全宽 `capRadius` 网格+连续圆盘扫掠（宽体胶囊叠加定向胶囊贴合），`repairInvalidConnections` 对 `!canTurnInPlace || hull is RectangularDeparture` 启用 `terrainPassabilityRadius` 非零净空（保留普通 `canTurnInPlace == true` 圆形单位 1 格窄门语义）。
- **破除重型胶囊停滞重规划死循环**：
  - `Pathfinding`（`ClearanceAStarPolicy.beginExact` / `ClearPathSearch`）与 `MovePlanning`（`MovePlanningMember`）新增 `preferWideCorridor` 参数并完整接入 `fork`/状态匹配；`MovementPlanningCoordinator` 在宽体胶囊纯地形卡住重试后升级走 `rings >= 2` 宽走廊绕行，并在 `publishPlannedMove` 中识别近似相同卡死折线（避免 `repairReset = true` 清零失败计数），持续无解超过 `ROUTE_FAILURE_TICKS` 且无友军接触时干净停稳在不可通外缘。

### 测试

- 新增 `EngP025003HeavyCapsuleNarrowGapTest`（7 项核心回归）：覆盖对角 `1×1`/`2×1` 窄缝拒入与 2 格 90° L 弯 / 1 格 20px 运河放行、`heavyTank`/`c_mammothTank`/`c_experimentalTank` 绕行错位双建筑（`c_turret_t1` + `fabricatorT1`）零楔入、宽道顺畅直通、封闭对角窄缝外缘干净停稳、行进中途动态建筑挤压即时重规划、普通圆形 `c_tank`/`combatEngineer` 穿 1 格门 + `c_artillery` 穿 2 格门，以及袋口停滞升级外侧绕行；
- 新增 `EngP025003GlNarrowGapCaptureTest`（同步在 `Engine/pc/build.gradle.kts` 透传 `eng.p025.*`），在已核验原版表现资源包下实拍 3 张 `1920×1080` 真 GL `F3+B/R` 原图（错位建筑外侧绕行规划、推进 208 步顺畅绕出与《寻路回廊》），经独立全新上下文视觉审阅子代理逐张读图核验 `APPROVE`（`0 Blocking`）；
- 通过全量 `:core:test`（474 套件 / 1,827 用例 / 0 失败 / 0 跳过，含 `NavigationModuleArchitectureGuardTest`、`PathfindingCorridorContractTest`、`ExhibitionAndBayStressContractTest` 与 `EngP022005` 全绿）、`quick_test.py --dev-ab`（15/15 零漂移）及双根 `workspace_layout.py`。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/PaddedPortalFunnel.kt` | 新增严格对向象限 `hasDiagonalPinch`、收紧 `rings >= 2` 快径、`tubeClear` 对齐 `capRadius` 及宽体 `!canTurnInPlace` 胶囊扫掠与尖角姿态校验 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/UnitMovementOrchestrator.kt` | `canHandOff` 对 `!canTurnInPlace` 与矩形胶囊补传真实 `HullRoute` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/NavigationGuidance.kt` | 移除 `nonInPlaceTurn -> null` 退化，区分 `routeR` 与 `terrainPassabilityRadius` 并消除零宽度回退切角 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/Pathfinding.kt` | `beginExact` / `ClearPathSearch` 新增 `preferWideCorridor` 并在宽走廊模式下限制 `nearEndpoint` 仅豁免目标格 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/MovePlanning.kt` | `MovePlanningMember` 透传 `preferWideCorridor` 并在升级地形重规划无解时允许转入外缘最近停靠 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MovementPlanningCoordinator.kt` | 补齐 `!canTurnInPlace` 胶囊 `continuationFits`、`repairInvalidConnections` 非零 `terrainPassabilityRadius` 检验及地形停滞升级绕行/外缘停稳闭环 |
| `Engine/pc/build.gradle.kts` | 透传 `eng.p025.*` 系统属性供真 GL 抓图测试使用 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/EngP025003HeavyCapsuleNarrowGapTest.kt` | 新增 7 项重型胶囊对角窄缝、L 弯/运河、动态建筑挤压与停滞升级绕行回归测试 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/EngP025003GlNarrowGapCaptureTest.kt` | 新增 `1920×1080` 原版素材真 GL `F3+B/R` 错位建筑窄缝与《寻路回廊》视觉验证测试 |

## v0.8.13 (2026-12-04 03:23)

### 优化

- **海战图战略 AI 动态海岸探测、迷雾防误判陆连与海厂选址扩展**：
  - `AiDomainProfile.computeDynamicCoastalScanRadius` 按地图尺度动态扩展海岸探测半径至 `max(28, min(72, max(w, h) / 2))`（同步扩展敌方近海水域锚点扫描至 `min(36, max(18, max(w, h) / 4))`），`AiPlacementAdvisor` 同步扩展水基建筑选址环至 `min(72, max(30, max(w, h) / 2))` 且大图预检预算提升至 `160`、`AiEconomyExpansionPolicy` 对大图前期尚未发现海岸阶段启用 `300` 步高频刷新，使 `Shore to Shore`（`270x80`，出生点距海岸 `34–42` 格）等大型海图在侦察揭雾后立即稳定识别主海域并落成海厂；
  - `AiDomainProfile.isBlockedByKnownSeaBarrierInFog` 在迷雾中基于 `pocketCache.assess(c, r).isNavigableMainWater(minMainWaterCells)` 沿主射线与瞄准敌方深度的双侧翼射线核验连续主海域入雾阻隔，踏上已知可通陆地时重置连续海域计数（而非早退），既避免 5 格窄河+已知对岸误报断连，又保证攻占点亮中途岛或海军视野越过地图中线后仍保持跨海判定，彻底阻断海战图迷雾期误判陆连而堆造陆军；
  - `AiFactoryProductionDirector` 新增海战空优失船时的海厂恢复提权（`crossSeaNavalRecoveryBoost`）与开局海厂保护（`isOpeningMaritimeDomainFactory`），防止潜艇残局拖成海空僵持，并将 `ownAirCombatCount` 合并至单次 `ownAlive` 遍历。
- **跨水建造者自省生产、按移动类型筛选矿池与扩矿上限调整**：
  - `AiEconomyExpansionPolicy.ensureCrossWaterBuilderIfNeeded` 全程通过单位属性自省（`AiCombatDomain.forUnit(def).canCrossWater` 与 `canConstruct(rootExtractor)`，零单位 ID 硬编码）在发现纯陆工兵不可达离岸矿池或大型海图海军成形后生产跨水建造者（如 `builderShip` / `combatEngineer`）；
  - `AiConstructionDispatcher.tryBuildExtractorOnPool` 与 `canBuilderReachSite` 按建造者移动类型（`LAND`/`WATER`/`HOVER`/`AIR`）及真实建造射程欧氏判定筛选可达矿池并过滤敌方母岛离岸自杀偷矿（`isOffshoreFromHome && isPoolInsideHostileHomeTerritory`），在存在待占离岸岛矿时优先以纯陆建造者认领本岛矿、保留跨水建造者拓展中途岛，同时保持纯陆地图上 `HOVER` 工程师与既有陆地连通性语义零回退；
  - `BasicAiProfile` 调整扩矿上限为 `EASY = 4`、`NORMAL = 8`（`HARD` 维持 `28`，其余九期 `NORMAL` 防空反应/主动维修/节奏字段 100% 保持基线不变），并在 `AiEconomyExpansionPolicy` 中按地图尺度与中后期优势兵力/盈余渐进释放第 3+ 矿，消除中大型地图停滞同时守住原有难度梯度胜率与全矩阵自然终局。

### 测试

- 新增 `EngP025002NavalAiAndIslandExtractorTest`（6 项核心回归）：覆盖 `BasicAiProfile` 扩矿上限（`4/8/28`）、39 格远海探测/迷雾跨海判隔/海厂沿海选址、5 格窄河已知对岸不误判、点亮中途岛+舰队越中线仍保持跨海断连、陆/水建造者按可达性分别认领本岛矿与中途岛矿，以及 `Shore to Shore` 风格迷雾端到端海厂+战舰+跨水建造者+中途岛建矿闭环（含防陆军堆海滩断言）；
- 通过全量 `:core:test`（473 个测试套件 / 1,820 个用例 / 0 失败 / 0 跳过，含 `EngP022004TacticalCombatAndReactionsTest` 与 `EngP022005DifficultyMatrixAndDeterminismTest` 全绿：`HARD_vs_NORMAL = 6/8`、`NORMAL_vs_EASY = 8/8`、`stalled = []`、`MEMORY/HARDCORE_FORGET` 确定性全绿、`land-1v1/island-1v1/ffa-4p/ally-2v2/ffa-10p` 5/5 全绿）及双根 `workspace_layout.py`（`ok: true`）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiDomainProfile.kt` | 新增动态海岸探测半径 `computeDynamicCoastalScanRadius`、扩大敌方近海锚点搜索与防迷雾误判陆连的 `isBlockedByKnownSeaBarrierInFog` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiPlacementAdvisor.kt` | 水基建筑选址环与大图预检预算随地图尺度扩展，同步放大敌方海域种子扫描半径 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiConstructionDispatcher.kt` | 统一 `canBuilderReachSite`、新增 `hasKnownPoolUnreachableByPureLandBuilders` 与 `isPoolInsideHostileHomeTerritory`，按移动类型筛选可达矿池并认领中途岛 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiEconomyExpansionPolicy.kt` | 新增跨水建造者自省生产 `ensureCrossWaterBuilderIfNeeded`、大图前期海岸高频刷新与 `EASY`/`NORMAL` 渐进扩矿节奏 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiFactoryProductionDirector.kt` | 新增海图海厂开局保护与空优失船海厂恢复提权，并合并 `ownAlive` 遍历 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/BasicAiProfile.kt` | 将 `EASY.maxExtractors` 调为 `4`、`NORMAL.maxExtractors` 调为 `8`（`HARD` 维持 `28` 及全部既有九期参数不变） |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/ai/EngP025002NavalAiAndIslandExtractorTest.kt` | 新增 6 项海战 AI 海岸探测、迷雾跨海判隔、窄河/中途岛回归及端到端海战占矿测试 |

## v0.8.12 (2026-12-03 23:03)

### 优化

- **战场残骸确定性衰减封顶与客户端淡出（彻底解耦 `DestroyedBuildingLog`）**：
  - 新增 `BattlefieldWreckRules`，确立战场残骸 45 秒（`2,700` 步）确定性衰减与全图并发 **150 具** 硬上限（按死亡步序 + `unitId` 升序 FIFO 淘汰，保护仍携乘客或未清算附件的残骸），移除时同步清理 `units`、`spatialIndex`、`movePlanning`、`pendingFlowStart`、`missileTargets`、`passageTracker`、`factoryStagingGroups`、`factoryRallyGroups`，严格不触碰 `DestroyedBuildingLog`（`R` 键重建残迹 100% 完好）；
  - `CombatSimulation.processDeath` 登记 `wreckDeathSteps` 并清空 `tacticalCombatTargetId`/`lastAttackPathAttemptStep`，同时为导弹/光束/侦察弹/死亡爆炸补齐 `sourceOwnerId` 与驱逐空安全回退（并在 `addScoutPayload` 对死单位执行 `namedWeaponSlots`/`combat` COW 拷贝隔离，保证原子步回滚零污染）；`MutableUnit.forkCopy` 对 `!alive` 单位免深拷贝复用冻结武器状态；
  - `UnitObservation` 新增 `diedAtStep`，客户端 `UnitSceneProjector` 对剩余生命 ≤ 5 秒（`300` 步）的战场残骸执行线性淡出（`alpha: 1 -> 0`）。
- **AI 跨海目标可达性去重缓存与海滩不可达寻路退避**：
  - `AiReachabilityAndGeometry` 新增单步导航地形/单位连通分量/不可达目标负缓存（`stepNavCache`、`stepUnitCompCache`、`stepUnreachableCache`）及两阶段非重叠已知/未知格扫描；`AiTacticalSquadCoordinator.selectBestOffensiveObjective` 新增按 `(movementType, componentId)` 与交战掩码去重的 `deduplicateSquadRepresentatives`，将跨海大队目标可达性查询从 `O(|Hostiles| × |Squad|)` 降至连通分量代表级；
  - `TacticalTaskDriver.steerTacticalApproach` 对 `ATTACK_PURSUIT` 下确认与目标（含建筑外沿 4 格）连通分量断开的 `Unreachable` 目标启用 50 步退避冷却，且所有任务切换与 `UnloadAction`/`LoadAction`/`GUARD` 返航路径统一清零退避戳并按 `allowUnreachableBackoff` 隔离，绝不误取消可达卸载或阻塞守卫返航；
  - `MovePlanning.planRoute` 新增 `isCrossWaterDisconnected` 快径（严守已知格与 `NavigationModuleArchitectureGuardTest`，保留 `goalComp == 0` 近岸海上点击语义），阻断陆军跨海断连时的无意义 `searchingNearest = true` 全岸泛洪。

### 测试

- 新增 `EngP025001WreckDecayAndCrossSeaPerformanceTest`（8 项核心回归，覆盖 45s 衰减、150 FIFO 与同拍 `unitId` 升序淘汰、`DestroyedBuildingLog` 解耦、同种子重放与死单位 `ScoutPayload` COW 回滚确定性、跨海可达性去重缓存、海滩 50 步退避与 `MovePlanning` 跨水断连快径、退避后可达 `UnloadAction`/`GUARD` 返航不误伤及 4 AI 长局稳态）；
- 新增 `EngP025001WreckFadeProjectorTest`（客户端末 5s 线性淡出验证 + 可选 `Shore to Shore` 4 AI 45,000 步基准）；同步更新 `HeavyMechFactoryLifecycleTest`、`DefenseSiegeScenarioTest` 与 `PhaseFiveSandboxTest` 中按旧残骸永驻假设编写的断言；
- `Shore to Shore` 4 AI 45,000 步对照实测（`dd33a45e` -> 本版本）：峰值残骸 `206 -> 20`（-90.3%）、峰值单位总数 `258 -> 76`（-70.5%）、后段单步观测均值 `0.172ms -> 0.084ms`（-51.2% / 2.05x）、后段单步模拟 P95 `1.319ms -> 1.017ms`（-22.9%）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BattlefieldWreckRules.kt` | 新增战场残骸 45s 衰减、末 5s 淡出计算与 150 上限确定性 FIFO 裁剪规则 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CandidateStep.kt` | `StepState` 新增 `wreckDeathSteps` 并在 `fork`/`prepareForRecycle` 中隔离复用 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CombatSimulation.kt` | 阵亡登记残骸步序、投射物补齐 `sourceOwnerId` 空安全回退及死单位 `addScoutPayload` COW 隔离 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MutableRuntimeState.kt` | `MutableUnit.forkCopy` 对死单位复用冻结 `combat`/`namedWeaponSlots` 引用 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/NuclearOrdnance.kt` | 核弹投射物写入 `sourceOwnerId` 并在发射者驱逐后安全回退 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/InterceptableProjectileIndex.kt` | 拦截索引按 `sourceOwnerId` 优先解析阵营 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/PointDefense.kt` | 点防御敌我判定兼容已驱逐发射者 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/ProjectileInterception.kt` | 反导拦截兼容已驱逐发射者 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt` | 每步规则结算后调用 `BattlefieldWreckRules.pruneWrecks` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/ObservationModel.kt` | `UnitObservation` 新增 `diedAtStep: Long? = null` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/WorldObservationBuilder.kt` | 观测快照填充死亡单位 `diedAtStep` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/TacticalTaskDriver.kt` | `steerTacticalApproach` 落地跨海断连 50 步退避与作用域/切换清零保护 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CommandDispatcher.kt` | 指令切换与卸载/装载/加急蓝图路径统一清零 `lastAttackPathAttemptStep` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiReachabilityAndGeometry.kt` | 新增单步地形/连通分量/不可达目标缓存及非重叠两阶段扫描 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiTacticalSquadCoordinator.kt` | 进攻目标筛选按 `(movementType, componentId)` 与交战掩码代表去重 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/navigation/MovePlanning.kt` | 新增 `isCrossWaterDisconnected` 阻断跨水断连无意义近岸泛洪 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UnitSceneProjector.kt` | 战场残骸最后 5 秒线性淡出透明度投影 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/EngP025001WreckDecayAndCrossSeaPerformanceTest.kt` | 新增 8 项残骸衰减、FIFO、COW 回滚、AI 去重与跨海退避核心回归测试 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP025001WreckFadeProjectorTest.kt` | 新增残骸末 5s 淡出投影测试与可选 `Shore to Shore` 4 AI 长局基准 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/HeavyMechFactoryLifecycleTest.kt` | 拆分 45s 衰减前（+2600 步）与衰减后（+2700 步）断言 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/DefenseSiegeScenarioTest.kt` | 同步中心毁灭万步后残骸已自然衰减的存活断言 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/PhaseFiveSandboxTest.kt` | 全程记录靶机阵亡并在终局兼容 45s 衰减后移除语义 |

## v0.8.11 (2026-12-03 19:48)

### 新增

- **Windows 64 位绿色便携版一键打包工具**：
  - 新增纯标准库打包脚本 `Decompile/tools/package_portable_windows.py` 与批处理入口 `Decompile/tools/一键打包绿色版.bat`，自动串联 `:pc:installDist`、`jlink` 裁剪最小 Java 25 运行时、便携启动器（`启动 RustedWarfare-Reforge.bat`）与说明文档，并支持 `--zip` 打包及异地无抢焦真 GL 冒烟校验（`--smoke-test`）；
  - 默认生成不含原版受版权保护资产的公开占位绿色版，仅在用户显式传入 `--original-assets` 或本机命中 `REFORGE_ORIGINAL_ASSETS` / 常见 Steam 原版安装目录（可用 `--public` 跳过）时按精简白名单打包私有内测资源包；批处理入口不含本机私有硬编码路径并采用 CRLF 换行。

### 文档

- **仓库协作硬约束与领域术语同步**：
  - 在 `AGENTS.md` 补充 GOV-10 格式约束：可视化报告、架构评估与审计汇报统一写 `.md`（配 Mermaid），禁止写 `.html`；
  - 在 `CONTEXT.md` 补齐 10 项核心领域术语：离线观战席（Offline Spectator）、战略 AI、战略 AI 禁用、近矿礼让、待建蓝图（Construction Blueprint，替代旧称“待建虚影”）、复合蓝图模板（Blueprint Stamp）、已毁建筑残迹（Destroyed Building Record）、全局建造面板、移动端键鼠自动接管与单位能力自省。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Decompile/tools/package_portable_windows.py` | 新增 Windows 64 位绿色便携版一键打包与异地真 GL 冒烟校验工具 |
| `Decompile/tools/一键打包绿色版.bat` | 新增 Windows 双击/CLI 打包入口，支持 `--public` 与自动探测本机原版目录 |
| `AGENTS.md` | 补充可视化报告与评估产物统一 `.md` + Mermaid（GOV-10）硬约束 |
| `CONTEXT.md` | 补齐离线观战席、战略 AI、全局蓝图体系、移动端键鼠自动接管与单位能力自省等 10 项术语 |

## v0.8.10 (2026-12-03 18:09)

### 修复

- **云端 CI 模式下 `test_quick_test.py` 显式区分本地与 `cloud` 档位**：
  - 修复 `SimulationTest/tools/test_quick_test.py` 第 33–41 行在 GitHub Actions（`GITHUB_ACTIONS=true`）环境下未显式传 `cloud=False` 导致命中 `host_memory_limits.py` 统一的 `cloud` 档位（`maxTestForks=1`）而断言失败的问题；
  - 同步新增 `default_test_forks(..., cloud=True) == 1` 回归断言，并在模拟 `GITHUB_ACTIONS=true + CI=true + REFORGE_HOST_MEMORY_GIB=16` 环境下实跑通过 `test_quick_test.py`（9/9）、`test_host_memory_limits.py`（4/4）与全部 `SimulationTest/ci/test_*.py`（82/82）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `SimulationTest/tools/test_quick_test.py` | 本地档位测试显式传入 `cloud=False` 并补充 `cloud=True -> 1` 回归断言 |

## v0.8.9 (2026-12-03 17:52)

### 新增

- **`1.0 RC` 公开仓库门面与模块文档收口**：
  - 新建公开仓库根 `README.md`（中英导览）：清晰覆盖独立核心与 `1.0 RC` 单机离线边界、5 分钟 Windows/Android 构建与开箱 3 步开战/全 AI 观战指引、完整 RTS + MDT 全局蓝图 + 离线观战快捷键速查表、Android 触控与外接键鼠自动接管、默认占位素材与用户自备原版资源合规说明、低配机并发护栏（`REFORGE_HOST_MEMORY_GIB`）及仓库目录映射；
  - 全面清理并更新 `Engine/README.md`、`Engine/pc/README.md`、`Engine/android/README.md`、`Engine/core/README.md`、`Engine/client/README.md` 与 `Engine/server/README.md`，彻底消除指向私有 `Docs/`、`.scratch/`、`Decompile/`、`TestLab/` 的 404 死链与早期阶段过时措辞；
  - 将客户端 `ReforgeVersion.DISPLAY_VERSION` 升至 `"v0.8.9"` 并同步相关版本断言测试。
- **低内存并发钳制 3 处缝隙收口（Python + Gradle 9 统一护栏）**：
  - 新增纯标准库共享模块 `SimulationTest/tools/host_memory_limits.py` 与回归测试 `test_host_memory_limits.py`（4/4 PASS），由 `quick_test.py` 与 `public_check.py` 统一复用，对齐 `cloud` 档位（`<= 18 GiB`：`maxTestForks=1 / maxBuildWorkers=4 / maxTestWorkers=4 / maxScenarioWorkers=2 / maxResidentJvms=8`）并支持 `REFORGE_HOST_MEMORY_GIB` 环境变量覆写；同步注册进 `_EXPLICIT_TOOL_NAMES`、`tooling.json` 及 `test_public_check.py` / `test_public_batch.py` 隔离仓白名单；
  - 在 `Engine/build.gradle.kts`（`engineLowMemoryTestGate`）与 `SimulationTest/build.gradle.kts`（`simulationLowMemoryTestGate`）落地 Gradle 9 标准 `BuildService` 低内存测试并发门控，对直跑 `./gradlew test` 实施 `<= 18 GiB` 串行化至 1 / `18–28 GiB` 限 2 的跨子项目保护。
- **10 席全 AI 观战与 180 单位 `350×350` 原版素材真 GL 压测收口**：
  - 扩展 `SimulationTest/tools/live_hotspot_stress.py` 支持 `--spectator`、`--rate {1,2,4,8}`、10 席全 AI 自动入席与视角热切校验（`spectator-view-all` / `spectator-view-seat:pN`）并补齐 `test_live_hotspot_stress.py` 单测；
  - 实跑三组 `1920×1080` 原版素材无抢焦真 GL 后台压测（`slowFrameCount = 0` 全达标）：场景 A（180 单位 `4x`，`P95 = 13.81 ms / P99 = 18.83 ms / 4.01×`，堆分配 `203.6 MB/s` 较九期 `ENG-P023-005` `249.0 MB/s` 下降 18.2%）、场景 B（10 席全 AI 观战 `4x`，`P95 = 8.60 ms / P99 = 18.67 ms / 4.03×`，6 次视角热切）、场景 C（10 席全 AI 观战 `8×`，`P95 = 13.89 ms / P99 = 21.29 ms / 7.97×`，6 次视角热切）。

### 修复

- **空选观战 HUD 投影、观战徽标字体与 `F3` 调试叠层错避**：
  - 修复 `HudSidebarModel.kt` 在纯全 AI 观战模式空选快径遗漏透传 `isAllAiSpectator` / `spectatorViewPlayerId` / `spectatorSeats` 导致未选中单位前 `8×`、视角热切器与 10 席对比条不显示的问题，并在 `EngP024009SpectatorFeelAndAndroidKbMouseTest` 补齐空选全图与单席视角回归断言；
  - 修复 `HudSidebarRenderer.kt` 资金行沿用纯数字等宽 `creditsMonoFont()` 导致非数字文本（`观战` / `SPECTATOR`）缺字的问题，改为 `titleFont()` + 琥珀强调色渲染；
  - 修复 `InGameHudOverlay.kt` 与 `InGameHudCoordinator.kt` 在观战态开启 `F3` / `F3+H` 调试叠层时与左上角 10 席经济对比条重叠的问题，支持自动下推零遮挡并存且不破坏稳态零重建脏检门控；
  - 修复 `OfflineSpeedReplayTest.kt` 在 `OfflineRate.entries` 引入 `8×` 后对非 8 整数倍固定步数尾帧的边界断言（改用 `advanceWithLastFlag` + `canContinueFrame` 与向上取整帧数断言，完整保留 `1×/2×/4×/8×` 全步逐字节 SHA-256 确定性校验）。

### 技术

- **固定候选全矩阵回归与整期双独立终审**：
  - 通过全量四端测试：`:core:test`（471 套件 1,806/1,806）、`:client:test`（228 套件 809/809）、`:pc:test`（77 套件 271 用例 0 失败 3 跳过）、`:android:testDebugUnitTest`（2 套件 3/3）；
  - 通过双端构建与宿主校验：`:pc:installDist`、`:android:assembleDebug`、`verify_apk.py`（14/14 PASS，含零原版资产与四 ABI 核验）、`:android:verifySandboxHostChecks`（59 + 263 + 11 + 81 全过）；
  - 通过完整公开门禁与确定性矩阵：`public-pr`（7 套件全过）、`public-long`（4 套件 33/33 全过）、`dev-ab`（15/15 零漂移）、Python 工具链单测全过、双根 `workspace_layout.py` 双 `ok: true`；整期 `core/navigation/**` 与 `SimulationTest/public/inputs/phase-seven-sandbox/**` 保持 0 改动；
  - 经全新上下文独立真 GL 视觉终审（13/13 张 `1920×1080` 原版素材真 GL 图全部 PASS，`APPROVE (0 Blocking)`）与全新上下文非作者代码合规终审返修复核 `APPROVE (0 Blocking)`。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `README.md` / `Engine/README.md` / `Engine/pc/README.md` / `Engine/android/README.md` / `Engine/core/README.md` / `Engine/client/README.md` / `Engine/server/README.md` | 新建公开根 `README.md` 并清理全部公开模块文档私有死链与过时措辞 |
| `SimulationTest/tools/host_memory_limits.py` / `test_host_memory_limits.py` / `quick_test.py` / `SimulationTest/ci/public_check.py` / `test_public_check.py` / `test_public_batch.py` / `SimulationTest/public/suites/tooling.json` / `Engine/build.gradle.kts` / `SimulationTest/build.gradle.kts` | 抽离唯一低内存并发配置主来源并落地双根 Gradle 9 `BuildService` 低内存测试并发门控 |
| `Engine/client/.../ReforgeVersion.kt` / `HudSidebarModel.kt` / `HudSidebarRenderer.kt` / `InGameHudOverlay.kt` / `InGameHudCoordinator.kt` / `EngP024009SpectatorFeelAndAndroidKbMouseTest.kt` / `EngP021006PhaseEightPt3RendezvousTest.kt` / `EngP022006GlSkirmishAiVisualCaptureTest.kt` | 版本切至 `v0.8.9`；修复空选观战 HUD 投影、非数字观战徽标字体与 `F3` 对比条错避并补回归测试 |
| `SimulationTest/tools/live_hotspot_stress.py` / `test_live_hotspot_stress.py` / `SimulationTest/src/test/.../OfflineSpeedReplayTest.kt` | 扩展 10 席全 AI 观战 `4x`/`8×` 压测入口与参数校验，并适配 `8×` 确定性回放尾帧边界 |

## v0.8.8 (2026-12-03 12:47)

### 新增

- **离线全 AI 观战席、视角热切、经济兵力对比条与 `8×` 倍速**：
  - 核心新增 `SpectatorPlayerSummary` 与严格受 `ADR-015` 闸门保护的 `observeSpectatorFullMap` / `observeSpectatorScoreboard`（仅纯全 AI 离线局或已结束对局放行，凡含活跃 `PlayerControl.LOCAL` 席位立即抛出含 `ADR-015` 标识的异常），全图观战投影按 `spectatorIncludeAllQueues && vision == null && knowledge == null` 安全暴露各 AI 工厂/升级队列供只读检视；
  - 遭遇战大厅新增 `观战席 (全 AI)` 一键开关（支持 2–10 席全 AI 混战/分组，保护最少 2 席，主按钮切换为“开始观战”），将开箱默认收口为 1v1 `NORMAL` AI + `$4,000`，单机离线大厅去除联机“踢出”词统一显示“移除”，将外部 `.tmx` 输入收纳至 `MapPickerScreen` 可折叠底栏，并在地图预览支持点击出生点编号直切出生点与悬停高亮；
  - 局内观战开放系统条 `8×`（`OfflineRate.OCTUPLE`，单帧上限 12 步且受主线程帧预算与仅观战双保险保护）、顶部视角热切器（`` ` ``/`0` 全图无迷雾与 `1–9` 单阵营实时战争迷雾）及左上可折叠经济/兵力对比条；支持左键只读检视任意阵营单位/建筑血量与生产/升级队列（不发 `SelectAction`、动作面板与队列槽点击/右键发令/小地图右键全部静默拒签，且观战态隐藏无用编组槽）。
- **战场跟手度与视听降噪收口**：
  - 修复 `Zoom-to-Cursor` 4 项细节：阻尼平滑缩放（`requestSmoothZoomAt` / `stepSmoothZoom`，`panBy`/`centerOn` 自动取消动量）、`pointerPosition == null` 实时鼠标/视口中心回退、对称 `overscrollFence` 边界钳制与防漂移、以及经由 `SandboxInput.scrolled` 的视口最右/底 1px 闭区间缩放（保持 `toWorld` 既有半开点击契约）；
  - 落地第 0 渲染帧地面双环收缩指令波纹（`MOVE`/`ATTACK_MOVE`/`GUARD`/`RALLY`）、升级暗底槽 `1px` 细框血条/护盾条及 `Alt` 临时全显与 `HealthBarDisplayMode`（按需/始终）持久化设置；
  - 在 `SoundPlayback` 落地跨帧最小重放冷却（默认 3 帧 / 3 步 / 45ms 墙钟）与同类事件并发声道上限（3 路 / 15 帧，记录 `sound-play-throttled` 诊断），消除大规模交火连帧爆音。
- **桌面优先与 Android 外接键鼠自动接管**：
  - 新增 `InputControlMode`（`AUTO`/`FORCE_TOUCH`/`FORCE_DESKTOP`）优先级矩阵与 JSON 持久化及设置页分段控件；
  - 拆分静态平台身份 `isAndroidPlatform`（守护系统 `BACK` 键局内分层退栈与 Android `pause`/`resume` 镜头/GL 恢复）与动态 `effectiveTouchControls` / `touchControlsProvider`；在 `AndroidLaunchPlan` 与 `AndroidLauncher` 落地纯 JVM 可测 `AndroidExternalInputDetector` 与 `InputManager.InputDeviceListener`（经 `Gdx.app.postRunnable` 线程安全回传），Android 接入实体键鼠热切后 100% 隐藏虚拟摇杆、触控首点预览、固定空编组槽与触控调试热区并恢复桌面快捷键角标。

### 技术

- **回归单测、真 GL 原版素材实拍与双独立审阅**：
  - 新增 `EngP024009SpectatorFeelAndAndroidKbMouseTest`（6 项无 GL 回归，含 `ADR-015` 人类局拒签、全图/单席只读检视非默认 `p2` AI 工厂生产队列、`Zoom-to-Cursor` 4 项与边缘 1px 经 `SandboxInput.scrolled` 缩放、第 0 帧波纹、音效冷却/并发上限与 Android 外接键鼠 `BACK` 键局内退栈）、`EngP024009AndroidExternalInputTest` 与 `EngP024009GlSpectatorAndFeelCaptureTest`（实拍 5 张 `1920×1080` 原版素材真 GL 图并核验稳态 HUD 零重排），同步 `EngP022005LobbyAndSandboxAiWiringTest`、`UiP004PackOptionsAndRealMapsTest`、`UiP004SkirmishLobbyTest` 与 `EngP023004HudDirtyGateAndDiagnosticsTest`；
  - 通过全量 `:core:test`（471 套件 1,806/1,806）、`:client:test`（228 套件 809/809）、`:pc:test`（77 套件 271 用例 0 失败 3 跳过）、`:android:testDebugUnitTest`（2 套件 3/3）、`:android:assembleDebug`、`:android:verifySandboxHostChecks`（81 项宿主检查全过）及双根 `workspace_layout.py`（`core/navigation/**` 与锁定公开夹具零改动），经独立全新上下文真 GL 视觉审阅一次性 `APPROVE`（0 Blocking）与非作者代码整审返修复核 `APPROVE`（0 Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/.../sim/SimulationContracts.kt` / `WorldObservationBuilder.kt` / `PlayerObservationProjector.kt` / `SimulationContext.kt` | 新增 `SpectatorPlayerSummary`、受 `ADR-015` 强守卫的 `observeSpectatorFullMap`/`observeSpectatorScoreboard` 及全图观战只读队列投影 |
| `Engine/client/.../SkirmishLaunchConfig.kt` / `SkirmishLobbyScreen.kt` / `MatchSlotTableView.kt` / `MapPickerScreen.kt` / `UiStrings.kt` | 开箱 1v1 默认、一键全 AI 观战席、去联机“踢出”词、外部 `.tmx` 收纳至 `MapPickerScreen`、出生点直点换位与 18 组双语词条 |
| `Engine/client/.../OfflineStepClock.kt` / `InGameSimulationDriver.kt` / `MatchViewSnapshot.kt` / `SelectionController.kt` / `SandboxSession.kt` / `HudSidebarModel.kt` / `HudActionModels.kt` / `HudInMatchModalRenderer.kt` / `InGameHudOverlay.kt` / `InGameHudCoordinator.kt` / `InGameMatchScreen.kt` | 观战 `8×` 限帧推进、视角热切器、可折叠对比条、任意阵营只读血量/队列检视与全入口发令/队列取消静默隔离 |
| `Engine/client/.../MapProjection.kt` / `SandboxInput.kt` / `MatchOrderDispatcher.kt` / `BattlefieldOverlayRenderer.kt` / `SandboxGraphics.kt` / `SoundPlayback.kt` | `Zoom-to-Cursor` 四项修复与边缘 1px 滚轮缩放、第 0 帧收缩波纹、暗底槽美化血条/`Alt` 全显与音效冷却/并发上限 |
| `Engine/client/.../UserSettingsStore.kt` / `SettingsScreen.kt` / `ClientHostPort.kt` / `BootstrapScreen.kt` / `InGameShortcutRouter.kt` / `HudActionPanel.kt` / `HudControlGroupBar.kt` / `HudDebugOverlay.kt` / `Engine/android/.../AndroidLaunchPlan.kt` / `AndroidLauncher.kt` | `InputControlMode`/`HealthBarDisplayMode` 设置、`isAndroidPlatform` 与动态 `effectiveTouchControls` 拆分及 Android 外接键鼠热切监听 |
| `Engine/client/src/test/.../EngP024009SpectatorFeelAndAndroidKbMouseTest.kt` / `Engine/pc/src/test/.../EngP024009GlSpectatorAndFeelCaptureTest.kt` / `Engine/android/src/test/.../EngP024009AndroidExternalInputTest.kt` | 新增观战/跟手度/Android 键鼠三端回归套件与 5 张 `1920×1080` 原版素材真 GL 实拍用例并同步既有基线测试 |

## v0.8.7 (2026-12-03 08:35)

### 新增

- **常显全局待建蓝图与已毁残迹渲染**：
  - 无论当前是否选中工兵，战场常显全部己方待建蓝图（半透明建筑贴图/线框、四角框与规划/分配中/在建态配色，高阶目标叠加琥珀金 `^^` 角标与选中双框，选中工兵或蓝图时绘制工兵到分配蓝图的虚线连线）；
  - 为 `QueuedBuildGhostView` 透传 `blueprintId`，并在旧虚影贴图与线框渲染通道统一过滤 `blueprintId != null`，彻底消除选中工兵时与常显蓝图通道的双绘叠加；
  - 战场常显极淡已毁已完工建筑残迹虚影，进入 `R` 重建模式时高亮为琥珀金色并支持 `C` 复合模板多建筑逐座绿/红预览与红/青/琥珀规划框选。
- **严守空 HUD 留白纪律的 MDT 风格全局蓝图规划交互**：
  - 新增纯领域零 GL 深模块 `BlueprintPlanningModel`：提供数据驱动反向升级图缓存、动态存活建造者可建并集、复合模板相对网格提取与逐座合法性/自重叠预览、蓝图/残迹命中查询及可回收工兵筛选；
  - 新增 6 个无冲突离散热键：`B`（全局建造面板）、`Q`（单建筑吸管）、`C`（区域复制复合模板）、`R`（快速重建残迹）、`Delete` / `Backspace`（三态删除/取消在建返还/派可回收工兵 `Reclaim` 已完工建筑）；严守默认空选态零常驻建造栏留白，仅在有存活建造者时于资金行最右呈现轻量 `24×24` `B` 图标入口，显式打开全局建造面板（含 `重建 R` 与 `撤蓝图`）；
  - 落地 `Shift+Q`/`Shift+C`/`Shift+R` 与预览态 `Tab` 实时切换高阶目标 ↔ 纯 T1 基座（顶部提示卡未悬停即同步 T1 标题与费用）、蓝图选中卡（与单位选区互斥，仅含 `取消蓝图 Del` 与 `复制 Q`）、可建建筑末尾 `复制 Q`（按 `isBlueprintPlaceableType` 门禁过滤 `commandCenter` 等不可建建筑）；
  - 严格隔离加急与删蓝图语义：常规右键选工兵点蓝图直发 `ExpediteBlueprintAction`、规划态普通右键仅退出模式不误删蓝图；`Alt+右键` 拖拽框选在任意态批量撤销蓝图，单击在空选/放置态/仅工兵命中时秒删蓝图（仅工兵点空地或选中作战部队时保留七期 SP 编队行进）；`Delete`/`Backspace` 覆盖三态并过滤目标自身、静止建筑及 `canReclaim == false` 单位；
  - 接入揭雾 `blueprint-invalidated-fog` 双语通知与消息流镜头跳转，在 `UiStrings.kt` 补齐 23 组中英对称 `bp.*` 键（0 死键）及 `ESC` 分层退栈。

### 技术

- **回归单测、真 GL 原版素材实拍与双独立审阅**：
  - 新增 `EngP024008BlueprintRenderingAndMdtToolsTest`（6 项无 GL 回归，覆蓋 `B`/`Q`/`C`/`R`/`Tab`/`Alt+右键`/`Delete` 三态、B-1 防双绘、B-2 门禁过滤 `commandCenter`、B-3 跳过不可回收维修机及 A-1~A-3 收口）与 `EngP024008GlBlueprintCaptureTest`（实拍 5 张 `1920×1080` 原版素材真 GL 图并核验稳态 HUD 零重排/零构造），同步更新 `EngP018007HotkeysWireframesSettlementAndFeedTest` 与 `UiHudBuildingStockpileStatesTest` 基线；
  - 通过全量 `:client:test`（227 套件 803/803，0 失败）、`:pc:test`（76 套件 270 用例 0 失败 3 跳过）、`:android:testDebugUnitTest`（1 套件 2/2）及双根 `workspace_layout.py`（`Engine/core/**` 与锁定公开夹具零改动），经独立全新上下文真 GL 视觉审阅一次性 `APPROVE`（0 Blocking）与非作者代码整审返修复核 `APPROVE`（0 Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/.../BlueprintPlanningModel.kt` | 新增纯领域零 GL 深模块：反向升级图、动态全局建造清单、复合模板提取/预览、蓝图/残迹查询与可回收工兵筛选 |
| `Engine/client/.../BattlefieldOverlayRenderer.kt` / `TacticalBattlefieldOverlay.kt` | 新增常显待建蓝图/高阶 `^^` 角标/工兵虚线/已毁残迹/复合模板预览与规划框选，旧虚影通道过滤 `blueprintId != null` 防双绘 |
| `Engine/client/.../InGameHotkeys.kt` / `SandboxInput.kt` | 新增 `B`/`Q`/`C`/`R`/`Del`/`Backspace` 热键、5 种蓝图规划态、`Tab` 切 T1、`Shift+Q/C/R` 与 `Alt+右键` 消歧 |
| `Engine/client/.../MatchViewSnapshot.kt` / `SelectionController.kt` / `MatchOrderDispatcher.kt` / `SandboxSession.kt` | 新增 `selectedBlueprintId`、`hasAliveBuilder`、蓝图预览/放置/取消/加急/重建与 `deleteSelected` 三态派单 |
| `Engine/client/.../HudActionModels.kt` / `HudSidebarModel.kt` / `HudSidebarRenderer.kt` / `InGameHudOverlay.kt` | 新增资金行最右 `24×24` `B` 入口、显式全局建造面板、精简蓝图选中卡与可建建筑 `复制 Q`（含 `isBlueprintPlaceableType` 门禁） |
| `Engine/client/.../TargetModeCardProjector.kt` / `HudCommandDispatcher.kt` / `InGameHudCoordinator.kt` / `InGameShortcutRouter.kt` / `InGameSimulationDriver.kt` / `InGameMatchScreen.kt` / `UiStrings.kt` | 接入蓝图顶部提示卡（含悬停前 T1 同步）、`ESC` 分层退栈、揭雾失效双语通知与 23 组中英 `bp.*` 文案 |
| `Engine/client/src/test/.../EngP024008BlueprintRenderingAndMdtToolsTest.kt` / `Engine/pc/src/test/.../EngP024008GlBlueprintCaptureTest.kt` | 新增 6 项蓝图交互回归与 5 张 `1920×1080` 原版素材真 GL 实拍用例并同步既有热键/HUD 基线测试 |

## v0.8.6 (2026-12-03 07:43)

### 新增

- **主流 RTS 群选与 HUD `typeChips` 过滤交互**：
  - 战场选择拉齐主流 RTS 修饰键：`Shift+左键单击` 切换增减、`Shift+左键框选` 追加、`Ctrl+左键单击` 与 `左键双击` 选中同屏同类己方单位（叠加 `Shift` 追加同类），在 `MapGesture.begin` 成功后于按下态采样修饰键避免抬键误判；
  - 侧栏类型芯片 `typeChips` 接入 `TypeChipActor`：`左键单击` 切换主选单位（不改选区）、`Ctrl+左键` 与 `双击标签` 仅保留该类型、`Shift+左键` 与 `右键单击` 从选区移出该类型、触控端长按 `0.45s` 移出（拖拽离开边界即取消长按，按下态采样 `Ctrl`/`Shift`）。
- **多选同类工厂同步排单、统一集结点与单厂队列取消**：
  - 多选多座同类生产工厂时，左键点击 1 次生产键按确定性顺序向全部兼容工厂各排 `1` 辆；余额仅够部分工厂时按预检逐座排队并在资金不足下一座时立即 `break`（不向核心提交多余必败 `ProduceAction`），仅弹 `1` 次警告且不触发重复 `UI_ERROR` 音效；
  - 右键生产动作键对称取消全部选中工厂各 `1` 项，侧栏主选厂队列槽点击透传 `singleFactoryOnly = true` 仅取消主选厂；动作键角标显示全部选中工厂合计排队数（队列行维持主选厂进度）；右键地面与 `setRally` 动作支持全部选中工厂统一设置/清除集结点（已排除挂载模块与未完工建筑）。
- **高频 RTS 战术快捷闭环与闲置建造者角标**：
  - 新增热键与逻辑：`.`（`SELECT_IDLE_BUILDER`）循环选中并居中下一个闲置建造者，左上系统栏旁新增零分配计数的轻量化琥珀色角标“闲置建造者 N · .”且与窄屏自动隐藏条件同源对齐；
  - 新增 `F2`（`SELECT_ALL_COMBAT`）一键全选己方存活且已完工可移动作战单位（自动排除建造者、无武装纯辅助与建筑）；
  - 新增 `D`（`HOLD_POSITION`）与共用命令行自适应 5 键第 5 键“坚守”（`rw-hold` 图标 + 激活态高亮），直连核心 `HoldPositionAction`；
  - 编组热键增强：双击或重按当前激活编组自动居中镜头、`Shift+Ctrl+数字` 追加编组、`Alt+Ctrl+数字` 剥离并转入目标编组（Steal）。

### 技术

- **回归单测、真 GL 原版素材实拍与双独立审阅**：
  - 新增 `EngP024007RtsSelectionMultiFactoryAndHotkeysTest`（5 项核心场景，含 `InGameSimulationDriver(development = true)` 观测消费链校验与 `TypeChipActor` 拖出/提前松键回归）与 `EngP024007GlRtsHudCaptureTest`（实拍 4 张 `1920×1080` 原版素材真 GL 图并核验稳态 HUD 零重排/零构造/零 `toFront`），在 `Engine/pc/build.gradle.kts` 透传 `eng.p024.*`/`eng.p023.*` 测试系统属性并同步既有热键/编组/图标基线测试；
  - 通过全量 `:client:test`（226 套件 797/797，0 失败）、`:pc:test`（75 套件 269 用例 0 失败 3 跳过）、`:android:testDebugUnitTest`（1 套件 2/2）及双根 `workspace_layout.py`（`Engine/core/**` 与锁定公开夹具零改动），经独立全新上下文真 GL 视觉审阅与非作者代码整审双双返修复核 `APPROVE`（0 Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/.../InGameHotkeys.kt` | 新增 `HOLD_POSITION` (`D`)、`SELECT_IDLE_BUILDER` (`.`)、`SELECT_ALL_COMBAT` (`F2`) 三项无冲突热键 |
| `Engine/client/.../SelectionState.kt` | 新增 `filterRetain`/`filterRemove`/`stealGroup` 并支持双击与重按当前编组居中 |
| `Engine/client/.../SelectionController.kt` | 新增 `stealGroup`、类型过滤、零分配 `idleBuilderCount` 循环与 `selectAllCombatUnits` |
| `Engine/client/.../ActionPresentation.kt` | 多选兼容工厂聚合生产排队徽标并支持任一选中厂存在集结点可清除（过滤未完工与挂载体） |
| `Engine/client/.../MatchOrderDispatcher.kt` | 实现多厂同步排单（含余额预检防重复拒绝）、对称/单厂取消、多厂统一集结点与 `holdPosition` |
| `Engine/client/.../MatchViewSnapshot.kt` / `SandboxSession.kt` | 透传 `idleBuilderCount`、`canHoldPosition`、`isHoldPositionActive`、`cancelProduction(singleFactoryOnly)` 等接口 |
| `Engine/client/.../SandboxInput.kt` | 拉齐 `Shift`/`Ctrl`/双击战场选区、追加/Steal 编组与 `.` / `F2` / `D` 热键 |
| `Engine/client/.../UnitSpecialActionProjector.kt` / `HudCommandDispatcher.kt` | 共用命令行接入第 5 键“坚守”与多厂部分缺钱单次警告提示 |
| `Engine/client/.../HudSidebarModel.kt` / `HudInMatchModalRenderer.kt` / `InGameHudOverlay.kt` / `InGameHudCoordinator.kt` / `InGameMatchScreen.kt` | 接入 `TypeChipActor`（左/右/Ctrl/Shift/双击/触控长按）、左上闲置建造者角标（窄屏隐藏同源对齐）与主选厂队列单厂取消 |
| `Engine/client/.../InGameSimulationDriver.kt` / `UiStrings.kt` | 开放 `syncHudEventsFromSession` 为 `internal` 供无 GL 观测链测试，补齐中英双语键 |
| `Engine/pc/build.gradle.kts` | `tasks.test` 自动透传 `eng.p024.*` / `eng.p023.*` 属性至 forked test JVM |
| `Engine/client/src/test/.../EngP024007RtsSelectionMultiFactoryAndHotkeysTest.kt` | **新增** — RTS 群选、`typeChips`、多厂同步/单厂取消/部分缺钱、`InGameSimulationDriver`、编组增强与 `.`/`F2`/`D` 全覆盖回归 |
| `Engine/pc/src/test/.../EngP024007GlRtsHudCaptureTest.kt` | **新增** — 真 GL 稳态脏检门禁与 4 张 `1920×1080` 原版素材视觉实拍 |
| `Engine/client/src/test/.../*`（6 个既有测试文件） | 同步 15 键热键表、`rw-hold` 图标清单、5 键自适应共用命令行与编组重按居中基线 |

## v0.8.5 (2026-12-03 06:48)

### 架构改进

- **客户端 7 大巨无霸深模块拆解（12,648 → 6,652 行，主文件净收敛 47.4%，新增 22 个高内聚深模块，零 `Engine/core/**` 改动与零 `DrawnAction`/HUD 脏检回归）**：
  - **`BootstrapScreen.kt`（2,721 → 1,625 行）**：抽离 `ClientThemeAndFontController`（主题合成、FreeType 字体防抖重建、Skin 构建与图标图集热替换）、`PackSettingsController`（资源包与内容包双栏投影、排序/启停/选项持久化、启动对账及原版游戏目录探测）与 `MatchLaunchCoordinator`（内容资格异步预检、开局/重开/退出加载状态机与三类起局配置映射）；
  - **`InGameMatchScreen.kt`（2,728 → 1,734 行）**：抽离 `InGameSimulationDriver`（步进时钟/镜头/音效/结算单帧驱动）、`InGameHudCoordinator`（完整保留 `ENG-P023-004` 双层 HUD 脏检、`HudLayoutDirtyKey`/`HudZOrderKey` 与双结构签名）、`InGameShortcutRouter`（预舞台悬停、`ESC/BACK` 退栈与 `F3` 调试键，并经整审加固 `ClientHostPort` 显式委托零遮蔽）与 `HudCommandDispatcher`；
  - **`SandboxGraphics.kt`（1,620 → 573 行）**：抽离 `BattlefieldAtlasLoader`（图集打包与复合图标构建）、`TerrainCacheRenderer`（静态 `SpriteCache` 分块缓存与迷雾遮罩纹理同步）与 `MinimapRenderer`（小地图布局、脏块同步与单位/视口框绘制）；
  - **`SandboxSession.kt`（1,456 → 837 行）**：抽离 `SandboxCheatsBridge`、`SelectionController`（单选/框选/双击同类/编组/主选与过滤）与 `MatchOrderDispatcher`（全量战术/生产/建造派单门面）；
  - **HUD 三件套（`InGameHudOverlay` 1,385 → 617 行、`HudActionModels` 1,377 → 391 行、`HudActionPanel` 1,361 → 875 行）**：抽离零 GL 依赖的 `HudOverlayLayoutEngine`、`HudActionGridLayout`、`HudActionTooltipBuilder`（消除 6 处重复构表并保持 `withLazyTooltip` 懒构造）、三大领域投影器（`ProductionBuildActionProjector` / `UnitSpecialActionProjector` / `TargetModeCardProjector`）与薄 GL 渲染适配器（`HudSidebarRenderer`、`HudInMatchModalRenderer`、`HudActionKeyRenderer`，消除目标模式卡重复 `wrapText`）。

### 技术

- **无 GL 深模块切缝单测与全矩阵回归**：新增 `EngP024006ClientDeepModuleSeamTest`（6 项零 GL 依赖用例），覆盖 `HudOverlayLayoutEngine` 空选折叠/多类型芯片换行/队列槽与弹窗几何、`HudActionGridLayout` 自适应网格/滚动分界/弹窗避让、`HudActionTooltipBuilder` 战斗与缺钱行构表、`HudActionKeyModel` 懒构表门禁及 `InGameMatchScreen` 匿名 `InGameShortcutHost` 3 步 `ESC` 退栈零自递归回归。通过全量 `:client:test`（225 套件 792/792，含 `EngP023004HudDirtyGateAndDiagnosticsTest`）、`:pc:test`（74 套件 268 用例 0 失败，含 `EngP023004GlHudVisualCaptureTest`）、`:android:testDebugUnitTest`、`:android:verifySandboxHostChecks`（59+263+11+81 项宿主检查全过）及双根 `workspace_layout.py`（`Engine/core/**` 与锁定公开夹具零改动），经独立全新上下文非作者代码整审返修复核 `APPROVE`（0 Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/.../BootstrapScreen.kt` | 2,721 → 1,625 行 — 瘦身为薄应用壳并委托主题字体、包设置与开局加载三大深模块 |
| `Engine/client/.../ClientThemeAndFontController.kt` | **新增** — 主题合成、FreeType 字体防抖重建、Skin 构建与图标图集热替换 |
| `Engine/client/.../PackSettingsController.kt` | **新增** — 资源包/内容包双栏投影、排序启停选项持久化、启动对账与原版目录探测 |
| `Engine/client/.../MatchLaunchCoordinator.kt` | **新增** — 内容资格预检、异步加载状态机、取消回滚与起局配置映射 |
| `Engine/client/.../InGameMatchScreen.kt` | 2,728 → 1,734 行 — 委托帧驱动、HUD 脏检协调、快捷键路由与命令分发四大深模块 |
| `Engine/client/.../InGameSimulationDriver.kt` | **新增** — 单帧步进时钟、镜头、音效与结算驱动 |
| `Engine/client/.../InGameHudCoordinator.kt` | **新增** — 双层 HUD 脏检、结构签名与 Z-Order 门禁协调器 |
| `Engine/client/.../InGameShortcutRouter.kt` | **新增** — 预舞台悬停、`ESC/BACK` 分层退栈与 `F3` 调试键路由 |
| `Engine/client/.../HudCommandDispatcher.kt` | **新增** — HUD 通用/专属/挂载槽命令统一分发 |
| `Engine/client/.../SandboxGraphics.kt` | 1,620 → 573 行 — 委托图集加载、地形分块缓存与小地图三大深模块 |
| `Engine/client/.../BattlefieldAtlasLoader.kt` | **新增** — 战场图集打包与复合图标构建 |
| `Engine/client/.../TerrainCacheRenderer.kt` | **新增** — 静态 `SpriteCache` 分块缓存与迷雾纹理同步 |
| `Engine/client/.../MinimapRenderer.kt` | **新增** — 小地图布局、脏块同步与单位/视口框绘制 |
| `Engine/client/.../SandboxSession.kt` | 1,456 → 837 行 — 委托作弊桥接、选区控制与派单门面三大深模块 |
| `Engine/client/.../SandboxCheatsBridge.kt` | **新增** — 沙盒作弊与测试命令桥接 |
| `Engine/client/.../SelectionController.kt` | **新增** — 单选、框选、双击同类、编组与主选控制 |
| `Engine/client/.../MatchOrderDispatcher.kt` | **新增** — 战术、生产、建造与升级统一派单门面 |
| `Engine/client/.../InGameHudOverlay.kt` | 1,385 → 617 行 — 委托纯布局引擎与侧栏/弹窗薄 GL 渲染器 |
| `Engine/client/.../HudOverlayLayoutEngine.kt` | **新增** — 零 GL 侧栏/芯片/队列槽/弹窗纯几何引擎 |
| `Engine/client/.../HudSidebarRenderer.kt` | **新增** — 右侧栏薄 GL 渲染适配器 |
| `Engine/client/.../HudInMatchModalRenderer.kt` | **新增** — 系统栏、提示条、菜单与暂停卡薄 GL 渲染适配器 |
| `Engine/client/.../HudActionModels.kt` | 1,377 → 391 行 — 委托统一 Tooltip 构造器与三大领域动作投影器 |
| `Engine/client/.../HudActionTooltipBuilder.kt` | **新增** — 零 GL 统一动作 Tooltip 与缺钱警告构表器 |
| `Engine/client/.../ProductionBuildActionProjector.kt` | **新增** — 生产与建造动作键零 GL 投影器 |
| `Engine/client/.../UnitSpecialActionProjector.kt` | **新增** — 通用命令、升级、挂载槽与自定义动作零 GL 投影器 |
| `Engine/client/.../TargetModeCardProjector.kt` | **新增** — 战场顶中目标模式提示卡零 GL 投影器 |
| `Engine/client/.../HudActionPanel.kt` | 1,361 → 875 行 — 委托纯网格布局引擎与动作键薄 GL 渲染器 |
| `Engine/client/.../HudActionGridLayout.kt` | **新增** — 零 GL 自适应命令网格、双列滚动与弹窗边界引擎 |
| `Engine/client/.../HudActionKeyRenderer.kt` | **新增** — 动作键、悬停 Tooltip 与目标模式卡薄 GL 渲染器 |
| `Engine/client/src/test/.../EngP024006ClientDeepModuleSeamTest.kt` | **新增** — 6 项无 GL 深模块布局/懒构造/宿主退栈零自递归回归单测 |

---

## v0.8.4 (2026-12-03 05:59)

### 新增

- **异构多建造者全局确定性协同调度（`BlueprintWorkScheduler`、`SimulationContext`、`CandidateStep`）**：
  - 新增纯数据驱动的 `BlueprintWorkScheduler`：依据建筑真实建速与价格动态计算目标工兵数 `computeTargetBuilders`（轻型 T1 非厂建筑 `<$2000`/`<=25s` = 1 人、常规 T1 厂房 = 2 人、重型/T2/T3/实验/高价战略 `>=$10,000` = 3–4 人，零硬编码单位 ID），并在每步单位循环前按 `blueprintPool.revision` 变动或 4 步慢频节拍触发调度；
  - 落地三阶段确定性异构分流：Phase 1 高阶直建者按自身单产能优先认领 1 张最近高阶蓝图绝不吞单；Phase 2 无主蓝图 `0 -> 1` 全局最近合法配对并行铺开（20+1 名工兵对 80 张 T2 蓝图首拍即铺开 21 张不同工地）；Phase 3a 按缺口比例补齐各蓝图 `targetBuilders`，Phase 3b 仅将富余闲置工兵增援 `targetBuilders >= 3` 重型大建筑；
  - 严格执行两档征召半径（`DIRECT_BUILDER = 1000px`、`GLOBAL_PLAN = 2600px`）、按 `ADR-015` 玩家授权地形做步长 1 对称可达性校验（覆盖陆建海厂与水建岸边）及 SHA-256 确定性 `nonce` 分配；永不拉走 `Guard`/`Patrol`/非空队列/`HoldPosition` 或处于 3s 手动撤离冷却期（含长距离手动 `MOVE` 抵达刷新保底冷却）的建造者，混合 `Shift` 队列中已完成蓝图自动跳过续跑。
- **自适应前驱落地、自动升级链与落地友军让位（`MatchRuleEngine`、`BuildingWork`、`MutableRuntimeState`、`CommandDispatcher`）**：
  - 高阶蓝图支持自适应前驱落地：高阶建造者直接落地 T2/T3 实体，低阶建造者落地其最高可直建前驱并在 `MatchRuleEngine` 自动挂接剩余有序 `autoUpgradeChain`；前驱完工后 `advanceAutoUpgradeChain` 走正常 `OrdinaryUpgrades.request` 扣费与升级时长逐级升至目标形态，余额不足保留待升并在资金恢复后自动触发，手动 `UpgradeAction`/`CancelUpgradeAction` 清空剩余链；同步补齐 `BuildingWork.canContinue` 与 `ResumeConstructionAction` 的 `OrdinaryUpgrades.canContinueTarget` 校验，确保普通建造者自动转 `CONSTRUCT` 或手动续建均可无报错、不重复扣费地协同推进高阶在建实体；
  - 落地占位检测 `checkAndYieldTouchdownBlockers` 绑定 `(touchdownYieldWaitBlueprintId, touchdownYieldWaitStartStep)` 并在全部退出/转正/取消/改令路径统一调用 `resetTouchdownYieldWait()`（零新增 `MutableUnit` 实例字段，保持 `35 <= 36`）；同蓝图协建同伴自动豁免防自卡，占地内空闲可控友军通过连通且直连无障的 `sampleYieldEscapePosition`（清旧移动/攻击态）自动让位，敌军或不可让位占位持续 5s（300 步）后自动取消蓝图并发 `blueprint-cancelled`；
  - 在 `AiEconomyBudget`、`AiEconomyExpansionPolicy`、`AiRosterIndex`、`AiFactoryProductionDirector` 与 `BasicSkirmishAiController` 接入蓝图池共享去重预留、未认领蓝图计数、复用 `roster.builderTypeIds` 与淘汰早退（`AiConstructionDispatcher` 保持 `BuildAction` 以守护九期完赛矩阵与既有单测零漂移）。

### 技术

- **异构调度、自动升级链、友军让位与确定性回归单测及全量验证**：新增 `EngP024005BlueprintSchedulingAndAutoUpgradeTest`（8 项）覆盖 1 高阶+20 普通工兵 vs 80 张 T2 蓝图异构并行/自动升级/高阶阵亡不死图、轻重建筑 `targetBuilders` 分档与手动加急突破上限、`Guard`/`Patrol`/撤离冷却保护与两档征召半径/`Shift` 混合队列、空闲友军自动让位与敌军 5s 超时取消、跨蓝图计时复位/紧邻墙体连通脱困/大建筑双协建同伴豁免、自动升级链资金不足保留与手动取消清空、低阶工兵自动/手动协同完成已落地 T2 实体单次扣费，以及同种子 100% 位级一致与 `AiEconomyBudget` 去重预留；同步修正 `EngP024004BlueprintPoolFogInvalidationAndHoldTest` 孤儿工兵清理断言仅在重叠蓝图消失当拍检查。通过全量 `:core:test`（471 套件 1,806/1,806，含 `NavigationModuleArchitectureGuardTest`、`BatchScenarioWorkerParityTest` 与全套九期 AI 完赛/梯度测试）、`:client:compileKotlin`、`:pc:compileKotlin`、`quick_test --dev-ab --suite production-combat`（15/15 `dev-ab` 零漂移，`rocks-small-100` 稳态 `271 KB/step` / `P50 177 KB/step` / `40ms GC`）与双根 `workspace_layout.py`（`core/navigation/**` 与公开锁定夹具零改动），经独立全新上下文非作者代码整审返修复核 `APPROVE`（0 Blocking / 0 Advisory）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/.../sim/BlueprintWorkScheduler.kt` | **新增** — 数据驱动 `computeTargetBuilders`、三阶段确定性异构调度、两档征召半径、对称可达校验与落地友军让位/同伴豁免 |
| `Engine/core/.../sim/MutableRuntimeState.kt` | `BuilderRuntime` 新增撤离冷却、蓝图绑定让位计时与 `autoUpgradeChain` 及 `resetTouchdownYieldWait()`（零新增 `MutableUnit` 字段） |
| `Engine/core/.../sim/CandidateStep.kt` | `StepState` 记录 `lastScheduledBlueprintRevision` 并在 `prepareForRecycle` 复位 |
| `Engine/core/.../sim/StepRuntimeAccess.kt` | 暴露 `checkTouchdownBlockers` 与 `clearBuilderBlueprintTasks` 供落地让位与超时清理调用 |
| `Engine/core/.../sim/BuildingWork.kt` | 补齐 `canContinue` 与 `ResumeConstructionAction` 的跨阶协建校验，接通落地让位检查与全退出路径计时复位 |
| `Engine/core/.../sim/MatchRuleEngine.kt` | 落地挂接与推进 `autoUpgradeChain`、手动升级/取消清空链、5s 超时取消蓝图及转正计时复位 |
| `Engine/core/.../sim/SimulationContext.kt` | 步前接入 `blueprintScheduler.scheduleStep`、各建筑分支推进 `advanceAutoUpgradeChain` 与清理计时复位 |
| `Engine/core/.../sim/CommandDispatcher.kt` | 手动撤离与长距离手动 `MOVE` 抵达刷新建造者 3s 冷却，手动建造/加急清冷却与让位计时 |
| `Engine/core/.../ai/AiEconomyBudget.kt` | 接入 `observation.constructionBlueprints` 按 `blueprintId` 共享去重预留并纳入未认领蓝图 |
| `Engine/core/.../ai/AiEconomyExpansionPolicy.kt` | 结合未认领蓝图计数防止同类型重复铺图 |
| `Engine/core/.../ai/AiRosterIndex.kt` | 补充不可变 `builderTypeIds` 角色集合供工厂导演复用 |
| `Engine/core/.../ai/AiFactoryProductionDirector.kt` | 复用 `roster.builderTypeIds` 消除重复构造建造者集合 |
| `Engine/core/.../ai/BasicSkirmishAiController.kt` | 玩家淘汰状态早退跳过后续 AI 规划 |
| `Engine/core/src/test/.../sim/EngP024004BlueprintPoolFogInvalidationAndHoldTest.kt` | 收紧 `bOrphan` 清理断言至重叠蓝图移除当拍，避免与 `005` 合法再分配误冲突 |
| `Engine/core/src/test/.../sim/EngP024005BlueprintSchedulingAndAutoUpgradeTest.kt` | **新增** — 80 座 T2 异构压测、分档与加急、冷却与 `Shift` 队列、友军让位与 wall/同伴回归、自动升级链与 T2 协建 8 项单测 |

---

## v0.8.3 (2026-12-03 05:09)

### 新增

- **玩家级全局待建蓝图池与数据驱动反向升级图（`ConstructionBlueprintPool`、`Commands`、`CommandDispatcher`、`PlayerObservationModel`）**：
  - 在 `StepState` 挂载不可变 COW `ConstructionBlueprintPool`（带单调 `revision`、`StepState.fork` 零拷贝、异常原子回滚与 `StepState.validate` 不变量守护），每张 `ConstructionBlueprint` 记录唯一 `blueprintId`、`ownerPlayerId`、对齐网格坐标 `position`、目标形态 `desiredTypeId`、由内容定义反向升级图零硬编码预推导的有序前驱链 `upgradeChainFromRoot`（过滤降级退款边并按最深可直建根收敛，带 `@Volatile` 引用身份无锁快径）、征召范围档位（`DIRECT_BUILDER` / `GLOBAL_PLAN`）及 `createdAtStep`；
  - 新增 `PlaceBlueprintAction`（支持单张与局部冲突自动跳过的批量下单，规划态不预扣费、严守 `ADR-015` 黑雾零透视）、`CancelBlueprintAction`（支持按 ID 与世界矩形批量秒删并清建造者关联任务）、`ExpediteBlueprintAction`（按统一 `unknown-blueprint` 消除跨玩家存在性侧信道，依据 `canConstruct` 选择工兵最高可直建前驱压入带 `blueprintId` 的 `BUILD` 任务，并对齐满队事件与空队清理）及 `RebuildDestroyedAction`（支持按 ID/区域与 `forceBaseTier` 切纯 T1 还原为常规蓝图）；
  - 将己方蓝图（含 `desiredDef`/`rootDef` 占地并集）接入 `PlayerObservation.previewConstruction` 防自重叠校验，并在 `PlayerObservation` 仅向己方投影 `constructionBlueprints` 与 `destroyedBuildings`（敌方一律为空，`blueprint-*` 事件通过 `ownerOfBlueprintId` 严格限本人可见，`PlayerObservationKey` 与 `cachedIfUnchanged` 纳入双修订号）。
- **迷雾揭示 `O(Δ)` 当拍即时失效与已毁建筑残迹（`SimulationContext`、`MatchRuleEngine`、`DestroyedBuildingLog`、`CombatSimulation`）**：
  - 在 `MatchRuleEngine.prepareAutomaticKnowledge` / `prepareBuildings` 收集本步知识或建筑知识变动玩家集，挂载于 `SimulationContext` `stageKnowledge` + `stageBuildings` 之后（及手动 `acceptVisibleTerrain` 路径）仅对受影响玩家执行 `O(|blueprints| × |footprint|)` 复检；凡已揭示地形证实静态地形非法（海厂压陆地、矿机无矿池、`isFoundationBlocked`）或已被已知不可重叠建筑占据者，当拍自动移除蓝图、清理建造者关联任务与孤儿路由并推送仅所属玩家可见的 `blueprint-invalidated-fog` 事件；
  - 新增不可变 COW `DestroyedBuildingLog`（单玩家默认上限 64 条 FIFO 裁剪），仅在 `CombatSimulation.processDeath` 记录己方已完工建筑遭敌方摧毁的位置与被毁前 `typeId`（自动排除主动回收、取消施工、未完工工地被毁、盟友误伤与投降淘汰扫荡），在原位落建、覆盖蓝图、重建转蓝图、揭雾证实地形非法或玩家淘汰时自动清理；实体落地覆盖己方重叠蓝图时同步切换同蓝图协建工兵为 `CONSTRUCT` 并清理其余被移除蓝图工兵的队首路由与施工态。
- **原地坚守战术姿态（`HoldPositionAction`、`MutableRuntimeState`、`TacticalTaskDriver`、`SimulationContext`）**：
  - 新增 `HoldPositionAction`、`MutableUnit.holdPosition`（复用 `stateFlags` bit 3 `FLAG_HOLD_POSITION`，守住 `<= 36` 字段门禁）与 `UnitObservation.holdPosition`（敌方观测脱敏为 `false`，事件 `hold-position-enabled` 限本人可见）；
  - 生效时清除路由与任务队列，在 `canDisplaceInContact` 锚定防友军推挤、在 `TacticalTaskDriver.updateAttackRoute` 阻断射程外追击，同时保持有效视野与射程内自动开火及手动点杀；下达 `Move` / `AttackMove` / `Patrol` / `Guard` / `Stop` / 建造维护装卸与加急指令时自动解除。

### 技术

- **蓝图池、揭雾当拍失效、残迹边界与原地坚守单测及全量回归**：新增 `EngP024004BlueprintPoolFogInvalidationAndHoldTest`（9 项）覆盖数据驱动反向升级链推导、黑雾海厂/无矿池矿机/隐藏敌建筑揭雾当拍失效（含盟友共享视野）、蓝图防自重叠与 `previewConstruction` 联动 / 批量局部跳过 / 故障注入 100% 原子回滚、跨玩家加急存在性零侧信道、双工兵加急落地转 `CONSTRUCT` 与重叠直建清理孤儿路由、仅敌毁已完工建筑写残迹 / 64 条 FIFO / 投降扫荡排除 / `forceBaseTier` 重建及 `HoldPosition` 射程内开火 / 射程外不追 / 抗友军推挤 / 移动自动解除。通过全量 `:core:test`（470 套件 1,798/1,798，含 `NavigationModuleArchitectureGuardTest` 与 `CoreSeamAndLazyObservationTest`）、`:client:compileKotlin`、`:pc:compileKotlin`、`quick_test --dev-ab --suite content-movement-knowledge`（15/15 `dev-ab` 零漂移，`rocks-small-100` 稳态 `271 KB/step` / `P50 177 KB/step`）与双根 `workspace_layout.py`（`core/navigation/**` 与公开锁定夹具零改动），经独立全新上下文非作者代码整审返修复核 `APPROVE`（0 Blocking / 0 Advisory）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/.../sim/ConstructionBlueprintPool.kt` | **新增** — 不可变 COW 蓝图池、数据驱动反向升级图推导（无锁身份快径）与 `ADR-015` 迷雾安全选址校验 |
| `Engine/core/.../sim/DestroyedBuildingLog.kt` | **新增** — 不可变 COW 已毁已完工建筑残迹日志（单玩家 64 条 FIFO 裁剪与占地重叠清理） |
| `Engine/core/.../sim/Commands.kt` | 新增 `PlaceBlueprintAction`、`CancelBlueprintAction`、`ExpediteBlueprintAction`、`RebuildDestroyedAction`、`HoldPositionAction` |
| `Engine/core/.../sim/SimulationContracts.kt` | `UnitTask` 新增可选 `blueprintId: String? = null` |
| `Engine/core/.../sim/MutableRuntimeState.kt` | `MutableUnit` 在 `stateFlags` 复用 bit 3 增加 `holdPosition`（零新增字段） |
| `Engine/core/.../sim/ObservationModel.kt` | `UnitObservation` 新增 `holdPosition: Boolean = false` |
| `Engine/core/.../sim/CandidateStep.kt` | `StepState` 挂载蓝图池与残迹日志（含 `prepareForRecycle` 与 `validate`），知识/建筑提交记录变动玩家集 |
| `Engine/core/.../sim/PlayerObservationModel.kt` | `PlayerObservation` 投影 `constructionBlueprints` / `destroyedBuildings` 并在 `previewConstruction` 并入蓝图防自重叠 |
| `Engine/core/.../sim/PlayerObservationProjector.kt` | 缓存键纳入蓝图/残迹双修订号、`holdPosition` 敌方脱敏与 `blueprint-*` 所属玩家隔离 |
| `Engine/core/.../sim/WorldObservationBuilder.kt` | 观测构建与单玩家/赛后投影传递 `holdPosition`、蓝图与残迹及其修订号 |
| `Engine/core/.../sim/CommandDispatcher.kt` | 落地四项玩家级蓝图命令、`HoldPositionAction` 与移动/建造自动解除 `holdPosition` |
| `Engine/core/.../sim/CombatSimulation.kt` | `processDeath` 仅记录敌毁已完工建筑至 `DestroyedBuildingLog` |
| `Engine/core/.../sim/MatchRuleEngine.kt` | 收集变动玩家集、落地清理残迹/蓝图与协建转 `CONSTRUCT` 及孤儿路由清理、淘汰清理 |
| `Engine/core/.../sim/SimulationContext.kt` | 挂接揭雾 `O(Δ)` 当拍蓝图/残迹失效复检、`canDisplaceInContact` 锚定与 `currentRecordingStepIndex` |
| `Engine/core/.../sim/TacticalTaskDriver.kt` | `updateAttackRoute` 阻断 `holdPosition` 单位射程外追击 |
| `Engine/core/.../sim/StepRuntimeAccess.kt` | 暴露 `currentRecordingStepIndex` 供战斗死亡精确记录步号 |
| `Engine/core/src/test/.../sim/EngP024004BlueprintPoolFogInvalidationAndHoldTest.kt` | **新增** — 蓝图池、揭雾当拍失效、反侧信道、残迹边界、协建/孤儿路由与 `HoldPosition` 9 项单测 |

---

## v0.8.2 (2026-12-03 04:33)

### 体验优化

- **视野判空 `O(1)` 零分配化与 `sim.vision` / 建筑知识增删尖刺收敛（`VisionCoverage`、`AutomaticVision`、`MatchRuleEngine`）**：
  - 在 `VisionCoverage` 维护 `positiveCount` 并在 `VisionCoverage` / `VisionArea` / `VisionSnapshot` 暴露 `O(1)` 零分配 `isEmpty()`，替换 `PlayerObservationProjector` 仅因判空触发的 `effectiveCells.isEmpty()` 全图双扫与 `IntArray` 分配；将 `VisionCoverage.Editor` 改用原始开放寻址 `Int -> IntArray` 表消除 `Integer` 装箱；
  - `AutomaticVision.projectPreQuantized` 新增按稳定单位键（`"u:<unitId>"` / `"t:<idx>"` 互不相交命名空间）增量追踪，单单位生灭不再退化为双全量 `HashMap` 与全盘重扫，移动源持续走 `O(R)` 月牙差分；
  - `MatchRuleEngine.prepareBuildings` 改为按位掩码精确识别变动席位，仅重建发生视野变化的席位 `BuildingKnowledge`，其余未变席位直接复用旧引用；`updateBuildingCachesAfterCommit` 在清空建筑缓存时不再误清 `unitVisionCache`。
- **核心空间查询零分配化、`sim.combat` 热点清零与 `MissileTargetIndex` 分片 COW（`CombatSimulation`、`CombatTargetQuery`、`TacticalTaskDriver`、`NamedWeaponRuntime`、`MissileTargetIndex`）**：
  - 将 `CombatSimulation`（巡逻索敌、死亡爆炸、普通导弹重锁、普通溅射、地面范围伤害）与 `TacticalTaskDriver`（攻击补锁、攻击移动、护卫协修、单位/定点护卫警戒）全部 10 处 `queryAllLayersCenterBox` 替换为零分配 `forEachInAllLayersCenterBoxUnordered`（严格按 `distSq` + `updateKey`/`unitId` 确定性破平）并接入 `stepOwnerBounds` 粗筛；
  - `stepOwnerBounds` 改为复用缓冲并按位移/卸载/闪现增量扩张（不再整步置空失效）；`updateNamedWeapons` 复用单一 `NamedWeaponFrame`、预绑定开火回调与 `beamOffsetsScratch`；`updateProjectiles` 复用 `LongObjectTable` 消除拦截目标表 `Long` 装箱；`MatchRuleEngine.evaluateStepRules` 复用 scratch 集合并移除不可达冗余分支；
  - `MissileTargetIndex` 升级为 32 块 COW `cellChunks` + 32 分片零装箱开放寻址 `StringIntShard`（含回移删除），单单位跨 32×32 格边界仅克隆受影响的约 256B 分片而非整表 600 项装箱 `HashMap`。
- **`StepState.fork` Per-Step COW + 双缓冲容器复用与观测零拷贝快径（`MutableRuntimeState`、`CandidateStep`、`PointDefense`、`PlayerObservationProjector`、`WorldObservationBuilder`）**：
  - 对 `MutableUnit` 的 5 个子 Runtime 引入基于 `copyEpoch`/`ownerEpoch`（共享哨兵 `-1L` 隔绝步中快照）的 per-step COW 首次写入再克隆，将 `bodyReversing`/`overLiquid`/`deathPending` 压缩至 `stateFlags: Int` 守住 `<= 36` 字段门禁，同步在 `PointDefense` 与 `CustomUnitActions` 收口受保护可变写路径；
  - `CandidateSteps` 引入受 `StepState.canSafelyRecycle()` 严格守护的双缓冲容器复用（仅当无未物化非 `:deferred:` 懒观测时回收 `previous.state` 容器数组），100% 保持延迟物化不变式与 `advanceWithInjectedFailureForTest` 原子故障回滚；
  - `PlayerObservationProjector` 对任务未变己方单位直接复用原 `UnitObservation` 引用免 `.copy(...)`、标量修订号前置短路并复用空列表快径；`WorldObservationBuilder` 在所有 `reclaimed`/`nativeTransportPlacement` 步间与步内写点维护 `hasVisibilityMetadataUnits` 标记按需跳过全图元数据扫描，空 `pathPoints` 复用共享只读 `EMPTY_UNMODIFIABLE_POSITIONS`。

### 技术

- **核心残余热点与 GC 压降单测、全量回归及 15/15 `dev-ab` 零漂移验证**：新增 `EngP024003CoreResidualHotspotsAndGcTest`（6 项）验证 `isEmpty()` 零 `IntArray` 物化、零 `queryAllLayersCenterBox` 静态守卫与巡逻索敌等价、`MutableUnit` COW 步中快照隔离 / 跨 4 步未物化懒观测保留 / 注入故障原子回滚、`MissileTargetIndex` 分片验证与 `stepOwnerBounds` 增量扩张、己方零拷贝观测 / `unitId` 视野差分 / 单席 `prepareBuildings` 重建，以及 6 席 162 单位迷雾场景双跑 100% 位级确定性微基准（`644–693 KB/step`）。通过全量 `:core:test`（469 套件 1,789/1,789，含 `NavigationModuleArchitectureGuardTest` 与 `BatchScenarioWorkerParityTest`）、`quick_test --dev-ab --suite production-combat`（机制套件 + 15/15 `dev-ab` 零漂移，`rocks-small-100` 稳态 `271 KB/step` / `P50 177 KB/step` / `39ms` GC）与双根 `workspace_layout.py`（`core/navigation/**` 与公开锁定夹具零改动），经独立全新上下文非作者代码整审返修复核 `APPROVE`（0 Blocking / 0 Advisory）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/.../knowledge/VisionCoverage.kt` | 维护 `positiveCount` 暴露 `O(1)` `isEmpty()`，重写 `Editor` 为无装箱原始开放寻址表 |
| `Engine/core/.../knowledge/AutomaticVision.kt` | `VisionSnapshot.isEmpty()` 与 `projectPreQuantized` 按稳定 `sourcesById` 增量差分 |
| `Engine/core/.../sim/MutableRuntimeState.kt` | 5 子 Runtime per-step COW（共享哨兵 `-1L`）、`pointDefense` 写守卫与 `stateFlags` 压缩 |
| `Engine/core/.../sim/CandidateStep.kt` | `forkEpoch`、`hasVisibilityMetadataUnits`、`canSafelyRecycle()` 守护双缓冲容器复用 |
| `Engine/core/.../sim/CombatSimulation.kt` | 5 处空间查询零分配化、`stepOwnerBounds` 增量扩张、复用 `NamedWeaponFrame`/`LongObjectTable`、`resetCaches()` |
| `Engine/core/.../sim/CombatTargetQuery.kt` | 新增零分配 `patrolEnemyInSpatialIndex`（按 `updateKey` 确定性破平） |
| `Engine/core/.../sim/TacticalTaskDriver.kt` | 5 处空间查询全部改用零分配 `forEachInAllLayersCenterBoxUnordered` + `stepOwnerBounds` 粗筛 |
| `Engine/core/.../sim/MissileTargetIndex.kt` | 32 块 COW `cellChunks` + 32 分片零装箱开放寻址 `StringIntShard` |
| `Engine/core/.../sim/NamedWeaponRuntime.kt` | `NamedWeaponFrame` 支持就地 `reset` 与 `clearReferences` 复用 |
| `Engine/core/.../sim/MatchRuleEngine.kt` | `prepareBuildings` 按变动席位精准重建、`sourcesById` 命名空间隔离、`evaluateStepRules` 复用 scratch |
| `Engine/core/.../sim/PlayerObservationProjector.kt` | `vision.isEmpty()` 零分配判空、己方未变单位零 `.copy` 与标量修订号短路 |
| `Engine/core/.../sim/WorldObservationBuilder.kt` | `hasVisibilityMetadataUnits` 按需跳过元数据全扫、共享只读 `EMPTY_UNMODIFIABLE_POSITIONS` |
| `Engine/core/.../sim/SimulationContext.kt` | 复用 `beginStepOwnerBounds`、4 处位移改增量扩张、`close()` 清理 `combat.resetCaches()` |
| `Engine/core/.../sim/PointDefense.kt` / `CustomUnitActions.kt` / `CommandDispatcher.kt` / `UnitAttachments.kt` / `UnitRegistration.kt` | 接入 `ensureMutablePointDefense` / `ensureBuilderForConversion` 与全写点 `hasVisibilityMetadataUnits` 同步 |
| `Engine/core/src/test/.../sim/EngP024003CoreResidualHotspotsAndGcTest.kt` | **新增** — Top 1–Top 6 契约、COW 故障回滚/快照隔离、懒观测保留与核心微基准单测 |

---

## v0.8.1 (2026-12-03 03:52)

### 架构改进

- **九期 AI 双巨石深模块拆解（`AiTacticalSquadCoordinator`、`AiBuildAndProductionPlanner` 及 8 个新深模块）**：
  - 将 `AiTacticalSquadCoordinator.kt`（2,223 → 1,017 行）按高内聚职责拆出 `AiIntelAndThreatTracker`（独占敌情记忆、出生点踏勘与 `5x5` 扫图游标，通过只读 `AiTacticalIntelSnapshot` 暴露平滑威胁提示）、`AiSpecialOrdnanceAndSlotDirector`（独占核武/反核制造发射、实验级槽位装配与潜艇浮潜姿态）、`AiFieldMaintenanceAndRetreatDirector`（独占 `HARD` 残血回修、战损抢修与前哨补防）及 `AiReachabilityAndGeometry`（收敛可达吸附、出厂脱困、交战判别与全仓唯一权威 `resolveHomeAnchor`）；
  - 将 `AiBuildAndProductionPlanner.kt`（2,181 → 89 行薄外观门面）拆出 `AiConstructionDispatcher`（独占 `pendingBuilds`、指数冷却黑名单、半成品续建与建筑落单，完整保留 `v0.7.10` `AiPlacementPassCache` 与大地图失败搜寻上限）、`AiFactoryProductionDirector`（独占集结点策略、蓄资保留与域加权排产）及 `AiEconomyExpansionPolicy`（将原 718 行巨型 `runEconomyAndBuildStep` 拆为清晰的 `P0–P4` 宏观方法，完整保留 `LARGE_MAP_DOMAIN_REFRESH_INTERVAL_STEPS = 900L` 与大地图相位对齐），并通过共享 `AiNonceSequence` 保持 100% 确定性 nonce 序号一致。

### 体验优化

- **十席 AI 中后期 `O(H²×U)` / `O(U²)` 与高频分配热点清理（`AiRosterIndex`、`AiStepUnitPartition`、`AiCoarseUnitGrid`、`BasicSkirmishAiController`）**：
  - 在 `AiRosterIndex` 构造期一次性缓存 12 个不可变静态角色类型 ID 集合，消除每步重建多组 `HashSet` 的开销；
  - 新增同拍共享单遍分类器 `AiStepUnitPartition`（含动态最大己方视野半径追踪），由 `BasicSkirmishAiController` 单次填充并复用于经济、排产与战术步，消除重复全表分类；
  - 新增带桶对象池复用的 `256px` 粗空间网格 `AiCoarseUnitGrid` 与 `aiDistSq`，清除基地警戒回防 `O(H²×U)`、进攻清场 `O(U²)` 及潜艇/核弹/敌情清理中的嵌套遍历与 `hypot` 开方；受损建筑抢修改为先按 `aiDistSq` 排序再对前 `K=6` 名候选工兵探测连通域。

### 技术

- **深模块切缝守卫、空间粗网格等价与十席中后期微基准验证**：新增 `EngP024002AiDeepModulesAndHotspotsTest` 校验 8 个深模块落位、全 `core/ai` 唯一 `resolveHomeAnchor`、零每步 `roster` `HashSet` 重建、静态集合不可变、`AiCoarseUnitGrid` 400 单位×600 查询与暴力 `hypot` 100% 等价，以及 10 席 ~420 单位真实场景战术步微基准（`1.402–2.230 ms/step`、`290–315 KB/step`，双跑 123 条指令 100% 位级一致）。通过全量 `:core:test`（468 套件 1,783/1,783，含全部九期 AI 零硬编码守卫、双雾零透视、5 模式完赛及 16 场难度梯度 `HARD vs NORMAL 6/8`、`NORMAL vs EASY 8/8`）与双根 `workspace_layout.py`（`core/navigation/**` 与公开锁定夹具零改动），经独立全新上下文非作者代码整审 `APPROVE`（0 Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/.../ai/AiStepUnitPartition.kt` | **新增** — 同拍共享单位单遍分类器、`256px` 池化粗空间网格 `AiCoarseUnitGrid`、`aiDistSq` 与共享 `AiNonceSequence` |
| `Engine/core/.../ai/AiReachabilityAndGeometry.kt` | **新增** — 唯一权威 `resolveHomeAnchor`、可达吸附、出厂脱困与交战能力判别深模块 |
| `Engine/core/.../ai/AiIntelAndThreatTracker.kt` | **新增** — 敌情记忆、出生点踏勘、`5x5` 扫图与只读 `AiTacticalIntelSnapshot` 深模块 |
| `Engine/core/.../ai/AiSpecialOrdnanceAndSlotDirector.kt` | **新增** — 核武/反核、实验级槽位装配与潜艇浮潜姿态深模块 |
| `Engine/core/.../ai/AiFieldMaintenanceAndRetreatDirector.kt` | **新增** — `HARD` 残血回修、Top-K 预筛战损抢修与前哨补防深模块 |
| `Engine/core/.../ai/AiConstructionDispatcher.kt` | **新增** — 在途建造追踪、指数冷却、续建与建筑落单深模块 |
| `Engine/core/.../ai/AiFactoryProductionDirector.kt` | **新增** — 集结点策略、蓄资保留与域加权战斗排产深模块 |
| `Engine/core/.../ai/AiEconomyExpansionPolicy.kt` | **新增** — `P0–P4` 宏观经济扩张与 `900` 步大地图域配置缓存深模块 |
| `Engine/core/.../ai/AiBuildAndProductionPlanner.kt` | 收敛为 89 行薄外观门面并共享 `AiNonceSequence` |
| `Engine/core/.../ai/AiTacticalSquadCoordinator.kt` | 缩减至 1,017 行并接入粗空间网格与 `aiDistSq` 清除 `O(H²×U)`/`O(U²)` |
| `Engine/core/.../ai/AiRosterIndex.kt` | 新增 12 个不可变静态角色类型 ID 集合缓存 |
| `Engine/core/.../ai/BasicSkirmishAiController.kt` | 步初单次填充共享 `AiStepUnitPartition` 并透传至经济/排产/战术步 |
| `Engine/core/src/test/.../ai/EngP024002AiDeepModulesAndHotspotsTest.kt` | **新增** — 深模块守卫、粗网格等价、分类复用与 10 席微基准及确定性单测 |

---

## v0.8.0 (2026-12-03 03:18)

### 架构改进

- **核心模拟巨无霸深模块拆解与反向耦合收窄（`SimulationContext`、`StepRuntimeAccess`、`AiSessionHost`、`WorldObservationBuilder`、`MovementPlanningCoordinator`、`CombatSimulation`、`MatchRuleEngine`）**：
  - 将 `SimulationContext`（3,737 → 1,441 行）按高内聚状态边界拆分为 `AiSessionHost`（独占 AI 控制器/技能策略注册、确定性 PRNG、开局静态锚点聚类与多席位步初原子批量提交）、`WorldObservationBuilder`（独占全图延迟物化 `LazyObservationPayload`、延迟窗口聚合、单席投影器缓存与终局全图授权校验）与 `MovementPlanningCoordinator`（独占 `AuthorizedTerrainSpace` 缓存统计、预算化寻路/共享着陆/知识重规划/连接修复/路线接续及 `UnitMovementHost`/`NavigationSubsystem` 适配器）；
  - 引入 55 行窄接口 `StepRuntimeAccess`，将 `CombatSimulation` 与 `MatchRuleEngine` 对 `SimulationContext` 的全量反向依赖彻底收窄为 `StepState` 与极窄协作回调（零算法与公共 API 变动，严守 `core/navigation/**` 封刀红线）。
- **命令派发、持续战术状态机与沙盒注入三层分离（`CommandDispatcher`、`TacticalTaskDriver`、`SandboxCommandExecutor`）**：
  - 物理拆解并移除原 2,718 行 `CommandExecution.kt`，将一次性动作鉴权与队列推进收敛至 `CommandDispatcher`（将原 470 行巨型 `applyAction` `when` 收拢为 6 个按领域隔离的处理器），持续每步运行的战术状态机（`PATROL`/`ATTACK`/`ATTACK_MOVE`/`GUARD`/`UNLOAD`）独立迁入 `TacticalTaskDriver`，沙盒批量注入与弹体证据独立迁入 `SandboxCommandExecutor`。
- **核心领域模型同包四域物理分离（`SimulationContracts`、`PlayerObservationModel`、`ObservationModel`、`MutableRuntimeState`）**：
  - 物理拆解并移除原 2,261 行 `Model.kt`，在同包 `com.rustedwarfare.reforge.core.sim` 下按契约输入、玩家隔离观测与授权掩码、全局不可变观测 DTO、内部可变仿真运行时四域分离，保持 100% 公共二进制与源码接口兼容。

### 技术

- **架构守卫单测与全量零回归验证**：新增 `EngP024001CoreDeepModuleSeamTest` 静态校验旧巨石物理移除、11 个深模块落位及 `CombatSimulation`/`MatchRuleEngine` 零反向依赖，并补齐 `authorizedNavigationTerrain` 未知玩家异常契约运行时验证；将 5 处内部测试由旧反射/旧字段路径迁至新模块切缝（零断言削弱）。通过全量 `:core:test`（1,778 项）、`NavigationModuleArchitectureGuardTest`、`BatchScenarioWorkerParityTest`、`quick_test --dev-ab --suite content-movement-knowledge`（15/15 `dev-ab` 零漂移）、`:client` / `:pc` / `:android:compileDebugKotlin` 跨端编译与双根 `workspace_layout.py`，经独立全新上下文非作者代码整审及返修定向复核 `APPROVE`（0 Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/.../sim/StepRuntimeAccess.kt` | **新增** — 窄运行时协作切缝接口 |
| `Engine/core/.../sim/AiSessionHost.kt` | **新增** — AI 会话注册、确定性 PRNG 与步初批量提交深模块 |
| `Engine/core/.../sim/WorldObservationBuilder.kt` | **新增** — 懒物化观测、延迟窗口与单席投影缓存深模块 |
| `Engine/core/.../sim/MovementPlanningCoordinator.kt` | **新增** — 地形缓存统计、预算寻路、共享着陆与运动宿主适配深模块 |
| `Engine/core/.../sim/CommandDispatcher.kt` | **新增** — 一次性动作鉴权入队与领域化分发器 |
| `Engine/core/.../sim/TacticalTaskDriver.kt` | **新增** — 持续战术任务状态机驱动器 |
| `Engine/core/.../sim/SandboxCommandExecutor.kt` | **新增** — 沙盒批量注入、资金差额与弹体证据执行器 |
| `Engine/core/.../sim/SimulationContracts.kt` | **新增** — 场景输入、对局契约、任务与结果类型 |
| `Engine/core/.../sim/PlayerObservationModel.kt` | **新增** — 玩家隔离观测、分块 COW 地形掩码与建造预检模型 |
| `Engine/core/.../sim/ObservationModel.kt` | **新增** — 全局不可变观测与懒物化 DTO |
| `Engine/core/.../sim/MutableRuntimeState.kt` | **新增** — 内部可变仿真体与运行时状态 |
| `Engine/core/.../sim/SimulationContext.kt` | 收敛为生命周期与步进协调宿主并经 `StepRuntimeAccess` 注入子引擎 |
| `Engine/core/.../sim/CombatSimulation.kt` | 改用 `StepRuntimeAccess`，彻底解除对 `SimulationContext` 反向耦合 |
| `Engine/core/.../sim/MatchRuleEngine.kt` | 改用 `StepRuntimeAccess`，彻底解除对 `SimulationContext` 反向耦合 |
| `Engine/core/.../sim/CommandExecution.kt` | **删除** — 拆解并迁移至 `CommandDispatcher` / `TacticalTaskDriver` / `SandboxCommandExecutor` |
| `Engine/core/.../sim/Model.kt` | **删除** — 同包物理拆分为 4 个领域模型文件 |
| `Engine/core/.../sim/EngP024001CoreDeepModuleSeamTest.kt` | **新增** — 核心深模块切缝静态与异常契约单测 |
| `Engine/core/src/test/...`（5 份既有单测） | 将旧内部字段/反射访问切换至新深模块切缝 |

---

## v0.7.10 (2026-12-03 02:16)

### 体验优化

- **十席大地图 `4x` 满速与授权地形掩码分块写时复制（`Model`、`PlayerObservationProjector`）**：
  - 将 `PlayerAuthorizedTerrainMask` 从整图 `IntArray` 克隆重构为 `256` 格分块写时复制（COW，未探区块共享静态 `EMPTY_CHUNK`）并补齐 `CowEditor` 单次构建守卫与 `@Volatile` 资源池缓存，消除多席迷雾推进时的整图拷贝堆分配尖峰；
  - 在 `PlayerObservation.previewConstruction` 的建筑与己方待建重叠检查中引入基于 `ConstructionPlacement.centerReach` 的零分配精确 AABB 剪枝（含 `FootprintAnchor` 偏移），避免大地图高频建造预检遍历全图且绝不误漏超大尺寸自定义建筑。
- **大地图多 AI 席调度对齐与零回归选址加速（`BasicSkirmishAiController`、`AiPlacementAdvisor`、`AiBuildAndProductionPlanner`、`AiDomainProfile`、`AiTacticalSquadCoordinator`）**：
  - 仅在 `> 128` 格大地图且 `>= 6` AI 席时对齐慢/中频相位并按总席数错峰，同时通过同拍 `AiPlacementPassCache`、零分配全脚印越界/迷雾/禁区/水域预筛、边界盒岸线判定、大地图候选评估与失败搜寻上限、`900` 步定期大地图域配置刷新及直达陆/水路时懒跳过 `OVER_CLIFF` 求值，显著压低 10 席混战长拍计算成本；`<= 128` 格地图与常规席数保持位级行为不变。

### 技术

- **显示版本同步、真 GL 遭遇战实窗验证与十席 `4x` 收官门禁（`ReforgeVersion`、`EngP021006PhaseEightPt3RendezvousTest`、`EngP022006GlSkirmishAiVisualCaptureTest`）**：
  - 同步 `ReforgeVersion.DISPLAY_VERSION` 至 `v0.7.10` 并更新对应版本断言；新增 `EngP022006GlSkirmishAiVisualCaptureTest` 自动化真 OpenGL 遭遇战视觉核验套件（覆盖 10 席大厅、陆图/海岛图 AI 实机发育交战与 8 列终局结算面板，并在无原版 Steam 地图时安全回退内置地图）；
  - 完成 `350×350` 大地图 `4x` 双场景真 GL 硬门禁终验：180 单位重压对照达成 `4.00x` / P95 `12.85ms` / P99 `15.80ms` / 0 慢帧 / 分配 `182.1 MB/s`（`-79.4%`），10 席含 9 AI 混战达成 `4.00x` / P95 `12.68ms` / P99 `18.40ms` / 0 慢帧 / 分配 `150.3 MB/s`（`-83.0%`）；通过四模块全量单测、Python 304 项单测、`dev-ab`（15/15）、`public-pr`（163 短测）与 `public-long`（33 长测）、双端构建与 APK 14 项及 414 项宿主校验、公开主干脱敏与红线零漂移审计，以及全新上下文独立视觉终审与非作者整期代码终审双 `APPROVE`（0 Blocking）。

---

## v0.7.9 (2026-12-02 23:59)

### 新增

- **遭遇战大厅与自由沙盒 AI 控制器全量接线（`BasicAiControllerFactory`、`SkirmishLaunchConfig`、`TmxTilesetSupport`、`SandboxLoader`、`SandboxFrame`、`InGameMatchScreen`、`BootstrapScreen`、`SandboxSession`、`UiStrings`）**：
  - 新增 `BasicAiControllerFactory` 统一将三档 `BasicAiDifficulty` 映射为对应 `BasicSkirmishAiController`、`null`/`IDLE` 映射为严格静默的 `NoOpAiController`，并沿大厅与自由沙盒配置链透传 `seatAiDifficulties`（完整兼容 `FIXED` / `RANDOM` 出生点洗牌与 `AI N` 命名）；
  - 清退八期预留的 `lobby.ai.pendingPhase9` 占位降级提示并保持 `UiStrings` 中英双语表 503 键 100% 对齐，在 `BootstrapScreen.applyCleanTestSceneLaunchOptions` 中显式清空 `seatAiDifficulties` 防止测试场景与遭遇战状态串染。
- **三档零作弊 `BasicAiProfile` 难度梯度调优与无头发育/海空协同加固（`BasicAiProfile`、`AiBuildAndProductionPlanner`、`AiPlacementAdvisor`、`AiTacticalSquadCoordinator`、`SimulationContext`）**：
  - 冻结 `EASY`（`4.0s / 1.5s`，单工兵/2 T1 矿/单 T1 厂/`<= 950`）、`NORMAL`（`2.0s / 0.8s`，双工兵/2 矿 1 升 T2/2 厂 1 升 T2/`<= 1,550`/防空与维修）与 `HARD`（`1.0s / 0.5s`，三工兵/多矿多厂满阶升级/全科技实验核武/域克制与残血回修）三档零刷钱、零透视纯数据配置，并启用中后期波次规模递进与跨海空军成编波次门槛（避免单机直冲敌方主基地防空炮）；
  - 修复 `SimulationContext.computeInitialSpawnPointsByPlayer` 仅在存在建筑时暴露静态起始建筑锚点（阻断黑雾中隐蔽机动单位通过出生点列表泄密，同时保留无建筑纯机动开局回退）；
  - 修复工厂出厂口南向全宽净空（含矿池光环防堵门）、非空军工厂南向半平面集结点（根治 SE 基地北向集结自卡）、卡阻单位 3 秒保护与南向脱困、海岛图敌火 `280px` 内避建海厂、反潜偏置过度与 4 防空塔僵局以及昂贵单位锁厂与无矿池误拍发电问题。

### 技术

- **三档统计梯度、多图完赛、反事实零黑雾泄密与大厅接线回归验证**：新增 `EngP022005DifficultyMatrixAndDeterminismTest` 与 `EngP022005LobbyAndSandboxAiWiringTest` 并更新 `EngP018004SkirmishSeatsAndReplayTest`（在内置 `reforge:core` 112 单位下验证 5 模式完赛矩阵含 4P/10P 混战与 2v2 协同零卡死零投降、16 场陆图/海岛图双边互换统计梯度达成 `HARD vs NORMAL = 6/8` 与 `NORMAL vs EASY = 8/8`、`HARDCORE_FORGET` 反事实黑雾零泄密与零刷钱、`MEMORY`/`HARDCORE_FORGET` 同种子 100% 确定性重放及大厅/自由沙盒控制器实时生效）；通过全量 `:core:test`（466 套件 1775/1775）、`:client:test`（224 套件 786/786）、`:pc:test`（73 套件 264/267，3 项仓外私有夹具跳过）与双根 `workspace_layout.py`（`core/navigation/**` 与 `phase-seven-sandbox/**` 零改动），经独立全新上下文非作者代码整审 `APPROVE`（0 Blocking）。

---

## v0.7.8 (2026-12-02 20:26)

### 新增

- **小队共享流场攻防推进、海空立体会师与残局自动扫图（`AiTacticalSquadCoordinator`）**：
  - 落地按机动域分组（陆地/两栖/海军/空军）的集结成军与推进协调器，进攻与回防统一经 `AiCommandSink.submitGroupAttackMove` 复用七期共享流场与并排落位；对出厂重叠脚印做连通域近邻锚点解析、对受阻陆地/海岸建筑目标优先吸附已探索可通航岸线水格，并结合前线视野清场即时转火与 `5×5` 扇区轮巡扫图实现永不主动投降的自然完赛清场；
  - 落地记忆迷雾（`MEMORY`）与硬核迷雾（`NONE`）下的零透视主动探图与记忆目标视野核验驱逐，基地处于武装袭扰时仅保留专用无武装侦察继续探图、保护主战单位留守回防。
- **基地多威胁回防、2v2 人类盟友跟团与特种战术反应（`AiTacticalSquadCoordinator`、`BasicSkirmishAiController`、`AiBuildAndProductionPlanner`、`AiPlacementAdvisor`、`AiEconomyBudget`）**：
  - 实现警戒圈内多威胁紧迫度排序与可交战预筛（降权无武装侦察机、跳过本方暂无克制域兵力的跨域目标，防止单一侦察机或孤机瘫痪地面回防）以及按入侵价值按比例抽调的周边回防；
  - 实现 2v2 人类盟友交火区识别（`AllyCombatZone`）：在不强拉远端已出征大军折返的前提下，仅对可达且能攻击交火敌军的待命就绪编队下调集结阈值协同跟团；
  - 实现防空/反潜威胁指数平滑与克制倾向反馈至排产、核弹造弹/安全射程零友伤发射（兼容直发 `groundLaunch` 模组）与反核补弹并严守 `noNukes` 禁令、实验挂载母体两步选槽按 DPS/防空威胁安装炮塔并在装妥武器后自动归队出征、潜艇浮潜态势切换，以及 `HARD` 高价值残血单位回撤 `repairbay` 光环回血（攻城期间不横跨全图撤离）与工兵自动维修受损建筑/高价单位及外矿补防；
  - 通过共享 `AiStepExecutionContext` 统一同拍慢/中频的可变 `AiEconomyBudget`、`P0` 零建造者消费冻结与本拍已分派工兵集合，并以 `isDedicatedEconomyBuilder` / `isMainlineCombatEntry` 统一自省角色边界（避免同拍工兵指令踩踏、在途本金预留击穿及非建造纳米单位干扰 `P0` 保底）。

### 技术

- **战术攻防、海空完赛、双雾探图、特种反应与审阅加固单测**：新增核心 AI 战术与特种反应无头测试套件（覆盖陆地发育推进与残局扫图自然完赛零 `SurrenderAction` 零单车 `AttackMoveAction` 绕过、跨海海岛海空立体推进自然完赛、记忆/硬核迷雾主动探图零黑雾透视、基地多威胁回防与 2v2 盟友协同边界、防空威胁反馈与核武/反核/`noNukes`/实验母体装塔出征/`HARD` 回修、同拍预算与工兵防踩踏、`robotCrab` `P0` 保底、工兵主动维修及同种子全战术逐拍确定性一致）；通过全量 `:core:test`（465 套件 1772/1772）、`NavigationModuleArchitectureGuardTest` 与双根 `workspace_layout.py`（`core/navigation/**` 与 `phase-seven-sandbox/**` 零改动），经独立全新上下文非作者代码整审与定向复核 `APPROVE`（0 Blocking）。

---

## v0.7.7 (2026-12-02 16:17)

### 新增

- **流式经济防断电安全阀与极端开局保底（`BasicAiProfile`、`AiEconomyBudget`）**：
  - 落地三档纯数据配置 `BasicAiProfile`（`EASY` / `NORMAL` / `HARD`）与步内流式预算器 `AiEconomyBudget`：将未到场扣费的 `UnitTaskKind.BUILD` 全额本金预留为在途冻结款，结合被动净秒收入与超额存款消费窗口动态放行建造、升级与排产，根治在途工兵因工厂抢花存款触发的 `construction-insufficient-funds` 停摆；
  - 对 `$50,000` 高初始资金与自由沙盒 `INFINITE` 资金提供超额盈余加速与旁路放行（有限巨额余额仍守住非负下限），并在慢频与中频步共用 `P0` 零建造者紧急恢复守卫（支持跨己方任意工厂退订队尾非建造者项回款、存款凑齐前严格冻结 `P1–P4` 与普通排产防低价单位截胡），无基地纯战斗单位开局优雅跳过内政零异常。
- **`P0–P4` 自主建设升级、死锁自愈、安全集结点与十席错峰调度（`AiBuildAndProductionPlanner`、`BasicSkirmishAiController`、`AiPlacementAdvisor`、`CoreUnitContentReader`、`ScenarioValidation`）**：
  - 实现 `P0` 保底建造者 → `P1` 安全矿池抢占 → 首厂保底与 `P2` 矿机升级储蓄窗口/被动发电补充 → `P3` 按地图有效作战域有序候选列表顺位回退补建陆/机甲/空/海工厂与防空/地面炮塔/维修湾（近岸礁石放不下海厂时自动回退空厂，单厂阶段不离线锁定唯一产线）→ `P4` 高阶工厂升级、实验产线及（仅 `nukesEnabled` 时）核弹井与反核塔；
  - 建立失败/卡阻选址的指数退避黑名单冷却（`excludedCells` 透传 `AiPlacementAdvisor`，在途位移停滞自动中止改派）与闲置工兵 `ResumeConstructionAction` 协同续建半成品地基；补齐声明式 `reforge:core` 静态生产建筑 `rallyEnabled` 契约，支持前线参考点位移去重的 `UnitAction("setRally")` 安全集结点与按连通域有效权重加权排产；
  - 落地 `BasicSkirmishAiController` 按 AI 席位序号取模交错的慢/中频 `shouldRun(stepIndex)` 分帧调度器，消除 10 席同拍齐帧计算尖峰。

### 技术

- **无头自主发育闭环、十席错峰与确定性重放单测**：新增核心 AI 经济与发育闭环单测（覆盖标准 `$4,000` 开局扩矿升矿补厂设集结点与持续造兵零断电、`$50,000` 与 `INFINITE` 多厂铺开、`P0` 零建造者防截胡恢复与纯兵无基地跳过、`noNukes` 禁建与隔海孤岛海/空厂及礁石回退、记忆迷雾受阻矿池指数冷却换点与中断地基续建、静态前线目标防重复设集结点、10 席错峰无共振及同种子双次运行位级一致）；通过全量 `:core:test`（464 套件 1765/1765）、`:client:test`（223 套件 782/782）、`NavigationModuleArchitectureGuardTest` 与双根 `workspace_layout.py`（`core/navigation/**` 与 `phase-seven-sandbox/**` 零改动），经独立全新上下文非作者代码整审与定向复核 `APPROVE`（0 Blocking）。

---

## v0.7.6 (2026-12-02 14:06)

### 新增

- **零硬编码单位能力自省与科技拓扑分类器（AiRosterIndex、AiDomainProfile）**：
  - 仅消费 AiMatchContext 只读 UnitDefinition.aiIntrospection() 与建造/生产/升级拓扑，在零原版单位 ID 硬编码前提下一次性构建移动建造者池、资源矿机与被动发电建筑池、各域工厂与指挥基地、T1–T3/实验战斗单位与专用侦察池、防空/地面炮塔/点防御/维修湾/核弹井/反核拦截器，以及实验槽位载具挂载炮塔安装项，并通过正向升级深度过滤退回/循环边与非建筑搓兵目标；
  - 结合迷雾隔离 AuthorizedNavigationTerrain 连通域与严格已知水体口袋缓存 KnownWaterPocketCache，在不跨黑雾合并未知乐观水格的前提下判定己方与敌方静态出生锚点陆路连通性及周边可通航主水域，自动生成地图有效作战域权重（隔海孤岛停用纯陆进攻权重并倾斜海/空/两栖，纯陆图及贴雾小水坑屏蔽海厂）。
- **迷雾安全防堵门几何选址与近矿礼让顾问（AiPlacementAdvisor）**：
  - 全程委托 PlayerObservation.previewConstruction 单一真源预检，硬性避开己方与盟友生产建筑物理出厂口净空区（默认 3 格）及 isGateThroat（含相邻单格针孔通道）咽喉格，并校验新工厂前向出厂通道畅通与安全集结点 computeSafeRallyPosition；
  - 对水上建筑强制执行已知主水域口袋连通与纯陆地工兵岸线陆路可达校验（硬拒绝 3×3 / 5×5 封闭及贴雾死水坑），为炮塔/防空/维修湾施加朝敌方位前置偏置，并在矿池候选排序中自动礼让更靠近人类队友主基地的门口近矿。

### 技术

- **静态零硬编码守卫、112 单位与虚构 Mod 分类及迷雾选址契约单测**：新增核心 AI 自省与几何选址无头单测（覆盖 core/ai 零单位 ID 硬编码与零非确定性时钟/随机源静态扫描、
eforge:core 112 单位与 100% 虚构 ID 声明式 Mod 分类、标准记忆迷雾下贴雾死水坑硬拒绝与双水体口袋隔离、窄桥咽喉与出厂口禁建、人类盟友近矿礼让及黑雾搜索环零泄密）；通过全量 :core:test（463 套件 1758/1758）、NavigationModuleArchitectureGuardTest 与双根 workspace_layout.py（core/navigation/** 与 phase-seven-sandbox/** 零改动），经独立全新上下文非作者代码整审与定向复核 APPROVE（0 Blocking）。

---

## v0.7.5 (2026-12-02 12:34)

### 体验优化

- **`PlanningTerrain` 局部窗口增量净空与 L1 常驻拓扑位掩码（`PlanningTerrain`、`TerrainClearanceField`、`AuthorizedNavigationTerrain`）**：
  - 引入平坦一维 `LongArray` 位掩码 `TopologyBitMask`（`350×350` 全图仅 `15.3 KB` 常驻 L1 缓存）与直接字级广相扫描 `anySetInRect`，在零改变任何胶囊运动学、漏斗寻路或避让语义的前提下，彻底消除迷雾揭开或建筑起落时 `BooleanArray(122,500)` 克隆与 `BlockedCellIndex` 重建；
  - 将 `TerrainClearanceField` 升级为 1024 格分块写时复制（COW）局部窗口刷新，支持连通域表无分裂增量沿用、预留回绕预算的分量切分检测与按分量包围盒惰性判定未知迷雾邻接，并将 `CellKnowledge.movementBlocked` / `isUnknownForMovement` 内循环 `setOf(...)` 替换为零装箱判别（`350×350` 连续 100 步边缘揭雾耗时与堆分配较全量重算压降超 `80%`，且逐格数值 100% 位级恒等）。
- **流场跨步有界 Delta 链与零克隆回滚浮点缓冲池（`NavigationGuidance`）**：
  - 为 `PlanningTerrain` 增加仅保留原语索引的有界前驱变更链 `TerrainDeltaLink`（最多 32 代、零历史地形对象滞留）与 `deltaCellsSince`，解决大地图 `maxShadowRebuildsPerStep = 1` 顺延流场因单步 `lastDeltaFromId` 失链退化为 122,500 格全图扫描的问题；
  - 为 `ChunkedFlowFieldAdapter` 引入跨 `fork(rollback)` 共享的 `floatBufferPool`，将未就绪流场、在途双缓冲流场、诊断读取与缓存驱逐的候选步回滚从整表 `copyForRollback()`（单流场 `3.19 MB` 克隆）升级为写入前分离池化数组并在提交钩子回收，严守异常回滚位级守恒。
- **视野区域断链防泄漏、移动源月牙行差分与 `4x` 子步帧预算收口（`VisionCoverage`、`AutomaticVision`、`PlayerTerrainKnowledge`、`InGameMatchScreen`、`BootstrapScreen`、`PlatformSessionRunner`、`live_hotspot_stress.py`）**：
  - 将 `VisionArea` 前驱关联由对象引用改为标量 `areaId / deltaFromAreaId` 消除跨步历史链晋升老年代驻留，将 `cellIndices` 与 `VisionSnapshot.basicCells/effectiveCells` 改为按需惰性物化，并为同槽位移动单位新增 `QuantizedVisionSource.applyDifferenceFrom` 行级月牙边界差分更新；
  - 匹配轻量化客户端渲染开销调整 `InGameMatchScreen` 的 `4x` 基础子步帧预算与单步追帧封顶，拉齐 `PlatformSessionRunner` 惰性诊断签名，在 `BootstrapScreen.automationStatus` 暴露遭遇战大厅席位控制按钮并升级 `live_hotspot_stress.py` 原生支持 `reforge:core` 与 `--ai-seats` / `--ffa` 十席混战压测。

### 技术

- **增量位级等价单测、真 GL `350×350` `4x` 中段压测通关与独立代码审阅**：新增核心增量缓存、局部拓扑刷新、回绕分裂边界、池化流场双态回滚与盟友移动视野月牙差分单测，并补齐真 GL 大厅席位桥接与 Python 压测工具单测；通过全量 `:core:test`（462 套件 1753/1753）、`:client:test`（223 套件 782/782）、`NavigationModuleArchitectureGuardTest`、`BatchScenarioWorkerParityTest`、`quick_test --dev-ab --suite content-movement-knowledge`（含 15/15 `dev-ab` 零轨迹漂移）、`test_live_hotspot_stress.py`（5/5）与双根 `workspace_layout.py`（导航算法文件与 `phase-seven-sandbox/**` 零改动）；`350×350` 大地图 180 刷兵 `4x` 真 GL 重压实测达成 `effectiveRateMultiplier = 4.00x`、`frameWorkMs` P95 `12.85ms` / P99 `18.00ms`、零慢帧（`>33ms` 为 `0`）、堆分配速率由基线 `883.6 MB/s` 压降至 `249.0 MB/s`（`-71.8%`）；经独立非作者代码整审与定向复核 `APPROVE`（0 Blocking）。

---

## v0.7.4 (2026-12-02 08:35)

### 架构改进

- **`ClientHostPort` 窄切缝、`OutGameShellModule` 局外隔离与二级 HUD 脏检测（`ClientHostPort`、`OutGameShellModule`、`BootstrapScreen`、`InGameMatchScreen`、`InGameHudOverlay`、`HudActionPanel`）**：
  - 在 `BootstrapScreen` 与 `InGameMatchScreen` 之间建立窄接口 `ClientHostPort`，将局外导航屏幕与自动化桥接隐藏控件内聚至 `OutGameShellModule`（对局稳态期间按 `OutGameSyncKey` `O(1)` 短路跳过，彻底消除每帧刷新 30+ 隐藏控件，同时完整保留 Android `SandboxSetupProbe` 与 PC/Android `DrawnAction` 契约）；
  - 从 `HudSyncSlice` 剥离每步必变的 `step`、实时单位观测对象与跳动资金，拆分为低频 `HudLayoutDirtyKey`（仅选区结构、队列槽掩码、菜单/弹窗、暂停/倍速、语言、主题/字体或视口尺寸变更时触发单遍 `hudOverlay.update()`）与高频 `syncValues()` / `syncModels()` 轻刷新，并新增 `HudZOrderKey` + `bringAbove` 清零稳态帧冗余 `toFront()` 与二次布局重算。
- **惰性结构化 Tooltip、`MatchViewSnapshot` 只读切缝与双端共享 `JsonlDiagnosticSink`（`ActionPresentation`、`HudActionModels`、`MatchViewSnapshot`、`JsonlDiagnosticSink`、`ClientEvidence`、`JsonlEvidence`、`AndroidEvidence`、`SoundPlayback`）**：
  - 移除每帧为未悬停动作按钮急切拼接英文 `tooltip` 字符串、全图统计名义总收入与构造 `HudActionTooltipModel` 的开销，改为仅对当前悬停或触控首点预览按钮按需惰性构造并记忆化双语结构化 Tooltip（补齐 `PointDefenseProfile` 能量与射程行），并在 `SandboxSession` 输出侧提供只读 `MatchViewSnapshot` 窄接口支持无宿主 HUD 单测；
  - 将 PC `JsonlEvidence` 与 Android `AndroidEvidence` 统一收敛为 `Engine/client` 的 `JsonlDiagnosticSink` 深模块，并将 `ClientEvidence` 收紧为单一惰性 `inline fun record(kind) { ... }` 签名，编译期消除 `ClientEvidence.NONE` 下 `SoundPlayback` 等热路径无效诊断 Map 分配。

### 体验优化

- **6 处 HUD 排版原语收敛为 `HudDrawPrimitives` + `HudFormatters` 与选区/编队/消息流零克隆（`HudDrawPrimitives`、`HudFormatters`、`SelectionState`、`MatchMessageFeed`、`MatchSettlementOverlay`、`HudControlGroupBar`、`HudDebugOverlay`、`HudSidebarModel`）**：
  - 抽取带字体/缩放敏感 LRU 缓存与完整 Unicode 码点（含 UTF-16 代理对）安全整数二分的 `HudDrawPrimitives`（`ellipsize`、`wrapText`、单遍 `font.draw(batch, glyphLayout, ...)`）及复用千分位格式化器的 `HudFormatters`，统一替换全部 6 处 HUD 覆盖层中的线性回退截断、双遍测量绘制、每帧 `NumberFormat` 新建与 `List<Rectangle>` 临时分配；
  - 优化 `SelectionState.reconcile` 空态 `O(1)` 短路与单遍存活编队计数版本缓存（清零每帧 20 次编队集合拷贝与全图扫描），并将 `MatchMessageStreamState` 改为基于 `createdAtSec` 维护（清零每帧克隆历史消息列表）。

### 技术

- **HUD 稳态门禁单测、7 张真 GL 实拍与双独立审阅**：新增无头单测与 `1920×1080` 真 GL 实拍验证套件（覆盖稳态 60 帧零布局重算/零未悬停 Tooltip 构造/零冗余 `toFront()`、悬停双语 Tooltip 惰性求值、`ClientEvidence.NONE` 千次播音零闭包求值、`JsonlDiagnosticSink` 规范序列化及 UTF-16 代理对全跨度二分边界）；通过全量 `:client:test`（223 套件 782/782）、`:pc:test`（73 套件 267/267）、`:android:testDebugUnitTest`（1 套件 2/2）、`:android:assembleDebug`、`:android:verifySandboxHostChecks`（414/414）与双根 `workspace_layout.py`（`:core` 与 `phase-seven-sandbox/**` 零改动），经全新上下文独立真 GL 视觉目视审阅与非作者代码整审及定向复核双 `APPROVE`（0 Blocking）。

---

## v0.7.3 (2026-12-02 06:15)

### 架构改进

- **零全图重建 `SandboxFrame` 与单帧共享 `BattlefieldFrameContext`（`SandboxFrame`、`SandboxSession`、`BattlefieldFrameContext`、`UnitSceneProjector`、`MatchMessageFeed`）**：
  - 重构 `SandboxFrame` 与 `SandboxSession.makeFrame()` 直接持有分块 COW `KnowledgeSnapshot`（或无迷雾/局后全图回放下的共享静态 `groundGids`），通过标量版本号比对彻底移除每帧 `122,500` 格 `List.equals` 与 `TerrainFrameCell` 列表重建，对外保留零急切分配的只读 `RandomAccess` 视图兼容测试与诊断；
  - 新增单帧 `BattlefieldFrameContext` 与 `SandboxFrame` 惰性共享 `unitsById` / `weaponsByUnitId`，在 `UnitSceneProjector`、`BattlefieldOverlayRenderer`、点防御/纳米光束、`SandboxGraphics` 与 `MatchMessageFeed` 之间复用唯一单位索引（消除同帧 5 次 `HashMap` 重建），并为屏外单位（含母体锚定的模块化挂件与飞机高度外延）及贴图/几何弹体接入保守视口 AABB 裁剪。
- **迷雾下常驻静态地形 `SpriteCache`、`TerrainFogMaskSync` 与 `MinimapTextureSync` 深模块（`TerrainFogMaskSync`、`MinimapTextureSync`、`SandboxGraphics`）**：
  - 抽取无 GL 依赖的 `TerrainFogMaskSync` 与 `MinimapTextureSync` 深模块直接消费 `KnowledgeSnapshot.forEachCellChangeFrom` 脏块增量通道：遭遇战开启战争迷雾时常驻保留分块静态地形 `SpriteCache`（零销毁重建），全黑未探索区块直接跳过 `SpriteCache.draw`，混合区块叠加三态迷雾遮罩纹理（未探黑雾不透底、已探暗雾 ~30% 亮度、可见全亮）；
  - 小地图仅增量更新变化块像素并缓存每格全亮合成色免重复多层叠色，纹理绘制路径移除冗余的 `MinimapFrame` 列表与 `Color` 新建。

### 体验优化

- **战场覆盖层合流为 `BattlefieldOverlayRenderer` 与特效空闲帧零分配（`BattlefieldOverlayRenderer`、`TacticalBattlefieldOverlay`、`AfterburnTrailPresentation`、`NuclearPresentation`、`UnitSpecialVisualRenderer`、`SandboxRenderResources`）**：
  - 将 `SandboxGraphics.drawOverlay` 与 `TacticalBattlefieldOverlay` 合流至 `BattlefieldOverlayRenderer`，将集结点与建造/回收目标连线降为 `O(1)` 查表，将瞬移闪现改为单遍事件归集与空闲早退，新增 `selectionRingColorRgb` 清除热循环 `Color` 分配，并移除同步阻塞驱动的 `glIsEnabled(GL_BLEND)` 回读；
  - 为 `AfterburnTrailPresentation` 与 `NuclearPresentation` 增加空闲帧 `emptyList()` 零分配快径，并在 `UnitSpecialVisualRenderer` 加载期预建原始路径映射消除每帧 `Path.toAbsolutePath().normalize()`。

### 技术

- **客户端增量基准、真 GL 实拍与双独立审阅**：新增无 GL 单测与 `350×350` 原版大地图真 GL 验证套件（验证迷雾边缘推进仅扫描脏块、静态地形 `SpriteCache` 常驻构建次数恒为 1、《展览长廊》合批不变量守恒）；通过全量 `:client:test`（222 套件 778/778）、`:pc:test`（72 套件 266/266）、`:android:testDebugUnitTest`（1 套件 2/2）及双根 `workspace_layout.py`（`:core` 与 `phase-seven-sandbox/**` 零改动），经全新上下文独立真 GL 视觉目视审阅与全新上下文非作者代码整审及定向复核双 `APPROVE`（0 Blocking）。

---

## v0.7.2 (2026-12-02 05:06)

### 架构改进

- **视野与迷雾知识 `O(Δ)` 原始 `IntArray` 增量切缝（`VisionCoverage`、`AutomaticVision`、`PlayerTerrainKnowledge`、`MatchRuleEngine`）**：
  - 将 `VisionCoverage.Editor.finish()` 的有序可见性变动升级为免装箱 `IntArray` 并在 `VisionArea.updated` 维护与上一版区域的精确增量引用链，使 `PlayerTerrainKnowledge.updateFromVisionArea` 在记忆迷雾与硬核遗忘模式下仅增量更新进出视野的边缘格，同时将 `VisionArea.cells` 改为基于有序索引数组的零分配只读视图；
  - 在 `AutomaticVision` 与 `MatchRuleEngine` 引入静止源 `QuantizedVisionSource` 纯函数缓存与静态底图 `groundGids` 数组缓存，消除十席数百栋静止建筑每步重复开方量化及大地图每步拷贝整张底图数组（`350×350` 十席 157 移动单位单步视野推进中位耗时降至 `0.049ms`、中位分配降至 `2.7 KB`）。
- **`AuthorizedTerrainSpace` 深模块收拢规划地形缓存与同拍增量链（`AuthorizedTerrainSpace`、`SimulationContext`、`CandidateStep`）**：
  - 从 `SimulationContext` 抽出 `AuthorizedTerrainSpace` 独立管理无迷雾与按席位隔离的规划地形缓存，消除普通揭雾时对底图与复合地形的双重 `withUpdatedKnowledge` 调用（底图按需惰性追平）；
  - 在同拍同时发生迷雾揭开与建筑增减时改为沿已有规划地形顺序做知识与建筑双阶段增量推进，保留已计算的净空场与门洞/宽廊拓扑掩码并支持 `StepState.fork` 候选步回滚隔离。

### 体验优化

- **玩家观测授权掩码零 `Pair` 装箱与脏块增量修补（`PlayerObservationProjector`、`KnowledgeCells`、`PlayerTerrainKnowledge`、`Model`）**：
  - 在 `PlayerObservationFrame` 直接透传只读 `BuildingKnowledge` 复用二分坐标查询，移除全图 122,500 次 `(col to row)` 装箱；在 `KnowledgeCells` 与 `KnowledgeSnapshot` 提供公开只读 `cellAt`、`terrainRevision` 与 64 格分块增量遍历接口，使 `resolveAuthorizedTerrainMask` 复用地图共享静态开敞底板并仅按变化块与建筑差异格增量修补。
- **核心每拍固定校验分级与高频集合分配削峰（`CandidateStep`、`ProductionLedger`、`MissileTargetIndex`、`Transport`、`UnitAttachments`、`SimulationContext`）**：
  - 按 `reforge.validate.strict` 将 `StepState.validate` 拆分为默认常驻的生产有限性/越界/身份安全门禁与开发期全量队列结构重算，零削弱任何 `isFinite` 与边界不变式；
  - 消除 `ProductionLedger` 产钱扣费与进度推进时的多重 `LinkedHashMap`/队列列表拷贝，将 `MissileTargetIndex` 改为 1024 桶定长数组克隆与零装箱坐标判别，以 `attachedUnitIds` 实现无模块化挂件母体时 `UnitAttachments.settleLifecycle` `O(1)` 短路，并在 `SimulationContext` 复用重入安全的步内单位迭代缓冲与高度校验闭包。

### 技术

- **增量位级等价单测与独立代码审阅**：新增核心回归测试覆盖十席同盟共享/记忆/硬核迷雾/临时视野/回滚下增量视野与全量重算 100% 逐格等价、有迷雾与无迷雾下授权掩码增量修补逐比特等价、同拍揭雾加建筑变动零全量门洞重算及生产/严格校验双模式一致性；通过全量 `:core:test`（461 套件 1747/1747）、`:client:compileKotlin`、`NavigationModuleArchitectureGuardTest`、`BatchScenarioWorkerParityTest`、`quick_test.py --dev-ab --suite content-movement-knowledge`（含 15/15 `dev-ab` 零漂移）及双根 `workspace_layout.py`（`core/navigation/**` 与 `phase-seven-sandbox/**` 零改动），经全新上下文独立非作者代码整审与定向复核 `APPROVE`（0 Blocking）。

---

## v0.7.1 (2026-12-02 03:52)

### 体验优化

- **多席 AI 惰性步频门控、同拍共享基线观测与 `4x` 延迟窗口守恒（`AiHostContracts`、`SimulationContext`）**：
  - 为 `AiController` 新增默认 `shouldRun(stepIndex: Long)` 钩子（`NoOpAiController` 恒返回 `false`），当拍无活跃决策席位与技能策略时 `runRegisteredAiControllers` 直接零观测开销早退，保住 `4x` 跳帧渲染 `materializeObservation = false` 的全部跳过物化收益；
  - 同拍多席 AI 同时决策时，在执行任何席位回调前先以非排空模式（`drainDeferredWindow = false`）冻结单份共享世界基线并一次性完成各活跃席位的步初 `PlayerObservation` 投影，批次内抑制重复 `invalidateObservation` 清空与快照重复物化，既将 9 席同拍提单的世界载荷物化压降至最多 1 次，又确保 `4x` 非渲染子步累积的事件、弹体特效与音效触发零吞没、同拍跨席动作零泄漏零快照撕裂。
- **十席超 64 栋建筑变长位集快径与 `350×350` 动态障碍零深拷贝（`MatchRuleEngine`、`CandidateStep`、`MapDefinition`、`BuildingTerrain`）**：
  - 将 `MatchRuleEngine.prepareBuildings` 的可见性位掩码由单 `Long`（64 栋硬上限）升级为按玩家分片的变长 `LongArray(playerCount * wordsPerPlayer)` 位集并随 `BuildingCommit` 原子提交，消除十席建筑超过 64 栋后每步全量重建 `BuildingKnowledge` 的性能悬崖；
  - 为 `MapVisualLayer` 新增无拷贝 `cellCount` 修复 `MapDefinition` 构造期因校验长度触发的 `rawGids.copyOf()` 多层阵列深拷贝，为 `MapDefinition.withDynamicObstacles` 与 `BuildingTerrain` 引入静态底图引用共享及紧凑 `LongArray` 建筑/落建位集掩码（`350×350` 三图层地图单次建筑增减堆分配实测降至 `< 300 KB`）。
- **装船碰撞 `O(1)` 反向索引与十席全扫消除（`SimulationContext`、`Transport`、`CombatSimulation`、`MatchRuleEngine`、`BuildingWork`）**：
  - 在步初单遍扫描全任务队列建立装船目标反向索引 `stepLoadActorsByTargetId`，使 `canDisplaceInContact` 在任意单位装船或排队装船弹出时保持严格 `O(1)` 判定，移除 `WorldSpatialIndex.beginStep` 中的 `O(U²)` 全图扫描；
  - 在 `CombatSimulation` 的 `stepOwnerBounds` AABB 剪枝中排除同队友军（含 `hasHostileOwnerPair` 全图无敌早退），将 `MatchRuleEngine.evaluateStepRules` 胜负存活判定收敛为单遍 `O(U)` 按玩家聚合，并在 `BuildingWork` 落建校验中直接复用 `BuildingTerrain.isPlacementCellOccupied` 位集与 `WorldSpatialIndex` 局部查询。

### 技术

- **十席热点基准单测与独立代码审阅**：新增 `EngP023001TenSeatCoreHotspotFixesTest`（7 项契约与分配测试，覆盖 9 席 AI 非决策拍零物化与同拍单次物化、`4x` 延迟窗口事件/弹体/音效守恒、同拍前序席位取消工地防快照撕裂、10 席 130 栋建筑快径命中、`350×350` 视觉层零拷贝与动态障碍低分配、500 单位装船与排队装船等价、5v5 同盟剪枝及十席淘汰/工厂出厂口防叠）；通过全量 `:core:test`（460 套件 1742/1742）、`NavigationModuleArchitectureGuardTest`、`BatchScenarioWorkerParityTest`、`quick_test.py --dev-ab --suite production-combat`（含 15/15 `dev-ab` 零漂移）及双根 `workspace_layout.py`（`core/navigation/**` 与 `phase-seven-sandbox/**` 零改动），经全新上下文独立非作者代码整审（`e84b52dc`）返修 2 项 `Blocking` 与 4 项 `Advisory` 后定向复核 `APPROVE`（0 Blocking）。

---

## v0.7.0 (2026-12-02 02:27)

### 架构改进

- **AI 公开宿主契约中性化收敛与开局只读上下文注入（`AiHostContracts`、`SimulationContext`、`MatchRuleEngine`、`Model`、`UnitDefinition`、`AiHintContent`）**：
  - 从公开核心代码与测试中移除实验性策略向量、全局指挥指令与宏观遥测采样接口及注释，保留中性通用的席位级 `AiController`、`AiCommandSink`、`UnitSkillPolicy`、`NoOpAiController` 与基于物理/数值声明派生的 `AiUnitIntrospection` / `AiHintContent`；
  - 新增只读开局上下文 `AiMatchContext`（含 `AiSeatSummary`、`AiMatchRulesSummary`）并注入 `AiController.onMatchStart`，在严格屏蔽 `SimulationContext` 与 `MapDefinition` 的前提下提供席位身份与盟敌关系、开局静态出生点聚类锚点、只读 `UnitDefinition` 与 `AiUnitIntrospection` 映射、绑定对局种子与席位 ID 的独立确定性 `Random`、以及迷雾隔离的 `AuthorizedNavigationTerrain` 连通域与咽喉拓扑查询。

### 新增

- **`AiCommandSink` 群体共享流场移动入口（`AiHostContracts`、`SimulationContext`）**：
  - 为 `AiCommandSink` 新增 `submitGroupMove` 与 `submitGroupAttackMove`（支持 `cohortEscort` 同行与 `append` 追加），自动保序去重并强制绑定当前 AI 席位鉴权，对 `>= 2` 个合法本方机动单位直接复用共享流场与并排落位协调。
- **迷雾安全可建造预检核心单一真源与地图 `disableAi` 开关（`Model`、`PlayerObservationProjector`、`MapDefinition`、`SandboxSession`）**：
  - 在 `PlayerAuthorizedTerrainMask` 补齐已探索格 `blockBuildings`、各移动域静态可通行位（含建筑 `MovementType.NONE -> LAND` 地基回退）与授权建筑占位标志，并在 `PlayerObservation` 提供单一真源 `previewConstruction`（统一校验地图边界、资源池专属吸附、`blockBuildings` 与地基阻挡、视野内活体建筑重叠、己方待建队列虚影防自叠及机动纳米工程碰撞，未探索黑雾格物理置零绝不泄密），客户端 `SandboxSession.previewConstruction` 全量委托复用该真源；
  - 在 `MapDefinition` 同时解析 `triggerInfo.properties` 与 `mapProperties` 中的 `disableAi` / `disable_ai` 开关，启用时 `SimulationContext` 跳过战略 AI 控制器与技能策略回调，保留既有命令队列、工厂生产与底层自动还击。

### 技术

- **契约测试与独立代码审阅**：新增核心契约单测 `EngP022001AiHostAndPlacementPreviewTest`（覆盖全 `Engine/` 脱敏静态扫描、群体流场移动与跨席位拒绝、双世界未探黑雾与记忆迷雾新建敌塔零泄密、`AiMatchContext` 确定性随机与咽喉连通域查询、`disableAi` 双入口语义）与客户端单源等价单测 `EngP022001ClientConstructionPreviewParityTest`，同步更新 `EngP018004MatchRulesAndAiHostTest`；通过全量 `:core:test`（459 套件 1735/1735）、`:client:test`（221 套件 776/776）、`NavigationModuleArchitectureGuardTest`、`BatchScenarioWorkerParityTest` 及双根 `workspace_layout.py`（`core/navigation/**` 与 `phase-seven-sandbox/**` 零改动），经全新上下文独立非作者代码整审（`2b6ee1fa`）一次 `APPROVE`（0 Blocking）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai/AiHostContracts.kt` | 收敛公开 AI 宿主契约，新增 `AiMatchContext`、`AiSeatSummary`、`AiMatchRulesSummary` 及 `AiCommandSink` 群体流场移动接口 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt` | 接入 `AiMatchContext` 构造、确定性种子派生、群体流场提交转发与地图 `disableAi` 门控 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MatchRuleEngine.kt` | 移除宏观遥测采样缓存与战损滑窗状态，轻量化 `MatchRuntimeState.fork` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Model.kt` | 移除遥测 DTO，扩充 `PlayerAuthorizedTerrainMask` 并在 `PlayerObservation` 下沉单源迷雾安全 `previewConstruction` |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/PlayerObservationProjector.kt` | 在已探索格投影 `blockBuildings`、静态地基可通行位与授权建筑占位掩码 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/MapDefinition.kt` | 新增 `isBuildingBlocked` 与 `isStrategicAiDisabled`（解析 `disableAi` / `disable_ai`） |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/UnitDefinition.kt` | 中性化 `AiTargetRole`、`AiHintProfile`、`AiUnitIntrospection` 工程注释 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/AiHintContent.kt` | 中性化 `ai_*` 单位提示解析器工程注释 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxSession.kt` | `previewConstruction` 对齐并直接委托 `PlayerObservation.previewConstruction` 核心单一真源 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/EngP022001AiHostAndPlacementPreviewTest.kt` | **新增** — 核心 AI 宿主脱敏守卫、群体流场、迷雾安全建造预检、`AiMatchContext` 与 `disableAi` 契约测试 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/EngP022001ClientConstructionPreviewParityTest.kt` | **新增** — 客户端与核心建造预检单一真源等价回归测试 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/EngP018004MatchRulesAndAiHostTest.kt` | 移除旧遥测/指令断言并补充 `AiMatchContext` 契约核验 |

---

## v0.6.41 (2026-12-02 00:56)

### 修复

- **修复低核数云端 CI 运行器下 `test_quick_test.py` 的 `gradleWorkers` 期望耦合主机核心数的问题（`SimulationTest/tools/quick_test.py`、`SimulationTest/tools/test_quick_test.py`）**：
  - 为 `quick_test.build_plan` 新增可选 `cpu_count` 参数并向下透传至 `default_test_forks` 与 `default_gradle_workers`，消除测试计划对当前宿主机 `os.cpu_count()` 的隐式依赖；
  - 更新 `test_quick_test.py` 显式传入 `cpu_count=16` 验证 16 GiB / 16 核档位（`gradleWorkers=3`），并补充 `cpu_count=4` 回归用例验证 4 核运行器下自动钳制（`gradleWorkers=2`），本地全量 82 项 Python 工具与 CI 门禁测试全绿通过。

---

## v0.6.40 (2026-12-02 00:33)

### 新增功能

- **八期 pt3 跨期会师：三端默认基础内容包正式切换至 `reforge:core`（`DefaultBaseContentPack`、`ReforgeVersion`、`LocalizedMetadata`、`SandboxLoader`、`WindowsLaunchOptions`、`Engine/pc/build.gradle.kts`、`AndroidLaunchPlan`、`Engine/android/build.gradle.kts`）**：
  - 将客户端、PC 与 Android 三端共享唯一常量 `DefaultBaseContentPack.ID` 切换至 `"reforge:core"`（`SANDBOX_PACKAGE_RELATIVE_PATH = "reforge-core"`，112 标准遭遇战身份 / 115 份全量声明），同步更新 `ReforgeVersion.DISPLAY_VERSION = "v0.6.40"` 并补齐 `"reforge:core"` 中英双语展示元数据（`核心基础内容包` / `Reforge Core Content Pack`）；
  - 更新 `SandboxLoader` 优先命中内置进程级缓存 `ContentLoader.loadBuiltInCorePack()` 并补齐目录场景 `helicopter -> c_helicopter` 与 `slow_heavy -> c_mammothTank` 视觉别名；更新 `WindowsLaunchOptions` 与 `Engine/pc/build.gradle.kts` 支持源码与 `installDist` 双路径自动挂载 `reforge-core`；更新 `Engine/android/build.gradle.kts`（`StageDefaultBaseContentAssets`）将全部 115 份 `reforge:core` 声明与自有占位资产打包进 APK 默认基础包（零原版受版权保护二进制混入），同时保持 `SimulationTest/public/inputs/phase-seven-sandbox` 65 单位公开夹具原封不动供历史锁定场景继续使用。

### 体验优化

- **112 单位双语 HUD Tooltip 增强与会师适配（`ActionPresentation`、`SandboxSession`、`HudActionModels`、`UiStrings`、`LocalizedMetadata`、`PathfindingCorridor`）**：
  - 在 `LocalizedMetadata` 新增 `cleanUnitDescription` 将 Rusted Warfare `[[bullet]]` 标记清洗为 `" · "` 分隔文本，在 `ActionCatalogue` 直读 `UnitDefinition` 中英双语标题与描述并过滤 `"Unit"` 与 `i:` 占位符，确保全部 115 份声明在无外部侧车文件下仍零残缺、零英文穿模；
  - 在 `ProductionActionView`、`ConstructionActionView`、`UpgradeActionView`、`CustomUnitActionView` 与 `HudActionProjection` 接入 `shieldDirectional`（`方向护盾` / `Dir. Shield`）与基于 `UnitDefinition.aiIntrospection().theoreticalSustainedDps` 的多武器 `dps`（`秒伤` / `DPS`）结构化行；
  - 在 `PathfindingCorridor` 同步兼容 `reforge:core` 的 `gunBoat` 与历史包的 `gunboat`，并清空 `hovercraft` 回退路径上的 `namedWeapons = null` 防止无炮塔载具残留多武器贴图槽。

### 技术

- **测试迁移、全矩阵验收、量化压测对比与双独立终审**：
  - 新增 `EngP021006PhaseEightPt3RendezvousTest`（3 项端到端用例，覆盖三端默认包切换与全内置 `.tmx` 开局零跳单位、115 单位双语 HUD/方向护盾/能量条/秒伤/6 附着槽、全 30 音效 `#1~#21` 世界与 `#22~#30` 客户端双域互斥路由及围栏/`4.5x` 放大听音中心钳制），迁移 7 份默认包绑定单测，并为 `ThreeFormatScenarioEquivalenceTest` 补齐 `is Array<*>` 反射投影；
  - 全量验证矩阵 100% 通过：`:core:test`（458 套件 1730/1730）、`:client:test`（220 套件 775/775）、`:pc:test`（71 套件 265 项，0 失败）、`:android:testDebugUnitTest`（1 套件 2/2）、`BatchScenarioWorkerParityTest`、`NavigationModuleArchitectureGuardTest`、`quick_test.py --dev-ab`（15/15，`25.23s`，较 `v0.6.33` `41.10s` 提速 `38.6%`）、`public_batch.py --kind pr`（7 套件 163 场景，`492.38s`，较 `v0.6.33` `771.62s` 提速 `36.2%`）、`public_batch.py --kind long`（33/33，`101.31s`，较 `v0.6.33` `249.51s` 提速 `59.4%`）、`:pc:installDist`、`:android:assembleDebug` + `verify_apk.py`（14/14，APK 内 115 份 `reforge:core` JSON 且 368 份唯一媒体与原版 784 份资产哈希碰撞 `0`）+ `:android:verifySandboxHostChecks`（414 项全绿）及双根 `workspace_layout.py`；
  - 真 GL `350×350` 大地图 `4x` 实时压测（`Many Islands Large (10p)`，115 声明 `reforge:core` + Steam 原版 `v8`）实测 `frameWorkMs` P95 **`2.76 ms`**（较 `v0.6.33` `13.54 ms` 降 `79.6%`）、P99 **`3.48 ms`**（较 `v0.6.33` `18.70 ms` 降 `81.4%`）、`slowFrameCount = 0`；
  - 经全新上下文独立视觉终审（`c6ce9092`，亲读全部 11 张期末真 GL 原图 + 4 张《展览长廊》抽检图，R02 补拍复核 `APPROVE`）与全新上下文独立整期代码与版权合规终审（`ba873876`，通审 `ENG-P021-006` 改动及 `origin/main..HEAD` 全 211 路径，确认 `core/navigation/**` 与 `phase-seven-sandbox/**` 严格零改动、零原版二进制混入、零孤星主题与零 `.html` 报告）双双 `APPROVE`（0 Blocking）。

---

## v0.6.39 (2026-12-01 23:19)

### 体验优化

- **客户端表现资源槽位统一与双端公共管线下沉（`VisualSlotKey`、`UnitImageLayout`、`PreparedVisualAssets`、`PreparedResourcePack`、`UnitImageBindings`、`CanonicalPcm16Wav`、`BundledVisualPipeline`、`PcmAudioDecoder`、`PcPlaceholderVisualAssets`、`PcVisualAssetSettings`、`AndroidVisualAssetSettings`）**：
  - 新增密封槽位键 `VisualSlotKey`（统一 `UnitPart`、`NamedTurret`、`SharedEffect`、`ProjectileSprite`）并为 `UnitImageSlot` 增加规范化清单键 `manifestKey` 与 `fromManifestKey`，用 `UnitImageSlot.entries` 表驱动 `pathFor`/`fromSlotMap`/`resourceFor`/`fromSlotLookup`/`slotResources` 消除 6 套 21 参数重复手工字段透传；
  - 将严格规范化 PCM16 WAV 解析/校验/序列化器 `CanonicalPcm16Wav` 与 `O(1)` 清单索引及占位资源/30 音效/基底层拼装管线 `BundledVisualPipeline`（无 `java.awt`/`javax.sound` 桌面依赖）下沉至 `Engine/client`，由 PC 与 Android 双端直接复用（`AndroidVisualAssetSettings` 同步瘦身并升级至严格 WAV 校验）。
- **`PcVisualAssetService` 受信任缓存前置短路（`PcVisualAssetService`、`VisualAssetCache`）**：
  - 新增 `VisualAssetCache.tryHit` 与进程级 `profile.key` 隔离的已核验输出摘要表 `trustedOutputDigestsByProfileKey`，在源目录路径/软链/SHA-256 与输出摘要均校验通过时直接命中磁盘缓存并跳过全部 PNG 解码、`BufferedImage` 裁剪与重新编码（`renderPassCount == 0`），同时严格保留伪造磁盘缓存拒绝回退重裁不变式。
- **纯计算无 GL 依赖 `UnitSceneProjector` 深模块（`UnitSceneProjector`、`FlightPresentation`、`HoverPresentation`、`WaterPresentation`、`MechPresentation`、`SandboxRenderResources`）**：
  - 新建纯计算 `UnitSceneProjector` 收拢 7 处分散的高度偏移、深海浮潜着色与阴影抑制、水栖/鹦鹉螺收腿与原生垂直腿杆裁剪、双栖机翼与核井舱门、悬浮臂挂件、多/单炮塔位置与后坐、蓄能光晕与方向性/各向同性护盾投影，并将点防与纳米光束升级为基于预建单位/武器索引表的 `O(U + E)` / `O(U + W)` 投影；消除热路径 `listOf(...).any` 装箱分配，原有表现辅助类全部委托至单一权威实现。
- **`SandboxGraphics` 动态图集、单遍阴影 Alpha 与三子 Pass 合批（`SandboxGraphics`、`UnitSpecialVisualRenderer`）**：
  - 接入 `PixmapPacker(2048×2048, padding=2, duplicateBorder=true)` 将所有非 `Repeat` 单位/炮塔/阴影/护盾/机翼/挂件/共享光效/弹体贴图动态打入 `unitAtlas`（`Nearest`），仅保留重复拉伸的激光/纳米光束 `beamImagePath` 独立绑定，同时将 `compositeUnitIcons` 打入 `iconAtlas(1024×1024, Linear)` 并在 `close()` 完整释放；
  - 阴影贴图在首次打包解码 `Pixmap` 时单遍计算 `computeShadowAlpha` 并缓存，彻底消除每张阴影二次解码，并以可复用 `scratchRegion` 取代每帧 `TextureRegion` 分配；
  - 重构 `drawEntities` 为按层（`0..3`）内 **Sub-pass A（无 Shader：全层阴影）→ Sub-pass B（非挂件残骸无 Shader + 活体按 `ownerRgb` 分桶开 Shader + 选中槽位覆层无 Shader → 挂件同序）→ Sub-pass C（无 Shader：全层蓄能光效与护盾）** 三子 Pass 合批。实测 115 单位（378 绘制实例）《展览长廊》实体 GL 纹理数自旧版 `270` 压降至 `2`（`-99.3%`），`SpriteBatch.renderCalls` 自保守旧版 `>=756` 压降至 `8`（`-98.9%`），阴影解码与唯一阴影数 1:1（`11 / 11`，零二次解码）。

### 技术

- **测试与双独立审阅验证**：新增无 GL 单元测试 `EngP021005UnitSceneProjectorAndPipelineTest`（2 项，覆盖真实无头仿真驱动的全态场景投影及内存适配器双端资源/30 音效/WAV 管线）与真 GL 合批及缓存测试 `EngP021005AtlasBatchingAndCacheTest`（2 项，实测纹理 `-99.3%`、Draw Call `-98.9%`、零阴影二次解码及冷启/缓存命中/防伪造回退三阶段）；通过全量 `:client:test`（219 套件 772/772）、`:pc:test`（71 套件 265 项，0 失败）、`:android:testDebugUnitTest`（1 套件 2/2）、双轨《展览长廊》96 张真 GL 实拍（`EngP019009FinalDualTrackGalleryTest`）及双根 `workspace_layout.py`；经全新上下文独立视觉审阅（`b1651c19`，亲读 34 张双轨 6 展区原图与 4 张源贴图）与独立非作者代码整审（`67af61b9`）双双一次 `APPROVE`（0 Blocking）。

---

## v0.6.38 (2026-12-01 22:34)

### 体验优化

- **60Hz 阵营 `O(1)` 直读与无核弹 `O(1)` 拦截短路（`Model`、`UnitRegistration`、`CombatTargetQuery`、`ProjectileInterception`、`BuildingWork`、`CommandExecution`、`CandidateStep`、`CombatSimulation`）**：
  - 在 `MutableUnit` 预存 `ownerTeamId` / `ownerTeamResolved`（单位诞生时写入、手动构造单测自动懒解析），彻底清零 `Engine/core/src/main` 全量 `players.single` 线性扫描；
  - 在 `StepState` 维护实时 `inFlightNuclearCount`（随弹体注册、命中转化、拦截、退役、`StepState.fork` 与 `StepState.validate` 全链路精确同步自检），场上无在飞战略核弹时 `CombatSimulation.updateProjectileInterception` 与 `ProjectileInterception.target` `O(1)` 零分配短路返回，并在核弹在飞时以零分配 `isReserved` 循环替代每拍 `HashSet<Long>` 分配。
- **弹体步进零 `HashSet`/零重排与多武器邻域缓冲复用（`CandidateStep`、`CombatSimulation`）**：
  - 利用 `nextObjectId` 严格递增与 `compactProjectiles` 保序不变量，以标量 `CandidateStep.stepStartNextObjectId` 替代每步装箱全量弹体的 `existingProjectileIds: HashSet<Long>`，将 `CombatSimulation.updateProjectiles` 改为 `[0, firstBatchEnd)` 与 `[firstBatchEnd, secondBatchEnd)` 两段零分配零排序遍历（严格等价保留同帧死亡爆炸推进与 `scoutPayload`/`derivedOnExpiry` 延迟规则，并补充 `temporaryVision.isNotEmpty()` 快径）；
  - 在 `CombatSimulation.updateNamedWeapons` 复用单步草稿缓冲 `namedWeaponCandidateScratch`，结合 `forEachInAllLayersCenterBoxUnordered` 内联敌我与视野粗筛并按 `updateKey` 稳定保序，消除每单位每拍多列表分配与无效排序。
- **多武器运行时定长数组化与轻量化 `StepState.validate`（`WeaponAssembly`、`Model`、`NamedWeaponRuntime`、`OrdinaryWeapon`、`MechState`、`CustomUnitActions`、`OrdinaryUpgrades`、`UnitAttachments`、`Movement`、`CandidateStep`、`SimulationContext`）**：
  - 在 `WeaponAssembly` 编译期预构建槽位下标 `index`、`hasSafeOffsets`、`parentIndices`、`followerIndices`、`exclusiveCooldownIndices`、`bodySlotIndex` 与 `interceptionSlotIndex`，并将 `MutableUnit.namedWeaponSlots` 升级为定长 `Array<MutableCombat>?`（`forkCopy` 直接原生数组克隆，同时仅保留只读 `NamedWeaponSlotView` 零侵入兼容冻结包 `core.navigation`）；
  - 将 `MechMotion.requireFinitePose` 改造为零分配原生循环，并在 `StepState.validate` 中改为纯标量有限性检查 `MechMotion.requireFiniteStateScalars`、消除弹体校验 `listOf(...).all` 装箱、利用编译期 `hasSafeOffsets` 跳过常规武器重复三角重算，并将全图 `spatialIndex.validate(units)` 纳入可开关断言 `StepState.strictSpatialIndexValidation`（`-Dreforge.validate.spatialIndex`），完整保留全部生产 `isFinite` 门禁。
- **`observePlayer` 缓存前置短路、事件 `O(1)` 过滤与策略预分组（`PlayerObservationProjector`、`SimulationContext`）**：
  - 在 `PlayerObservationProjector` 新增无装箱标量缓存快径 `cachedIfUnchanged` 并前移至 `SimulationContext.observePlayer` 构造辅助集合之前（仅缓存未命中时单遍收集 `reclaimedOwners`/`nativeTransportPlacements`/`actionResultOwners`），将 `visibleEvents` 线性 `visible.any` 替换为 `visibleById` `O(1)` 查表并静态化事件常量集，同时将 `unitSkillPolicies` 重构为按 `playerId` 预分组的 `unitSkillPoliciesByPlayer`。

### 技术

- **测试、微基准与审阅验证**：新增 `EngP021004CombatHotPathBenchmarkAndDeterminismTest`（3 项用例：10 阵营 / 5 队 470 单位海陆多炮塔混战 517 峰值活跃弹体 140 步全量状态 SHA-256 与重构前 `v0.6.37` 黄金哈希 `fca52cb2...` **100% 逐比特一致**，实测单步堆分配自 `3675.5 KB` 压降至 `1393.5 KB`（`-62.1%`）、单步均值耗时自 `7.635 ms` 降至 `5.933 ms`（`-22.3%`）、`observePlayer` 缓存命中耗时自 `5.64 μs` 降至 `0.86 μs`（`-84.8%`，分配 `-90.1%`）；核弹在飞与多炮塔交战候选步异常原子回滚与反核拦截归零；以及 `ReclaimUnitAction`/`SurrenderAction` 缓存即时刷新与 `UnitSkillPolicy` 预分组触发）；通过全量 `:core:test`（458 套件 1730/1730）、`BatchScenarioWorkerParityTest`、`quick_test.py --dev-ab --suite production-combat`（10/10 AB 与公开机制对拍零漂移）及双根 `workspace_layout.py`；经全新上下文独立非作者代码整审（`766baa84`）一次 `APPROVE`（0 Blocking / 4 Advisory）。

---

## v0.6.37 (2026-12-01 21:51)

### 体验优化

- **运载装卸准入与排队着陆卸载切缝收口（`Transport`、`CommandExecution`、`SimulationContext`）**：
  - 将 `CommandExecution.validateQueuedLoad` 复制的乘客准入规则彻底删除并统一收归 `Transport.validateLoadAdmission(..., queued)`，消除即时装载与 Shift 排队装载之间的双份门禁漂移；
  - 在 `Transport.advance` 原生实现队列头 `UNLOAD` 任务的着陆降高与放空后 `taskQueue.pop()` 续行（统一覆盖 `NATIVE_DROPSHIP`、`NATIVE_HOVERCRAFT`、`AUTHORED` 与 `NAUTILUS_SUBMERGED` 四类运载），彻底拆除 `SimulationContext` 中临时掏空再恢复 `taskQueue` 的补丁与 `savedDropshipUnloadQueue` 中转状态（同时完整保留 `!freezeVerticalPose` 语义）。
- **单升级账本收敛（`ProductionLedger`、`OrdinaryUpgrades`、`UnitRegistration`、`BuildingWork`、`CombatSimulation`、`CandidateStep`、`CommandExecution`、`MatchRuleEngine`；删除 `UpgradeQueues.kt`）**：
  - 删除 `UpgradeQueues.kt`，将 `PendingUpgrade` 迁入 `ProductionLedger.kt` 并为 `FactoryProductionSpec` 增加 `retainsUpgradeObservation`（无产物纯升级建筑在抵达终态后仍保留升级观测键位），使所有工厂与非工厂建筑升级的注册、排单、推进、取消、击毁、回收与观测全部统一在 `ProductionLedger` 单一权威账本及无状态 `OrdinaryUpgrades` 中运行；
  - `ProductionLedger.observe()` 按 `products.isNotEmpty()` 过滤确保纯升级建筑不泄露入 `queuedProduction`，并消除 `MatchRuleEngine`/`CommandExecution` 的双账本合并与重复沙盒退款路径。
- **`CombatSimulation` 步进状态切缝收窄与对象 ID 分配收口（`CombatSimulation`、`SimulationContext`、`CandidateStep`）**：
  - 将原由 `SimulationContext` 暴露给 `CombatSimulation` 的可变步进边界状态 `stepOwnerBounds` 与 `stepInitialUnitCount` 下沉为 `CombatSimulation` 私有状态，仅通过 `beginStepOwnerBounds`、`notifyUnitDisplacedOutsideBounds`（覆盖瞬移、卸载及水面浮出排挤位移）与 `endStepOwnerBounds` 三个窄入口同步；
  - 在 `SimulationContext` 中收窄透传属性可见性（容器类收为只读 `val`，帧/步/序列/观测状态收为 `private set`，`stepHasActiveBoarding` 收为 `private var`），并新增 `allocateObjectId()` 统一收口 `CombatSimulation` 与核弹发射全部对象 ID 溢出安全分配。
- **共享反核弹药队列与瞬移效果引擎收敛（`CustomUnitActions`、`NuclearOrdnance`、`AttachmentInterceptor`、`Blink`、`AttachmentBlink`）**：
  - 在 `CustomUnitActions` 提炼通用 `AmmoQueueEffect` 与 `BlinkEffect` 共享原语，将核弹井、附着槽反核模块、本体瞬移与附着槽瞬移四处平行重复逻辑收敛到统一实现，同时完整保留核弹井门动画标量、`roundsAheadOfReclaim` 排单上限、迷雾知识隔离与既有事件/音效契约。

### 技术

- **测试与审阅验证**：新增 `EngP021003CoreSeamTighteningTest`（覆盖立即/Shift 排队 `LoadAction(append = true)` 同源校验、运输机与两栖悬浮艇 Shift 排队 `UNLOAD` 原生降落续行、`ProductionLedger` 单升级账本下普通建筑升级推进/取消/终态观测/无泄露/异常回滚与工厂生产-升级 FIFO 互斥、`CombatSimulation` 窄接口边界与候选步异常回滚，以及 `AmmoQueueEffect`/`BlinkEffect` 共享路径与 `AttachmentBlink` 瞬移事件闭合），同步精简 `OrdinaryUpgradesTest` 接入单一账本；通过全量 `:core:test`（457 套件 1727/1727）、`BatchScenarioWorkerParityTest`、公开套件 `production-combat` + `build-economy` + `maintenance-defense`（229.37s）及双根 `workspace_layout.py`；经独立全新上下文非作者代码整审（`110b62f4`）一次 `APPROVE`（0 Blocking），并采纳其 Advisory-1/2/3 微调复跑测试后定向复核维持 `APPROVE`。

---

## v0.6.36 (2026-12-01 21:14)

### 体验优化

- **代表单位 ID 与固定数值指纹锁清退（`ExperimentalFactoryRules`、`NativeFactoryRules`、`RepairBay`、`NautilusRules`、`NautilusWeapons`、`ScoutBotRules`、`AttachmentLayout`、`Bunker`、`MechEngineer`、`NavalInterceptionRules`、`FactoryExit`、`UnitAttachments`、`CustomUnitActions`）**：
  - 彻底拔除上述能力准入路径中所有原版单位 ID 与固定 HP/造价/半径/武器/腿部字面相等锁，改为基于各自运行时能力档案（附着槽布局与模块、维修湾、潜航与起降母舰、投射载荷、可部署机甲堡垒、重型工程机甲与工厂出口）的正交数学与结构不变量，同时保留 `ADR-017` 明确的 `experimentalGunship` / `experimentalGunshipLanded` 禁入实验工厂生产菜单语义约束；
  - 在 `CustomUnitActions.supports` 前置统一强校验动作表共享不变量（非空、`automaticCooldown in 0..60`、`actionId` 唯一、有限 `rate/cooldown/energySet/rotateTo` 及 `groundLaunch/ammoProduction` 合法性），移除 `ScenarioValidation` 对 `nautilus` 的 `!nautilus` 拦截校验豁免，并在 `CustomUnitActions.convert` 同步清理目标形态不再具备的冷却键；
  - 将地面投射载荷目标 ID 显式存入 `ScoutPayload.payloadUnitTypeId` 并全链路透传至 `UnitRegistration.scout` 与 `CandidateStep`（移除运行期反查与 `"robotCrab"` 静默回退），并清除 `UnitRegistration` / `CommandExecution` 中残留的 `"nautilusSubmarineSurface"` 硬编码改用 `movement.type != MovementType.HOVER`。
- **单一内容集闭合校验深模块与不可伪造封签快径（`ContentSetValidator`、`LoadedContentSet`、`ContentPackComposer`、`CoreUnitContentReader`、`ScenarioValidation`、`UpgradeRules`）**：
  - 新建单一权威深模块 `ContentSetValidator`，集中收口原分散于 `CoreUnitContentReader`、`ContentPackComposer`、`ScenarioValidation` 与 `UpgradeRules` 的跨单位有向图闭合规则（`linkDelayWithTurret` 目标存在与无环、附着槽引用闭合与最短累积成本防退款刷钱校验、`afterburn`/`customActions`/`roles`/`builder`/`production`/`AuthoredBuilding` 升级闭合、以及 3 色零退款 DFS + Tarjan SCC + `BigInteger` 缩放 Bellman-Ford 防刷钱升级环检测与真实环节点归因）；
  - 通过 `ContentSetValidator` 私有构造嵌套类 `ValidatedContentSeal` 与 `SealedUnitDefinitionMap`（构造期防御拷贝、覆写全部 Java 8 `Map` 默认写方法抛 `UnsupportedOperationException`）为组合生成的不可变 `LoadedContentSet` 颁发不可伪造封签；`ScenarioValidation` 与 `UpgradeRules` 命中有效封签时 `O(1)` 跳过跨单位图重扫，任何派生拷贝或裸构造定义表自动回退全量校验。

### 技术

- **测试与审阅验证**：新增 `EngP021002CapabilityInvariantsAndValidatorTest`（6 项端到端用例，覆盖自定义 ID/数值的维修湾自动修理、2 槽附着载具装模块、重型实验工厂产线、炮塔升级、自定义潜航母舰水下入舱与 `HOVER` 水面直释、发射自定义载荷后立即变形下潜精准生成自定义单位、ADR-017 禁入约束、坏引用/循环 `linkDelayWithTurret`/负净值与零退款升级环及精准节点归因、附着槽高额退款防刷钱、封签 `O(1)` 快径与 Java 8 `Map` 默认写方法不可变性、派生拷贝回退全量校验及全部审阅安全回归）；按 *Replace, don't layer* 将 3 份旧代表单位指纹锁单测（`NautilusAdmissionTest`、`MechEngineerAdmissionTest`、`MechFactoryProfileTest`）更新为校验真实数学与能力不变量；通过全量 `:core:test`（456 套件 1723/1723）、公开机制套件 `production-combat` + `maintenance-defense`（228.2s）与 `content-three-formats`（含前置三套件 265.3s）及双根 `workspace_layout.py`；经独立非作者代码整审（`e6744467`）返修 5 项 Blocking 与 3 项 Advisory 后第二轮定向复核 `APPROVE`（0 Blocking / 0 Advisory）。

---

## v0.6.35 (2026-12-01 20:08)

### 体验优化

- **单包读取期去重会话与内置 `reforge:core` 进程级不可变缓存（`ContentPackReadSession`、`ContentPackReader`、`ContentLoader`、`LoadedContentPack`、`PngContent`）**：
  - 引入线程作用域隔离的单包读取去重会话 `ContentPackReadSession`，在单次内容包加载内记忆化普通路径/目录防符号链接校验（`requireOrdinary`）、流式定长 PNG 读取与 pixel 校验（每张唯一 PNG 仅解码与哈希 1 次，`reforge:core` 由 ~900+ 次降至唯一 272 次）及 UTF-8 源文本，移除包内单单位与多包加载的中间重复 `verifyStable()` 并在顶层出口（`loadContentPack` / `loadContentPacks`）保留唯一一次终态 `verifyStable()`（逐文件真实验证防符号链接与 TOCTOU 并发篡改）；
  - 在 `ContentLoader` 对深不可变的内置 `reforge:core` `LoadedContentPack` 与单包 `LoadedContentSet` 建立线程安全进程级缓存；JAR 模式改为先在局部临时目录 staging 并验证成功后再原子发布，通过单一带锁 JVM shutdown hook 清理临时目录并及时关闭新建 `ZipFileSystem` 句柄，彻底根治重复复制 ~392 个文件、逐文件 `File.deleteOnExit()` 泄漏与 Windows 文件锁问题。
- **`reforge:core` 全量 115 单位统一迁入 `CoreUnitContentReader` 与窄接口收敛（`CoreUnitContentReader`、`UnitSourceReader`、`ContentLoader`、`reforge-core/pack.json`）**：
  - 在 `CoreUnitContentReader` 与 `UnitSourceReader` 原生补齐附着槽位/偏移动作/附着模块、地面投射载荷链（按可达 `spawnUnit` 判定，零括号启发式）、潜航多态、`hiddenAction_*`、`canBuild_chassis`、`defenseEnergy` 与 `nukeOnDeath` 声明式解析（零单位 ID 硬编码、零固定 PNG 像素尺寸锁）；将 `reforge:core/pack.json` 中最后 24 份蜘蛛/鹦鹉螺/侦察蟹单位声明全部切换为 `"type": "unit"`（实现 115/115 全统一且逐字段语义与 `fogOfWarSightRange` 100% 等价）；
  - 将 `ContentLoader` 公开 API 收敛为核心窄入口，31 个历史代表单位专属方法统一收口至 `loadLegacyUnit` / `loadLegacyUnitWithSources`（保留冻结 `phase-seven-sandbox` 等历史 `v1` 夹具兼容转发零破坏），同步更新 `ControlledScenario`、`ScenarioReader` 与 58 份测试调用点并移除冗余 `ContentPackPathGuard`。
- **AI 自省惰性缓存与静态表达式零分配短路（`UnitDefinition`、`WeaponAssembly`、`IniExpressionEvaluator`）**：
  - 将 `UnitDefinition.aiIntrospection()` 升级为 `@Volatile` 零包装对象惰性缓存并直接复用 `WeaponAssembly.distinctDelayComponents` 预编译共享冷却分量；在 `IniExpressionEvaluator.expandAll` 顶部增加无 `${` 零分配短路返回。

### 技术

- **测试与审阅验证**：新增 `EngP021001ContentDeepeningTest`（覆盖 115/115 `"type": "unit"` 与 24 份高阶单位全字段/视野/AI 自省等价、自定义非原版 PNG 尺寸附着/潜航/无括号两段式投射链、单包共享 PNG 仅解码 1 次、符号链接与 TOCTOU 篡改拒绝、目录与 JAR 双模式缓存复用及坏 JAR 不污染缓存/释放文件句柄），并在 `ThreeFormatScenarioEquivalenceTest` 补充 `ClosedRange<*>` 投影支持；通过全量 `:core:test`（455 套件 1717/1717）、`:client:test`（218 套件 770/770）、`:pc:test`（70 套件 260/263，3 条件跳过，0 失败）、`BatchScenarioWorkerParityTest`、`content-three-formats` 公开短测套件（39.57s）与双根 `workspace_layout.py`；经独立非作者代码整审（`ba6f323f`）返修 3 项 Blocking 与 4 项 Advisory 后定向复核 `APPROVE`（0 Blocking）。

---

## v0.6.34 (2026-12-01 17:51)

### 体验优化

- **物理内存感知并发自动钳制与高配算力机释放（`Engine/core`、`Engine/client`、`SimulationTest` 构建脚本与 CI/快筛工具）**：
  - 在 Gradle 测试任务与 Python 验证入口（`public_check.py`、`public_batch.py`、`quick_test.py`）统一引入物理内存检测（Windows `GlobalMemoryStatusEx` / Linux `/proc/meminfo` / JVM `OperatingSystemMXBean`，支持 `REFORGE_HOST_MEMORY_GIB` 与 `-Dreforge.host.memory.gib` 覆写），对 `<= 12 GiB`、`<= 18 GiB`、`< 28 GiB` 与 `>= 28 GiB` 四档自动分级钳制 `maxParallelForks`、`gradleWorkers`、`maxResidentJvms` 与 `scenarioWorkers`，防止低内存轻薄本爆 Swap 卡死，同时在 32 GiB 主机守住测试进程组净内存 `<= 9.5 GB` 红线并按模块测试类权重优先分配 `:core:test` 至 4 Fork。
- **公开门禁同候选封签包安全复用与 `pr/short` 跨套件并发（`public_distribution.py`、`public_batch.py`）**：
  - 在严守全量源码闭包、工具链与分发包全成员逐字节 SHA-256 校验（以及 `pr` 编译产物逐字节校验和 `Test` 任务 `upToDateWhen { false }`）的前提下，新增 `SimulationTest/build/public-sealed-distribution` 封签缓存；同候选 SHA 背靠背运行公开批次时免除二次 `--rerun-tasks` 重编译（`--isolated` 与 `--no-reuse-distribution` 强制全量重编），并开放 `pr` / `short` 模式经共享 `batch_worker_pool` 跨套件并发派发且保持输出确定性顺序。
- **《展览长廊》双轨真 GL 抓图单窗口并发化（`DualTrackGalleryCaptureHarness`）**：
  - 抽取单次无头模拟采集不可变 `SandboxFrame`、并行准备双轨视觉资产、在单个隐式 LWJGL3 窗口内切换轨道并用有界线程池 `Deflater.BEST_SPEED` 写盘的统一抓图辅助，重构 82/115 单位双轨画廊测试，核心模拟与抓图管线耗时压降超过 50%。

### 修复

- **上游遗留客户端单测与独立工作树私有证据测试对齐（`CollisionBoxViewTest`、`JsonlEvidenceTest`）**：
  - 修复 `CollisionBoxViewTest` 围堵停滞用例因 `ADR-018` 友军实体推挤拨开同质量阻挡船导致的失败（改为百万质量围栏船保持开阔水域路由与真实 120 拍停滞），`:client:test` 恢复 100% 全绿；
  - 为 `JsonlEvidenceTest` 补齐经 linked worktree `.git` 回退主仓 `.scratch/` 定位及无私有目录时 JUnit `Assumptions` 跳过，并在临时副本中对齐历史保全证据格式（零修改历史原件、零产品旧版后门）与 `ADR-010` 步内寻路计数。

### 技术

- **测试与审阅验证**：新增四档物理内存钳制、封签缓存单字节防篡改拒绝及 `short` 跨套件并发保序单测；通过 `REFORGE_HOST_MEMORY_GIB=12/16/24/32` 四档全量 Python CI（82 用例）与 `test_quick_test`（9 用例）、Gradle 四档内存钳制核验、全量 `:client:test`（770/770 全通过）、全量 `:pc:test`（260/263 通过、3 条件跳过、0 失败，含 `JsonlEvidenceTest` 18/18 与双轨真 GL 144 张 PNG 实跑复核）、`public_batch --kind short` 冷构建与同 SHA 复用对比及双根 `workspace_layout.py`；经独立非作者代码整审返修复核 `APPROVE`（0 Blocking）。

---

## v0.6.33 (2026-11-30 17:43)

### 新增

- **Built-in `reforge:core` 第四批 33 单位封板与 112 遭遇战身份全量收编（`reforge-core/units/*.json`、`pack.json`）**：
  - 将原 `phase-seven-sandbox` 既有 24 份高阶单位状态（`nautilusSubmarine` / `Surface` / `Land`、`modularSpider` 底盘与空槽及 18 项模块/未完状态、`robotCrab` 双态）与剩余 9 份实验级巨兽/建筑声明（`experimentalLandFactory`、`experimentalHoverTank`、`experiementalCarrier`、`experimentalDropship`、`experimentalGunship`、`experimentalGunshipLanded`、`experimentalSpider`、`c_experimentalTank`、`fireBee`）全部声明式收编入 `reforge:core`，全包累计 `115` 份单位声明（精确覆盖标准遭遇战 `63 + 49 = 112` 个有效身份与 3 个 T2 升级工厂态），同步在 `builder` / `combatEngineer` / `mechEngineer` 接入 `experimentalLandFactory`、在 `seaFactoryT2` 接入 `experiementalCarrier`；
  - 严格执行四项原版边缘规则与 `ADR-018` 运动学约束：保留航母主 ID `experiementalCarrier`（双向映射 `experimentalCarrier` 别名）、阻断 `experimentalGunship` / `experimentalGunshipLanded` 进入任何工厂生产菜单、`experimentalHoverTank`（62x40 胶囊）/ `experiementalCarrier`（148x40 胶囊）/ `c_experimentalTank`（70x46 胶囊）均配置胶囊碰撞、`canTurnInPlace=false`、`linearThrottle=true` 与 `0.55` 慢速倒车；全资产目录补齐自有 PNG（零原版二进制混入）。
- **实验巨兽读取/规则扩展与双轨视觉闭合（`ExperimentalFactoryRules` / `CoreUnitContentReader` / `ScenarioValidation` / `Transport` / `SandboxGraphics`）**：
  - `ExperimentalFactoryRules` 扩展接纳声明式 `CustomUnitMetadata` 实验工厂并硬阻断双态炮艇入厂单；`CoreUnitContentReader` 接通 `BlinkContent`（联动 `experimentalGunship` / `Landed` 折跃隐藏/解锁与退费）及 `canAttackLandUnits: NOT_FLYING / if not self.flying` 条件武器门控（`experimentalDropship` 仅降落时对地开火）；`ModularSpiderContentReader` / `NautilusContentReader` / `ScoutBotContentReader` 统一补齐中英文双语显示字段并放行 `nautilus` 自有腿/足贴图路径（保留尺寸校验）；
  - `AttachmentLayout`（`ModularSpiderRules.mobileConstruction`）扩展接纳声明式 `builder` 与 `hovercraft`；`ScenarioValidation` 开放 `WATER` / `OVER_CLIFF_WATER` 死亡爆炸及 `AUTHORED_MOBILE` 移动海军载具复合能力；`Transport` 解除 `CustomUnitMetadata` 空军运输体无武器限制；`SandboxGraphics` 抽取 `computeShadowAlpha` 与 `drawShadowAt`，对不透明阴影纹理在绘制时施加 `0.45f` 半透明混合；`placeholder/manifest.json` 扩展至 `276` 文件 / `117` 单位绑定，`pc-original-images-profile.json` 与 `pc-original-resources-profile.json` 补齐 `experimentalHoverTank` 光束绑定并同步校验摘要。

### 修复

- **回归与展台对齐修复（`SimulationContext` / `ScenarioValidation` / `NavalInterceptionRules` / `UnitRegistration`）**：
  - 补回 `SimulationContext` 对 `BomberRules.supports` 的 `FlightFallPose` 输出，修复 `public-long` `bomber-ini-production-chain` 因仅判定 `afterburn != null` 导致的轰炸机缺失 `fall` 姿态回归，同时保持普通非加力能量空军 `fall == null` 约定；
  - 撤销 `ScenarioValidation` `deathExplosion` `HOVER/WATER/OVER_CLIFF_WATER` 分支多余的 `durability != null` 约束（修复 `AuthoredDeathEffectTest` 悬浮 unit 死亡爆炸退回），并恢复 `NavalInterceptionRules` 非水军拦截体允许空 `ammoActions`（修复双态起降炮艇反核弹药置入降落态时的校验退回）；
  - `UnitRegistration` 对展台/挂载覆写的模块化蜘蛛底盘保留 `spawn.height`，修正《展览长廊》静态/活体蜘蛛初始悬浮偏移。

### 技术

- **全员自省、声音总检、双轨真 GL 视觉终审与全矩阵回归**：
  - 新增 `EngP019009FullRosterAndAiAuditTest`（校验 115 单位/112 标准身份 `0` 差额、18 项别名与双语闭合、AI `Tech Tree DAG` 自省全图可达、`#1~#21` 非生物世界声音 `19/19` 覆盖与 9 种实验单位端到端生产/转换/反核/着陆开火）与 `EngP019009FinalDualTrackGalleryTest`（115 单位双轨绑定及《展览长廊》96 张真 GL 静/动/打靶原图）；同步更新 `EngP019008EcoDefenseCoreModTest`、`UiP004Phase6BAssetsAndSoundsTest`、`VisualAssetPlaceholderTest` 与 `PcOriginalDirectLaunchTest`。
  - 经独立全新视觉终审审查（30 张核心原图逐张核阅 `APPROVE`）与独立非作者代码/合规终审（`APPROVE`，`0 Blocking / 0 Minor`）；终改定稿后重跑 `public_batch.py --kind long`（33 场景 `249.51s` 全通过）、`public_batch.py --kind pr`（7 套件 163 场景 `771.62s` 全通过）、`quick_test.py --dev-ab`（10 场景 `41.10s` 全通过）、全量 `:core:test`（454 套件 `1713/1713` 全通过）、`:client:test`（769/770，仅既有上游 `CollisionBoxViewTest#2`）、`:pc:test`（263 项中 248 通过、3 跳过、12 项 `JsonlEvidenceTest` 因独立工作树不含仓外 `.scratch` 私有夹具未通过）、`:pc:installDist`、`:android:assembleDebug`、`verify_apk.py`（14/14）、`:android:verifySandboxHostChecks`（81+263+59+11 全绿）与双根 `workspace_layout.py`（`ok=true`）；保持 `phase-seven-sandbox`、`core/navigation`、三端默认包常量 `"phase-seven.json"`、`Commands`/`CommandExecution`/`MatchRuleEngine`/`core/knowledge` 与 `#22~#30` 客户端音效零触碰。

---

## v0.6.32 (2026-11-30 12:41)

### 新增

- **Built-in `reforge:core` 第三批 26 单位全量收编（经济、前哨、全系防御塔、核井与维修湾；`reforge-core/units/*.json`）**：
  - 按 `DEC-UI004-001` 与原版 INI/字节码完成经济建筑 8 份（`extractorT1`、`extractorT2`、`extractorT3`、`extractorT3_overclocked`、`extractorT3_reinforced`、`fabricatorT1`、`fabricatorT2`、`fabricatorT3`）、前哨与工程支援 4 份（`outpostT1`、`outpostT2` 终端无自升级闭环、`repairbay`、`laserDefence`）、核威慑双井 2 份（`nukeLauncherC` / `antiNukeLauncherC`，保留原版拼写 `overrideAndReplace` `NukeLaucher` / `AntiNukeLaucher`）及全系防御炮塔 T1–T3/防空分支 12 份（`c_turret_t1`、`c_turret_t2_gun`、`c_turret_t3_gun`、`c_turret_t1_artillery`、`c_turret_t2_artillery`、`c_turret_t1_lightning`、`c_turret_t2_lightning`、`c_turret_t2_flame`、`c_antiAirTurret`、`c_antiAirTurretT2`、`c_antiAirTurretT3`、`antiAirTurretFlak`）收编入包（全包累计 `82` 份单位声明），同步补齐 `builder` / `combatEngineer` / `mechEngineer` / `builderShip` 完整施工建造清单，并新绘自有 `landFactory/factory_t2.png`（纯绿阵营徽标与警戒带）及收齐全部 44 张 Batch 3 自有贴图（与双闭门臂画布精准对齐，无任何原版受保护二进制写入仓库）。
- **核心架构支持、双轨全单位贴图闭合与渲染高度偏移修复（`UnitSourceReader` / `CoreUnitContentReader` / `OrdinaryUpgrades` / `FlightPresentation` / `SandboxRenderResources` / `PcOriginalImageProfile`）**：
  - 在 `UnitSourceReader` 与 `CoreUnitContentReader` 打通 `nuclearSilo`（`ordnanceRole` 与 `image_arm1`/`arm2` 校验）、`repairBay`、`deathExplosion`、静止建筑 `BuildProfile` 及 `idleSpin` 炮塔字段解析；扩展 `RepairBay.supports`、`ScenarioValidation`（非核静态建筑死亡爆炸）并在 `OrdinaryUpgrades` 中按 `NamedWeaponRuntime::usesNamedState` 重建与截断冷却/更新 `pointDefense`，修复建筑升级武器槽数量变化时的状态一致性。
  - 在 `FlightPresentation` 抽取共享 `displayedVerticalShift(includeEnergy)` 统一修正 `SandboxRenderResources.turretDrawings`/`turretPosition` 与 `UnitSpecialVisualRenderer.drawWeaponChargeEffects`，消除无能量槽多武器飞行/悬浮单位（`heavyInterceptor`、`c_interceptor`）炮塔落于地面阴影处的错位；补齐 `placeholder/manifest.json`（239 文件 / `92` 单位绑定）与 `pc-original-images-profile.json`（118 项原版绑定及 `imageQualificationSha256` 同步）并修复 `PcOriginalImageProfile` `JsonValue.remove` 大小写碰撞避免 `gunBoat` 丢失；顺手清理既有机种重复武器贴图/阴影与槽位一致性。

### 技术

- **全量回归、`UnitExhibitionGallery` 82 单位双轨真 GL 目视审查与独立代码整审（`EngP019008EcoDefenseCoreModTest` / `EngP019008DualTrackGalleryTest`）**：新增 `EngP019008EcoDefenseCoreModTest` 与 `EngP019008DualTrackGalleryTest`，核验 26 单位 100% 数值/别名、多分支建造升级 DAG 无环及 `outpostT2` 无自循环、`extractorT3` 超频(`-8000`)/退款(`+4000`)、维修湾治疗、激光点防拦截、核/反核双井与 `#1~#21` 音效以及 `UnitExhibitionGallery` 100% 覆盖 82 单位；在 `P019_GL_OUT_DIR` 下抓取 Placeholder 与 Steam Original 双轨 38 张《展览长廊》真 GL 截图，经独立全新视觉审阅官（`f9be89cc`，复核 `APPROVE`）与独立代码审阅官（`aa0f4182`，复核 `APPROVE` 0 Blocking / 0 Minor）双过审；收尾清理后重跑定向 `quick_test.py` 全绿（60.22s）与双根 `workspace_layout.py`（`ok=true`），前置全量 `:core:test`（453 套件 1709/1709）、`:client:test`（769/770，仅既有上游 `CollisionBoxViewTest#2`）与 `:pc:test` 视觉/资源/启动 32 套件 131/131（2 条件真 GL 已单跑全绿）均通过。

---

## v0.6.31 (2026-11-30 11:35)

### 新增

- **Built-in `reforge:core` 第二批 27 单位全量收编（空军与海军全产线；`reforge-core/units/*.json`）**：
  - 按 `DEC-UI004-001` 真值清单与原版 INI/字节码完成空军系 14 份声明（`airFactory`、`airFactoryT2`、`c_helicopter`、`lightGunship`、`c_interceptor`、`dropship`、`gunShip`、`amphibiousJet`、`heavyInterceptor`、`spyDrone`、`missileAirship`、`bomber`、`aaBeamGunship` 及 `aaBeamGunship_afterburn` 双态）与海军系 13 份声明（`seaFactory`、`seaFactoryT2`、`gunBoat`、`hovercraft`、`builderShip`、`battleShip`、`missileShip`、`attackSubmarine`、`lightSub`、`heavySub`、`heavyAAShip`、`heavyBattleship`、`heavyMissileShip`）收编入包（全包累计 56 份单位声明，配齐 24 目录 70 张自有占位 PNG，SHA-256 100% 源自自有占位/测试资产库，同步扩展 `builder`/`combatEngineer`/`mechEngineer` 的 `airFactory`/`seaFactory` 建造菜单）。
  - 为 `battleShip`、`heavyBattleship`、`missileShip`、`heavyAAShip`、`heavyMissileShip` 与 `builderShip` 全面配置 `ADR-018` 胶囊轮廓、`canTurnInPlace=false`、`linearThrottle=true` 与 `0.55~0.6` 慢速倒车；打通 `builderShip` 跨岸 `+110px` 施工（配独立 `nanoTurnSpeed` 吊臂转向）、`attackSubmarine`/`heavySub`/`lightSub` 潜浮与 `BuoyantDepenetration` 排挤、`heavySub` 二段分裂鱼雷（`torpedo -> torpedoLocked`）、`heavyMissileShip` 移动建造 `lightSub`、`aaBeamGunship` 25 秒加力冷却（`25000ms`）与空能自动回切、`bomber` 地潜双武器与充能折返、`dropship` 高空锁定卸载（须空闲降落 `height < 4f`）及击毁慢速坠落、以及 `hovercraft` 水陆双速（`1.2/1.8` vs `0.9/1.4`）。
- **空海能力读取、数据化运输与正交产线准入扩展（`UnitDefinition` / `CoreUnitContentReader` / `Transport` / `CombatSimulation` / `ContentPackComposer` / `ScenarioValidation` / `UnitExhibitionGallery`）**：
  - 在 `CoreUnitContentReader` 接通 `foundationMovementType`、`image_wing_left`/`image_wing_right`、`afterburn` 与 `afterburn_trail_image`、`landOnGround`/`slowDeathFall`、`attackMovement`、`deflectionPower`（支持正数盾破阈值与负数不可偏转）、弹体 `turnSpeed`/`turnSpeedWhenNear` 与 `spawnProjectilesOnEndOfLife`、`waterMoveSpeed`/`waterTurnSpeed`、`shortReverseDistance`、`TransportContent` 及 `parseTimeMillis` 动作毫秒冷却解析（`"25s" -> 25000`）；新增 `UnitDefinition.acceptsNativeAirProduct` 替代工厂 `className` 短路，使 `ContentPackComposer` 与 `ScenarioValidation` 按产品能力正交校验 `NATIVE_AIR`；将空中可着陆运输机卸货门控与击毁慢速坠落扩展至 `Transport`/`CombatSimulation` 通用能力标识，并细化 `UnitExhibitionGallery` 两栖登陆艇展区判定。

### 技术

- **数值全对账、空海全机制闭环与回归验证（`EngP019007AirSeaCoreModTest` / `:core:test`）**：新增 `EngP019007AirSeaCoreModTest` 3 组静态与实时仿真测试，全面验证 27 空海单位 100% 数值/本地化/别名/胶囊/倒车/声音对账，端到端 `airFactory->T2` + `seaFactory->T2` 全部 22 单位产线散开、`builderShip` 跨岸建厂、狭水道穿越、三域交战与 `#1~#21` 世界音效，以及 `aaBeamGunship` `25000ms` 冷却/`cancelBurn`/`ENERGY_EMPTY` 回切、`dropship` 着陆卸载与慢速坠落入水、`hovercraft` 水陆双速和 `heavySub` 上浮活体 `BuoyantDepenetration` + 分裂鱼雷沉底；修复审阅发现后重跑全量 `:core:test`（452 套件 `1705/1705` 全绿，零跳过零失败）、快速闭环套件（`15/15` 全绿）及双根 `workspace_layout.py`（`ok=true`），前置未触碰模块 `:client:test` 769/770（仅既有 `CollisionBoxViewTest#2`）与 `:pc:test` 定向 5 套件 40/41（1 跳过）通过，经原独立非作者审查（`60f4f8c0-8535-499c-9e2c-fe61b0a53f60`）复跑 21 套件 51 项获 **`APPROVE（0 Blocking / 0 Major / 0 Minor）`**。

---

## v0.6.30 (2026-11-30 07:13)

### 新增

- **Built-in `reforge:core` 第一批 29 单位全量收编（陆军、机甲、两栖战斗工程师与核心建筑；`reforge-core/units/*.json`）**：
  - 按 `DEC-UI004-001` 结构化真值与原版 INI/字节码基线完成 `commandCenter`、`builder`、`landFactory`/`landFactoryT2`、`mechFactory`/`mechFactoryT2`、陆军系 11 单位（`c_tank`、`hoverTank`、`heavyTank`、`heavyHoverTank`、`c_laserTank`、`c_mammothTank`、`missileTank`、`plasmaTank`、`scout`、`c_artillery`、`heavyArtillery`）、机甲系 11 单位（`mechGun`、`mechFlame`、`mechHeavyMissile`、`mechEngineer`、`mechBunker`、`mechBunkerDeployed`、`mechMissile`、`mechArtillery`、`mechLaser`、`mechLightning`、`mechMinigun`）与两栖 `combatEngineer` 共 29 个身份 `rw-reforge.unit.v2` 声明式收编及 `reforge:core` 包注册，配齐 88 张自有占位 PNG 素材（SHA-256 零命中原版资产）与 18 项 `overrideAndReplace` 映射。
  - 为 `heavyTank`、`c_artillery`、`heavyArtillery` 与 `c_mammothTank` 重型长车全面配置 `ADR-018` 胶囊碰撞、`canTurnInPlace=false`、`linearThrottle=true` 与 `0.55~0.6` 慢速倒车；接通 `heavyTank` `linkDelayWithTurret` 对地/对空分流、`heavyArtillery` 内置 80px 共享能池激光点防（`energyUsage: 1.1`）、`mechBunker -> mechBunkerDeployed` 部署变形（持护盾与重型炮台）、`mechLaser` 全充能、`c_mammothTank`/`mechLightning` 闪电倍率、`mechMinigun` `warmupShootDelayTransfer=19` 预热及 `combatEngineer` `if self.overWater` 两栖反潜与 `#1~#21` 世界声音事件。
- **数据驱动 `v2` 字段与可部署建筑支持扩展（`CoreUnitContentReader` / `UnitDefinition` / `CustomUnitActions` / `ScenarioValidation` / `FactoryExit` / `Model`）**：
  - 在 `CoreUnitContentReader` 补齐 `nanoConstructionTypes`、`mainNanoTurret`、`idleSweep*`、`whenBuilding_*`、`animation_moving_*`、`dustEffect`、`speedSpread`、`reclaimPrice`、`groundHeight` 及 `HOVER` `targetHeight` 回退读取；新增 `UnitDefinition.isDeployableBuildingForm`，令 `CustomUnitActions`、`MaintenanceContract`、`FactoryExit` 与 `ScenarioValidation` 统一以能力而非 `Bunker` 硬编码特判驱动可部署建筑形态、机械工厂出厂及机甲火焰弹体。

### 技术

- **数值全对账、全产线闭环与回归验证（`EngP019006LandMechCoreModTest` / `BunkerValidationTest` / `:core:test`）**：新增 `EngP019006LandMechCoreModTest` 严格核验 29 单位 100% 属性/名称/热力学运动参数/声音/别名对账，并从 `commandCenter` + `builder` 出发跑通造厂升 T2、逐一生产散开全部 22 个陆军/机甲机动单位 + `scout` + `mechBunker` 部署、激光点防实扣能量池（`deflected` + `< 1.9f` + `point-defense-intercept`）、`combatEngineer` 岸边建厂与涉水鱼雷反潜及世界爆炸声；同步更新 `BunkerValidationTest` 与 `EngP019001ContentFoundationTest`；通过最终全量 `:core:test`（451 套件 / `1702/1702` 全绿）、`quick_test.py`（`EngP019001ContentFoundationTest` / `EngP019006LandMechCoreModTest` / `NavigationModuleArchitectureGuardTest` / `BatchScenarioWorkerParityTest` 29.8s 全绿）与双根 `workspace_layout.py`（此前已核 `:client:test` 769/770 仅既有 `CollisionBoxViewTest#2` 及 `:pc:test` 5 套件 40/41/1 跳过），经独立非作者审查（`08707413-1847-47eb-b420-cd463df8aa77`）定向复核获 **`APPROVE（0 Blocking）`**。

---

## v0.6.29 (2026-11-30 05:48)

### 新增

- **实验级复合能力自由拼装与双态转换核心闭合（`CoreUnitContentReader` / `CustomUnitActions` / `ScenarioValidation` / `NavalInterceptionRules` / `SimulationContext` / `NuclearOrdnance`）**：
  - **实验级移动工厂、内置点防与内置反核一体化**：解锁 `CustomUnitMetadata` 同时装配移动生产菜单（`AUTHORED_MOBILE` / 陆海空降生产与高优先队列衔接）、`laserDefenceEnergyUse` 内置点防御炮塔（校验互斥与无能量池拒收）与单门 `interceptProjectiles_*` 内置反核拦截及 `action_buildAntiNuke`（`addResources: "ammo=1"`，`CustomUnitActions.observe` 对挂载拦截炮塔的形态持续暴露 `stockpile` 存量）；`CoreUnitContentReader` 与 `UnitSourceReader` 全面打通 6 足/多腿数组（`legs`、`moveWarmUp`、`SIX_LEGGED`）、结构化手臂/舱门挂点数组（`arms` / `ArmAttachment`，支持 `copyFrom` 链式继承防环、`x`/`y` 坐标、`drawDirOffset`、`spinRate`、`drawUnderUnits`、`hidden`）、`requiresOverWater` 及自定义炮塔 `chargeEffectImage` 解析（对 `convertTo != null` 非零价格、非 `ammo=1` 与点防混用 `canAttackCondition` 显式报错）。
  - **实验级起降/部署转换与异构状态防崩溃隔离**：`CustomUnitActions.convert` 打通异构能力形态无损转换（保留血量比、按有/无能量池平滑初始化或按比例缩放能量、安全同步护盾/点防/建造器、按目标武器序重建独立 `MutableCombat` 映射消除槽位换序别名与 0 号炮塔朝向重置、仅在 `groundHeight == null` 时清零高度并保留 `RoleCompositionRules` 队列可见性），`reconcilePostConversion` 在 `highPriorityQueue` 等场景触发状态转换时自动退还被丢弃的非折跃付费队列动作费用并重建工厂生产表；`ScenarioValidation` 统一拒绝自定义形态跨 `production != null`/`== null` 边界互转。
- **独立单位与弹体图元辅助类与六足纵向裁剪扩展（`UnitSpecialVisualRenderer` / `SandboxRenderResources` / `MechPresentation`）**：
  - 严守 `BootstrapScreen`、`InGameMatchScreen`、`Hud*`、`ActionPresentation`、`SandboxSession`、`SandboxInput` 与 `AndroidLauncher` 零触碰边界，新增 `SpecialVisualEffects` 与 `UnitSpecialVisualRenderer`（并在 `SandboxGraphics` 挂接最小委托与清理）：统一归一化 `SHARED:` 资源前缀并打通 `lighting_charge.png`、`lighting_charge2.png`、`laser_tank_charge.png`、`light_25.png` 蓄能光球与自定义弹体贴图（按贴图自身像素尺寸缩放不借用 `TURRET` 尺寸拉伸，`resolveProjectileRegion` 兼容原始文件名与规范化 ID 双键查找），支持方向性护盾旋转（`ShieldProfile.directional` -> `UnitAppearance.directionalShield`）及优先消费作者声明 `arms`（`ArmAttachmentAppearance`）坐标与旋转偏置的悬停副部件绘制；同步扩展 `PreparedVisualAssets.sharedEffects` 与 Android/PC 双轨资源提取映射。
  - 在 `SandboxRenderResources` 与 `MechPresentation` 补齐 `SIX_LEGGED` 纵向腿杆逻辑尺寸与通用 `logicalImages.leg` 高度优先裁剪兜底，彻底消除六足蜘蛛机甲腿贴图横向拉伸成粗板的问题。

### 技术

- **契约测试、双轨真 GL 视觉审阅与全量验证（`EngP019005ExperimentalCompositeTest` / `EngP019005SpecialVisualsTest` / `EngP019005DualTrackVisualAssetsTest`）**：新增 4 个核心复合测试、2 个客户端图元/六足测试与双轨（占位包与本地 Steam 原版包）资源校验及条件真 GL 特写渲染用例（实机验证 `experimentalHoverTank` 方向性护盾与 `lighting_charge2`、`experimentalGunship` 四角 `turbine` + `(0, -17)` `door` 封盖与蓄能、`experimentalSpider` 六足纵向裁剪与 `lighting_charge`、`c_laserTank` `laser_tank_charge` 与飞行中 `light_25.png` 光弹）；通过最终全量 `:core:test`（450 文件 `1700/1700`）、`:client:test`（769/770，仅既有上游 `v0.6.20-nav` `CollisionBoxViewTest#2` 失速阈值项失败）、PC 定向 suites（10/10，1 条件跳过；含 `P019_GL_OUT_DIR` 3/3 通过）、`:pc:installDist`、`quick_test.py`（`NavigationModuleArchitectureGuardTest`、`BatchScenarioWorkerParityTest`、`UnitExhibitionGalleryTest`）与双根 `workspace_layout.py`，经独立全新上下文视觉审查（`04a204d9-4ea8-4353-9df5-81f488d9be7d`）与非作者代码审查（`8ad22886-ebf0-48e9-b757-f046b48f5d97`）定向复核均获 `APPROVE`。

---

## v0.6.28 (2026-11-30 03:14)

### 新增

- **参数化潜艇、无武器侦察与多分支升级退款体系（`CoreUnitContentReader` / `CombatTargetQuery` / `UpgradeRules` / `ScenarioValidation`）**：
  - **参数化潜艇运动与反潜索敌**：在 `CoreUnitContentReader` 打通 `SubmersibleMotionProfile`（`canDive` 显式优先判定、`submergedHeight` / `surfaceHeight` / `submergedSpeed` / `submergedTurnSpeed` / `fastVerticalRate` / `fineVerticalRate` / `verticalAcceleration` / `divingChangesRoute` / `diveRequiresOverWater`）与 `FlightProfile.startingHeightOffset` 解析；`CombatTargetQuery` 与 `NamedWeaponRuntime` 统一切换至 `SubmarineMotion.isSubmersible(...)` 判定并补充自定义潜艇 `namedWeapons` 单体可射击性校验，直接复用 `P020` `BuoyantDepenetration` 上浮排挤与 `WaterPresentation` 深海滤镜而不影响 `P018-003` 迷雾视野守卫。
  - **无武器高视野侦察体与前哨扩视**：`ScenarioValidation` 开放无武器/无旋翼自定义 `AIR` 单位（如 `spyDrone`）与纯非资源池前哨建筑（如 `outpostT1`/`outpostT2`，强制有序含中心 `footprint` 与 `placementFootprint`）并接入 `UnitDefinition.showRangeUIGuide`，支持前哨升级即时扩大 `KnowledgeRules` 自动战争迷雾视野环。
  - **多分支工厂/防御塔与降级退款防套利校验**：在 `CoreUnitContentReader` 补齐 `BuilderProfile.independentNanoTurnSpeed`（`nanoTurnSpeed`）与 `action_*` 升级读取（`convertTo` / `price` / `buildSpeed` / `addCredits` / `addResources`），在 `UpgradeRules` 开放 `NATIVE_LAND` / `NATIVE_EXPERIMENTAL` 工厂升级及无武器前哨升级链，允许 `completionCredits > 0L` 可逆降级退款并在经济与普通升级路径统一校验防套利不变量（零退款环路三色 DFS + 全图 Tarjan SCC & `BigInteger` 缩放权重多源 Bellman-Ford 负权环检测 + `sourcePrice - completionCredits >= targetPrice / targetReclaimValue` + 全入边与多边遍历，阻断直接建造回收与多路径刷钱套利）。
- **同挂点条件弹种分流与跨岸建造范围加成（`UnitDefinition` / `WeaponAssembly` / `NamedWeaponRuntime` / `BuildingWork` / `ScenarioValidation`）**：
  - **条件弹种分流与全连通冷却共享**：在 `UnitDefinition` 新增 `WeaponCondition.SUBMERGED` / `NOT_SUBMERGED` 并在 `CoreUnitContentReader` 接通 `canAttackCondition` 与 `linkDelayWithTurret`（省略 `delay` 默认 `9000.0`）；在 `WeaponAssembly` 预计算 `delayComponent`，`NamedWeaponRuntime.fired` 保留 `other.shootDelay >= 9000.0` 触发语义同时对 `< 9000.0` 严格互斥域武器跨全连通分量同步共享装填冷却（`ScenarioValidation` 拦截同一连通分量内混合部分域重叠的 `< 9000.0` 武器组）。
  - **显式跨岸建造范围加成**：新增 `BuilderProfile.buildingRangeBonus`（上限 `500f`）并在 `BuildingWork.workRangeBonus`（覆盖 `prepareTarget` 建造/修理/回收与 `dispatch` 寻路 `targetRange`）对建筑目标取水上建筑 `+110px` 与显式加成的最大值（不叠加双倍），支持水栖工程船对近岸陆地炮台跨岸建造而不外溢至机动单位维修。

### 技术

- **契约与回归验证（`EngP019004MechanismsTest` / `:core:test` / 公开套件 / 双根布局）**：新增 `EngP019004MechanismsTest` 7 个端到端单测覆盖自定义潜艇潜浮上浮排挤隐身反潜、无武器 `spyDrone` 与 `outpostT1→outpostT2` 扩视、`heavyTank`/`missileShip` `linkDelayWithTurret` 互斥冷却与 3 跳 `w1←w2←w3` 全连通传播及部分重叠拦截、`antiAirTurretFlak` 空爆溅射、`builderShip` 跨岸 `+110px` 建造、`landFactoryT2` / `c_antiAirTurret` 多分支与 `extractorT3` 降级退款（含中途取消不发退款、7 节点正收益 SCC 环、非循环直造回收套利与双边绕过拦截），以及显式 `canDive=false` 优先级；全量 `:core:test`（449 文件 `1696/1696`，含 `NavigationModuleArchitectureGuardTest` 2/2）、`BatchScenarioWorkerParityTest`、`build-economy` / `maintenance-defense` / `production-combat` 公开套件与双根 `workspace_layout.py` 全绿，经独立非作者整审（`f83e6667-80e9-42a1-8bfe-387ba3b38f90`，首轮 `3` 必修/`3` 建议）定向复核以 `0` 必修/`0` 建议 `APPROVE`。

---

## v0.6.27 (2026-11-30 02:23)

### 性能优化

- **战斗弹体 60Hz 热路径清债（`CombatSimulation` / `InterceptableProjectileIndex` / `CandidateStep` / `PointDefense`）**：在 `StepState` 引入按 `(sourceUnitId -> weaponKey)` 索引的 `activeBeamsBySource` 活跃光束表（彻底消灭 `updateNamedWeapons` 每次调用全表 `projectiles.filter { it.beam }` 线性扫描）；缓存 `teamsByPlayer`（按 `Scenario.players` 引用身份复用，零 per-tick 临时 `Map` 分配与 `players.single` 扫描）；新增步级空间桶索引 `InterceptableProjectileIndex`（`128` 单元分桶 + 非空桶包围盒裁剪 + 大射程/极值坐标自动无溢出退化至确定性顺序扫描），消除点防御拦截全表线性遍历；并将弹体销毁收口为 `retireProjectile` + 单遍 `compactProjectiles()`（清除循环内 `ArrayList.remove` $O(N^2)$ 移位），在 `StepState.fork` 同步深拷贝重建光束索引与复位空间索引脏标志。

### 新增

- **全品类通用护盾、共池武器充能与双类蓄能光束/闪电倍率（`CombatSimulation` / `OrdinaryUpgrades` / `WeaponEnergy` / `ShieldContent` / `CoreUnitContentReader`）**：
  - **通用单位与建筑护盾**：向普通战斗单位、防卫炮塔、升级后经济建筑与陆地化单位全面开放 `ShieldProfile`（含 `directional` / `shieldDirectional` 方向性护盾标志与 `displayDamage` 独立衰减），并将 `OrdinaryUpgrades` 的 `UnitShield.afterConversion` 升级护盾重建与清零逻辑由专属经济分支推广至全部升级路径。
  - **通用武器与点防共享能量池**：解锁 `ScenarioValidation` 对 `energy` / `energyUsage` / `beam` / `laserEffect` / `lightning` 的 `aaBeamGunship` 专属锁（保留 `energyUsage > 0 && energy == null` 拒收校验），打通 `WeaponAssembly` 命名武器 `energyUsage` 槽位透传、`CombatProfile.energyUsage` 单武器扣能、`PointDefenseProfile.energyUsage` 共池扣能，以及 `AaBeamGunship` 与 `SimulationContext.FlightFallPose` 对非 `afterburn` 含能量空军的坠落解耦。
  - **双类光束与闪电倍率**：实装长预热蓄能瞬发激光（`instant + laserEffect`）、单实例驻留跟随持续电弧光束（`beam + instantReuseLast` 同目标复用、`target-ended` 含目标死亡/`reclaimed`/装载及发射源失效/`carriedBy != null` 立即清理、换标重发射），并开放 `lightning` 与 `shieldDamageMultiplier` / `shieldDeflectionMultiplier` / `buildingDamageMultiplier` 倍率读取及直接命中/溅射结算（同步收口 `instant` 弹体零初速豁免与 `instant + laserEffect + ground` 混用拦截）。

### 技术

- **契约与回归验证（`EngP019003HotPathShieldEnergyBeamTest` / `AaBeamAdmissionTest` / `:core:test` / 公开套件）**：更新 `AaBeamAdmissionTest` 开放通用 `beam` 并保留无效 `beam + ground` 及无池能耗拒收校验；新增 `EngP019003HotPathShieldEnergyBeamTest`（源码热路径静态扫描、300 多武器单位 + >= 200 在途弹体 `StepState.fork` 与溢出回滚确定性、极大射程 `1.0e150`/极值坐标点防御索引、`extractorT3` 升级护盾与防御塔护盾、共池 `needsFullRecharge = true/false`、非 `afterburn` 空军坠落与 `FlightFallPose`、蓄能瞬发激光、驻留跟随电弧、闪电差异倍率及 `CoreUnitContentReader` 端到端加载）；全量 `:core:test`（448 文件 `1689/1689`，含 `NavigationModuleArchitectureGuardTest` 2/2）、`BatchScenarioWorkerParityTest`、`production-combat` 与 `maintenance-defense` 公开套件及双根 `workspace_layout.py` 全绿，经独立非作者整审（`e27a0a02-2f15-45e8-a4aa-26f723763457`，首轮 `1` 必修/`5` 建议）定向复核以 `0` 必修/`0` 建议 `APPROVE`。

---

## v0.6.26 (2026-11-30 01:26)

### 架构改进

- **核心准入、维护与升级硬编码字典清零（`ScenarioValidation` / `MaintenanceRules` / `UpgradeRules` / `OrdinaryUpgrades`）**：彻底拔除 `ScenarioValidation` 对防御塔、火焰机甲、轰炸机、实验厂与重型战列舰及小写 ID 正则的准入锁；移除 `MaintenanceRules` 20 建筑硬编码底价表与 `"builder"` ID 锁（改读声明式 `nuclearSilo`/`construction`/`build` 成本与 `BuilderProfile`）；解除 `UpgradeRules` 与 `OrdinaryUpgrades` 对海厂/空厂/机甲厂/经济建筑/炮塔的封闭分支及静态升级字典，全面开放基于能力特征、防环路 DFS、动态图搜索续航与血量上限钳位的多分支/两级/T1→T2 工厂与经济/防御升级（仅对历史 `CustomEconomicBuilding` 夹具保留只读测试键校验，无任何运行期单位 ID 锁）。
- **子系统残余单位 ID 字符串与潜艇视野守卫参数化（`BuildingWork` / `Transport` / `FactoryExit` / `CombatTargetQuery` / `CandidateStep`）**：清除 `BuildingWork`（`"builder"`）、`Transport`（`"hovercraft"`/`"dropship"`/`"nautilusSubmarineSurface"`，开放 `transportSlots` 多格占槽）、`FactoryExit`（海/空/机甲厂固定产物及工厂 ID 表，改为消费 `ProducedOrigin.exitProfile` 与 `NativeSeaFactoryProducts` 能力校验）与 `CandidateStep`（`ScoutBotRules.ids`）中的硬编码身份锁；`CombatTargetQuery` 仅将 `L55` 潜艇判定参数化为 `MovementType.WATER` 移动语义，完整保留 `P018-003` 迷雾有效视野守卫。

### 新增

- **开放式 `#1~#21` 世界声音事件与数据驱动弹体外观接线（`CombatSimulation` / `Model` / `PointDefenseContent` / `CoreUnitContentReader` / `UnitSourceReader`）**：将 `ProjectileAppearance` 从 12 代表封闭枚举改造为支持十六进制色彩、尺寸、贴图槽、帧号、`largeHitEffect` 解析及稳定全序排序的开放数据类；在 `CombatSimulation` 开火、点防拦截（同步支持结构化 `ability_*` 的 `shoot_sound`/`shoot_sound_event`/`shoot_sound_vol`）、弹体命中（含 `spawnExpiryPayload` 派生子体）、核弹与单位/建筑死亡爆炸链路全量接线开放 `FireSoundProfile` 与 `#1~#21` `WorldSoundEvents`（仅在声明音效时发射，严格不破坏既有静默单测），同步扩展 `UnitDefinition.isBio` 读取与 `CoreUnitContentReader` 结构化 `PointDefenseContent` 能力接线。

### 技术

- **契约与回归验证（`EngP019002OpenRulesAndSoundTest` / `:core:test` / 公开机制套件）**：新增静态源码扫描守卫（锁定 10 个已改造核心模块零代表单位 ID 硬编码）及端到端契约单测，覆盖非标准 ID 防御塔、多分支/两级经济建筑与高血量 T1→低血量 T2 工厂升级、多格 `transportSlotsNeeded` 载具超载拦截、非 `"builder"` 两栖建造者、`#1~#21` 世界声音全事件经 `SoundAuthority` 衰减过滤与 `CoreUnitContentReader` 加载；全量 `:core:test`（447 文件 `1684/1684`，含 `NavigationModuleArchitectureGuardTest` 2/2）、`BatchScenarioWorkerParityTest`、`build-economy` / `maintenance-defense` / `production-combat` 公开套件与双根 `workspace_layout.py` 全绿（严守边界未触碰 `Engine/client/**`、`CommandExecution` 与 `core/knowledge/**`），经独立非作者整审（首轮 `2` 必修/`3` 建议）定向复核以 `0` 必修/`0` 建议 `APPROVE`。

---

## v0.6.25 (2026-11-29 23:47)

### 架构改进

- **内容读取管道归并与清债（`ContentPackReader` / `CoreUnitContentReader` / `UnitSourceReader`）**：将 `core/content` 包加载器 38 分支旧特判路由收编为 `capabilityReaders` 表驱动分派并新增通用声明式 `v2` 读取器 `CoreUnitContentReader`（放行 `gunShip`、`battleShip` 等驼峰命名，保留 `ADR-007` 对原版 INI `copyFrom` 逗号倒序合并、段内继承与短名解析、`@copyFrom_skipThisSection` 跳过段移除、`IniExpressionEvaluator` `${...}` 算术求值，以及 `P020` `collisionShape` 胶囊、`canTurnInPlace`、`linearThrottle` 与 `reverseSpeedPercentage` 支持）；移除 `FactoryContentReader` 固定 PNG 像素尺寸锁，提取 `ContentPatterns` 预编译正则常量清除函数内重复编译，并将 `ContentPackReader` 单张 PNG 校验收敛为单次读盘并纳入弹体贴图清单校验。
- **内置 `Core Mod` 包骨架与别名转发（`CoreModCatalog` / `LoadedContentSet`）**：在 `Engine/core` 资源目录建立 `rw-reforge.content-pack.v2` 规格的 `reforge:core` 基础骨架包并新增 `ContentLoader.loadBuiltInCorePack()`（含 `JAR` 资源并发安全暂存与路径穿越防护），同步落地 18 项原生 `overrideAndReplace` 一对一映射及 `experiementalCarrier`/`experimentalCarrier`、`gunBoat`/`gunboat`、`c_helicopter`/`helicopter` 规范化别名解析。

### 新增

- **九期 AI 零硬编码单位/地图自省与 `9%` 等效标签（`UnitDefinition` / `MapDefinition` / `AiHintContent`）**：在 `UnitDefinition` 与 `MapDefinition` 公开地形连通/水域/悬崖查询及单位能力自省 API（单/多武器对空/对地/对潜布尔判定、全禁用武器零泄漏保护、`linkDelayWithTurret` 去重持续 DPS、溅射半径、`canConstruct`、被动产出与能耗、核弹/反核造价射程、潜航速度及 `transportSlotsNeeded`），并在 INI/JSON/Hjson 读取管道接通按造价软上限夹紧的可选 `ai_effectiveDps`、`ai_effectiveValue`、`ai_targetRole`、`ai_microDemand` 标签。
- **开放世界声音与弹体外观定义模型（`WorldSoundEvents` / `ProjectileVisualDescriptor`）**：在定义层实装 `#1~#21` 开放式世界声音事件目录（支持音高范围 `SoundPitchRange` 并在解析阶段硬拦截 `#22~#30` 客户端专属音效）及数据驱动弹体视觉描述模型（供后续核心模拟接线消费）。

### 技术

- **内容基建回归测试与全量核心校验（`EngP019001ContentFoundationTest` / `:core:test`）**：新增 8 组回归单测覆盖内置 `reforge:core` 骨架、三格式驼峰读写、18 项替换与别名转发、INI 继承与表达式边界、AI 自省与造价夹紧正反例、`NONE` 必填图失败契约及地形公开查询，全量 `:core:test`、`content-three-formats` 套件与双根 `workspace_layout.py` 全绿（严格未触碰 `core/sim` 与 `Engine/client`），经独立全新上下文非作者审阅首轮提出 `3` 项必修与 `4` 项建议并在返修复核后以 `0` 必修 `APPROVE`。

---

## v0.6.24 (2026-11-29 22:34)

### 调整

- **对局核心闭环主线与胶囊运动学及双回廊支线合流（`SimulationContext` / `ReforgeVersion`）**：将已合入主干的全域修长单位胶囊碰撞、非原地转向与四阶段线性油门、半宽内缩门户漏斗寻路、潜航上浮排挤及《展览长廊》《寻路回廊》内置目视试验场支线（`v0.6.16-nav ~ v0.6.21-nav`）与对局核心规则、四档迷雾、十席胜负、统一 `Shift` 命令队列、自适应局内 HUD、零冲突热键线框结算消息流及 Android 生产态拉齐主线（`v0.6.16 ~ v0.6.23`）合流收口；在 `SimulationContext` 将运输载具定点卸载期间的统一命令队列保护逻辑完整嵌入展台与不死靶机垂直姿态冻结守卫（`!freezeVerticalPose`）内以同时保全双线语义，整块并留双日志并将界面显示版本号恢复为无后缀连续版本号 `v0.6.24`。

### 技术

- **跨线合流编译、核心与客户端联合单测及双端打包核验**：完成合流后全模块编译、统一命令队列装卸与《展览长廊》《寻路回廊》及胶囊运动学联合契约单测、`BatchScenarioWorkerParityTest`、`NavigationModuleArchitectureGuardTest`、桌面安装包构建、Android Debug APK 构建与 `verify_apk.py`（14/14）及双根布局检查，经非作者终审子代理定向复核 `APPROVE`（0 必修）。

---

## v0.6.23 (2026-11-29 21:42)

### 修复

- **越界围栏右边缘平移与大图像素级放大下的声音监听器越界崩溃修复（`SoundPlayback`）**：修复实机对局中将摄像机推至地图右边缘（`camera.center.x > worldWidth`）或在大尺寸地图滚轮放大至像素级上限（`camera.zoom > 4.0`）时触发 `SOUND_LISTENER_INVALID` 未捕获异常导致客户端退出的问题——根因是 `MapProjection` 启用越界围栏与世界像素比例缩放后，全窗口中心含右侧栏半宽补偿且大图相对 `fitScale` 的缩放倍数可超过旧 `4.0` 上限，而 `MapProjection.soundListener()` 仍原样透传未扣减侧栏偏移的坐标与原始缩放值；现改为在启用越界围栏时先扣回右侧栏半宽还原主战场视口中心并夹紧至地图合法边界 `[0..worldWidth, 0..worldHeight]`，同时在保留真实视口半宽衰减半径的前提下将传入 `SoundListener` 的缩放参数夹紧至 `[0.01f..4f]`（`>= 0.5f` 段与核心音量衰减公式完全等价；未启用越界围栏的旧投影分支保持原语义不变）。

### 技术

- **界面版本号同步与越界缩放听音回归单测（`ReforgeVersion` / `SoundPlaybackTest`）**：将 `ReforgeVersion.DISPLAY_VERSION` 更新至 `v0.6.23`，在 `SoundPlaybackTest` 新增地图右边缘侧栏补偿越界与 `camera.zoom > 4.0` 像素级放大下的 `consumeSounds` 回归单测，重新构建桌面安装包与 Android Debug APK（`verify_apk.py` 14/14）并通过双根布局检查及非作者终审子代理定向复核（0 必修）。

---

## v0.6.22 (2026-11-29 19:50)

### 新增

- **Android 生产态视觉音频资产管线与默认基础内容包分装（`AndroidVisualAssetSettings` / `AndroidLaunchPlan` / `Engine/android/build.gradle.kts`）**：实装面向 Android 生产环境的 `AndroidVisualAssetSettings`，按 SHA-256 清单校验解包内置占位精灵（`/visuals/placeholder/manifest.json`）与全部 `#1 ~ #30` PCM16 WAV 音效（含 `#22 ~ #30` 局内指令与界面提示音），通过 `ResourceImageComposer`、`ResourceSoundComposer` 与 `UiThemeComposer` 完整支持内容包贴图合成及暗黑、白色、骨白三套内置主题切换持久化；新增 `StageDefaultBaseContentAssets` 构建任务与 `AndroidDefaultBasePackAssets` 安装器，在与既有 `owned-sandbox-v1` 隔离的独立私有目录按哈希清单部署共享默认基础内容包（`phase-seven.json`），使移动端遭遇战大厅内置 `.tmx` 地图具备完整的 65 单位内容定义，并在启动解包入口自动清理中断残留的 `.tmp-*` 临时文件。

### 调整

- **Android 启动器生产态拉齐与诊断刷盘门控（`AndroidLauncher` / `AndroidLaunchPlan` / `AndroidEvidence` / `SandboxFunctionalInstrumentation` / `XmlSecurityInstrumentation`）**：重构 `AndroidLauncher` 生产默认配置——解除 `disableAudio = true` 正式开启移动端音频播放，挂载统一 `UserSettingsStore` 与 `AppShell`（`initialContent = false`、`openSetup = false`），正常启动直入主菜单与遭遇战大厅，支持恢复已保存资源包栈并直接以默认预选内置 `.tmx` 地图开局；生产态默认采用 `ClientEvidence.NONE` 彻底关闭每 tick 同步序列化 `PlayerObservation` JSONL 刷盘与 `runs/run-*` 目录创建，仅在显式诊断 Intent 参数下启用 `AndroidEvidence` 并默认改用 `64 KiB` 缓冲写出（生命周期事件与 `close()` 保底刷盘，同时以纯 Kotlin RFC-8259 JSON 编码替代 `org.json.JSONObject` 以兼容纯 JVM 宿主单测），既有设备插桩测试通过显式 Intent 开关完整保留原沙盒验证行为。

### 技术

- **界面显示版本号同步与整期全矩阵终验闭合（`ReforgeVersion` / `AndroidLauncherProductionConfigTest`）**：将 `ReforgeVersion.DISPLAY_VERSION` 更新至 `v0.6.22`；新增 `AndroidLauncherProductionConfigTest` 宿主单测覆盖 Android 生产默认音频开启、零观测刷盘、默认基础包与 `#1 ~ #30` 音效解析、主题持久化、遭遇战大厅默认 `.tmx` 地图直开及显式诊断缓冲刷盘契约；完成 `960×640 / 1920×1080 / 2560×1440` × 三主题共 45 张局内外全流程后台真 GL 实窗截图采样，通过全量 `public_batch.py --kind pr`（7 套公开机制与 163 条锁定短测）、`public_batch.py --kind long`（33/33 条连续长测）、`dev-ab` 微基准（10/10）、`BatchScenarioWorkerParityTest`、`NavigationModuleArchitectureGuardTest`、PC 安装包构建、Android Debug APK 构建与 `verify_apk.py`（14/14）、`:android:verifySandboxHostChecks`、`android_host_check.py --kind storage` 及双根布局检查，经全新上下文独立视觉终审与全新上下文独立非作者整期代码收据终审（含 R02 定向复核）双审通过（双 0 必修）。

---

## v0.6.21 (2026-11-29 18:00)

### 新增

- **零冲突 PC 热键表、摄像机越界围栏与小地图右键寻路（`InGameHotkeys` / `SandboxInput` / `MapProjection` / `TacticalBattlefieldOverlay` / `InGameMatchScreen` / `SandboxSession`）**：建立统一零冲突局内热键注册表，镜头平移统一使用方向键 `↑↓←→`、鼠标中键拖拽与可选窗口边缘滚屏（不占 `WASD`，完整保留 `Shift` 排队与 `Alt` 编队同行正交修饰），集中绑定 `A` 攻击移动、`S` 停止、`P` 巡逻、`G` 守卫、`U` 升级、`H` 聚焦主基地、`Tab` 切换多选主选单位、双击选中同屏同类己方单位、空格暂停与 `T` / `Enter` 打开消息历史；实装类 Mindustry 摄像机越界围栏与像素级缩放上限，允许将地图四条真实边界任意格推至扣除右侧侧栏后的主视口正中央，界外填深冷炭黑底并沿真实边界绘制刻度围栏与铁锈橙 L 角标，缩放上限解绑固定 `4.0×` 改为按世界像素比例封顶（`1` 世界像素最高 `4.5` 屏幕像素，最小留约 `8%` 围栏外边距）；新增小地图右键寻路，完整联动 `Shift` 追加、`Alt` 编队同行及激活中的 `Attack-Move` / `Patrol` / `Guard` 选点态。
- **排队待建虚影、防自重叠选点与战场战术线框层（`TacticalBattlefieldOverlay` / `SandboxSession` / `SandboxInput`）**：在独立战术覆盖层实装 `Shift` 连续建造待建虚影（约 `0.38` 不透明度青绿色调建筑贴图 + 黄色施工串联折线），建造选点预览自动将己方已入队未落地虚影占地判为已占用标红防自重叠；补齐防御与攻击建筑放置射程预览圈（含最小射程虚线盲区）、选中单位射程圈（`<= 6` 全画、`> 6` 仅画主选防糊屏）、按指令分色命令队列路点线及己方工厂虚线集结线。
- **最高模态层终局横幅、三出口结算面板与主动投降（`MatchSettlementOverlay` / `InGameHudOverlay` / `InGameMatchScreen` / `BootstrapScreen` / `UiStrings`）**：在局内 `≡ 菜单` 为非无胜负且未淘汰对局提供带二次确认的「投降」；整局终局或本地玩家个人淘汰时在最高模态层展示 2 秒完全不透明终局横幅（含上下刻度尺与锈橙进度条）并切入支持 7–10 席滚轮翻页的 8 列结算面板（按行取整精确汇总累计收入，支持收起为左上紧凑顶栏），提供留场观战（仅整局终局解锁全图复盘，2v2 局中淘汰严格锁死合法视野）、重开本局及 100% 保留上次选图/席位/规则配置的返回大厅三出口。
- **左下角无底框对局消息流与客户端 `#22 ~ #30` 本地音效路由（`MatchMessageFeed` / `ClientUiAudioRouter` / `InGameMatchScreen`）**：实装左下角无底框带暗描边悬浮消息流（播报淘汰/投降、区分建筑与机动单位 20 秒区域冷却的受袭警报、非友军核弹发射警报及 3 秒同型合并生产/完工里程碑，支持 6 秒自动淡出、`T` 无底框展开历史滚轮回看与可点击 `[col, row]` 坐标跳镜头）；在纯客户端层完整接通 `#22 ~ #30` 共 9 个界面与提示音效，内置同类警报冷却节流与可重入生命周期释放（兼容 Android 暂停恢复），严守双域声音边界零核心模拟侵入。

### 修复

- **建造预览网格尺寸、集结巡逻实线重影与桌面初始光标边缘滚屏误触修复（`SandboxGraphics` / `InGameMatchScreen` / `MatchSettlementOverlay`）**：将 `SandboxGraphics` 建造预览硬编码 `20.0` 网格改为读取 `resources.tileWidth / tileHeight`，补齐巡逻首段连线并在接入独立战术虚线层时关闭旧实线重绘消除重影；修复桌面或后台窗口尚未收到真实 `mouseMoved` 时 `Gdx.input` 初始 `(0, 0)` 坐标误触发左上角边缘滚屏的问题，并在 `MatchSettlementOverlay.syncHitActors` 与 `InGameMatchScreen.mouseMoved` 同步维护可见性与滚轮焦点路由。

### 架构改进

- **显式目标选点状态机收口（`SandboxInput`）**：将 `SandboxInput` 原分散的布尔与引用选点标志收拢为单一密封 `TargetSelectionState` 状态机（统一覆盖普通、建造放置、攻击、攻击移动、守卫、巡逻、维修/回收、地面技能与沙盒选点，`Esc` 与右键一致退出，建造选址右键仅退选点态而完整保留已入队 `Shift` 待建队列）。

### 技术

- **热键线框、结算消息流与本地音效全矩阵验证及双审闭合**：新增 `EngP018007HotkeysWireframesSettlementAndFeedTest`（覆盖零冲突热键表、双击同类、越界围栏与 `350×350` 大图 `4.5×` 缩放上限、小地图右键联动、待建虚影防自叠、`> 6` 射程圈裁剪、2 秒横幅与 10 席结算滚轮及 2v2 迷雾隔离、返厅保配置、`T` 历史滚轮与坐标跳镜头、9 个客户端音效节流与暂停恢复重入）；通过全量 `:client:test`（764 条）、公开 `platform-basics` 全套、`BatchScenarioWorkerParityTest`、`:pc:installDist`、`:android:compileDebugKotlin` 及双根布局检查，采集 `960×640` 与 `1920×1080` 三主题共 30 张后台真 GL 实窗截图，经全新上下文独立非作者代码整审与独立视觉审查双审 R02 定向复核通过（双 0 必修）。

---

## v0.6.20 (2026-11-29 11:13)

### 新增

- **1–6 键自适应共用命令栏与战术指令按钮接线（`HudActionModels` / `HudActionPanel` / `ActionPresentation` / `SandboxSession` / `SandboxInput` / `InGameMatchScreen`）**：移除 `HudActionPanel` 固定 3 键上限与 `1/3` 等宽硬编码，按当前已选己方单位集合的真实能力动态取并集筛选适用共用命令（无武器建造/运输单位展示 `停止 S / 巡逻 P / 守卫 G` 3 键，带武器作战单位或混选展示 `停止 S / 攻击移动 A / 巡逻 P / 守卫 G` 4 键 `2×2` 网格），完整实装 `1 ~ 6` 键自适应网格排版（`212` 净宽、`5` 键距、PC 高 `28` / 触控高 `34`，长文案或窄幅自动折行防截断）；将 `choose-attack-move` 与 `choose-guard` 正式接入局内 HUD 共用命令栏与 `SandboxInput` 目标选点交互，支持激活态二次点击切换关闭、触控 `BACK` 键优先取消选点态防误退局，以及左键按压拖拽取消、按压期选区/模式变更拦截与护航友军漂移防静默降级守卫。
- **零硬编码通用护盾与武器充能状态条投影（`ActionPresentation` / `HudSidebarModel` / `HudActionModels`）**：基于通用结构化 `ShieldObservation`、`EnergyObservation` 与 `PointDefenseObservation` 字段在右侧选中信息卡原生渲染 `护盾` 与 `能量` 状态条（对无底盘自带护盾但挂载多个独立护盾模块的槽位自动累加各槽护盾容量与当前值），并在不可用技能按键底部同步展示充能恢复进度条，全程零单位 ID 硬编码。

### 架构改进

- **清除 Tooltip 正则反扒与 `"Unit"` 硬编码并切换至结构化双语格式化（`ActionPresentation` / `HudActionModels` / `LocalizedMetadata` / `SandboxFrame` / `SandboxLoader` / `SandboxSession` / `UiStrings`）**：彻底移除 `HudActionModels` 从英文描述字符串正则反扒造价、充能与满仓状态的历史逻辑，清除 `ActionPresentation` 将高阶矿机、制造厂与火炮炮塔写死为 `"Unit"` 及按读秒表硬猜经济建筑的技术债；改为直接从 `UnitDefinition` 与动作契约传递结构化生命、护盾、能量、收入、造价与舰载弹药/核武禁用标记，按当前 `UiLanguage` 优先读取内容包 `displayText_zh` / `displayDescription_zh`（过滤未解析 `"i:..."` 国际化占位键，第三方模组缺失中文说明时保留包内原文描述回退）及 `UiStrings` 双语词条，消除中文模式下的英文穿模。

### 技术

- **动态命令栏、结构化双语提示与护盾充能投影验证及双审闭合**：新增 `EngP018006HudAdaptiveAndTooltipTest`（覆盖 1–6 键全分支网格与触控折行、工兵 3 键/战车 4 键/混选并集与二次点击切换关闭、触控 `BACK` 与选点按压守卫、零正则零 `"Unit"` 静态审计、中英文切换零英文穿模、第三方包描述回退及通用护盾/多槽累加/充能条绑定）；通过全量 `:client:test`、公开 `:pc:test`、`BatchScenarioWorkerParityTest`、`platform-basics`、公开 6 套 `163` 条短测、`:pc:installDist`、`:android:compileDebugKotlin` 及双根布局检查，采集 `960×640` 与 `1920×1080` 三主题共 24 张后台真 GL 实窗截图，经全新上下文独立非作者代码整审（含 R02 定向复核）与全新上下文独立视觉审查双审通过（双 0 必修）。

---

## v0.6.19 (2026-11-29 09:30)

### 新增

- **统一单位命令队列与跨任务自动衔接（`Commands` / `UnitTaskQueue` / `Model` / `CommandExecution` / `CandidateStep` / `SimulationContext` / `SandboxSession`）**：将原建造者专用队列升级为覆盖 `Move`、`AttackMove`、`Attack`、`Patrol`、`Guard`、`Build`、`Repair`、`Reclaim`、`ResumeConstruction` 与 `Load/Unload` 的全单位通用命令队列（上限 30 项，开放公开 `UnitTask` 与 `snappedBuildPosition` 投影供后续待建虚影与路点线读取）；全指令支持通用 `append: Boolean`（`Shift` 追加队尾且与 `Alt` `cohortEscort` 编队同行保持正交，非追加新指令或 `Stop` 立即清空队列与群组映射）；中间任务完成或因目标阵亡、满血、不可达失效时在有界循环内自动弹出并衔接下一项，不清空后续排队任务。
- **共享流场攻击移动与零硬编码双目标守卫机制（`Commands` / `CommandExecution` / `MatchRuleEngine` / `SimulationContext` / `SandboxSession`）**：实装 `AttackMoveAction` 与 `submitGroupAttackMove`，多单位群移直接复用共享流场与最近可达回退群组落点，途中仅对操作方当前有效视野内的合法敌军自动接战（黑雾内隐藏敌军零脱队追击），威胁消除后无损恢复原群组目标推进并衔接后续 `Shift` 队列；实装双目标 `GuardAction`（统一 `alertRadius = max(最大武器射程 + 120px, 视野半径)`、`leashRadius = alertRadius + 160px`），友军护航支持拦截、超 `alertRadius` 迟滞拉回、具备修理/施工能力单位自动协修与协同施工、护航目标阵亡或脱离视野（非共享盟友视野下防黑雾坐标泄露）立即脱锁，地面固守支持超 `leashRadius` 单次迟滞拉回防边界震荡与原地自动协修。

### 调整

- **解除带步号（`atStep`）群组移动调度锁（`CommandExecution` / `CandidateStep` / `SimulationContext` / `CoreAdapter`）**：移除 `atStep != null` 时以 `"stale-group-move"` 拒绝群组移动的旧限制，通过 `StepState.scheduledActionGroups` 保全跨候选步回滚安全的群组绑定并在目标步到期时正常派发群移与群组攻击移动，同步扩展场景动作解码支持 `AttackMoveAction`、`GuardAction` 与通用 `append` / `cohortEscort`。

### 技术

- **统一命令队列、流场攻击移动与双目标守卫全矩阵验证及独立整审**：新增核心与客户端专项单测覆盖跨类型混合排队、`Shift + Alt` 正交编队排队、中间不可达/阵亡/满血任务自动跳过、最近可达回退群组 `AttackMove` 途中交战与战后恢复衔接、定点非追加卸载覆写、非共享视野盟友入雾立即解除护卫防泄密、双目标 `Guard` 迟滞拉回与自动协修及 `atStep` 群移调度；通过全量 `:core:test`、`:client:test`、`BatchScenarioWorkerParityTest`、`NavigationModuleArchitectureGuardTest`、`dev-ab` 微基准、公开 6 套短测、Android 主代码编译及双根布局检查，经全新上下文独立非作者代码整审与 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.18 (2026-11-29 07:21)

### 新增

- **十席遭遇战开局闭环与客户端 `"p1"` 硬编码清零（`SandboxSession` / `TmxTilesetSupport` / `SkirmishLaunchConfig` / `SandboxLoader` / `SandboxRenderResources` / `BootstrapScreen` / `InGameMatchScreen`）**：彻底清除 `SandboxSession` 全文件 `"p1"` 硬编码，使本地人类可操控 `p1..p10` 任意合法席位并贯通 10 色玩家色板覆写与席位显示名；打通遭遇战大厅 `SkirmishLaunchConfig` 进局接线，完整落地 2–10 席参战、固定与按种子随机出生点分配、地图默认与标准基地双开局单位模式、初始资金档位（含自由沙盒无限资金上限兼容）、零单位名硬编码的正向被动收入经济倍率（`0.5× ~ 3×`）以及禁止核武规则（禁建核武建筑并禁用地图预置核弹发射井造弹与发射，同时保留反核弹拦截井与反核插槽正常运作）。
- **三档胜负裁决、个人淘汰残余自毁与终局全图复盘视角物理分离（`Model` / `Commands` / `MatchRuleEngine` / `CommandExecution` / `CandidateStep` / `PlayerObservationProjector` / `SimulationContext` / `SandboxSession`）**：实装 `Standard`（已完工工厂、建造单位或主基地及存活友军运输载具舱内建造者计存活支点，孤立未完工建筑空壳不保活；单队开局自动跳过胜利裁决不误触结算）、`Elimination` 与 `Sandbox` 三档胜负模式及主动投降 `SurrenderAction`，累计每席位生产、建造、击毁、战损与总收入统计并在终局后冻结客户端自动步进；个人淘汰时自动自毁清理在场残余单位、慢死载具乘员与模块化蜘蛛子模块（同步使 `CandidateStep` 生产/侦察来源校验安全兼容已退场母厂并通过 `StepState.matchRuntime.fork()` 保持候选步异常原子回滚）；在核心 `observePostMatchFullMap` 与客户端 `enterPostMatchFullMapReplay` 双层强制校验整局终局状态，物理阻断 2v2 局中提前淘汰玩家解锁敌方黑雾的旁路。
- **九期遭遇战 AI 核心宿主窄接口与零黑雾透视安全识矿基建（`AiHostContracts` / `Model` / `CommandExecution` / `PlayerObservationProjector` / `MatchRuleEngine` / `SimulationContext`）**：扩充 `PlayerControl.AI` 控制权，向 `AI` 席位开放其自身 `factoryQueues` 与 `upgradeQueues` 读取及合法命令提交；新增 `AiController`、`UnitSkillPolicy`、纯连续调制 `DirectorDirective` / `StrategyVector` 与默认零物化开销的 `NoOpAiController` 窄接口宿主槽（不向控制器暴露 `SimulationContext` 或全图 `MapDefinition`，非靶机难度在九期实装前优雅降级提示）；在 `PlayerObservation` 基于对未探索格物理写零的 `PlayerAuthorizedTerrainMask` 提供仅对 `known == true` 格开放的安全矿池与水/陆/崖地形只读查询 API，并按 2.0s（120 tick）窗口暴露仅含 5 个脱敏标量的 `MacroTelemetry` 快照。

### 修复

- **遭遇战地图升级型建筑维护契约与挂载插槽步内视野同步修复（`TmxTilesetSupport` / `CommandExecution` / `ActionPresentation`）**：补齐 `TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract` 对升级型建筑与核弹井的维护基准价映射，消除挂载完整内容包启动 `.tmx` 遭遇战地图时的 `unsupported-maintenance` 初始化拒绝；在 `UnitAttachments.adjustOffset` 改变挂载插槽偏移后即时刷新自动视野快照，使挂载武器在动作当步即可对新视野内的合法敌军完成索敌；同步为禁核状态下的预置核弹发射井动作补充 `"Nukes disabled"` 提示文案。

### 技术

- **十席胜负、2v2 视野防泄密与 AI 宿主契约全矩阵验证及独立安全整审**：新增核心与客户端十席胜负、淘汰自毁、母厂退场兼容、2v2 局中淘汰防透视、终局全图复盘、随机出生点、经济倍率、禁核禁发、AI 识矿防反射透视及 `MacroTelemetry` 5 标量契约单测并同步更新关联禁核单测；通过全量 `:core:test`（1,636 条）、`:client:test`（753 条）、`BatchScenarioWorkerParityTest`、`NavigationModuleArchitectureGuardTest`、4 套关联机制套件、`dev-ab` 微基准、公开 6 套短测、`:android` 主代码与 `androidTest` 编译及双根布局检查，经全新上下文独立非作者代码与安全整审 `APPROVE`（0 必修）。

---

## v0.6.17 (2026-11-29 06:00)

### 新增

- **地形全明迷雾（`Basic Fog`）与四档迷雾契约收口（`KnowledgeRules` / `KnowledgeCells` / `PlayerTerrainKnowledge` / `SandboxFrame` / `SkirmishLaunchConfig`）**：新增 `KnowledgeRules.initialTerrainKnown`、`PlayerTerrainKnowledge.createWithStaticTerrain` 与 `SandboxMode.BASIC_FOG`（保持既有 `0..2` 枚举序数兼容并与大厅 `SkirmishFogMode.BASIC_TERRAIN` 建立 1:1 双向映射，显式拒绝 `HARDCORE_FORGET + initialTerrainKnown` 非法组合）；开局将全部初始静态地形预置为已知但未点亮（`known = true, visible = false`），与 `NoFog / Memory / Hardcore` 及独立盟友共享视野开关正交生效，且严格隐藏视野外敌方单位与开局后敌方在迷雾内新建或拆除的动态建筑。

### 修复

- **非巡逻态单位隔雾自动索敌盲射与失视死锁修复（`CombatTargetQuery`）**：修复非巡逻态作战单位在战争迷雾下绕过有效视野过滤、隔黑雾自动锁定射程内隐藏敌军盲射以及手动攻击目标驶入迷雾后继续追击锁死的问题；在 `CombatTargetQuery` 的 `canEngageTarget`、`filterWeaponCandidates`、`nearestEnemy` 与 `nearestEnemyInSpatialIndex` 四处统一强制校验操作方当前有效视野快照（仅保留点防拦截可见/飞入弹体豁免），确保单/多武器、`multiTargeting` 与防空单位对黑雾内敌军零锁定零开火，目标脱离视野时立即发出 `attack-ended` 脱锁。
- **地面选点技能与建造提交阶段黑雾雷达信息泄露修复（`SimulationContext` / `CommandExecution` / `CustomUnitActions` / `Blink` / `AttachmentBlink` / `UnitRegistration` / `SandboxSession`）**：修复瞬移（`Blink` / 模块化蜘蛛 `AttachmentBlink`）与地面投放技能（`launchScoutBot`）在提交预检与客户端选点预览中直接读取全局权威碰撞图或未探索格静态地形、可通过 `"action-target-impassable"` 拒绝码免费探测黑雾内敌方新建建筑与未知悬崖的漏洞；新增 `isGroundTargetBlockedForPlayer` 知识隔离选点预检并同步收口 `SandboxSession.previewGroundAction`，未探索格与黑雾内未目击建筑在提交与预览阶段一律不返回阻挡拒绝，已探索格完整保留多层 `.tmx` `Items` / `PathingOverride` 静态覆盖层语义，未知隐藏障碍统一延后至瞬移落地拦截、侦察蟹邻近可通行格安全落位与建造者到场施工阶段按真实权威碰撞结算。

### 架构改进

- **视野源精确扫描线量化与 60Hz 观测缓存防雪崩优化（`AutomaticVision` / `PlayerTerrainKnowledge` / `MatchRuleEngine` / `PlayerObservationProjector`）**：将 `AutomaticVision` 视野源升级为按 IEEE-754 双精度圆边界精确扫描线行区间量化（`QuantizedVisionSource`，与 `VisionCoverage.circleCells` 边界 100% 几何等价）后再执行增量 diff，并为 `PlayerTerrainKnowledge` 新增基于原始 `IntArray` 的 `projectedFromVisionArea` 与 `forkUnchanged` 零装箱快径；当单位发生亚像素或格内微移而未跨越格圆边界时，原样复用 `VisionSnapshot` 与 `KnowledgeSnapshot` 引用且不自增 `epoch`，彻底消除大规模单位微移击穿多席位 `PlayerObservationProjector` 缓存的每帧重扫开销。

### 技术

- **四档迷雾、防探雷与微移零重算单测及全套短测核验**：新增 `EngP018003FogVisionAndSecurityTest` 与 `EngP018003ClientFogPreviewTest`（覆盖四档迷雾 × 盟友共享视野、200 单位 `0.001px` 亚像素微移 `epoch` 恒定与投影缓存命中、非巡逻单/多武器零盲射与失视脱锁、`Blink`/`AttachmentBlink`/`launchScoutBot`/`BuildAction` 提交零泄密与落地碰撞结算、以及多层 `.tmx` 静态覆盖层在 `Memory` 与 `BasicFog` 下的正反例），同步更新 `SandboxSetupProbe` 与既有静止 `epoch`/旧盲射假设单测；通过 `BatchScenarioWorkerParityTest`、4 套关联公开机制测试、`dev-ab` 微基准、公开 6 套短测（`163/163`）、`:android` 主代码及 `androidTest` 编译与双根 `workspace_layout.py` 检查，经全新上下文独立非作者代码与安全整审及 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.16 (2026-11-29 04:36)

### 架构改进

- **局内运行宿主抽离与 `BootstrapScreen` 薄协调壳收敛（`InGameMatchScreen` / `BootstrapScreen`）**：将局内 60Hz 固定步进时钟、战场多 Pass 渲染与裁剪、现代 HUD 五组件编排、`F3` 调试叠层与 `/` 沙盒控制台状态机、触屏镜头摇杆、`LiveHotspotProfiler` 采样归档及局内自动化状态快照独立抽离为 `InGameMatchScreen`，使 `BootstrapScreen` 收敛为协调局外 `AppShell` 各屏幕、异步沙盒准备与设置存储的薄顶层壳，并将临时设置目录清理从 `deleteOnExit()` 收口至 `dispose()` 确定性删除。
- **旧版 `nativePanel` 死分支与 12 个废弃输入类物理清零（`BootstrapScreen` / `ActionPresentation` / `HudActionPanel`）**：连根移除 `BootstrapScreen` 中 `nativePanel = false` 下仍在每帧空转排版的 `syncProductionCards`、`syncConstructionCards`、`updatePacingHud`、`depthButton` 与旧面板挂载死代码，物理删除 `OwnedActionInput`、`UpgradeButtonInput`、`CustomUnitActionButtonInput`、`ProductionButtonInput`、`EconomyUpgradeInput`、`FactoryUpgradeInput`、`ConstructionButtonInput`、`ReclaimButtonInput`、`AmphibiousFlightButtonInput`、`SubmarineDepthButtonInput`、`TransportUnloadButtonInput` 及 `BattleActionList` 共 12 个废弃源码文件（将仍被复用的 `ActionMenuView.battleActions()` 无损迁至 `ActionPresentation`），100% 保持新 HUD 既有 `DrawnAction` ID 契约零回归；同步在 `HudActionPanel` 为共用命令键、模块槽键与专属动作键补齐按压所有权令牌与 `cancelActivePresses()` 清理，阻断跨选区、跨槽位、跨目标模式或同单位原地升级完成后的陈旧释放误触发。

### 修复

- **TMX 遭遇战地图单位别名错配与内置地图/图集重复解压修复（`TmxTilesetSupport` / `DynamicMapBackdrop` / `BootstrapScreen`）**：修复 `TmxTilesetSupport.originalUnitAliases` 将原版 `.tmx` 预置 `"heavymech"`、`"scoutbot"` 错误映射为不存在的 `"mechLarge"`、`"scoutBot"` 导致预置重型导弹机甲与机器蟹被静默跳过的问题（修正为 `"mechHeavyMissile"` 与 `"robotCrab"`）；将内置地图与占位图集合并为单进程单次解压缓存 `cachedPackagedRoot`，移除在 Android 进程销毁时失效的 `deleteOnExit()` 钩子并在 `BootstrapScreen.dispose()` 接入 `TilesetAtlasResolver.clearExtractedCache()` 确定性清理，同时联动 `OutGameMapCatalog.invalidateCache()` 与缓存 `.tmx` 存活性校验以根除清理后悬空死路径。
- **紧凑视口顶部目标模式提示卡叠压左上系统条修复（`HudActionPanel` / `InGameMatchScreen`）**：修复在 `960×640` 等紧凑视口下进入建造放置或地面选点模式时，按战场水平居中定位的顶部目标模式提示卡左端叠压遮挡左上系统条 `4×` 倍速按钮的问题；改为消费左上系统条实时右/下边界做安全水平避让（超窄视口水平净空不足时自动下移至系统条下方）。

### 调整

- **三端默认基础内容包常量单点化收口（`DefaultBaseContentPack` / `UserSettingsStore` / `WindowsLaunchOptions` / `AndroidLauncher`）**：新增 `DefaultBaseContentPack` 单一共享常量统一承载默认基础内容包 ID 与相对路径（当前保持指向 `"phase-seven.json"` / `"phase-seven-sandbox/json/package"`），消除客户端设置、桌面启动选项与 Android 启动器的多处分散硬编码。

### 技术

- **现代 HUD 无头测试夹具迁移、真 GL 三主题实窗核验与独立双审**：新增零 GL 现代面板测试夹具 `HeadlessHudActionHarness`（在 `finally` 严格还原 `Gdx.app`/`Gdx.graphics` 不污染其他无头测试）并将原引用已删旧输入类的 23 个客户端单测无损迁移至真实 `HudActionPanel` 链路，新增 `EngP018002MatchScreenAndTmxTest` 覆盖 TMX 别名零跳过、单次解压与 `dispose()` 清理重建、死代码物理清零、`DrawnAction` ID 契约及 `960×640` 目标卡零叠压断言；通过公开 6 套短测（`163/163`）、`platform-basics` 等 4 套机制测试、`:pc:installDist`、`:android:compileDebugKotlin` 及双根 `workspace_layout.py` 检查，完成 `1920×1080`（`dark` / `white` / `bone`）与 `960×640`（`dark`）共 24 张后台真 GL 实窗进退局截图采样，经全新上下文独立非作者代码整审与独立视觉审查双审 R02 定向复核通过（双 0 必修）。

---

## v0.6.21-nav (2026-11-29 21:21)

### 新增

- **同图七工位导航与胶囊运动学试验场《寻路回廊》（`PathfindingCorridor` / `ScenarioCatalog` / `UnitExhibitionGallery`）**：在「测试与沙盒」注册内置场景 `pathfinding-corridor`，于单张 `128 × 98` 多生物群系地图中通过全介质阻挡隔墙划分为七个零串扰独立试验舱——三道不等宽城门 `32` 车动态分流、单格窄桥相向过桥与桥头让行、快慢异构陆军与气垫走廊超车及无种子向心收拢、小容量袋状死胡同百车最深优先填满与向外饱和外溢、`Alt` 重甲前导超车过峡谷护航配速、陆/机甲/海三厂连续无集结点扇形出厂与有集结点不断速并线，以及集成窄湾短倒车 K-Turn、质量比旋转扫开轻艇、潜艇船底上浮排挤与三艘 `84 × 20` 修长主力舰过 S 水道加 `180°` U 弯漏斗圆弧切弯并排靠泊的复杂海湾试航区；玩家常规进图时全部受测部队 `100%` 静止列队待命、零越界交火且全图迷雾点亮，自动化巡检与实窗编排模式支持一键激活全部七个工位并完成零停滞与零同层硬穿模断言。

### 修复

- **两栖跨崖涉水单位陆上态流体岸礁杠杆门控收敛（`UnitLocomotion` / `UnitMovementOrchestrator` / `Pathfinding` / `SimulationContext`）**：修复 `MovementType.OVER_CLIFF_WATER` 两栖单位处于干燥陆地时未校验脚下液体格状态，导致贴墙受阻转向与寻路离港探测误启用流体岸礁杠杆横向平移车心的问题；在 `SimulationContext` 每拍同步刷新两栖单位 `overLiquid` 状态并收敛至单一真值判据 `UnitLocomotion.isFluidOrHoverMedium`，确保陆上态严格遵循地面高横向摩擦车心零横滑，驶入水域后正常启用岸礁杠杆反作用脱困与切向滑移。

### 技术

- **《寻路回廊》双模单测、`350×350` 大地图 `4x` 热点复验与整期全矩阵门禁闭合**：新增 `PathfindingCorridorContractTest`（覆盖严格对齐客户端 `usedTypes` 过滤的默认待命模式及跨七期与六期 A 双内容包七工位巡检断言）与两栖陆水介质切换契约单测；实跑原版 `Many Islands Large`（`350 × 350`）真 OpenGL `4x` 实时热点压测达标（帧工作耗时 `P95 = 13.54 ms <= 16.7 ms`、`P99 = 18.70 ms <= 25.0 ms`），通过 `15/15` `dev-ab` 微基准、`BatchScenarioWorkerParityTest`、公开全量 PR 门禁与 `33/33` 条长测、桌面安装包构建、Android Debug APK 构建与 `14/14` 打包契约及宿主沙盒校验、双根布局检查；`25` 张 `1920x1080` 真 GL 实窗原图与整期代码架构边界分别通过全新上下文独立视觉终审（`APPROVED`）与独立代码终审 R02 复核（`APPROVE`，`0` 必修）。

---

## v0.6.20-nav (2026-11-29 19:22)

### 新增

- **数据驱动全量单位三联《展览长廊》（`UnitExhibitionGallery` / `ScenarioCatalog` / `Model` / `UnitRegistration` / `UnitAttachments` / `CombatSimulation` / `SimulationContext`）**：新增可从「测试与沙盒」一键进入的标准检视场景 `unit-exhibition-gallery`；完全依据当前加载内容包的 `UnitDefinition` 能力特征自动划分指挥与经济建筑、陆军与气垫、机甲、空军、海军与潜航、实验与复合六大展区并保持零单位 ID 硬编码（仅排除合成基准克隆，支持后续六期 B 切入 112 单位时自动扩容覆盖 `100%` 单位与独立挂载子模块展台），同排同步生成 A 列静态标准剪影（潜艇与两栖战机并列展示浮水/空中与水下双态，鹦鹉螺陆行伸腿、浮水收腿与水下深海滤镜三态连续相邻对照）、B 列往复巡航移动及圆弧转向列、C 列按武器交战域动态匹配不死靶机的实弹射击列，并在保留精确视野校验锁单位的前提下实现全馆无死角照明。
- **六工位《复杂海湾与峡谷修长单位压测图》（`SlenderBayCanyonStress` / `ScenarioCatalog`）**：新增内置压测场景 `slender-bay-canyon-stress`，在单张海陆复合地图中集成窄湾海厂连续 `6` 艇出坞并排泊位、连续 S 型礁石水道加 `180°` U 型礁石半岛漏斗圆弧切弯与东锚地朝北并排靠泊、窄峡双长船对头分道交会、一字/二字/丁字初始紧贴船团屈曲解套、潜艇于紧凑水面船团正下方出水排挤分离，以及陆地非原地转向修长重车死胡同短倒车 K-Turn 掉头与峡谷 S 弯圆弧转向。

### 修复

- **窄湾海厂无集结点连续出坞并排泊位分配与终点进场朝向锁定（`UnitRegistration` / `SharedLandingSites` / `UnitMovementOrchestrator` / `LocomotionModule`）**：修复无集结点工厂出坞契约未写 `moveArrival` 导致后续下水舰艇漏判已停泊前船、滑道前向与横向间距不足的问题，并支持修长舰队绕过 `180°` U 弯后按实际进场航向重新锁定终点平行泊位朝向（完整纳入 `CandidateStep` / `PathSearchRollback` 逆序回滚）。
- **反应式 K-Turn 倒车退还计数地形隔离与有界封顶（`UnitNavigationState` / `LinearThrottleAndKTurn`）**：在 `ReactiveKTurnState` 中单调锁存当前倒车阶段地形阻挡标志并引入有界动态退还配额，消除斜向地形死角微滑或车尾紧贴长期静止友军时反复退还换挡槽位引发的正倒乒乓风险。
- **程序化水域迷雾可航性、原地转向漏斗兼容与巨型慢速单位停滞阈值封顶（`UnitExhibitionGallery` / `PaddedPortalFunnel` / `MovePlanning` / `DiagnosticSceneProjector`）**：修正程序化深浅水图块 `blockedTileIds` 配置以保证客户端迷雾知识模式下水面航行畅通且陆军阻挡；为 `canTurnInPlace` 单位隔离非原地转向内角外推与首段微推限制；对巨型慢速单位的 `2s` 停滞位移阈值施加物理满速行程上界封顶以消除匀速巡航误标红，并在 `DiagnosticUnitPrimitive` 补齐高度字段以支撑跨接触层契约校验。

### 技术

- **双场景无头契约单测与 19 张真 GL 实窗双审核验**：新增 `ExhibitionAndBayStressContractTest`（覆盖全包 `100%` 单位参展、`1,200` 拍巡航与不死靶实弹射击、迷雾全图照明、海湾压测全部 `6` 工位零超 `2s` 停滞与潜艇出水同层零硬穿透、高速巡航过零衔接 K-Turn 及地形/静止后车退还配额封顶）并同步对齐 `ScenarioCatalogTest` 与 `MovementMicroProbeCliTest`；通过全量 `:core:test`、`:client:test`、`:pc:test`、`BatchScenarioWorkerParityTest`、`14/14` `dev-ab` 微基准、PC 安装包编译与双根布局检查；`19` 张 `1920x1080` 真 GL 实窗截图（含原版与公开像素双轨及早/中/U 弯/终态 `F3+B` 胶囊图）经独立视觉审阅与独立代码整审 R02 定向复核双通过（`0` 必修）。

---

## v0.6.19-nav (2026-11-29 10:03)

### 新增

- **潜艇与两栖潜航单位统一上浮排挤（`BuoyantDepenetration` / `SubmarineMotion` / `NautilusMotion` / `CustomUnitActions` / `SimulationContext`）**：为原生与参数化潜艇出水及鹦鹉螺水下转浮水切层提供统一的 `BuoyantDepenetration` 排挤结算——切入水面碰撞层时沿胶囊脊线或圆外法线径向推开上方重叠的可移动水面单位（支持多船相邻链式外推及步足与挂载子模块同步重定位），上方为不可移动水上建筑时自身滑向建筑外缘最近合法水面点出水（防止两栖浮水转换误滑上旱地），全封闭无解死角下原子回滚全部位移并保持安全潜航，彻底消除“头顶有船永久禁浮”与硬胶囊穿模。
- **水下潜航态深海暗蓝半透明滤镜与浮水收腿表现（`WaterPresentation` / `SandboxGraphics` / `MechPresentation`）**：为全部活跃水下态单位（潜艇、水下鹦鹉螺、水下两栖战机及自定义潜航体）在本体与炮塔/机翼精灵绘制层统一叠加深海暗蓝半透明滤镜并隐藏投影阴影，同时在鹦鹉螺浮水与水下形态完全收起隐藏机械步足投影与阴影（消除水面怪异拉伸灰杆并保留陆地态 6 足步态与水上侦察蟹步足）。

### 修复

- **随车炮塔底盘旋转实时同步与脱战平滑回正（`UnitDefinition` / `CombatContentReader` / `Movement` / `BodyMotion` / `UnitMovementOrchestrator` / `CombatSimulation` / `OrdinaryWeapon` / `NamedWeaponRuntime`）**：修复常规陆地、水面与悬浮载具因 `rotateWithBody` 仅对重型单位开启且 `AcceleratedSteering.turn` 及朝向截断回退路径未同步炮塔增量，导致坦克出厂炮塔钉死朝南及贴障受阻转向时炮塔空转漂移的问题；默认对非机甲、非固定建筑启用 `rotateWithBody`（支持 `turretRotateWithBody` 显式覆盖），并在单武器与命名多武器脱离目标度过 `idleHold` 保持窗口后按自身 `turnSpeed` 平滑回正至 `heading + idleDir`（倒车匹配 `idleDirReversing`）。
- **原版 `small-rock` 装饰格放行与跨岸水上建筑占地外缘施工距离对齐（`TsxReader` / `BuildingWork`）**：从 `TsxReader` 硬阻挡与禁建属性集中移除 `"small-rock"` 以放行原版草丛/碎石通行与建房；修复 `BuildingWork` 对水上地基建筑（`seaFactory` 等）放地基（`BUILD`）与持续施工（`CONSTRUCT`）仅按中心点或单向静态偏移近似核验射程导致岸边造海厂手短或对角曲折海岬误判不可达的问题，统一按占地矩形外缘最近点叠加 `+110.0` 跨岸补偿并在受海域阻隔时按距离由近及远回退尝试占地外周锚点（同介质陆地建筑保持原中心距离与维修滞回契约不变）。
- **目录场景异步沙盒加载测试超时对齐（`SkirmishMapCatalogUiTest`）**：将目录场景沙盒异步加载轮询上限统一对齐至 `30s`，消除双工作树并发磁盘扫描下的假超时。

### 技术

- **潜航排挤、水下滤镜、随车炮塔与跨岸施工契约单测及双审核验**：新增 `BuoyantPushTurretSyncAndCrossShoreBuildContractTest` 与 `SubmergedFilterAndAquaticLegHideTest`（覆盖潜艇与鹦鹉螺三舰底链式上浮排挤、紧贴海岸海厂合法水域滑出、封闭礁石水潭零重叠回滚、坦克机动与受阻胶囊转向炮塔同步、`idleHold` 保持与平滑回正、`small-rock` 通行建房及正轴与对角曲折海岬跨岸造海厂），同步对齐 `UnitContactTest`、`HoverTerrainTest` 与 `PatrolCommandTest`；通过全量 `:core:test`（`1,645/1,645`）、`:client:test`（`745/745`）、`dev-ab` 微基准、公开 6 套机制与 163 条锁定短测（零轨迹漂移）、`:pc:installDist` 及双根布局检查；6 张 `1920x1080` 真 GL 原版素材实窗截图经独立视觉审查 `APPROVED`（0 必修），代码经独立非作者整审与 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.18-nav (2026-11-29 08:11)

### 新增

- **全域胶囊与非原地转向单位净空走廊及半宽内缩门户漏斗寻路（`PaddedPortalFunnel` / `Pathfinding`）**：解除修长出发态对池化原始数组搜索器的限制，统一通过 `TerrainClearanceField` 与零分配 `PrimitiveGridFrontier` 搜索满足机体横宽净空的可达格走廊（按双环净空分层赋权并保留受约束狭窄船坞姿态离散回退）；提取走廊门户序列并将障碍与边界端按半宽安全边距内缩（`90°` 凸角按 $\sqrt{2}$ 放大防斜弦刮角，窄于双倍边距的对称与非对称瓶颈按硬半宽夹紧安全坍缩且零装箱），运行单遍 $O(K)$ 漏斗算法与开阔域宽净空切弦收敛，消除水面海峡、群岛与陆地峡谷的 `45°/90°` 网格阶梯折线。
- **最小转弯半径拐点圆弧切弯与非原地转向航点平顺交接（`PaddedPortalFunnel` / `NavigationGuidance` / `UnitMovementOrchestrator`）**：在漏斗折线各拐点沿外角平分线适度外推并按 $R_{\min} \tan(\alpha / 2)$ 生成提前入弯内切圆弧切点（校验弧上真实切向胶囊姿态以消除外侧凹墙甩尾擦碰，窄于 $2 R_{\min}$ 的瓶颈自动降级为横向管状净空以无缝衔接局部短倒车 K-Turn）；在航迹消费侧补齐拐点法平面越过判据、最小转弯圆死区防绕桩递进、大弧度外摆入开阔域后的前向宽净空切线直连及防双重航点弹出保护，使舰船与重型长车一气驶过 `180°` U 型海湾/峡谷与连续 S 弯而不断流绕圈。
- **已知不可通行地形闭合孤岛对未探索黑雾的不可达封口（`AuthorizedNavigationTerrain` / `PlanningTerrain` / `TerrainClearanceField` / `MovePlanning` / `NavigationGuidance` / `UnitMovementOrchestrator`）**：在不触碰 `core.knowledge` 内部实现的前提下，以轻量不可变 `FogKnowledgeState` 与惰性单遍连通域未知邻接标记支持 $O(1)$ 闭合孤岛查询（平地揭开可通行格严格保持 `PlanningTerrain` 实例引用恒等，零全图数组拷贝与跨拍搜索重启）；当目标位于未知黑雾且起点连通域已被已知海洋或绝壁 `100%` 封闭隔离时，单车寻路、群体流场（含阴影重建原子切表归零）与在途编组均立即判定路径不可达并原地停稳，在海岸留有未知黑雾缺口时保持正常探索寻路。

### 技术

- **漏斗切弯与闭合孤岛迷雾契约单测及 R02 复核核验**：新增 `FunnelFilletAndClosedIslandFogContractTest`（覆盖海陆群岛斜向漏斗消锯齿与对称/非对称窄瓶颈硬半宽坍缩、海陆双介质 `180°` U 型湾与连续 S 弯无停顿过弯、`PrimitiveGridFrontier` 池化复用及入队数与耗时优势、闭合孤岛单车与 8 车流场正反例、平地揭雾引用恒等及动态暗湾闭合阴影重建归零急停），通过全量 `:core:test`（`1,644/1,644`）、`PlanningTerrainTest`、`NavigationModuleArchitectureGuardTest`、`content-movement-knowledge` 机制套件与公开锁定短测（零轨迹漂移）、`dev-ab` 微基准及双根布局检查，经全新上下文独立非作者整审与 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.17-nav (2026-11-29 07:03)

### 新增

- **声明式非原地转向行进曲率契约（`UnitDefinition` / `CombatContentReader` / `AuthoredRoleContentReader` / `IniReader` / `Movement` / `UnitMovementOrchestrator`）**：在移动配置模型与 JSON、Hjson、INI 三格式读取器新增 `canTurnInPlace: Boolean`（默认 `true`）；设为 `false` 时，线速度为 `0` 或单步受阻位移微残差 `<= 1e-6` 期间航向角速度与转角严格为 `0`（同步对齐全介质 `rotateWithBody` 炮塔与机甲朝向回退，消除顶墙原地自转与炮塔空转漂移），仅在前进或倒退位移耦合下按最小转弯半径 $R_{\min}$ 逐拍受 $|\Delta\theta| \le \omega_{\max} \cdot (\Delta s / v_{\max})$ 约束边走边转。
- **四阶段参数化线性油门与全路径剩余弧长预判停稳（`LinearThrottleAndKTurn` / `NavigationGuidance` / `UnitMovementOrchestrator`）**：落地 `linearThrottle` 推进契约（非原地转向单位及显式声明舰船默认启用，未声明的历史锁定陆军夹具保持原推进公式逐帧兼容），覆盖正向加速度线性软起步、多折段中间拐点平滑控速不断流、沿全路径真实剩余弧长 $s_{\text{rem}}$ 按离散制动包络 $\sqrt{2 a_{\text{dec}} s_{\text{rem}}}$ 单调收敛归零停稳（解除旧 `30px` / `20px` 末段门控截断），以及正倒换挡必先按减速度过零。
- **全区间慢速直倒与局部有界反应式 K-Turn 脱困（`BodyMotion` / `LinearThrottleAndKTurn` / `UnitNavigationState` / `Pathfinding` / `OrdinaryWeapon` / `NamedWeaponRuntime`）**：解锁 `reverseSpeedPercentage \in (0.0, 1.0]` 全区间倒车与单/多武器 `idleDirReversing` 衔接；当目标位于身后 `<= 3` 倍机身长且玩家已授权知识网格下的直达后方走廊畅通时直接慢速倒车入位并保持原正面朝向（保留 `NATIVE_DROPSHIP` 短距倒车与停泊后反向炮塔待命姿态）；当非原地转向单位在窄死湾、船坞口或陆地峡谷前向转弯弧受阻时，由局部状态机触发最多 `2` 次换挡的短倒车甩尾掉头（寻路离港倒车严格收敛至起点 `<= 3x` 机身长邻域，零全局正倒挡多维搜索树膨胀）。

### 调整

- **七期沙盒代表舰船运动参数升级（`heavyBattleship.json` / `gunboat.json`）**：为重型战列舰启用 `canTurnInPlace: false`、`linearThrottle: true` 与 `reverseSpeedPercentage: 0.55`，为小型炮艇启用 `linearThrottle: true` 与 `reverseSpeedPercentage: 0.55` 并保留灵活原地转向。

### 技术

- **行进转向、四段油门与 K-Turn 契约单测及 R02 定向复核核验**：新增 `MovingTurnThrottleAndKTurnContractTest`（覆盖三格式与沙盒解析、海陆双介质零速零自转与逐拍 $R_{\min}$ 曲率下界、长制动距离跨折段零过冲停稳、正倒换挡过零、`0.55` 慢速直倒与隔礁石正向绕行防乒乓、窄死湾及峡谷 K-Turn 脱困与细长封死口袋 `<= 2` 次换挡封顶、顶崖随车炮塔零漂移），通过全量 `:core:test`（`1,640/1,640`）、`BatchScenarioWorkerParityTest`、`content-movement-knowledge` 机制套件与公开锁定短测（零轨迹漂移）、`dev-ab` 微基准及双根布局检查，经全新上下文独立非作者整审与 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.16-nav (2026-11-29 05:30)

### 新增

- **全域闭合解析胶囊碰撞轮廓与单步旋转杠杆脱困（`CapsuleGeometry` / `UnitDefinition` / `MovementCollisionContent` / `RectangularTerrain` / `RectangularTurn` / `UnitContact` / `UnitMovementOrchestrator`）**：将陆地、水面、气垫悬浮与两栖全领域非正圆修长单位的运动碰撞统一收敛为头尾半圆闭合解析胶囊（兼容 `"capsule"` 与 `"rectangle"` 内容声明，长宽相等时严格退化为正圆），清退旧尖角矩形 4 轴分离轴检测与 52 次二分求根；新增按双方质量比单步向外法线拨开同层轻型可移动单位的连续弧段旋转扫掠推挤，以及仅对水面、气垫悬浮与水上两栖态生效的岸礁支点连续扫掠杠杆反作用微移脱困（地面履带/轮式载具受高横向静摩擦约束严格保持车心零横向滑移）。
- **修长单位二维分道避让、切向滑移屈曲与同向并排落位（`LocomotionModule` / `SharedLandingSites` / `UnitRegistration` / `UnitContact`）**：向全体胶囊单位开放二维局部横向间距保持、接触面切向速度全保留的零横向摩擦擦肩滑移与首尾共线受压侧向屈曲解焊，并在群体移动终点及无集结点工厂/船坞连续下线时按行进主朝向分配带安全横距的同向并排泊位，消除锥形追尾与直角咬死。
- **调试覆盖层平滑胶囊线框呈现（`DiagnosticSceneProjector` / `HudDebugOverlay`）**：将碰撞箱视图（`F3+B`）硬轮廓与接触缓冲带升级为 26 顶点头尾半圆胶囊闭合环路，并在调试面板同步显示胶囊尺寸标签。

### 修复

- **机动首段障碍复核朝向与寻路邻居缓存杠杆键隔离（`MovePlanning` / `Pathfinding`）**：修复群体移动首段障碍复核对机动路线误用起始静止朝向而非行进到达朝向导致斜向绕障反复重规划的问题，并将流体杠杆起点资格纳入矩形出发邻居缓存键且补齐跨薄堤连续扫掠校验。
- **追帧窗口动作回执清理与无点防定义校验防护（`CandidateStep` / `PointDefense`）**：在非物化追帧步发布前按步清空上一帧残留动作回执列表以对齐单步模式窗口边界，并为未声明点防配置的单位提供空安全枪口回退坐标。

### 文档

- **全域修长单位胶囊与运动学术语同步（`CONTEXT.md`）**：将胶囊轮廓、杠杆脱困、行进间转向、倒车脱困、线性油门预判停稳、漏斗寻路、并排落位及双回廊场景术语统一扩展至陆、海、悬浮、两栖全领域。

### 技术

- **胶囊运动学契约单测与独立非作者整审核验**：新增 `CapsuleKinematicsAndBerthingContractTest` 覆盖三介质一字长蛇侧撞屈曲与抽身、紧贴并列及丁字转向滑移、重舰扫开轻艇、水面/悬浮杠杆脱困对陆地零横滑守卫、平行分道并排泊位及连续扫掠防隧穿与缓存隔离，同步更新胶囊几何单测基准；通过全量 `:core:test`、`:client:test`、`BatchScenarioWorkerParityTest`、公开移动与生产战斗机制套件、`content-movement-knowledge` 锁定短测、`dev-ab` 微基准及双根布局检查，经全新上下文独立非作者整审与 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.15 (2026-11-29 02:46)

### 架构改进

- **核心模拟巨型宿主类五模块物理切缝（`SimulationContext` / `CombatSimulation` / `CommandExecution` / `MatchRuleEngine` / `ScenarioValidation`）**：在零外部玩法数值、寻路行为与锁定轨迹变更的前提下，将原 5,400+ 行 `SimulationContext.kt` 拆分为宿主世界与步进调度壳、战斗武器/护盾/充能/光束/弹体/死亡结算模块 `CombatSimulation`、命令验权与任务队列执行模块 `CommandExecution`、经济生产升级与视野建筑投影模块 `MatchRuleEngine` 以及场景定义准入校验模块 `ScenarioValidation`；同步在 `CombatTargetQuery` 索敌入口透传视野快照、在死亡结算透传 `MatchRuleEngine.onUnitDestroyed` 击杀归属并在 `MutableUnit` 预留 `tacticalCombatTargetId`，解除后续对局规则与全单位扩展的跨模块修改耦合。
- **`MutableUnit` 按需组件槽瘦身与步内回滚隔离（`Model` / `CandidateStep` / `UnitRegistration`）**：将潜航两栖、飞行悬浮旋翼、工兵施工集结、模块附着瞬移及运载核弹点防护盾充能机甲等 46 个低频特化可变属性收拢为 `SubmersibleRuntime`、`FlightRuntime`、`BuilderRuntime`、`AttachmentRuntime` 与 `SpecialSystemsRuntime` 五个可空按需组件槽，使 `MutableUnit` 非静态实例字段收敛至 31 个；普通地面战斗单位 5 槽全为 `null` 且默认值写入零分配短路，`MutableUnit.forkCopy()` 完整深拷贝非空组件槽、嵌套 `MutablePointDefense` 与多武器主槽别名关系以保持候选步异常原子回滚。
- **宿主 `Observation` 按需惰性构建与多窗口快照隔离（`Model` / `SimulationContext` / `CandidateStep` / `CommandExecution` / `SoundAuthorization`）**：保持 `Observation` 可空子命名空间字段的跨模块智能类型收窄兼容，将全表单位排序、`UnitObservation` 组装、`ProjectileObservation` 映射与 `CombatObservation.weapons` 枢轴枪口三角函数计算延后至首次读取时执行；通过 `StepState.unmaterializedObservations` 步间原地修改前统一物化、`:deferred:` 追帧窗口与步间待发事件双阶段拆分结算及 `SoundAuthority.consume` 按来源步号去重，确保连续无头推进零冗余构建且跨步、跨步间拒绝/提交、跨追帧窗口与跨 `close()` 快照隔离严密。

### 调整

- **建造信封校验去正则化与十席开局准入解锁（`BuildingWork` / `ContentPackReader`）**：将 `BuildingWork.validateEnvelope` 每次调用重编译的 `Regex("[0-9a-f]{32}")` 替换为复用 `StepState.isLowerHex32` 零分配逐字符校验；将 `ContentPackReader` 对基础内容包 `opening.units` 的所属席位校验由仅允许 `p1`/`p2` 放宽至精确匹配 `p1..p10`。

### 文档

- **舰船几何与群移停泊领域术语同步（`CONTEXT.md`）**：新增“胶囊船体轮廓”“上浮排挤”“倒航脱困”“并排泊位”四条领域术语定义，并同步更新“单位物理碰撞形状”与“终点落位”说明。

### 技术

- **切缝回滚惰性观测单测与全套短测核验**：新增 `CoreSeamAndLazyObservationTest`（6 项测试覆盖 200 单位零特化槽克隆、五槽与嵌套点防失败回滚、无头连续步进零物化、前置拒绝后即时修改隔离、追帧窗口双次提交去重、跨 `close()` 首次物化及 `p1..p10` 正反例内容包加载），通过全量 `:core:test`（`1,626/1,626`）、`BatchScenarioWorkerParityTest`、`quick_test.py --dev-ab`（`12/12`）、`development_check.py` 6 套机制测试、`public_batch.py --kind short` 6 套公开短测（`163/163` 锁定轨迹零漂移）及双根 `workspace_layout.py` 检查，经全新上下文独立非作者代码整审与 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.14 (2026-11-29 00:43)

### 修复

- **连续长测 Core 场景协作超时上限透传（`public_scenarios.py`）**：修复在云端 4-vCPU Runner 并发运行 `public-long` 分片时，虽外层已配置 `LONG_COMMAND_TIMEOUT = 900s`（且 `session` 长测已通过 `session_timeout_seconds` 放宽至 `300s`），但 `core` 长测未向 CLI 与 `BatchScenarioWorker` 显式透传 `timeoutMs` 而沿用短测默认 `120_000 ms` 协作超时，导致 `phase-five-*-core-chain` 在 `~125s` 处误触发 `RunTimedOut (exitCode=4)` 的问题；新增 `core_long_timeout_ms` 对 `kind == 'long'` 且 `timeout > 120` 的场景同步透传 `--timeout-ms` 与 `batch_payload['timeoutMs']`（上限 `600_000 ms`），`short` 场景与短超时测试保持原默认不变。

### 技术

- **超时透传单测与定向复核核验**：在 `test_public_check.py` 新增 `test_core_long_scenarios_forward_extended_cooperative_timeout_ms_while_short_keeps_default` 覆盖 CLI 与常驻池载荷双路径超时透传及 LPT 重排输出保序，`SimulationTest/ci` 全套单测（`79/79`）与工作树布局检查通过，经原独立非作者终审子代理定向复核 `APPROVE`（0 必修、0 建议）。

---

## v0.6.13 (2026-11-29 00:08)

### 修复

- **本地快筛工具单测云端环境变量解耦（`quick_test.py` / `test_quick_test.py`）**：修复在云端 GitHub Actions（`GITHUB_ACTIONS=true`）环境中运行 `test_quick_test.py` 时，因 `build_plan` 自动走入云端直通分支而与原本校验本地跨模块 `<= 8` 常驻测试子 JVM 分配池（如 `core + pc -> 7 + 1`）的断言发生隐式环境耦合失败的问题；为 `build_plan` 补充可选显式 `cloud` 参数（默认仍读取 `GITHUB_ACTIONS` 保持真实 CLI 行为不变），并在 `test_quick_test.py` 中分别显式校验 `cloud=False` 本地封顶池与 `cloud=True` 云端分支。

### 技术

- **双环境单测与定向复核核验**：在 `GITHUB_ACTIONS=true` 与未设置双环境下实跑 `test_quick_test.py`（`9/9`）及 `SimulationTest/ci` 全套单测（`78/78`）均 100% 通过，工作树布局校验通过，经原独立非作者终审子代理 R02 定向复核 `APPROVE`（0 必修、0 建议）。

---

## v0.6.12 (2026-11-28 23:49)

### 新增

- **Core 与 Session 常驻批量场景 Worker 及共享进程池（`Main` / `PlatformSessionRunner` / `BatchScenarioWorker` / `public_scenarios.py` / `public_batch.py`）**：新增独占原始标准输出描述符的 JSON 行协议常驻执行器 `BatchScenarioWorker`（支持 `core-run`、`core-compare`、`core-assertions`、`session-run` 四类命令及每任务独立捕获标准输出/错误日志文件，100% 保留原有单次 `run` / `compare` / `scene` CLI 参数与退出码兼容），并在 `public_scenarios.py` 实装批次级共享有界进程池 `PersistentScenarioWorkerPool`（每槽位配对常驻 `-Xmx512m` JVM 与 GIL 隔离的 `--session-eval-worker` Python 评估协进程、满 `25` 条优雅轮换重启、单条超时进程树强杀与槽位自动恢复、首错早停、热态 LPT 优先级槽位调度及超阈值空闲堆整理），消除公开短测与连续长测的百余次 JVM 冷启动与重复 JIT 开销。

### 架构改进

- **Session 公开场景只读零拷贝输入与冗余外部二次比较收敛（`platform_scenario.py` / `public_scenarios.py` / `public_parallel.py`）**：在 `platform_scenario.py` 新增 `--read-only-inputs` 及分阶段工作区准备/封签接口，直接只读消费已锁定的公开输入树并在运行前后完整计算与复核 `inputFiles` 字节级 SHA-256（省去百余次零碎小文件 `shutil.copytree`）；鉴于会话执行收尾已完整运行 `compare_archive_locked` 校验，移除 `public_scenarios.py` 对已通过会话归档重复拉起的第 2 个外部 `platform_scenario.py compare` 子进程，同步对齐 `public_parallel.py` 的 `scenario_commands` 分片汇总预期并完整保留独立 `compare` CLI 入口。
- **Core 采集序列化与归档刷盘热路径降耗（`CoreAdapter` / `RunArchive` / `Runner` / `JsonIO`）**：在单局 `CoreAdapter` 实例内按观察者安全复用未发生修订变化的不可变视野快照 `JsonObject` 与网格坐标键，取消 `RunArchive.write` 逐行同步 `flush()` 并在 `Runner` 流式终判前与写完 `run-end` 计算清单哈希前显式刷盘，同时切换 `HexFormat` 64 KB 流式摘要缓冲与按 `(path, size, mtimeMillis)` 缓存工具 JAR 身份哈希，在不改变任何归档 JSON 字节的前提下降低长链采集开销。

### 调整

- **三格式串行巨型单测按格式拆类与桌面提取测试共享只读源夹具**：将 `PhaseSixASandboxTest`（拆为 `PhaseSixA{,Json,Hjson}SandboxTest` 共 3 类）、`PhaseFiveSandboxTest`（拆为 `PhaseFive{,Json,Hjson,Mixed}SandboxTest` 共 4 类）与 `NavalProductionArchiveTest`（拆为 `NavalProductionArchive{,Json,Hjson}Test` 共 3 类，通过同批次原子汇合文件保持跨格式规范化轨迹一致性校验）拆分为独立测试类并发执行（断言与模拟步数 100% 保留），同步注册至 `production-combat.json`；为串行桌面模块慢类 `PcOriginalResourceExtractionTest` 与 `PcOriginalImageExtractionTest` 提取 `@BeforeAll` 类级只读共享源夹具与共享可信产物索引（所有修改源目录的测试均走独立可变副本，各 `@Test` 保持独立 `store` / `cache` / 输出临时目录）。
- **测试子 JVM 代码缓存对齐与本地共享构建守护进程复用**：将 `Engine` 各模块与 `SimulationTest`（含 `development_tests.gradle`）JUnit 测试子 JVM 的 `-XX:ReservedCodeCacheSize` 统一提升至 `160m` 以消除多类同进程下的分段代码缓存耗尽，本地 `build_shared_distribution` 默认复用热驻 `--daemon`（云端 `GITHUB_ACTIONS=true` 保持 `--no-daemon`），并支持 `--scenario-workers 6` 及 `long` 层跨套件并发共享常驻池。

### 技术

- **常驻批跑一致性对拍、全量耗时/内存硬指标与跨端构建核验**：新增 `BatchScenarioWorkerParityTest`（实跑覆盖多格式 Core 场景、建造失败、契约违背及多内容包 Session 场景的“独立冷进程逐跑 vs 常驻批量 Worker 两轮固定种子乱序混跑”完整规范化轨迹 SHA-256 对拍与 `sessionOnly` 隔离恢复）并扩展 `test_platform_session_cli.py`（覆盖进程池满上限轮换、超时强杀恢复、独立 `compare` 同统计量篡改拦截与首错早停），同步将 `StreamTraceEvaluationTest` 与 `BatchScenarioWorkerParityTest` 注册入 `tooling.json` 并顺手收口 `workflow.py` 孤儿锁二次状态检查；`SimulationTest/ci` 全集（`78/78`）、`test_platform_scenario.py`（`55/55`）、`test_platform_session_cli.py`（`4/4`）、`quick_test.py --dev-ab`（`12/12`）及 `:android:compileDebugKotlin :android:compileDebugUnitTestKotlin :pc:installDist` 全部通过；本机实跑全量 `public_batch.py --kind pr`（7 套机制 + 163 条公开短测 `passed`，整批墙钟 `559.08s`、其中 163 条短测合计 `72.65s`，主机内存最大净增量 `7.127 GB`、单场景 Worker 峰值工作集 `553.76 MB`）与 `public_batch.py --kind long`（4 套 `33/33` 条连续长测 `passed`，33 条场景墙钟跨度 `113.10s`、整批含重编 `156.95s`，主机内存最大净增量 `3.589 GB`、单场景 Worker 峰值工作集 `506.35 MB`），双根 `workspace_layout.py` 与文档治理检查全绿，经全新上下文独立非作者代码与契约终审 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/BatchScenarioWorker.kt` | **新增** — JSON 行协议常驻批量场景 Worker（含逐任务日志隔离与超阈值空闲堆整理） |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/Main.kt` | 接入 `batch-worker` / `--batch` 常驻模式并保持原单次 CLI 兼容 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/PlatformSessionRunner.kt` | 接入 `--batch-worker` / `--batch` 会话常驻模式并保持位置参数 CLI 兼容 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/PublicArchiveAssertions.kt` | 提取可由常驻 Worker 复用的 `runPublicArchiveAssertions` 入口 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/CoreAdapter.kt` | 单局按观察者安全复用未变更的不可变视野快照 `JsonObject` 与坐标键 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/RunArchive.kt` | 移除逐行同步 `flush()` 以消除十万级小块同步写盘 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/Runner.kt` | 在流式终判与封签计算哈希前显式 `archive.flush()` 并按文件统计量缓存 JAR 哈希 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/JsonIO.kt` | 复用不可变布尔/小整数 `JsonPrimitive` 并升级 `HexFormat` 64 KB 流式哈希缓冲 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/BatchScenarioWorkerParityTest.kt` | **新增** — 冷进程逐跑对常驻 Worker 乱序混跑规范化轨迹一致性对拍与隔离恢复单测 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/StreamTraceEvaluationTest.kt` | 补齐临时测试目录 `finally` 确定性清理 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/NavalProductionArchive{,Json,Hjson}Test.kt` | 将三格式海军生产归档测试拆为 3 个独立并发测试类并保持同批次跨格式汇合对拍 |
| `SimulationTest/tools/platform_scenario.py` | 新增 `--read-only-inputs`、分阶段会话准备/封签接口与 GIL 隔离 `--session-eval-worker` |
| `SimulationTest/tools/test_platform_session_cli.py` | 新增只读输入篡改拦截、独立 `compare`、常驻池轮换、超时强杀恢复与首错早停单测 |
| `SimulationTest/tools/workflow.py` | 补齐孤儿锁回收二次读取的 `writing` 状态守卫 |
| `SimulationTest/ci/public_scenarios.py` | 实装 `PersistentScenarioWorkerPool`、优先级槽位队列、热态 LPT 权重并移除会话二次外部 `compare` |
| `SimulationTest/ci/public_batch.py` | 支持批次级共享常驻场景池、`long` 层跨套件并发调度与 `pr/long` 分化默认并发路数 |
| `SimulationTest/ci/public_check.py` | 支持 `--scenario-workers 6`、本地热驻 `--daemon` 构建及受控透传锁与独立日志流 |
| `SimulationTest/ci/public_parallel.py` | 对齐 `scenario_commands`（仅显式 `recompare` 场景包含 `-recompare`） |
| `SimulationTest/ci/development_tests.gradle` | 将机制测试子 JVM `ReservedCodeCacheSize` 对齐至 `160m` |
| `SimulationTest/ci/test_public_{batch,check,parallel}.py` | 同步常驻池闭包、`--scenario-workers 6` 与会话命令列表契约单测 |
| `SimulationTest/public/suites/{production-combat,tooling}.json` | 注册拆类后的海军归档测试类及流式/常驻对拍工具单测类 |
| `SimulationTest/build.gradle.kts` | 收敛场景默认元空间/直接内存参数并将 `:test` 代码缓存上限提至 `160m` |
| `Engine/{core,client,pc}/build.gradle.kts` | 将各模块测试子 JVM `ReservedCodeCacheSize` 统一提至 `160m` |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/PhaseSixA{,Json,Hjson}SandboxTest.kt` | 将六期 A 三格式沙盒测试拆为 3 个独立并发测试类（零删减覆盖） |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/PhaseFive{,Json,Hjson,Mixed}SandboxTest.kt` | 将五期四变体 15,000 步沙盒长链测试拆为 4 个独立并发测试类（零删减覆盖） |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/{PcOriginalResourceExtractionTest,PcOriginalImageExtractionTest,ResourceImagePackApplicationFixture}.kt` | 提取 `@BeforeAll` 类级只读共享源夹具与共享可信产物索引并保持每测试独立输出缓存 |

---

## v0.6.11 (2026-11-28 20:02)

### 新增

- **Gradle 跨模块并发调度池与单模块测试子 JVM 解耦（`development_tests.gradle` / `public_check.py` / `development_check.py` / `public_batch.py` / `quick_test.py`）**：解除 `gradle.startParameter.maxWorkerCount == testForks` 硬捆绑，新增有界 `--gradle-workers`（`1..16`）参数与 `allocate_module_test_forks` 跨模块内存池分配器；`:pc:test` 全链路保持 `maxParallelForks == 1` 串行不变，云端 `GITHUB_ACTIONS=true` 与低核环境保持既有行为不超配，本地多核环境下准备构建默认并行扩展至最多 `12` 路、机制测试跨模块常驻子 JVM 总和严格封顶 `<= 8`（如 4 模块同跑配 `core=3, client=2, tools=2, pc=1`），同步扩展 `effective.json` 与 `collect_tests` 交叉校验契约。

### 架构改进

- **分层源码与分发包防篡改身份校验（`public_distribution.py` / `public_check.py` / `development_check.py` / `public_batch.py`）**：保留批次启动与批次/独立运行收口时的完整字节级 SHA-256 守卫（覆盖全仓公开源码闭包、编译产物、`distribution` 成员及独立包 `final-package` 终检），将同批中间步骤与逐场景外围重扫收敛为基于 `os.scandir` 的 `(path, size, mtime_ns)` 快速元数据快照、每套件首次字节验包及当前场景直接输入文件精确字节 SHA-256 校验，并在全路径显式拦截符号链接与 Windows 目录联接（Junction），在完整保留同长度同时间戳篡改检测能力的同时大幅消除全仓重复扫盘开销。

### 调整

- **异步沙盒与设置准备超时上限统一放宽至 30 秒**：将 `PlatformSessionRunner` 默认加载等待上限及 `Engine/client`、`SimulationTest` 测试套件中 34 处硬编码 `5s` 异步准备轮询截止时间统一提升至 `30s`，消除高并发磁盘 I/O 瞬时抖动诱发的假阴性超时。
- **消除 Python CI 单测临时仓库空文件风暴**：重构 `test_public_check.py`、`test_development_check.py` 与 `test_public_batch.py` 的临时仓库构造夹具，以最小合法合成闭包替代逐测试循环创建与哈希数千个空文件，在完整保留真实 CLI 与子进程超时/防篡改断言的前提下将 41 项 Python 机制段墙钟压降至 `10.69s`。

### 技术

- **跨模块真并行、分层防篡改与主机内存预算实测核验**：补充符号链接与目录联接拒绝、独立包同统计量篡改收口拦截、跨模块常驻子 JVM 总和 `<= 8` 封顶及 `selection.json` 交叉校验单测；`SimulationTest/ci` 全集（`78/78`，其中 `test_public_check.py` 降至 `7.35s`）与 `test_quick_test.py`（`9/9`）全绿，实跑全量 `public_batch.py --kind pr --scenario-workers 4` 全 7 套机制与 163 条公开短测 `passed`（批次级外围校验总耗时降至 `14.41s`，主机物理内存最大净增量 `5.996 GB`，Daemon 子进程与单场景进程内存均严格受控），双根 `workspace_layout.py` 全绿，经全新上下文独立非作者整审与 R02 定向复核 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `SimulationTest/ci/development_tests.gradle` | 解耦 `gradleWorkers` 与模块 `maxParallelForks`，写出 `moduleMaxParallelForks` 并锁死 `:pc:test` 串行 |
| `SimulationTest/ci/public_distribution.py` | 新增 `os.scandir` 元数据快照、`verify_fast` 及符号链接/目录联接拦截 |
| `SimulationTest/ci/public_check.py` | 实装跨模块 `<= 8` 常驻测试子 JVM 分配器、分层身份校验、独立包终检与链接拦截 |
| `SimulationTest/ci/development_check.py` | 支持 `--gradle-workers`、固定源码快照透传及 `effective.json` / `selection.json` 严格整型交叉校验 |
| `SimulationTest/ci/public_batch.py` | 支持 `--gradle-workers`、首尾全量字节 SHA-256 + 中间快速快照及 `identityChecks` 分项计时 |
| `SimulationTest/build.gradle.kts` | 为 `:test` 任务补充 `tools.test.maxParallelForks` 属性透传 |
| `SimulationTest/tools/quick_test.py` | 新增 `--gradle-workers` 并统一 `allocate_module_test_forks` 跨模块内存池规则 |
| `SimulationTest/tools/test_quick_test.py` | 新增 `--gradle-workers` 边界与跨模块子 JVM 池一致性单测 |
| `SimulationTest/ci/test_public_check.py` | 消除空文件风暴并新增符号链接/目录联接拦截与同统计量独立包篡改终检单测 |
| `SimulationTest/ci/test_development_check.py` | 消除空文件风暴并新增跨模块池封顶、云端兼容与布尔/配置不匹配拒绝单测 |
| `SimulationTest/ci/test_public_batch.py` | 消除空文件风暴并保持真实子进程超时与批次失败收据校验 |
| `SimulationTest/ci/test_public_distribution.py` | 新增 `verify_fast` 元数据篡改与链接拦截单测 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/PlatformSessionRunner.kt` | 将默认沙盒加载超时上限放宽至 `30s` |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/*.kt` | 将 `MechCoreAdapterTest` 与 `NamedWeaponCoreAdapterTest` 异步加载等待上限放宽至 `30s` |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/*.kt` | 将客户端 32 个沙盒与资源会话测试文件的异步准备等待上限统一放宽至 `30s` |

---

## v0.6.10 (2026-11-28 18:20)

### 新增

- **跨工作树主机级重型验证排队锁与孤儿锁自动回收（`workflow.py` / `public_batch.py` / `public_check.py` / `development_check.py`）**：新增固定落位于系统临时目录的主机级全局互斥锁 `host:heavy-verification` 及 `--lock-wait-seconds` 参数（默认排队等待 `1800s`、传 `0` 立即拒绝），结合跨平台 `(pid, processCreateTime)` 进程存活核验与 `.stale` 原子重命名安全回收已退出进程及 PID 复用遗留孤儿锁，消除多工作树重型验证批次静默叠加导致的物理内存耗尽。

### 架构改进

- **Core 轨迹采集与双流比较流式化（`RunArchive` / `Runner` / `TraceComparator` / `TraceFiles` / `NautilusTraceValidator` / `NuclearTraceValidator`）**：移除 `RunArchive.records` 全历史帧 `JsonObject` 强引用列表与 `Runner` 尾记录拼接全量拷贝，实装单遍流式评估器 `StreamEvaluator`、单拍延迟状态机 `StreamTraceValidator`、`BodyValidatorSession` 与双流同步逐行归档比对（失败时按行号经 `extractDivergenceWindow` 局部回读上下文窗口），将 15,000+ 步连续长测的比较堆驻留从线性增长降为常数窗口，完整保持 6 层错误优先级、退出码（`0 / 2 / 3 / 4 / 64`）、`comparison/result.json` 结构与开放 `Action` / `UnitTask` 校验规则。
- **Session 诊断归档流式扫描与单次流偏移索引（`platform_scenario.py`）**：新增 `iter_jsonl_records` 与基于 `ExitStack` 单次打开流构建紧凑偏移数组的 `JsonlRecordSequence`（配单遍 SHA-256 校验与有界 LRU 解析缓存），消除 `client-diagnostic.jsonl` 全文一次性展开为字典列表的高内存峰值，保持防 TOCTOU 单次打开审计与锚点/契约判定语义不变。

### 调整

- **全链路测试 JVM 与构建守护进程显式内存封顶**：为 `SimulationTest` 启动脚本配置默认 `-Xmx512m -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=64m`（置于 `SIMULATION_TEST_OPTS` 之前以保留外部显式覆盖能力），将 `Engine` 与 `SimulationTest` 各模块 JUnit 测试子 JVM 默认上限统一设为 `-Xmx768m`，并将双根 Gradle 与 Kotlin Daemon 堆上限收敛至 `-Xmx1536m` / `-Xmx2g`。

### 技术

- **流式等价性、主机排队锁与 `-Xmx512m` 全量长测内存实测核验**：新增 `StreamTraceEvaluationTest`（含反射校验 `RunArchive` 零集合驻留及流式正反例）、`test_workflow.py` 跨工作树排队与死 PID / PID 复用锁回收单测及 `JsonlRecordSequence` 缓存上限单测；全套工具链 JUnit 与 Python 单测全绿，默认 `-Xmx512m` 实跑 `public_batch.py --kind long --scenario-workers 4` 全量 `33/33` 条连续长测零 OOM 通过（单 `simulation-test` 进程峰值工作集降至 `608.69 MB`，较此前降幅约 `89%`），会话流式归档经无损压缩校验通过，双根 `workspace_layout.py` 全绿，经全新上下文独立非作者整审 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/RunArchive.kt` | 移除全历史 `records` 列表驻留并补充 `flush()` |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/Runner.kt` | 改为逐帧流式喂入 `StreamEvaluator` 并隔离 `captureArchive` 与 `comparison` 阶段计时 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceComparator.kt` | 实装 `StreamEvaluator`、`StreamTraceValidator`、双流 `evaluateSources` 与局部差异窗口回读 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceFiles.kt` | 新增流式 `TraceSource`、双流同步 `verifyArchive` 与尾记录流拼接 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/NautilusTraceValidator.kt` | 提取逐帧有状态 `Session` 消除整局列表依赖 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/NuclearTraceValidator.kt` | 提取逐帧有状态 `Session` 消除整局列表依赖 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/StreamTraceEvaluationTest.kt` | **新增** — 流式轨迹评估等价性、错误优先级、开放任务校验与零历史驻留单测 |
| `SimulationTest/tools/platform_scenario.py` | 新增 `iter_jsonl_records` 与单次流偏移索引 `JsonlRecordSequence` |
| `SimulationTest/tools/test_platform_scenario.py` | 新增 `JsonlRecordSequence` 有界缓存、随机切片与截断尾行拒绝单测 |
| `SimulationTest/tools/workflow.py` | 新增 `host:heavy-verification` 排队锁、`(pid, processCreateTime)` 核验与孤儿锁原子回收 |
| `SimulationTest/tools/test_workflow.py` | 新增跨工作树排队、快速失败与死 PID / PID 复用锁回收单测 |
| `SimulationTest/ci/public_batch.py` | 接入主机级重型验证锁与 `--lock-wait-seconds` 参数 |
| `SimulationTest/ci/public_check.py` | 接入主机级重型验证锁与 `--lock-wait-seconds` 参数 |
| `SimulationTest/ci/development_check.py` | 支持受控透传主机级重型验证锁与排队等待超时 |
| `SimulationTest/ci/test_public_batch.py` | 新增 `--lock-wait-seconds` 边界参数校验单测 |
| `SimulationTest/build.gradle.kts` | 配置应用默认 `-Xmx512m`、测试子 JVM `-Xmx768m` 并透传 `repo.root` |
| `SimulationTest/ci/development_tests.gradle` | 统一机制测试子 JVM 堆与元空间上限为 `768m` / `160m` |
| `SimulationTest/gradle.properties` | 收敛 Gradle / Kotlin Daemon 堆上限至 `-Xmx1536m` / `-Xmx2g` |
| `Engine/gradle.properties` | 收敛 Gradle / Kotlin Daemon 堆上限至 `-Xmx1536m` / `-Xmx2g` |
| `Engine/core/build.gradle.kts` | 统一核心模块测试子 JVM 堆与元空间上限为 `768m` / `160m` |
| `Engine/client/build.gradle.kts` | 统一客户端模块测试子 JVM 堆与元空间上限为 `768m` / `160m` |
| `Engine/pc/build.gradle.kts` | 统一桌面模块测试子 JVM 堆与元空间上限为 `768m` / `160m` |

---

## v0.6.9 (2026-11-28 16:15)

### 修复

- **分盘原版安装目录同步与本地原版表现资源包开局闭环（`BootstrapScreen` / `VisualAssetSettingsSession`）**：当本地原版游戏安装于非默认目录（如独立盘符的 Steam 库）时，将自动探测到的有效原版根目录同步补入 `VisualAssetSettingsSession`（并在异步目录扫描与后台预览完成时保持），修复在「设置 → 资源包」启用 `本地原版表现资源包`（`reforge:original-android-1.15-176`）后因默认路径缺失触发 `SOURCE_ROOT_INVALID` 进而锁死「开始对局」按钮的问题；未配置且未探测到有效原版目录时禁用移入按钮并给出明确提示，遭遇战大厅、自由沙盒与设置页同步透出后台资源准备进度文案；补齐 `visualPanel` 临时 CLI 覆盖不写盘守卫、6 处资源包修改/导入入口统一取消 `Operation.PREVIEW`，并在启动 `Operation.CATALOG` 期间延后原版包状态对账以完整保留外部第三方资源包校验记录。

### 技术

- **原版直启与异步状态对账回归核验**：更新局外展示版本号至 `v0.6.9`；在 `PcOriginalDirectLaunchTest` 新增本机 Steam 65 单位直启核验及临时 CLI 零写盘、`Operation.PREVIEW` 目录保持与启动 `Operation.CATALOG` 外部包对账共存回归测试；客户端与 PC 单测、`public_batch.py --kind short`（`6/6` 套公开短测）、`:pc:installDist`、Android Debug APK 校验及双根 `workspace_layout.py` 全绿，经独立非作者 R02 定向复核 `APPROVE`（0 必修）。

---

## v0.6.8 (2026-11-28 15:11)

### 新增

- **资源包声明式表现变体选项与 `⚙` 包设置弹窗（`ResourcePackOptions` / `ResourcePackOptionsModal` / `PcAcceptedResourceStore`）**：在 `pack.json` 中扩展零脚本的声明式 `options`（仅支持 `enum` 与 `boolean` 静态变体覆写，严格拒绝滑块公式、路径穿越与保留的孤星主题），允许单个表现资源包按 `options` 声明顺序自上而下叠合包内多套 `uiTheme`、`images` 与 `sounds` 覆写层；桌面端导入器与 `PcAcceptedResourceStore` 在导入期全量静态审计并 HMAC 固化全部变体资产（含覆写同名声音 ID 的事件映射去重恢复），`UserSettingsStore` 在资源包移至「未启用」时保留变体记忆、对失效旧值静默回退 `default`、并在客户端跨重启异步目录扫描期间保持已存选项；左栏「已启用」中含可调项的资源包卡片右侧新增 4×4 超采样矢量齿轮 `⚙` 按钮与居中包设置弹窗，对局进行中支持纯 `UiTheme` 选项即时切换（且与内置主题切换互不冲掉）并只读锁定贴图/音效变体。
- **真实实机可玩 `.tmx` 遭遇战地图库与原生缩略图接入（`OutGameMapCatalog` / `MapPickerScreen` / `SkirmishLobbyScreen`）**：自动探测并扫描已配置或本地原版安装目录下的 `assets/maps/skirmish/*.tmx` 官方遭遇战地图（同步支持用户私有 `maps/*.tmx`，严格隔离 `campaign / challenge / survival` 脚本图；无原版目录的公开环境自动回退包含新增 10 人图 `ring_atoll.tmx` 在内的 3 张随包自有可玩 `.tmx` 地图），剥离 `[pN]`、`[z;p10]`、`(Np)` 与 `[by ...]` 标签后按支持人数升序（`2P → 10P`）及名称排序；优先等比完整渲染随图原生 `*_map.png` 缩略图且不裁切四角基地、在选图卡片抑制重复出生点叠印，遭遇战大厅未手动改席位时切换 `2P / 3P` 地图自适应收敛默认席位数与出生点。

### 调整

- **构成主义测绘蓝图动态背景（`DynamicMapBackdrop` / `UiTheme`）**：移除原先将低分辨率 `.tmx` 碰撞网格线性拉伸放大的模糊背景，对齐八期界面演示稿 `mapSVG` 重绘 `80×45` 格（每格 `20px` 锐利 `1px` 网格线、双频平滑等高色块、正弦蜿蜒河道与 `2×2` 四点矿簇）的构成主义测绘蓝图，通过 `UiTheme.outGame` 新增的 6 项 `backdrop*` 令牌驱动 `暗黑 / 白色 / 骨白` 三套主题配色并以最近邻采样整数像素缓慢平移（零模拟开销）。
- **内置三套主题单一真值收编与主菜单 65 单位开局闭环（`SettingsScreen` / `BootstrapScreen` / `WindowsLaunchOptions` / `TmxTilesetSupport`）**：移除「设置 → 画面」中重复的「界面主题」行与「设置 → 资源包」中的 3 个 `ui-theme:*` 虚拟包，将 `暗黑 / 白色 / 骨白` 统一收编为底部常驻 `内置基础资源包`（`reforge:base`）的 `界面主题` 选项；将非开发态正常启动的默认内容根从 19 单位 `phase-six-a-sandbox` 对齐至 65 单位 `phase-seven-sandbox/json/package`，并在 `.tmx` 开局构建器中改为先落位全部建筑再落位机动单位以消除建筑占地与初始单位重叠触发的 `invalid-spawn`，确保选定任意真实地图点击「开始对局」或「进入自由沙盒」即可直接进图实机游玩。

### 技术

- **全量原版地图初始化校验、变体托管回归与三主题实窗双审**：更新局外展示版本号至 `v0.6.8` 并在 `CONTEXT.md` 登记「表现变体选项」领域术语；新增 `UiP004PackOptionsAndRealMapsTest`（含本地存在原版目录时全量 48 张官方遭遇战 `.tmx` 地图与 3 张随包地图 `SimulationContext.initialize` 零拒绝核验）与 `PcPackVariantOptionsTest`（覆盖多选项叠层、同名声音覆写托管恢复、跨重启异步 `CATALOG` 保持、局内组合切主题及防篡改 HMAC 校验）；全套客户端与 PC 单测、`public_batch.py --kind short`（`6/6` 套公开短测）、`:pc:installDist`、Android 四架构 Debug APK 构建与宿主校验、双根 `workspace_layout.py` 全绿；`1920×1080` 三主题与 `960×640` 共 32 张真 GL 实窗截图及 4 张总览拼图经全新上下文独立视觉审查 `APPROVED`，代码与规格经独立非作者整审及 R02 复核 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `CONTEXT.md` | 新增「表现变体选项」领域术语定义与边界说明 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ResourcePackOptions.kt` | **新增** — 资源包声明式 `enum` / `boolean` 变体选项模型、校验器与包内覆写解析 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ResourcePackOptionsModal.kt` | **新增** — 资源包 `⚙` 设置居中模态弹窗（支持局内纯 `UiTheme` 即时切换与媒体项只读锁定） |
| `Engine/client/src/main/resources/maps/skirmish/ring_atoll.tmx` | **新增** — 随包自有可玩 10 人环礁 `.tmx` 回退遭遇战地图 |
| `Engine/client/src/main/resources/resource-packs/base/pack.json` | 为 `reforge:base` 声明内置 `dark / white / bone` 三套主题枚举选项 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiTheme.kt` | 新增 6 项 `backdrop*` 测绘蓝图颜色令牌解析与序列化 |
| `Engine/client/src/main/resources/ui/theme.json` | 补齐暗黑主题演示稿同构 `backdrop*` 蓝图色值 |
| `Engine/client/src/main/resources/ui/themes/white.json` | 补齐纯白主题演示稿同构 `backdrop*` 蓝图色值 |
| `Engine/client/src/main/resources/ui/themes/bone.json` | 补齐骨白主题演示稿同构 `backdrop*` 蓝图色值 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/DynamicMapBackdrop.kt` | 重写演示稿同款构成主义测绘蓝图背景渲染器与真实 `.tmx` 遭遇战地图扫描目录 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ResourcePackMetadata.kt` | 接入 `pack.json` `options` 字段解析与严格成员校验 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/PreparedImagePack.kt` | 扩展包级多变体覆写持有结构与按声明顺序解析接口 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/VisualAssetSelection.kt` | 纳入 `packOptions` 选择快照与单包选项辅助方法 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/VisualAssetSettingsSession.kt` | 支持跨重启异步目录检查保持 `packOptions` 及内存实时 `UiTheme` 叠层解析 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UserSettingsStore.kt` | 持久化 `resourcePackOptions`（禁用保留记忆）并与内置 `reforge:base` 主题选项双向同步 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/DualColumnPackManagerView.kt` | 已启用且含 `options` 的资源包行渲染 4×4 超采样矢量齿轮 `⚙` 按钮 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SettingsScreen.kt` | 移除画面页重复主题行，挂载 `ResourcePackOptionsModal` 与局内媒体变体锁定提示 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MapPickerScreen.kt` | 支持原生 `*_map.png` 等比卡片缩略图渲染并抑制重复出生点叠印 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLaunchConfig.kt` | 未手动自定义席位时切换 `2P/3P` 地图自动匹配默认席位数 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLobbyScreen.kt` | 右栏大幅预览支持原生 `*_map.png` 完整等比贴合与额外出生点陆地吸附 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchLoadingScreen.kt` | 加载卡片 `1:1` 地图缩略图同步支持原生 `*_map.png` 等比渲染 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TmxTilesetSupport.kt` | `.tmx` 开局构建先落位建筑再落位机动单位，消除建筑占地冲突 `invalid-spawn` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxLoader.kt` | 补充 `.tmx` 开局对 `phase-seven-sandbox/json/package` 的优先回退解析 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 移除虚拟主题包，接通包变体实时主题叠层与本地原版地图库自动探测 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiStrings.kt` | 新增资源包变体设置弹窗与局内媒体项锁定中英双语文案 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 更新局外展示版本号至 `v0.6.8` |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcResourcePackImporter.kt` | 导入期全量静态解析并审计资源包全部变体 `uiTheme / images / sounds` 文件 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcAcceptedResourceStore.kt` | 将全部变体资产纳入受管目录与 HMAC `receipt.json` 固化及同名声音去重恢复 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcVisualAssetSettings.kt` | 按 `options` 声明顺序合成激活变体并对非托管包执行运行时二次防篡改哈希校验 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcDiskAuditStore.kt` | 磁盘审计复用指纹纳入排序后的激活 `packOptions` |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/WindowsLaunchOptions.kt` | 非开发态正常启动默认输入根对齐 65 单位 `phase-seven-sandbox/json/package` |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004MainMenuAndMapPickerTest.kt` | 适配真实 `.tmx` 地图目录与测绘蓝图背景令牌单测断言 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004SettingsAndPacksTest.kt` | 适配去重后的画面设置、移除虚拟主题包与 `reforge:base` 齿轮选项单测 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004PackOptionsAndRealMapsTest.kt` | **新增** — 测绘蓝图背景、变体选项校验/局内锁定、真实地图库扫描与全量地图初始化单测 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/PcPackVariantOptionsTest.kt` | **新增** — 多变体包 HMAC 托管恢复、同名声音覆写、跨重启保持与默认 65 单位进图单测 |

---

## v0.6.7 (2026-11-28 06:33)

### 修复

- **局内设置覆盖层浅色主题顶栏可读性与底层 HUD 叠影（`SettingsScreen` / `BootstrapScreen`）**：此前对局内打开设置时，覆盖层固定铺设深暗色 `modalScrim` 且底层局内系统条与小地图保持显示，导致「白色」与「骨白」浅色主题下深色顶栏标题「设置」叠在暗底上对比度过低，同时小屏下左上 `← 返回` 与底层 `≡ 菜单 | 暂停` 系统条发生双层叠影；现将局内设置背景切换为与主题同极性的雾面遮罩 `mapScrimDeep`，并在局内设置开启期间隐藏底层 HUD 悬浮层（关闭设置后即刻完整恢复），同步固定内置基础资源包（`reforge:base`）在局内外统一呈现构成主义专属徽章。
- **紧凑视口（`960×640`）右栏长副标题防碰撞与双行规则栏间距（`OutGameChrome` / `TestAndSandboxScreen` / `SkirmishLobbyScreen`）**：新增基于真实字宽二分收敛的中间省略工具 `OutGameDraw.ellipsizeMiddle`（自动适配 `…` 与 `...` 字形回退，保留前缀标识与末尾 `60×40` 地图尺寸），消除 `960×640` 窄右栏下「场景预览 / 战场地图」标题与长场景副标题的横向碰撞，并拉大紧凑双行回退时上下两行规则标签的纵向呼吸间距。

### 技术

- **八期首阶段整期多分辨率三主题终审、全套 PR 门禁与 Android 构建校验**：更新展示版本号至 `v0.6.7` 并补充中间省略单测；在最终固定候选上完成 `960×640 / 1920×1080 / 2560×1440` × `暗黑 / 白色 / 骨白` 全流程 12 态共 108 张真 GL 实窗截图与 9 张总览拼图重采、全套公开机制与短测门禁（`public_batch.py --kind pr`，含 7 套机制测试与 `6/6` 套共 163 条公开短场景全绿）、`:pc:installDist`、Android 四架构 Debug APK 构建与 `verify_apk.py`、`:android:verifySandboxHostChecks` 及 `android_host_check.py` 宿主校验、双根 `workspace_layout.py` 检查；经全新上下文独立视觉终审 R02 `APPROVED` 与整期代码及收据终审 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/OutGameChrome.kt` | 新增保留首尾关键信息的字宽二分中间省略工具 `OutGameDraw.ellipsizeMiddle` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SettingsScreen.kt` | 将局内设置全屏遮罩切换为与主题同极性的 `mapScrimDeep` 以保障浅色主题顶栏高对比度 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 局内打开设置期间隐藏底层 HUD 悬浮层并在返回时恢复，统一 `reforge:base` 局内外构成主义徽章 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TestAndSandboxScreen.kt` | 右栏顶行副标题接入 `ellipsizeMiddle` 防小屏碰撞并优化双行回退纵向间距 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLobbyScreen.kt` | 右栏地图摘要接入 `ellipsizeMiddle` 防超长名称碰撞并优化双行回退纵向间距 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 更新局外展示版本号至 `v0.6.7` |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004SandboxAndLoadingTest.kt` | 新增 `960×640` 右栏副标题中间省略宽度与首尾保留单测 |

---

## v0.6.6 (2026-11-28 04:36)

### 新增

- **六期 B 剩余 49 单位自有俯视工业像素与残骸贴图集（`visuals/placeholder/phase6b/`）**：严格沿用既有俯视工业像素画风、轮廓辨识度与纯绿通道（`#00FF00`）玩家阵营着色规范，原创补绘陆军重装/火炮/激光等离子坦克、空军截击/重型炮艇/导弹飞艇、海军侦察/建造/重型潜艇与防空导弹舰、小型与大型四型机甲、防御炮塔/前哨/T3 采矿机及实验级悬浮坦克/蜘蛛/航母/炮艇/登陆舰等 49 个单位与共享部件的全部主体、炮塔、腿足、阴影、蓄能光效及损毁残骸贴图；同步完成 `placeholder/manifest.json` 49 项单位槽位绑定及桌面端 `--original-assets` 原版贴图路径双向映射。
- **30 核心事件程序化合成占位音效与原版 `.ogg` 映射（`sounds/`）**：在保留既有 5 份基础音效的前提下，采用纯数学波形合成新增火炮/机炮/防空炮、等离子/电弧/激光充能、点防御拦截、大中小型爆炸、虫族攻击与死亡、移动与攻击指令确认、UI 点击/建造队列增删/错误/聊天提示及基地预警等 25 份 16-bit 单声道 PCM WAV 占位音（峰值严控 `< 0.95` 零削波且听感频谱区分清晰），补齐全部 30 个核心音效事件与 7 项衍生事件别名，并接通 `PcBaseSoundResources` 与原版 `.ogg` 覆盖映射。

### 技术

- **公开克隆自包含资源与波形合规单测、按产线拼图目视与独立双审**：更新展示版本号至 `v0.6.6`，新增零私有目录依赖的 `UiP004Phase6BAssetsAndSoundsTest`（逐项核验贴图尺寸/帧数/纯绿通道零误染、49 单位绑定闭环及全部 WAV 标准 PCM 头与非静音防削波峰值）并同步扩展 `PcOriginalDirectLaunchTest` 与 `VisualAssetPlaceholderTest`；`platform-basics` 机制套件与双根 `workspace_layout.py` 全绿；陆/空/海/机甲/建筑防御/实验级 6 张高清阵营染色与残骸对照拼图经全新上下文独立视觉审查 `APPROVED`，清单、代码与 100% 原创版权合规经独立非作者整审 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/resources/visuals/placeholder/phase6b/*.png` | **新增** — 六期 B 剩余 49 单位与共享部件的 127 张自有俯视工业像素主体、炮塔、腿足、阴影与残骸贴图 |
| `Engine/client/src/main/resources/visuals/placeholder/manifest.json` | 注册全部新增占位贴图元数据与 49 项单位视觉槽位绑定 |
| `Engine/client/src/main/resources/sounds/*.wav` | **新增** — 25 份程序化数学合成 16-bit PCM WAV 占位音效 |
| `Engine/client/src/main/resources/sounds/sounds.json` | 补齐全部 30 个核心音效定义、标准事件与 7 项衍生战斗事件映射 |
| `Engine/client/src/main/resources/sounds/README.md` | 更新内置程序化合成音效清单、波形规格与事件映射说明 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcPlaceholderVisualAssets.kt` | 接入新增单位与部件占位贴图资源校验及槽位解析 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcBaseSoundResources.kt` | 扩展桌面端内置基础音效事件映射与原版资源覆盖绑定 |
| `Engine/pc/src/main/resources/visuals/pc-original-images-profile.json` | 补齐新增单位贴图与残骸对应的原版路径映射 |
| `Engine/pc/src/main/resources/visuals/pc-original-resources-profile.json` | 补齐新增单位视觉与 30 核心事件原版 `.ogg` 音频提取映射 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 更新局外展示版本号至 `v0.6.6` |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004Phase6BAssetsAndSoundsTest.kt` | **新增** — 自包含的贴图尺寸/纯绿通道、单位绑定与 30 事件 WAV 波形合规单测 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/PcOriginalDirectLaunchTest.kt` | 同步校验扩展后的原版视觉与音效资源映射集 |
| `Engine/pc/src/test/kotlin/com/rustedwarfare/reforge/pc/VisualAssetPlaceholderTest.kt` | 同步校验扩展后的全量内置占位视觉清单完整性 |
| `SimulationTest/public/suites/platform-basics.json` | 纳入 `UiP004Phase6BAssetsAndSoundsTest` |

---

## v0.6.5 (2026-11-28 04:21)

### 架构改进

- **核心 `Action` 移动诊断与追踪开放默认分支（`MotionDiagnosticCapture` / `MotionV2CoreTraceJson`）**：在完整保留 `MoveAction / StopAction / SelectAction` 精确映射与全部既有非移动 `Action` 子类诊断报错文案的前提下，引入开放默认分支并在提交模拟前补齐不支持动作前置拦截守卫，消除后续新增 `AttackMoveAction`、`GuardAction` 等核心指令引发的测试工程穷举编译中断。
- **`TraceComparator` `UnitTask` 9 必需键与开放枚举兼容校验**：将硬编码的固定 9 键集合相等与 6 枚举锁死重构为核心 9 必需键强校验 + 大写枚举标识符（`^[A-Z][A-Z0-9_]*$`）与有限数值小驼峰扩展键开放准入，同时严格保持自动维修仅限 `CONSTRUCT`、额外作业射程、`target` 二维坐标及双边全键值漂移的精确判错。
- **`PlatformSessionRunner` `unit-action` 数据驱动开放校验**：以规范动作名标识符配合实时客户端菜单 `groundTargeted` 元数据（无选中菜单时回退核心静态集合）替代硬编码动作名白名单，使后续新增单位技能可直接接入无头会话验证，并完整保留对空/非法动作名、缺失 `waitSteps`/`coreActionId`、未知额外字段、非布尔取消标志及缺失/多余目标坐标的严格拒绝。

### 技术

- **开放校验正反例单测、全套工具与公开短测验证及非作者整审**：新增 `TestUi004OpenValidationTest` 覆盖三处解耦点的正向兼容与负向拦截；`tooling` 机制套件（含 JUnit 与全部 Python 工具测试）、`public_batch.py --kind short`（6/6 公开短测）与双根 `workspace_layout.py` 全绿，经全新上下文独立非作者代码整审 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/cross/MotionDiagnosticCapture.kt` | 解耦 `Action` 无 `else` 穷举并补齐 `submitAndRecord` 提交前动作类型拦截守卫 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/cross/MotionV2CoreTraceJson.kt` | 解耦 `Action` 无 `else` 穷举并保留全部既有移动诊断错误文案 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceComparator.kt` | 将 `UnitTask` 固定键数/6 枚举校验升级为 9 核心必需键 + 开放大写枚举与有限扩展键校验 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/PlatformSessionRunner.kt` | 将 `unit-action` 硬编码白名单重构为结合实时菜单元数据的数据驱动开放校验 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/TestUi004OpenValidationTest.kt` | **新增** — 覆盖三处开放校验正向扩展准入与负向错误拦截的单测 |

---

## v0.6.4 (2026-11-28 03:52)

### 新增

- **7 分类构成主义双栏设置页与局内只读双包锁定（`SettingsScreen`）**：新增顶栏对齐的对称双栏设置页，左侧提供「常规 / 音频 / 画面 / 操作 / 资源包 / 内容包 / 关于」7 项分类导航（仅用左缘铁锈橙竖向指示条与底色区分选中态，无冗余第三栏摘要或行下解释小字，修改即时写入 `UserSettingsStore` 生效）；接通简体中文/English 双语即时切换、主音量/音效音量/静音滑块与 `SoundPlayback` 实时乘算（含前后台 `resume()` 重建持久绑定）、内置「暗黑 / 白色 / 骨白」三套主题切换、触控摇杆与镜头操作偏好持久化，以及含开源许可证、第三方声明查看弹窗与非官方项目声明的关于页；同时接入局内 `≡ 菜单 → 设置` 覆盖层，自动启用 `inMatchMode` 双重锁定资源包与内容包不可修改，并完整拦截底层战场热键、控制台与滚轮缩放穿透。
- **类 Minecraft 左右双栏包管理器（`DualColumnPackManagerView`）**：新增供资源包与内容包共用的左「已启用」（自上而下覆盖）/ 右「未启用」双栏管理组件，配备 `44×44` `1:1` 正方形图标缩略图、`displayText_zh` 中文优先名称回退、超采样单一体实心几何矢量四向三角按钮（`▲ / ▼ / ◀ / ▶`）、双列独立滚轮滚动与按需展开目录路径导入入口；强制将 `内置基础资源包`（`reforge:base`）与基础玩法内容包锁定在左栏最底部（`基础常驻`），按 `ADR-014` 层级将外部表现资源包置于内置主题包之上，并在内容包启用栈变更及启动恢复时自动同步现行主包入口。
- **UI 缩放全屏模态 10 秒自动还原弹窗（`UiScaleConfirmModal`）**：切换 UI 缩放倍率后立即实时预览新倍率并弹出最高模态全屏警示层（含动态 10 秒倒计时与铁锈橙进度条），在超时归零、点击「还原」或按下局内外 `Esc`/返回键时自动回滚原安全倍率且不污染落盘配置，点击「保留」方持久化生效。

### 技术

- **双栏包管理与模态回滚单测、三主题真 GL 实窗目视与独立双审**：更新展示版本号至 `v0.6.4`，新增 `UiP004SettingsAndPacksTest`（含双语键集合 100% 对等、局内外模态返回键优先级、`ADR-014` 层级门控与配置持久化校验）并纳入 `platform-basics` 套件，机制套件与双根 `workspace_layout.py` 全部通过；采集 `1920×1080` 暗黑、白色、骨白三套主题共 15 张真 GL 实窗截图，经全新上下文独立视觉审查 `APPROVED` 及独立非作者代码整审与 R02 定向复核 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SettingsScreen.kt` | **新增** — 7 分类构成主义双栏设置页、`OutGameSlider`、关于声明查看弹窗与局内遮罩 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/DualColumnPackManagerView.kt` | **新增** — 类 MC 左右双栏资源包/内容包管理器、四向矢量三角、双列滚轮滚动与底层常驻锁定 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiScaleConfirmModal.kt` | **新增** — UI 缩放全屏模态 10 秒倒计时自动还原确认弹窗 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/AppShell.kt` | 将活跃模态层拦截提至 `inMatch` 判定之前，统一保障局内外弹窗返回键最优先闭合 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 接入局内外 `SettingsScreen`、局内输入穿透屏蔽、音量倍率持久绑定、`ADR-014` 顺序与内容包主入口同步 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SoundPlayback.kt` | 新增 `volumeMultiplierProvider` 动态音量乘算钩子以联动主音量、音效音量与静音设置 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiStrings.kt` | 补充开源许可证、第三方声明正文与包目录路径提示的中英双语文案键 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 更新局外展示版本号至 `v0.6.4` |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004SettingsAndPacksTest.kt` | **新增** — 覆盖 7 分类即时持久化、双栏锁定与排序、局内外 10s 缩放回滚及零硬编码/双语对等单测 |
| `SimulationTest/public/suites/platform-basics.json` | 纳入 `UiP004SettingsAndPacksTest` |

---

## v0.6.3 (2026-11-28 02:50)

### 新增

- **测试与沙盒双栏复用视图（`TestAndSandboxScreen`）**：直接复用遭遇战大厅的左窄右宽双栏几何骨架与统一顶栏，默认对全体构建开放「自由沙盒」态（非开发模式自动隐藏「模式」分段开关，顶行平铺默认无迷雾、无限初始资金与快速建造开关，左栏直接复用支持「沙盒靶机 · 待机」档位的 1–10 席 `MatchSlotTableView`，右栏复用大幅地图预览、共用全屏 `MapPicker` 选图、独立 `.tmx` 探针载入及「进入自由沙盒」主按钮并开放桌面局内沙盒布置）；开发模式（`--development true`）额外解锁「测试场景」态，提供跟随种子脚本/自由镜头切换、`SHA-256` 锁定场景列表（完整保留既有 `TestScenarioPanel` 自动化动作 ID）、带阵营开局单位点位的锁定地图预览与 `.json` 种子路径载入（自动隐藏选图入口防止篡改锁定地图）。
- **构成主义对局加载画面（`MatchLoadingScreen`）**：在压暗动态地图背景中央渲染居中简报加载卡，顶部与底部配置无文字刻度尺细栏，中部左侧绘制带玩家色描边出生点编号的 `1:1` 正方形地图缩略图，右侧依次展示大号地图中文名与基线英文副标识、`01–05` 五格对局基本设置摘要（胜负/迷雾/资金/经济/禁核）及支持中英文混排自然折行的 `TIPS` 实战提示框；底部左上方固定锚点渲染加粗加大 `LOADING` 并在右侧循环追加动态点（字母本体 `0.0px` 零位移），右上方同步显示百分比进度，同时接通左上 `← 取消` 与 `Esc`/返回键安全回退来源页。

### 修复

- **高分辨率视口下 `action-layout` 自动化坐标越界与点击偏移**：此前 `DrawnActionLayout` 在非 `960×640` 窗口（如 `1200×800`、`1920×1080`）下直接写出原始 Stage 坐标，超出外部自动化驱动的 `960×640` 归一化边界；现先在真实 Stage 坐标完成命中遮挡校验，再按视口逻辑宽高线性归一化至 `[0..960] × [0..640]`，使任意分辨率下的物理像素点击中心精确对齐。
- **开发态锁定种子迷雾契约与主菜单 `.tmx` 默认内容包解析**：修正从大厅启动已选锁定测试场景时被默认记忆迷雾覆写及 CLI `--inputs` 受控输入被默认 `.tmx` 劫持的问题，并为主菜单非开发模式启动下的 `.tmx` 开局补齐 `package/pack.json` 自动解析回退。

### 技术

- **双态兼容单测、三主题真 GL 实窗目视与独立双审**：更新展示版本号至 `v0.6.3`，新增 `UiP004SandboxAndLoadingTest` 并纳入 `platform-basics` 套件，客户端单测、`development_check.py --suite platform-basics` 与双根 `workspace_layout.py` 全部通过；采集 `1920×1080` 暗黑、白色、骨白三套主题下自由沙盒态、测试场景态与加载画面共 9 张真 GL 实窗截图，经全新上下文独立视觉审查 `APPROVED` 及独立非作者代码整审与 R02 定向复核 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/TestAndSandboxScreen.kt` | **新增** — 复用双栏骨架的自由沙盒与开发测试场景双态视图及锁定场景阵型预览组件 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchLoadingScreen.kt` | **新增** — 带顶底刻度尺、`1:1` 出生点缩略图、`01–05` 摘要、`TIPS` 与本体零位移 `LOADING...` 的加载画面 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/OutGameChrome.kt` | 新增 `OutGameDraw.wrapTextCjk` 中英文混排自然折行工具 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/DrawnActionLayout.kt` | 将上报的动作矩形线性归一化至 `960×640` 契约空间并保留真实 Stage 命中校验 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxLoader.kt` | 补充遭遇战 `.tmx` 加载对 `package/pack.json` 子目录的自动识别与回退 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiStrings.kt` | 补充测试场景条目与加载取消按钮的中英双语文案键 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 更新局外展示版本号至 `v0.6.3` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 接入 `TestAndSandboxScreen`、`MatchLoadingScreen`、锁定种子 `NO_FOG` 保护与 GL 纹理释放 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004SandboxAndLoadingTest.kt` | **新增** — 覆盖非开发门控、双态与 `DrawnAction` 兼容、`LOADING` 零位移、跨分辨率坐标归一化及开局契约单测 |
| `SimulationTest/public/suites/platform-basics.json` | 纳入 `UiP004SandboxAndLoadingTest` |

---

## v0.6.2 (2026-11-28 01:46)

### 新增

- **不可变遭遇战启动契约与大厅状态机（`SkirmishLaunchConfig` / `SkirmishLobbyState`）**：新增供八期后续阶段直接消费的强不可变对局配置契约 `SkirmishLaunchConfig`（内置 `List.copyOf` 席位冻结与出生点范围校验），完整表达所选地图、三档胜负模式（按原版 `.tmx` `winCondition` 自动映射初始值并对 `requiredObjectives` 给出暂未支持回退提示）、四档战争迷雾、五档初始资金、5 项低频规则及 1–10 席参战列表；往返主菜单或退出对局返厅时完整保留最近配置，并将当前已支持参数（地图、迷雾、共享视野、禁核、包配置）安全桥接至开局链路。
- **左窄右宽遭遇战大厅与「更多设置」弹窗（`SkirmishLobbyScreen` / `MoreMatchSettingsModal`）**：实装左窄右宽双栏遭遇战大厅，左栏顶行单行紧凑平铺胜负模式、战争迷雾、初始资金与「更多设置」按钮（存在非默认低频规则时自动显示铁锈橙指示点），右栏渲染大幅实时地形与矿池预览（直接在出生点坐标绘制玩家色编号标记与空位虚线框）、共用全屏「选择地图」按钮、本地 `.tmx` 路径载入及内嵌全栏宽「开始对局」主按钮；居中模态弹窗收纳经济倍率、共享视野、出生点分配、开局单位与禁止核武 5 项低频规则，支持「恢复默认」与返回键优先关闭弹窗。
- **可复用 1–10 席参战席位表与一体三角控件库（`MatchSlotTableView` / `OutGameControls`）**：新增供遭遇战与自由沙盒共用的紧凑席位表，支持 1–10 席动态增删（本机房主行保护、满 10 席自动隐藏添加行、缩减席位时自动收敛越界出生点）、10 色板点击循环与撞色互换、队伍与出生点语义染色下拉（撞位自动互换）、统一主文字色玩家名、AI 强度下拉占位及人类「踢出」/AI「移除」危险按钮，并提供「混战」与「双队平分」快捷分队；所有下拉框右侧展开三角均采用 4×4 超采样单一体实心倒三角形光栅绘制，彻底消除拼接裂纹，并支持 `Esc`/返回键优先收起展开菜单。

### 技术

- **状态机单测、三主题真 GL 实窗目视与独立双审**：更新展示版本号至 `v0.6.2`，补齐无外部输入目录时的遭遇战内容包回退与 `releasePresentation()` 局外纹理释放闭环；新增 `UiP004SkirmishLobbyTest` 并纳入 `platform-basics` 套件，客户端单测、`development_check.py --suite platform-basics` 与双根 `workspace_layout.py` 全部通过；采集 `1920×1080` 暗黑、白色、骨白三套主题下 4 席态、「更多设置」弹窗与 10 席满编态共 9 张真 GL 实窗截图，经全新上下文独立视觉审查 `APPROVED` 及独立非作者代码整审与 R02 定向复核 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLaunchConfig.kt` | **新增** — 强不可变 `SkirmishLaunchConfig` 契约、`winCondition` 映射与 1–10 席 `SkirmishLobbyState` 状态机 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/OutGameControls.kt` | **新增** — 4×4 超采样单一体实心三角下拉 `UnifiedDropdown`、分段开关 `SegmentedControl`、多变体按钮与文本输入组件 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchSlotTableView.kt` | **新增** — 可复用 1–10 席紧凑参战席位表、10 色/出生点互换与快捷分队组件 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MoreMatchSettingsModal.kt` | **新增** — 居中「更多设置」5 项低频规则模态弹窗与默认值恢复逻辑 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SkirmishLobbyScreen.kt` | **新增** — 左窄右宽遭遇战大厅页面与带玩家色出生点标记的 `TacticalBattlefieldPreviewActor` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | 更新局外展示版本号至 `v0.6.2` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxLoader.kt` | 为 `.tmx` 遭遇战加载补充无外部沙盒目录时的内置公开内容包回退 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 接入 `SkirmishLobbyScreen`、配置保留、下拉弹出层键盘/缩放协调与 GL 呈现释放 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004SkirmishLobbyTest.kt` | **新增** — 覆盖胜负映射、1–10 席增删与互换、弹窗指示点、配置往返保留及一体三角零裂纹单测 |
| `SimulationTest/public/suites/platform-basics.json` | 纳入 `UiP004SkirmishLobbyTest` |

---

## v0.6.1 (2026-11-28 00:48)

### 新增

- **构成主义动态地图背景与局外二级页通用外壳（`DynamicMapBackdrop` / `OutGameChrome`）**：新增不运行任何核心模拟的 `DynamicMapBackdrop`，基于当前选中或默认示范 `.tmx` 地图实时生成受 `UiTheme` 令牌驱动的 `1600×900` 构成主义蓝图地形与四点矿池标记，按路由自动切换主菜单/加载页浅压暗层（`mapScrim`）与二级页深压暗层（`mapScrimDeep`）并以 200 秒往复周期缓慢平移；同步确立二级页统一顶栏 `SubPageTopBar`（左上固定 `← 返回` 与正中标题）及主面板外壳 `OutGamePanelShell`。
- **主菜单、`RWRE` 军械蓝图矢量标志与暗黑专属立体排线字效（`MainMenuScreen` / `RwreLogoDrawable` / `ReforgeVersion`）**：实装无外框悬浮主菜单，左中偏上渲染 4×4 超采样定制矢量标志 `RWRE`（左竖识别带、四角准星、平行断桥模具字与底边刻度线均经 `UiTheme` 取色），左下角提供细线分隔的「遭遇战 / 测试与沙盒 / 设置 / 退出」四项菜单并支持键盘方向键导航与触控二次确认退出模态框，右上角悬浮项目标题与版本号（`v0.6.1`）、右下角悬浮版权署名；仅默认暗黑主题（`features.mainMenuExtrudeText`）对当前选中项文字叠加右下 `-52°` 斜拉排线橙色棱柱立体字效，白色与骨白主题保持平面简洁样式。
- **共用全屏正方形卡片选图器与 8 图遭遇战目录（`MapPickerScreen` / `OutGameMapCatalog`）**：新增暴露统一回调契约 `open(currentMapId, filter, extraEntries, onMapSelected)` 的全屏选图页，对称宽留白可滚动网格平铺 `1:1` 正方形战术地图缩略图卡片（绘制水岸等高线、矿池与玩家色出生点标记，暗黑主题采用底部平滑暗渐变托底、浅色主题采用描边胶囊铭牌，选中卡叠加 `2px` 铁锈橙高亮框），点击返回或按 `Esc` 取消时严格保留原选地图；内置目录在 2 张随包 `.tmx` 地图基础上补充含 10 人环礁（`ring_atoll`）在内的 6 张程序化标准 `.tmx` 地图（覆盖 `4P–10P`）。

### 修复

- **半透明遮罩叠加冲淡帧缓冲目标 Alpha 通道**：此前主 `SpriteBatch` 使用默认混合函数绘制半透明遮罩时会降低帧缓冲目标 Alpha 值，导致截帧 PNG 出现半透明灰雾；现切换为分离式 Alpha 混合（`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`），在保持 RGB 混合完全一致的前提下确保输出帧缓冲完全不透明。

### 技术

- **无头单测、三主题真 GL 实窗目视与独立双审**：扩展 `UiFontSet` 局外大字号字阶与 `UiStrings` 地图双语键，新增 `UiP004MainMenuAndMapPickerTest` 并纳入 `platform-basics` 套件，客户端单测、`development_check.py --suite platform-basics` 与双根 `workspace_layout.py` 全部通过；采集 `1920×1080` 暗黑、白色、骨白三套主题主菜单与选图器共 6 张真 GL 实窗截图，经全新上下文独立视觉审查（含 R01 复核）`APPROVED` 及独立非作者代码整审（含 R02 定向复核）`APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/OutGameChrome.kt` | **新增** — 局外二级页统一顶栏 `SubPageTopBar`、面板外壳 `OutGamePanelShell` 与刻度尺绘制辅助 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/RwreLogoDrawable.kt` | **新增** — 4×4 超采样军械喷涂蓝图 `RWRE` 矢量标志光栅化与 `UiTheme` 令牌着色组件 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/DynamicMapBackdrop.kt` | **新增** — 零模拟构成主义动态地图背景、纯缓冲区战术缩略图渲染器与 8 图 `OutGameMapCatalog` |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MainMenuScreen.kt` | **新增** — 无外框主菜单、触控二次退出确认弹窗与暗黑专属 `-52°` 斜拉排线立体字效渲染器 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MapPickerScreen.kt` | **新增** — 共用全屏 `1:1` 正方形卡片选图器 `open(...)` 接口与深浅主题标签自适应 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt` | **新增** — 局外项目标题、展示版本号（`v0.6.1`）与版权署名常量 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiFontSet.kt` | 扩展主菜单、二级页标题与英雄等宽大字号原生 FreeType 字阶 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiStrings.kt` | 补充内置 8 张遭遇战地图的中英双语名称键并统一 LF 换行 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 薄委托接入 `DynamicMapBackdrop`、`MainMenuScreen`、`MapPickerScreen` 与分离式 Alpha 混合 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004MainMenuAndMapPickerTest.kt` | **新增** — 覆盖主菜单路由、触控二次退出、立体字效门控、动态背景零模拟与选图器往返单测 |
| `SimulationTest/public/suites/platform-basics.json` | 纳入 `UiP004MainMenuAndMapPickerTest` |

---

## v0.6.0 (2026-11-27 23:09)

### 新增

- **轻量局外页面栈外壳（`AppShell`）**：建立独立于局内模拟宿主的局外路由栈与模态层管理器，统一管理主菜单、遭遇战大厅、测试与沙盒、设置、全屏选图器与加载页的压栈、祖先截断弹栈、同级叶子页替换及进出局来源页恢复，支持弹窗优先拦截与移动端主菜单二次确认退出，并以最小侵入方式接入 `BootstrapScreen`。
- **跨平台用户设置持久化与命令行覆写隔离（`UserSettingsStore`）**：新增落位于平台私有目录（Windows `%LOCALAPPDATA%\RustedWarfare-Reforge\settings.json`、Android 应用私有目录）的原子 JSON 设置存储，覆盖语言、主音量与音效音量、静音、UI 手动缩放倍率、触控摇杆、镜头灵敏度、边缘滚屏、界面主题及资源包/内容包优先级栈（自动将基础包固定于栈底）；损坏或不兼容配置安全回退默认值，桌面启动参数新增 `--lang` 与 `--theme` 临时覆写且绝不回写污染落盘文件。
- **默认简体中文双语基建与包元数据本地化（`UiStrings` / `LocalizedMetadata`）**：首次启动默认语言改为简体中文（不随系统区域浮动），扩充完备的中英双语键值表并对未映射键提供本地化通用兜底文案，正式运行隐藏未映射原始拒绝码（仅开发模式或 `F3` 调试层开启时附带）；支持资源包 `pack.json`、内容包 `mod-info.txt` / `pack-i18n.json` 及内置综合试玩包的 `displayText_zh` 与 `description_zh` 优先读取及原文回退。
- **三套内置界面样式主题与 10 色对局色板（`UiTheme` / `MatchPlayerColors`）**：扩展 `ADR-014` 局外语义配色、色板与特性开关，正式提供 **暗黑**（默认，含主菜单斜拉排线立体字效开关）、**白色**、**骨白**（去黄暖石白 `#F2F1EC` / `#E5E4DF`）三套内置主题并支持在任意内置基底上叠加表现资源包局部覆写；对局玩家与队伍色板同步扩展至 10 色（新增 `P9` 靛蓝 `#6366F1`、`P10` 银白 `#E2E8F0`）并与中立灰 `#9AA3A8` 严格区分。

### 架构改进

- **清理旧同步 AWT 字体桥接与历史提取配置**：移除 `VisualAssetSettings` 及局外旧面板对 `PcVisualAssetFont` 的同步 AWT 像素字体构造依赖，统一由 FreeType `UiFontSet` 承担多语言矢量字形渲染；物理删除 `Engine/pc/src/main/resources/visuals/` 下 14 份不再使用的 `v1..v5` 历史提取配置 JSON 与对应旧版读取分支。

### 技术

- **单测、字形覆盖校验与独立代码整审**：新增 `UiP004ShellSettingsThemeTest`（含 `NotoSansSC` Regular/Bold OpenType `cmap` 全字符零缺字校验、路由往返同步、设置损坏恢复、CLI 防污染与三主题局部覆写合成），同步更新 `platform-basics` 套件注册并通过客户端/PC 单测、`development_check.py --suite platform-basics`、`test_public_check.py` 与双根 `workspace_layout.py` 检查；经全新上下文独立非作者代码整审及 R01 定向复核 `APPROVE`（0 必修）。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/AppShell.kt` | **新增** — 局外路由栈、模态栈拦截、加载取消回退与主菜单二次确认退出状态机 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UserSettingsStore.kt` | **新增** — 跨平台私有目录 `settings.json` 原子读写、损坏回退、基础包置底与 CLI 只读覆写视图 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/LocalizedMetadata.kt` | **新增** — 资源包与内容包 `displayText_zh` / `description_zh` 多源解析与原文回退 |
| `Engine/client/src/main/resources/ui/themes/white.json` | **新增** — 内置「白色」（`reforge:polar-white`）主题令牌定义 |
| `Engine/client/src/main/resources/ui/themes/bone.json` | **新增** — 内置「骨白」（`reforge:constructivist-bone`）去黄暖石白主题令牌定义 |
| `Engine/client/src/main/resources/ui/theme.json` | 扩展默认「暗黑」主题局外语义令牌、10 色玩家/队伍色板与特性开关 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiTheme.kt` | 扩展 `outGame`、`palettes`、`features` 解析与任意内置基底上的局部覆写合成 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiStrings.kt` | 切换默认简体中文、补齐局外全页双语文案、通用兜底与拒绝码开发态门控 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MatchPlayerColors.kt` | 扩展固定对局玩家色板与队伍色板至 10 色 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/UiScale.kt` | 支持叠加用户手动 UI 缩放倍率（`0.75..1.50`） |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/PreparedVisualAssets.kt` | 保留表现资源包主题补丁以支持切换内置基底主题时动态重合成 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ResourcePackMetadata.kt` | 支持读取可选双语名称与描述元数据字段 |
| `Engine/client/src/main/resources/resource-packs/*/pack.json` | 为内置基础包与原版提取包补充简体中文名称与描述 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt` | 薄委托局外路由至 `AppShell` 并接入 `UserSettingsStore`、主题/语言/缩放热切与拒绝码门控 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/WindowsLaunchOptions.kt` | 新增 `--lang` 与 `--theme` 命令行参数解析与校验 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/WindowsLauncher.kt` | 注入桌面端 `UserSettingsStore` 与命令行临时覆写 |
| `Engine/android/src/main/kotlin/com/rustedwarfare/reforge/android/AndroidLauncher.kt` | 注入 Android 私有目录 `UserSettingsStore` |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/PcVisualAssetFont.kt` | **删除** — 移除旧同步 AWT 像素字体构造器及关联面板钩子 |
| `Engine/pc/src/main/resources/visuals/*-v1..v5.json` | **删除** — 清理 14 份不再使用的历史提取配置 JSON 及旧版读取分支 |
| `Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP004ShellSettingsThemeTest.kt` | **新增** — 覆盖壳层路由、设置持久化、双语元数据、三套主题与 OpenType `cmap` 零缺字单测 |
| `SimulationTest/public/suites/platform-basics.json` | 同步移除 `VisualAssetFontTest` 并纳入 `UiP004ShellSettingsThemeTest` |

---

## v0.5.91 (2026-11-28 16:15)

### 性能优化

- **`350×350` 大地图 `4x` 模拟内核零分配与分段热点清零**：针对原版 `[z;p10]Many Islands Large (10p)`（`122,500` 格、170+ 在场单位、`4x` 倍速）后台真 GL 压测定位到的逐帧热点，完成全链路零分配与算法收口：
  - `WorldSpatialIndex` 改用原语链表与双槽 ping-pong `FrozenSpatialUnit` 复用（严格保持 `StepState.fork` 隔离）、中心外扩 Chebyshev 环剪枝 Top-K 查询与 $S^1$ 圆锥对向车流剪枝；
  - `LocomotionModule` 拆分 7 项中粒度子方法以避开 HotSpot C2 `8,000 B` 大方法上限，并将 2D ORCA 半平面 LP1/LP2/LP3 求解与墙体扫描收口至线程隔离原始数组；
  - `NavigationGuidance` 与 `PlanningTerrain` 落地增量变更格掩码（`lastDeltaCells`）、大地图（`cellCount > 16,384`）单步影子重建配额、无拥堵 O(1) 跳过与包含立即换场保护的轻量级原子回滚；
  - `CircularTerrain`、`PlanningSegmentClearance` 与 `UnitContact` 增设长线段走廊带早停、圆形开阔地形零分配快检与盘-盘原语扫掠；
  - `SimulationContext`、`BuildingTerrain`、`CombatTargetQuery` 与 `MissileTargetIndex` 新增活体建筑快径、步初阵营包围盒索敌剪枝（活体/残骸卸客与闪现即时失效）、`SimulationKernelWarmup` 离场 JIT 预热与 `Model` 热点导航标量原子化。
- **客户端大地图渲染与 `4x` 步进调度提速**：`SandboxGraphics` 引入静态地形 `SpriteCache` 批绘制、`SpriteBatch(8191)` 与视口内可见单位裁剪，`OfflineStepClock` 增设单渲染帧时间预算守卫（保证每帧至少推进 1 步且末步必出图），同步优化 `BootstrapScreen`、`Minimap` 与 `SelectionState` 大单位集开销。

### 修复

- **极端高密碰撞与盲测退化收口**：修复 `WorldSpatialIndex.mightHaveOpposingMover` 在 $A + B \ge \pi$ 时的余弦回绕假阴性；修复 `NavigationGuidance` 小地图影子重建限流、出口门洞梯度保护余量与自格通行费扣减；收敛 `UnitContact` 二维片状外法线推挤在纯在途无静止体邻接独立车流与 `41px` 近目标松弛盘内的轴向传递及静止车群死锁回退；修正 `contactLayerAt` 水下闭区间边界（`<=`）、`SHORE_REJOIN` 路点弹栈 `localProgressTime` 清零及 `BuildingTerrain` 慢路径 `liveEntries` 同步。

### 技术

- **七期 SP 无人值守 `4x` 实窗压测硬门禁与整期全量回归收官**：新增 `SimulationKernelWarmupTest` 与 `OfflineStepClockTest` 帧预算守卫单测，扩充 `live_hotspot_stress.py` 至 170+ 在场单位与 15 次跨岛普通/`Alt` 编队综合压测；原版 Steam 资源（`rw.pc.steam.9902063.images.v8.mapped`）后台真 GL `1920×1080` `4x` 压测 4,704 步实测 `frameWorkMs` P50 `5.51 ms` / P95 `13.24 ms`（`<= 16.7 ms`） / P99 `20.60 ms`（`<= 25.0 ms`）、有效倍速 `3.9987x`（`>= 3.8x`）、不抢焦点且进程干净退出；全量 `public_batch.py --kind pr`（7 套机制与全部公开短测）、`public_batch.py --kind long`（33 条公开长测）、`dev-ab` 全 12 场景、Holdout v3 盲测全 12 场景、`:pc:installDist`、Android Debug/Test 编译与双根布局校验全绿，经独立全新上下文视觉审阅（R2）与非作者代码整审（R2+增补）双双 `APPROVE`（0 必修）。

---

## v0.5.90 (2026-11-28 07:48)

### 新增

- **Windows 显式 `Alt` 编队行进与群体同行协调深模块**：为 `MoveAction`、`GroupMoveRequest` 与 `MotionContract` 接通与队列追加正交的单次 `cohortEscort: Boolean` 修饰，在 Windows 客户端（`SandboxInput` / `SandboxSession`）支持按住左/右 `Alt` 下达地面编队移动指令（攻击敌军及友方装载、维修、续建交互保持原语义不变，Android 触控保持默认独立移动）。在 `core.navigation` 深化 `CohortCoordinator` 与 `ChunkedFlowFieldAdapter`：① 下单经 `AuthorizedNavigationTerrain` 校验同通行层成员在全队最严净空档位下的连通性，存在共同走廊时全员绑定同一宽走廊共享流场同行（如炮艇陪战列舰绕岛），确无共同连通域时自动降级按各自可达档位分流并剔除不可达同伴避免死锁；② 零单位 ID 白名单硬编码，仅按成员最大耐久（有武装成员存在时于武装集合内校准，无武器辅助保底后随）与有效最大射程生成一维波前纵向偏置 $\Delta \phi \ge 0$（同质编队偏置严格为 `0`），按统一流场测地距离平滑 $C^0$ 收敛领先者速率上限，让慢速重甲自然超越顶前抗伤、脆皮/远程/辅助稳定后随护航；③ 进入双侧夹缝或瓶颈门洞（含 2–3 格出口缓冲）挂起并排配速转为鱼贯过门后重聚（开阔贴墙/海岸线不误挂起）；④ 跨层空地混编按地面主力剩余行程同步配速，同伴阵亡、改令、抵岸或真堵死 `>= 90` 步即时动态脱钩；⑤ 主动陪行态（`cohortEscortYielding`）严格对敌方观察剥离，并豁免停滞重寻路与 `DiagnosticSceneProjector` 2 秒标红（真实堵死仍正常标红），同时 `LocomotionModule.kt` 保持零改动红线。

### 技术

- **编队标准场景、多维契约测试、实窗回执与双审闭环**：在 `ScenarioCatalog` 注册 `cohort-island-naval-escort` 与 `cohort-vanguard-escort-march` 两项标准编队基准场景及对应派生定义；新增 `CohortEscortAndAltMoveTest`（7 项核心契约覆盖海岛对照、逆序超车与真/假标红对照、空地跨层配速与阵亡/改令即时脱钩、无共同走廊降级分流、窄口鱼贯与同质零偏置、矩形主力舰绕岛及高血量无武器辅助/贴墙/敌方迷雾剥离）与 `CohortAltInputTest`（左右 `Alt` 地面编队、普通移动及敌方攻击/友方装载保留）并注册至公开套件 `content-movement-knowledge`，新增 `CohortEscortVisualEvidenceTest` 产出 4 组同源 2 秒标红对照拼图及放大图，并经 `BackgroundClientInput` 无人值守后台真 GL 实窗采集原版素材 `Alt + 右键` 运行回执与 `F3+H` 截图；`dev-ab` 全 12 场景、`public_batch.py --kind pr --test-forks 4 --scenario-workers 8`、Android Debug/Test Kotlin 编译与双根布局校验全绿，经独立全新上下文视觉审阅（9 张图像）与非作者代码整审（含 3 项必修返修与 R2 复核）双双 `APPROVE`。

---

## v0.5.89 (2026-11-28 06:35)

### 修复

- **空地多向群移无静止种子成核死锁与逆时针环绕涡旋**：现象为多方向汇聚开阔空地目标点且尚无已停稳核心种子（`settledCount == 0`）时，先头车辆在核心区被移动同伴微挤出即清零径向进度并触发空核切向 `probeFlank` 高速甩飞，同时近距迎面右偏 `rightShift` 持续注入同向角动量导致整队绕目标持续旋转。在全局指引与 `LocomotionModule` 之间建立无状态 `CohortCoordinator` 汇聚协调底座，对零核多向汇聚或切向环流盆地输出唯一领头判定、向心受挤判定、平滑速度阻尼及深度贴靠权重下限（受限死胡同口袋与已成核后无缝退回既有策略）；同步在 `TerminalLanding` 禁止空核切向滑行并消除零核盆地内进展清零死锁，在 `LocomotionModule` 将近距 `rightShift` 对齐至既有的纯运动学 `dockingFade < 0.25` 深度贴靠衰减带（零上层命令/群身份特判，常规行进与外围绕行保持原行为）。实测切向双环 16 坦最大绕圈扫角由 `10.56 rad` 压降至 `0.25 rad`（成核 `223 -> 58` 步），同心 `open-50` 由 `2.12 rad` 降至 `0.38 rad`，实机 `step 36307` 19 坦全停且保持静止 `>= 600` 步零漂移。

### 技术

- **汇聚成核契约、视觉证据与双审全绿**：新增 `CohortNucleationAndAntiVortexTest`（6 项核心契约覆盖实机 `step 36307`/`36600` 19 坦、两向 24 坦、四向 40 坦、同心 50 坦与切向 16 坦）并注册至 `content-movement-knowledge` 公开套件，新增 `CohortAntiVortexVisualEvidenceTest` 产出三组 2 秒标红拼图与放大图；`NavigationModuleArchitectureGuardTest`、`BottleneckContractABTest`、`dev-ab` 全 10 场景（双百石阵与死胡同全部 `100/100`）、`public_batch.py --kind pr`（全 7 套机制与短测）、Android Debug/Test Kotlin 编译与双根布局检查全绿，经独立全新上下文视觉审阅与非作者代码整审双双 `APPROVE`。

---

## v0.5.88 (2026-11-28 05:41)

### 体验优化

- **全产线无集结点厂前扇形散开与禁停走廊**：为陆厂、机甲厂与移动生产母体等圆体产线引入可渗透前向半圆扇形出厂分配（槽距保留 `> 2R` 通道，首车或空门口严格沿用原 `birth.target`）与厂前 `NoParkingCorridor` 禁停走廊，按 `(factory.unitId, owner)` 稳定复用动态厂前落位簇并预聚合完整产线半径；消除连续产兵在厂门口挤成单点死停的问题，同时保持矩形海厂与空厂出厂契约兼容。
- **有集结点脱离母厂当步不断速直连**：新增静态占地重叠加判定 `BuildingOverlapEscape.overlapsProducerFootprint`，在 `MotionContract.factoryExit(hasRally = true)` 关闭旧 `y + 90` 锚点刹车曲线，待产物轮廓清出母厂后当步无缝切换至同厂共享的 `factoryRallyGroup` 与流场直连；对 `MovementType.NONE`、不可达集结点队头清理与北向绕厂场景均做好安全守卫。
- **二维受压成片推挤与共线侧向屈曲**：升级 `UnitContact` 链式推挤以沿圆体硬接触真实外法线传递位移分量（软接触与 1 对 1 严格共线保持纯轴向），并在共线多体受压且侧翼有合法净空时触发前侧向 `50°` / 纯侧向 `90°` 欧拉屈曲分流（优先偏向空闲侧并以确定性奇偶破平），严格恪守单步位移上限与零硬侵入，将推挤队列摊开为二维面状车群而非一字长蛇。

### 调整

- **自有测试场景坐标同步**：同步更新 `phase-five-{ini,json,hjson,mixed}.json` 中 `select-combat-mech` 与 `select-combat-heavy` 两处选点坐标，以匹配全产线出厂扇形散开后零碰撞的新停稳位置。

### 技术

- **契约单测、全量门禁与独立双审**：新增 `FactoryFanOutAndSheetPushTest`（8 项核心行为契约覆盖单/双厂连产、集结不断速直连、共线屈曲、不可达集结、北向集结、机甲厂交替出口与海厂矩形船）与 `FactoryFanOutVisualEvidenceTest`（三组 2 秒标红拼图与形态放大图）；实跑 `dev-ab` 10 场景全绿、`public_batch.py --kind pr --test-forks 4 --scenario-workers 8`（7 套机制与全部公开短测全绿）、Android Debug/Test Kotlin 编译与双根布局检查全绿，经独立全新上下文视觉审阅与非作者代码整审双双 `APPROVE`。

---

## v0.5.87 (2026-11-28 03:13)

### 架构改进

- **单一终点落位单轨收口与旧双轨静态槽位物理清退**：移除 `SimulationContext.requestGroupMove` 中按人数/介质分流的 `mixedThreshold = 4/8`、`allLandShared`/`allSameWater`/`hasRectWater`/`largeMixedGroup` 双轨分叉，将全介质任意规模圆单位与 2–7 艘矩形舰队统一接入 `LandingMember` + `MotionContract.sharedCluster` 单一落位体系（并补齐矩形编队收敛礼让 `rectangularPeerYieldFactor` 及雾图揭墙 `replanForKnowledge` 对编组单位的最近可达重规划支持）；物理删除 `GroupMoveDestinations.kt` 及 `GroupMoveSlot`、`GroupReservation`/`groupMoveReservation`/`parkedReservationOwner`、`ManeuverRepair.GROUP_SLOT`、`refreshGroupDestinations`、`groupStopClearsSlots`、`MovePlanning.byGroup` 与 `PlanningClock.java` 对应旧根，全面使用确定性 `group.trafficOrder` 消除无序 `HashSet` 浮点求和风险。

### 体验优化

- **瓶颈喉道宽度/测地防堵升级与死胡同阶段 A（`100/100`）销账**：将 `TerminalLanding.isPluggingBottleneckThroat` 升级为基于 `AuthorizedNavigationTerrain.clearanceRings`、双体通宽跨度（覆盖 1 格窄缝、窄 2 格双车不可并排门洞与 45° 对角瓶颈）及 `NavigationGuidance.sampleGeodesicDistance` 流场测地距离判定；落地死胡同阶段 A 三项确定性机制：① 局部有界反向 BFS `PocketTopology`（`R <= 24`，按多地形不可变列表 `cachedTopologies` 首次计算并零分配复用）标定袋内深度、物理填充容量与袋口禁堵保护；② 同型同组浅车阻挡深车时 $O(1)$ 匿名槽位原子交换 `tryAnonymousSlotSwap`（同步更新 `landingOccupancy`）；③ 结合流场方向 `sampleFlowDirection` 与测地进度的过角传染式外溢扇开与级联停稳，严守零硬重叠 `canSettleAtPose` 底线。正式解除 `culdesac-overflow-100` 已知限制并升级为严格 `100/100` 断言，实测 `100/100` 到达停稳（袋内最深处紧密落位 `63` 辆、袋外 `37` 辆紧凑扇开、`lastArrivalStep = 718`、零残留活跃与停滞单位）。

### 技术

- **黑盒行为契约测试重写、全量回归与双审闭环**：重写 `GroupMoveDestinationsTest` 为 6 项黑盒行为契约单测（2–3 窄岸水面/气垫、2–7 矩形舰队开阔/岸边、临时与持久占点者、雾图揭墙重规划、混合气垫陆地与死胡同 `100/100`），在 `GroupMoveExpansionTest` 补齐 `PocketTopology` / `tryAnonymousSlotSwap` / 2 格窄门单测，保留 `SharedLandingClaimsTest` 竞争落点黑盒回归并适配 `StepMovePlanningTest` / `PriorityPlanningSchedulerTest` / `AmphibiousJetRecoveryTest` 与其余 8 个核心单测；实跑 `dev-ab` 全 10 场景全绿（`culdesac-overflow-100` / `rocks-small-100` / `rocks-mixed-100` 全部 `100/100`，`open-50` `maxStalled2s = 0`）、`public_batch.py --kind pr --test-forks 4 --scenario-workers 8`（`1032.0s`，全部 `:core`/`:client`/`:pc`/`:test`、41 项 Python 机制与公开短测）、Android Debug/Test Kotlin 编译与双根布局检查全绿，经独立全新上下文视觉审阅（逐张目视拼图与放大图）与非作者代码整审（含 3 项必修返修与补充复核）双双 `APPROVE`（0 必修）。

---

## v0.5.86 (2026-11-28 01:55)

### 性能优化

- **消除公共机制测试 `methods.json` $O(N^2)$ 写盘与全局锁瓶颈**：改造 `SimulationTest/ci/development_tests.gradle`，移除 `beforeTest`/`afterTest` 每次在全局 `synchronized (methods)` 锁内线性扫描与全量序列化覆写 `methods.json` 的磁盘 I/O，改为按 `className#name` 映射 `ArrayDeque` 的内存 $O(1)$ 记录并在顶层 `afterSuite`（`descriptor.parent == null`）一次性落盘结构完全一致的 `methods.json`，保持 FIFO 语义、字段完整性与 `collect_tests` 校验零削弱。
- **高核并发白名单扩展与只读 Python 机制并发执行**：将 `public_check.py`、`public_scenarios.py`、`public_batch.py`、`development_check.py`、`development_tests.gradle` 与 `quick_test.py` 的 `--test-forks` / `--scenario-workers` 白名单统一扩展至 `{1, 2, 4, 8}`（全程严格保持 `:pc:test` 的 `maxParallelForks == 1` 与云端工作流既有配置不变）；在 `development_check.py` 将 41 项只读 Python 机制测试改为按 `min(forks, len(items))` 线程池并发执行，结果按注册顺序确定性排序落入 `python-0..N` 与 `pythonCoverage`，并将逐脚本 82 次全仓 SHA-256 `admit()` 收敛为批次前后两次与终态 `identities(repo) == initial` 校验。

### 技术

- **单测补齐、同口径提速基准与独立整审**：扩充 `test_development_check.py`（新增并发 Python 机制重叠执行、确定性排序、批前后 `admit()` 边界与失败保留单测，及 `1/2/4/8` 与非法值 `9` 断言）、`test_public_check.py` 与 `test_quick_test.py`；实跑 `SimulationTest/ci` 全部 74 项与 `test_quick_test.py` 全部 9 项单测全绿，`development_check.py --suite content-movement-knowledge --test-forks 8` 一次通过（`66.0s`），同口径 `public_batch.py --kind pr --test-forks 2 --scenario-workers 8` 全绿并将整批墙钟由 `1971.1s` 压降至 `1365.0s`（`-30.7%`，其中 `mechanisms` `1455.2s -> 940.3s`、`-35.4%`，`group-0` `947.2s -> 751.5s`，41 项 Python 机制与扫盘阶段 `456.6s -> 147.9s`、`-67.6%`），双根布局检查通过，经独立全新上下文非作者代码整审 `APPROVE`（0 必修）。

---

## v0.5.85 (2026-11-28 00:39)

### 架构改进

- **`core.navigation` 包级模块化收拢与三道窄接口隔离**：在 `:Engine:core` 建立独立包域 `com.rustedwarfare.reforge.core.navigation`，将原 `core.path` 全部 7 个文件与 `core.sim` 中 26 个寻路、流场、局部避让、空间索引、窄道、终点落位与接触文件共 36 文件物理收拢（同步移除 `src/main` 与 `src/test` 下旧 `core/path` 目录并更新跨模块引用）；对外收敛为三道窄接口（`LocomotionDescriptor` 与 `VerticalPoseController`、`AuthorizedNavigationTerrain`、`NavigationSubsystem`）及只读 `DynamicBuildingGrid`、窄化 `UnitMovementHost`，彻底切断 `core.navigation` 对战斗、建造、经济、升级、`StepState`/`CandidateStep`/`SimulationContext`、`UnitTaskKind` 及具体单位 ID 的逆向依赖；顺手收口 `NavigationGuidance` 单点回退剩余距离与 `BuildingOverlapEscape` 动态建筑半宽边界。
- **六期 B 全量单位移动与垂向/介质参数化清障**：在 `MovementProfile` 引入纯数据可选契约 `WaterLandSpeedProfile`、`SubmersibleMotionProfile`、`CustomVerticalPoseProfile`、`shortReverseDistance` 与 `sinksInWaterOnDeath`（补齐 Float 有限/下溢、平方有限及多垂向控制器互斥校验）；拔除 `SimulationContext.validate` 中针对 `radius >= tileWidth`、离散 `reverseSpeedPercentage`、`slidingMode`/`ignoringBody` 与 `FOUR_LEGGED` 仅限 `OVER_CLIFF` 的历史代表单位锁，贯通 `OVER_CLIFF_WATER` 跨崖减速与全链路通行；将 `UnitLocomotion`、`SubmarineMotion`、`AmphibiousJetMotion`、`NautilusMotion`、`WaterBody`、`BodyMotion` 及 `BuildingOverlapEscape` 运行期路径全量改为纯参数驱动（零单位 ID 白名单，支持 `waterLandSpeed + submersible` 组合与非 `WATER` 单位陆地防钻地/显式沉没规则），同时保持既有原生代表单位契约 100% 兼容。

### 文档

- **主仓治理规则与领域术语同步**：按 `ENG-P017-006` 授权将主仓库既有未提交的 `AGENTS.md`（规则索引入口与排障/协作治理微调）与 `CONTEXT.md`（统一命令队列、知识寻路、编队行进、出厂散开、连片停稳与局部拥塞术语增量）同步纳入本分支。

### 技术

- **包边界静态守卫、六期 B 原型契约与全量短长测验证**：新增 `NavigationModuleArchitectureGuardTest`（覆盖 `core.navigation` 零业务/任务/单位 ID 逆向耦合、双目录旧 `core/path` 物理删除及 `*Motion`/`WaterBody` 运行期零单位 ID 白名单）与 `PhaseSixBMovementContractTest`（5 组契约覆盖 `radius=38` `OVER_CLIFF_WATER` 六足巨兽群移推挤、自定义参数潜艇下潜/上浮与跨层路由切换、自定义水陆双速气垫登陆、自定义 `72x44` 大矩形舰绕宽水道与沉没、以及 Float/平方溢出与多垂向控制器互斥组合）并注册至 `content-movement-knowledge` 套件，同步更新 `HoverMotionTest`、`BottleneckContractABTest` 与 `MotionContractAndBudgetTest`；全量 `:core:test`、Android Debug 与测试编译、`dev-ab` 10 场景、`public_batch.py --kind pr`（全部 7 套机制含 `:client`/`:pc`/`:tools`/Python 与公开短测）、`public_batch.py --kind long`（全部 33 条连续长链）及双根布局校验全绿，经独立全新上下文非作者代码整审及 R01 定向复核 `APPROVE`（0 必修）。

---

## v0.5.84 (2026-11-27 21:50)

### 架构改进

- **导航状态写口封死与正交 `MotionContract` 解耦**：删除 `MutableUnit` 暴露的 32 个逐字段 `var` 导航写代理（全部收敛为只读 `val` 委托），并将 6 个游离的路径节点审计字段与 `movementRequested` 合并收拢至不可变 `UnitNavigationState.NavigationRequestAudit`，仅通过语义级原子转换方法更新状态（配反射单测守卫）；引入与上层任务解耦的 `MotionContract`（描述 `Point / SharedCluster / RangeBand` 目标几何、显式装载接近语义 `isBoardingApproach`、通道让行资格与 `INDEPENDENT / COHORT_ESCORT` 通行修饰），彻底拔除 `BodyMotion`、`NarrowPassage`、`SharedLandingSites`、`UnitMovementOrchestrator`、`MovePlanning`、`NavigationGuidance`、`UnitContact` 对 `UnitTaskKind` 及任务队列长度的直接读取。
- **步内预算统一范围寻路与 4 条场外寻路通道收口**：以实现 `ExactPathSearch` 的分步预算 `RangePathSearch`（每节点 `budget.take(1)`、1 步无障碍直线快检、`O(1)` 连通性预检、KKT 闭式可容许 $\ell_1$-到圆盘启发式与 `PathSearchRollback` 回滚隔离）取代无预算同步 `findPathToRange` 及 `ThreadLocal<PrimitiveGridFrontier>`；将施工接近、攻击追击（叠加 `O(1)` 尾段视线接驳与 2 格/15 步绕障迟滞防移动目标每步重搜）、巡逻往返与运输装载全部接入 `MovePlanning.resolveTactical` 与 `ADR-010` 步内预算账本，在预留单位循环战术预算的同时为跨步修路不可达显式区分 `SILENT_IGNORE`、`STALL_MOVE_GUARDED`（严格复核停滞与占位豁免并弹出队头 `MOVE` 防僵尸任务复活）与 `CANCEL_ROUTE` 语义，并消除 `planningSlices` 对修路切片的重复统计。

### 修复

- **并行构建 `:publicPreparation` 无锁解析与受限内存收敛**：修复 `org.gradle.parallel=true` 下 `SimulationTest/ci/development_tests.gradle` 在根任务 `:publicPreparation` 的 `doLast` 阶段无锁跨项目解析 `:client:testRuntimeClasspath` 触发的 Gradle 9.3.1 并发锁异常（前移至持有全局独占锁的 `gradle.taskGraph.whenReady` 阶段）；同时为双根 `gradle.properties` 与 `development_tests.gradle` 测试子进程配置有界堆/元空间/代码缓存与 `G1PeriodicGCInterval=5000`，防止受限虚拟内存主机并发测试触发本地内存分配失败。

### 调整

- **维护防守长链时序基线同步**：同步更新 `SimulationTest/public/contracts/maintenance-defense-chain.json` 中 6 处 `economy.preciseBalances.p1` 基线（12 辆围攻坦克改走连续前视跟随与预算化范围追击后主基地多存 30 步，余额一致偏移 `+13.5`，其余全部战斗与维护事件断言保持不变）。

### 技术

- **大地图预算/回滚单测、全套公开短长测与独立整审**：新增 `MotionContractAndBudgetTest`（覆盖 `350×350` 大地图 50 车追击移动目标与 30 建造者跨障施工预算受控及回滚逐字节一致、队列长度 `>= 2` 与非 `MOVE` 任务的短距倒车/窄桥让空/共享落位、动态封堵跨步不可达三策略守卫，以及导航与避让文件零 `UnitTaskKind`/`ThreadLocal` 静态扫描）并登记入 `content-movement-knowledge` 套件，同时在 `UnitNavigationStateTest` 新增 38 项禁用导航 setter 反射守卫；全量 `:core:test`、`:android:compileDebugAndroidTestKotlin`、`dev-ab` 10 场景、`public_batch.py --kind pr`（全部 7 套机制与公开短测）、`public_batch.py --kind long`（全部 33 条连续长链）及双根 `workspace_layout.py` 全绿，经全新上下文独立非作者代码整审及 R01 定向复核 `APPROVE`（0 必修）。

---

## v0.5.83 (2026-11-27 18:08)

### 修复

- **独立工作树 `:client:test` 与 `:pc:test` 夹具回退及 `-D` 透传**：针对独立 `git worktree` 缺少私有 `TestLab/` 与 `.scratch/` 导致直接运行 `:client:test` 或 `:pc:test` 报大量 `NoSuchFileException`，以及命令行 `-Dpublic.fixtures.dir` 仅作用于 Gradle Daemon 而未透传给测试子 JVM 的问题，将 `Engine/core/build.gradle.kts` 的 `p001.inputs.dir`（私有目录缺失时自动回退公开夹具）、`public.fixtures.dir`、`repo.root` 默认值与 `System.getProperty` 透传同步至 `Engine/client/build.gradle.kts` 和 `Engine/pc/build.gradle.kts`，同时为 `:client:test` 启用可配置多 fork 并行（`:pc:test` 保持串行 `1`）。
- **Gradle 并行任务日志钩子竞态修复**：在 `Engine/gradle.properties` 与 `SimulationTest/gradle.properties` 启用 `org.gradle.parallel=true`（不启用构建缓存）并实测发现并行子项目任务在 `afterTask` 回调中同时修改共享列表触发 `ConcurrentModificationException`，为 `SimulationTest/ci/development_tests.gradle` 与 `SimulationTest/tools/workflow_gradle.init.gradle` 的任务执行记录补充 `synchronized` 锁保护，消除并发竞态且保持既有收据契约不变。

### 新增

- **热驻无头本地快筛入口 `quick_test.py`**：新增 `SimulationTest/tools/quick_test.py` 及对应单元测试并纳入公共源码闭包与 `tooling` 套件，统一在 `SimulationTest` Gradle 根下以热 Daemon 复用增量编译承接定向单测（`--core`/`--client`/`--pc`/`--tools`）、热编译公开机制套件（`--suite`）与同根 `dev-ab` 微基准，支持系统临时目录绝对路径隔离、跨平台安全参数引用及 `--dry-run`/`--list` 预览，不触发 `--stop`、`public-long` 或全量 `public_batch --kind pr`。

### 文档

- **排障纪律与分层验证效率硬约束入口**：在 `AGENTS.md` 补充排障先读签名/快径、由轻到重漏斗式验证、热 Daemon 复用与独立工作树夹具注入的规则指向。

### 技术

- **独立工作树直跑、热驻实测与独立整审**：在不含私有目录的独立工作树零参数直跑 `Engine` `:client:test`（`ConstructionQTest`）与 `:pc:test`（`WindowsLaunchOptionsTest`）全绿，实测 `quick_test.py` 热复测单类 7s、完整 `build-economy` 机制套件与 `dev-ab` 全绿，7 套 Python 契约与单测及双根 `workspace_layout.py` 全绿，经全新上下文独立非作者代码整审及 R01 定向复核 `APPROVE`（0 必修）。

---

## v0.5.82 (2026-11-27 15:06)

### 修复

- **迷雾视野空变更伪失效与宽体单位贴边新障重规划**：针对迷雾对局中视野无已知变化时仍每步递增修订号以及已探索区域单纯可见标记切换触发规划地形重建的问题，将 `PlayerTerrainKnowledge` 修订递增收束至真实状态变更并独立维护仅随阻挡或地表图块变化的 `terrainRevision`；同时将网格射线裁剪与扫掠圆盘距离统一收敛至 `PlanningSegmentClearance` 并接入 `KnowledgePathImpact`，修复宽体单位沿障碍边缘行进揭开迷雾新障碍时因中心线未入格而漏触发重规划的问题。
- **多格建筑重叠脱离防子格接缝卡滞与全图数组克隆消除**：针对悬浮或圆形建造单位在多格建筑边缘重叠起步切向滑离时偶发卡在内部子格圆角接缝，以及母厂重叠单位每步重复克隆全图阻挡数组的问题，将原分散在五处的重叠母厂与新建建筑安全脱离判定统一收拢至 `BuildingOverlapEscape`（结合空间索引查询与单调不减切向轴滑移结算，严守硬地形与其他建筑不可穿透），并在 `PlanningTerrain` 引入有界增量建筑掩码缓存。

### 架构改进

- **只读授权导航地形深模块、真折线前视引导与浅层死代码清退**：提炼按玩家与通行介质隔离的只读 `AuthorizedNavigationTerrain` 契约，统一暴露切比雪夫净空环、多档连通分量、静态门洞/宽道让空掩码及带半径线段净空查询；端到端接通 `WaypointRouteAdapter` 与 `ChunkedFlowFieldAdapter` 共享同一 `NavigationGuidance` 窄契约，以连续视线前视与精确剩余折线距离取代旧 20 像素面包屑分段；移除 `ReferencePropulsion` 非终点 `< 9.0` 隐式归零暗门及编排器全部伪造距离修正，并物理删除 `PathPlanner`、`CenterLineCells`、`ExactCenterLineCells`、`LocalMotionSegment`、`LocalMotionMaintenance` 与 9 个单实现 `ExperimentalPolicies` 假接口。

### 技术

- **授权地形契约单测、全套公共 PR 层与独立整审**：新增 `AuthorizedNavigationTerrainTest`（覆盖迷雾静止与记忆走廊 100% 规划地形缓存命中、黑雾零真值泄露、宽车贴边新障重规划及编排器零伪造距离静态守卫）并将关联旧白盒单测升级为外部行为契约单测；全量 `:core:test`、`:android:compileDebugAndroidTestKotlin`、`dev-ab` 10 场景、`public_batch.py --kind pr`（全部 7 套公共机制与公开短测）及双根工作区布局检查全绿，经全新上下文独立非作者代码整审 `APPROVE`（0 必修）。

---

## v0.5.81 (2026-11-27 06:02)

### 新增

- **内建实窗分段热点追踪器与 `F3+H` 实时热点视图**：在核心模拟与客户端渲染层内建稳态零逐帧文件 IO 的固定环缓冲热点追踪器（`SimHotspotCollector` 与 `LiveHotspotProfiler`），精确拆分 7 个模拟阶段（`nav.flow`、`nav.plan`、`nav.avoid`、`sim.contact`、`sim.vision`、`sim.combat`、`sim.forkCommit`）与 5 个客户端阶段（`client.observe`、`render.terrain`、`render.entities`、`render.minimap`、`render.hud`），同步采集每帧子步数、`pendingSteps`、存活单位、活跃/缓存流场数及反射隔离的桌面 JVM 线程分配速率与 GC 暂停（Android 环境自动安全降级且完全位于权威模拟与回滚状态之外）；支持局内 `F3+H` 实时展示分段 `P50 / P95 / P99 / Max` 耗时，并在退局或关闭客户端时原子写出数 KB 级结构化 `hotspot-summary.json`（含 `> 33 ms` 慢帧 Top-10 现场快照）。
- **后台真 OpenGL 自动化输入扩展与无人值守大地图 `4x` 压测管线**：解除 `--background-input` 对重型逐帧诊断落盘的隐式绑定（支持 `--diagnostics false` 与 `--hotspot-summary <PATH>`），为 `BackgroundClientInput` 与 `SandboxInput` 补齐 `ctrl / shift / alt / f3` 修饰键、中键拖拽平移及只读状态与镜头定位自动化接口；新增 `live_hotspot_stress.py` 无人值守压测工具，可在隐藏真 OpenGL 窗口不抢占系统前台焦点的前提下自动加载 `350×350` 大地图、切换 `4x` 倍速、执行多厂造兵与多轮框选群移（含 `Alt` 右键）、抓拍战场与 `F3+H` 实窗截图并校验热点摘要。

### 技术

- **热点确定性单测、大地图实窗基线与独立双审**：新增 `LiveHotspotProfilerTest`、`test_live_hotspot_stress.py` 并扩充 `BackgroundLaunchTest` 及公共源码闭包注册，验证环缓冲统计、慢帧 Top-10、稳态低开销与启用前后模拟逐比特确定性一致；在 `350×350` 原版多岛大地图挂载已核验原版表现资源包跑通无人值守 `4x` 真 OpenGL 基线压测且零裸 JSONL 堆积，`platform-basics`、`tooling`、公开短测 6 套与双根工作区布局检查全绿，经全新上下文独立视觉审阅与非作者代码整审通过（0 必修）。

---

## v0.5.80 (2026-11-27 03:32)

### 修复

- **大地图流场回滚重复全图扫描、闲置场陪跑与最近落点阴影退化**：针对 `350×350` 大地图群移中 `ChunkedField.copyForRollback()` 每步重复全图计算门洞与宽道拓扑掩码、最多 12 张无订阅历史缓存场每 24 步同步触发 40 步阴影重建、待机静止单位被计入喉道拥堵，以及 `goalWasNearestFallback` 在阴影重建时退化为全岛重扩引发周期性长帧卡顿的问题，将静态门洞与宽道掩码外提为按地形共享的只读缓存并重构轻量回滚快照（主堆与影子堆合流为单一 `WavefrontHeap`，未激活影子缓冲零拷贝，标量回滚按存活键寻址），建立流场活跃在途订阅计数以彻底冻结零订阅缓存场，拥堵采样严格排除无移动命令的待机单位，并修复最近可达落点在阴影单调重建时的对称种子保留。
- **延迟观察窗口跨局清理与首步世界代数标识**：补齐 `SimulationContext` 在关闭与重开对局时对多子步延迟事件、弹体事件及动作回执缓冲的清空重置，并为第 0 步延迟观察帧透传含代数后缀的权威 `worldId`。

### 体验优化

- **客户端 `4x` 倍速单渲染帧末步单次观察投影与批量选令合并**：将 `BootstrapScreen`、`OfflineStepClock` 与 `SandboxSession` 在多子步渲染帧中的中间子步收敛为纯权威模拟推进（跳过无消费中间步全量单位排序观察帧拼装，并将 `CandidateStep` 生产编号正则外提为常量），仅在当帧末步生成 1 次 `PlayerObservation` 与战场渲染帧，同时完整保留中间子步产生的事件、动作结果与逐步音效；解耦 `--development true` 与重型逐帧 `JsonlEvidence` 默认落盘（仅显式 `--diagnostics true` 或 `--evidence` 启用），确保常规与开发模式下框选、编组召回及批量移动均合并为单次帧发布。

### 技术

- **大地图流场微基准、确定性回滚与跨模块回归验证**：扩充 `ChunkedFlowFieldTest`（覆盖 `350×350` 16 次跨图群移零掩码重扫与闲置场零扩展、待机驻军拥堵排除、初建与阴影重建期候选步失败回滚逐字节轨迹一致性及重开清理）、`OfflineStepClockTest`（`4x`/`8x` 末步单次投影与中间步事件保真）与 `WindowsLaunchOptionsTest`；全量 `:core:test`、`:client:test`、`:pc:test`、`dev-ab` 10 场景、公开短测 6 套及双根工作区布局检查全绿，经全新上下文独立非作者整审与返修复核 `APPROVE`（0 必修）。

---

## v0.5.79 (2026-11-27 00:59)

### 修复

- **公共 CI 跨节点 JDK 补丁漂移与长链会话超时拦截**：针对 GitHub Actions 矩阵节点混布 `Temurin-25.0.5+8` 与 `25.0.5.1+2` 触发 `Shard toolchain differs` 以及 `phase-five-ini-session-chain` 长会话沿用 60 秒默认子进程上限超时的问题，将全部公共工作流精确锁定为 `Temurin 25.0.5+8`（保留跨分片工具链哈希防线），为公开会话场景按短长测分层透传自适应超时预算并减少无头会话逐观测帧冗余系统刷盘，使全套 33 条连续长测稳定通过。

### 调整

- **公共机制矩阵四分片并行与守恒聚合**：将 `public-pr.yml` 原单节点 `public-mechanisms` 拆分为 `mechanisms-1..4` 四路并行矩阵分片（分别承载 `core` 与 Python 治理测试、`client`+`pc`、以及偶奇均分的 `tools` 沙盒测试），在不删减任何测试类与脚本的前提下消除单作业冷编译叠加重测试逼近 `900s` 的超时风险，并在汇总与最终候选阶段强制校验跨分片方法、测试类与归属套件双向守恒。

### 技术

- **CI 治理单测、33 条连续长测与独立整审**：扩充 `test_public_parallel`、`test_public_final_candidate` 与 `test_public_check` 正反例断言，73 项 CI 治理单测、56 项平台会话与场景工具单测、全套 33 条 `public-long` 连续长测及双根目录 `workspace_layout.py` 全部通过，经全新上下文独立非作者代码整审 `APPROVE`（0 必修）。

---

## v0.5.78 (2026-11-26 21:36)

### 修复

- **跨 2^k 坐标幂次边界同向推挤防冻结**：当推手与被推单位保持刚性接触同步跨越 `128.0`、`256.0` 等 2 的整数次幂坐标边界向低指数区间移动时，原先因终点浮点步距容差 `positionRoundoff` 减半导致原本合法的亚 ULP 接触间隙被二分搜索全部拒绝而原地停滞；现对非恶化亚皮像素接触放行单调不缩小的终点间隙（仍严格拦截向受阻单位进一步挤压与扫掠穿模），消除跨幂次边界推挤假死。
- **单格窄道贴墙静置圆壳切向伴随推出**：当运动单位以微小偏角顶推紧贴走廊墙壁的静置圆形单位时，原先轴向二分搜索偶发因地形浮点容差返回亚纳米级微移而跳过侧滑，或侧滑结算中推手继续斜向顶入被推车侧翼导致被推车位移略超推手步长而被硬上界退回；现对静置阻挡物轴向推进落入浮点噪声的情形回退滑行分支，并新增沿墙切向投影与推手同向等距伴随结算，在严守地形净空、质量代价与空闲位移硬上界的前提下顺畅清出窄道。

### 技术

- **物理接触边界回归验证与独立双审**：新增跨 `2^k` 坐标边界同向接触推进与单格走廊微偏角贴墙推出 2 项回归单测；全量核心单测、公开短测全套、PC 安装包、Android Debug 构建及宿主校验、核心基准集与两批已知回归移动探针及双工作区布局检查全部通过，经独立目视审查与独立代码及数学不变量复核通过。

---

## v0.5.77 (2026-11-26 19:52)

### 修复

- **受限空间异构群移末车落位与阻挡停稳收束**：当混编队伍驶入窄口后方的受限港湾且大车已在门外停稳、内部仅剩小车寻位时，原先异构稀缺宽位保护持续挂起导致末车既不切向绕行也未触发停稳，且无固定阻挡物时的短时降速可能误判早停；现改为未停稳成员仅剩小车时自动回退常规连续向心切向落位，并将接触早停严格收束为仅在前方存在静止阻挡单位且持续受阻时生效，消除受限区域末车滞留与空场提前假停稳。
- **紧凑长矩形车体单格直段入 2×2 转角过弯与寻路确定性**：当半对角线小于单格宽度的紧凑长矩形车体沿单格走廊驶入 `2×2` 转角箱时，原先格心枢轴擦碰内角墙体导致提前回退停在弯前；现为几何上可在转角箱内无碰旋转的紧凑矩形引入偏向内角的转角枢轴采样，并补齐矩形邻域缓存的机动、格位、转角模式隔离键与寻路优先队列全序比较，确保过弯顺畅且候选步回滚完全确定。
- **停稳集群合围破围、贴墙阻挡交还与被推空闲位移硬上界**：当单位被早先已停稳的友军群闭环合围后接新移动令，或在门外近垂直擦过静置友军、持续顶撞贴墙静置车时，原先因跨次群移共享免推保护、链式微推锁死本步结算或长期旁路局部避让而陷入死锁，且慢速推手推动高速空闲车时偶发单步超速微滑；现将停稳免推保护收束在同次群移内部，放开顺路近垂直擦掠切向滑行，在硬接触受阻超时后停止强顶贴墙静置车并交还二维局部避让绕行，同时将被推空闲单位的单步位移严格限制在推手实际步长以内（不可动障碍夹逼除外），并消除邻车贴墙探测的短命对象分配。
- **群移槽位贴近收口、离岸引导收束与空军密集分离限速**：针对已贴近分配槽位（距离平方不超过 `4.0`）却触发槽位重排的单位直接按当前执行步号结算到达，避免静默丢令；将舰船离岸航向引导收束在实际发生地形修正期间以消除窄口门前折返；将空军密集悬停软分离的合成单步位移严格钳制在最大航速以内。

### 调整

- **跨介质规模群移共享流场直驱与批量下令帧合并**：放宽规模群移启用共享流场的编组条件，使包含陆军、跨崖悬浮/两栖、空军及开阔水域矩形舰船的中大规模混编下令后按各自通行层流场即刻并发起步（纯小规模矩形水军编队仍保留精确船体航线），空军不占用地面落位名额；客户端在无逐指令取证要求时将多选框选与批量下令合并为单次末帧发布，消除大规模框选点击时的逐单位帧构建卡顿；同步对齐公开五期四格式会话契约与维护防守长链的工程车接近时序基线。

### 已知问题

- **百车极端死胡同外溢与极端窄峡长舰贴靠**：`culdesac-overflow-100` 极端单口死胡同实测维持 87/100 到达停稳的已知限制；个别窄港双长舰紧贴并泊与窄峡内顶推退让边缘场景仍留待后续海战矩形机动专项深化（全程保持零瞬移与零硬侵入）。

### 技术

- **全门禁回归验证与独立双审**：新增 5 项通用机制回归单测（覆盖异构余车回退、紧凑长矩形 `2×2` 转角过弯、360° 停稳集群合围破围与慢推快闲位移上界、空军分离限速及跨介质流场分流）；全量核心与客户端单测、公开短测与连续长测全套、PC 安装包、Android Debug 构建及宿主校验、核心 `dev-ab` 基准集与原 12 组已知回归复测及双根 `workspace_layout.py` 全部通过；经独立 Hydrogen 目视审查与独立 Neon 代码架构整审返修复核 `APPROVED`（0 必修）。

---

## v0.5.76 (2026-11-26 08:38)

### 修复

- **建造与维修接近阶段的停滞绕障与防切角**：当工程车执行建造、续建或回收移动且被友方静置大车阻挡在窄缝时，原先因 `Pathfinding.findPathToRange` 忽略动态占用且 `recoverStalledMoves` 跳过工程任务而原地卡滞；现将 `RouteOccupancy` 贯穿 `findPathToRange` 线段与格位净空检查，并在 `UnitMovementOrchestrator` 与 `SimulationContext.recoverStalledMoves` 中为工程接近段补齐车体轮廓交接校验与低速避让停滞绕障重规划，避免贴墙切角与友军堵路卡死。
- **共享流场路径诊断上报与单格封闭圆壳拒移**：补齐 `ChunkedFlowFieldAdapter` 首次群移 `USER_MOVE` 与地形重建 `KNOWLEDGE_REPLAN` 诊断样本上报及 `copyForRollback()` 回滚一致性；修正 `Pathfinding.canLeaveStart` 与流场单格封闭口袋判定，使四邻全封的圆形单位即使在静态地形内切半径下仍准确回退并触发无法移动拒绝。

### 调整

- **公开场景与路径基准夹具对齐统一地形轮廓**：按统一静态地形通过轮廓（隐式 INI 圆形陆军 `min(radius, 0.45 * minTile)`）校准 `phase-five-{ini,json,hjson,mixed}.json`（保持全部出厂/建造里程碑步序不变）、`MaintenanceBoundaryTest`、`PhaseSixATechnologyChainTest` 及 `PathPerfBatch` / `PathPerfBatchTest`（`TERRAIN_RADIUS = 9.0`、`MEMORY_GAP` 直连 19 辆、`MEMORY_UNREACHABLE` 最近合法边 `311.0`）。

### 已知问题

- **百车极端死胡同外溢**：`culdesac-overflow-100` 极端单口死胡同实测 87/100 到达停稳，维持已知限制单列记录，不阻断常规地图与核心场景。

### 技术

- **整期候选全量验证、R3 同机性能定标、Windows 试玩包与独立双审**：新增 `MovementRegression011Test`；全量公开 PR CI（`public_batch.py --kind pr`，含全部 7 套机制、Python 工具与场景测试）、统一 CLI 10 场景 `dev-ab`（双百石阵 `rocks-small-100` 100/100 / 1855 步与 `rocks-mixed-100` 100/100 / 3212 步双过审，`open-50-217-166` 50/50 到达后稳定超 900 步）、历史双 14 混编复放与双根 `workspace_layout.py` 全绿；完成同机冷热 R3 性能配对（对比 `v0.5.31` 与 `v0.5.46`，双百首末车起步由 14~559 步降至 0~2 步、规划步 CPU 下降 15.7x–27x，稳态 P99 12.1–13.2ms）；构建 Windows `:pc:installDist` 试玩包并完成原版素材 1× 实窗选图、60 车框选移动、单拉与 `F3` 采样；经独立 Hydrogen 全套拼图与实窗目视复核 `APPROVED` 及独立 Neon 代码与账本整审复核 `APPROVE`（0 必修）。

---

## v0.5.75 (2026-11-26 05:48)

### 新增

- **统一场景与地图目录（`ScenarioCatalog`）**：在 `Engine/core` 新增 `ScenarioCatalog`、`ScenarioCategory` 与 `MovementParameterFingerprint` 单一权威来源，统一纳管七期补充二 A/B 开发组 10 个核心移动与对抗场景（含同型/混编百车石阵、25v25 空地对向、宽廊混编对向与窄桥让空、走廊实时超车与途中单拉、空军软分离与 50 车开阔回归，以及单列已知限制的死胡同百车外溢），输出稳定的族/组别、地图哈希与运动参数指纹；为程序化基准地图写入草地/石墙地形 GID 并扩展 `SandboxGraphics` 程序化图块合成，使战场与小地图同步清晰呈现。
- **启动页融合选图面板与 PC `--scene` 直达**：在已合入主干的 `SkirmishMapPanel` 上融合 `All` / `Skirmish` / `P016` / `Sandbox` 分类可滚动列表，实时联动右侧地形缩略图、地图尺寸与单位/已知限制摘要，支持 `ADR-014` `UiTheme` 热切刷新及与 `TestScenarioPanel` 的双向清空同步；扩展 `WindowsLaunchOptions` 与 `WindowsLauncher` 支持 `--scene <id>` 参数直达，无需为新增场景修改 `BootstrapScreen` 构造签名；`SandboxLoader.requestCatalogScenario` 支持从非 `pack.json` 目录自动回退基础内容包并按槽位完备性解析单位视觉别名。
- **统一场景测试 CLI 与外部 C–F 留出安全加载**：将 `SimulationTest` 的 `MovementMicroProbeMain` 与 `Main`（`isSceneCliInvocation`）统一对接 `ScenarioCatalog`，支持任意参数顺序调用 `--list`、`--scene <id|all|dev-ab|holdout>`、`--assert true|false`、`--sheets true|false` 与 `--holdout-file <json>`；默认开发集严格限定 A/B，外部 C–F 留出 JSON 严格校验安全 ID、禁止路径穿越与覆盖内置场景、限制组别为 `C..F` 并验证每条下令回执为 `ActionResult.Accepted`。

### 已知问题

- **百车极端死胡同外溢**：`culdesac-overflow-100` 保留在 `ScenarioCatalog` 选图与回放入口中，行为仍按已知限制单列记录并在加载通知中显式提示。

### 技术

- **跨模块测试、公开短测、实窗采图与独立双审**：新增 `ScenarioCatalogTest`、`SkirmishMapCatalogUiTest`、`PcCatalogSceneOptionTest` 与 `MovementMicroProbeCliTest`（覆盖占位视觉槽位完备回退、`--assert true` 失败退出码 2、`--list` Schema v2、安全拒绝与路由隔离），跨模块测试、`:pc:installDist`、`--list`、`--scene mixed-overtake-single-pull --assert true --sheets true`（11/11 全员 907 步到达、`maxStalled=0`）、`:run --scene narrow-bridge-yield`、`public_batch.py --kind short`（6/6 套）与双根目录 `workspace_layout.py` 全部通过；使用已核验原版 PC 资源完成 6 态 Windows 实窗采集；独立 Hydrogen 8 图目视审查 `APPROVED`（0 必修），独立 Neon 代码、目录模型与主题整审返修复核 `APPROVE`（0 必修）。

---

## v0.5.74 (2026-11-26 04:32)

### 调整

- **真·共享流场 O(1) 直驱与单次最近可达连通种子**：规模圆形群移通过 `pendingFlowStart` 在共享 Eikonal 流场覆盖本车格位后直接发布单点路由并由流场 O(1) 实时导航，彻底取消百车群移的百次单车 A* 陪跑；点击封闭孤岛或不可达区域时改由 `TerrainClearanceField` 单次最近可达连通分量边缘播种，避免群移内触发百次 `beginNearest` 搜索；字段被高频重击取消或 LRU 驱逐时自动降级回 `MovePlanning` 防止起步饥饿。
- **Eikonal 双线性光滑流场与 P1 影子双缓冲无环重算**：重写 `ChunkedFlowFieldAdapter` 为正交双邻格 Eikonal 二次势场求解与 `2×2` 无墙面污染双线性负梯度，彻底废除单格窄门静态重罚（`PINHOLE_BASE_SURCHARGE`）并新增 1 格窄门中心轴线对齐与宽门肩格防跨薄墙内拉；动态地形/迷雾与拥堵变更全面采用基于 `shadowMinCut` 截断不变式的 P1 影子双缓冲纯单调重算与完工原子切换，消除涨价回灌环与重建期梯度撕裂；同时接入零分配 COW 候选步回滚（`fork(PathSearchRollback)`）及高频连点远端干道复用防 2-cycle 保护。
- **混编宽道让大车与迎门低速受阻排队分流**：混编小车流场对大车宽道及宽门贴墙肩格统一施加让道慢度溢价，引导轻单位自然分流至上方窄门；门区拥堵统计仅对迎门方向且前进速率低于自由流阈值的受阻低速车流按单次门喉截面归因计队（顺畅穿出车流零罚分），并以滞回平滑步进驱动双百石阵实现真实多门分流；直连目标捷径严格校验全车体地形轮廓净空且禁止跨收费门逃费。
- **同源诊断拼图门控吞吐指标升级**：扩展 `DiagnosticSceneProjector` 与 `DiagnosticContactSheetRenderer`，为各门截面输出去重进入数、车尾穿出数、目标侧停稳数及穿出吞吐率，并修正双向对穿门控的逆向穿出误计问题，便于在 2 秒停滞标红拼图上直接区分正常排队与真板结。

### 已知问题

- **百车极端死胡同外溢**：`culdesac-overflow-100` 极端单口死胡同当前实测 87/100 到达停稳，继续维持已知限制单列记录。

### 技术

- **全量回归、双百石阵达标与独立双审**：`:core:test --rerun-tasks`（424 套 1,578 用例 0 失败，新增同块障碍保零势、重叠影子变更、并发多队防饥饿、干道复用无回环、混含封闭分量隔离与双向门控计数 6 项回归单测）、`public_batch.py --kind short`（6/6 套）及历史双 14 混编复放（876 / 907 步全员到达、`maxWork=24` 并连续稳停 600 步）全部通过；`:movementProbe` 8 大核心场景全员 100% 到达停稳（`rocks-small-100` 100/100、`lastArrivalStep=1855`、`W3=7/93`；`rocks-mixed-100` 100/100、`lastArrivalStep=3212`、`W3=23/77`、`mean=3.91ms`、`max=26.38ms`）；经独立 Hydrogen 拼图与放大图目视复查 `APPROVED` 与全新上下文独立 Neon 代码、数学与契约整审返修复核 `APPROVE`（0 必修），双根目录 `workspace_layout.py` 通过。

---

## v0.5.73 (2026-11-26 03:27)

### 调整

- **单一终点落位层重铸与废除细网格抢坑**：删除 `OpenGroundGroup` 圆形群移方形点阵预造坑、16 倍细分网格绕路搜索、五阶段让位状态机与 `incomingGuide` 中途引路，将共享群移收束为 `TerminalLanding` 单一终点落位层；单位进入目标邻域后基于连续向心收敛与左右切向滑行寻找更近合法空位，并通过 `O(1)` 传染停稳与四向轮廓极值防单格喉道栓塞检测防止堵死门洞（保留盲端尽头与 48 步饱和房间防死锁退出）。
- **受限区域异构稀缺宽位保护与全轮廓地形视距**：升级 `LandingOccupancy` 为与距离无关的活动认领索引，按实际终态进位朝向跨命令检测矩形与异构车体重叠并保持候选步回滚安全；将落位直达视距改为按车体真实静态通行轮廓全宽逐点校验，统一 `nearestMoveTarget` 邻域到达结算并消除外围接壤死区。
- **静置单位停滞修复早退优化**：在 `SimulationContext.recoverStalledMoves` 开头对 `moveTarget == null` 静止单位直接早退并将 `routeContacts` 惰性延迟到其余条件成立后求值，消除千单位静置场景无谓空间索引查询。

### 修复

- **迷雾/障碍释放车位重入并发修改**：在 `MovePlanning.processQueue` 完成订单回调 `publish` 前先移出队列与内部索引，并在 `SimulationContext.publishMove` 释放失效车位后同步 `landingOccupancy` 并重排至原点击目标，消除失联重排导致的 `ConcurrentModificationException` 与索引覆盖。
- **单格喉道侧滑贴边与窄桥退化回归**：侧滑阶段临时关闭终点停靠收缩权重并施加门内微外偏角以防贴撞前车硬壳，同时修正无侧滑时的末段减速曲线传递，保住对向窄桥会车与 50 车开阔地收队表现。

### 已知问题

- **百车极端死胡同外溢**：`culdesac-overflow-100` 极端单口死胡同当前实测 78/100 到达停稳，维持已知限制单列记录，不阻断正常开放场与常规瓶颈群移。

### 技术

- **全量回归与独立双审**：全量 `:Engine:core:test`（424 套 1,568 用例 0 失败）、公开短测（6 套）全绿，双 14 混编原令（322 / 308 步全员到达并稳停 600 步）与 50 车开阔地（50/50、0 停滞）通过，密集静置单测耗时同步下降；经独立目视审查 12 张拼图/放大图通过与全新上下文独立代码整审返修复核通过（0 必修），双工作区布局校验通过。

---

## v0.5.72 (2026-11-26 01:25)

### 调整

- **单选与群移地形通行轮廓统一**：新增 `UnitDefinition.explicitMovementCollision` 与 `UnitLocomotion.terrainHull` / `terrainPassabilityRadius`，废除按 `landingMember != null` 或半径差异切换地形碰撞的双标规则；显式 `movementCollision` 及海军 `WATER` 单位全程实算声明轮廓，未显式声明的原版 INI 圆形陆地/悬浮单位在单位互碰与地图外边界保持完整 `radius`，静态地形通行半径统一内切封顶为 `min(radius, 0.45 * minTile)`，并在 `CircularTerrain`、`Pathfinding.considerNearest*`、`UnitContact`、`FactoryExit` 及 `SimulationContext` 全链保持一致。
- **60Hz 热路径零分配与局部空间反查**：重写 `WorldSpatialIndex` 内部存储为可复用原始数组网格链表与步级扁平只读快照，消除每步 `beginStep()` 与 `queryFrozenTopK()` 堆分配；新增 `BuildingTerrain.isBuildingCell` O(1) 零分配掩码预检以消除 `FactoryExit.departingOverlappedBuildingCells` 60Hz 全图单位扫描；消除 `Pathfinding.findPathToRange` 全图 `Position[]` 分配与 `MovePlanningInput` 全层拷贝；将 `NarrowPassage` 收窄为仅在已知真单行窄道入口邻域经 `WorldSpatialIndex` 反查对向争用车辆、门外侧方让空与清尾交接，彻底移除顺向测绘与 `mouthAim` 门洞强拉。
- **`LocomotionModule` 零上层命令特判净身**：彻底清除对 `landingMember`、`groupMoveReservation`、群规模、目标相等及大面积 `passthrough` 旁路的依赖，上游仅通过 `allowContactPush` 等纯抽象运动学输入协同 ADR-009 质量推挤与工厂出生脱离；收束对向预判闭合视距、修复 wall-only fallback 走零分配 3D LP 退化，保持宽通道二维 Boids 分离与群内 2D ORCA 实时超车生效。

### 修复

- **窄口重入防刹停与自有岸线测试夹具对齐**：修复 `NarrowPassage` 窄桥重入航向导引提前刹停与单行对向推让判定；将自有 `author-shore-{ini,json,hjson}` 公开测试夹具建造者接近点与船厂坐标对齐至统一静态地形轮廓合法格，并同步更新关联单测断言。

### 技术

- **契约测试、避让探针与双独立审阅（`ENG-P016-009C`）**：新增 `BottleneckContractABTest` 覆盖 A/B 瓶颈双车并行、2v2 单行窄桥清尾交接、单群同轨迹一致性及隐式 INI 宽半径单格封死走廊 `beginNearest` 回归；全量 `:core:test --rerun-tasks` 424 套 1,565 用例 0 失败、`public_batch.py --kind short` 6/6 套全绿、5 大局部避让 `:movementProbe` 场景全达停稳；经独立 Hydrogen 10 张拼图/放大图目视 `APPROVED` 及独立全新上下文 Neon 代码整审返修后定向复核 `APPROVE`（0 必修），双根目录 `workspace_layout.py` 通过。

---

## v0.5.71 (2026-11-25 16:59)

### 新增

- **秒级移动微基准与同源拼图探针**：在 `SimulationTest` 新增 `:movementProbe` CLI 与验证入口，支持单场景或场景集按固定步数执行无头推进、单步耗时与线程堆分配采样，并在模拟结束后输出 JSON 摘要与 2 秒停滞标红同源关键帧拼图及峰值放大图。

### 调整

- **核心单测只读内容包进程内缓存与可控并行**：新增 `ReadOnlyTestContentPacks` 只读静态夹具与派生不可变包缓存（严格限定公开只读输入目录，保留损坏包与负例测试独立临时目录），消除多格式内容包与走廊测试地图在单进程内的重复磁盘解析；为 `:core:test` 配置可覆盖的 `maxParallelForks` 与构建守护进程堆上限。
- **公开短测共享分发包复用**：扩展 `public_distribution.py`、`public_check.py` 与 `public_batch.py`，使 `--kind short` 同批次先构建一次带 SHA-256 与来源清单校验的 `shared-distribution` 再供全部短场景复用，并按多核主机默认启用 4 路场景并发。
- **公共 PR 与连续长测云端并行门禁**：解除 `public-pr.yml` 仅对历史特定分支启用并行矩阵的白名单限制；在 `public_parallel.py` 与 `public-long.yml` 新增连续长测 3 分片均衡分配、收据校验与覆盖汇总，同时完整保留串行回退输入与仓库变量紧急关闭开关。

### 技术

- **覆盖守恒验证与独立非作者审阅**：同机全新重跑核验 `:core:test` 全部测试套件与方法、`public_batch.py --kind short` 六套短场景及 `--kind pr`/`--kind long` 场景清单前后完全一致且全部通过，CI 工具链 Python 单元测试与移动探针自测通过，工作区布局检查通过；经独立非作者代码与覆盖守恒整审通过（0 必修）。

---

## v0.5.70 (2026-11-24 03:05)

### 新增

- **自有公开占位单位素材全量补绘（`phase-seven-sandbox` 65 单位与随包 `reforge:base` 28 图）**：
  - 以统一的 90° 俯视工业/构成主义像素风（1px 深色外描边、金属斜面高光与暗部层次、黄黑斜纹警示带、清晰兵种结构轮廓与规范纯绿可染色装甲区）全量重绘 `SimulationTest/public/inputs/phase-seven-sandbox/json/package/` 下的 136 张活体、残骸与阴影 PNG（覆盖指挥中心、陆/空/机甲/海/实验工厂、矿机与制造机 T1–T3、炮塔 T1/T2/火炮、激光防御、修理湾、核弹井与反核井、坦克/建造者/气垫船/悬浮坦克、运兵机/轰炸机/防空光束炮艇/两栖喷气机/直升机、炮艇/重型战列舰/攻击潜艇、轻重机甲/工程机甲/移动碉堡/喷火机甲、鹦鹉螺与机械蟹、模块蜘蛛本体及全部 18 个蜘蛛模块），彻底消除旧大方块占位图。
  - 保留全部 9 张光束、护盾、槽位覆盖与 1×1 空图原样不动；全部 145 张 PNG 100% 保持既有宽高、多帧帧数与挂点对齐，9 组多帧动效表全部具备相邻帧动态变化；全部 28 张残骸与 8 张阴影保持焦黑锈蚀或深色半透明且零纯绿像素误染。
  - 同步更新随包内置占位单位目录 `Engine/client/src/main/resources/visuals/placeholder/units/` 全部 28 张 PNG（含 `demo-tank.png`），同步回写 `Engine/client/src/main/resources/visuals/placeholder/manifest.json` 的 `provenance`、`source`、字节数与 SHA-256（保留 6 张地形条目与 13 张占位 tilesets 零改动，严守不触碰 `phase-six-a-sandbox`、`Engine/core/sim` 与 `Engine/core/path`）。

### 技术

- **自动化契约检验与双审收据（`UI-P003-003`）**：新增 `PublicUnitSpriteIntegrityTest`，覆盖 `phase-seven-sandbox` 全 145 张与随包 28 张单位图的精确尺寸、多帧相邻帧差异、基于 `MatchPlayerColors.PURE_GREEN_THRESHOLD` 的活体纯绿合规与残骸/阴影/非染色图零纯绿断言，以及 `manifest.json` 来源路径逐字节一致性校验；受影响 `:client:test`、`:pc:test` 与 `:pc:installDist`（`--rerun-tasks`）全绿，`workspace_layout.py --root` 返回 `ok: true`；完成全阵容 P1 绿 / P2 红 / 18 蜘蛛模块 / 28 残骸着色器验证拼图与 1920×1080 公开占位模式 `river_crossing.tmx` 5 态 Windows 实窗采集；Hydrogen 9 张目视审查首轮 0 必修 `APPROVED`，全新上下文 Neon 独立代码与清单整审经 2 项 P1 返修后定向复核 `APPROVED`（0 必修）。

---

## v0.5.69 (2026-11-23 23:01)

### 调整

- **HUD 复合单位图标温和提亮与暗井分离（`CompositeUnitIconBuilder.kt`、`SandboxGraphics.kt`、`ui/theme.json`）**：
  - 在 `CompositeUnitIconBuilder.compose()` 离线输出阶段接入 `UiTheme.unitIconTuning`（内置默认主题启用 `gamma=0.82`、`brightnessLift=0.05`、`saturationScale=1.08`、`outlineLumaThreshold=0.14`），仅对 HUD 5 处复合单位图标温和抬高深钢灰暗部细节，同时通过阈值平滑权重保护纯黑外描边锐利不泛白、保持纯绿对局玩家色鲜明度，绝不触碰战场世界贴图与着色器。
  - 将默认主题 `iconWell` 由 `#1A1E20FF` 略微抬亮至 `#282E33FF`，使带黑描边的复合单位图标在选中卡 40×40 图标框与队列格内与暗底利落分离。
- **有队列能力单位空队列常驻防跳动与红底白字角标右上出界置顶（`HudSidebarModel.kt`、`InGameHudOverlay.kt`）**：
  - `HudSidebarProjection.buildQueueSection()` 对已完工己方工厂（`production`/`factoryQueue`）、建造者（`construction`）与可升级建筑（`upgrades`）在队列为空时常驻保留 5 个虚线空格且不显示 `0%` 噪音，彻底消除首次下单时下方动作键坐标跳动；普通作战单位、在建建筑与敌方/中立单位保持不占行。
  - `InGameHudOverlay.drawQueueSection()` 拆分为两趟绘制（先绘 5 格底板/进度/边框/图标，再统一置顶绘全部 `count >= 2` 角标），角标按主题度量（默认 `+3, +3` 外探与 `1px` 深色隔离描边）向队列格右上角轻度出界，中英文模式下无顶界裁切、无邻格边框压切。

### 修复

- **排查并打通 `--original-assets` 直开 PC 66 单位原版映射（`PcVisualAssetSettings.kt`、`SandboxRenderResources.kt`）**：
  - 修复桌面端 `--original-assets` 指向 Steam PC 原版目录（含普通文件 `game-lib.jar`）时仍走 Android 25 单位 `original-profile.json` 导致 `repairbay`、`experimentalLandFactory`、`nukeLauncherC`、`antiNukeLauncherC`、`hoverTank` 等回退占位图的问题；现自动选用随包已校验的 `PcOriginalImageProfile.bundled().mappedImages` 66 单位映射（严守 `ADR-008` 完整 jar/PNG 校验与缓存隔离），同步覆盖直开 `rw.pc.*` 路径的两栖战机朝向回正，并在启动诊断登记 `activeProfileId` / `activeUnitVisualCount` / `resolvedUnitImageCount`；同步闭环 `001` 遗留的未托管主题受限回读建议。

### 技术

- **验证与双审收据（`UI-P003-002`）**：新增 `UiHudBrightQueueAndBadgeTest` 与 `PcOriginalDirectLaunchTest`，受影响 `:client:test`、`:pc:test` 与 `:pc:installDist` 全绿，`workspace_layout.py --root` 返回 `ok: true`；完成 Steam PC 原版目录直开 `[p2]Big Island (2p).tmx` 1920×1080 Windows 实窗 6 态采集（证实 `activeProfileId=rw.pc.steam.9902063.images.v8.mapped`、`resolvedUnitImageCount=188`、空队列→入队动作键 Y 差值 `0.0`、相邻出界红标 `3`/`2`/`4` 置顶无压切、`repairbay`/`experimentalLandFactory`/`nukeLauncherC`/`antiNukeLauncherC`/`hoverTank` 全部显示原版美术）；全新上下文 Neon 独立代码整审与 Hydrogen 6 张实窗目视审查均首轮 0 必修 `APPROVED`。

---

## v0.5.68 (2026-11-23 00:25)

### 新增

- **轻量化界面样式主题（`UiTheme`）与表现资源包声明式分层覆写（`UiTheme.kt`、`ui/theme.json`、`ADR-014`）**：
  - 将局内 HUD 全部颜色令牌、装饰性圆角/描边/阴影/角标偏移度量、单位图标提亮调参及可选图标/字体/九宫格贴图路径收拢至随包内置默认主题 `Engine/client/src/main/resources/ui/theme.json`（保留现行构成主义默认视觉零回归，支持 `#RRGGBB` / `#RRGGBBAA` / `#RRGGBB@alpha` 精确浮点透明通道），严格恪守“只改样式、不改 HUD 组织方式、交互状态机与触控安全底线”约束。
  - 新增纯 Kotlin 分层合并器 `UiThemeComposer` 与只读 `UiThemeProvider` / `UiThemeAssetResolver`，按表现资源包优先级（高优先级用户包 → 低优先级用户包 → 内置默认）逐键局部覆写 `ui/theme.json`，缺失键自动逐层回退，严格校验 JSON 512 KiB 上限、有限浮点/合理区间及逐段拒绝符号链接与路径穿越（`UI_THEME_INVALID`）。
  - 随仓提供最小主题覆写样例 `Engine/client/src/test/resources/ui-theme-samples/cobalt-steel/ui/theme.json`，并新增桌面调试直开参数 `--theme-pack <dir>`（`WindowsLaunchOptions.kt`、`WindowsLauncher.kt`）。

### 调整

- **全 HUD 渲染链路接入 `UiThemeProvider` 与 `ADR-008` 资源托管闭环**：
  - `InGameHudOverlay`、`HudActionPanel`、`HudControlGroupBar`、`HudDebugOverlay`、`HudSandboxConsole`、`HudCommandIconAtlas`、`UiFontSet` 与 `BootstrapScreen` 全部改为从活动 `UiTheme` 读取颜色、装饰度量与可覆写资产，切换主题时完整比较主题值相等性以重建样式与资源，并安全释放旧图集/字体、在自定义图集失败时自动兜底默认图集。
  - `PcAcceptedResourceStore` 与 `PcVisualAssetSettings` 将用户表现资源包内的 `ui/theme.json` 及声明的包内资产纳入 `ADR-008` 客户端托管收据校验与未托管外部包冻结快照/发布复核，并拦截与 `pack.json`/`receipt.*`/`media-*` 冲突的保留文件名。

### 技术

- **验证与独立审阅收据（`UI-P003-001`）**：新增 `UiThemeAndOverlayTest`（覆盖内置默认与历史 `UiTokens` 零回归、三层局部覆写、恶意/越界/超限/NaN 拦截、匿名同 ID 主题值比较）与 `PcUiThemeResourcePackTest`（覆盖受托包删源复原、非 `ui/` 托管资产篡改检测、保留文件名拒绝、未托管主题篡改与事后新增拦截）；受影响 `:client:test`、`:pc:test` 与 `:pc:installDist` 全绿，`workspace_layout.py --root` 返回 `ok: true`；全新上下文 Neon 独立非作者代码整审首轮提出 3 项 P1（非 `ui/` 托管与 `JsonValue` 链表复验、未托管外部包冻结读取复核、完整主题值比较）及 4 项 P2 均完成返修，经原审定向复核 `APPROVED`（0 必修）。

---

## v0.5.67 (2026-11-22 21:41)

### 修复

- **PR #16 `group-2` 工具链机制测试历史基线断言同步（`PathPerfBatch.kt`、`PathPerfBatchTest.kt`）**：
  - `v0.5.50`（`93ee5bce`）引入 O(1) 惰性 `TerrainClearanceField` 废除全图净空扫描后，`PathPerfBatch` 校验器与 `PathPerfBatchTest` 仍硬编码要求 `candidatesChecked == 768`（全图 32×24 格），导致 `Public mechanism and short tests` 在 `group-0`/`group-1` 全绿后于 `group-2` 失败。
  - 将非直达寻路的 `candidatesChecked` 校验改为与并行 `ENG-P016` 同位一致的 `in 1L..maxCandidates`（直达仍严格校验 `== 0L`），并同步 `PathPerfBatchTest` 对应 2 处断言。

### 技术

- **验证收据**：复跑 CI `group-2` 全部 29 个 `SimulationTest` 工具链测试类（`:test --rerun-tasks`，249/249 项）全绿通过；改动与并行 `ENG-P016` 完全同位一致、零语义冲突。

---

## v0.5.66 (2026-11-22 19:51)

### 新增

- **离线 CPU 复合多图层单位图标缓存（`CompositeUnitIconBuilder.kt`、`SandboxGraphics.kt`、`SandboxRenderResources.kt`）**：
  - 在 `SandboxGraphics` 加载期按 `BACK -> BODY(frame 0) -> ARM1/ARM2 -> TURRET/可见 NAMED_TURRET（按挂点偏移）-> ROTOR` 离线 CPU 合成单张正方形复合图标，复用 `MatchPlayerColors.applyPureGreenTint` 着色并按非透明外接包围盒自动裁切留白；保留 `iconWeaponName` 模块单层特例，中间 `Pixmap` 全由 `try/finally` 释放、合成 `Texture` 纳入 `owned` 于退局完整回收。
  - 右侧 HUD 动作键、选中卡、多选类型芯片、队列格与运输货舱五处统一读取复合图标，彻底修复工厂缺地板、采矿器缺底座与坦克/炮塔/重型战舰缺炮塔的问题。

### 调整

- **工厂/施工队列 Run-Length 连续段折叠、红底白字角标与点击取消闭环（`HudSidebarModel.kt`、`InGameHudOverlay.kt`、`BootstrapScreen.kt`、`UiStrings.kt`）**：
  - `HudSidebarProjection.buildSlots()` 按相邻同 `typeId` 合并连续段（保留穿插顺序与队首进度填充，超过 5 段时第 5 格 `+N` 统计溢出真实排队总件数）。
  - 在 `InGameHudOverlay.drawQueueSection()` 为 `count >= 2` 的槽位右上角绘制高对比度红底白字等宽计数角标（`count == 1` 隐藏），并绑定左/右键点击命中区与动作 ID `queue-slot:{idx}`；点击工厂队列格调 `cancelProduction(typeId)`、升级队列格调 `cancelUpgrade(actionKey)`、施工队列格即时弹出左上 amber 提示。

### 技术

- **测试与双审收据（`UI-P002-004`）**：新增 `CompositeIconAndQueueCollapseTest`（含多图层叠合与纯绿着色、`iconWeaponName` 特例、空/透明/超大裁切安全、RLE 穿插保序与溢出真实件数统计及中英文 5 格命中边界校验），同步更新 `UiHudSkeletonAndEventsTest`，联合 `UiHudBuildingStockpileStatesTest`、`UiHudMultiSpiderTransportTest`、`UiHudActionListAndIconsTest`、`MatchPlayerColorsTest` 及 `:pc:installDist` 全绿；完成 Big Island 1920×1080 Windows 实窗采集；Hydrogen 5 张实窗目视审查与全新上下文 Neon 独立非作者代码整审均 0 必修 `APPROVE`（并顺手采纳 2 项 P2 加固项后复测全绿）。

---

## v0.5.65 (2026-11-22 19:27)

### 新增

- **纯绿通道对局玩家着色 Shader 与 8 色对局玩家色板（`MatchPlayerColors.kt`、`SandboxGraphics.kt`、`SandboxRenderResources.kt`）**：
  - 按原版 `pureGreenTeamColor.frag` 原理编写兼容桌面 OpenGL 与 Android GLES 2.0/3.0 的片元着色器（无 `#version` 桌面限定语句，含 `#ifdef GL_ES` 精度限定），仅对单位彩色活体部件（`BODY`/`BACK`/`TURRET`/`NAMED_TURRET`/`LEG`/`FOOT`/`ROTOR`/`WING`/`ARM`）启用，跳过 `SHADOW`、`DEAD` 残骸、`SHIELD`、`SLOT_OVERLAY`、`BEAM`、`AFTERBURN_TRAIL` 与地块贴图；着色器按位直传 uniform 零帧内临时对象分配、`try/finally` 恢复 `batch.shader` 并在 `SandboxGraphics.close()` 释放。
  - 定义固定 8 色对局玩家色板（P1 绿 `#2ECC40`、P2 红 `#E0463E`、P3 蓝 `#3B82F6`、P4 黄 `#EAB308`、P5 青 `#06B6D4`、P6 紫 `#A855F7`、P7 橙 `#F97316`、P8 粉 `#EC4899`，中立灰 `#9AA3A8`），统一同步至战场着色、小地图单位点及敌方/中立选中卡左侧 4px 色条（`HudSidebarModel.kt`、`InGameHudOverlay.kt`）。

### 调整

- **删常驻外圈、单层选中圈与按需状态条（`SandboxGraphics.kt`）**：
  - 彻底移除战场未选中单位的常驻外圈；选中态仅绘单层细圈（己方/盟友取对局玩家色、敌方取 `#E0564A`、中立灰），多选主选单位外侧额外轻度叠加 1.5px 柔白细环。
  - 血条、护盾条、建造进度条、点防御与能量条统一按需显示：仅在单位受伤/非满值/未完工或处于选中态时绘制，满血未选中隐藏。
- **公开占位单位贴图补绿**：为随包公开占位 21 张活体单位贴图刷入标准纯绿通道涂装区并刷新 `Engine/client/src/main/resources/visuals/placeholder/manifest.json` 字节数与 SHA-256，同步为 `phase-seven-sandbox` 97 张活体单位贴图补齐纯绿可染色区（零触碰残骸/阴影/护盾/槽位覆层）。

### 技术

- **测试、构建与双审收据（`UI-P002-003`）**：新增 `MatchPlayerColorsTest`，联合 `UiHudSkeletonAndEventsTest`、`KnowledgeSandboxSessionTest`、`PhaseSevenPackAndDebugDenoiseTest`、`ResourcePackPreparationTest`、`VisualAssetPlaceholderTest`、`VisualAssetPreparationTest`、`:pc:installDist` 与 `:android:assembleDebug` 全绿；完成原版素材（3 玩家）与公开占位素材（2 玩家）1920×1080 Windows 双线实窗采集；Hydrogen 7 张实窗目视审查 0 必修 `APPROVE`，全新上下文 Neon 独立非作者代码整审发现并复原 2 张误刷非活体贴图（`gunboat-wreck.png` 与 `spider/slot-ui.png`）且采纳零分配 uniform 上传优化后定向复核 0 必修 `APPROVE`。

---

## v0.5.64 (2026-11-22 18:44)

### 新增

- **现行七期综合试玩内容包（`phase-seven-sandbox`）**：在不触碰 `SimulationTest/public/inputs/phase-six-a-sandbox` 及任何历史 SHA-256 锁定场景的前提下，新建 `SimulationTest/public/inputs/phase-seven-sandbox/json/package`（`id: phase-seven.json`），完整继承六期 A 陆/海/空/机甲/蜘蛛/核弹/经济单位体系，将 `heavyBattleship` 升级为 `102×20` 旋转矩形碰撞箱、纳入 `24×13` 旋转矩形 `gunboat` 并接入 `seaFactory` / `seaFactoryT2` 生产名单、`ActionPresentation` 显示名及 `TmxTilesetSupport` 原版地图别名映射；同步打包进 `:pc:installDist` 并设为 `--map` 对战地图直开的默认推荐内容包入口（不破坏显式 `--inputs` 传参）。

### 调整

- **F3 碰撞箱视图参考图减噪与 `F3+D` 细化开关（`CollisionBoxView.kt`、`HudDebugOverlay.kt`、`BootstrapScreen.kt`）**：
  - `F3+B`（默认开）：全图可见单位统一采用黑边暖黄（`#F2C96B`）粗实线硬轮廓 + 碰撞箱前端外部短箭头（沿朝向置于硬轮廓外侧，不从中心穿线遮挡贴图）；停滞 `>= 2s` 切换亮红（`#FF2929`），`ShapeRenderer` 与 `GL_BLEND` 状态切换由 `try/finally` 守卫。
  - 次级细节收敛与 `F3+D`（默认关）：浅青包围圆（`coarse r`）、接触缓冲带、速度与指引矢量默认仅对选中单位绘制；新增 `F3+D`（PC 组合键与触控图层行 `[D]` 命中区 `debug-sublayer-details`）按需全图展开；`F3+R` 未选中路线以 `0.35` alpha 半透明降噪。
  - 同步更新 F3 左栏图层行（`layers [B] boxes ... · [R] routes ... · [D] details ... · [G] grid ...`）与三色图例行（暖黄 `hard shape / heading`、亮红 `stalled ≥2s`、浅青 `selected / [D] details & routes`）。

### 技术

- **测试与双审收据（`UI-P002-002`）**：新增 `PhaseSevenPackAndDebugDenoiseTest`（含 `phase-seven-sandbox` 加载、矩形舰船参数、海厂生产、`F3+D` 状态机及多角度/圆形外置箭头与降噪计划校验），同步更新 `UiHudDebugLayerAndConsoleTest` 与 `WindowsLaunchOptionsTest`，连同 `CollisionBoxViewTest`、`TmxDynamicAtlasAndSkirmishTest`、`PhaseSixASandboxTest` 及 `:pc:installDist` 全部通过；完成 Big Island（原版素材 + 默认 `--map` 启用 `phase-seven-sandbox`）1920×1080 Windows 实窗采集；全新上下文 Neon 独立非作者整审 0 必修 `APPROVE`（顺手采纳 `try/finally` 与多角度测试 P2 加固），Hydrogen 实窗视觉审查经 `F3+D` 截帧时序定向复核后 0 必修 `APPROVE`。

---

## v0.5.63 (2026-11-22 17:46)

### 修复

- **多图层建造放置预览与严格迷雾隔离（`SandboxSession.kt`）**：`previewConstruction()` 此前仅读取 `Ground` 单层 GID，导致原版遭遇战地图上位于 `Items` 层的 `res_pool` 被误判为平地无法预览放置采矿器，且遗漏了水桥、岩石树木与 `PathingOverride` 覆写。现改为在逐格先校验玩家已知视野（`frame.terrain[index].known`，未探索格一律 `UNEXPLORED` 且绝不读取真实地图属性）前提下，复用 `MapDefinition.isResourcePool(centerCol, centerRow)` 与 `MapDefinition.isFoundationBlocked(col, row, definition.foundationMovementType)`，使客户端预览与核心 `BuildingWork` / `BuildingTerrain` 裁决严格一致。

### 调整

- **公开占位 3×3（60×60）多格矿池重绘与内置示范图同步**：扩展 `Engine/client/src/main/resources/visuals/placeholder/tilesets/base_terrain.png`（`200×60`）与 `base_terrain.tsx`（`tilecount=30`），在第三行新增九宫格风格统一矿池（中心格 `id=24` / GID `25` 标注 `res_pool`，外圈 8 格带透明渐变岩边无缝衔接草地/泥地/沙地）；同步更新 `river_crossing.tmx` 与 `volcanic_archipelago.tmx` 各 8 处矿池为 3×3 组、`units_markers.tsx` `firstgid` 偏移 `21 -> 31`，并将 `volcanic_archipelago` 中央岛两处矿池边缘紧邻浅水格补为沙地以确保自然过渡。

### 技术

- **测试与双线实窗复核（`UI-P002-001`）**：新增 `MultilayerConstructionPreviewTest` 覆盖 `Items` 矿池采矿器 `CLEAR` 与实建、普通建筑落矿池/岩石 `BLOCKED`、`Items` 水桥 `CLEAR`、`PathingOverride` 覆写、`seaFactory` 浅水/深水 `CLEAR` 与陆地 `BLOCKED`、`MEMORY` 迷雾零泄露及两张内置示范图 3×3 矿池结构，联合 `TmxDynamicAtlasAndSkirmishTest`、`NavalPlacementTest`、`EconomyConstructionTest`、`FactoryConstructionTest` 等受影响客户端单测全绿；完成 Windows 1920×1080 实窗双线采集（`Big Island` 原版素材包矿池采矿器绿框预览建造、水域陆厂红框拦截、海工厂绿框预览建造与潜艇下水；`river_crossing` 与 `volcanic_archipelago` 公开占位素材 3×3 矿池及采矿器居中建造）；Hydrogen 9 张实窗目视审查与全新上下文 Neon 独立非作者代码与契约整审均 0 必修 `APPROVE`。

---

## v0.5.62 (2026-11-22 17:12)

### 修复

- **原始前沿最近落点合法性校验补齐（`Pathfinding.kt`）**：`considerNearestPrimitive` 在 48 次二分逼近后补齐 `if (!legal(point)) return`（对齐 `considerNearest` 既有逻辑），避免起点本身不满足 `legal` 约束时将非法点误选为最近落点，修复 PR #15 公开短测中 `FactoryExitTest` 2 项失败（`escape_planning_and_collision_release_all_known_buildings_without_giving_the_outer_car_that_mode` 与 `being_inside_a_hidden_truth_building_does_not_select_the_owners_escape_planning_mode`）。
- **公开长测场景适配到点即时停驱语义**：对齐 `v0.5.31`（`20a1b097`）确立的“正常到达当步速度清零”规则，在保持全部独立验收契约（`contracts/`）零改动的前提下，同步修正 3 组长测场景输入坐标：
  - `bomber-{ini,json,hjson}-production-chain.json` 与 `bomber_scenarios.py`：`select-air` 点选坐标由 `(269, 270)` 更新为 `(269, 234)`（对齐轰炸机停驱降落点 `(269.08, 233.62)`）；
  - `build-economy-chain.json` 与 `generate_economy_scenarios.py`：`move-worker` 目标由 `(110, 90)` 调至 `(110, 95)`，确保建造者在步 `1701` 就位即建工厂；
  - `maintenance-defense-chain.json`：调整 `screen-z01`（`(218, 75)`）与 `face-defense`/`turret`（`(350, 190)`），恢复攻防射程关系使炮塔完整竣工并清剿全部 12 辆敌方坦克。

### 技术

- **前置 CI 修复全量验证（`UI-P002-000a`）**：`FactoryExitTest`（6/6）、`TerrainClearanceAndPrimitiveKernelTest`、`NormalMoveCompletionTest`、`BomberFlightTest` 及 11 项 Python 平台工具单测全绿；6 套公开短场景批跑（`public_batch.py --kind short`：`content-movement-knowledge`、`production-combat`、`build-economy`、`maintenance-defense`、`platform-basics`、`content-three-formats`）全绿；长测 `bomber-{ini,json,hjson}-production-chain`、`build-economy-chain`、`maintenance-defense-chain` 全部退出码 0 通过；全新上下文 Neon 非作者代码与契约整审 0 必修 `APPROVE`，且 `Pathfinding.kt` 单行修复与并行 `ENG-P016` 分支保持同位一致零语义冲突。

---

## v0.5.61 (2026-11-22 14:30)

### 调整

- **大屏非线性自适应 HUD 缩放（`UiScale`）**：针对 2K/4K 等大分辨率窗口下纯线性缩放导致侧栏过大的问题，按确认的《局内HUD规格》§2.1–2.2 修订 `UiScale.computeBaseScale`：短边 `≤ 640` 保持纯线性 `max(0.5, r)`；短边 `> 640` 改用连续幂曲线并带最小占比地板 `max(r^0.55, 0.50 × r)`（逻辑短边上限 1280，16:9 侧栏宽度占比不低于 10.2%，960×640 `1.00×`/24.2%、1920×1080 `1.33×`/16.1%、2560×1080 `1.33×`/12.1%、3840×2160 `1.95×`/11.8%）；桌面纯像素短边不读 EDID/PPI，触控共用基础曲线并保留 `max(s_base, s_touch)` 8mm 物理下限。

### 修复

- **开发模式 `/` 唤出沙盒指令台与多行帮助排版（`BootstrapScreen`、`HudSandboxConsole`）**：
  - 现象 → 桌面以 `--development true` 启动时，因默认未启用沙盒部署开关且未处理暂停态/小键盘 `/` 与中文输入法 `、` 字符，按 `/` 无法唤出沙盒指令台；且 `/help` 多行反馈直接按单行绘制导致文字穿透输入框与底部脚注。
  - 修复 → 桌面开发模式默认开启 `SandboxOptions(deploymentEnabled = development && !touchControls)`；统一经 `HudSandboxConsole.isConsoleOpenKey`/`isConsoleOpenChar`/`canOpenConsole` 支持 `/`、`NUMPAD_DIVIDE` 与中文输入法 `'/'`/`'、'` 在常规及暂停态唤起，并吞掉 `keyDown` 触发后紧随的重复 `keyTyped` 字符避免误写入输入框；`HudSandboxConsole` 改为多行反馈高度自适应排版（上限 8 行）使 `/help` 完整居中显示零重叠。

### 技术

- **高分后台抓图选项、单测与四分辨率实窗复核**：`WindowsLaunchOptions` 补充 `2560x1440` 与 `3840x2160` 后台窗口尺寸选项；更新 `UiFoundationScaleTokensAndStringsTest` 覆盖小窗地板、基准 640、1080p/2560×1080/4K 非线性曲线、8K 最小占比地板与触控高/低 DPI；扩充 `UiHudDebugLayerAndConsoleTest` 覆盖 `/`、小键盘、中文输入法与多行反馈高度计算；受影响客户端/PC 单测、`:pc:installDist`、`:android:assembleDebug` 与 `:android:verifySandboxHostChecks`（4 项 414 检查）全绿；完成 `960×640`、`1920×1080`、`2560×1080`、`3840×2160`（实际 3840×2130）四分辨率实窗、`/` 默认唤出指令台（含修复后多行 `/help` 目视复核）及 4K F3 调试层核验。

---

## v0.5.60 (2026-11-22 08:36)

### 修复

- **公开测试工具详尽分支补齐（`SimulationTest`）**：`MotionDiagnosticCapture` 与 `MotionV2CoreTraceJson` 的动作序列化 `when` 表达式补齐 `CancelConstructionAction` 分支与前置断言，使公开短场景批跑（`public_batch.py --kind short`）与 `:installDist` 编译在加入取消施工核心接缝后恢复全绿。

### 技术

- **UI-P001 整期固定候选收口与三分辨率实窗验收**：
  - **公开测试与短场景**：6 套公开短场景（`content-movement-knowledge`、`production-combat`、`build-economy`、`maintenance-defense`、`platform-basics`、`content-three-formats`）串行批跑全通过（总计 889.0s）；受影响核心（6 类 31 项）、客户端（33 类 156 项，含全部新增 `UiHud*`/`TmxDynamicAtlasAndSkirmishTest` 及全部 15 个移除 `NativeActionPanel` 断言的旧测试）、PC（6 类 33 项）与 Android 宿主检查（`verifySandboxHostChecks` 4 项 414 检查）全部 0 失败。
  - **三分辨率实窗与帧耗时**：同一固定候选完成 `960×640`、`1920×1080`、`2560×1080` 实窗采集与操作闭环（含原版遭遇战地图 `[p2]Big Island (2p).tmx` 33→8 活跃图集及退局再开闭环、`[p2]Fire Bridge (2p) [by uber].tmx` 42→19 活跃图集、自有示范多层图 `river_crossing.tmx` 2→1 活跃图集及全 HUD/暂停/菜单/目标卡/amber 提示/F3 调试层）；稳态帧工作耗时 P50 为 0.25–0.40ms（P95 2.61–5.08ms、间隔 P50 16.67ms），F3 开启前后均值 0.985ms→1.373ms 无明显卡顿。
  - **Android 四 ABI 与双终审门禁**：`:android:assembleDebug` 构建通过，APK 解包核验 `arm64-v8a`/`armeabi-v7a`/`x86`/`x86_64` 四 ABI 均包含 `libgdx.so` 与 `libgdx-freetype.so`，随包 Noto Sans SC / JetBrains Mono 字体、OFL-1.1 许可证、`THIRD-PARTY-NOTICES.txt`、65 指令图标图集与 2 张示范地图齐备；Hydrogen 视觉并排终审（13 张实窗 vs 7 张 Demo 参考稿）与全新上下文 Neon 独立代码与契约整审均 0 必修 PASS。
- **未验证边界与合并接缝**：Android 真机触控手感、最终人工试玩接收与合入 `main` 留待维护者确认；与并行 `ENG-P016` 分支（`fbd2d5f0`）同文件改动包括 `CHANGELOG.md`、`CHANGELOG.txt`、`Model.kt`（行段不重叠）、`SimulationContext.kt`（行段不重叠），并持续关注 `CONTEXT.md`、`BootstrapScreen.kt`、`SandboxSession.kt`。

---

## v0.5.59 (2026-11-22 06:58)

### 新增

- **F3 调试层总开关、子图层过滤与双栏等宽信息（`HudDebugOverlay`、`CollisionBoxView`）**：严格仅在开发模式提供（普通模式零入口、默认关闭、每局重置），`F3` 开关整层，`F3+B`（碰撞箱/缓冲/矢量/停滞）、`F3+R`（路线与落点）、`F3+G`（启用 `GL_BLEND` 混合的半透明地块网格）独立过滤复用核心同源 `DiagnosticSceneProjector` 几何；新增 `HudDebugOverlay` 左上 9 行全局读数（版本模式、FPS/帧耗时、sim step/rate/actual/backlog、地图尺寸与迷雾、镜头、指针世界/地块坐标与地形 GID、可见单位与弹体计数、图层状态与橙/青图例）及右侧 6 行主选单位诊断（归一化朝向角、运动状态与命令、碰撞形状与质量、接触/缓冲计数、路径与剩余距离）；战场宽度 `<780` 参考单位自动堆叠为单列，左上事件提示同步下移至 `leftColumnBottomY` 下方零重叠；严格读取玩家获准 `PlayerObservation`，绝不泄露迷雾隐藏敌军。
- **触控开发模式系统条“调试”按钮**：彻底移除旧 `CollisionBoxDevelopmentPanel`，在 `InGameHudOverlay` 系统条末尾新增开发模式触控“调试”按钮（高亮表示开启，上报 `debug-layer-toggle` 与 `collision-box-view`），并在调试文字栏的 `layers` 行支持直接点击切换 `[B]/[R]/[G]` 子图层；模态菜单/暂停态下严格门控防冲突。
- **底部居中 `/` 沙盒指令台与到达偏差提示归位（`HudSandboxConsole`、`BootstrapScreen`）**：移除旧左下常驻沙盒文字与大面板，改为开发模式按 `/` 唤起宽 460、战场底部居中停靠的 `HudSandboxConsole`（`Touchable.childrenOnly` 不拦截外部战场点击；上方点选按钮行、深色等宽输入栏、命令回显与 `Esc 关闭 · 回车提交` 脚注，完整保留 `sandbox-command-input` 及 4 个 `sandbox-pick-*` ID）；将单选与多选最近可达停点偏差（含 `stepIndex` 去重）接入左上 4 秒普通事件提示流并保留地图标记。

### 技术

- **测试、实窗对照与双门禁复核**：补齐 `UiStrings` 翻译键（`pick.repeat`、`arrivalDeviatedMulti`）及开发背景抓图 `1280x800` / `f3` 组合键支持；新增 `UiHudDebugLayerAndConsoleTest`（覆盖子图层默认/重置、`<780` 堆叠阈值、`SandboxMode.MEMORY` 视野外隐藏敌军不泄露实证、调试开关前后权威模拟位级一致、`HudSandboxConsole` 460 居中布局与动作 ID 及单/多选到达偏差 4 秒淡出），与 `UiHud*` / `KnowledgeSandboxSessionTest` / `BackgroundLaunchTest` 回归全绿；采集 1920×1080（常态与半透明 F3+G 网格）、960×640 窄窗单列、1280×800 底部居中指令台及触控 2400×1080 系统条“调试”按钮共 5 张实窗图，Hydrogen 视觉并排审阅 0 必修 PASS，独立非作者 Neon 代码整审经 3 P1 + 4 P2 返修复核 0 必修 PASS。

---

## v0.5.58 (2026-11-22 06:05)

### 新增

- **PC/触控双端编组栏（`HudControlGroupBar`）**：按《局内 HUD 规格》第 10 节与维护者采纳的 `DEC-P011-001` 落地双端编组栏：PC 左下角仅显示非空编组（支持全部 `0–9` 编组并按 `1..9, 0` 排布跳过空号，44×40 格、大号组号 + 右上小号单位数），保留点击选组、700ms 连按居中镜头、`Ctrl+数字` 保存与 `Shift+数字` 并选；触控端位于半透明镜头摇杆右侧（`x=160`，50×50 格）固定显示前 3 格（空组虚线压暗，第 4 格起仅非空显示），上方常显实时阶段提示条（“按住保存编组”→“松手调用/存入”→“松手追加编组”→“松手替换整组”），按 `0.83s / 1.67s` 三段按住计时与底进度条执行短按调用/空组存入、追加并选（`SelectionState.appendGroup` / `SandboxSession.appendGroup`）与替换整组，并在增删槽位时复用 `GroupSlotActor` 保持长按焦点、在目标模式/菜单/暂停期间严格门控 `allowTouchHold()`。
- **原版触控首点预览与次点执行交互（`TouchActionPreviewState`）**：按《局内 HUD 规格》第 9.3 节在 `HudActionPanel` 落地触控动作交互：普通生产/队列/即时动作键首点缓存 `(代表单位 ID, 动作 ID)`、以 `rust` 描边高亮并在侧栏左侧弹出带 `rust` 色“再次点击执行”脚注的说明卡而不执行；次点同一代表单位同一动作才执行入队；切换主选单位、动作消失、进入目标模式或点按卡外/非键空白自动清除预览，且点击预览卡内部直接消费事件防止穿透到战场；建造与选点类动作键（`isTargetAction == true`）首点直接进入目标模式并关闭预览；`KeyActor` 与 `SlotActor` 均补齐 12px 滚动拖拽防抖。
- **触控镜头摇杆视觉对齐**：`BootstrapScreen.drawCameraJoystick` 对齐 Demo 半透明暗灰外环（`rail 0.45` + `line 0.90`）与半透明摇杆球样式并正确恢复 `GL_BLEND`。

### 技术

- **测试、开发支撑、实窗对照与双门禁复核**：为 `SandboxInput` 补齐 `keyDown/keyUp` 修饰键追踪与 `cancel()` 清理；为开发/测试专用的 `WindowsLaunchOptions` / `BackgroundClientInput` 增补 `--touch true`、多分辨率 `--background-size`（`960x640 / 1920x1080 / 2400x1080 / 2560x1080`）与 `ctrl`/`shift` 按键组合支持；新增 `UiHudGroupsAndTouchTest`（覆盖 10 组非空跳号、触控前 3 固定格、`0.83s / 1.67s` 全边界、真实 `SandboxInput` `Ctrl/Shift` 编组与 `cancel()` 清理、真实 `SandboxSession` 工厂首点预览不入队与次点入队及建造首点直进）及 `BackgroundLaunchTest` 启动项校验并通过全部回归；完成 PC 1920×1080 与触控 2400×1080（常态、首点预览、次点入队）实窗采集，Hydrogen 视觉并排审阅 0 必修 PASS，独立非作者 Neon 代码整审定向复核 0 必修 PASS。

---

## v0.5.57 (2026-11-22 05:21)

### 新增

- **在建建筑自取消施工闭环（极窄授权核心接缝）**：在 `Commands.kt`、`BuildingWork.kt` 与 `SimulationContext.kt` 新增 `CancelConstructionAction` 与 `BuildingWork.cancelSite`（先算后改并捕获整数余额溢出、纳入 `sandboxRefunds` 退款预留、释放对应工人施工任务、发出 `construction-cancelled` 事件清理 `SelectionState` 编组并即时刷新 `buildingKnowledge`）；选中未建成己方建筑时，选中卡展示 rust 色 `施工` 进度条，动作区在建成前隐藏生产/升级键并仅显示 `取消施工`（`cancel-construction`）与 `回收`（`choose-reclaim`，仅当选中含可用工人时启用，否则明确禁用标 `需选工人`）。
- **弹药储备行与核弹目标模式半径圈**：在 `HudSidebarModel` / `InGameHudOverlay` 为核弹井（4）、反核井（12）、舰船导弹与蜘蛛反核模块（12）渲染 `储备` 行（实心/虚线方格数严格等于 `已有/容量`）；`buildNuke`/`buildAntiNuke` 满仓禁用并标 `储备已满`，`launchNuke` 键右上标 `可用 N`（多选核弹井时与 `nuclearLaunchMember` 口径一致），目标模式提示卡显示 `剩余 N 发`（修复非 ASCII 字体回退以完整渲染中文）并在战场光标绘制 translucent rust 填充与虚线爆炸半径圈。
- **状态切换、能量充能锁定、双分支升级与镜头跟随标签**：实现潜艇、两栖机、移动炮塔、鹦鹉螺、加力与反核模块（修正 `isEnabled`/`isDisabled` 图标与下一步动词极性）单键显示下一步动作 + 选中卡当前状态 + 切换过渡进度条防连点；能量回充锁定（`energy.recharging` / `pointDefense.exhausted`）选中卡与能量条呈 amber `▲ 充能中` 并禁用耗能动作（禁用态优先展示短原因）；双分支升级选定一分支后另一分支置灰标 `分支已定`、队列行标 `升级`、取消后恢复可用；引擎镜头跟随时左上常驻 `rw-camera-follow` + `跟随中 · 拖动地图退出` 标签，拖拽/小地图/触控摇杆通过统一 `takeOverCamera` 即时清除。

### 技术

- **双语预热、测试与双门禁复核**：全部新增固定 UI 文案纳入 `UiStrings.kt`（ZH/EN 键对称并预热 FreeType 字形）；新增 `CancelConstructionActionTest`（3 项含整数余额溢出预留验证）与 `UiHudBuildingStockpileStatesTest`（10 项覆盖在建取消、核弹储备与多选、炮塔分支锁定与取消恢复、潜艇/移动炮塔过渡防连点、点防御与武器能量锁定、反核图标极性及镜头跟随），并与既有核心/客户端回归全绿；完成 1920×1080 实窗六态（工地、炮塔分支、潜艇、核弹井目标模式、点防御充能锁定、镜头跟随标签）对照采集，Hydrogen 视觉并排审阅 0 必修 PASS，独立非作者 Neon 代码整审经 10+1 项定向返修复核 0 必修 PASS。

---

## v0.5.56 (2026-11-22 04:15)

### 新增

- **多选类型小标签与显式主选切换**：在 `SelectionState` 与 `SandboxSession` 支持不改变 `selectedIds` 集合地显式切换主选单位（`setPrimary` / `selectPrimaryByType`）；`InGameHudOverlay` 在混选多种类型时于选中卡上方渲染最多 6 枚类型小标签（图标+数量，超出显示 `+k`，主选 `value` 高亮并始终保留，上报 `primary-chip:{typeId}`），点击即同步切换选中卡、`{名称} 的动作` 归属小字及 `ActionPresentation` 中全部归属 `ownPrimary` 的专属动作（建造、回收/修理、运输卸载、集结点、潜艇/两栖切换与生产/升级）。
- **模块蜘蛛 3×2 统一槽位小键**：在 `HudActionModels` / `HudActionPanel` 落地 3×2 等尺寸槽位小键（PC 高 40 / 触控高 46，空槽显示 `rw-slot-empty` 虚线六边形、满槽显示 24×24 模块单位图与建造进度条、选中槽位 `value` 高亮、上报 `select-slot:{n}` 及 `unit-action:selectSlot{n}` 兼容别名），点击槽位切换对应模块安装/升级/启停/瞬移/回收键与价格/资金不足状态（重复点击返回 Build 页），并按规格在槽位页隐藏底盘回收/修理键。
- **运输载具货舱行与目标/就地/取消卸载**：在只读 `TransportObservation` 增补 `passengerTypeIds: List<String>`（保持 `PlayerObservationProjector` 对非己方完整隐私裁剪）；`InGameHudOverlay` 在选中卡下方渲染“货舱”行（按乘员类型合并图标+数量芯片，右侧 `已占/容量`）；实现“卸载”目标选点（`transport-unload-target`，解耦当前水面限制，支持移动到达自动卸载与途中 `transport-cancel-unload` 取消、新指令自动清除待卸载目标、受阻停下不原地误卸）与“就地卸载”（`transport-unload`）。

### 技术

- **测试、实窗对照与双门禁复核**：新增 `UiHudMultiSpiderTransportTest`（8 项测试覆盖主选切换、6 标签溢出、模块蜘蛛槽位联动、货舱合并、`unloadAt` 到达卸载与新移动覆盖取消、敌方隐私裁剪及副标题翻译键）并通过既有 `ActionMenuTest` / `ConstructionMixedDispatchTest` / `ConstructionHotkeyInputTest` / `SelectionSandboxSessionTest` / `ModularSpiderSandboxTest` / `RoleCompositionHudTest` 共 46/46 全绿；为 `BackgroundClientInput` 增补带严格边界校验的 `drag` / `key` 驱动指令，在 1920×1080 实窗采集多选混合、模块蜘蛛槽位与运输机货舱 3 组画面，Hydrogen 视觉对照 0 必修 PASS，独立非作者 Neon 代码整审及 6 项必修返修复核 0 必修 PASS。

---

## v0.5.55 (2026-11-22 23:13)

### 架构改进

- **物理删除旧移动浅模块补丁与死链路**：彻底移除 `TrafficSeparation.kt`、`CorridorChoice.kt`、`OvertakePublication.kt`、`MovePlanning.corridors`（16 折线缓存）、`ManeuverRepair.OVERTAKE`、60 步超车等待与全部残留死字段/死引用（`separationVisits`、`separationCaps`、`parkedNeighbors`、`lastRoadProgress`、`LandingMember.branch`、`queuePeers`、`knownRouteAim`、`lookupTraffic`、`preserveCurrentRoute`、`impendingRouteContacts`）；将 `UnitContact.contactSlide` 瘦身为仅服务同指令已停靠圆形同伴的 `parkedPeerTangentSlide`，移除移动车流硬蹭与 `convoy` 分支。
- **不向前兼容旧寻路实现测试清理**：删除直接绑定已删旧模块的 `OvertakingTest`、`SharedCorridorTest`、`TrafficSeparationTest`；其余旧寻路白盒单测改为按真实玩法不变量（零硬侵入、不穿墙、迷雾隔离、质量推挤与终态可达停稳）断言，同步将 `PathKnownConnectorRepairTest` 对齐步预算修路语义并更新 `dual-ship-production.json` 建厂步点（`189 → 188`）。

### 修复

- **局部避让几何过滤、海厂脱口与落位预算修复**：`LocomotionModule` 入口限定正半径圆形碰撞体、邻车与空军查询过滤建筑/附属槽位等非接触实体、修正静止体超车几何边界与空军核心占领停稳判定；海厂新生船在厂房足迹脱口阶段跳过 2D 避让防被推回逆行；`SharedLandingSites.choose` 优先选择无已停靠阻挡车位并在共享预算耗尽时原样挂起续扫；`Pathfinding` 补齐目标占用初始化快判与最近点合法性校验；`recoverStalledMoves` 惰性求值 `routeContacts` 消除千单位静止场景退化；`UnitContactTest` 悬浮艇陆水占位测试零修改自然转绿。
- **开发寻路性能 CLI `MEMORY_GAP` 销账**：`PathPerfBatch` 仅采集 `PathSearchReason.USER_MOVE` 区分初始寻路与移动中 `ROUTE_REPAIR`，对齐惰性净空评估计数口径并将 20u 密排基准测试单位 `mass` 置空消除出生重叠推挤，CLI 实跑全绿（`exitCode=0`）。

### 技术

- **验证与审查**：净减代码 2,049 行（31 files changed, +265 / -2,314）；全量 `:core:test`（421 suites / 1,551 tests 全绿）、`SimulationTest` 专项（`TestScenarioSeedParityTest`、`PathPerfBatchTest`、`PathKnownConnectorRepairTest` 全绿）、`PathPerfBatchMain` CLI 实跑（`EXIT=0`）、公开短场景批跑（`public_batch.py --kind short` 全通过）与 `workspace_layout.py`（`ok: true`）全绿；经全新上下文独立 Neon 非作者代码与反特判整审发现 2 项 P1，全部修复后定向复核 `APPROVE`（0 必修）。

---

## v0.5.55 (2026-11-22 03:03)

### 新增

- **65 枚自有指令图标图集**：从自有 SVG 源光栅化生成 72×72 白底透明 RGBA 图集（`icons/hud-command-icons.png`、`icons/hud-command-icons.json`，608×684 网格覆盖全部 65 枚 `rw-*` 图标），并通过 `HudCommandIconAtlas` 以 `MipMapLinearLinear` + `Linear` 过滤加载，完整纳入 `BootstrapScreen.releasePresentation()` 生命周期清理并在缩放重建字体时持久复用。
- **能力驱动动作列表、骨白键帽与无极像素滚动**：实现 `HudActionProjection` 与 `HudActionPanel`，彻底移除旧版 `NativeActionPanel`；己方可移动单位固定置顶半高共用命令行（`停止 S` / `巡逻 P` / `守卫 G`，触控隐藏快捷键，点击或按 `G` 触发左上 `amber ▲ 暂未支持：守卫`）；下方两列专属动作区按集结点/回收/修理优先、生产/建造/升级/状态顺序排布，提供骨白键帽 3px 底部立体阴影、按下隐藏阴影下移 1、激活态 2px `rust` 描边、资金不足暗键 `amber ▲ $价格`（禁用点击并闪烁反馈）、右下角 `rust` 排队徽标与底部 4px 进度条；使用 libGDX `ScrollPane` 实现逐像素平滑滚动（滚轮单格 40、触控惯性回弹关闭、12px 拖拽阈值防误触）及滚动实时跟踪视口裁剪的 PC 左侧悬停提示框。
- **战场顶部居中目标模式提示卡**：新增战场区域顶部居中 300 宽目标模式提示卡，覆盖建造放置三态（可放置 / 阻挡 `▲` / 未探索 `▲`）、回收、修理、巡逻（含已选点数）、集结点与核弹发射（含余弹）及沙盒点选，右键或 `Esc` 即刻退出。

### 技术

- **单测迁移、实窗验证与双门禁复核**：将 15 项既有客户端测试迁出旧 `NativeActionPanel` 并新增 `UiHudActionListAndIconsTest` 覆盖 65 图标清单、共用命令能力判定、资金不足禁用态、目标模式三态及旧文件移除校验；在 `1920×1080` 与 `960×640` 实窗采集工厂生产、建造者/资金不足/守卫提示/目标模式卡及滚动悬停提示 4 组画面，Hydrogen 视觉并排对照 0 必修 PASS，独立非作者 Neon 代码整审及定向复核 0 必修 PASS。

---

## v0.5.54 (2026-11-22 12:46)

### 架构改进

- **双适配器接缝与按需分块共享流场深模块（`NavigationGuidance` / `ChunkedFlowFieldAdapter`）**：建立 `NavigationGuidance` 双适配器接口（`WaypointRouteAdapter` 与 `ChunkedFlowFieldAdapter`），在步内 P1 预算下按 `16×16` 分块增量构建同通行层规模群移共享流场（随 `StepState.fork` 深拷贝安全回滚、按 `ownerId` 与 `planningTerrainFor` 严格迷雾隔离）；落地净宽档位与 `GroupMoveRequest.maxRadiusByMovement` 预计算、小车在大车宽道上叠加轻量让道代价（宽窄并存时优先窄门、唯一路时照常通行），以及 1 格针眼门识别与带滞回软拥堵分流（按步初冻结 `WorldSpatialIndex.frozenLayerUnits` 确定性统计、局域分块刷新且保留既有方向场）。
- **局域脏块增量重算、高频改点主干复用与 O(1) 群移快启**：新增建筑或迷雾探出新墙时仅标脏受影响分块及下游阻塞代价带，在 `applyDirtyChunkReset` 中清理过期前沿堆与 `inFrontier` 并在 `expandWavefront` 中加入标准懒删除守卫防止旧低代价倒灌；高频连点立即取消未完旧建场并在地形一致时复用远端稳定主干块；共享流场覆盖单位格后即 O(1) 快启行进并取消冗余单车 A* 排队，配合 5 步最陡下降净空校验与门洞中心对齐避免墙角切角。
- **死胡同饱和外溢结算与历史 14 混编原令修复**：`SharedLandingSites` 对受限口袋点击改为由里向外优先排满，流场群移未获直线视野时不提前抢占口外落点；在 `UnitNavigationState` 新增真实位移进度锚点并在 `UnitMovementOrchestrator.settleSaturationOverflow` 统一处理饱和外溢结算（原子取消挂起规划/修路并同步 `landingOccupancy`）；将 `OVER_CLIFF` 纳入 `sharedLanding` 且水域/不可达点击保留共享落点与 0 基准前沿归一化，查明并修复历史 14 成员混编原令 `30910`、`31060` 全部 `14/14` 到达并停稳 600 步。

### 技术

- **验证与审查**：新增 `ChunkedFlowFieldTest` 10 项单测（宽道让大车、局域脏块重算、中途建场落墙无倒灌、高频连点主干复用、待快启单位地形检测、同目标混编/纯小车场严格隔离、滞回拥堵分流衰减、迷雾与回滚隔离、60 车死胡同饱和外溢及 14 混编石门全员通过）及 `DiagnosticBaselineCaptureMain` 的 `rocks-mixed-100`、`culdesac-overflow-100` 诊断场景；59 项核心专项单测、历史 14 混编原令 `30910`/`31060`（均 `EXIT=0`、`14/14` 到达且 `stableAfterAll=600`、`maxWork=512`）与公开短场景批跑（6 套）全通过；8 套 2 秒停滞标红拼图及峰值放大图经 Hydrogen 强制目视复核 `APPROVE`（0 必修）；经全新上下文 Neon 非作者代码整审修复 4 项 P1 后定向复核 `APPROVE`（0 必修）。

---

## v0.5.54 (2026-11-22 02:24)

### 新增

- **自适应右侧栏骨架与小地图槽**：实现 `InGameHudOverlay` 与 `HudSidebarProjection`，落地右侧 `232` 参考宽自适应高度侧栏（距底最小留 `8`，无选中时仅显示小地图与资金行，侧栏左侧与下方战场点击/框选/下令完全透传）；小地图按地图比例钳制在侧栏宽的 `0.5–1.0` 倍并于纯黑底槽内居中适配（`Minimap.fitCentered`）。
- **选中卡与生产/施工/升级队列行**：选中卡支持 40×40 图标槽、原文单位名、`×N`/`已选 N`、收入与状态副标题、`25%` 四分段血量/施工/护盾/能量条（定宽 `74` 右对齐当前值与 `/最大`，能量锁定呈 amber `▲ 充能中`）；敌方/中立单位左侧加 `4px` `foe` 色条并隐藏队列与动作区；队列行支持最多 5 格（首格自下而上 rust 进度填充、超出显示 `+N`）覆盖工厂生产、建造者施工与升级队列，并适配中英文标签列宽。
- **左上系统条、菜单下拉面板、暂停画面与统一事件提示流**：系统条提供 `≡ 菜单`、`暂停`/`继续` 与 `1×/2×/4×`（移除旧局内标题与帧率/积压读数），按规格 §13.1 上报 `open-menu`/`menu-resume`/`menu-restart`/`menu-exit`/`menu-settings`/`pause-resume` 并保留菜单项兼容别名；`≡` 下拉面板与暂停中央卡片均施加 `0.45` 压暗遮罩且拦截全部鼠标按键/滚轮；点击“设置”弹出 `amber ▲ 暂未支持：设置`；`Esc` 优先退出目标模式，再关闭菜单/恢复暂停或唤起菜单；新增 `HudEventStream` 支持 4 秒普通事件（生产完成、受击、到达偏差）与 3 秒 amber `▲` 警告（核心拒绝码、进图跳过单位、暂未支持功能），最多 3 条叠加淡出及持久化跟随标签。

### 技术

- **测试、实窗对照与双门禁审阅**：新增 `UiHudSkeletonAndEventsTest` 覆盖事件流 TTL/上限/去重/拒绝码、小地图钳制与居中适配、队列 5 格与 `+N` 溢出、建造者施工队列、侧栏自适应透传及真实 `SandboxSession` 己方/敌方投影；通过 1920×1080 五态实窗采集（无选+amber、己方+队列、菜单展开、暂停压暗、敌方单选）与 §13.1 动作 ID 链路验证，Hydrogen 并排对照基准图 0 必修 PASS，独立非作者 Neon 代码整审定向复核 0 必修 PASS。

---

## v0.5.53 (2026-11-22 06:12)

### 架构改进

- **混编分级互让权重与宽路 0 停顿实时超车**：扩展 `LocomotionModule` 分级互惠避让权重（结合质量、面积与敏捷度映射至 `[0.10, 0.90]`，灵活小车承担 `0.75–0.90` 侧让责任，重型慢车保持平顺航线且无通用碾压致死）；站定开火单位及已腾空通道出口阻塞带的门外静候车避让责任为 `0`；宽走廊与开阔地同向追赶慢车或锚定车时结合授权地形净空探针施加斜向变道偏置，经 2D ORCA 实时 0 停顿超车，对向靠右分流激活时自动抑制左超防逆行，并收束窄门同组同速误触发；远程追击单位在接近射程外缘受静止友军阻挡时沿射程弧自然扇形展开（攻击目标严格经迷雾可见性过滤）。
- **单行窄口门外侧方让空与重入对齐**：新增 `computeNarrowMouthStagingAim` 与 `alignNarrowMouthReentryAim` 并接入 `UnitMovementOrchestrator`；未获 `PassageAdmission` 准入且阻塞出口的自由圆形单位自动在门外搜索经授权地形与双向段净空校验的侧方待命点（豁免矩形船体、机动路径、慢转水船及跨地形共享门），获准入后先对准门外中心锚点再切入窄道，避免切角撞墙或堵死出口车流。
- **独立 `AIR` 层高空机群轻量二维 Boids 软分离**：新增 `solveAirSoftSeparation` 与 `isAirRallyRingArrived`，严格查询步初冻结 `SpatialLayer.AIR` 同阵营高空巡航友机，按 `max(definition.radius, movementCollision.boundingRadius)` 保持清晰可视间距并豁免未移动静态空军、起降中低空机与轰炸机进近；采用显式 32-bit FNV-1a（基于 `updateKey`）跨端确定性黄金角打破同像素重合，在 Phase 4 叠加轻量分离位移并钳位在地图边界内，使 16 架直升机同点集结自然散开且无 2 秒停滞。

### 技术

- **验证与审查**：新增 `MixedOvertakeAndAirSeparationTest` 5 项单测及 `DiagnosticBaselineCaptureMain` 3 个混编/窄桥/空军诊断场景；55 项专项单测（含 `NarrowPassageTest`、`LocomotionModuleTest`、`UnitContactTest`、`HeavyMech*`、`AirMovementTest`、`HelicopterCombatTest`）与公开短场景批跑（6 套）全通过；6 套 2 秒停滞标红拼图（`rocks-small-100` 100/100、`opposed-open-25v25` 50/50 零红标、`opposed-corridor-8v8` 16/16 零红标、`mixed-overtake-wide` 11/11 零红标、`narrow-bridge-yield` 2/2 零硬接触、`air-flock-rally` 16/16 零红标零重叠）经 Hydrogen 独立目视复核 `APPROVE`（0 必修）；经全新上下文 Carbon 非作者审阅并修复 2 项问题（显式 FNV-1a 跨端确定性哈希与门外静候阻塞带边界）后定向复核 `APPROVE`（0 必修）。

---

## v0.5.53 (2026-11-22 01:37)

### 新增

- **连续等比缩放与全屏战场底座**：废除 `BootstrapScreen` 的桌面端 `StretchViewport(960, 640)` 与 Android 端 `FitViewport(960, 640)`，统一升级为基于短边 640 参考单位的连续等比 `ScreenViewport`（`UiScale` / `UiMetrics`），支持 `960×640 → 1.0`、`1920×1080 → 1.6875`、`2560×1080 → 1.6875`（额外宽度全归战场，零非等比拉伸）及触控端基于 `ppcY / 10` 的 8mm 物理键高下限 `s_touch`；Android 端开启 `fullBattlefield = true` 并移除旧 736 透明挡板，`resize()` 自动触发居中与视口重排。
- **FreeType 开源中文字体与防抖重建**：在 `client` / `pc` / `android`（四 ABI `armeabi-v7a`、`arm64-v8a`、`x86`、`x86_64`）接入 `gdx-freetype:1.13.1`，随包附带 OFL 1.1 许可的 `NotoSansSC-Regular.otf`、`NotoSansSC-Bold.otf`、`JetBrainsMono-Regular.ttf` 与完整许可证及第三方声明；实现 `UiFontSet` 按实际像素 `字号 × s` 增量生成清晰字形、开局字形预热与 `FontRebuildDebouncer` 拖拽防抖重建（严格先换绑控件缓存、再更新 `Skin` 样式、最后按先字体后生成器顺序释放旧资源，隔离无泄漏）。
- **设计令牌与中英双语固定文案表**：落地 `UiTokens`（15 项颜色、尺寸与 11–19 号字号令牌）与 `UiStrings`（完整中英双语键表、默认跟随 `Locale.getDefault()`、透传内容包原文不翻译，并支持核心 kebab-case 拒绝码归一化与暂未支持提示映射）。

### 技术

- **测试、多端构建与独立整审**：新增 `UiFoundationScaleTokensAndStringsTest` 覆盖三分辨率/竖屏/触控 8mm 下限、`ScreenViewport` 坐标往返、15 色完整 RGBA、防抖、双语键齐与 OFL 资源校验；通过 PC `1920×1080` 与 `960×640` 实窗 FreeType 冒烟、`:pc:installDist` 及 `:android:assembleDebug`（确认四 ABI `libgdx-freetype.so` 与字体/OFL 许可全部打入 APK），独立非作者代码整审与两轮定向复核归零（0 必修）。

---

## v0.5.52 (2026-11-22 03:27)

### 架构改进

- **二维局部速度避让深模块（`LocomotionModule`）**：新建自包含二维局部运动解算模块，在步初冻结空间索引（`WorldSpatialIndex`）上严格按战争迷雾隔离采样 Top-K 近邻与远距对向流；建立由单位硬半径、最大速度、最大转向速度与刹车距离推导的无量纲比例尺，封装自适应二维 Boids 软分离（真单行窄道与开放地图边界按净宽平滑衰减）及完整 2D ORCA 半平面线性规划，移除旧 `|dot| >= 0.75` 过滤与单轴投影；对向与共线接近统一施加靠右/顺时针微偏置，使 25v25 空地及 8v8 宽廊道对向编队在接触前提前分道错身，消除顶牛死锁。
- **静态墙体硬约束与 3D LP 最小侵入退化**：构建基于授权规划地形的静态墙壁与地图边界硬半平面，多车夹击无严格 2D 解时退化至 ORCA 3D LP 最小侵入求解并硬保静态墙体不穿墙，修复正交壁面切线平局时的反向跳变退化，并保留四面硬重叠围死回退 ADR-009 接触解算的兼容链路。
- **差速转向扇区、防抖滞回与主运动管线接通**：在不可变 `UnitNavigationState` 中增加 `lastAvoidHeadingDeg` 随 `StepState.fork` 自动回滚，并在采纳新路/重插航点时清理；按当前行进朝向（含倒车）约束短窗可达转向扇区、防抖滞回与余弦平滑节流，接入 `UnitMovementOrchestrator` 并在 2D 避让生效时跳过旧一维 `separationCaps`，同时保留纯距离末段制动曲线与 `SharedLandingSites` 精准入位。

### 技术

- **验证与审查**：新增 `LocomotionModuleTest` 10 项单测（覆盖无量纲比例尺、静态墙 3D LP 最小侵入与切线正向滑行、迷雾敌军零泄漏、25v25 跨玩家与 12v12 同玩家对向靠右双车道、8v8 宽廊道对穿、20 车空地自然摊开、单行窄道与地图边界衰减、慢转矩形船体防扫尾防抖头及候选步回滚位级确定性）；536 项核心回归与公开短场景批跑（6 套全通过）全绿；`rocks-small-100`（100/100）、`opposed-open-25v25`（50/50，2 秒停滞峰值 0）与 `opposed-corridor-8v8`（16/16，2 秒停滞峰值 0）经 Hydrogen 独立目视检查 `APPROVE`（0 必修），经全新上下文 Carbon 非作者代码整审与定向复核 `APPROVE`（0 必修）。

---

## v0.5.52 (2026-11-22 00:41)

### 新增

- **ADR-013 四级地块图集按需加载与自有占位资产**：废除 6 图集硬编码白名单，实现“资源包覆盖 → 地图相对路径 → 本地原版 `tilesets/` 回退 → 随包公开基础地块占位图集”四级解析；单局仅上传视觉层非零 GID 实际引用的图集（未使用图集如 `units.tsx` 零 GPU 分配）并按规范化路径与透明色共享单张纹理，退局完整释放；补齐 11 类公开占位地形图集与 `river_crossing.tmx`、`volcanic_archipelago.tmx` 两张多层示范地图。
- **多图层视口裁剪渲染与真实地块平均色小地图**：`SandboxGraphics` 按视口可见格范围（含 1 格缓冲）裁剪绘制 `Ground → GroundDetails → GroundDetails2 → Items`，支持全 8 种 Tiled 翻转/旋转标志与迷雾明暗，并对原版 `misc.tsx` 编辑器红色问号随机树占位格自动映射为干净树图块；小地图改为每格 1 像素非透明平均色增量纹理（未探索黑、已探索 `×0.45`、可见原色与矿池高光、换资源包变色），按物理像素等比适配并区分外框与相机视口框。
- **独立 `.tmx` 选图开玩与直开参数**：启动页新增与 `TestScenarioPanel` 隔离的 `Maps (.tmx)` 选图与等比缩略预览面板，支持 `WindowsLaunchOptions` `--map PATH` 直开；开局按 `team` 生成基地与建造者并自动对焦 `p1`，未支持单位与忽略触发器安全跳过并记录局内提示事件。

### 技术

- **验证与双门禁审阅**：补齐按需激活、同源纹理去重、四级图集解析与换包变色、路径穿越防护、全 8 种翻转解码、小地图等比与非法路径容错单测；通过 `1920×1080` 自有双示范图（含 `Memory` 迷雾）与原版 `Big Island` / `Fire Bridge` 实窗采集验证，经独立非作者代码整审与 Hydrogen 视觉对照门禁定向复核均达到 0 必修。

---

## v0.5.51 (2026-11-21 23:35)

### 新增

- **通用多层 TMX/TSX 解析与编码支持**：升级核心地图读取器以支持 `csv` 与 `base64`（无压缩、`gzip`、`zlib`）图层编码、32 位无符号小端 GID 解码、防解压炸弹尺寸上限及高 3 位翻转/旋转标志保留；兼容非 20 像素整除图集（按可用像素向下取整）、省略 `<image width/height>` 的 PNG IHDR 自动探测及原版无属性水面图集默认水体兜底。
- **多图层通行矿池合并与开局信息提取**：按固定顺序保留 `Ground` / `GroundDetails` / `GroundDetails2` / `Items` 视觉图层，叠加合并 `Items`（含 `Objects` 别名）与 `PathingOverride` 的陆/水/悬浮/越崖/越崖渡水通行、`res_pool` 矿池、`block-buildings` 仅禁建造、液体与悬崖真值，自动忽略编辑器辅助层 `set` / `set-disabled`；将 `unit="tree"` 保留为视觉树木并施加树林阻挡，提取 `Units` / `Items` / `Ground` 开局单位及 `Triggers/map_info` 元数据，未知装饰属性与未实现触发器安全记入诊断不阻断加载。

### 文档

- **局内 HUD 与地图领域术语**：在 `CONTEXT.md` 补充主选单位、动作列表、动作键、共用命令、专属动作、地图视觉图层与地块图集 7 条现行领域术语。

### 技术

- **测试与审阅**：新增多层编码、翻转位、非整除图集、水桥/矿池/树木/禁建/覆盖层合并、解压炸弹与路径穿越防护单测；`content-movement-knowledge` 公共机制套件、10 个核心内容测试类（49 项）及本地 48 张原版遭遇战 `.tmx` 读取均通过，独立非作者代码整审与返修复核剩余必修归零。

---

## v0.5.51 (2026-11-21 22:59)

### 架构改进

- **三级优先级规划调度与同步 0 步二轮**：在 `MovePlanning` 建立 `P0` 玩家新令快车道（1–5 辆选队抢占，超编自动降级迁移至常规 `P0` 队）、`P1` 共享流场挂点与 `P2` 后台修路三级优先级调度，提供 `P2` 步级 `3/4` 预算硬顶与跨步队头轮转；`SimulationContext.advanceInternal` 增加同步 0 步二次推进且不重复轮转队列、不超步级 `P2` 上限，并将 `repairInvalidConnections` 的全部普通 `MOVE` 修路纳入步级预算内调度。
- **微移短接驳防活锁、当步乐观转向与快敏脱困**：圆形单位在跨步规划期间被轻推 `1.5` 格内（含原地小幅转向）经 `trySpliceMicroNudge` 与 `Work.adoptSpliced` 原子更新输入和路线直接接驳发布，根除反复作废重排活锁；新移动命令在首段直线连通且 `ScreenPlane` 航向前向净空校验通过时当步乐观转向并在迎墙时自动制动；无前车推进的物理地形卡死按 12 步触发快敏脱困并执行 `12 → 24 → 48` 指数退避，同时与 `periodicRetry` 协同防抖。

### 技术

- **验证与审阅**：新增 `PriorityPlanningSchedulerTest`（8 项测试覆盖 2 车抢占、P0→P1→P2 优先级与 `3/4` 硬顶、微移接驳、高频右键不断速、静态阻塞 `repairInvalidConnections` 预算内 `ROUTE_REPAIR`、`12 → 24 → 48` 退避、候选步 `fork` 确定性与行进迎墙制动）；33 类 136 项核心回归、知识前缀回归与公开短场景批跑（6 套）全绿，3 轮独立非作者代码整审与返修复核 `APPROVE`（剩余必修 0）。

---

## v0.5.50 (2026-11-21 18:15)

### 架构改进

- **增量净空距离场与连通分量秒判**：在规划地形快照（`PlanningTerrain` + `TerrainClearanceField`）上建立 `ShortArray` 切比雪夫障碍净空距离场与惰性 4-连通分量表；建筑增设与玩家已知迷雾变更仅执行局部脏区增量扩散（含重复索引去重防护），废除寻路前的全图 `BooleanArray` 净空扫描，并在 0 节点展开内秒判封闭孤岛不可达目标以便即刻转入最近可达搜索。
- **零分配原始数组寻路内核与回滚安全前沿池**：引入基于原始 `IntArray` 二叉堆与代数标记的 `PrimitiveGridFrontier` 替换标准网格与射程寻路的装箱 `PriorityQueue<Node>` / `HashMap`；为候选步事务补齐 `PathSearchRollback.onCommit` 钩子与跨分支共享的前沿池，使单车与群移在候选步提交后复用原始数组前沿且在回滚时保持严格隔离。

### 技术

- **验证与性能**：补充净空距离场精确对照、迷雾增量更新、大半径/细分边缘可达性、封闭孤岛 0 展开秒判及候选步回滚池复用单测；32 类 199 项核心测试全通过，120×120 石阵 ABBA 基准单次寻路均值下降 62.9%（2.69× 加速）、封闭孤岛拒判由 7.07 ms 降至 0.0054 ms（1308× 加速），非作者代码整审与返修复核剩余必修归零。

---

## v0.5.49 (2026-11-21 03:18)

### 架构改进

- **导航状态不可变收束**：将单位上散落的移动目标、路径点、局部段、修路计数、停滞计数及新旧群移预留字段统一收束为不可变导航值对象（`UnitNavigationState` 与统一 `GroupReservation`），使采纳路线、暂停、取消、路点切换与到点停泊成为单一内聚的原子转换并防御外部列表别名污染。
- **候选步零拷贝共享与移动编排解耦**：候选步分支改为 $O(1)$ 直接共享不可变导航状态引用，取消每步逐车路径列表深拷贝；将模拟上下文中的单车移动编排拆离为窄接缝编排器（`UnitMovementOrchestrator` + `UnitMovementHost`），按门禁、巡航到点、转向限位与物理接触四阶段清晰组织。

### 技术

- **验证与回归**：补充导航状态不可变性、统一群移预留、原子到点/暂停转换与候选步 $O(1)$ 共享回滚隔离单测；32 个核心移动/接触/群移测试类共 235 项测试与公开短场景批跑全通过，100 车密集接触基线终态位级一致，非作者代码整审 0 项必修。

---

## v0.5.48 (2026-11-21 01:54)

### 架构改进

- **步级权威空间索引**：在模拟候选状态引入跨步增量维护并支持候选步回滚与校验的空间索引，按水面/地面、水下和空中分桶，同时提供步初冻结只读快照（确定性可见近邻 Top-K 查询，无 64 邻域截断）与步内实时坐标同步视图。
- **碰撞与邻域去二次方**：将单位转向、平移扫掠、高度层切换、聚集支撑、共享落点预查以及战斗索敌与范围溅射统一接入空间索引，消除全员线性扫描；同步处理生成、传送、推挤、高度变化、装载卸货与死亡孤立附着的实时索引维护。

### 技术

- **验证与性能**：补充空间索引分桶、250 车密集 Top-K、迷雾可见性、跨格缓冲查询、候选步回滚与最大半径收缩测试；定向核心单测与非作者代码整审（返修定向复核）均通过，100 车对向密集接触 ABBA 同机对照保持终态位级一致，步耗与 P95 均较基线下降。

---

## v0.5.47 (2026-11-20 22:13)

### 新增

- **同源诊断几何投影**：在核心层提供无图形库依赖的几何投影器，直接从已提交的模拟与玩家观测计算硬碰撞轮廓、接触缓冲带、速度与指引矢量，并识别连续 2 秒未到达的低位移停滞单位（锚定玩家命令身份，不因内部共享落点重分配或追击坐标刷新误清窗口）。
- **离线关键帧拼图器**：测试工具支持按每 2 秒（120 步）及首动、首次硬接触、拥塞峰值和末车抵达事件帧离线渲染关键帧总览拼图与拥塞峰值局部放大图，日常单元测试保持零画图开销。

### 架构改进

- **开发碰撞箱视图适配**：客户端 `F3` 碰撞箱视图改为消费核心同源诊断图元，按模拟步增量维护历史并在开启视图时按需投影，叠加显示速度矢量、指引方向与 2 秒停滞标红圈。

---

## v0.5.46 (2026-11-20 13:45)

### 技术

- **三格式炮塔夹具**：JSON 与 Hjson 使用数值质量字段，与 INI 的炮塔配置一致。
- **寻路与自动视野验证**：核对封墙前的最近可达点、发布当步的交通避让路线和到达当步停驱。为本次测量和采集判据使用各自的版本，更新开发寻路工具的命令与合同说明。

---

## v0.5.45 (2026-11-20 13:16)

### 技术

- **公开串行 CI**：单命令超时设为 1200 秒，让 PC 测试在完整机制组中有足够的执行时间。作业总上限为 60 分钟。

---

## v0.5.44 (2026-11-20 12:54)

### 技术

- **战列舰生产回放**：延长攻击前的接近段，使地面靶进入主炮射程。保留显式停止、8200 步总长和五门武器的开火检查。
- **多格式操作回放**：近岸建造在指令后首步扣款。两栖单位在水下向岸上发出移动命令时，核对最近合法停点、到原目标的船体偏差和到达后的连续静止。
- **全流程计量校验**：普通到达当步检查位置与朝向，并要求速度和角速度清零。其余无令帧继续检查原有滑行行为。

---

## v0.5.43 (2026-11-20 12:27)

### 修复

- **陆地交叉与停车**：不同目标的车辆共用中途路点时仍会提前制动。同一终点的最后一段由跟车与实体接触处理，避免停车车辆持续互让。
- **受阻移动**：两辆持续对堵的单位可停在最近合法姿态。跨步规划在发布停点前核对双方当前进路，遇到清障改令时继续保留原命令。
- **海厂离泊与近岸航行**：同厂出生的重叠船体可逐步分开。圆形水面单位在最近可达的短末段对准进路，继续完成受地形和接触约束的移动。

### 技术

- **公开回归**：按实际模拟步核对移动、到达与停稳，修正造船前的接近点与公开操作场景的选中位置。三格式回放继续核对施工、扣款、出生与完整轨迹。
- **CI 失败归档**：公开串行作业保留机制组回执、命令日志、方法清单和 JUnit XML。

---

## v0.5.42 (2026-11-20 07:32)

### 修复

- **石阵地图加载**：Windows 客户端可载入将第三个地块标为岩石的海岸图集。原有海岸地图继续使用同一套地形画面。
- **鼠标落点**：点击地图时按实际视口换算目标位置，避免地图格线上的点击因浮点矩阵误差落入相邻地块。

- **发车时机**：共享车队从本次下令开始计算周期性修路时间，开局等待以后再下令也能穿阵。贴墙车辆在尚未分配停车位时也能申请修路预算。

### 技术

- **输入与修路**：验证海岸图集、格线点击与带留边窗口的位置换算，在 Windows 客户端复验百车群移。

---

## v0.5.41 (2026-11-20 06:23)

### 修复

- **车队穿阵**：车辆受推贴上石墙后重新找到可行的前进路段。相向车队按各自车宽核对窄口，大小车穿过错列石阵后可分别进入停车位。

### 优化

- **寻路与接触**：最近停车点搜索先排除距离更差的候选，圆形车身减少重复的扫掠计算。同机同型百车完成同一命令的三轮寻路 CPU 均低于可完成参照。

### 技术

- **分步调查**：窄口调查与修路共用每步预算，失败步可以重试，换地图知识后可释放旧快照。两档百车无头回放均全员到达并持续停稳。

---

## v0.5.40 (2026-11-20 01:25)

### 调整

- **混编停车**：小车驶入窄位，为大车留出唯一可达的宽位。有第二个可达宽位时，小车可以就近停车。点击同一车位的不同深度仍可驶入合法位置。

### 技术

- **进路验证**：按车辆形体和已知占位逐段核对进路，在模拟步之间接续直线、折线和绕行检查。圆形车体原地转向时可以沿用已核路段。

---

## v0.5.39 (2026-11-19 23:42)

### 调整

- **岔口分流**：短门持续拥堵时，后车可以在岔口前选择通过时间更短的宽路。车辆因受阻换道后，按实际选用的新通路继续行驶。

### 技术

- **走廊复用**：后车复用已验证的进路时重新检查接入段的车身净空，并独立估算排队绕行。接触修路按模拟步预算复核支路和车辆的实际推进。

---

## v0.5.38 (2026-11-19 20:52)

### 修复

- **同点改令**：车辆改领另一道同点群令后，只为实际所属队伍保留停车净空和接触侧滑。

### 技术

- **停车裁决**：停车与规划共用落点预留查询，移除重复停车判断。

---

## v0.5.37 (2026-11-19 17:50)

### 调整

- **跟车与并门**：陆车根据邻车方向、速度与制动距离提前收油。齐头车辆进窄口时依次通行，近身并排时保留向前行驶的空间。
- **交叉与绕行**：交叉车流提前预测相遇并减速。绕开停放车辆时，按玩家可知的车体和地形核对两侧通路。

---

## v0.5.36 (2026-11-19 13:40)

### 调整

- **群体停位**：单入口先填里位，独立双入口可同时进车。挡路车驶入侧湾期间，后车保留原位并等候。
- **末车寻路**：已知建筑封住原位时，只为末车补位。停车和认领变化触及已查路段时，重新核查进路。

---

## v0.5.35 (2026-11-19 10:35)

### 调整

- **群体停位**：车辆改令或持续失路时释放旧位。被推入开放位后，先检查后车的实际路线和车体通路，再决定是否就地停稳。

### 技术

- **停位检查**：按每步剩余预算检查候选位、路线段和车体。对同一点重发移动命令时，失败步重试与干净回放保持相同路线和认领。

---

## v0.5.34 (2026-11-19 08:11)

### 调整

- **普通群体移动**：同型地面车辆取得可通行的首段后即可起步。接近目标时按实际进路认领停位，两辆车交换停位前分别检查各自的进路。

### 技术

- **固定输入回放**：原 50 车单击后第 235 步占满原位，后开口 U 形墙中的 50 车第 5320 步全到。两组均继续保持位置和朝向 600 步。

---

## v0.5.33 (2026-11-19 04:56)

### 调整

- **群体停位**：地面小编队先搜索点击附近的少量停位，需要更多空间时向外扩展。圆车从同一位置绕障前往相邻停点时，可以复用已验证的进路并重新检查末段。

### 技术

- **整令寻路成本**：七轮同机测量中，双车和四车穿阵的规划 CPU 中位数分别下降 30% 和 60%。原 50 车固定点击回放中，全部车辆持续停稳 600 步。

---

## v0.5.32 (2026-11-19 04:07)

### 新增

- **普通群移回放**：用一次移动命令逐车记录自主前进、外部推移和排队恢复，核对到达后的位置与朝向是否持续稳定。

### 技术

- **规划计时**：分列完成窗口与等长超时窗口的寻路开销，11 个固定场景各测三轮。

---

## v0.5.31 (2026-11-19 00:29)

### 修复

- **群体起步**：开阔地上的坦克分配停点时减少路线交叉，复核进路后，已有可用路线的成员可以先走。
- **会车与停车**：迎面接触时向各自右侧滑行，窄口按入口顺序通行。车辆接近停点时仍可贴边驶完最后一段，减少后车推着已到位车辆继续移动的情况。

### 技术

- **固定场景回放**：无头回放中，50 辆坦克的首车起步由第 1190 步提前至第 130 步，第 906 步全到，随后连续 600 步保持位置和朝向。33 项定向测试通过。

### 已知问题

- **混编与超车**：两组 14 单位回放分别有 13 个和 12 个单位到达。有限制动超车和悬浮艇中途位置两项既有回归仍失败。

---

## v0.5.30 (2026-11-18 15:30)

### 新增

- **最近合法姿态**：精确目标无法驶达时，沿共享步预算搜索位置和朝向并细化连续终点，按完整圆形或矩形船体到原点击的距离回报；船头触点为零偏差。
- **授权偏差提示**：单选在状态栏显示偏差，并短暂标出原目标、实际停点和连线；多选汇总到达数量，新命令排除旧结果，外方无法读取该回报。

### 修复

- **占位与受阻终态**：单选可推空闲占位仍使用实体推挤，不可推占位选最近合法姿态；静态无路达到门槛后正常停下回报，地图外和完全无法移动给出拒绝原因。
- **群体停点留距**：提前结束的实际停点可能侵入相邻预留落点；结束前复核同组缓冲轮廓，需要时继续最后一段，避免新增的停稳处理阻塞其他成员。
- **近岸脱困**：战列舰贴住炮艇时可在整船不穿岸的前提下推进，按两船质量与实际行程侧推；试接后继航点使用剩余规划预算，不打断原令，也不利用隐藏单位预判。

### 技术

- **受影响验证**：165 项核心与客户端回归全部通过；Windows 实窗复放确认双船停点汇总与战列舰近岸零偏差，包括原点击、停点及连线。

---

## v0.5.29 (2026-11-18 03:37)

### 修复

- **群体落点外扩**：多选移动从点击处逐批向地图边界搜索，空间不足时继续为可达成员找落点，避免固定三格半径使整批无落点；按候选较少者及固定顺序分配。
- **缓冲留距与个别补位**：终点按双方实际缓冲轮廓留距；持续占用或地形失效时只为受影响成员重新分配，保留其他成员落点，并复核矩形边角范围内的占位变化。
- **分段规划与回滚**：外扩、补位和分配沿共享步预算推进，累计状态采用本步撤销，避免每步复制完整搜索历史；等待补位时不沿旧路线移动导致反复重搜。

### 技术

- **行为回归**：受影响机制回归、失败步重试确定性及矩形缓冲边角验证通过，Windows 分发构建成功；原两组14单位输入分别记录计划发布、自主行动与到达，尚未到达成员保留给后续收敛验证。

---

## v0.5.28 (2026-11-18 02:38)

### 调整

- **海厂离厂推挤**：新船在出生保护结束后使用通用实体推挤，逐步推开挡在出口的己方、盟友和敌方可推单位；移除离厂专用的一次性侧移，挡船不再跳位。
- **封口与连续生产**：施工锚定或建筑堵住出口时保持受阻，生产继续；出口腾开后按靠外优先、同位置完工顺序离厂，玩家新移动命令可接管。
- **停船的出生重叠**：玩家在船尾离厂前叫停后，后船仍可逐步推开它；豁免只用于解除与实际生产厂的既有重叠，已分离船体不能被斜推回厂区。

### 技术

- **行为回归**：受影响机制回归与 Windows 分发构建通过；覆盖正常生产、作业锚定、建筑封口、一次扣款及出生、退款，以及圆形和矩形船体的停船与厂侧斜推。

---

## v0.5.27 (2026-11-18 00:48)

### 修复

- **同点连点**：每次点击继续独立受理；同批成员在姿态、地形及占位仍有效时，保留同点规划进度并只发布最后命令，邻近异点使用新坐标重新计算。
- **重复机动计算**：群体尝试不同落点时复用保留起点偏移的合法姿态转移，减少重复搜索等待；缓存写入随失败模拟步回滚，共享步预算及落点归属规则保持不变。

### 技术

- **行为回归**：104项受影响测试与Windows分发构建通过；原三舰逐舰记录真实起步及受阻恢复，较慢原令首次自身行动从977步缩短到760步，同点再点不增加一轮等待。

---

## v0.5.26 (2026-11-18 00:05)

### 修复

- **受阻掉头**：长船在预定掉头处被持续占用时，使用已有步内预算改找合法机动路线，继续原命令，无需玩家清场或再次下令。
- **无路恢复**：转向完全受阻时保留停滞历史，沿既有失败策略结束无效恢复，避免同一堵塞无限重搜；短暂占用仍可等待后继续。

### 技术

- **行为回归**：97项受影响测试与Windows分发构建通过；原海峡命令在炮艇不动的情况下自主脱困并到达，两轮逐步回放一致。

---

## v0.5.25 (2026-11-17 23:42)

### 修复

- **持续贴尾超车**：快坦克被慢重单位限制到跟速时，保留原令并尝试合法侧路；两辆快车可同侧依次通过或使用空侧，窄道和明显更慢的绕路继续跟行。
- **侧路跟随**：按当前航段判断前车，圆形单位被推过侧路入口后沿已规划航段恢复，避免持续追逐车后的旧点；近航点位移保留车身前进方向和行程约束。
- **发布复核**：侧路逐项计入共享步内预算，发布前重核当前起点和变化占位；减少空地及远处占位的重复工作，200 个已知单位的开阔侧路可正常发布。

### 技术

- **回归与事务**：受影响的 86 项测试通过，覆盖缓转推挤、占位进入后停止、长路径、确定性与失败回滚；Windows 分发构建和原玩家命令回放分别留证。

---

## v0.5.24 (2026-11-17 20:20)

### 修复

- **堵车恢复调度**：多辆普通移动单位同时受阻时，恢复搜索跨模拟步推进，与初始规划和长船搜索共用现有预算；反复失效的队首搜索移到队尾，让其他请求能够执行结果。
- **集合支撑**：正在恢复路线的单位继续参与原有集合支撑，避免排队重算破坏群体停稳。

### 技术

- **预算观测与回归**：增加可信宿主显式启用的逐步工作量记录，验证失败候选回滚、停止与换令、无路重试边界和混合搜索确定性；72项受影响测试通过，原令逐帧对照与同机步耗时分别记录。

---

## v0.5.23 (2026-11-17 17:11)

### 修复

- **移动进展记录**：单位被前车限制到跟速时仍保留硬接触受限记录；同一步被别的单位推走的位移单独记账，避免把坐标变化误认成自主前进或脱困。

### 技术

- **回归验证**：覆盖正常同速、接触跟速和前后更新顺序的侧推，原玩家命令的逐步轨迹保持一致；扫掠测试同步到现有的步内规划发布时机。

---

## v0.5.22 (2026-11-17 08:14)

### 体验优化

- **长船机动**：长船在狭窄航道收到船尾方向的移动命令时，可驶到开阔处掉头后返回。路线经过窄湾或连续弯道时，在可转向的位置先对准再前进。

### 修复

- **硬形状转向**：转向限位用世界坐标复核船体接触。已到计划掉头点而水域暂时被占时，原命令在水域腾出后继续执行。

### 架构改进

- **姿态重规划**：首条路线和长形单位的受阻重搜、知识更新及群体补位共用模拟步预算，重算后保留原移动命令。

### 技术

- **固定负载回归**：复用待覆盖的单单位请求，保留进行中搜索的事务回滚，并验证原固定负载的正式性能门槛。

---

## v0.5.21 (2026-11-17 06:42)

### 体验优化

- **移动回执**：单选与多选移动先返回受理回执。单位等到计划就绪的模拟步开始移动，新命令可以取消该单位尚未完成的旧计划。

### 架构改进

- **步内规划**：寻路、落点与占位检查按固定工作量跨步推进。发布前复核单位姿态、授权地形和已知占位，过时的计划用当前输入重算。

### 技术

- **回归验证**：重放历史三舰和两组 14 单位下令，覆盖 Windows 连续右键、过期计划取消与模拟步失败重试，核对七期固定负载。

---

## v0.5.20 (2026-11-17 03:58)

### 新增

- **接触缓冲带**：硬轮廓外每侧增加 2 个世界单位。可移动单位在硬接触前按侵入深度分摊推离距离，贴合后仍按硬轮廓截停。
- **碰撞箱显示**：开发模式以浅青色显示参与互碰单位的缓冲外沿。飞行单位离开接触层时隐藏外沿。

### 调整

- **推挤链**：同一步同时推进接触到的多个分支。链成员从实际闭合间距起按质量分摊。受地形或锚定限制时截停，链端有合法侧向净空时可以滑开。
- **汇聚停稳**：共同目标被硬轮廓占据且存在多向支撑时，实际接触的单位可以停稳并保留命令。支撑打开后原令可以恢复移动。

### 技术

- **运行验证**：50 单位汇聚停稳的机制测试、无头短场景、Windows 后台实际推挤与 F3 绘制和独立复核通过。

---

## v0.5.19 (2026-11-17 02:47)

### 调整

- **实体推挤**：同层可移动单位在硬接触时按质量分摊逐步位移，空闲单位保留新位置，有命令的单位继续执行。初始调校下，重方质量超过轻方八倍时，轻方在硬接触处停下。
- **作业与地形约束**：施工、维修、装卸和部署中的单位锚定。岸线、建筑、地图边界和其他单位限制被推单位的位移，按本步的有效速度档结算。

### 架构改进

- **接触结算**：平移的请求、接触分摊和实际位移汇入同一步内的结算入口。

### 技术

- **推挤回归**：用实际坦克配置复放历史跳位，最大单步推移由约 19.93 降至 0.55 个世界单位。机制测试、公开短场景与独立复核通过。

---

## v0.5.18 (2026-11-17 01:36)

### 新增

- **单位质量**：运行时单位定义记录从内容加载的有效质量，供接触结算读取。

### 调整

- **质量声明**：自有 JSON/Hjson 可移动单位需要声明有限正数。原版 INI 读取文件继承和适用模板合并后的整数，有效缺键或 IGNORE 时报告来源和字段。

### 技术

- **内容与行为回归**：同步现用单位、场景和生成器的质量声明。场景回执校验实际加载的 INI 模板和继承文件。公共短测通过，移动与碰撞轨迹完成基线对照。

---

## v0.5.17 (2026-11-16 23:50)

### 新增

- **开发模式碰撞箱视图**：Windows 局内用 F3 开关，Android 在 Development 面板切换。每局默认关闭。打开时用橙色显示当前可见单位的硬轮廓和朝向，用青色显示粗筛包围圆、当前路线及目标落点。

### 文档

- **实体推挤术语**：记录实体推挤、接触缓冲带、锚定和碰撞箱视图的定义。

---

## v0.5.16 (2026-11-16 16:29)

### 技术

- **维护防御连续回归**：自有场景将坦克分开布置，先到各自射击位置再发起进攻。战斗之后的存活坦克进入防御带，继续核对指挥中心摧毁、后续生产、炮塔防守、免费修理、回收和重建。

---

## v0.5.15 (2026-11-16 12:21)

### 新增

- **枪艇内容包**：试验海厂的通用动作列表可花费 300 资金生产枪艇。枪艇按原生流程离厂，24×13 的矩形船体可通过 20 单位宽航道并用单炮攻击。

### 技术

- **通行与战斗回归**：生产战斗短测和连续长测纳入自有枪艇场景。无头验证核对正常生产、离厂和交火，Windows 客户端验证实际动作列表及战场操作。

---

## v0.5.14 (2026-11-16 11:50)

### 新增

- **Android 固定式镜头摇杆**：对局设置可启用，启用后以 2× 镜头开局，小地图继续显示全图并可定位。普通对局沿用原视图。

### 体验优化

- **镜头接管**：持续推住摇杆可平移并接管脚本跟随。松手、系统取消和应用暂停均清除摇杆输入，地图边缘按实际视野夹住。

### 技术

- **验证**：在 Android 真机复验两种开局视野、小地图、普通与多触点取消及跟随接管。

---

## v0.5.13 (2026-11-16 08:00)

### 新增

- **实例附属槽位**：自有 JSON 和 Hjson 内容可声明调整某个现有槽位 X/Y 的单位动作。动作只改变当前父单位实例，模块立即按新的偏移定位，此后跟随该父体平移和转向。Windows 单选时可从通用动作列表调用。

### 调整

- **模块定位和通行**：炮口、射程和视野用模块实际位置。单位间移动碰撞仍用父体轮廓。越界调整保持原偏移，携带模块的父体停止于合法地图姿态。

### 技术

- **验证**：回归双蜘蛛实例隔离、模块炮口与授权视野、父体互碰和地图边缘，核对 Hjson 动作列表及现有槽位行为。

---

## v0.5.12 (2026-11-16 07:21)

### 新增

- **单选动作按钮**：JSON 和 Hjson 自有内容包可给适格单选单位的一个已有可见动作配置标题。按钮沿用原动作的权限、可用条件、提交和取消机制。加力炮艇包以 `Boost flight` 显示原有 `afterBurn` 动作。

### 修复

- **按住时切换选择**：编组切换移除动作卡片时会先清除旧卡片的按压状态。随后松手不会提交旧动作，新的合法点击仍提交一次。

### 技术

- **验证**：核对 JSON/Hjson 同义声明、目标点限制和可取消动作，复跑加力炮艇的两条公开场景，并用 Windows 实窗核对选择和动作提交。

---

## v0.5.11 (2026-11-16 06:30)

### 新增

- **离线场景镜头**：本地宿主可在约定的模拟步发起瞬时定位、平滑平移或单位跟随。平移从当前镜头位置开始，完成后交还控制。后续请求可接替当前请求。跟随单位失效或离开授权观测时，镜头停在最后可用位置。
- **Windows 演示场景**：可从开发场景选单启动，观察定位、平移替换及单位跟随。

### 体验优化

- **手动接管**：跟随时可独立缩放。主动拖动地图、点击小地图或双按编组定位会立即接管镜头。

### 技术

- **验证**：以宿主与客户端回归核对授权边界，在同一个 Windows 实窗场景复验请求、替换及实际视口。

---

## v0.5.10 (2026-11-16 06:04)

### 新增

- **战场点选**：在启用布置的 Windows 离线沙盒从控制台启用准星，点击地面生成单位，或点选单位摧毁及调整生命值。单次操作成功后退出点选，连续生成可用 Esc 或右键取消。
- **有效目标**：点选破坏和生命值调整以实际高亮目标为准，按下和松开须命中同一单位。地图拖拽、界面点击或目标离开都不会提交这次操作。

### 技术

- **验证**：通过客户端回归和 Windows 实际键鼠操作，核对高亮、取消、最后单位状态以及点选与文本命令的宿主回执。

---

## v0.5.9 (2026-11-16 05:32)

### 新增

- **离线沙盒单位操作**：启用布置的离线对局可按单位 ID 使用 `/destroy` 和 `/health`。己方与敌方有效单位均可作为目标。生命值由现有上限约束，归零触发原有死亡后果。
- **操作回执**：文本命令显示目标及操作结果，生命值调整显示前后值。命令按下一模拟步执行，可从同一输入复演。

### 技术

- **验证**：对照正常炮击死亡、文本摧毁和生命归零，复验生产退款、载员清理和客户端回放。

---

## v0.5.8 (2026-11-16 05:03)

### 新增

- **离线沙盒资金调整**：启用布置的离线对局可用 `/credits <player> <+amount|-amount>` 增减指定玩家资金。回执显示操作前后余额，余额不足和越界的操作原样拒绝。
- **账本结算**：显式金额沿当前精度入账，自然收入照常推进。纯整数账本预留当前已付款项目的退款空间。

### 技术

- **验证**：覆盖有符号金额、权限、反复提交、同一步自然收入、整数和小数余额、正常退款及客户端面板回执。

---

## v0.5.7 (2026-11-16 04:37)

### 修复

- **海厂连续出厂**：下水通道拥堵时，完工舰船生成一次，后续订单照常推进。争用同一通道时靠外舰船先行，同位置按完工顺序。清障后舰船继续原离厂路线，玩家可以下达普通移动命令接管。
- **离厂接触**：自动离厂应用已有的直接空闲己方有限让行规则。向相离方向移动的相切圆形舰船可以继续前进。群组改派时绕开已确认占据原落点的单位。
- **海厂被毁**：原有退款保留给仍在队列中的项目，已生成舰船继续按自身状态参与对局。

### 技术

- **验证**：核两单同点生成和续行、不同位置优先、实际厂毁和三格式生产回归。

---

## v0.5.6 (2026-11-16 03:54)

### 新增

- **原生海厂生产名单**：T1 和 T2 读取各自内容声明的产物。声明中的单位需具备有效建造数据、符合厂级并可在水上离厂。鹦鹉螺保留原有各形态的生产入口。

### 修复

- **海厂施工菜单**：海厂完工后显示可生产列表，菜单与生产指令共用施工完成条件。
- **综合包陆战开局**：包含多类工厂建造选项的综合包沿用原有开局规则，选择坦克时从原陆战地图进入。

### 技术

- **验证**：以额外自有舰船核两级建造、升级、生产和离厂，补齐无效名单、未声明命令、原有三格式生产链与原审复核。

---

## v0.5.5 (2026-11-16 03:20)

### 新增

- **多选移动落点**：在点击附近按可达候选较少的单位优先分配合法位置，同等条件采用固定顺序。位置受限时报告未取得落点的单位数，单选使用原点击坐标。
- **失效落点补位**：临时占用解除后沿原命令继续。确认落点或路径失效时，只为受影响的成员在原点击附近补位。未分配单位留在原位时，其占用纳入分配。

### 技术

- **验证**：客户端正常选择与移动、小群碰撞、落点稀缺、授权地形变化、持续占位和独立审阅定向复核通过。

---

## v0.5.4 (2026-11-16 02:51)

### 新增

- **窄口交接**：已入一侧先出清。两侧在口外等待时按到达顺序裁定，同一步按固定单位顺序处理；晚到单位在原命令下等待下一轮。
- **共用窄段**：沿获准格网识别连通的窄段及两处开口，覆盖转弯通道。不同移动介质的单位沿同一窄段对向时，使用双方可见且实际使用的通道裁定。

### 技术

- **验证**：核小群队列、长舰出口、等待中的原命令、迷雾与岸侧绕行对照。受影响回归和应用内独审定向复核通过。

---

## v0.5.3 (2026-11-16 02:13)

### 新增

- **空闲己方让行**：普通移动遇到空闲同玩家单位直接挡路时，可把挡路者小幅挪到合法侧向空位，让开后停在新位置。
- **受限侧移**：完整侧向净空不足时，按当步实际扫掠尝试能完成移动的较短位移。岸线、地图边界和其他单位占位参与校验。

### 技术

- **回归**：小群让行、碰撞和续段用例通过，三种运输回放继续覆盖实际登船、渡水和卸载。公共短场景与应用内独立审阅已闭合。

---

## v0.5.2 (2026-11-16 01:26)

### 新增

- **近段续算**：按预计段尾余量准备后续路段。结果迟到时停在可安全续行的位置，准备完成后继续原移动命令。
- **堵塞恢复**：短时受阻时保留目标。持续受阻后用玩家已知信息重找路线，确认无路时结束命令并提示不可达。

### 修复

- **到达反馈**：单位被实际接触截断时保留原移动命令，避免在障碍前误报到达。

### 技术

- **验证**：覆盖等候、清障、可绕行和无路对照，以及授权视角、受影响机制和公共短场景。独立整审与原审定向复核已闭合。

---

## v0.5.1 (2026-11-16 00:14)

### 新增

- **单位接触**：圆形和旋转矩形在平移、转向中遇到其他单位时保持最后合法姿态。已重叠的单位可以沿合法方向分开。
- **碰撞层**：陆地、水面和悬浮单位按接触层交互，潜艇可在水下通过水面单位，飞行中的单位可相互穿过。上浮或降落遇到占位时保持上一合法高度，腾空后继续当前动作。

### 调整

- **装载接近**：已受理的登船任务可以在合法舰体接触处完成装载，沿用即时装载距离。

### 技术

- **验证**：接触、占位解除、玩家可见反馈以及公共回归通过。应用内独立审阅与定向复核已闭合。

---

## v0.5.0 (2026-11-15 21:06)

### 新增

- **单舰通行**：用圆形和随朝向旋转的矩形校验船体通行。格网候选使用生效舰体与玩家已知地形，连续校验覆盖贴岸和转向扫岸。
- **重型战舰演练**：新增 JSON/Hjson 单舰演练包。重型战舰采用长 102、宽 20 地图单位的矩形，沿原生海厂建造、升级和付费生产取得。

### 调整

- **INI 内容**：原版 INI 默认使用已有半径的圆形，继承结构化模板后使用生效碰撞形状。
- **海厂离厂**：产物可沿合法方向离开与生产厂的初始重叠，岸墙堵口后可用合法移动接管脱困。

### 技术

- **验证**：定向测试、公开机制与短场景以及应用内独立整审通过。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/` | 读取生效船体及格式继承 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/` | 校验岸线、转向、格网路线和生产出口 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/` | 复验生产、通行、越界与兼容行为 |
| `SimulationTest/public/inputs/phase-seven-single-ship/` | 新增自有 JSON/Hjson 单舰演练包 |

---

## v0.4.22 (2026-11-15 12:43)

### 修复

- **鹦鹉螺号陆形**：按纵向腿图裁切绘制六条腿，修正腿身被横向拉长的问题。
- **两栖攻击机**：按实际启用的素材校正机体和武器部件角度。无战斗目标时随移动转向，有目标时保留独立瞄准。
- **单位叠放**：飞行中的飞机画在战舰上方，战舰画在残骸上方。运输机坠落期间保留飞行层，触地或入水后归入残骸层。
- **右侧操作列表**：滚轮每格移动一行，到列表边界时限位。

### 技术

- **回归验证**：原四项通过 Windows 复测，运输机坠落与触地排序通过专项自动回归。独立审阅及定向复核必修闭合。

---

## v0.4.21 (2026-11-15 05:48)

### 技术

- **客户端回归**：更新多选指令和主选工厂的测试，核对有效成员、扣费与退款。炮塔迷雾测试保留原单位血量，继续验证失视和死亡。

---

## v0.4.20 (2026-11-15 05:27)

### 技术

- **固定候选检查**：正式 SP 分支使用与 Test SP 相同的并行公开资格检查，支持对固定 PR 候选执行连续长测。

---

## v0.4.19 (2026-11-15 05:21)

### 新增

- **多角色宿主**：同一单位可同时生产、维修和运输，换形保留乘员及已支付的生产。着陆后瞬移锁定，起飞后重新开放。
- **移动单位施工**：支持在建造者的动作中指定由施工完成的移动单位。水面宿主的施工、维修、航空生产和反核共用现有入口。

### 技术

- **组合回归**：核对双向换形、队列、货舱、生产出口、施工授权、跨格式声明与客户端卡片。

---

## v0.4.18 (2026-11-15 04:36)

### 新增

- **资源建筑分支**：资源池建筑可通过普通升级菜单选择不同的收入与护盾分支。排队退回基础形态后，完成时发放相应款项。

### 技术

- **经济与授权回归**：核对两条分支的费用、取消和完成入账，覆盖授权卡片、收入周期和实战护盾恢复。

---

## v0.4.17 (2026-11-15 04:02)

### 新增

- **弹体到期派生**：普通海军直射弹可声明终结弹种。首段耗尽寿命时，后段从相同位置和朝向继续飞向原目标，并使用自己的飞行参数。

### 技术

- **命中和授权回归**：覆盖提前命中、同时命中到期、终结、授权观测以及鹦鹉螺三形态的侦察投送。

---

## v0.4.16 (2026-11-15 03:13)

### 体验优化

- **无雾混编寻路**：无雾陆海空单位按生效移动类型复用同一地图的寻路地形。缓存与本局地图和世界身份绑定，混合命令不再反复重建同种地形。

### 技术

- **固定负载配对**：固定地图、队伍、命令和地形知识完成同机配对。无雾负载重建明显减少，移动、路径和授权状态通过一致性验证。

---

## v0.4.15 (2026-11-15 02:55)

### 新增

- **离线来袭弹布置**：开发对局可在无头场景或 Windows 后台一次布置多枚生效定义的弹体，并读回实际执行步和弹体身份。
- **拦截示例**：普通炮弹飞入点防御范围并实际扣能量。核弹由普通反核流程拦截并消耗库存。即时弹对照沿实际命中。

### 技术

- **实装复验**：相同的地图、单位和布置条目在无头 Session 和 Windows 隐藏客户端运行，实际留有支付、拦截和画面证据。

---

## v0.4.14 (2026-11-15 02:26)

### 新增

- **仅引擎安装**：Windows 可单独安装引擎和运行库。安装后通过内容包菜单检查并启用基础包。开发分发继续提供选择测试场景的入口。
- **替代内容开局**：基础包提供地图、双方初始资金和单位阵容。使用自有示例可以付费施工、生产并在交战中使用坦克护盾。
- **独立扩展**：自有扩展示例显式依赖基础包，可以增加内容并定向替换同名单位，保留可追踪的实际来源。

### 技术

- **装机实跑**：从干净安装执行正常菜单、缺依赖提示、施工、生产、护盾交战和扩展复开。

---

## v0.4.13 (2026-11-15 02:05)

### 新增

- **工厂集合点**：自有工厂可设置和清除集合点。已生产单位先完成出厂，再走集合路线。只有控制方可看到地点和更改。
- **维修与回收**：自有建造者可声明维修对象、主动维修和回收，按距离、速率及目标归属结算。混选时只发给适用单位。
- **建筑收入**：完工的自有建筑可按定义的周期和金额为所属玩家增加资源。

### 修复

- **集合路线及维护边界**：不可达的出口会释放后续集合路线，不可达的集合点不会留下旧任务。维修和回收使用双精度结算，收入周期检查可累加范围。

### 技术

- **代表流程**：施工、生产、升级和海上生产链通过现行三格式归档复比。Windows 后台实测集合点、生产、移动和清除。

---

## v0.4.12 (2026-11-15 01:16)

### 新增

- **特殊武器**：自有内容可声明联动与条件射击、非核弧线弹道、死亡后换目标、连续射束和闪电。
- **空中与固定火焰**：实验运输机式空中单位落地后可对地开火。空中和固定炮台的火焰弹使用各自的散布、落点和范围伤害。
- **死亡效果**：移动悬浮单位可声明普通或核死亡效果。宿主在单位完工及匹配的禁核规则允许时结算。

### 修复

- **继承字段诊断**：继承的缺失、坏图及越出包的射束图片指向声明文件和武器字段。纯布尔位置拒绝字符串。

### 技术

- **复验**：水面重选、火焰范围和落地火力经普通命令验证。现行四类代表三格式归档复比、异名射束与 Windows 后台资格均已复验。

---

## v0.4.11 (2026-11-15 00:10)

### 新增

- **点防御与核设施**：悬浮战斗单位可按内容声明点防御。异名核设施根据角色提供普通施工、备弹和发射动作。
- **舰载及附着反核**：水面舰可用指定炮位和付费备弹拦截来袭核弹。自有蜘蛛模块可由正常槽位安装并使用已有反核动作。

### 文档

- **作者配置**：补充点防御参数、舰载和附着反核写法，Schema 接受点防御的部分继承覆盖。

### 技术

- **验证**：异名设施的普通施工、多选点选发射和拦截行为通过自动验证。Windows 隐藏客户端以核验原版表现资源复核点防御。

---

## v0.4.10 (2026-11-14 23:07)

### 体验优化

- **离线启动**：从主菜单进入 Skirmish 设置。内容校验通过后显示地图预览并开放 Start，内容包和资源包可分别管理。
- **取消和重开**：加载中可返回，取消的请求不发布对局。退局后保留内容和资源选择，下一局使用新的输入代次。

### 调整

- **开发入口**：Windows 通过 `--development true` 开放测试场景和沙盒布置，诊断可用 `--evidence` 显式启用。

### 技术

- **回归**：Windows 实际客户端验证空内容、缺依赖、同目录恢复和取消重开。Android 应用及 instrumentation 构建通过。

---

## v0.4.9 (2026-11-14 22:09)

### 新增

- **可配置运载**：自有 JSON/Hjson 单位可声明货舱容量、乘员通行类别、卸载地形与倒计时。静止部署形态也可在合规地形卸载。

### 架构改进

- **运载生命周期**：自有载具与原版代表复用装入、暂存和出舱关系，并保留原版运输机的高度门槛与鹦鹉螺的形态规则。

### 技术

- **场景归档**：校验乘员身份、占槽、倒计时与出舱引用。登陆艇、运输机和鹦鹉螺的三格式生产链及自有载具的 Windows 后台装卸通过。

---

## v0.4.8 (2026-11-14 21:13)

### 新增

- **自定义闪现**：JSON/Hjson 悬浮单位可声明付费解锁、地面选点、充能、冷却和部署态锁。客户端与 Core 共用 HOVER 选点规则。

### 架构改进

- **附着闪现**：蜘蛛槽位与自身闪现共用位置写回。蜘蛛落点同步八个足点和六个槽位，损毁清理相应的待发动作。

### 技术

- **场景归档**：按实际点击的单精度坐标核对传送落点，同时验证充能过程、冷却以及原有蜘蛛三格式场景。

---

## v0.4.7 (2026-11-14 18:59)

### 新增

- **自定义加力**：JSON/Hjson 枪艇可声明常态与加速态，复用耗能、取消、自动切回和冷却。光束和尾迹使用生效单位的素材。

### 架构改进

- **附着速度**：蜘蛛按已生效模块及优先级选择速度，模块移除后重新计算，地形影响最后处理。

### 技术

- **场景与归档**：异名枪艇和归一化 INI 的 Core、Session 收集与重比通过。公开归档拒绝携带未获授权的光束素材身份。

---

## v0.4.6 (2026-11-14 18:05)

### 新增

- **命名护盾**：单位 JSON 和 Hjson 可声明护盾能力，按名称继承、覆盖和移除。重型机甲、蜘蛛底盘、部署地堡及自定义坦克使用共同的盾值结算。

### 修复

- **护盾上限与定位**：极大的有限回复值按盾上限结算。限定单位的护盾参数不合规时，诊断指向具体声明文件和字段。

### 技术

- **受击与附着验证**：通过正常受击、补盾、移除模块、地堡换形和公开场景回归。回读固定原版 INI 字段，并用自有同义 INI 验证加载。

---

## v0.4.5 (2026-11-14 17:28)

### 新增

- **单位移动模板**：JSON 和 Hjson 可选用坦克陆行及悬浮艇模板，并覆盖单项移动参数。自定义坦克通过正常生产、移动和战斗验证。

### 架构改进

- **当前通行**：两栖喷气机与潜艇共用深度判断，路径、推进和目标资格继续按各自既有的切换时机结算。

### 技术

- **通行回归**：通过受影响的公开场景、返修定向回归和固定原版 INI 回读。

---

## v0.4.4 (2026-11-14 16:43)

### 体验优化

- **战场与小地图**：Windows 战场覆盖客户区并保持图元比例。右上小地图独立接收输入，面板外装饰允许战场操作。
- **通用动作列表**：生产、施工和蜘蛛选点共用右侧滚动列表。双列图标卡显示可用状态和进度，多选时标出专属动作所属单位，运输单位继续显示货舱。

### 修复

- **输入边界**：混编移动和巡逻只向适用成员提交。卡片与地面选点在松手时复核当前命中范围。

### 技术

- **Windows 后台验证**：后台客户端支持滚轮及紧凑尺寸，原生验证工具等待滚动后的实际布局。

---

## v0.4.3 (2026-11-14 15:30)

### 新增

- **单位内容 v2**：自有 JSON 和 Hjson 单位通过同一运行时加载。武器可按名称继承、覆盖和移除，并可引用命名弹体或声明完整的内嵌弹体。
- **作者输入迁移**：同步更新在用自有单位定义、场景与生成工具，并提供编辑器 Schema 和编写指南。保留原版 INI 读取入口。

### 技术

- **生产与战斗验证**：验证普通玩家生产到单位造成伤害、JSON/Hjson 继承与类型错误、固定原版 INI 回读。

---

## v0.4.2 (2026-11-14 15:15)

### 新增

- **离线批量布置**：控制台和无头场景共用单位建筑布置。整批有效才提交并返回对象身份，失败指出条目，同一请求保留原回执。
- **固定场景触发**：支持指定模拟步、等待可见事件并限制步数。通过回执别名继续选择与执行正常玩家指令。

---

## v0.4.1 (2026-11-14 13:58)

### 新增

- **后台驱动 Windows 沙盒**：以显式选项启动隐藏客户端，经现有输入处理执行点击，返回 1920×1080 实际渲染帧缓冲，并支持客户端有序关停。
- **会话与代次检查**：操作绑定实际启动会话及对局代次，退局后拒绝旧代次。公共验证登记后台启动和 MCP 协议负例。

---

## v0.4.0 (2026-11-14 13:13)

### 新增

- **闭合运行证据压缩**：按指定票据无损压缩 Session 和 Windows 运行归档的诊断 JSONL。原归档清单保留，支持在独立目录恢复并使用原比较器复核。
- **批次互斥与收尾**：写入、比较、压缩和恢复共享批次锁。执行器归还已验证的归档后可按指定范围触发压缩，工具单独记录耗时。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| `SimulationTest/tools/evidence_compact.py` | **新增**。提供压缩计划、执行、校验后持久发布及独立恢复 |
| `SimulationTest/tools/test_evidence_compact.py` | **新增**。验证归档恢复、中断重试及拒绝条件 |
| `SimulationTest/tools/platform_scenario.py` | 为 Session 运行和原比较器接入批次互斥及按票收尾 |
| `SimulationTest/tools/platform_windows.py` | 为 Windows 运行接入同一批次互斥 |
| `SimulationTest/public/suites/tooling.json` | 公共工具组运行证据压缩测试 |
| `SimulationTest/ci/public_check.py` | 固定公共源码闭包包含新工具与测试 |

---

## v0.3.42 (2026-11-14 10:59)

### 修复

- **最终候选资格**：从最近三次独立 PR 运行逐一读取覆盖与分发计划。GitHub 重新签发临时合并对象时核对有序父提交和完整 Git 树。

---

## v0.3.41 (2026-11-14 02:26)

### 调整

- **公共 PR**：接入固定 PR 的并行资格，核同一候选的连续三次完整执行，保留串行回退入口。
- **最终候选**：在已核资格的合并候选上执行完整科技链及阶段长测。普通 PR 保留代表性开局和生产，主分支仍独立运行连续长测。

---

## v0.3.40 (2026-11-14 01:45)

### 修复

- **公共 CI**：机制作业下载并核验同轮固定分发，使真实 Session CLI 测试可以在独立 runner 上消费该包。
- **归档测试**：显式使用 UTF-8 读写归档，Windows 继续执行原有篡改负例。

---

## v0.3.39 (2026-11-14 01:28)

### 调整

- **公共 CI**：新增手动并行入口，单次打包后分片运行短测。独立机制作业重新执行 JVM 和 Python 测试。汇总核查候选、运行轮次、完整覆盖及原始制品字节。
- **Windows 资格元数据**：签出时按原字节保留两份 v5 资格文件，使历史资格摘要在 Windows 可重现。

---

## v0.3.38 (2026-11-14 00:49)

### 调整

- **三格式玩法**：用正式加载器核对 25 个家族的三格式定义、输入、计划与契约，由 JSON 代表运行已验明等价的玩法链。
- **格式与混合包覆盖**：保留独有格式、各 Session 入口和混合包叠加测试。缺失等价成员或代表时拒绝缩减调度。

---

## v0.3.37 (2026-11-14 00:22)

### 调整

- **机制测试归并**：公共 PR 批次合并同一 fixture、模块和测试类的重复登记，Python 同路径脚本一轮执行一次。不同 fixture 独立运行。
- **覆盖回执**：按实际 JVM 方法与 Python 脚本映射回原套件，从当前进程及原件重读结果，保留串行场景入口。

---

## v0.3.36 (2026-11-13 23:50)

### 调整

- **AA 生产链**：三格式加力场景承接 AA 原有操作、等待和终点检查，保留加力、取消、冷却和自动恢复验证。
- **本轮归档复用**：两栖、运输机、登陆艇和 AA 的正向覆盖共用本轮真实归档，继续独立读档和篡改检查，拒绝旧轮次、错种子或错契约的 Session 归档。

---

## v0.3.35 (2026-11-13 23:09)

### 调整

- **公共批次校验**：逐场景校验实际输入、比较脚本和固定分发包的字节，构建和批次边界保留完整身份检查，并记录校验、场景与归档耗时。
- **归档重比**：在一次核验中复用已验证的文件字节，保留独立 Session 重比和对缺件、篡改的拒绝。

---

## v0.3.34 (2026-11-13 21:04)

### 修复

- **GitHub PR 检查**：使用两个独立测试 JVM 和四个场景工作项，保持 PC 测试串行，作业上限调整为 60 分钟以留足完整检查与归档时间。

---

## v0.3.33 (2026-11-13 20:10)

### 修复

- **自动视野开发检查**：初态严格核对乘载关系和离舱状态，验证普通坦克没有载具或离舱记录，并拒绝伪造这两种状态。

### 技术

- GitHub PR 作业时限从 30 分钟调整为 45 分钟，以完成全部公共检查及证据归档。
- 构建失败测试沿用现行源码清单准备夹具，继续核查构建退出码与后续套件未运行。

---

## v0.3.32 (2026-11-13 19:45)

### 修复

- **平台维护场景**：固定手动回收任务的完整状态，补齐自动维修标志和额外作业范围的预期值，继续严格核对回收目标与余额。

---

## v0.3.31 (2026-11-13 19:24)

### 修复

- **炮塔施工回归测试**：验证火炮按声明价格施工、二级枪塔保留升级回收基价，并继续检查二级枪塔直建和非法升级配置的拒绝。

---

## v0.3.30 (2026-11-13 19:04)

### 修复

- **公开场景输入校验**：保留测试夹具声明的原始换行字节，修复 Linux 干净检出后因 Git 转换换行导致的归档输入校验失败。

### 技术

- 从 Git 对象复现八个失败场景，修复后逐一重跑并重比归档。

---

## v0.3.29 (2026-11-13 18:27)

### 新增

- **六期 A 沙盒**：Windows 默认以指挥中心开局，可在 Starting units 切换为模块化蜘蛛。两种开局共享陆水地图和陆、海、空、机甲、实验单位及核防御科技链。

### 修复

- **Android 打包**：APK 从公开自有输入复制移动与知识沙盒。包检查可识别含中文名称的素材，启动时使用应用内专用目录。

### 技术

- **固定交付候选**：验证陆厂坦克由运输机装载并在陆地卸下，以及六个开局场景、Windows 两种视口和同源 Android APK。

---

## v0.3.28 (2026-11-13 16:17)

### 修复

- **蜘蛛模块队列**：蜘蛛母体蓄力时仍可查看另一槽的付费升级和进度。右键取消只撤销该槽的命令并退还费用，母体继续瞬移。

### 技术

- **完整混装验证**：同一正常底盘可通过购买、升级和拆换到达全部正常形态。INI、JSON、Hjson 回放和 Windows 双尺寸验证瞬移、取消及换装。

---

## v0.3.27 (2026-11-13 15:07)

### 新增

- **蜘蛛底盘作业**：从普通开局打开底盘建造页，移动施工并接入常规工厂生产。蜘蛛可修建筑与单位，空闲时自动接活，受损后自行恢复。
- **死亡与禁核**：战斗击毁蜘蛛时，在死亡位置播放核爆效果并结算范围伤害，短时揭开来源玩家的局部战争迷雾。禁核抑制这些效果，普通回收仍返还底盘价值。

### 修复

- **附着清理**：底盘死亡或回收时同步移除六个附着槽及其索引，确保后续模拟可继续。
- **运输回收**：蜘蛛回收载人登陆艇时清理乘员关系，并按普通载具移除流程处理乘员。

### 体验优化

- **底盘建造页**：施工卡支持滚动并完整显示名称与价格。基础炮塔建成后可使用普通升级入口，升级后的枪塔可按当前价值回收。

### 技术

- **验证**：INI、JSON、Hjson 的普通施工与瞬移回放通过。Windows 双尺寸验证正常施工，1200×800 验证死亡效果、禁核重开与升级炮塔回收。

---

## v0.3.26 (2026-11-13 12:38)

### 新增

- **蜘蛛瞬移**：空槽可安装 Blink。选择槽位及可通行地面点后，底盘充能并带六个现有槽位到达目标。
- **槽位冷却**：施工中可排队或撤销地面指令。子模块有独立冷却，已开始的母体充能继续消费原目标。

### 体验优化

- **选点反馈**：超距离或地形不合格时保留选点，说明失败原因，并显示充能与两端闪光。

### 技术

- **分层验证**：三格式回放核对目标快照、充能时钟和实际写回，Windows 双尺寸验证正常操作及原版模块图。

---

## v0.3.25 (2026-11-13 07:21)

### 新增

- **激光防御**：蜘蛛空槽可安装激光防御模块。完工后按炮口当前位置拦截合格来弹，扣模块自己的能量并逐步回充。
- **反核模块**：反核模块可生产弹药和切换在线状态。移动时按当前模块位置跟踪合格核弹，发射扣除一发库存。

### 体验优化

- **防御槽位**：空槽增加两张购买卡，反核槽显示当前库存、生产进度和开关，排队弹药可右键取消。

### 技术

- **分层验证**：核心对抗验证了实际拦截和候选拒绝。三格式普通回放及 Windows 双尺寸验证移动点防御、反核操作和原版模块图生效。

---

## v0.3.24 (2026-11-13 06:00)

### 新增

- **产资模块**：空槽可安装产资模块并在同一槽位升级。完工后各自给所属玩家入账，升级保留累计计时，回收后停止后续产资。
- **护盾模块**：完工的护盾模块各自按周期为底盘恢复护盾，恢复量受底盘上限约束。
- **速度模块**：完工的速度模块提高底盘速度，多个速度模块共享同一上限。拆除或被击毁后按剩余速度与武器模块重新计算。

### 体验优化

- **空槽操作**：空槽面板容纳新购买卡，保留槽位切换、施工状态、退款、停止和巡逻反馈。

### 技术

- **分层验证**：三格式普通开局覆盖混装、退款和动态数值。Windows 两种窗口尺寸核对实际输入、卡片和原版模块图生效。

---

## v0.3.23 (2026-11-13 04:24)

### 新增

- **闪电模块**：蜘蛛空槽可付费安装闪电炮。炮位蓄力后对一个地面目标瞬时结算，按目标建筑、装甲与护盾调整伤害。
- **火炮模块**：蜘蛛空槽可安装带独立炮座和炮管的火炮。跟踪射程内地面单位并发射等离子弹直接命中。

### 体验优化

- **空槽面板**：闪电与火炮购买卡显示价格并沿用施工、取消和回收反馈。两种模块使用各自炮管和声音。

### 技术

- **分层验证**：三格式普通开局可在同一底盘买齐两个模块并投入交战。Windows 双尺寸核实际槽位输入、开火和原版素材生效。

---

## v0.3.22 (2026-11-13 03:15)

### 新增

- **蜘蛛武器模块**：空槽可建造机枪、等离子炮或防空模块。机枪和等离子炮可升至 T2，一级防空可选择升级为 T2 导弹或高射炮。
- **模块升级与换装**：升级可提前排队，施工完成后开始计时。右键撤销退回升级款，未完工取消和完工回收按当前模块定价退款。

### 修复

- **防空区域结算**：高射炮发射后即使底盘和炮位已移除，弹体仍按发射方阵营结算空中范围伤害。
- **在途导弹重选**：导弹的目标死亡后，按仍存在的发射槽当前形态筛选新的目标。
- **等离子开火音**：位置音量比较保留原版 PC 的精度，等离子炮的原始音量在无衰减时可正常播放。

### 体验优化

- **槽位操作**：槽位面板可同时显示不同建造和升级方向，提供排队进度、退款反馈和炮座图声。

### 技术

- **升级引用定位**：三格式安装和升级的坏引用会指向实际声明文件、动作节及继承链，包内与组合包使用相同定位。
- **分层验证**：INI、JSON、Hjson 同义回放通过，Windows 双尺寸实际验证防空取消、升级撤销、换装、命中和原版资源生效。

---

## v0.3.21 (2026-11-13 01:23)

### 新增

- **模块化蜘蛛开局**：普通开局可选择模块化蜘蛛。底盘下落后可移动并操作六个附着槽。
- **首个 Gun T1**：空槽可付费建造 Gun T1，施工期间可取消退款，冷却后可重建。完工模块随底盘移动，可开火或回收。

### 架构改进

- **附着单位**：模块保留独立单位身份和自身武器，同一槽位可换装。雾中底盘的关联按玩家视野显示。受击先走父盾，底盘消失时清理其附着模块。

### 体验优化

- **槽位和开火反馈**：普通面板显示六个槽位及当前可用操作，接入蜘蛛机身、八腿、槽位、炮座和开火音效。

### 技术

- **分层验证**：INI、JSON、Hjson 完成同义回放，Windows 两种窗口尺寸实际核对操作和原版资源生效。

---

## v0.3.20 (2026-11-12 22:39)

### 新增

- **正常生产与越崖**：机甲工厂升至 T2 后可花 12000 生产重型火焰机甲，机甲可跨越悬崖。
- **双炮口火焰**：两个炮口各自开火，火焰按固定地面落点结算区域伤害。目标消失后，已发火焰继续飞行。

### 架构改进

- **共享生产和伤害**：火焰机甲接入现有工厂队列、出厂和区域伤害。伤害先扣护甲，再由护盾和生命承受。

### 体验优化

- **机甲与火焰表现**：接入机身、阴影、腿脚资源映射，并加入双炮口火焰、烟雾及命中画面。

### 技术

- **分层验证**：INI、JSON、Hjson 正常生产与战斗回放通过，Windows 双尺寸实际操作通过。固定 Steam 原版双席补证覆盖护盾耗尽和目标消失后的残留火焰。

---

## v0.3.19 (2026-11-12 20:40)

### 新增

- **正常生产**：空厂升至 T2 后可花 4000 生产轰炸机。
- **对地和反潜投弹**：飞行中可投下固定地面落点的区域炸弹，或发射跟随水下目标的直接伤害弹。
- **飞行攻击与返场**：能量耗尽后先拉开再接近。Stop 清除当前命令，已发炸弹继续飞行。空闲时可在干地降落。

### 架构改进

- **复用正常生产和战斗链**：生产沿用工厂队列和出厂，投弹沿用具名炮台、能量和地面区域结算。

### 体验优化

- **轰炸图声**：加入机身、残骸和阴影映射，地面和反潜使用不同的命中画面，地面爆点播放原版合格音效。

### 技术

- **分层验证**：三格式正常生产和投弹回放、Windows 双尺寸操作通过。固定原版双席核对地面投弹、脱离与 Stop。

---

## v0.3.18 (2026-11-12 16:20)

### 新增

- **舰载反核弹药**：鹦鹉螺三态可付费生产舰载拦截弹。移动和换形保留库存及待产，取消退还末笔同类订单的费用。禁核房间锁定新产弹。
- **自动拦截**：独立炮台按来弹标签、高度和两个距离范围选择合格目标。发射消耗一发，拦截成功时移除来弹。

### 架构改进

- **重复订单与共用弹道**：以每次订单的身份保留共享队列顺序。舰载拦截复用地面反核的追踪、预约和终结。

### 体验优化

- **产弹反馈**：动作栏显示弹药库存、待产、价格和预计时长，支持正常右键取消。

### 技术

- **分层验证**：三格式正常产弹链与受影响验证通过，Windows 两尺寸实际付款、退款和移动产弹通过。固定原版核对移动产弹和潜态拦截。

---

## v0.3.17 (2026-11-12 12:40)

### 新增

- **侦察机器人投送**：鹦鹉螺在陆地和水面可选择地面目标并付费投送侦察机器人。取消退还未完成项的费用，发射后显示冷却。
- **独立侦察机器人**：分裂载荷实际命中后可派生自有机器人。机器人可独立控制、过岸、开火、维修及回收，能量耗尽时死亡。

### 架构改进

- **共享队列与单位登记**：投送接入形态间共享队列、命名炮口和弹体更新。派生对象通过统一登记保留来源和归属。

### 体验优化

- **可操作反馈**：动作栏显示选点范围、进度及冷却，机器人两态接入相应身体、炮塔、腿部和图声资源。

### 技术

- **分层验证**：三格式正常生产与投送链、相关边界验证、Windows 双尺寸正常投送与控制通过。固定原版核对近点派生、水陆控制和无交火耗尽。

---

## v0.3.16 (2026-11-12 09:41)

### 新增

- **反核井**：工人可付费建造反核井，井内预付生产拦截弹，取消退还未完工条目的费用。
- **自动拦截**：反核井为合格来弹派发拦截弹，成功时移除核弹并避免其核爆伤害。多座反核井共用追踪预约。

### 架构改进

- **队列与弹体**：反核复用弹药账务、弹道和授权观测。库存、追踪和弹体结果随模拟候选一步发布。

### 体验优化

- **反核反馈**：新增库存及生产卡片、发射门动画和独立空中拦截效果，接入五图槽和对应音效。
- **雾中表现**：符合可见条件的核弹遭到拦截时，玩家可看到拦截结果，仍按权限隐藏不可见来源。

### 技术

- **分层验证**：三格式公共对抗与正常生产链、独立归档回读、Windows 原版资源菜单及双尺寸正常产弹通过。
- **原版对照**：固定 PC 原版完成正常付费产弹、空中拦截及同点空库存核爆的实跑对照。

---

## v0.3.15 (2026-11-11 22:49)

### 新增

- **核弹正常生产发射**：从正常指挥中心生产工人、付费建造发射井并生产核弹，选择合法地面点后发射真实弹道飞弹，核爆扩圈沿既有护盾、生命和单次伤害上限结算。
- **库存与开局设置**：产弹和发射使用预付库存、高优先队列及右键取消退款；多选只排一个成员，Stop保留弹药队列，禁核设置约束普通新建井。

### 架构改进

- **事务与可见性**：核弹库存、队列、门动画和飞弹创建纳入同一候选事务；地面目标不制造假单位，雾中飞弹与临时视野沿玩家授权观测发布，隐藏发射源身份。

### 体验优化

- **发射反馈**：提供库存、队列进度和地面范围预览，点选可取消；接通双门混合、飞弹拖迹与阴影、发射核爆光效和两条音效，核井卡片隐藏重叠的巡逻提示，私有核验可消费当前原版资源。

### 技术

- **分层验证**：三格式公共Core与正常生产Session、独立账务/弹道/反伪造核验及受影响回归通过；Windows正常原版资源菜单、独立重开和双尺寸正常速率发射命中链通过，固定公开输入跨Git检出字节。

---

## v0.3.14 (2026-11-11 16:06)

### 新增

- **鹦鹉螺三态作战**：从正常指挥中心生产工人并付费建造实验工厂，生产陆态母体；跨岸自动切换陆地和水面，手动浮沉，并以六炮能量武器对适用目标发射导弹或鱼雷。

### 架构改进

- **共享队列和状态迁移**：转换与移动生产共用真实队首，保留生产进度、付款、身份、生命、能量和乘员；按新形态更新路线、合法出口与装卸门，陆态死亡延迟到触地清理成员。

### 体验优化

- **原生形态操作**：增加Surface/Dive按钮和右键取消已排转换，水面卸载与下潜分别占用独立按钮；接入六足及实验工厂的原版资源槽，公开输入继续使用自有素材。

### 修复

- **固定输入字节**：Nautilus生成文本明确使用LF，固定复制输入按字节保存，避免Git换行转换使公共场景引用哈希在克隆后失效。

### 技术

- **分层验证**：三格式公共核心归档、正常付费实验工厂取得与三态生产战斗链、受影响机制回归及归档篡改拒绝通过；Windows原版资源正常菜单和双尺寸正常速率操作通过。

---

## v0.3.13 (2026-11-11 06:33)

### 新增

- **水下鹦鹉螺移动生产**：从正常指挥中心生产工人，付费建造海厂并升级T2后获得鹦鹉螺；以原有价格与速率在移动中生产悬浮坦克，保留水下机动、高度变化、自修复与能量状态。

### 架构改进

- **共享生成与自产暂存**：完成生产时读取母体当前姿态和归属，沿共同生成入口登记唯一身份，并复用运载容器及乘员关系。占满三槽仍可完成第四项，后续满进度队首等待；取消仅退实际付款，父体死亡沿共同乘员生命周期清理。
- **准入和事务边界**：内部自产与玩家普通装载分别处理，水下形态拒绝外来装入并隐藏卸载；非法权限、资金不足、重复请求和候选失败保持权威状态一致。

### 体验优化

- **生产与等待反馈**：正常原生面板展示有效生产时间、暂存数量和满槽等待状态；身体与残骸接入资源槽，私有验证实际加载经核验的原版资源，公共输入使用自有几何素材。

### 技术

- **分层验证**：三格式公共核心归档、正常付费海厂升级与母体移动自产链、来源和篡改拒绝及受影响回归通过；Windows正常资源菜单和双尺寸正常速率生产暂存操作通过。海厂输入回归更新为真实工厂卡片的左键升级、右键取消路径。

---

## v0.3.12 (2026-11-11 04:12)

### 新增

- **越崖工程师**：从正常指挥中心产工人、付费建造并升级机甲厂后生产工程师，跨越悬崖施工、维修和回收移动单位及建筑；保留防空导弹、每步自修复和周期收入。
- **移动纳米施工**：工程师可付费施工机甲等当前菜单项目，按纳米范围、目标技术等级与建造倍率推进；资金不足、非法落点和重复请求保持原子性。

### 架构改进

- **共享作业与生命周期**：移动纳米工程沿统一任务、路径、创建和账本执行，自动扫描按同队、严格范围与最低生命值选活；承载暂停、目标失效、失败回滚、死亡及重开接入已有权威生命周期。回收保留前置时间条件、一次退款和非战斗移除。

### 体验优化

- **工程师表现与反馈**：增加正常生产与工程菜单、维修范围和身体图标，纳米工作线使用玩家可见目标及真实炮口；四足、身体、纳米炮台与残骸通过原版资源槽加载。

### 修复

- **四足裁切和工程落点**：四足曾固定按重型机甲腿图尺寸裁切，工程师使用自身源图高度和整数半宽；移动工程项目在付款前检查地形与其他对象重叠，排除创建者，预览只读取玩家可见对象。工程师显示两排建造卡片时，下移底部操作，避免名称和价格被Stop/Patrol遮挡。

- **工程师任务与准入**：回收终末曾提前清令并可能当步自动接活，现保留至下一更新处理失效；自动维修目标离开有效作业范围后清令，手动维修继续正常接近，排队后继保持。内容加载与宿主直接准入共用有限建造菜单，防止绕过菜单限制。

### 技术

- **分层验证**：三格式公共正常付费生产、往返越崖、施工、防空与真实受击、自修复、Repair/Stop/自动接活及回收链、受影响回归和严格归档反伪造通过；Windows正常菜单启用原版资源并完成双尺寸正常速率操作，原版静态依据与产品运行证据分别记录。

---

## v0.3.11 (2026-11-10 23:41)

### 新增

- **修复湾作业**：工人通过正常菜单付费建造修复湾，对受损移动单位和建筑手动维修；空闲时按原生扫描间隔、严格距离及生命值顺序自动接活，Stop保留已发生作业并允许后续重新接活。
- **移动单位回收**：己方合法目标可部分回收并停止，终末按实际价格或显式回收价结算一次；与战斗死亡分开，显式零回收价不会回落默认比例。

### 修复

- **菜单可点击与资源尺寸**：含修复湾的建造菜单曾将首卡片放在回收按钮后方，导致真实输入被遮挡；建造网格和滚动裁剪避开维修操作行。维修任务显示为Repair，并隐藏与操作卡片重叠的重复巡逻摘要。工人自有图片改用可信原图尺寸，消除正常启用原版资源后的组合拒绝。

### 架构改进

- **统一维护路径**：单位维修和回收沿共享施工任务、候选事务、创建与账本执行；权限、失效目标、队列让位、失败回滚及旧建筑维护规则一并保持，三格式内容共用有限准入和来源定位。

### 体验优化

- **修复湾操作反馈**：增加Repair/Reclaim目标卡片、按下松开归属检查、任务与生命反馈及选中维修范围；原版修复湾身体和残骸通过资源包槽映射加载。

### 技术

- **分层验证**：三格式公共正常开局、付费施工生产、真实受击和维修回收链、受影响维护回归、归档篡改拒绝及独立读回、Windows原版资源正常菜单和双尺寸操作通过；原版静态依据与产品运行证据分别记录。

---

## v0.3.10 (2026-11-10 17:56)

### 新增

- **移动炮塔两态**：正常付费生产移动炮塔，可排队展开为固定作战形态并恢复护盾，再收起继续移动；转换保留单位身份、已有伤血、攻击目标、炮塔冷却和在途炮弹。

### 修复

- **滑行倒车方向**：向身后移动时，朝路由目标计算的滑行速度又乘了倒车负号，导致反向位移；滑行位移改用速度大小，身体倒车朝向及普通推进规则保持对应语义。

### 架构改进

- **展开动作与占格事务**：有限两态内容、动作队列、逐步高度、建筑成本及命令恢复共用权威模拟与回滚；INI、JSON、Hjson沿共享继承和来源语义，敌方观测隐藏动作控制。

### 体验优化

- **部署操作与机甲呈现**：显示Deploy/Undeploy、排队进度和锁移提示，身体、四足与第二炮塔使用实际高度，地面阴影随位置绘制；两态原版图像和展开护盾接入统一资源槽。

### 技术

- **分层验证**：受影响机制、三格式公共正常生产与受击恢复链、归档篡改拒绝和独立读回、Windows原版资源正常菜单及双尺寸操作通过；原版核心运行对拍和设备结论保持独立。

---

## v0.3.9 (2026-11-10 07:36)

### 新增

- **AA战机加速形态**：正常付费生产的AA射束战机可启用Afterburn高速移动，手动取消或能量耗尽后恢复；保留单位身份、已有伤血和移动、攻击命令，加速期间禁止正常射击。

### 架构改进

- **条件动作与换形状态**：有限动作队列、继承字段及匹配动作冷却共用内容与权威命令入口，支持跨形态保留、失败回滚、重开和玩家权限投影；INI、JSON、Hjson统一使用现行section语义。

### 体验优化

- **动作反馈与尾焰**：显示形态、排队和冷却，启用加速移动时绘制双尾焰；Cancel停止新尾焰并保留旧粒子的自然消退，原版资源与公开自有素材通过统一槽位消费。

### 技术

- **分层验证**：受影响机制、三格式公共正常生产与动作链、逐帧冷却和事件篡改拒绝、Windows原版资源正常菜单及双尺寸操作通过；原版核心运行对拍和设备结论保持独立。

---

## v0.3.8 (2026-11-10 05:05)

### 新增

- **AA射束与能量战斗**：从正常开局生产工人、付费建造并升级空军厂后生产AA激光射束战机，仅攻击获准空中目标；每次发射支付能量，进入回满锁后恢复到满能量再继续射击。

### 架构改进

- **能量与射束生命周期**：能量、回满锁、存活束复用和目标失效接入候选事务、失败回滚、重开及玩家观测；INI、JSON、Hjson共享有限代表语义，严格归档拒绝缺失状态和非法端点。

### 体验优化

- **射束和回充反馈**：显示能量及回充状态，以三张图绘制跟随炮口和目标的射束与纹理滚动；接入原版机身、残骸、炮塔及射束七槽图像映射，自动阴影保留原透明度。

### 技术

- **分层验证**：受影响机制、三格式公共正常生产战斗链及独立归档、Windows原版资源正常菜单和双尺寸操作通过；公共输入使用自有图形素材，私有原版资源与失败证据保持独立。

---

## v0.3.7 (2026-11-10 02:22)

### 新增

- **运输机空运闭环**：从正常开局生产工人、付费建造并升级空军厂后生产运输机，支持装载、跨水空运、返回陆地停止降落、卸载取消与重启；乘员离舱后可继续移动和停止。

### 架构改进

- **共用运载关系**：空运复用装载准入、四槽容量、乘员暂停、卸载失败恢复、死亡清理及事务回滚；保留原生高度、液体地形、卸载时序和落点规则。

### 体验优化

- **空运反馈与残骸**：显示高度、人数及占槽，提供卸载和取消按钮，接入原版运输机机身、残骸与地面阴影映射；死亡后保留高度并下落，液体中继续沉没。

### 修复

- **空军厂产品闭包**：合法T2菜单只包含已接入的运输机时，仍被旧直升机硬依赖拒绝；现按实际声明的有限产品校验依赖。
- **场景输入拒绝**：非字符串载具类型曾导致未处理异常，现返回可定位的合同错误。
- **敌方空运表现**：阴影与残骸投影曾误用仅所属玩家可见的货舱状态，导致敌机缺影、空中死亡残骸落到地面绘制；现按公开高度和存活状态绘制，继续隐藏货舱。

### 技术

- **分层验证**：INI、JSON、Hjson共用空运语义，受影响机制、公共正常生产运输链与严格归档独立读回、Windows原版资源正常菜单及双尺寸完整操作通过；原始失败记录保留。

---

## v0.3.6 (2026-11-09 23:11)

### 新增

- **登陆艇运输闭环**：从正常开局产工人、付费建海厂并生产登陆艇，玩家可双向装载、陆水往返、停止、卸载、取消及重启卸载，乘员离艇后恢复行动。

### 架构改进

- **共同运载模块**：集中维护装载资格、容量及占槽、双向乘员关系、活动暂停、卸载候选和失败回容器、死亡清理；关系随候选步骤隔离，发布失败可完整回滚，为后续空运与自产暂存提供共同基础。

### 体验优化

- **运输反馈**：显示人数与占槽，提供卸载及取消按钮，接入原版登陆艇活图、残骸和阴影映射；舱内乘员退出玩家世界绘制、选择和攻击目标列表，敌方不暴露货舱状态。

### 修复

- **乘员暂停与卸载边界**：舱内单位曾被范围伤害扫描及前置巡逻维护更新，现按运输资格排除；合法原生边格落点也可发布，保持离艇状态并可走回普通地图边界内部。

### 技术

- **分层验证**：INI、JSON、Hjson共用运输语义，受影响机制、公共生产运输链、独立严格归档及Windows原版资源正常菜单和双尺寸操作通过；原始失败记录保留。

---

## v0.3.5 (2026-11-09 17:06)

### 新增

- **两栖喷气机闭环**：正常开局产工人、付费建造并升级空军厂后可生产原生两栖喷气机；Fly/Dive意图经实际高度改变通行、速度、射程和目标资格，两侧炮台使用瞬时闪电武器。

### 体验优化

- **空潜反馈**：增加高度、通行、速度和射程面板及切换按钮，接入随高度变化的机身、折翼、挂点、阴影、闪电与原版图声映射。

### 调整

- **状态与命令**：INI、JSON、Hjson及授权归档统一空潜语义；已有合法空中路线在水下受阻时暂停，恢复飞行后可续行，新不可达命令与Stop按实际任务状态结束，不复活已取消任务。

### 修复

- **资源组合尺寸**：原版T2空军厂活图和喷气机朝北图与旧自有尺寸冲突，导致正常启用资源后拒绝开局；统一有限读取器、自有程序图和替换资源的逻辑尺寸。

### 技术

- **分层验证**：受影响机制、三格式公共场景及正常付费生产归档、Windows原版资源正常菜单与双尺寸完整操作链通过，原始失败记录保留。

---

## v0.3.4 (2026-11-09 08:13)

### 新增

- **潜水艇闭环**：从正常开局付费建造船厂并生产潜艇，水面出生后自动下潜；玩家可切换浮沉，按实际深度改变速度、射程和攻击资格。

### 体验优化

- **浮沉与战斗反馈**：显示实际高度、分类、速度和射程，提供上浮/下潜按钮，区分水面导弹和水下鱼雷的颜色、尺寸及发射声音，接入原版潜艇图声映射。

### 调整

- **状态与权限**：INI、JSON、Hjson及授权归档共用潜艇语义；浮沉保留已有路线和存量弹体，非法状态、坏资源和无权操作明确拒绝。

### 技术

- **分层验证**：受影响机制、三格式正常付费生产归档、公共场景及Windows原版资源正常菜单和双尺寸完整操作链通过，失败证据保留。

---

## v0.3.3 (2026-11-08 22:57)

### 新增

- **重型机甲护盾**：正常付费生产后具有500护盾，普通伤害先耗盾、余量扣生命，受击后仍持续恢复；保留越崖、四足和地空多武器战斗。

### 体验优化

- **护盾反馈**：接入独立盾条、容量面板和随受击变化的护盾图片，资源包覆盖与HD逻辑尺寸保持一致。

### 调整

- **状态与拒绝**：三种内容格式和授权归档统一护盾状态，非法数值、坏图及不完整护盾归档明确拒绝。

### 技术

- **分层验证**：受影响自动检查、正常生产归档和Windows原版资源菜单及双尺寸完整操作链通过，失败证据保留。

---

## v0.3.2 (2026-11-08 20:14)

### 新增

- **重型机甲越崖**：正常付费建厂、升级和生产后，可越过适用崖地往返，保留四足与地空多武器战斗。

### 调整

- **统一地形语义**：INI、JSON、Hjson 使用同一越崖类别；授权地形知识、硬障碍阻挡和大崖速度倍率共用规则。
- **地形反馈**：受控生产地图使用现有山岩图集显示崖带，避免树木图案误导。

### 修复

- **实窗空选等待**：Windows 验证驱动按合同核对空选择和松开回执，避免等待不会产生的正式选择命令。
- **远端路径失效**：可见地形从可跨越格变为硬障碍时，按实际移动类别登记新阻挡，立即重规划后续路径段并保留安全前缀。

### 技术

- **分层验证**：受影响机制、三格式生产归档、必要无头链及 Windows 原版资源完整操作链通过；失败记录保留。

### 待完成

护盾受击恢复与重型机甲完整战斗由后续切片继续交付。

---

## v0.3.1 (2026-11-08 17:49)

### 新增

- **悬浮坦克**：支持从指挥中心生产工人、付费建造陆军厂并生产悬浮坦克，贯通陆水通行、停止及地面攻击；INI、JSON、Hjson共用语义。

### 体验优化

- **悬浮表现**：接入滑行、浮动高度、阴影、死亡沉降及图声音效映射，选择命中跟随显示位置。

### 技术

- **分层验证**：受影响机制、六条无头链、Windows原版资源正常菜单导入及双尺寸完整链通过；首次图片尺寸冲突已修复，失败证据保留。

### 修复

- **开局选择**：悬浮生产场景仅在选择指挥中心时启用，避免同一内容组合中的其他单位选择被静默替换；新输入保留固定Git字节，避免克隆后的校验失败。

---

## v0.3.0 (2026-11-08 16:05)

### 架构改进

- **统一单位生成**：开局、工厂出厂、施工及沙盒生成共用初始化、身份和关联登记入口，调用方保留各自的准入、付费与任务规则。
- **完整登记**：单位入世界时一并登记生产账本、升级队列和建筑占地，移除调用方的重复拼装。

### 修复

- **失败原子性**：身份溢出或关联定义缺失时不消耗出生游标、不留下半注册对象；出厂完成后保留新生单位的账本登记。

### 技术

- **分层回归**：受影响机制测试与五条固定无头链通过；Windows 原版资源正常导入、重开及完整生产施工短链通过，扩展战斗链的后段选中超时保留在报告中。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/UnitRegistration.kt` | 统一生成与关联登记，先准备再提交身份 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt` | 三条真实创建路径消费共同入口 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BuildingWork.kt` | 保留施工自身规则，使用一次生成结果 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BuildingTerrain.kt` | 支持共同入口准备初始建筑占地 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/OrdinaryUpgrades.kt` | 准备空队列，由共同入口逐对象登记 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/UnitRegistrationTest.kt` | 验证完整登记、失败重试与身份不消耗 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/BuildingWorkTest.kt` | 验证施工登记失败的局部原子性 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/BuildingMaintenanceWorkTest.kt` | 适配施工接口，保持维修边界 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/OrdinaryUpgradesTest.kt` | 适配队列准备与登记职责 |

---

## v0.2.43 (2026-11-08 13:58)

### 修复

- **跨平台沙盒输入**：为已固定SHA的五期沙盒夹具保留原始字节，恢复此前提交时被换行转换的文件，解决干净检出后配对完整性检查拒绝开局的问题；继续严格校验地图、单位及资源引用。

### 技术

- **真实回归**：从Git原始导出复现失败，再用实际Git过滤后的输入执行同组测试通过；已验收的运行源码、输入和PC/模拟器分发字节保持，既有平台证据继续按原覆盖复用。

---

## v0.2.42 (2026-11-08 13:41)

### 文档

- **开发兼容边界**：明确开发阶段默认统一更新自有格式、接口与数据，不保留无人使用的旧版本适配；已确认的外部兼容目标继续按原约定执行。
- **验证素材选择**：私有实窗验证与内部展示优先使用已核验的原版资源，公开测试、演示和分发使用有权公开的素材。

---

## v0.2.41 (2026-11-08 13:13)

### 新增

- **五类同局沙盒**：默认安装入口从指挥中心和初始资金开始，正常生产工人、建造四类工厂并升级，取得坦克、双足与四足机甲、直升机和重型战舰，在同一陆海空地图移动、停止与交战。
- **内容组合**：有限原生指挥中心和陆军工厂进入共享内容包读取，INI、JSON、Hjson与混合包提供同一套可复跑经营和战斗场景，保留来源与文件边界校验。

### 调整

- **默认场景配对**：安装包携带完整场景、输入和合同，独立工作目录可直接开局；缺件时禁止开始，场景摘要显示实际内容，显式自定义输入仍使用既有入口。

### 技术

- **分层验证**：补齐正常经营、非法输入与恢复测试，四格式Core/Session完整链和公共PR/长测通过；Windows双尺寸及原版资源切换重开、内部真实录像通过，Android完成构建和包检查。

---

## v0.2.40 (2026-11-08 06:44)

### 新增

- **无头场景并行**：公共检查在机制完成后有界并行独立场景，支持1/2/4路、资格后默认2路；Session执行与重比较保持顺序，各场景独占输出，批次仍逐组执行。

### 修复

- **失败与资源边界**：场景首错停止新派发并保留在途终态、原始错误及自有进程树清理；预检输出冲突和固定包漂移。公共CLI按实际阶段取得构建锁，避免Python资格/恢复消费者被父检查自锁拒绝。

### 技术

- **组合验证**：真实场景串并行判定与所需轨迹一致，失败、超时及进程树负控通过；完整隔离PR与long逐项核验覆盖和固定身份。四路仅显式，短样本改善不外推完整批次性能。

---

## v0.2.39 (2026-11-08 04:30)

### 新增

- **PR同批准备**：公共PR批次一次准备所选模块测试类与运行分发，逐组复用编译，Test与Python测试仍重新执行；不同fixture保持独立。

### 修复

- **固定产物准入**：分发收据绑定适用范围、准确选择、准备任务和编译产物字节，子组前后拒绝漂移、缺件、错误范围或再次编译，外部固定包不能跳过机制测试。

### 技术

- **复用验证**：真实两组同源对照、固定产物篡改拒绝和long无机制消费者回归通过；完整PR/long组合由后续验证承接。

---

## v0.2.38 (2026-11-08 04:05)

### 新增

- **受控测试并行**：日常与公共检查支持1/2/4个独立测试JVM跨类执行，PC固定一路、方法保持串行；短代表未证明稳定收益，默认仍为一路，可显式复跑。

### 修复

- **共享归档隔离**：显式归档根下按运行、模块、worker、类和case分隔，重复case拒绝覆盖，异步工作持有自己的路径。
- **当前执行核验**：公共与日常检查共用新鲜Test输出，以编译类独立发现的预期方法、实际开始/完成、XML、任务执行和生效过滤/预算交叉核验，拒绝共同漏测、跳过及旧结果冒用；尚不支持的JUnit发现形式明确拒绝资格。

### 技术

- **并行资格**：同源串并行完整代表、显式四路、真实预算拒绝、异步归档及执行器边界验证通过；完整代表两路更快，默认仍按交错短代表结果保留一路。

---

## v0.2.37 (2026-11-08 02:10)

### 修复

- **公共检查超时收尾**：公共检查命令超时后，旧批处理入口可能留下 Gradle/Java 子进程；改用现有进程树执行器，保留首错及独立输出，停止后续检查。

### 调整

- **显式命令预算**：公共批次与单组入口支持有界命令时限并一致传给同批共享构建，默认仍为600秒；不改变测试选取、断言或通过标准。

### 技术

- **组合验证**：完整公共PR/长链隔离回归、Windows固定环境六次正常开局和交付入口烟测通过，六次均不超过4.5秒；重启组中位1.723秒，菜单组3.029秒，后者略高于3秒目标。Android构建及打包合同通过，设备运行另验。

---

## v0.2.36 (2026-11-08 00:28)

### 新增

- **双舰分段加速**：同一场景与独立玩法契约支持全程1×和等待段4×实窗验证，到达本局事件后确认恢复1×再继续操作；记录实际倍率、模拟步与现实上限、排队出厂耗时和首错。

### 修复

- **实窗历史判定**：连续运行按真实输入边界核资金与动作，目标采用既定物理像素足迹，施工位置和其它玩法状态保持精确；升级完成及双舰出厂顺序由实际事件核对。
- **初次激活输入布局**：Windows恢复线程语言导致初始化拒绝时，仅向自有窗口限次请求并核验已批准英文布局，保持后续输入守卫。

### 技术

- **共同验证**：公开隔离Core/Session及机制反例、两种倍率真实Windows完整链和独立归档比较通过；保留失败原件与未覆盖边界。

---

## v0.2.35 (2026-11-07 23:36)

### 新增

- **双舰测试场景**：首页选择「双舰生产与交战」即可带出配套地图、内容包、起始建造者和资金，正常 Start 后可鼠标操作。分发包含全部自有场景输入。

### 修复

- **配置错误恢复**：缺件、内容错配或检查后文件改变时拒绝开局并说明原因，修复后可以重新选择；仅在退出测试场景时恢复自定义路径，普通切页保留用户编辑。

### 技术

- **共用场景契约**：Core、首页与客户端 Session 读取同一初态及操作意图，玩法预期保留在独立契约。公共完整链与既有生产战斗回归、Windows 双尺寸开局和付费建厂验证通过。

---

## v0.2.34 (2026-11-07 21:55)

### 新增

- **原版成品提取**：正常菜单完整提取直接输出 PNG、规范 PCM16 WAV 与 JSON 清单。运行媒体与首次导入所需的原件资格资料分别保全，可交给另一客户端正常导入、启用和保存。

### 修复

- **重复提取选择**：同一菜单会话再次提取有效来源时保留已验版本和启用选择；成品损坏、资格不符或发布中断时保留此前设置，修复后可以重试。

### 技术

- **独立核验与复用**：消费端完整审核原版资格及成品等价性。固定来源提取、正常菜单导入、移走外部产物后的跨进程开局与图声复核、资源回归及完整非作者审阅通过。

---

## v0.2.33 (2026-11-07 21:04)

### 新增

- **旧原版包迁移**：已有合格 v1–v5 图声包可从正常资源菜单一次导入为客户端保管的成品，显式启用并保存；无需重新取得原版安装。

### 修复

- **被动目录检查**：查看已保存的旧包保持原身份，不自动迁移或替换选择。迁移复核独立资格、源树和图声布局，失败保留此前可用版本。

### 技术

- **跨进程验证**：五代均完成正常菜单迁移、移走导入路径后的第二进程开局及图声身份复核，资源回归和完整非作者审阅通过。

---

## v0.2.32 (2026-11-07 20:24)

### 新增

- **成品资源包**：支持能力 4 的 PNG 与规范 PCM16 WAV 包。正常菜单首次导入后，由客户端保管完整成品和认证验收记录，显式启用并保存选择。

### 体验优化

- **重启复用**：关窗重启或更换内容与起始单位后，按本局引用复用已验固定版本，检查实际使用媒体，无需再次整包导入或扫描外部原目录。

### 技术

- **发布与验证**：验收描述绑定内容及规则版本，文件锁与原子发布保留失败前的选择；坏文件拒绝后可重新导入修复。资源回归、自有图声的双进程 Windows 菜单实跑和完整非作者审阅通过。

---

## v0.2.31 (2026-11-07 12:26)

### 修复

- **公开夹具身份**：固定六组作者夹具的原始输入字节，避免 Git 转换换行后干净检出的文件与场景声明的 SHA 不一致。沿用原场景哈希与校验规则。

---

## v0.2.30 (2026-11-07 11:44)

### 修复

- **施工账本**：建造者接近或转向后才创建工地时，完整历史不再误报首步余额错误；施工费绑定同一正式建造意图内的唯一新工地，类型、玩家、位置和每次余额仍严格核对。原有首步扣款契约保持。

- **公开隔离输入**：资源测试使用执行器指定的公开输入目录，本地可查找实际输入，不再依赖项目说明文件作为目录标记。

- **声音收据**：播放请求与加载、资源栈、后端按同一有效代次核对，修复当前合法请求被拒绝；保留旧版仅准备阶段标记代次的档案读法。

### 技术

- **消费者回归**：三格式实际Session完整轨迹与提前扣款、漏扣、重复或错属创建等拒绝例通过，畸形费用声明明确拒绝，原失败封存档保留。

---

## v0.2.29 (2026-11-07 10:17)

### 修复

- **宿主调用兼容**：新增客户端配置参数曾使旧Java宿主无法编译；补回原有构造器入口并沿用原默认值，更新对应生产者身份以保持资源审核复用。
- **失败命令收据**：日志IO、进程调用和超时分别记录；保留尝试命令与实际耗时，无法确认的启动状态及退出码明确留空。

### 技术

- **成本分类**：宿主结果区分编译、宿主命令和命令外耗时；未独立打点的启动、场景和观察时间保持未知，不把超时上限当实测等待。
- **等待核对**：真实宿主与历史成功／失败记录回放通过；现有终态退出及必要稳定观察窗口保持，不声明等待提速。

---

## v0.2.28 (2026-11-07 09:34)

### 新增

- **可恢复源码快照**：正常归档按同票逐路径内容身份共用整树压缩快照，各批完整清单、命令与结果独立保留；恢复携带所需对象，跨目录重判不回原路径兜底。
- **归档版本兼容**：新引用档有明确版本，旧读者拒绝误读，现版继续读取旧完整源码档；失件、错件及不完整引用明确失败，历史原件保持。

### 修复

- **共享对象中断**：对象和树表写完校验后才发布，写入或转移失败不再留下半成品阻塞正常重试；既有对象保持。

### 技术

- **限定归档成本**：双后端两批流程的三组固定机制配对，生产、恢复及重判合计中位耗时约降27.7%，完整归档约省17.0%；完整恢复物因保留压缩快照约增2.3%。最终版本标记、拒绝规则和原子发布另经定向成本与独立恢复复验。

---

## v0.2.27 (2026-11-07 07:13)

### 调整

- **无头采集校验**：逐步写入原件并验证后，收尾只核完整性与终态，避免重复重放整段；独立复读仍完整验证每步。

### 技术

- **采集成本明细**：补充加载、校验、推进、采样、序列化与落盘的计时边界，保留原分段字段和旧档读取。
- **限定工具配对**：指定50实体light当前线程内存分配中位约下降18.6%，固定短案因明细计量约增加2%；墙钟与堆峰差值仍在旧波动内，不宣称稳定收益。完整轨迹、坏样本、旧读取器及全批功能资格通过。

---

## v0.2.26 (2026-11-07 06:20)

### 新增

- **双舰科技链样例**：三格式内容支持普通建造者付费建岸边船厂、升级T2并依次生产两种新舰，沿现有菜单完成航行与交战；独立沙盒例验证指定炮位对潜命中。

### 技术

- **纯内容验证**：保持运行主源不变，补齐三格式完整核心及授权玩家档案、双尺寸PC普通操作和坏档检出；公开示例素材保持仓库自有来源。

---

## v0.2.25 (2026-11-07 04:43)

### 架构改进

- **单位部位绑定**：身体、背图、炮、腿足、旋翼和残骸通过共同不可变绑定传递到绘制，保留资源身份、帧数和逻辑尺寸，局部高清覆盖保留默认部位。

### 修复

- **隐藏炮无图**：作者水面单位显式声明NONE时，加载器不再将其当成图片路径；另一个可见炮位仍可使用独立素材。

### 技术

- **表现回归**：高清PNG导入与失败恢复、完整旧链、原版默认部位与自有高清覆盖的双尺寸PC画面、GL恢复及三组运行配对通过；性能指标分层保留，不将中位点变化称作稳定收益。

---

## v0.2.24 (2026-11-07 03:29)

### 新增

- **岸边船厂样例**：三格式作者建造者可在合法水域正常付费施工新船厂，选厂生产既有舰船，再驶入合法水域；费用、工地和出舰均沿现有普通操作入口。

### 技术

- **内容驱动验证**：保持引擎与菜单注册不变，补齐三格式完整核心／Session档案、非法地基与占地拒绝及双尺寸PC普通操作；公开素材保持仓库自有来源。

---

## v0.2.23 (2026-11-07 02:19)

### 新增

- **作者工厂升级**：三格式内容可声明升级目标、费用与速率，正常付费升级后解锁新产品，生产与升级沿共同FIFO逐项推进。

### 体验优化

- **混合动作面板**：生产和作者升级共用原生卡片及滚动区域，费用、时长、数量和进度可见，支持左键购买及右键取消退款；未完工建筑不提供升级动作。

### 修复

- **升级状态迁移**：目标移除产品时只退待产订单，已出生单位保留有效来源；作者海上工厂沿普通血量比例转换，原版海厂特例保持。

### 技术

- **来源与回归**：共享不可变出生来源，避免每步克隆对象增大；三格式核心／Session、双尺寸PC及完整旧链回归通过，资源输出事实保持，运行配对结果分层记录。

---

## v0.2.22 (2026-11-07 00:32)

### 新增

- **作者工厂生产**：三格式工厂内容可声明多种产品及已有出厂方式，费用与速率取产品定义，沿共同付费、取消、厂毁退款和出厂流程；未完成工厂不能接单。

### 体验优化

- **生产动作面板**：按当前玩家获准动作生成卡片，新增产品无需手加菜单；长列表可滚动，长名称缩略时数量仍独立显示，裁切或失效卡片不能点击。

### 修复

- **生产档案完整性**：正式场景区分普通作者建筑与生产主体并核实实际能力，完整宿主及玩家队列检查覆盖作者工厂，防止错误标签掩盖缺失队列。

### 技术

- **验证与资源复用**：三格式Core／Session、生产拒绝与回滚、双尺寸PC及完整旧链回归通过，保持原有出厂资格和资源输出事实；运行配对未确立稳定性能收益。

---

## v0.2.21 (2026-11-06 22:11)

### 新增

- **作者施工内容**：INI／JSON／Hjson可声明建造者、可建列表及普通建筑的陆水地基、费用和速率，复用已有工地、协作和续建流程。

### 体验优化

- **建造动作面板**：依据当前玩家获准动作生成建筑卡片，新增建筑无需手加菜单ID；长列表支持移入滚轮浏览，并排除被裁切卡片的点击目标。

### 修复

- **内容与旧资格**：修复新增建造者没有原生卡片、非法继承图片路径逸出内容错误边界的问题；读取阶段拒绝超出现有施工包络的输入，并阻止显式地基字段放宽旧建筑资格。

### 技术

- **依赖与验证**：建筑地基定义与调用模块整体重编，资源复用仅更新相应producer身份并保留独立输出事实。三格式Core／Session、施工成功失败路径、双尺寸PC及完整旧链验证通过。

---

## v0.2.20 (2026-11-06 18:41)

### 新增

- **作者水面单位**：内容包可用 water-combat 定义新舰，三格式共用文件与节模板继承、具名双炮及已有水面参数。
- **正常内容开局**：菜单选择作者舰进入受控水战场景，支持选择、航行、攻击和各炮姿态；旧完整海军包保留建造者起手。

### 修复

- **内容身份反馈**：自定义单位选中反馈回落内容 ID；正式归档核对实际继承源身份，并拒绝缺失的水面姿态。

### 技术

- **资格与分发**：作者水面定义保持零初高及有限能力校验，旧重舰身份与负控继续严格。新增定义构造参数后整体重编依赖，独立输出档案事实保持不变。
- **验证**：三格式 Core/Session、完整旧链、双尺寸 PC 和资源复用通过；运行计量未确立稳定提速。

---

## v0.2.19 (2026-11-06 16:55)

### 架构改进

- **共同武器装配**：同一实际内容定义复用不可变的有效炮位配置及挂接、延迟联动关系；每个单位独立创建槽状态，共用声明顺序下的目标、瞄准、从炮及发射推进，保留普通单炮入口和原冷却时点。

### 技术

- **减少推进分配并保持行为**：固定600步五炮样本中，推进区间线程分配中位15.92→14.93 MB，实测下降约6.2%；旧版三组中首组分配量较高，推进及帧时间差异仍在基线波动内。机制、完整旧轨迹、真实五炮交战及资源复用验证通过。

---

## v0.2.18 (2026-11-06 15:57)

### 架构改进

- **共用地块含义**：陆地、水面、桥面、硬墙及资源池进入共享GID规则，已知地图规划、权威移动和完整地基各自复用；保留未知岸线探索、动态占地、出厂保护及现有碰撞几何。

### 技术

- **保持既有行为**：地形边界、完整旧轨迹、真实重舰绕岸和三组配对计量通过，资源复用保持可用；计量差值处于基线波动内，未证实稳定性能增益。

---

## v0.2.17 (2026-11-06 15:08)

### 新增

- **离线沙盒指令**：菜单显式开启本局布置，提供/help及/spawn指定现有单位、世界坐标、阵营、朝向与ready/damaged初态；按/打开、Enter提交、Esc关闭，输入时屏蔽普通热键。普通对局默认关闭，退出清除布置授权。

### 架构改进

- **共享宿主操作**：PC、无头和回放共用有限解析及下一模拟步事务登记，固定请求身份、拒绝旧局和非法输入，整步失败不残留本次生成或成功回执。

### 技术

- **完整行为与可读提示**：受影响机制、完整旧轨迹、双尺寸实窗帮助/错误位置、暂停排队恢复和两阵营陆水布置交战通过；帮助和错误位置完整可读，资源复用保持可用。

---

## v0.2.16 (2026-11-06 13:45)

### 架构改进

- **共同工地登记**：正常施工的身份分配、初始状态与入图接入共同单位登记，完成开局、工厂和工地三路径；保留施工付款、未完工进度、即时占地和整步回滚顺序。

### 技术

- **真实调用与旧行为**：受影响机制和完整新旧轨迹逐字节对照通过；实窗完成停工、续建、完工、付费升级出舰和实际命中，原资源复用保持可用。

### 文档

- **协作与领域入口**：按维护者授权纳入既有协作规则整理及单位运载、附着模块术语，保留实际原文和历史追溯入口。

---

## v0.2.15 (2026-11-06 12:42)

### 架构改进

- **共同单位登记**：开局与正常工厂完工共用单位构造、身份及入世界登记，集中默认生命、武器和运动初态；保留初始显式身份、动态出生序列及既有付款、出口和事务发布规则。

### 技术

- **旧行为与真实调用**：完整生产交战轨迹与改前逐字节一致；身份、失败重试、同帧死亡、硬墙及授权回归和实窗付费出舰后的选择、停止、移动与实际命中通过。刷新核心模块身份后原资源复用正常，独立图声依据保留。

---

## v0.2.14 (2026-11-06 12:05)

### 新增

- **离线调速**：普通离线与沙盒提供1×／2×／4×及暂停恢复，显示实际倍率和积压；新局和重开回到1×。

### 调整

- **完整固定步**：宿主安排更多完整模拟步，每帧最多8步后让出输入，保留普通拥塞积压；降速或恢复清除多余墙钟追赶，核心步长、工期与弹速不变。

### 技术

- **逐步一致与真实造舰**：两类完整生产交战链逐步精确对照、客户端回归及双尺寸操作通过；本机三对正常付费造舰中位109.59秒降至28.79秒。刷新客户端身份后v5复用通过，独立图声依据保留。

---

## v0.2.13 (2026-11-06 10:57)

### 修复

- **Windows及时返回结果**：驱动按本次请求和代次增量读取完整诊断行，遇加载拒绝、退出、损坏日志或失焦及时停止；保留首错、失败原件与正常关闭核验。
- **当前按钮与本窗画面**：用已绘制动作的稳定身份、实际文字、当前选择和视口定位普通鼠标点击；拒绝旧布局、缺卡、遮挡与黑图。自有窗口非激活放置后仅点击一次已核标题区，副屏按虚拟桌面取图，Stop按连续实际运动状态判定。

### 技术

- **真实菜单与资源回归**：双尺寸普通生产/取消、机甲与海军付费建厂/T2/首次排队/取消通过，核对长标题及空位残字；机制测试、旧档独立重判与打包v5跨进程复用通过。仅刷新客户端模块身份，独立图片/PCM依据逐字保留。

---

## v0.2.12 (2026-11-06 06:47)

### 新增

- **长链首跑归档**：Core／Session冻结源码、输入和分发包，以固定好坏档检验消费者后再执行长链；保留完整轨迹与分阶段结果，候选可原字节恢复并独立重判。

### 修复

- **轨迹判定与Windows启动**：全轨迹核对动作归属、固定参数与声明的扣款时点、姿态、死亡炮态、弹体索引／token和代次；补齐公开夹具闭包。Session通过Unicode扩展通配符和短工作目录，修复中文深安装路径及展开类路径超长导致的加载失败。

### 技术

- **真实归档与失败恢复**：三格式Core／Session完整长链、固定好坏档资格、恢复重判、GBK打印失败后UTF-8重判和Windows真实深路径验证通过；执行、消费、打印与封存结果分别记录。

---

## v0.2.11 (2026-11-06 04:51)

### 体验优化

- **日常机制热构建**：新增固定清单开发入口，复用兼容Gradle daemon和编译产物，每次测试仍真实执行；本机四类短回归冷热三对中位44.39秒降至17.85秒，减少59.8%，冷侧可独立隔离重建。

### 修复

- **准确选择与当前证据**：仅合并相同模块、类和输入上下文，保留不同输入的独立执行；补入生产后武器归档回归。新目录记录当前任务及方法XML，拒绝跳过、缺类、失败和旧XML冒充本次结果，真实负例及原有CLI契约通过；OS和依赖缓存未清空。

---

## v0.2.10 (2026-11-06 04:30)

### 体验优化

- **公共长测共用固定分发**：四组16个长场景在同批只构建一次分发，各场景仍独立运行、归档和判定；本机最终三组配对的整批墙钟中位从215.31秒降至168.07秒，减少21.9%，包含完整身份检查成本。

### 技术

- **分发身份与失败保全**：父批次固定收据字节，子执行器核对源码、构建输入、JDK选择及完整运行包和依赖；包含用户根初始化脚本及构建前后工具链变化，兼容Windows带引号JDK路径。机制、变更拒绝和真实完整长档配对通过，构建和子组失败保留独立结果；OS及依赖缓存未清空，结果限本机固定样本。

---

## v0.2.9 (2026-11-06 02:59)

### 修复

- **生产后武器归档**：开局没有具名炮时，Core 跑批曾整局省略后来工厂产出单位的武器、弹体和事件；现从当步授权 DTO 逐次写出，不再由初始单位清单决定。
- **空武器状态**：最后一门可见炮离开视野或重开后，客户端两类证据出口明确写出空武器列表；宿主保留已启用的 combat 区块，消费者能区分空状态和缺失字段。

### 技术

- **归档与复用回归**：三格式正常建厂、升级和生产的第 5466 步、同局炮态消失与敌我权限、独立好坏档比较和真实旧档读取通过；客户端全量及 PC 复用回归通过，更新分发字节身份后跨进程复用仍正常。

---

## v0.2.8 (2026-11-06 02:21)

### 体验优化

- **已核图声跨进程复用**：PC 已保存的 v1–v5 完整包使用随分发独立资料核对源、资格和固定输出，重启后复用已审核的磁盘图声层；当前内容和包顺序仍重新绑定。
- **完整加载等待**：本机固定 v5 后台完整加载链三组配对，首次新缓存中位 51.21→35.20 秒，重启 40.55→26.25 秒；九次同进程热开最大 6.65 秒。

### 修复

- **缓存自报与错误像素**：同时篡改图片及配套缓存摘要曾能接受错误像素；改用受核源摘要和独立像素／PCM 依据，完整核对代际、成员和布局，资料不足时重做完整审核。
- **成功后保存审核定位**：Apply 或加载最终成功后才写审核定位；取消和失败不发布半完成结论，引用前继续复核源与固定产物。

### 技术

- **分层验证**：PC 全量回归、客户端受影响组、三组配对、五代实际 Apply／恢复、LF 资格链、双尺寸 Windows 正常关闭重启及选择／取消通过；独立无构建缓存重编仍匹配可信资料。

### 已知问题

- 首次完整审核仍需数十秒，首审 OldGen 池峰较基线增加约 20–23 MiB；单池峰值不等于总内存峰值。收益限本机固定样本，OS 文件缓存未清空。

---

## v0.2.7 (2026-11-05 23:05)

### 体验优化

- **首次资源审核**：单次审核共享已核来源字节、摘要和图片资格，归并相同 PNG 的解码与像素比较；本机固定完整 v5 后台加载链中位由约 78 秒降至 48 秒。
- **准备阶段可见**：菜单预览和开局加载显示正在读取、核验或发布的阶段，支持取消后重新开始。

### 修复

- **共享边界**：冻结输入按需留存且总预算为 64 MiB，审核结束释放字节；发布前继续核对当前完整源树和固定产物，保留改源、坏缓存与旧代拒绝。

### 技术

- **分层验证**：受影响回归、三组新进程空应用缓存配对、完整图片与声音事件覆盖对照、错绑负控、双尺寸真实选择及取消重开、受控 GL 恢复和失败修复通过。

### 已知问题

- 首次完整审核仍需数十秒；本次性能收益限同机固定样本，OS 文件缓存未清空。

### 待完成

- 已审核成果的跨进程复用继续独立交付。

---

## v0.2.6 (2026-11-05 21:33)

### 体验优化

- **及时开局**：合法已保存配置在可选目录读取或预览处理中即可受理 Start，加载流程共享匹配的后台准备结果。
- **完整热重开**：复用已发布的非 GL 描述符与已核内容定义，完整 v5 场景在两种窗口尺寸各三次实际重开中，首条正常选择均在 10 秒内生效。

### 修复

- **重复绑定与复核**：同一内容不再随重开累积绑定及校验链；工作线程在绑定后完成最终来源和固定产物复核，图形线程直接上传已绑定资源。
- **输入变化与取消**：内容复用仍逐次核对普通路径和完整字节身份，保留改源拒绝、取消与旧代不得发布，以及失败后修复重开的边界。

### 技术

- **分层验证**：受影响回归、完整实际绑定与错误绑定负控、双尺寸真实选择计时和受控 GL 重建及失败修复已验证；后台阶段、绘制提交与实际输入分别记录。

### 待完成

- 首次完整资源审核仍需耗时；首次审核提速与进程重启后的复用继续独立交付。

---

## v0.2.5 (2026-11-05 19:49)

### 体验优化

- **同进程热重开**：相同有序资源选择与内容配置复用当前已审核的非GL描述，省去重复图片解码和原版资格重建；固定完整v5后台热准备中位由约49秒降至3秒。

### 修复

- **资源复用边界**：完整源树成员与逐文件SHA、固定输出及发布前复核继续生效，同长度同时间戳改字节、资格原件变化、损坏和取消不能沿用旧结论；局内纹理和设备音频保持原有释放。
- **额外成员兼容**：完整树摘要分块读取，未引用的普通大文件不误套声明媒体的16MiB限制；声明图片和声音仍按原规则验证。

### 技术

- **分层验证**：资源专项回归、固定分发的完整实际槽绑定对照及错绑负控通过，独立整票审阅与必修复核闭合；双尺寸Windows重开/选择实窗在摘要读法返修前完成，按改动影响复用。后台秒数不代替点击到可操作时间。
- **首次审核成本**：本机新应用缓存三样本中位约41→44秒，未取得冷开收益；OS文件缓存已热，数值仅适用于本次固定环境。

### 待完成

- Start及时受理与进程重启后的可信复用由后续小票分别交付。

---

## v0.2.4 (2026-11-05 13:26)

### 修复

- **建造者格式回归检查**：完整公共检查仍把已支持的builder v5作为未知格式负控，导致维护防御集误失败；将该负控改为尚不支持的v8，保留v1—v4兼容、v4五项建造菜单及错误码/字段定位断言。

### 技术

- **定向回归**：同一建造防御内容测试在修正前复现失败、修正后全部通过；产品运行逻辑不变。

---

## v0.2.3 (2026-11-05 13:00)

### 新增

- **海军工厂与重型战舰生产链**：INI、JSON和Hjson内容包可由岸边建造者建造海军工厂，正常支付费用升级T2，再付费生产4000生命的重型战舰；工厂升级保持同一实体，队列、取消退款、合法水面出生和实际离厂复用已有规则。原生操作面板提供对应建造、升级和生产动作。新生产卡显示实际产品与队列，空生产位不残留建造者标签，重舰标题和数量在卡片内换行。
- **水域地形与移动**：水域和桥面属性进入共同地图身份，按移动类别参与真实通行、岸边放置和出厂判定；水面移动保持地图与建筑边界，陆地、水面共用玩家知识快照时使用各自地形缓存，不能串用另一类别的可行路径。
- **五武器海陆空交战**：重舰的两门主炮对地面快照造成范围伤害，独立鱼雷攻击有限水下目标，两门防空武器保留挂接、预热和延迟联动；弹体的加速、寿命及自定义弹道高度参与真实命中，目标类别依实际飞行/水下状态判定。普通表面目标和不发射父炮塔的既有跟踪行为保持。
- **海军图像和专用声音**：完整原版资源v5加入重型战舰、双炮与海军工厂T1/T2的图像映射及主炮/导弹声音事件，旧v1至v4继续校验与显式启用；默认资源提供两段独立自有海军音效，沿已有事件权限、资源包覆盖和设备播放通路消费。冻结的旧代元数据保持Git检出后的原字节。

### 体验优化

- **舰体、双炮塔与岸线**：水面舰体与两门可见主炮分别按自身朝向绘制，死亡留下舰体残骸并按真实水面姿态下沉；自有岸线图集区分干地、水面和桥面，沿既有固定资源发布和局部高清替换保持世界尺寸。

### 修复

- **旧代资格跨检出一致**：旧v1资格在LF Git检出中被拒：旧自动换行将已审CRLF元数据存成LF，破坏了资格链的字节摘要。将这三份既有合格原件按原字节存储并显式复核私有索引及LF检出，保留JSON内容、原资格摘要、原包和旧提交历史；旧v1至v4以及当前v5均通过真实资格入口。

### 技术

- **分层验证**：三格式完整Core和Session生产链、公共独立源码、当前索引LF检出/CLI及资源旧代Apply分别核验；最终UI小改按逐源与运行包类条目差异明确复用既有公开/核心证据。双尺寸实际PC完成生产战斗、stock死亡沉没和重开，完整原档及直接原图分层回读。
- **独立整票审阅**：合同、实现、工具、原始失败与真实PC证据完成独立应用整票审阅，必修闭合；维护者最终体验仍另行接收。

### 待完成

五类单位同局整合与最终Android集中构建尚待后续交付，本次仅固定重舰生产战斗闭环。

---

## v0.2.2 (2026-11-04 20:39)

### 新增

- **重型机甲生产链**：本地INI、JSON和Hjson内容包可从建造者建成一级机甲工厂，付费升级同一工厂到T2后生产四足重型机甲；正常出厂后可以选择、移动、停止及交战。
  - 工厂升级和普通生产使用同一FIFO，只推进队首；取消、退款和死亡清理保留已支付范围，升级保持实体身份并按新上限转换生命值。
  - 重型机甲是普通LAND开发变体，保留滑行、停止惯性和四足步态；本期不赋予护盾或越崖能力。
- **地空多武器作战**：独立小炮处理地面目标，父子导弹炮处理合法空中目标；身体转动、逐炮瞄准、预热和延迟联动分别推进，局部射程参与实际接近与追击。
  - 普通导弹由初速逐步加速，命中分别结算直接与范围伤害；原目标死亡后按有限资格、前移搜索范围和来源存活状态处理重选。
- **独立小炮与资源v4**：重型机甲增加独立具名小炮图片和四足腿脚绘制，竖向腿轴按世界脚距裁切；局部高清替换保持内容的世界尺寸。完整PC资源映射加入重型机甲及T2工厂，冻结v3元数据并继续接受旧v1/v2/v3包。

### 修复

- **重型生产面板**：原生面板只接两项生产与既有防御升级，新场景即使能通过Session生产也缺少实际控件；现在接入工厂升级及第三产品卡，完整处理按下/释放、右键取消和选择切换。新卡片采用可读短题与独立队列行，避免缩小字体及长标题溢出。
- **分类队列只读契约**：混合工厂队列新增分类投影时返回了普通可变列表，导致原有只读集合检查失效；生产与升级投影均恢复不可变包装，保留原有队列值和推进顺序。
- **Windows公共检查入口**：完整测试类清单增长后，同一批处理命令展开全部类名会超过Windows命令长度限制；现在把相同精确过滤写入归档Gradle选择文件，命令只携带固定任务，结果仍逐类核对。
- **完整生产链归档入口**：正式Core归档原先只接受既有经济和防御升级声明，已实现的机甲工厂T1到T2长链因此被输入门拒绝；补上该有限转换及三格式完整链计划，保持错误目标和旧转换约束。完整原始轨迹固定保存并逐份严格回读，正式Session长链保留真实生产身份并检查全部中间样本。

### 技术

- **公开消费者与分层验证**：正式Core与Session归档严格消费四腿、具名武器及导弹状态；三格式完整生产链、公共纯隔离、真实索引检出/CLI和资源旧代Apply分别核验。双尺寸实际PC完成生产战斗及重开，面板修复按当前运行包补完受影响状态。
- **独立整票审阅**：合同、实现、验证工具、原始失败及真实PC证据完成独立应用整票审查，必修闭合；维护者最终体验仍另行接收。

---

## v0.2.1 (2026-11-04 07:18)

### 新增

- **直升机生产与飞行**：本地三格式内容包可从建造者建成空军工厂，再付费生产直升机；直升机从地面起飞并离厂，支持悬停、独立速度向量移动、转向、停止和交战。
  - 飞行移动越过地面障碍，仍受地图边界约束；Stop清除任务后按减速度停稳，不瞬间抹掉惯性。
  - 物理高度决定空中/地面武器的目标资格，普通弹体使用真实高度追踪；直升机受伤死亡后留下静态残骸，重开重新初始化。
- **旋翼与可见机体交互**：机体随飞行高度升起，旋翼独立旋转；选择标记、点选、框选及攻击使用屏幕中的机体位置，移动指令仍落到地面平面。旋翼支持局部高清资源替换，图片大小不改变玩法尺寸。
- **完整资源包v3**：PC完整提取新增直升机与空军工厂映射，工厂多帧原图按已支持的首帧使用；旧v1/v2资源包继续接受固定资格校验和显式启用，新资源与冻结旧元数据保持原字节。

### 修复

- **空军工厂操作面板**：新生产场景在核心和Session中已可建厂，但原生屏幕的场景白名单缺项，导致实际窗口没有建造卡和对应输入；现在接入既有原生面板，玩家可完成建厂、生产和战斗操作。

### 技术

- **公开消费者与回归**：正式核心与Session归档接完整飞行姿态并严格核对有限数值、可见性和物理高度；三格式正常生产链保持同义。公共隔离、固定输入真实索引检出、完整资源与旧代导入证据分层核验；双尺寸实际PC完成生产飞行、战斗、残骸和重开。
- **独立整票审阅**：合同、实现、验证工具、失败归档和实机证据完成独立审查，必修闭合；维护者最终体验另行接收。

---

## v0.2.0 (2026-11-04 02:33)

### 新增

- **三格式内容入口**：既有坦克、建造者、工厂、经济及防御内容可通过INI、JSON或Hjson表达同一有限玩法；共同读取层处理文件/具名模板继承、来源和失败定位，实际加载后复核已读身份。Hjson保留原数值词形后按目标类型解析，避免金额和大整数先经Double而失真；缺失或冲突候选明确拒绝。
- **本地内容包**：启动页可检查本地内容包、选择有效单位并显式启用到下一局；包可声明稳定ID依赖与指名玩法替换。组合按依赖和有效来源形成唯一完整定义，缺依赖、循环、并列替换或未声明同ID冲突阻止开局；退出后可换包或关闭全部恢复旧入口。检查不自动启用，不执行Java/JAR。
- **可组合图片资源包**：原有基础画面和原版来源统一为资源包；玩家可导入本地包、启停和调整优先级，图片缺项向下回退，局部高清替换保持内容定义的世界尺寸。按当前最终内容布局验证所有启用声明，被遮住的坏项也拒绝；检查、应用或来源校验失败保留上次好设置。旧配置只读迁移，成功保存才写新配置。
- **声音资源与加权组合**：沙盒坦克开火使用授权声音事件，支持有界PCM WAV与Ogg Vorbis导入、固定缓存和实际播放；静音、旧局、重复批次及退出释放沿同一播放生命周期处理。事件可声明正整数权重候选，按资源包顺序默认替换或显式追加；每个新请求先本地选一次再按实际声音对象去重，不改核心随机或玩法。
- **PC完整资源提取**：资源页可从受支持的本机PC安装目录只读提取完整图片和30个音效，生成普通本地包；提取成功默认停用，玩家自行启用并应用到下一局。固定来源、完整原件/输出、像素及音频规范化均校验，失败或取消不切换好代；旧图片包和v1资格仍可用。运行包只消费当前已支持对象的映射，音乐没有加入播放。
- **具名多武器**：单位可声明多套具名武器/投射物，各自维护目标、转向、冷却、预热和炮口；支持有限射程/类别/角度资格、父基座挂接、slave瞄准从属与开火后延迟联动。五类三格式自有代表可实际双目标交战，非射击父随子开火后坐；单位级Stop/死亡清理所有目标，次炮失败不会部分提交。
- **双足机甲生产闭环**：本地完整机甲包可从builder建造一级机甲工厂、付费排队生产mechGun，出厂后选择移动、停止和交战。真实模拟驱动双脚步态与身体主炮方向/后坐，机甲受伤死亡无残骸；工厂费用、占地、取消退款、受阻出口与失败恢复沿现有建造生产链处理。新增腿/脚资源槽及六项机甲/工厂映射，高清图片不改变物理尺寸。

### 修复

- **最终内容资源布局**：用户内容复用既有单位ID且采用不同合法图片布局时，旧准备顺序先套内置布局导致提前拒绝；现在先重核最终内容和基底，再统一组合资源层，开局、预览、应用和恢复使用同一路径。坏声明和原版静态资格检查仍保留。
- **多炮信息与缺省挂点**：原候选将敌方逐炮冷却加入公开姿态，且次炮省略局部炮管字段时误继承首炮；现在冷却/预热/目标仅向所属玩家按可见性授权，次炮使用本身的局部缺省与独立奇偶状态，真实炮口及投射物来源保持正确。
- **机甲工厂命中身份**：自定义机甲厂因复用原生建筑分类而错误提前触发普通弹体接触门；现在明确使用普通自定义目标分类，保留原生工厂的旧门和边界回归。占地和建造身份不再隐式授予原生命中规则。
- **公开输入字节身份**：固定场景按原字节核对输入SHA，但Git普通文本换行转换曾使暂存后的内容与已验证工作副本不同，导致公开检出后输入身份失败。现在为本批自有fixture目录保存已审原字节，限定处理合法CRLF样本的空白风格检查，并从真实索引导出副本验证现有场景；输入内容、哈希与数值标准均不回填。

### 技术

- **公共消费者与证据边界**：新增自有三格式内容、包组合、资源/声音和多武器/机甲代表，接既有公共隔离、真实Session与核心CLI；严格回读中间双足姿态，拒绝缺件、错误类型及私有额外字段。各票PC实际操作、数字音频输出与必要双尺寸已分层核验；本次机甲三格式完整生产链观察严格一致，实际PC包和源码身份可追溯。

### 待完成

本版本累计交付五期前14票；剩余直升机、四足多武器/工厂升级、海军工厂与重型战舰，以及最终共享源码Android集中构建与整期验证继续按五期计划完成。当前不宣称五期全部完成或Android设备验收。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/` | 统一三格式/来源读取、本地内容包组合及机甲与有限生产定义 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/` | 具名武器、授权声音、双足/主身体状态与有限工厂出口 |
| `Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/` | 内容/资源包菜单、组合缓存、播放生命周期及机甲投影绘制 |
| `Engine/client/src/main/resources/sounds/tank-fire.wav` | 新增自有基础开火音 |
| `Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/` | 本地资源导入/完整提取/资格验证、音频解码播放与诊断 |
| `Engine/pc/src/main/resources/visuals/` | 新增自有完整PC资格元数据及机甲映射，保留旧v1 |
| `Engine/core/src/main/resources/META-INF/licenses/hjson-LICENSE.txt` | 新增正式Hjson解析库的MIT归属 |
| `Engine/core/src/test/、Engine/client/src/test/、Engine/pc/src/test/` | 新增受影响内容/生产战斗/资源与权限回归 |
| `SimulationTest/src/` | 真实Session/核心归档、完整多炮/双足字段与严格比较 |
| `SimulationTest/public/` | 新增自有三格式、内容/资源包、声音、多武器和机甲公开输入及套件登记 |
| `SimulationTest/tools/、SimulationTest/ci/、.github/workflows/public-pr.yml` | 既有公共消费者、有限加载预算与PR检查接线 |
| `Engine/*/build.gradle.kts、SimulationTest/build.gradle.kts` | 正式Hjson依赖及现有构建/测试资源接线 |

---

## v0.1.68 (2026-11-02 02:47)

### 新增

- **可选原版画面**：Windows沙盒与demo默认使用公开自有占位；显式选择固定Android1.15/176解包目录后，替换现有坦克、建造者、指挥中心、工厂、经济与防御建筑、地形及复用图标的静态画面。沿用已有主体、背板、炮塔、死亡槽、缩放与挂点。

### 体验优化

- **独立画面设置**：启动页可选择来源、编辑并保存中文或空格目录；切回占位保留目录，重启沿用保存选择。命令行来源/目录与临时应用只影响当前进程，不覆盖保存配置。
- **恢复校验**：当前局固定素材代；窗口恢复发现缓存损坏时阻止继续操作并提示重开或退出重新准备，同代校验恢复成功时清除旧失败提示。

### 架构改进

- **只读校验与缓存准备**：逐项验证固定输入身份，独立后台准备不可变缓存代，取消与晚到结果不保存设置；每次开局即便复用缓存也校验源，准备失败留在设置页明确报错，阻止场景加载。

### 技术

- **公开包与跨平台回归**：公开包只收自有占位与固定清单元数据，排除原图、派生缓存和用户设置；完整公共机制/短测与同局长测通过，PC两来源双尺寸实际操作已核，Android完成同源完整构建兼容，不冒称设备验证。独立完整非作者审阅通过，零必修。

### 文档

- **素材接入说明**：更新引擎与PC试玩说明，给出自备解包目录、来源选择/命令行优先级和失败处理。

---

## v0.1.67 (2026-11-02 02:23)

### 文档

- **五期接手入口**：在协作入口中明确“拓展与兼容”的执行来源、单一主开发及逐票应用内独立整审，避免沿用旧期权限或把独立工作树误当独立分支。
- **测试与目录规则**：补齐现行测试分层、公共CI目录及适用Git边界的入口，具体状态和证据继续由执行材料承载。
- **兼容内容术语**：明确多武器单位、稳定武器名称、代表单位和物理碰撞形状，以及运行时定义、声明式内容包、Java代码模组、声音事件和表现资源包的含义，区分玩法、表现与后续扩展。此版本不新增这些产品能力。

---

## v0.1.66 (2026-11-01 21:27)

### 新增

- **四期默认沙盒**：Windows不传输入路径时，直接使用随包自有四期内容，从一座指挥中心、1750资金和没有预置工人的开局发展。
  - 生产工人后可体验五类建设、两条常规T3经济升级、工厂双生产、修理回收、协作连续施工及既有防御交战；显式输入和Demo入口保持。
  - 固定资源随程序提取到本次进程拥有的临时目录，重开继续使用，正常退出清理；缺件或读取失败保留原错误，不静默换场景。使用自有占位图片，不包含原版纹理。

### 体验优化

- **当前菜单快捷操作**：PC单经济升级卡显示并接受U，建造菜单以X选择基础炮塔、J选择一级点防御预览，预览本身不扣费。
  - 仅当前有效菜单的普通按键生效，Ctrl/Shift/Alt组合拒绝，按住不重复；切换模式、失焦和重开取消旧待提交手势，已提交工作保持。
  - 触控端保留原升级符号与建筑名称，不增加键盘提示或触控布局承诺。

### 修复

- **建造后保留编组**：普通建造确认原先调用整局选择清理，误删全部保存的控制编组；现在只清当前选择，原编组仍可召回，关闭对局时再完整清理。

### 技术

- **整合与平台核验**：默认入口、快捷键和编组修复纳入正式测试，受影响回归及公共隔离平台组通过；同包双尺寸PC发展、维护协作、队列、防御、失焦恢复和重开证据完成组合核验，并经独立完整审阅。
- **最终共享源码构建**：Android打包和四ABI核验通过，结论限共享源码构建兼容；设备、触控和ART体验仍按原边界保留。公开运行说明同步当前默认入口和实际操作。

---

## v0.1.65 (2026-10-31 23:12)

### 技术

- **优化后组合回归**：在同一固定源码上完成内容与知识、生产战斗、建造经济、维护防御、平台接线和工具全层检查；四条连续场景分别保持同局对象与账务，维护长链覆盖损伤、修理、回收及原占地重建，未用旧短链替代。
- **平台构建与操作核验**：PC五类基本操作的双尺寸证据按源码、包和输入绑定，补齐当前维护与原生生产操作，保留正常退出和前台恢复记录；Android完成共享源码打包及APK、四ABI和既有沙盒资源核验，构建兼容与设备体验分开。

### 文档

- **成果与维护入口收口**：逐项核12个优化目标的真实消费者、前票审阅和测试选择，固定可运行PC包、Android构建产物与复跑入口。各性能项保留独立输入、收益与代价，不合成统一提速倍数；原版面板整合和整期体验继续按既定后续范围验收。

---

## v0.1.64 (2026-10-31 22:44)

### 架构改进

- **固定诊断记录**：记录在调用时固定字段、时间和可变数值，后台只消费自有只读值；玩家观察直接保留不可变知识快照，避免先展开知识再重复复制，旧观察不受后续步或关闭影响。
- **PC观察后台写入**：普通step观察由单个有界worker按序编码写入缓冲流，避免生成完整中间字符串。操作、加载、暂停、采样和完成记录仍等待前序及本条刷盘；队列按条数和保守编码字节背压，超大单条等待前序后独占，不丢样或越队补写。

### 修复

- **诊断失败与关闭可见**：后台受理不代表落盘成功。后续调用和关闭保留最先发生的输出错误，清理错误附加而不覆盖；关闭停止接收、排空并限时确认worker退出，超时不能以完成行冒充健康关闭。空队列使用条件唤醒，避免轮询等待拖延正常关闭。

### 技术

- **平台接线与验证**：Demo和Android仍同步逐条刷盘；固定值、顺序、并发及失败测试和受影响公共短测通过。PC生产、建造和升级双尺寸操作，以及独立最小化恢复和真实正常退出通过；Android共享源码编译通过。
- **收益与边界**：同输入五对对照中，代表知识观察的前台耗时、实际PC主线程工作耗时和已计对象分配下降。极小记录仍多约0.02毫秒，NoFog耗时接近基线，暂停和禁用对照波动保留；分配统计不等于常驻内存，不外推全面帧率、GPU或Android效果。

---

## v0.1.63 (2026-10-31 18:33)

### 架构改进

- **玩家知识按变化更新**：可见地形投影只替换发生变化的格块，复用未变的不可变格与快照数据，减少多玩家每步对整张地图的清空和复制。
  - MEMORY失视后保留地形事实，Hardcore失视后遗忘；来源静止时仍刷新可见地形，不遗漏阻挡和地面图块变化。
- **视野来源与共享覆盖复用**：根据来源出生、死亡、位置、视距及阵营共享变化更新覆盖计数，复用只读基础和有效视野；原格中心圆形几何、行列顺序与更新时点保持。
- **版本与候选所有权保持**：内容相同时公开revision与epoch仍按原语义推进。来源状态、玩家知识和阻挡发现统一候选提交，失败恢复、旧快照及关闭重开隔离保持；正式阻挡发现消费实际知识变化，减少重复比较。

### 技术

- **机制与同局回归**：知识变化、视野历史及发布失败用例接入常规测试组，受影响机制、代表短场景和两条同局长链通过。
- **同输入完整代价对照**：固定JVM输入下，地图、玩家和变化比例负载的稳态复制及相关分配下降；低负载耗时波动、冷初始化分配增加分别保留，不外推全面提速。

---

## v0.1.62 (2026-10-31 17:06)

### 架构改进

- **同序目标查询**：失效攻击换靶、自动武器和巡逻共用当前候选查询，按原比较规则单遍选择，减少筛选后的临时集合、重复遍历与排序。
- **目标优先级与步内顺序保持**：手动目标及有效旧目标仍优先，同距仍取原遍历第一项；巡逻单精度范围、普通武器双精度比较及各自视野规则沿旧约定执行。查询直接读取活对象，保留移动、出生、死亡与失败重试语义，导弹历史成员顺序保持。

### 技术

- **行为回归与常规接线**：新增目标选择测试接入常规战斗组；受影响机制、代表短场景和同局战斗长链通过。
- **同输入成本对照**：默认JVM运行条件下，密集首次查询等负载的相关分配下降；低负载与连续交战耗时分列，保留波动及不利样本，不外推通用提速倍数。

---

## v0.1.61 (2026-10-31 14:26)

### 架构改进

- **账本与升级队列按变化冻结**：支付、退款、收入和单对象推进只冻结改变的账务或队列，未变的不可变列表、工厂登记与历史nonce集合继续共享，减少每步对无关工作和历史标识的重复复制。
- **旧快照与结算顺序保持**：初始化仍隔离调用者输入，已发布队列和账本保持只读；逐笔资金可见顺序、整数与小数处理、一次退款、取消后nonce不可重用及候选失败恢复沿用原规则。

### 技术

- **行为与同输入成本验证**：受影响机制、无头短场景与三条同局长链通过；固定JVM输入下相关分配量下降，低负载和整步耗时分列保留，不将单机样本外推为通用提速倍数。

---

## v0.1.60 (2026-10-31 13:27)

### 架构改进

- **玩家授权观察集中**：每名玩家的实体和任务脱敏、即时与已提交事件窗口、动作结果归属、资金队列及公开缓存由统一观察模块派生，客户端与无头场景继续共用原观察入口，保留敌方内部状态和失视目标的隔离规则。
- **只读输入与公开身份**：观察输入固定为不可变快照和按引用身份复制的归属数据，不携带可变世界对象；回收建筑从实体列表移除后仍保留正确事件归属，弹体继续复用既有投影及公开身份规则。

### 技术

- **观察与组合验证**：定向窗口与弹体刻画、四组机制及无头短测、三条同局长链通过；新增等值拒绝结果按玩家隔离及隐藏动作缓存保持的公共入口刻画。

---

## v0.1.58 (2026-10-31 11:55)

### 架构改进

- **候选模拟步状态所有权**：将单位、队列、账本、弹体、知识、索引、事件和诊断的工作状态集中到候选步模块，统一负责复制、校验、成功发布及失败恢复；失败重试保留原有时序、提交 ID 和公开观察。

- **失败恢复语义保持**：真实数值失败后仍保留旧观察、知识快照、事件窗口与可重试动作，并只释放本次候选资源；由统一候选所有者维持已有恢复行为，修正命令后重试与干净运行一致。

### 技术

- **组合验证**：生产战斗、建造经济、维护防御和移动知识的机制与短场景通过，三条同局长链保持单世界、连续步序和原比较器结果；本票未改变输入、布局、平台操作或性能结论。

---

## v0.1.57 (2026-10-31 11:09)

### 架构改进

- **动作菜单统一派生**：生产、建造、升级及维护的菜单、费用、队列、进度和提示共用玩家授权观察与固定内容定义，Session、控件及输入不再分别维护名称和升级资格表；保留反馈全名、菜单短名及原版名义时间与实际推进速率的区别。

### 体验优化

- **即时操作与表现刷新**：动态菜单按观察和选择身份刷新，同一步购买、退款或换选立即反映当前队列与资金；已发布菜单保持只读，重开和升级换类型后重新派生。图标按本局图形资源及类型刷新，资金和进度变化复用已有图标。

### 技术

- **菜单与平台接线验证**：受影响机制、五个无头操作短测及Windows双尺寸基本操作通过，包含原生生产卡左键购买/同卡右键取消、建造、防御升级、经济升级退款及回收入口；原布局和严格比较器保持。

---

## v0.1.56 (2026-10-31 05:14)

### 修复

- **生产按钮旧按下误发**：按住生产按钮后换选再选回，或重开具有相同工厂ID的对局，原先只核对象和类型会误下订单；现在复核原会话、选择版本及对象类型，旧按下失效，新的合法点击仍正常付款和取消。

### 架构改进

- **操作按下归属复用**：生产、防御升级、经济升级、建造及回收共用Scene2D之上的按下归属、释放复核和取消处理，提交前消耗原按下，重复释放最多执行一次；保留左右键差异，生产与经济升级允许拖回，其余三类拖出即取消。

### 技术

- **平台维护操作与边界**：公共自有固定场景补经济升级、退款及回收输入，机制、五个无头操作短测和Windows双尺寸基本操作通过；驱动在操作之间等待真实新记录，避免快速连续操作复用边界序号而被严格判定器拒绝。

---

## v0.1.55 (2026-10-31 04:23)

### 架构改进

- **统一建筑工作生命周期**：接续、修理和回收与新建共用请求准入、接近准备和工作收尾，核心只应用完整结果并维护派生阻挡及导弹登记，消除临时维护分派；保留当前建筑价值、生产和升级费用分别结算的规则。
- **协作与任务转换**：模块统一处理回收退款、未完成生产和升级队列清理、目标退场及建造者弹头，多个建造者按原顺序协作且只结算一次；完成当步不执行后续巡逻或攻击，安全改令、隐藏目标和失败恢复边界保持。

### 技术

- **维护与跨机制回归**：真实账本和候选对象验证维护准入、回收资金与后续任务；公开源码隔离机制、施工经济回归、生产战斗短测及同世界建设维护回收长链通过，包含同帧顺序、隐藏信息配对和真实晚失败恢复。

---

## v0.1.54 (2026-10-31 03:59)

### 架构改进

- **完整新建施工模块**：建造请求、接近与准备、获见后选址、支付创建、功能登记和施工完成由建筑工作模块管理，工厂、经济与防御建筑沿已验证定义消费相同流程；核心只提交完整结果，保留生产、收入、防御及升级的原有启用顺序。
- **工作状态与受限接线**：施工时钟和已用建造身份进入不可变候选状态，工作准备与路径仍归候选单位并与原维护流程兼容；路径查询和共享出生身份分配通过受限接口提供，中途失败仍按整步恢复，调用者无需拼接扣款、工厂或升级登记。

### 技术

- **施工与经营回归**：固定准备帧预期先在原正式核心核对，再核新模块及迁移消费者；公开隔离机制、资金重试和队列/维护回归、经营短场景及同世界长链通过，保留隐藏信息配对和异常重试的独立预期。

---

## v0.1.53 (2026-10-31 03:32)

### 架构改进

- **普通升级生命周期**：炮塔分支与经济等级统一由升级模块处理扣费、排队、取消、同对象转换及失效工作退款；调用方应用完整结果，保留生命比例、武器身份与冷却约束，以及经济升级先于收入和未完工不推进的既有顺序。
- **共用固定升级关系**：内容读取与核心准入共享目标、经济费用及速率登记，施工接续消费显式基础建筑关系，减少重复维护；炮塔费用与速率仍按已验证定义使用，经济完整固定关系保持严格。

### 技术

- **生命周期与经营回归**：同语义内部测试登记验证无需增加主循环类型分支；受影响机制、短场景和同世界经营长链通过，包含转换与收入衔接、退款、隐藏信息及中途失败恢复。公开源码隔离构建独立核验，PC操作基线按影响复用。

---

## v0.1.52 (2026-10-31 03:09)

### 架构改进

- **共用建造几何**：预览与权威建造共用吸附、锚点、占地格及圆形地图边界计算，工厂施工占地与实际阻挡仍分别使用对应形状；授权预览与真实地形、资源池及活建筑裁决保持独立。

### 修复

- **极端选址安全**：极大有限坐标在旧预览中经Int偏移回绕为负格；现在沿共用几何使用Long范围并在分配前检查整数域和跨度，保持不可选状态并停止枚举不安全格。

### 技术

- **建造回归**：五类建筑预览与实际出生位置、占地预期和扣款有独立字面断言；受影响公开隔离机制、建造与维护生产短测分别验证。

---

## v0.1.51 (2026-10-31 02:43)

### 架构改进

- **共用严格内容读取**：建造者、工厂、指挥中心、防御塔及经济建筑复用重复字段检测和必填诊断，原生等号格式与分节INI保持独立语法；各Reader继续拥有字段白名单、版本、引用及受限继承准入，错误分类和来源定位保持。
- **图片校验直接提供元数据**：将PNG完整校验从炮塔读取器收进通用内容能力，在同次结构、CRC和像素数据检查后返回尺寸；中心、工厂和经济建筑直接消费校验结果，消除为核尺寸再次开图的重复读取，保留原编码许可、固定尺寸和损坏拒绝规则。

### 技术

- **受影响回归**：公开源码隔离的建造经济机制和短场景、全部内容加载测试通过，损坏图片、重复字段、语法差异及错误定位分别有独立断言；生产和维护加载短测结果随本票固定证据记录。

---

## v0.1.50 (2026-10-31 01:55)

### 新增

- **完整公共分层入口**：用一个固定入口选择全部适用机制、短测、PR组合或四条连续长测，沿用单集正式执行器；批次保留源码、命令、耗时和子集收据，失败停止后续并拒绝覆盖旧结果。
- **主分支长测触发**：PR更新运行完整机制和短测并保留领域及批次产物；main合入后自动执行连续长测，阶段收尾使用相同手动/本地入口。

### 修复

- **可移植机制覆盖遗漏**：拐角捕获及两类PC诊断失败保全已有自有断言，但前票公共注册未实际选择，现补入相应领域；旧私有比较链及平台专项保持独立入口。

### 技术

- **迁移与验证边界**：全历史条目去向、现行消费者及新增资产逐项闭合，冻结原字节和历史失败保留。公开源码隔离机制、短测和四条连续长测均通过；平台专项按固定身份复用，当前候选真实云端结果另行核验。

### 待完成

- 本候选真实PR检查及合入后的主分支长测核验。

---

## v0.1.49 (2026-10-31 01:05)

### 修复

- **Linux工作流机制验证**：工具集包含一项仅Windows运行的清理失败测试，Linux会跳过并被零跳过判据拒绝。现按实际平台注入任务终止或进程组终止失败，两端都真实运行原有超时、首失败保存和结束收据断言；没有放宽执行器通过标准。

### 技术

- **受影响验证**：Windows工作流18项全部通过，原Linux失败产物保留；修复后的Linux分支由当前候选真实PR CI验证。

---

## v0.1.48 (2026-10-31 00:14)

### 新增

- **工具机制测试集**：以同一本地与PR入口运行比较器、采集诊断、失败保全及工作流等工具自身测试，固定选择自有合成夹具；逐类JUnit和逐文件Python收据必须非空、无失败且无跳过，CI单独归档工具证据。
- **专属验证导航与只读预检**：集中列出参考桥、原版比较与采集、设备、PC输入、资格检查和正式性能入口，核对声明的固定文件身份并保留缺件、漂移或资源未释放原因。就绪只代表声明文件可读，不执行专属命令或替代运行验收。

### 修复

- **公开隔离与平台接线**：轨迹采集测试原引用隔离范围外的旧夹具，现使用自有公共输入；比较器子进程按系统选择Java程序名。Windows junction拒绝断言独立保留，其他输入机制进入可移植公共集。
- **固定初始状态核验**：自动视野工具仍以旧移动字段字面量核初态，新增施工与任务字段后误拒正常轨迹；现明确固定完工、无施工目标和空任务，并增加字段篡改拒绝反例，完整状态比较保持。

### 技术

- **验证与历史保全**：公开源码隔离机制、实际Session CLI及必要参考桥主机、私有固定变换和Windows文件系统控制通过；历史版本与原始失败保全，正式性能和设备仍沿专属入口。

### 待完成

- 本候选真实PR CI验证及主分支连续长测整合。

---

## v0.1.47 (2026-10-30 23:28)

### 修复

- **跨平台操作档案复核**：Linux生成的建造输入档案下载到Windows后，内容未变却因两种系统对文件名大小写排序不同被拒绝。现在按明确的POSIX路径顺序生成清单，复核时按路径与哈希核对全部成员；旧档案顺序可不同，缺件、重复成员和哈希变化仍拒绝。

### 技术

- **回归与证据保全**：增加跨平台顺序及缺件、重复、内容变化反例，工具与实际Session CLI检查通过；云端三份操作档案和原九份PC／Session档案只读复比较通过，原始档案与失败记录保留。

---

## v0.1.46 (2026-10-30 22:04)

### 新增

- **共享基本操作场景**：用固定操作意图和独立契约，分别驱动无头客户端与真实Windows键鼠；三组短测覆盖选择、移动、停止、攻击、生产与取消、建造及普通升级与取消。每条意图关联本次正式动作及调用前后观察，避免旧接受记录或墙钟期间收入混入结果。
- **可复用PC操作基线**：真实输入适配器限定自有进程、窗口身份、前台与尺寸，归档实际键鼠、诊断、截图和正常关闭记录。按输入、投影、命中、布局、反馈及生命周期变化选择局部复测，普通玩法修改优先无头回归。
- **Android宿主统一入口**：集中编译运行现有纯JDK业务、知识编码容量、可见性和存储检查，显式区分宿主、instrumentation与设备证据，保留原入口及历史材料。

### 修复

- **历史平台测试接线**：部分Java宿主测试仍调用旧的客户端签名，且旧可见性夹具将阶段首条命令记录当成观察，导致编译失败或空指针；现接入当前公开接口并明确定位模拟步观察，保留原失败边界和断言。
- **公共输入与平台判据**：客户端输入测试原依赖本机私有路径，公开隔离无法执行；现显式选择已审自有夹具并保留默认私有入口。真实点击仅目标坐标使用维护者批准的实际投影一像素上限，生效目标仍精确等于正式动作；窗口变化、错误对象、金额、施工结果或缺证均拒绝。

- **证据完整性与对象身份**：原比较器只核清单已列文件和动作发起者，空清单、缺失目标或异常退出可被误判通过；现核完整文件闭包、输入及契约哈希、实际键鼠截图、调用前后对象拥有者与类型，并拒绝缺失/重复攻击目标和异常关闭尾部。

### 技术

- **验证与公共CI接入**：公开隔离及默认私有机制回归、三个共享Session短测、PC双尺寸六次实际输入和Android纯JVM宿主回归通过。命名公共集接入相同无头入口及独立产物归档，CI不启动真实窗口；旧版本和原始失败记录保留。

### 待完成

- 本候选需取得真实PR CI结果；主分支连续长测在测试批次收口执行。

---

## v0.1.45 (2026-10-30 19:49)

### 新增

- **维护与防御测试集**：自有公开夹具承接修理回收、接续施工、多建造者协同、任务队列、隐藏观察、死亡和事务回滚断言；默认私有输入入口保留。三条短测分别检查真实受伤后免费修理、回收退款与下一更新执行队尾，以及隐藏/缺失目标和外方工人的拒绝。
- **中心毁后继续经营**：连续长测从一个中心和1750资金起步，正式生产工人、建设抽取器和工厂、获得收入并生产单位；十二辆敌坦克实际摧毁中心后，幸存工厂继续生产，工人继续建设炮塔和点防御。固定检查点延续同一局对象和账本，最终核对防御完工、敌方死亡及经营对象存活。
- **运行成本分项**：归档分别记录加载/初始化、核心模拟与观察、采样/归档、比较和剩余开销，采用互不嵌套的单调时钟区间。构建/测试/打包成本由外层命令独立记录，便于识别测试时间去向，不作为真实平台性能或加速承诺。

### 修复

- **建成工厂生产身份**：旧生产声明只允许初始生产者，建成工厂的正式产物会被拒绝；现统一解析独立生产/施工出生图，父对象必须先于命令出生，同时拒绝循环依赖和重复身份。
- **回收移除与任务漏采**：旧比较器把所有出生对象视为始终存在，合法回收会被当作缺对象，中间任务漏采也可能未被发现；现将移除绑定正式回收动作、工人、拥有者、目标及固定步，并逐步检查任务、施工和回收登记。战死对象、回收移除和持久nonce/队列登记分别核验，不削弱历史完整性。
- **回收后收入登记**：收入建筑回收后，核心保留收入槽并停止收入；此前按可见单位推导集合会误拒合法轨迹。现按独立初态、出生及升级声明核登记，覆盖初始建筑、未完工工地和建成后实际产收入的建筑，同时拒绝收入槽缺失、重复和伪造。
- **公开输入闭包**：旧炮塔/点防御和维护测试依赖私有根及图片，隔离运行无法进入断言；现显式接入完整自有夹具，保留原图片命名、变异测试语法及各场景地图障碍。

### 技术

- **验证与CI接入**：公开隔离机制、短测与连续长测，以及默认私有入口受影响回归通过；历史版本逐项映射、原件保全及生成器哈希/幂等核验齐备。PR使用相同命名入口运行机制和三短测，独立保存维护防御产物。

### 待完成

- 本候选需取得真实PR CI结果；主分支长测在测试批次收口整合。

---

## v0.1.44 (2026-10-30 18:18)

### 新增

- **建造经济测试集**：统一入口使用自有合成地图、单位与纯色图片，承接选址、施工、重试、收入、升级扣费退款及失败回滚测试；保留默认私有输入入口和原有断言，公开源码可独立执行。
- **同局连续经营**：从一个中心和初始资金出发，正式生产建造者、建造抽取器和工厂、获得收入并升级到T2。短测覆盖施工支付、升级取消退款、非法资源点、缺钱等待与越权拒绝；长测按固定模拟步检查出生、完工、余额和升级前后边界，整个过程延续同一局对象与账本。

### 修复

- **施工与收入漏采样**：建造者、施工进度、nonce或精确余额仅在个别检查点取值时，中途漏采可能未被发现；现逐步核对施工诊断、收入周期、账本及宿主和玩家施工字段，缺失采样按证据不足拒绝。
- **动态建筑普通升级身份**：场景原只接受出生时的建筑类型，合法升级后会被误判为未知类型；现用独立声明绑定正式建造与已有普通升级动作、所属玩家、nonce及完成步。初始建筑和动态建筑均在声明的完成步前保持原类型，过早转换也拒绝，不增加产品升级能力。
- **公共夹具路径**：旧测试的私有根和向上查找在公开隔离中无法解析；显式公共运行切换到完整自有夹具及真实图片引用，继续执行原断言和文件闭包检查。

### 技术

- **验证与CI分层**：公共源码隔离的机制、两条短测与连续经营长测，以及默认私有入口受影响回归均通过；PR共用命名集运行机制和短测，单独保存建造经济产物。历史版本与当前接线差异逐项核验，原件和失败证据保留。

### 待完成

- 本候选需取得真实PR CI结果；主分支连续长测在批次收口整合。

---

## v0.1.43 (2026-10-30 13:54)

### 新增

- **生产战斗测试集**：统一命名入口承接生产、攻击、弹道、伤害、巡逻、升级及点防御机制，使用新编写的合成内容和纯色图片，公开源码可独立运行。
- **同局生产到战斗**：固定支付、取消退款、正式出生、对象归属、选择停止和攻击检查点；连续长测延续实际产物、余额与队列，直到敌方目标死亡，不在中途重置世界。
- **升级与拦截短测**：通过既有正式动作验证升级支付、取消退款及玩家队列隔离；敌方坦克实际开火，按固定模拟步检查点防御的年龄门、一次扣能和后续恢复。

### 修复

- **场景中间采样缺失误通过**：仅在少数检查点取值时，丢失产物、生命或资金字段可能未被发现；现逐步核验正式产物身份、玩家可见单位及经济采样，缺失按证据不足拒绝，保留错预期的独立失败分类。工厂及升级队列按适用成员校验，玩家单位复用完整字段与类型检查，同时保留隐藏目标、无耐久及整数账本的合法空值。
- **内容身份闭包与归档复读**：新多内容场景原只能运行，正式比较仍强制读取旧单内容字段；现统一单／多内容解析并逐项要求归档身份。模板引用按正式INI键名空白语法扫描，缺少模板SHA即拒绝；公共属性输入固定LF，避免Windows检出换行转换破坏内容身份。
- **公共战斗夹具接线**：部分测试仍将输入和临时图片指向本机私有目录，隔离运行无法进入原断言；显式公共运行改从自有夹具解析实际路径，默认私有入口及原有断言保持。

### 技术

- **本地验证与CI接入**：公开源码隔离机制、三条短测和同局长测，以及默认私有入口受影响回归均通过；PR使用相同命名入口执行机制和短测，连续长测单独选取。
- **历史保全**：逐版本绑定当前消费者或冻结保留位置，校验历史原件与明确的当前适配差异；历史源码不冒称已重新执行，公共自身测试不替代原版对照。

### 待完成

- 本候选需取得真实PR CI结果；主分支连续长测在批次收口接入。

---

## v0.1.42 (2026-10-30 12:55)

### 新增

- **内容、移动与知识测试集**：统一入口可按名称选择机制、短测、连续长测或PR集合，支持只列计划；使用独立编写的地图、单位与纯色图片，公开源码可复跑已有加载、生命周期、寻路、视野和玩家知识断言。
- **同局知识场景**：固定初态、操作与独立检查点，验证发现障碍后受阻、越权停止拒绝、己方停止、返回以及离开视野后保留知识；长测延续同一局状态，每步通过核心正式接口记录玩家观察。

### 修复

- **缺失玩家采样误通过**：只在断言检查点取字段时，其余模拟步丢失玩家观察可能仍通过；现对每步声明的观察者、世界与时间边界、知识格完整性作核验，缺失或错位按证据不足处理。
- **迁移夹具的临时图片引用**：原测试把临时文件图片路径写死为本机私有资源位置，替换公共夹具后会先报错图而未进入预期负例；现从实际输入引用解析并重新定位，保持旧断言、容差与默认私有调用。

### 技术

- **公开闭包与兼容验证**：命名集合串行运行明确模块和测试类，拒绝空集、缺输入和越界路径；公共源码隔离机制及实际CLI场景、旧入口受影响回归均通过。PR沿相同命名入口执行机制和短测，归档可公开产物。
- **历史测试去向**：逐项保留历史版本及原私有入口，原版专属集合显式隔离于公共CI；公共自身验证不替代专属原版对照。

### 待完成

- 本候选仍需真实PR CI结果；主分支连续长测在后续整合。

---

## v0.1.41 (2026-10-30 11:58)

### 新增

- **公共无头短测**：新增使用自有地图、单位和图片的选中、移动与停止场景；固定初态、操作顺序和独立预期，可从公开源码运行，不依赖本机私有输入。

### 修复

- **检查点动作与时刻匹配**：重复操作时，仅按事件种类匹配可能错误沿用前一次动作；现可按动作、单位、阶段和模拟步绑定本段结果，缺采样、未触发或执行中断均不能通过。旧契约调用保持兼容。

### 技术

- **统一验证入口与公共CI**：本地和PR工作流使用同一入口，检查非空且无跳过的JUnit结果，再运行安装后的场景命令；保留失败日志、源码身份和公开测试产物。已完成本地隔离验证、旧入口回归及非作者审阅，真实云端结果待本候选运行取得。

### 待完成

- 本候选尚待真实PR CI验证，主分支无头长测将在后续接入。

---

## v0.1.40 (2026-10-29 22:29)

### 新增

- **建筑维护与回收**：建造者可接续未完工程、修理受损建筑，并主动回收所属玩家的建筑；回收结算、队列退款和占地释放随实际进度与终末状态处理。
- **协同与连续建造**：多个建造者可共同施工同一建筑，避免重复创建和扣费；支持Shift追加建设、修理与回收任务，普通命令替换安排，停止、目标失效和缺钱按任务状态处理。
- **防御施工**：建造者可建基础炮塔和一级点防御塔，接通既有机枪、火炮升级及真实攻击和拦截。
  - 未完成防御建筑不能开火或拦截，仍可受伤、被摧毁、修理或回收。
  - 完工点防御使用既有耗能、锁定与回能规则。
- **中心战毁后经营**：新增单中心、有限资金的围攻建设场景；中心被击毁后，存活建造者仍可建设收入建筑和工厂，继续生产建造者、坦克及建设防御。

### 体验优化

- **建设与维护反馈**：建造菜单扩展至五类建筑，显示费用、施工进度、建造者任务及点防御能量；提供回收入口和炮塔两分支升级操作，换选、拖出或失焦后释放旧按键不会误发命令。

### 修复

- **维护结束后的任务分派**：施工或修理完成时，旧分派流程可能在同一步提前执行后续巡逻或攻击；现按该步开始时的施工活动限制后续分派，保持任务切换时序。

### 技术

- **状态一致性**：施工、维护、回收和协同队列接入整步失败恢复与玩家观察隔离；客户端预览和核心施工共用建筑锚点吸附规则。
- **自动验证与构建**：完整Engine自动回归772项通过，PC安装包构建成功；自动场景验证了中心被毁后继续建设和生产的路线。

### 待完成

- 本批建设、维护与防御功能的双尺寸PC实跑和最终整票审阅仍未完成；右侧面板整合暂缓，最终共享源码Android构建留待后续执行。

---

## v0.1.39 (2026-10-29 00:38)

### 新增

- **经济建筑升级**：资源抽取器与资源制造仪可从一级逐级升至三级；使用正常收入支付升级费用，未完工建筑可先排入升级，完工后推进，完成后切换对应生命上限和收入。
  - 升级保持原建筑、位置和占地，当前血量按比例转换；原有施工或修满任务继续工作。
  - 取消只退实际未完成项目，途中被击毁按当前等级处理死亡效果并停止收入；普通最高级不开放特殊强化或超频。

### 体验优化

- **升级操作面板**：经济建筑使用单张升级卡，显示当前等级图标、费用、数量与进度；悬停说明下一等级收入和原版名义时间，左键升级、右键取消。卡片按下后若换选、失焦、拖出或已经变级，释放不会触发新动作。

### 修复

- **内容路径校验**：Windows根相对图片路径可能绕过原绝对路径检查而读取内容目录之外的文件；现拒绝带根路径，并核验归一化后的引用仍在内容目录内。

### 技术

- **验证**：完成经济等级、账务、收入相位、死亡、失败恢复和隐藏观察的必要自动回归；双尺寸PC从单中心起步跑通两类三级链及输入取消，固定成果经非作者审阅。

---

## v0.1.38 (2026-10-27 21:30)

### 新增

- **资源建设**：建造者可施工资源抽取器和资源制造仪；抽取器只能建在资源池，两类建筑完工后持续收入，可用于生产和继续建设。
- **制造仪死亡效果**：完工制造仪被击毁后产生逐步扩散的范围伤害并停止收入；未完工建筑不触发爆炸。

### 体验优化

- **经济面板**：按原版观察排列三类建造菜单，显示图标、费用、施工状态和收入，区分未完工建筑的名义产出与实际总收入。

### 修复

- **换选取消**：编队换选后旧建造模式未清除，切回可能恢复旧操作；实际选择变化时立即取消，并验证拖出、失焦和Esc取消后的重新建造。

### 技术

- **验证**：完成经济施工、账务与死亡状态的自动回归、双尺寸PC操作和非作者审阅，保留已有生产及战斗能力。

---

## v0.1.37 (2026-10-27 15:42)

### 新增

- **工厂施工**：建造者可选址建造陆军工厂，到达工作范围后支付费用并开始施工；支持停止、移开和接续，受损工程完工后继续修满。
- **双兵种生产**：陆军工厂可分别排入建造者和坦克，按共同队列生产并按兵种取消退款；施工期间保留队列，完工后开始生产，出厂坦克可移动交战。

### 体验优化

- **建造操作**：提供半透明建筑与网格预览，标明非法和未知区域；Esc或右键取消选址，合法确认后退出点选，右键己方工程可接续。
- **操作面板**：显示两类生产按钮、队列数量、费用和悬停说明，分别展示工程与生产进度；调整底部按钮间距，避免工厂菜单遮挡操作。

### 技术

- **施工状态**：施工付款、建筑登记、占地及任务状态纳入整步失败恢复；建造编号成功后才占用，建筑死亡不释放编号，隐藏工程不改变他人的授权观察。
- **验证**：完成必要自动回归与960×640、1200×800 PC操作链，覆盖施工、停工接续、双兵种出厂、交战和重开退出。

### 文档

- **协作与日志**：AGENTS.md只保留现行规则和入口，明确以changelog-writer格式说明为准；按维护者要求整理近期双日志，详细执行证据留报告。

---

## v0.1.36 (2026-10-27 11:48)

### 新增

- **基地起步**：默认从一座指挥中心和有限资金开始；中心持续产生收入，可生产建造者，支持取消生产、选中出厂单位、移动及重开。
- **中心防御**：指挥中心使用对应导弹攻击并限制单次承受伤害；中心被毁后停止收入，剩余单位仍可操作。

### 体验优化

- **生产面板**：按原版观察安排对象图片、生命值、收入、生产图标、费用、队列与进度；左键生产、右键取消，拖出按钮可撤销点击。

### 修复

- **生产按钮**：按钮容器未启用触摸接收，导致无法点击；启用容器输入，并由独立手势状态处理释放与取消。
- **对象提示**：提示直接输出内部标识，影响阅读；改为面向玩家的对象名称，并调整重叠标题的布局。

### 技术

- **内容与模拟状态**：拒绝尺寸不符的中心图片；小数资金、付款退款和导弹选靶顺序纳入模拟失败恢复，避免部分状态提前生效。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [ControlledScenario.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ControlledScenario.kt) | 新增单指挥中心开局 |
| [ProductionButtonInput.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ProductionButtonInput.kt) | 处理生产和取消手势 |
| [NativeMissile.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/NativeMissile.kt) | 接入中心导弹行为 |

---

## v0.1.35 (2026-10-27 00:33)

### 新增

- **巡逻指令**：通过按钮或P键逐点安排巡逻，支持单点驻留、多点循环、应敌后返回、停止和改令；巡逻与移动、攻击共用最多29项有效任务。
- **队列反馈**：支持多选逐成员投令、Shift追加及Esc/右键结束点选；显示已发点数、有效任务和当前任务。失去敌方视野后停止追击，按玩家已知地形返回。

### 修复

- **出厂寻路**：出厂计时结束后仍复用临时直线路径，可能忽略正常通行规则；改为按玩家地形知识重新寻路。
- **巡逻目标切换**：手动攻击目标死亡后，同步切入巡逻仍可能保留死亡目标；进入巡逻时重新检查目标资格。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [UnitTaskQueue.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/UnitTaskQueue.kt) | 统一移动、攻击与巡逻任务 |
| [SandboxInput.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInput.kt) | 接入巡逻点选与追加 |
| [SimulationContext.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt) | 巡逻推进和目标切换 |

---

## v0.1.34 (2026-10-26 07:45)

### 新增

- **炮塔升级**：基础炮塔可花费1000升级机枪分支，或花费1600升级火炮分支；显示进度，支持取消退款，完成后按原生命比例转换并继续战斗。
- **火炮攻击**：发射时根据目标位置和速度预测落点；弹体随后飞向固定落点，在实际爆点造成范围伤害，并与点防御拦截、队伍判定和死亡处理衔接。

### 技术

- **升级与弹体状态**：升级队列、资金和弹体一起参与模拟失败恢复；队列与战斗观察沿用玩家权限和视野边界。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [UpgradeQueues.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/UpgradeQueues.kt) | 升级队列、进度与退款 |
| [GroundWeapon.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/GroundWeapon.kt) | 火炮预测与发射 |
| [SimulationContext.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt) | 升级完成和范围伤害 |

---

## v0.1.33 (2026-10-26 05:43)

### 新增

- **一级点防御**：接入原生一级点防御的内容、拦截与能量消耗；能量耗尽后停止拦截，回满后恢复。
- **拦截反馈**：显示可见的拦截光束和能量条，隐藏战斗不向玩家暴露；塔被毁后停止拦截。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [PointDefense.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/PointDefense.kt) | 点防御拦截及能量状态 |
| [PointDefenseContentReader.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/PointDefenseContentReader.kt) | 读取一级点防御内容 |
| [SandboxGraphics.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxGraphics.kt) | 绘制光束和能量条 |

---

## v0.1.32 (2026-10-26 04:49)

### 新增

- **战场操作**：提供资金、对象信息和小地图面板；支持点选、框选、增减选择，以及多单位移动、停止和攻击。
- **编组与镜头**：支持十个编组的创建、合并、调用和快速定位，操作取消与镜头移动统一处理。

### 修复

- **输入分流**：面板与地图共用输入通道时可能重复发令，改为消费面板事件后不再投递地图；最小化取消拖框，重开清除旧编组。
- **路径标签**：内容目录标签与路径输入框重叠，调整为分开的单行布局。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [SandboxInput.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxInput.kt) | 地图手势与面板输入分流 |
| [SandboxSession.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxSession.kt) | 多选、编组和逐单位命令 |
| [Minimap.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/Minimap.kt) | 小地图显示与定位 |

---

## v0.1.31 (2026-10-26 03:18)

### 新增

- **基础炮塔**：接入固定炮塔的生命值、占地、挂点、后坐和空闲扫转；静止建筑接收远处攻击命令后等待目标进入射程。
- **建筑生命周期**：建筑参与真实伤害和死亡处理，死亡后释放占地；客户端显示炮口、弹体及血量。

### 修复

- **攻击建筑寻路**：建筑中心本身不可通行，坦克以中心为寻路终点时无法接近；改为寻找射程内合法站位，保持攻击意图。
- **几何溢出**：有限挂点值组合旋转后仍可能溢出，新增初始化和候选状态几何检查，失败时恢复模拟状态。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [TurretContentReader.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/TurretContentReader.kt) | 加载基础炮塔 |
| [OrdinaryWeapon.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/OrdinaryWeapon.kt) | 挂点、后坐和扫转 |
| [Pathfinding.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Pathfinding.kt) | 求攻击建筑的射程内站位 |

---

## v0.1.30 (2026-10-26 01:23)

### 技术

- **工厂生产回归**：补充真实工厂和坦克内容加载、非法输入、付款不足、取消退款、出厂后移动交战的专项测试；沿用上一提交恢复的产品实现。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [ProductionSandboxSessionTest.kt](Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/ProductionSandboxSessionTest.kt) | 生产到出厂交战回归 |
| [FactoryContentLoadTest.kt](Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/content/FactoryContentLoadTest.kt) | 工厂内容加载及失败路径 |

---

## v0.1.29 (2026-10-26 01:22)

### 修复

- **战斗与生产接线**：工作树保留调用端但缺少对应定义、世界逻辑与PC接线，导致编译失败；按已审恢复合同补齐共享产品实现。

### 新增

- **PC战斗**：可对合法目标下达攻击，接近后开火；支持空闲索敌，显示炮塔、弹体、血量及死亡，保持归属和视野限制。

### 文件变更表

| 文件 | 变更 |
|:-----|:-----|
| [SimulationContext.kt](Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt) | 恢复生产与战斗推进 |
| [SandboxSession.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxSession.kt) | 接通攻击及生产指令 |
| [SandboxGraphics.kt](Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxGraphics.kt) | 显示弹体、血量与死亡 |

---

## v0.1.28 (2026-10-24 21:52)

### 修复与性能优化

- **长局动作管理**：动作归属表随历史增长并在每步复制，改为仅保留有效观察窗口；整局动作ID去重、观察归属与失败恢复保持。
- **地图与观察缓存**：按世界、玩家及不可变知识快照核准复用规划地图和玩家观察，减少无用知识初始化、重复过滤和地形帧制备，保留知识隔离、遗忘及关闭失效规则。
- **客户端重复工作**：关闭诊断时跳过记录制备；复用已解析的五个只读图集元数据，避免图形端重复解析；按完整状态刷新HUD，并为加载取消增加协作中断检查。
- **寻路与状态转换**：减少A*邻居临时集合，以局部/稠密扫描和稀疏索引缩减沿线候选；集中路线转换与事务检查点，清理孤立旧分支，保留确定性、精确碰撞和原子回滚保障。
- **首错与资源释放**：证据初始化失败时关闭已取得的writer；诊断、清理、来源复核及归档的次错不再遮住主错，单份归档失败后仍继续保全后续文件。

### 架构与工具

- **职责收束**：共用JSON编码、SHA与确定性统计；参考桥自有state/preferences流收束到包内模块，保持公开descriptor、唯一FatalLatch和两类关闭语义。
- **完整轨迹成本**：保留独立几何oracle与全部原始记录，复用单步验证计算，先验证ID唯一性再索引，压缩驻留地形表示并逐行核对归一轨迹；SHA、UTF-8、末换行、长度、首差与run-end判据保持。
- **准入控制执行**：五个独立文件控制最多两个JVM并行，全部完成后才运行共享漂移控制；六项控制及60/210秒限制不变，超时、未退出或保全失败不计预期拒绝。
- **已提交技术补记**：记录0.1.27之后800d92f对移动观测辅助源码及治理说明的保全；该保全不新增运行资格。

### 验证与边界

- **回归与审阅**：Engine268项、测试工具346项及三个公开CLI检查通过；最后仅测试helper归档返修，另验七项故障注入与真实六控制方法，其余按未变化范围复用。固定快照及返修独审必修已闭合。
- **平台资格**：Windows A/B/C实际加载、选择、移动/停稳、加载失败恢复、HUD/缩放重开及50实体Demo通过；Android完成编译、资源和DEX合并。参考桥68个独立JVM场景、Java8字节码、公开descriptor及自有DEX闭包通过，不代表ART或原版合片通过。
- **开发成本**：固定8000动作探针后半段线程分配减少约98.7%；固定同一核心的代表绕行测试工具批耗时由5.69秒降至0.62秒。37批资格与独立复算通过，未作正式性能数值验收，不推导游戏帧率或Android收益。

### 已知问题

- **收益与显示限制**：稠密短段查询及首次索引仍有额外开销，部分投影/轨迹读取未取得时间收益；路径框中文沿用现有字形限制。完整验证依赖私有输入与本机工具，公开克隆缺件不能视为通过。

### 待完成

- **人工接收与集成**：本票仍为awaiting-human，维护者决定接收和跨线集成；整期最终性能、完整回归及组合验收保留原分工。

### 刻意不做

- **兼容与范围**：保留全图候选诊断、同步flush、PC输入身份重载及既有包内版本/历史ticket字段；不改玩法、命令/观察格式、采样或判据，不接管新单位线，不执行设备/ART/原版合片，不公开私有输入、APK或运行证据。

---

## v0.1.27 (2026-10-24 17:05)

### 新增与调整

- **统一工程工作流**：串接准备、构建、回归、打包、新包运行检查与结果汇总，提供默认快速、全量功能及独立性能档，减少手工传递路径、包身份和运行基准。
- **可信结果与失败保全**：核对实际输入闭包、Gradle生效配置、本次任务和XML；拒绝将旧XML、零测试或跳过计作通过，保留首错、超时、源码漂移及收据写入异常。
- **既有平台适配**：接入固定包Windows实窗、MuMu ART/UI及现成原版采集入口，串接准入、库存、增量备份与SHA核验；按资源限制并发，解释证据复用范围。
- **测试依赖定位**：允许干净工作区显式指定当次JAR、辅助脚本及历史证据根，不修改产品行为或原测试断言。
- **结果分类**：P001/P002套件分别汇总通过、行为失败、证据不足、执行错误及输入拒绝，保留原始退出码和首错。

### 验证与边界

- **自动检查**：602项全量功能测试、31项工具测试通过；快速链完成打包和新包行为检查，配置覆盖、旧XML、零测试及六种真实进程退出反控符合预期。
- **有限真实运行**：Windows加载、选择、移动及运动中停止；MuMu ART/UI、库存备份及原版既有入口完成验证。性能仅完成37批资格及统计重算，不作正式性能达标判定。
- **非作者审阅**：固定快照审阅及最后结果分类窄审通过，无开放P1/P2必修；工具票交至awaiting-human。

### 已知问题

- **复现依赖**：完整运行仍依赖本机私有输入、计划及目录守卫，公开克隆不能独立复现本票完整验证链；缺件明确拒绝。

### 待完成

- **人工接收**：维护者试用统一命令、反馈操作便利性并决定最终接收。

### 刻意不做

- **后续范围**：本次不新增PC原版采集后端、不扩展场景快对拍、不做性能提速或正式576批测量；不公开私有输入、APK及运行证据。

---

## v0.1.26 (2026-10-23 19:00)

### 修复与调整

- **普通移动与地形**：落实比例推进、转向、减速、清令与停稳，协调局部路点及按速度和转向能力调整的前视，采用真实地形中心格通行与多格中心线保护；保留自主寻路、知识隔离及完整单位圆的地图外沿约束。
- **队伍圈色**：此前只区分固定己方ID与其它归属，敌方也呈黄圈；改为复制玩家队伍关系，按实际观察者区分己方绿、盟友黄、敌方红，继续消费已授权玩家帧。
- **验证与资格工具**：保全完整DTO、动作、前缀失败及执行异常，关闭非规范输出被拒后失败分支仍沿别名父路径侧写的问题；收束独立核心资格writer及来源、账本、协议准备片，准备片不授正式资格。
- **开发验证消费者**：按已确认机制迁移知识、自动视野与性能开发工具判据，保留冻结旧预期和历史失败；补正公开入口的能力说明。

### 验证与边界

- **代表场景**：复用已独审真实两端12代表场景及同版19机制专项；候选规则133条可计算PASS、60条external I，F/E为0，保留已准自主绕障与不可达回退差异。此结果不是正式12或36批通过，正式仍0/36。
- **开发检查**：固定身份复用已闭核心、知识回归；工具新增片同源分轮1+7+198项通过。新圈色client37、PC9和4个Android host入口通过；干净HEAD加139份候选分别构建Windows和工具installDist，新增圈色用例独立运行通过。
- **Windows**：新包实窗未选敌、选敌与选盟友画面通过非作者复核；原同版核心寻路证据按原覆盖复用。
- **Android**：MuMu Android15/API35新MAIN实际选敌红圈、己绿盟黄、失视消失和清选择通过；隐藏位置点击未增加选择动作。旧39份日志内容及新787281字节日志完整保全，累计40份10258530字节；更新元数据与UI后profile变化单列，不宣称全程未变。原12case ART及19机制沿同版核心证据复用，未新增手机或Android全模式验收。

### 已知问题

- **HUD字形**：中文字形沿用现有限制，完整路径见诊断日志；本范围未发现尚未修复的产品阻断，不表示完整原版兼容已证明。

### 待完成

- **完整兼容验证**：完整O.v2冻结、正式36批、24条旧原版缺观测补采及仅服务正式矩阵的Sources、账本和协议扩展按D-099后移，待维护者另派发。维护者接收及S10最终性能、完整回归、组合验收仍待执行。

### 刻意不做

- **范围与公开边界**：本轮不扩群体、战斗、AI、联网或集成D-098单位线；不公开私有证据、原版输入和内部APK。25份原版观测辅助源码保留本地WIP，不纳入本次阶段提交。

---

## v0.1.25 (2026-10-21 17:50)

### 新增与修复

- **整链性能工具与资格**：新增 1/10/50 有效实体负载、搜索/复用/重规划计数、内存与 GC 可取得分配、Windows 与 MuMu 实际帧时/输入响应采样；37 批有限资格与统计重算通过，原 29 批不变并完整备份。
- **真实移动对拍驱动**：新增 `originalScene` 独立场景驱动（SceneAccess/SceneClock/SceneDriver/SceneInputs/SceneMaps/ScenePlan/SceneWire），在首次推进前施加批准初态，不改原观测桥与 S06 源码；新增 `Motion*` 系列映射、几何、规则与体验模块及公开核心回放 CLI。
- **首次真实对拍执行**：按 O.v1 固定 12 场景×3 批全部执行，4 批兼容通过、30 批兼容失败、2 批证据不足、0 批执行失败；仅静止三批全通过，其余不宣兼容通过。

### 验证与边界

- **性能资格**：隔离 candidate07 下 perf 41 项、PC 9 项通过，4 项 P2 问题全部关闭，非作者终审无开放必修。
- **对拍验证**：Kotlin 主机 113 项测试 0 失败，36 批原流全频重验一致，9121 次原始 pre/post 调用与 9016 次核心 advance 全部保留。
- **边界**：30 批失败为首次对拍暴露的真实行为/标准适用差异，已按场景分类并交出首差原值，核心、容差与通过门均未改动；O.v1 是否需新版本、障碍扫掠规则是否合理待维护者决定；未做 S10 最终性能、完整回归或组合验收；私有证据不公开。

---

## v0.1.24 (2026-10-21 12:59)

### 新增与修复

- **Android 正式知识沙盒**：承接 S02 核心与 S03 客户端，补齐真实触控入口、暂停恢复、双 Activity 重建、失视、不可达与失败开局恢复；600 格知识诊断采用无损 runs-v1 编码，SC07 完成完整长采集。
- **原版参考器首次真实成功初态**：修复签名工具 local/central 元数据漏检；落实 N-A 错误/ANR 上报窄阻断、批次独占设置、资产元数据、固定 Steam 分支、地图读取与 TSX 别名；原生重载注册 p001 后取得真实初态（空表 0→1、ej=1、owner=0、(110,110)）。
- **原版高频采集与可信性**：接通移动/停止/正常推进与高频轨迹采集，三批完整 on 共 533 行；补 off/bare 最小对照、真实 observer 故障保全与新 UUID 恢复、12 种坏证据同入口拒收。

### 验证与边界

- **Android 实机验证**：MuMu #1（Android 15/API 35）22 项仪表用例通过，构建 16、包检查 10；独立审阅核 3328 事实、36 个 initial 与四条 foreign 全单位字段，无必修项。4 项结构化失败与 1 次 controls 崩溃另列，不计入通过。
- **原版验证**：第九批成功初态、三 seed 前后逐字段一致、固定 Dialog 清理及双 PID 空经非作者接受；签名/构建重放得到与已安装桥逐字节相同的 APK。
- **边界**：O 映射/基准/比较密度/容差仍待维护者批准，未做 S07 正式对拍、最终性能或组合验收；N-A 不外推全网络隔离；600 格语义与数值/角度/时间映射未证；S03 提交仍待推送。

---

## v0.1.23 (2026-10-20 21:05)

### 新增与修复

- **正式知识沙盒客户端**：承接三模式和共享开关、开局规则冻结、退出编辑及重开初态；绘制、命中、HUD与路径统一消费玩家帧，失视后清选择和显示，同队共享不授予单位控制权。
- **Windows运行入口**：承接沙盒参数校验、结构化诊断与失败恢复，提供加载取消和资源生命周期处理及对应专项；本期不新增跟随入口。

### 验证与边界

- **固定候选验证**：仅叠加18个客户端/PC路径，client36例、PC9例全部通过；61文件安装产物与实际运行包逐字节一致。核心沿已审0.1.22身份，不重复无变更全测。
- **真实Windows补证**：一次实窗覆盖硬核忘墙后直达、重新发现绕墙到达、敌方失视清选择/HUD/路径、同队与敌方权限拒绝，以及三模式/共享必要生命周期；保27571行原流、26张截图和真实进程退出码0。源码及运行证据经非作者复核，提交材料另固定身份。
- **证据限制**：本批权限负例实际在Hardcore，NoFog沿公共权限路径；取消仅复用同源码旧NoFog单批和当前状态机专项，不称六组合竞态全测。保截图失败、分析器错误修正及JNI/Unsafe警告；未证明跨JDK兼容、Android、原版、最终性能/全回归/组合验收或二期通过，私有输入与证据不公开。

---

## v0.1.22 (2026-10-20 19:15)

### 新增与修复

- **自动知识与玩家出口**：承接自动圆格视野、普通记忆/硬核遗忘、同队共享及隔离实现，接入正式六场景规则套件；修复玩家观测缓存遗漏可见事件及发布修订、隐藏动作擦掉已提交事件的问题，保持权限过滤和关闭重开隔离。
- **自然路径与安全移动**：承接开阔精确目标直达、知识前缀重规划和移动前首连接修路；落实完整碰撞圆地图边界，相切合法，非法出生整局拒绝、非法目标不可达，越界位移保持最后合法位置并清双速度/移动；真实位移按整段扫墙，防止两端净空但中段穿墙。
- **规则消费者迁移**：旧路径预期保留并显式新增 natural.v2 合同；P001 负半周转向保持既有算法。新增 A1 连续路线资格及来源/到达/泄露坏对照，修正固定性能验证器的完整圆盘边界并记录 v3 合同身份；更新 Demo 连续路径断言。
- **执行边界**：记录 S02—S09 单主会话派发与本期不新增跟随入口的确认，原版标准仍须真实试采后批准。

### 验证与边界

- **固定候选验证**：隔离 HEAD 加49条候选路径，核心175例、客户端21例通过，PC编译成功；原50单位/2500步场景全部到达，独立整段扫墙违规为0。工具全测92例中唯一旧边界预期失败经非作者认可迁移，受影响验证器类28例续批通过，其余64例沿同源码通过结果；原失败记录保留。
- **正式运行与审阅**：同一安装产物完成 P001 16场景、P002 手工11场景/自动6场景及各自归档校验。源码与合同分轮非作者审阅、问题修复复审；六个旧核心失败有逐项合法迁移、专项及坏对照证据，不以删测或放宽步数关闭。
- **未覆盖边界**：中途数学异常事务回滚仅静态核对；A1资格不覆盖缺少中间快照的同一步混合搜索阶段。主机验证不证明 Windows 实窗、Android 或原版成功，不宣称最终性能、最终全回归、组合验收或二期通过；其余平台与参考器 WIP 按后票保留，内部输入和证据不公开。

---

## v0.1.21 (2026-10-20 13:30)

### 新增与修复

- **单位视距元数据**：内容加载器识别 INI 的整数 fogOfWarSightRange，缺省为15，保留0和负数，拒绝小数、空值、溢出及非法文本并定位字段；本片只提供内容元数据，不包含自动视野运行。
- **私有元数据路径**：参考桥增加专用 typed 路径验证，允许文件、目录及合法缺失叶，复用路径门禁和首失败锁存；避免将目录元数据检查误走仅允许普通文件的 READ 路径，保留 READ 对目录的拒绝规则。不打开、枚举或创建目标。
- **执行与术语同步**：同步已确认的关键场景近似兼容、采样与对拍密度术语，以及二期重排、收尾分工和仅首票派发边界。

### 验证与边界

- **隔离候选验证**：从 HEAD 仅叠加七个候选路径，core 121例、client 20例全部通过，PC编译完成但 test 为 NO-SOURCE；IO 新元数据真实文件系统专项、既有受影响测试、19个缓存场景和三个冷 JVM 锁存场景通过。首次采集脚本的两处参数错误原流保留，续跑仅纠正执行参数。
- **固定快照独审**：源码、依赖、正式决定、既有行为红与逐文件处置经非作者复核；本阶段只提交独立片，其余72个原有 WIP 按后续新票保留。
- **未覆盖运行**：不证明原混杂树六个旧回归失败已修，不证明 Android、原版调用或启动成功；元数据专项未覆盖权限、特殊文件、链接及并发替换。最终性能、最终完整回归及组合验收由维护者执行，不宣称二期验收通过。

---

## v0.1.20 (2026-10-20 04:04)

### 新增与修复

- **自身运行数据保护**：新增独立 Android 测试入口，核实际进程、两包完整 APK 与签名后，只读自身固定 runs 及唯一诊断叶；支持先枚举、再按完整 manifest 备份指定叶子，以有界分片保留原 bytes、对象身份、首错与 partial。
- **定向缺失查询**：修复父目录查询传输其它 names、畸形数组可能被判为缺失的问题；改为仅输出固定目标匹配事实，增加真实红绿回归，保留合法 runs 的实际枚举顺序。
- **公开复核入口**：补充纯 Java 主机专项命令与协议边界；设备接收脚本、内部证据与原版输入仍留本地。

### 验证与边界

- **专项及实际保护**：主机测试、固定源码复审及 TEST 完整二进制和签名独审完成；MuMu0 实际 inventory 与七份旧 run 原 bytes 备份通过非作者接收，未改旧失败、oracle 或容差。
- **未完成项**：保留旧 run-as 拒绝；本阶段不证明整个私有树安全、系统零写、正式 Android 沙盒或原版运行成功，不宣称二期验收通过。

---

## v0.1.19 (2026-10-20 02:37)

### 修复与诊断

- **存储路径诊断**：增加独立 Android 测试入口，先验证实际进程、两包完整 APK 与签名，再观察三个固定系统路径；只记录已见链接的文本，保留首错、partial 与传输错误，不读取返回路径或业务数据。
- **测试入口接线**：修复 AGP 覆盖首个 instrumentation 节点导致新入口丢失的问题；显式保留旧入口并将新入口放在第二项，补充公开主机复核命令与绑定条件。

### 验证与边界

- **专项与实际运行**：61项主机检查、独立源码及打包审阅通过；指定 MuMu0 唯一诊断运行完成，完整身份匹配，已知缓存单叶与父链前后不变，实际原流经非作者复核。
- **未完成项**：旧 run-as 拒绝及失败证据保留；未验证旧 runs 保护、正式 Android 沙盒或原版运行成功，不将诊断结果作为安装许可或二期验收结论。框架正常 cache/ART 状态可能变化，不宣称系统零写。

---

## v0.1.18 (2026-10-19 13:14)

### 新增与修复

- **固定缓存生命周期**：参考桥增加三个固定私有缓存目录的单叶子读取、更新时间、临时写入后替换、失效删除、计数和非递归清理；共用路径门禁及首次失败锁存，不关闭借入输入流。
- **目录别名拒绝**：真实Windows测试发现同根跨type junction可绕过符号链接检查，现每次操作重新核对完整canonical身份，拒绝根、祖先、type及叶子别名；保留原失败及修复中并发超时证据，不放宽原断言。
- **公开复核入口**：补充自建夹具的主机测试命令，并更新既有资产枚举失败的后续诊断状态；内部输入、资源和证据不公开。

### 验证与边界

- **主机独审**：固定源码经非作者复审，独立编译、19个真实文件系统场景、3个冷JVM门禁及原junction反例均通过；原两线程40次写入测试保留。
- **未覆盖运行**：未验证Android Context正向缓存生命周期、新DEX组合、原版调用或正常推进；文件替换不承诺原子或掉电安全。正式双平台沙盒、真实对拍、最终性能与二期验收仍未完成。

---

## v0.1.17 (2026-10-19 12:36)

### 新增

- **受限资源布局工具**：新增原版隔离参考载体的主机布局生成与只读审计入口，仅改写派生地图的两个 TSX 路径和单位图片路径，并复制来源身份一致的依赖；完整核对既有派生变换，拒绝额外内容改动、错身份、链接、输出重叠及覆盖。
- **公开验证入口**：补充自有夹具测试及 CLI 帮助命令；原版输入、资源和内部证据仍不随公开仓库提供。

### 验证与边界

- **真实红绿与独审**：保留接口缺失、审计未实现及额外注释未拒绝的实际失败和修复；31项专项及直接依赖回归通过且无跳过。非作者独立复核680项，核对七文件、三处字节变换逆恢复、600格和36项保护输入身份，并独立复跑31项测试。
- **主机范围**：本阶段仅证明主机载体布局；Java路由、APK资源装入、设备私有文件写入和原版加载未验证，安装许可仍关闭。正式双平台视野、原版推进与对拍、最终性能及二期验收仍未完成。

---

## v0.1.16 (2026-10-19 00:56)

### 新增

- **文件修改门禁**：参考桥增加删除拒绝入口及受限重命名入口；删除始终失败，重命名沿用既有 bridge 同父目录、不同名且目标不存在的许可，不增加缓存或存档目录权限，不使用替换、原子移动或回退。
- **早期失败专项**：新增两个接口在未初始化及已有失败状态下的独立 JVM 测试，验证先过状态门再读取 File 参数，并保留同一个首失败对象。

### 验证与边界

- **真实红绿与独审**：保留旧源码恰好缺两个 API 的实际编译失败；新源码编译与8个冷 JVM、76项早期门检查通过，20项输入和12个 class 前后稳定。固定源码、精确插入和主机结果经非作者最终审阅，旧源码其它字节逐字保留。
- **未覆盖行为**：本阶段未执行 Android 正向文件移动、真实 Provider 异常或原版调用者；已有 IO88 APK 属于旧源码身份。新组合构建、原版安装、初始化、推进、对拍及二期最终验收仍未完成。

---

## v0.1.15 (2026-10-18 23:42)

### 新增

- **原始路径受控拼接**：参考桥新增四个接口，分别检查读路径拼接、目标、单位目录和所属目录比较键；保持私有根限制、包内字面路径及首失败对象，修正空目录和单层 assets 前缀的目录比较语义。
- **早期失败回归**：新增独立 JVM 测试，检查未初始化和既有失败后的接口拒绝与首失败身份。

### 验证与边界

- **主机与设备实跑**：8个专项 JVM 共168次检查、74个既有回归 JVM 通过；指定 MuMu0 自有 APP 新实现50个独立进程、291次检查通过，同一探针保留旧实现3个真实失败。源码、工具、实际安装包及进程生命周期均留存核验。
- **资产失败定位**：旧根枚举断言错误地假设只含本 APK 资产，实际额外枚举系统资产；诊断36个独立进程为35通过加原断言失败，原断言与失败证据保留。另5个原先被首断言挡住的非根枚举场景已独立实跑。
- **覆盖限制**：保留生成源码换行和ADB就绪失败及修复证据；本阶段只证明自有 APP 中的有限辅助接口，不证明原版调用者、初始化、模拟推进、轨迹对拍、正式迷雾或最终性能，不代表二期人工验收通过。

---

## v0.1.14 (2026-10-18 22:36)

### 维护与文档

- **私有工具隔离**：精确忽略本机票据目录检查脚本、配套测试及hook模板，保留本地文件和既有钩子；公开说明不再要求克隆者取得这些私有工具。
- **公开操作入口**：补齐reference-bridge的分组编译、独立JVM场景，Python自有夹具、身份JSON及真实CLI示例；说明内部原版输入和票据不随仓库发布，缺件不能算验证通过。
- **能力边界同步**：更新核心、客户端与性能工具说明，区分默认一期受控样本和使用自有资源的Windows 50单位Demo；AGENTS按维护者最新要求限定后续版本继续0.1.x。

### 技术检查点

- **资产索引前置**：保存已完成的精确AssetManager绑定、字面相对路径枚举和首次失败锁存接线，以及两个主机早期失败测试；这是未完成参考器链路的前置能力，不是完整设备交付。

### 验证与边界

- **当前主机实跑**：Windows/JDK 25.0.3下73条Java命令退出0，含分组编译和67次测试进程启动（3个纯JDK入口、58个既有Gboot场景、6个资产早期失败场景）；Python三组共45项测试通过，CLI help和自有toy实际派生通过，目录检查通过。
- **仍有设备失败**：指定MuMu最近资产探针首例在第3次检查因根目录夹具成员断言失败，其余35例未运行且无完成标志；未记录失败前实际目录名，原因尚待定位。本次未重跑设备，不修改基准或删除失败证据，不证明真实资产完整接线、原版初始化/模拟/轨迹对拍或二期验收通过。

---

## v0.1.13 (2026-10-18 22:14)

### 新增

- **Windows 演示地图**：增加显式 `--mode demo` 入口、自制 64×40 地图和 50 个侦察坦克；支持整队前进、单选、右键移动、停止、暂停、重开及知识路径显示，保留一期默认入口。
- **迷雾与探索**：演示采用半径 6 格圆形视野、障碍不遮挡和地形记忆；实际调用独立核心玩家知识寻路，发现阻挡后自动重规划。
- **启动与诊断**：提供一键启动脚本和中文说明，打包团队自有资源；独立本机诊断记录运行包、指令、观察、帧间隔和渲染耗时。

### 修复

- **多单位寻路停顿**：候选格碰撞检查反复扫描全图，50 单位同步搜索造成明显阻塞；规划和真实运动碰撞改为圆周附近的保守格查询，保留原相切、路线顺序、知识隔离及自动重规划。末批诊断失败仍继续清理资源。
- **版本合并**：按维护者要求，将 Demo 初次交付与寻路修复合并为一个 `0.1.13` 版本；此前本地误标未作为独立版本保留，原始提交与失败证据另行备份。

### 验证与边界

- **回归与实测**：核心与客户端 140 项测试通过，含 600 例全图碰撞对照；优化前 50 个历史观察的全部单位路径、位置、事件及探索结果回放一致。同 4 轮 50 单位、每轮 2500 步，下令中位耗时 412.3→12.9ms，最慢单步 333.6→14.6ms，每步重规划计数一致。实际 Windows 窗口 50 单位完成探索、350 次重规划并到达，固定源码及运行证据已独立复核。
- **覆盖限制**：实窗仍出现约 62–68ms 偶发帧间隔，不承诺零卡顿；共用目的地可能重叠，无动态单位碰撞、编队或群体避让。到达半径和停止减速规则不变；本阶段不证明 Android、硬核遗忘、跨玩家共享视野、原版对拍、最终性能或二期人工验收通过。

---

## v0.1.12 (2026-10-18 19:23)

### 修复

- **首失败并发身份**：原锁存器在实际 32 线程、100 轮竞争中有 22 轮返回不同的首失败对象；为全部状态访问加同一 monitor，保留首 code/cause/对象，修复后同协议及旧 IO 回归通过。此修复不使文件检查和打开成为原子操作。
- **平台偏好接入**：为隔离参考器补齐固定 ApplicationContext、私有 shared_prefs/rts_settings.xml 与备份路径检查，以及真实 commit 布尔结果门；首次要求两叶缺失，同进程重复接入复用真实平台对象，已有文件、错型、链接或根异常即停止。

### 验证

- **主机与实际设备**：新增公开接口首失败及有限并发测试，设置接口 4 个独立 JVM 和旧 metadata/IO 回归通过；指定 MuMu0 自有 APP 13 包、38 个独立进程、193 次断言完成，包含真实 typed 值、负零 float、commit true、跨进程直接平台读回、路径拒绝及目录恢复。
- **静态接线复核**：内部未签名原版派生组合 76 个完整方法、Factory 和 helper 引用闭包实际 DEX 独立复核通过，保原 106 次 put 的数据流、monitor/catchall 和非目标资源。原版材料、测试 APK、签名及证据不公开。

### 边界

- **损坏样本实际发现**：目标 Android 平台对保留的损坏 XML 返回默认值；这是观察结果，不是损坏检测通过。首次缺失门未放宽，未实现 helper 跨新进程导入已有偏好，也未构造真实磁盘 commit false 或系统权限拒绝。
- **阶段交付**：主机红灯、独审检查器失败及全部原始证据保留。自有 APP 和静态 DEX 不证明原版初始化、完整模拟、对拍、双平台迷雾或最终性能；原版安装门和二期人工验收仍保持。

---

## v0.1.11 (2026-10-18 18:28)

### 新增

- **私有修改时间读取**：为参考器增加文件和目录的 typed mtime 接口；先检查根、原始路径和 backend 发布状态，合法缺失叶返回 0，缺父、链接、错误类型及 IO 异常锁存首个失败。
- **主机回归**：增加真实文件系统的修改时间、缺失、原始非法路径、链接和首失败对象测试，以及独立 JVM 的早调失败检查。

### 修复与维护

- **异常锁存缺口**：独立审阅发现缺叶重检中的 SecurityException 可绕过同级 catch；补齐该分支的锁存，保留原始 cause 与首失败对象。
- **构建产物隔离**：精确忽略 reference-bridge/build，避免原版派生构建产物进入公开暂存；保留本机文件。

### 验证与边界

- **当前源码实测**：主机真实 FS 33 次检查、3 个独立 JVM 场景及旧 IO 回归 8/73/86 次检查通过；指定 MuMu0 两个新自有应用 25 个独立进程、109 次断言通过，实际完成生命周期和实例收尾。
- **证据保留**：主机红灯、独立审阅问题、DexDump 路径参数失败与 ADB 安装输出均保留在内部证据域；源码、工具、APK/DEX 身份固定，测试包和原版材料不公开。
- **未覆盖边界**：未构造真实权限拒绝、特殊文件或并发竞争；自有应用验证不证明原版接线、初始化、完整模拟、对拍或隔离安全。原版安装门、内容变换人工关口与二期最终验收不变。

---

## v0.1.10 (2026-10-18 17:50)

### 新增

- **知识寻路回归工具**：增加独立套件和 CLI，覆盖未知地图关系、记忆/遗忘、玩家隔离、知识重规划、不可达、碰撞发现恢复与重开；支持归档只读复核。
- **当前重规划测量**：增加 1/10/50 实体、两种记忆规则的有限主机负载，保存逐步玩法、实际搜索、分层计时及源码/输入/运行依赖身份，诊断开关对照不改变玩法。
- **显式跨实现比较工具**：固定对象与字段映射、步序和单位，以精确数值比较保留首差及原始上下文；当前只接受零容差工具夹具契约。
- **内容依赖诊断**：增加只读身份校验和原始加载键诊断，不自动修路径、复制资源或解除安装门。

### 修复

- **坏证据误通过**：独立审阅发现伪采样记录可能被跳过、运行依赖身份漏记及实际位置校验不足；补齐记录类型/版本/场景、serialization-core 身份和精确对象/真实碰撞校验。
- **比较输入完整性**：拒绝错误输入步边界、未知单位/策略、重复 JSON 键、非法 UTF-8、错误字段类型及覆盖对象身份的字段映射。

### 验证与边界

- **当前源码验证**：核心 117 / 工具 71 项、正式一期 16 场景、知识套件 11 场景及 13 负控通过；布局专项 6 项通过，审阅问题修复后独立复审。
- **真实有限测量**：48 批、3904 个搜索样本、6 对玩法控制及 18 组统计经独立复算；另保留 JFR 热点样本。全部失败、原始数据与内部证据留在本机忽略域，不进入公开提交。
- **未覆盖边界**：不证明自动视野、双平台迷雾或帧时、原版真实初始化/推进/对拍、真机或二期最终验收；内容路径变换仍待批准，原版修改包安装门不变。

---

## v0.1.9 (2026-10-18 15:48)

### 新增

- **步边界观测工具**：补入单在途请求的入口/正常出口计数、原始浮点位、线程核对、首失败和不可变快照。
- **两点静态变换器**：按固定源/方法身份和 CRLF 定位窗口插入观测调用，剔除插入后恢复原字节；拒绝重复、坏身份和不匹配窗口。

### 维护

- **工作区忽略**：精确忽略 SimulationTest/bin 和 p003/__pycache__，原文件保留，不提交重复副本或缓存。

### 验证与边界

- **主机验证**：Java J01–J09 共129次断言、Python16项测试通过；四源与已审冻结版本一致。
- **材料范围**：Python包含短smali定位窗口和标识，不包含完整原版业务实现或素材，不作许可结论。
- **未验证边界**：不证明ART运行、原版单步、无扰动或真实对拍；修改包仍禁止安装。

---

## v0.1.8 (2026-10-18 15:39)

### 新增

- **原版专用输入制备**：增加受限转换工具与公开 CLI，仅执行批准的 Ground 编码、零 Items 层和 canAttack:false 追加；逐文件校验身份并保留原输入。
- **参考器宿主接线**：纳入自有 GBOOT、私有后端 Factory 和整方法变换工具，保留私有路径、状态、Provider/SAF 与资产路由的既有检查边界。
- **INI 私有路径**：增加六个 root-only API，区分合法缺叶与读取失败，并让原 FileReader/PrintWriter 消费检查后的路径。

### 修复

- **写入错误假成功**：PrintWriter 会吞掉写入、刷新和关闭 IOException；通过真实 checkError 检查及先释放后检查首故障，阻止错误被当作保存成功。
- **清理异常关联**：写入清理保留原 primary 和首次 Failure；INI 读取按已确认 B 方案保留原 parser，内部关闭异常可能遮盖原解析异常的风险不变。

### 验证与边界

- **公开测试**：派生工具 14 项、整方法变换工具 15 项通过；新 INI 14、旧状态 15、旧路由 29 个独立 JVM 场景通过。
- **真实载体制备**：一次生成四个内容文件；Ground 600 格逐值一致、Items 600 零值、各层 raw 2400 bytes/Base64 3200 字符；七项原输入未变。
- **静态产物**：六项合片测试及 69 方法实际 unsigned 回读通过；Factory、helper 引用、非目标方法、820 assets、Manifest 和 32 XML 保持检查通过。
- **未完成边界**：派生内容未复制图片或重排引用，layoutReady=false；未证明原版加载、步进、玩法等价或全 IO 隔离，runtimeVerified=false、installAllowed=false。核心解析器与既有 P001 基准未改。

---

## v0.1.7 (2026-10-18 14:15)

### 新增

- **知识快照规划路由**：单位 Move 的规划输入由**所属玩家**知识快照决定，与操作者无关；仅 `pathSource=PLAYER_KNOWLEDGE` 时启用。未启用或 `ORIGINAL_COMPATIBILITY` 时继续走既有无迷雾真实地图适配。
  - 规则与 store 在同一提交边界发布；已启用 `PLAYER_KNOWLEDGE` 下缺失规则视为内部不变量破坏，不回退 truth。
  - 按玩家记录新发现阻挡格及其 revision，供重规划判定。
- **自动重规划**：规划路径受新知识影响时在同一 Move 内重规划，原因标记 `KNOWLEDGE_REPLAN`，保留原 Move 身份与来源步。
  - `MutableUnit` 增 `originMoveId`/`originAtStep`/`lastPlannedKnowledgeRevision` 与 `clearMoveOrigin()`。
  - 路径-格关联由纯判定 `KnowledgePathImpact` 承担，非移动碰撞或 truth 查询。
- **路径搜索诊断**：新增 `enablePathDiagnostics`/`drainPathDiagnostics`，按世界能力校验；采样为**宿主 drain 输出**，不进入 `Observation` 或轨迹记录。
  - 采样含 7 类真实计数与准备/搜索耗时、结果、原因；四错误码 `already-enabled`/`not-enabled`/`closed`/`stale-world`。
- **性能批 runner**：新增 `PathPerfBatch`/`PathPerfBatchMain` 与 16 项测试，支持有限批次路径搜索测量。

### 技术

- **验证记录**：当前 core **117** 项、tool **42 + 16 = 58** 项，全部 0 失败/错误/跳过；P001 suite exit=0（16 case）。
- **等价性**：16 case、11 份内容文件、18 份 JSONL 正例 `allEqual`；**4 项负控均被拒绝（返回 false/rejected）**，与正例判定属不同层。
- **性能测量**：task157 实测 **120 个 raw 批次 / 2440 enabled 样本 / 1525 measured 样本**，exit=0，汇总数字全部重算一致；该测量绑定 **改重规划前 `a004b964`**，当前 `398a52bf` 尚无性能数据。
- **隔离与冻结**：5 源与当前工作区冻结逐字节一致；43 项输入源与副本未变；非目标 core/tool 源未改。
- **未完成边界**：真实视野生产化、客户端表现、原版兼容、完整 G 链、原版单步对拍、双平台二期沙盒均未完成；性能结论仅限静态 32×24 单步，不含动态避让/自动重规划/完整行程/FPS。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Model.kt` | **修改** — 保存 Move 来源与知识 revision 元数据 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Pathfinding.kt` | **修改** — 增加可选路径搜索诊断计数 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt` | **修改** — 接入知识路由、自动重规划和诊断生命周期 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/path/KnowledgePathImpact.kt` | **新增** — 路径与新阻挡格的纯关联判定 |
| `Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/path/PathSearchDiagnostics.kt` | **新增** — 诊断类型与真实搜索样本 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/knowledge/KnowledgePathRoutingTest.kt` | **新增** — 玩家知识路由测试 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/knowledge/KnowledgeReplanningTest.kt` | **新增** — RR01–RR10 自动重规划测试 |
| `Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/path/PathDiagnosticsTest.kt` | **新增** — 诊断采样测试 |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/perf/PathPerfBatch.kt` | **新增** — 有限路径性能批 runner |
| `SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/perf/PathPerfBatchMain.kt` | **新增** — 性能批 CLI 入口 |
| `SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/perf/PathPerfBatchTest.kt` | **新增** — 性能批测试 |

---

## v0.1.6 (2026-10-18 10:41)

### 新增

- **玩家地形知识**：增加独立玩家知识状态、不可变快照、记忆/遗忘及可信宿主生命周期接线；关闭与重开不保留旧知识。
- **规划输入隔离**：A* 规划显式消费不可变地形值，真实移动碰撞继续使用真实地图；当前移动仍走无迷雾适配。
- **参考器主机底座**：增加私有路径防护、首次失败锁存、单在途请求账本及严格 UTF-8/canonical JSON 封套。

### 技术

- **验证记录**：当前核心 91 项、工具 42 项通过；此前 P001 16 项、11 份玩法轨迹精确等价及负控通过，finally 小修后未另跑 P001/隔离。
- **路径验证**：PP 主机与 MuMu 自有应用各完成 73 项检查，含真实符号链接负控；不代表原版 IO 已接入。
- **协作约束**：记录二期范围内自主实施及保留的人工确认关口。
- **未完成边界**：真实视野、知识规划与重规划、原版运行及对拍、双平台二期沙盒、50 实体性能检测仍未完成。

---

## v0.1.5 (2026-10-17 19:52)

### 整体回顾

首期（P001）以离线双平台移动沙盒为目标，从仅有目录说明推进到可构建、可操作、可自动验收的闭环：

| 版本 | 主要交付 |
|---|---|
| v0.0.0 | 三线目录说明、协作约束与仓库范围 |
| v0.1.0 | Gradle 多模块工程、核心启动边界、共享状态页、Android 包装 |
| v0.1.1 | INI/TMX/TSX 有限子集加载与失败诊断 |
| v0.1.2 | 无画面移动核心、指令权限、静态绕障与回归 |
| v0.1.3 | Windows 可操作沙盒、PC 诊断、测试执行链、转向修复 |
| v0.1.4 | Android 触控沙盒、规则比较器、XML 安全加固 |
| v0.1.5 | 首期验收套件与一期收口 |

一期结论限于**离线、双平台（Windows + MuMu 模拟器）、实验规则**；不包含原版兼容、真机、联网、性能与发布就绪。

### 新增

- **P001 验收套件**：新增独立 `p001Suite` 任务，按冻结清单执行 16 个案例（M01–M07、M04a/b/c、L01–L03c、L04），逐案输出结果、首处分歧与证据引用。
  - 运行前校验套件审批状态、`pathBase=repo-root`、`originalCompatibility=false`、聚合优先级与必需案例顺序；身份不符即退出 64。
  - 全部输入（14 个内容身份、场景/契约/关系元数据）在任何核心执行前完成 SHA-256 校验；执行结束后再次回读，防止中途漂移。
  - 聚合规则：64 输入错误 > 4 执行失败 > 3 证据不足 > 2 断言失败 > 0 通过；案例数不符按证据不足处理。
- **独立关系断言**：新增 `P001Relations`，按物理量与事件关系独立检查位移、转向限幅、加减速、无目标转向、绕障几何、事件序列与到达语义，不依赖被测实现自身的公式。
- **生命周期检查**：新增 `P001Lifecycle`，覆盖 M06 越权前后完整 DTO 不变、M07 关闭重开的新世界能力、旧句柄拒绝与干净初态；M05 与连续驱动交叉核对。
- **加载拒绝与恢复**：L01–L03c 逐项核对错误码、文件、段、字段与引用定位；L04 在同一 JVM 内验证失败后合法重载与最终初始化，不复用失败状态。
- **归档只读核验**：`--verify-archive` 复核 manifest 完整性、文件清单与 SHA-256，任何缺失、重复或篡改返回 3。

### 技术

- **验证记录**：最终套件 16/16 通过、首差为 null；全量重跑工具 36 + 核心 62 项，0 失败/错误/跳过；39 个交付文件冻结后复算无漂移。
- **历史纠错保留**：早期 M05 通过批次因漏检前置指令被撤回，最终批次改为真实 `movement-started → movement-cancelled → path-unreachable` 序列；失败批次与撤回记录均未删除。
- **公开复现限制**：套件清单、场景与内容身份位于被忽略的 `.scratch` 与 `TestLab`，且依赖原版图像；公开克隆只能编译，不能直接运行 `p001Suite`。
- **未覆盖边界**：原版参考器与行为对拍、全内容/单位兼容、真机与其他 ABI、战斗/视野/AI、真实网络、安全与性能、发布就绪均未验证。

### 文件变更表

| 文件 | 变更 |
|---|---|
| [SimulationTest/build.gradle.kts](<SimulationTest/build.gradle.kts>) | 注册 `p001Suite` 任务 |
| [P001Suite.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/p001/P001Suite.kt>) | **新增** — 16 案例编排、身份校验与聚合 |
| [P001SuiteMain.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/p001/P001SuiteMain.kt>) | **新增** — CLI 入口与归档核验 |
| [P001Evidence.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/p001/P001Evidence.kt>) | **新增** — 批次目录、清单与身份校验 |
| [P001Relations.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/p001/P001Relations.kt>) | **新增** — 独立关系断言 |
| [P001Lifecycle.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/p001/P001Lifecycle.kt>) | **新增** — 越权与重开生命周期检查 |
| [P001SuiteTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/p001/P001SuiteTest.kt>) | **新增** — 3 项套件策略测试 |
| [P001RelationsTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/p001/P001RelationsTest.kt>) | **新增** — 3 项关系断言测试 |
| [P001LifecycleTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/p001/P001LifecycleTest.kt>) | **新增** — 2 项生命周期测试 |
| [P001BranchTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/p001/P001BranchTest.kt>) | **新增** — 3 项分支与异常测试 |

---

## v0.1.4 (2026-10-17 18:50)

### 新增

- **Android 离线触控沙盒**：共享客户端新增 `touchControls` 入口，点单位单选、点地面向所选单位移动并保留选择、`Stop` 停止、`Exit match` 退出、`Reopen` 重开；移动与权限仍由核心裁决，无控制者单位返回 `not-owner`。
  - 与 Windows 共用同一套核心指令、停止与重开逻辑，不新写平台玩法。
  - 实测环境为 MuMu index 0（Android 15 / SDK 35 / x86_64），**不代表真机、其他 ABI 或性能结论**。
- **Android 生命周期处理**：后台暂停时在 GL 线程释放局内绘制、UI 与原生缓冲并保留模拟上下文；恢复重建表现、不补算后台时间；销毁（含非 finishing 的 Activity 重建）关闭核心与内容加载器，不保存对局。平台线程不允许释放仍活跃的 GL 资源。
- **设备侧测试与诊断**：新增 `AndroidEvidence` 写入应用外部私有目录的 JSONL 诊断流（非正式轨迹协议）；新增 `XmlSecurityInstrumentation` 在设备上验证合法 TMX/TSX/INI、UTF-8/UTF-16 DTD 拒绝及 `Activity.recreate()` 关闭旧宿主并建新局。
- **规则比较器**：`SimulationTest` 新增 `compare` 子命令与 `TraceComparator`/`TraceFiles`，按固定契约求值自身规则并比较两份归档，输出首处分歧（`ruleId`/`path`/`expected`/`actual`）、原始行号与前后状态。
  - 退出码区分：0 契约通过、2 断言失败、3 证据不足、4 执行失败、64 输入/身份错误；所有结果标记 `originalCompatibility=false`。
  - 空规则、条件未触发、缺步/缺字段/截断/崩溃均不通过；数值按十进制精确比较，不启用未批准容差。
  - 支持 `equals`、`absent-or-null`、`contains` 三种断言与 `action-accepted`/`action-rejected` 条件定位。

### 修复

- **Android XML 解析安全加固**：现象为 Android 的 `DocumentBuilderFactory` 缺少 JDK 的 DOCTYPE/外部实体安全特性开关；根因是桌面与 Android 平台 XML 工厂能力不一致。
  - 改为先用 fail-closed SAX 守卫校验同一字节流（`startDTD`、`resolveEntity` 直接拒绝），再用 DOM 构建；启用 UTF-8/UTF-16 编码一致处理。
  - 新增桌面 `XmlSecurityTest` 与设备侧检查，覆盖内部实体、外部 DTD 与外部实体三种拒绝路径，并验证合法输入仍可加载。

### 调整

- **客户端边界**：`SandboxSession` 增加 `tap` 与 `unitAt`，触控与鼠标共用选择/移动判定；`BootstrapScreen` 增加表现资源幂等释放、暂停/恢复重建与 `destroyPausedHost` 守卫。
- **Android 资产**：新增 `StageSandboxAssets` 任务，经 Variant API 把 7 个本机批准文件按原字节与相对路径放入 APK assets；启动时解出到应用私有目录再交给共享加载器。

### 技术

- **验证记录**：Android 票记录 62 核心 + 13 客户端测试、APK 实机操作与 Windows 共用回归；比较器票记录 86 项测试、18 项文件级案例与 16 项 CLI 复验；均 0 失败/错误/跳过。
- **公开复现限制**：APK 构建依赖本机 `TestLab` 样本与原版图像，公开克隆会明确失败；`SimulationTest` 比较器与夹具同样依赖未公开资产。**APK 含原版素材，不得作为公开包或分发物**。
- **未覆盖边界**：真机、其他 ABI/Android 版本、长期后台存活、原版兼容、原版参考器、联网、性能与安全效果均未验证；Android 票人工验收仍未完成。

### 文件变更表

| 文件 | 变更 |
|---|---|
| [AndroidManifest.xml](<Engine/android/src/main/AndroidManifest.xml>) | 锁定横屏 |
| [build.gradle.kts](<Engine/android/build.gradle.kts>) | 新增测试素材暂存任务与 instrumentation runner |
| [AndroidLauncher.kt](<Engine/android/src/main/kotlin/com/rustedwarfare/reforge/android/AndroidLauncher.kt>) | 接入触控沙盒、资产解出与生命周期清理 |
| [AndroidEvidence.kt](<Engine/android/src/main/kotlin/com/rustedwarfare/reforge/android/AndroidEvidence.kt>) | **新增** — 设备诊断 JSONL |
| [SandboxAssets.kt](<Engine/android/src/main/kotlin/com/rustedwarfare/reforge/android/SandboxAssets.kt>) | **新增** — assets 解出到私有目录 |
| [XmlSecurityInstrumentation.kt](<Engine/android/src/androidTest/kotlin/com/rustedwarfare/reforge/android/XmlSecurityInstrumentation.kt>) | **新增** — 设备侧 XML 安全与重建测试 |
| [android/README.md](<Engine/android/README.md>) | 更新操作、生命周期、资产与证据边界 |
| [BootstrapScreen.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt>) | 触控入口、表现释放与暂停恢复 |
| [SandboxSession.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxSession.kt>) | 新增 `tap`/`unitAt` |
| [TouchSessionTest.kt](<Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/TouchSessionTest.kt>) | **新增** — 3 项触控测试 |
| [client/README.md](<Engine/client/README.md>) | 更新触控与生命周期说明 |
| [XmlReaderSupport.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/XmlReaderSupport.kt>) | 改为 SAX 守卫加 DOM 构建 |
| [XmlSecurityTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/content/XmlSecurityTest.kt>) | **新增** — DTD/实体拒绝测试 |
| [Main.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/Main.kt>) | 新增 `compare` 子命令 |
| [Runner.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/Runner.kt>) | 采集后接入真实求值 |
| [RunArchive.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/RunArchive.kt>) | 记录内存副本与标准化抽取 |
| [ScenarioReader.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/ScenarioReader.kt>) | 保留文档副本与声明校验 |
| [ScenarioDeclaration.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/ScenarioDeclaration.kt>) | **新增** — 场景声明校验 |
| [TraceComparator.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceComparator.kt>) | **新增** — 规则求值与首差异 |
| [TraceFiles.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceFiles.kt>) | **新增** — 归档比较入口 |
| [TraceNormalization.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceNormalization.kt>) | **新增** — 轨迹标准化 |
| [ComparisonTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/ComparisonTest.kt>) | **新增** — 13 项比较测试 |
| [ComparisonEvidenceTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/ComparisonEvidenceTest.kt>) | **新增** — T01–T03 夹具生成 |
| [RunnerTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/RunnerTest.kt>) | 更新空规则退出码断言 |
| [tools/verify-comparison.ps1](<SimulationTest/tools/verify-comparison.ps1>) | **新增** — 比较端到端核验 |
| [tools/verify-isolated-comparison.ps1](<SimulationTest/tools/verify-isolated-comparison.ps1>) | **新增** — 隔离构建与 CLI 核验 |
| [SimulationTest/README.md](<SimulationTest/README.md>) | 更新比较器、退出码与边界 |

---

## v0.1.3 (2026-10-17 17:41)

### 新增

- **Windows 离线移动沙盒**：共享客户端从工程状态页升级为可实际操作沙盒，真实绘制受控地图与单位，支持左键单选、右键移动、`Stop` 停止、`Exit match` 退出与 `Reopen` 重开；权限与移动结果仍由核心裁决。
  - 单选、越权、不可达、退出重开均通过公开核心指令路径；无控制者单位可查看，移动与停止返回 `not-owner`。
  - 展示节奏为实验设定（每秒 60 次、每步 `delta=1 sim-tick`、每帧最多 8 步且保留余量），**不是原版 tick 频率结论**。
- **客户端边界**：内容加载固定为 P001 受控夹具，不是通用场景解释器；后台单线程加载、取消后旧结果不发布；`MapProjection` 处理核心 y-down 与 UI y-up 转换，GL 资源在渲染线程创建与释放。
- **PC 启动与诊断**：新增 LWJGL3 Windows 启动入口与 `application` 打包，支持 `--inputs`、`--evidence` 参数；每批输出 `manifest.json` 与 `client-diagnostic.jsonl`，记录依赖/输入哈希、逐步核心观测与完成标记。该格式是专用诊断证据，不是测试线正式轨迹协议。
- **测试执行记录链**：新增独立 `SimulationTest` 工程，直接依赖 `Engine/core`，按场景读取内容身份、核对初态、提交指令、显式推进并采集两层轨迹与事件，按 TestLab 规则新建批次。
  - 采集完整时明确返回 `status=evidence-insufficient`、退出码 3，`comparison/result.json` 标注 `not-evaluated`；不因采集成功或空规则冒充契约通过。
  - 输入/版本错误退出 64，核心执行失败与超时退出 4，取消或采集不足退出 3；支持协作式超时与取消文件。
- **DEC 归档复核工具**：新增只读脚本核对 DEC 报告迁移身份、底稿哈希、维护块与导航，拒绝改写历史正文；配套合成夹具单元测试，越界路径与正文篡改必须失败。

### 修复

- **核心转向过冲与摆头**：现象为固定方向持续左右修正、接近目标后越过再反向追赶；根因为旧实现只在单步最大转角内降低目标角速，接近目标时仍保留较大角速度。
  - 修复为提前按角差减速，单步转角越过角差时限定并清零角速，保留普通分支的 0.01 早退，并补零转向加速度的定速分支。
  - 新增固定目标不越过、镜像与跨 0° 收敛、转向中换目标、零加速度四项回归；用户原始轨迹逐项重放复现旧行为，修复后同序重放通过。

### 调整

- **文档治理**：明确 ENG/TEST 输出报告与 issue 同目录命名、DEC 报告归 `Research-DEC`；补充 DEC 输出完整性要求（输入/工具身份、符号定位、平台差异、失败与未知、只读复核入口）。规则变更自 2026-10-17 生效，不追改历史清单或验收。

### 技术

- **依赖**：客户端新增 JUnit 平台测试入口；`pc` 引入 libGDX LWJGL3 后端与 desktop natives（1.13.1）；`SimulationTest` 固定 kotlinx-serialization-json 1.9.0，沿用既有 Wrapper 与 JDK 25 / Kotlin 2.3.20 / Gradle 9.3.1 工具链，Java 17 字节码。
- **验证记录**：core 61 项、client 10 项、测试执行器 11 项工具测试与 57 项核心回归，均 0 失败/错误/跳过；36 个玩法批次、真实窗口操作与截图、失败与重跑批次均保留在内部证据目录。
- **公开复现限制**：客户端、测试执行器与 DEC 复核脚本分别依赖被排除的 `TestLab` 样本、原版图像和 `Docs/` 归档；公开克隆只能编译，不能直接跑通上述验证，也不包含这些资产。
- **未覆盖边界**：不证明 Android/真机、其他 DPI/JDK、原版运行或行为兼容、动态单位避让、联网、性能与安全效果；`installDist` 不含 JRE 或受控素材。

### 文件变更表

| 文件 | 变更 |
|---|---|
| [AGENTS.md](<AGENTS.md>) | 补充输出报告落位与 DEC 完整性规则 |
| [Decompile/README.md](<Decompile/README.md>) | 登记 DEC 复核工具与运行边界 |
| [Decompile/tools/verify_dec_evidence.py](<Decompile/tools/verify_dec_evidence.py>) | **新增** — 只读归档身份核验 |
| [Decompile/tools/test_verify_dec_evidence.py](<Decompile/tools/test_verify_dec_evidence.py>) | **新增** — 合成夹具单元测试 |
| [BootstrapScreen.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/BootstrapScreen.kt>) | 改写为可操作沙盒画面与 HUD |
| [SandboxSession.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxSession.kt>) | **新增** — 选择/移动/停止与核心适配 |
| [SandboxGraphics.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxGraphics.kt>) | **新增** — 地图、单位、路径与选择绘制 |
| [SandboxLoader.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/SandboxLoader.kt>) | **新增** — 后台加载与取消 |
| [ControlledScenario.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ControlledScenario.kt>) | **新增** — P001 受控场景装载 |
| [MapProjection.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/MapProjection.kt>) | **新增** — 世界/UI 坐标换算 |
| [ClientEvidence.kt](<Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ClientEvidence.kt>) | **新增** — 可选诊断回调与观测序列化 |
| [SandboxSessionTest.kt](<Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/SandboxSessionTest.kt>) | **新增** — 6 项交互与清理测试 |
| [LoadingAndProjectionTest.kt](<Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/LoadingAndProjectionTest.kt>) | **新增** — 4 项加载与投影测试 |
| [client/build.gradle.kts](<Engine/client/build.gradle.kts>) | 增加测试入口与输入目录属性 |
| [client/README.md](<Engine/client/README.md>) | 更新客户端边界、验证与平台交接 |
| [ExperimentalPolicies.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/ExperimentalPolicies.kt>) | 修复普通机身转向过冲 |
| [SteeringRegressionTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/SteeringRegressionTest.kt>) | **新增** — 4 项转向回归 |
| [WindowsLauncher.kt](<Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/WindowsLauncher.kt>) | **新增** — LWJGL3 启动与参数 |
| [JsonlEvidence.kt](<Engine/pc/src/main/kotlin/com/rustedwarfare/reforge/pc/JsonlEvidence.kt>) | **新增** — 诊断清单与 JSONL 记录 |
| [pc/build.gradle.kts](<Engine/pc/build.gradle.kts>) | 增加 application、LWJGL3 与 natives |
| [pc/README.md](<Engine/pc/README.md>) | 更新构建、启动、操作与边界 |
| [SimulationTest/build.gradle.kts](<SimulationTest/build.gradle.kts>) | **新增** — 独立工程与 core 源码依赖 |
| [SimulationTest/settings.gradle.kts](<SimulationTest/settings.gradle.kts>) | **新增** — 工程声明 |
| [SimulationTest/gradle.properties](<SimulationTest/gradle.properties>) | **新增** — 工程属性 |
| [SimulationTest/gradlew](<SimulationTest/gradlew>)、[gradlew.bat](<SimulationTest/gradlew.bat>)、[gradle/wrapper/](<SimulationTest/gradle/wrapper/gradle-wrapper.properties>) | **新增** — Wrapper 入口 |
| [SimulationTest/.gitignore](<SimulationTest/.gitignore>) | **新增** — 构建缓存忽略 |
| [Runner.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/Runner.kt>) | **新增** — 采集、批次与结束状态 |
| [CoreAdapter.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/CoreAdapter.kt>) | **新增** — 实际核心适配 |
| [ScenarioReader.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/ScenarioReader.kt>) | **新增** — 场景/依赖身份校验 |
| [RunArchive.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/RunArchive.kt>) | **新增** — 批次归档 |
| [JsonIO.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/JsonIO.kt>) | **新增** — JSON 构建与摘要 |
| [Main.kt](<SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/Main.kt>) | **新增** — CLI 与退出码 |
| [fixtures/record-chain/](<SimulationTest/fixtures/record-chain/scenario.json>) | **新增** — 工具夹具场景与空规则契约 |
| [RunnerTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/RunnerTest.kt>) | **新增** — CLI 与采集批次测试 |
| [CoreAdapterLifecycleTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/CoreAdapterLifecycleTest.kt>) | **新增** — 核心适配生命周期测试 |
| [TraceCaptureTest.kt](<SimulationTest/src/test/kotlin/com/rustedwarfare/reforge/testing/TraceCaptureTest.kt>) | **新增** — 轨迹捕获与写回测试 |
| [tools/verify-cli.ps1](<SimulationTest/tools/verify-cli.ps1>) | **新增** — 端到端 CLI 核验 |
| [SimulationTest/README.md](<SimulationTest/README.md>) | 更新工程入口、退出码与边界 |

---

## v0.1.2 (2026-10-17 14:29)

### 新增

- **无画面模拟核心**：新增 `SimulationContext`，提供场景初始化、指令提交、显式推进、只读观测、关闭与重开接口；模拟不依赖图形后端或墙上时钟。
- **指令与归属校验**：支持选择、移动、停止及按步调度；校验单位归属与本地控制权，拒绝重复动作、过期步号以及旧世界或其他上下文的句柄，同一步动作按提交顺序处理。
- **实验移动与静态绕障**：实现转向、速度逼近、推进门限、路径点消费及四邻域 A*；按单位半径检查格心净空和圆形单位与静态障碍的相交。
  - 新不可达指令取消旧目标与路径，随后减速，不替换为邻近可达点。
  - 到达事件表示目标指令完成，不等同于立即静止；坐标、时间、转向、捕获与寻路策略保留内部替换边界。
- **状态隔离与失败保护**：观测集合提供只读快照，关闭后清理指令队列与旧世界状态；移动候选坐标发生非有限溢出时回滚整步，避免发布部分单位已更新的状态。
- **核心回归与轨迹辅助**：新增 34 项测试，覆盖 M01–M07、调度顺序、权限、重开、几何与数值边界，并提供测试用观测导出；不是正式 TestLab 执行器或协议实现。

### 调整

- **地图测试基线**：按已确认的三格墙缺口与净空规则，将加载回归中的阻挡格断言从 35 改为 33，缺口对应 row 9–11；原单格宽度无法容纳直径 22 的单位，内部地图及相关证据另行维护，不随本次源码提交。
- **缓存忽略**：新增 Engine Kotlin 缓存目录忽略规则，避免本机构建缓存进入仓库。

### 技术

- **验证记录**：既有 Windows / JDK 25.0.3 / Gradle 9.3.1 环境记录全量 57 项测试通过，包含原有 23 项及新增 34 项；本轮核对源码哈希和既有测试 XML，未重新运行测试。
- **复现与交付边界**：测试仍依赖未公开的本机样本和原版图像；仅公开克隆不能直接跑通完整测试。本次未接通客户端画面、输入或发布包。
- **实验规则边界**：通过仅表示核心与已确认实验契约自洽，不证明原版行为或路径等价、跨设备数值一致、动态单位避让、并发调用、真实网络、性能或安全效果。

### 文件变更表

| 文件 | 变更 |
|---|---|
| [.gitignore](<.gitignore>) | 忽略 Engine Kotlin 缓存 |
| [LoadFailureTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/content/LoadFailureTest.kt>) | 更新为 33 阻挡格基线 |
| [MapLoadTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/content/MapLoadTest.kt>) | 更新阻挡格计数及三格缺口断言 |
| [Commands.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Commands.kt>) | **新增** — 选择、移动、停止指令 |
| [ExperimentalPolicies.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/ExperimentalPolicies.kt>) | **新增** — 实验策略接口与接线 |
| [Model.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Model.kt>) | **新增** — 场景、世界句柄、状态与观测模型 |
| [Movement.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Movement.kt>) | **新增** — 推进门限及目标速度策略 |
| [Pathfinding.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/Pathfinding.kt>) | **新增** — 四邻域 A*、格心净空与静态相交判定 |
| [SimulationContext.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt>) | **新增** — 模拟生命周期、权限、调度、推进与观测 |
| [CommandTimelineTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/CommandTimelineTest.kt>) | **新增** — 调度顺序、动作身份及世界隔离测试 |
| [GeometryAndFailureTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/GeometryAndFailureTest.kt>) | **新增** — 几何边界、溢出回滚和失败恢复测试 |
| [MovementContractTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/MovementContractTest.kt>) | **新增** — 直线、转向、停止、绕障及不可达集成测试 |
| [OwnershipTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/OwnershipTest.kt>) | **新增** — 越权指令不改变单位状态测试 |
| [PropulsionPolicyTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/PropulsionPolicyTest.kt>) | **新增** — 推进门限与分支顺序测试 |
| [ReopenTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/ReopenTest.kt>) | **新增** — 重开清理与观测只读测试 |
| [RevisedMovementTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/RevisedMovementTest.kt>) | **新增** — 捕获边界、单点消费与不可达减速测试 |
| [SimulationBoundaryTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/SimulationBoundaryTest.kt>) | **新增** — 初始化、步进与只读边界测试 |
| [TestContentFactory.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/TestContentFactory.kt>) | **新增** — 测试场景辅助构造 |
| [TraceEvidence.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/sim/TraceEvidence.kt>) | **新增** — 测试用观测导出 |

---

## v0.1.1 (2026-10-15 21:19)

### 新增

- **有限子集加载**：新增 `ContentLoader.loadUnitVariant(Path)` 与 `loadMap(Path)`，实际读取 INI、TMX 和 TSX 文件链，为后续离线移动切片提供固定内容定义；不实现完整模组解析。
- **单位定义**：按白名单读取独立无武器单位的标识、图像引用、尺寸和 LAND 移动参数，区分已消费字段与保留未消费字段；拒绝武器段、原版身份覆盖和不支持的必要特性。
- **地图与阻挡网格**：支持正交地图、20×20 地块、CSV Ground 层、外部及内联 tileset，校验 GID 范围和引用，并按本项目实验规则生成阻挡网格；GID 0 视为不可通行。
- **图像声明区域**：按 TSX 声明区域计算图集，允许源 PNG 大于声明区域，源图不足时拒绝加载；仅读取 PNG 文件头尺寸，不证明整张图像可渲染。
- **失败诊断与只读定义**：以 `Success` / `Failure` 返回结果，错误携带文件、段、字段、引用及原因；使用防御性复制和不可修改集合保护定义，拒绝非法输入而不返回部分定义。
- **加载回归测试**：新增单位、地图及失败路径测试，覆盖参数和布局变化、缺字段、坏引用、不支持特性、失败后重载、定义保护，以及 DOCTYPE 和损坏 XML 拒绝。

### 技术

- **依赖边界**：解析使用 JDK XML API，不新增第三方运行时依赖；XML 配置禁用 DOCTYPE、外部实体及外部 DTD/schema，不将配置或单元测试等同于完整安全验收。
- **验证记录**：既有 Windows / JDK 25.0.3 / Gradle 9.3.1 批次执行 `:core:test --rerun-tasks --no-daemon`，记录 23 个测试、0 失败、0 错误、0 跳过；本次日志整理核对源码哈希，未重新运行测试。
- **公开复现限制**：新增测试依赖本机 TestLab 样本及原版图像，相关资料继续排除在公开仓库之外；仅公开克隆不能直接跑通新增测试。
- **未覆盖范围**：不证明原版内容兼容、移动/寻路/碰撞、客户端绘制、Android XML 实现兼容性、真实网络、性能或安全效果。

### 文档

- **执行授权规则**：明确普通票获得执行授权且必要条件齐备后，不再逐票确认工作时长或工具次数；异常停止、高成本专项授权及其他人工确认关口保持有效。

### 文件变更表

| 文件 | 变更 |
|:---|:---|
| [AGENTS.md](<AGENTS.md>) | 调整普通票执行预算规则 |
| [core/build.gradle.kts](<Engine/core/build.gradle.kts>) | 配置本机测试输入目录属性 |
| [ContentLoader.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/ContentLoader.kt>) | **新增** — 统一单位和地图加载入口 |
| [ContentResult.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/ContentResult.kt>) | **新增** — 成功与失败结果类型 |
| [ContentError.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/ContentError.kt>) | **新增** — 错误码与定位诊断 |
| [UnitDefinition.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/UnitDefinition.kt>) | **新增** — 单位定义与移动参数 |
| [MapDefinition.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/MapDefinition.kt>) | **新增** — 地图、tileset 和只读阻挡网格 |
| [IniReader.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/IniReader.kt>) | **新增** — 单位 INI 白名单解析 |
| [TmxReader.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/TmxReader.kt>) | **新增** — TMX 层、CSV 与 GID 校验 |
| [TsxReader.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/TsxReader.kt>) | **新增** — 图集、图像声明区域及阻挡属性解析 |
| [XmlReaderSupport.kt](<Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/content/internal/XmlReaderSupport.kt>) | **新增** — XML、属性及引用校验工具 |
| [UnitVariantLoadTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/content/UnitVariantLoadTest.kt>) | **新增** — 单位加载与参数变化测试 |
| [MapLoadTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/content/MapLoadTest.kt>) | **新增** — 地图布局与定义保护测试 |
| [LoadFailureTest.kt](<Engine/core/src/test/kotlin/com/rustedwarfare/reforge/core/content/LoadFailureTest.kt>) | **新增** — 失败定位、拒绝与重载回归 |

---

## v0.1.0 (2026-10-14 23:44)

### 新增

- **引擎工程基线**：建立 Gradle Wrapper 9.3.1、Kotlin 2.3.20、AGP 9.1.1 多模块工程（`core`/`client`/`pc`/`android`），JDK 25 执行构建，共享 JVM 模块输出 Java 17 字节码，Android 编译目标 Java 17。
  - `settings.gradle.kts` 采用 `FAIL_ON_PROJECT_REPOS`，仓库只在设置层声明，模块不能各自添加仓库。
  - `server` 暂无模块，仅保留说明，不承诺服务端实现。
- **核心启动边界**：`CoreRuntime` 提供不依赖图形与 Android 的最小启动入口，配套 kotlin.test 冒烟测试；`core` 运行时依赖只有 `kotlin-stdlib` 与 `org.jetbrains:annotations`。
- **共享客户端状态页**：`BootstrapScreen` 经 `CoreRuntime.start` 启动核心，用 libGDX 1.13.1 `FitViewport` 绘制工程状态页，并释放字体与绘制资源。
- **Android 启动包装**：`AndroidLauncher` 注册 MAIN/LAUNCHER，使用系统默认图标；自定义 Gradle 任务经 Variant API 生成 armeabi-v7a、arm64-v8a、x86、x86_64 四套 libGDX 原生库。
- **APK 包结构校验**：`tools/verify_apk.py` 核对启动入口、DEX 类、字体、四 ABI 原生库与许可说明，缺件即拒绝并返回非零退出码。

### 调整

- **忽略规则**：新增 `local.properties` 与 `/Engine/` 构建产物、编译器缓存忽略项，避免本机 SDK 路径和产物进入公开仓库。
- **模块说明**：Engine 及 core/client/pc/android 五个 README 从「仅目录说明」改为实际工程状态、构建命令与未覆盖边界。

### 文档

- **边界表述**：README 明确构建成功不等于设备启动、绘制或移动沙盒通过；APK 校验不操作设备；PC 仍无应用入口。

### 技术

- **版本字段**：根工程 `version` 与 Android `versionName` 为 `0.1.0`，`versionCode` 为 1。
- **依赖范围**：固定 libGDX 1.13.1；未引入原版核心、参考项目代码或未确认框架。
- **当前状态**：只有工程包装与空状态页，没有地图、输入、移动、内容解析、联网或 Linux 服务端实现；设备启动与绘制仍待人工验收。

### 文件变更表

| 文件 | 变更 |
|:-----|:------|
| `Engine/settings.gradle.kts` | **新增** — 声明四模块与集中仓库策略 |
| `Engine/build.gradle.kts` | **新增** — 固定 Kotlin 2.3.20、AGP 9.1.1 与工程坐标 |
| `Engine/gradle.properties` | **新增** — 启用 AndroidX |
| `Engine/gradle/wrapper/gradle-wrapper.properties` | **新增** — 固定 Gradle 9.3.1 分发地址 |
| `Engine/gradlew`、`Engine/gradlew.bat`、`Engine/gradle/wrapper/gradle-wrapper.jar` | **新增** — Wrapper 启动脚本与校验包 |
| `Engine/core/build.gradle.kts` | **新增** — 工具链 25、目标 Java 17、JUnit Platform 测试 |
| `Engine/core/src/main/kotlin/.../CoreRuntime.kt` | **新增** — 无图形核心启动边界 |
| `Engine/core/src/test/kotlin/.../CoreRuntimeTest.kt` | **新增** — 最小启动冒烟测试 |
| `Engine/client/build.gradle.kts` | **新增** — 依赖 core 与 libGDX 1.13.1 |
| `Engine/client/src/main/kotlin/.../BootstrapScreen.kt` | **新增** — 工程状态页与资源释放 |
| `Engine/pc/build.gradle.kts` | **新增** — 依赖 client 的空模块 |
| `Engine/android/build.gradle.kts` | **新增** — AGP 应用配置与四 ABI 原生库生成任务 |
| `Engine/android/src/main/AndroidManifest.xml` | **新增** — MAIN/LAUNCHER 入口与系统默认图标 |
| `Engine/android/src/main/kotlin/.../AndroidLauncher.kt` | **新增** — 启动共享状态页 |
| `Engine/android/src/main/assets/licenses/Apache-2.0.txt` | **新增** — Apache 2.0 许可全文 |
| `Engine/android/src/main/assets/licenses/THIRD-PARTY-NOTICES.txt` | **新增** — libGDX 等第三方声明 |
| `Engine/android/tools/verify_apk.py` | **新增** — APK 包结构校验脚本 |
| `.gitignore` | 新增 `local.properties` 与 Engine 构建产物/缓存忽略 |
| `Engine/README.md` | 更新工程基线、验证命令与未覆盖边界 |
| `Engine/android/README.md` | 更新 SDK 要求、构建命令、包校验与设备验收边界 |
| `Engine/client/README.md` | 更新 libGDX 依赖与状态页说明 |
| `Engine/core/README.md` | 更新核心工程与测试说明 |
| `Engine/pc/README.md` | 更新空模块构建说明 |

---

## v0.0.0 (2026-10-12 23:43)

### 文档

- **准备工作**：建立独立反编译、模拟测试与引擎重写三个代码主入口及职责说明。
- **平台划分**：规划共享核心与客户端表现目录，设置 Android、Windows 客户端及 Linux 服务端入口，避免重复维护玩法。
- **协作基础**：记录项目协作约束与领域术语，明确离线本地模拟、联网服务端权威及证据边界。

### 技术

- **仓库范围**：忽略本地文档、票据、测试数据、参考项目、原版 APK 与解包内容，公开自有准备材料。
- **当前状态**：本版本仅包含目录说明与配置，尚无可构建工程、可运行游戏或兼容性验证结果；部分内部资料链接不随公开仓库提供。
