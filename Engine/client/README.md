# 共享客户端表现与 UI (`Engine/client/`)

Windows 与 Android 共用的 libGDX 1.13.1 表现层、交互控制器与 Scene2D HUD 模块；所有玩法裁决与信息隔离由 `core` 负责，客户端仅消费授权观测快照。总入口见 [Engine](../README.md) 与根 [README.md](../../README.md)。

## 模块能力

- **局外导航与大厅**：主菜单、遭遇战大厅（开箱 1v1 默认、2–10 席混战/分组与一键全 AI 观战席、地图预览直点切换出生点）、地图选择器（含可折叠外部 `.tmx` 导入）、内容包/资源包管理与持久化设置页（语言/主题/UI 缩放/音量/血条显示/输入模式）。
- **局内 RTS 操控与 HUD**：主流 RTS 战场群选修饰键与侧栏 `typeChips` 增删过滤、多选同类工厂同步排单与统一集结点、编组双击/重按居中与追加/Steal、`.` 闲置建造者循环、`F2` 全选作战单位、`D` 原地坚守、双层 HUD 脏检与稳态零重建。
- **全局蓝图规划与离线全 AI 观战**：常显待建蓝图与已毁残迹、空选留白纪律下的 `B`/`Q`/`C`/`R`/`Shift`/`Tab`/`Alt+右键`/`Delete` MDT 风格规划工具；全 AI 观战模式支持 `` ` ``/`0` 全图与 `1–9` 实时单席迷雾视角热切、可折叠经济兵力对比条、只读工厂/升级队列检视及受帧预算保护的 `8×` 倍速。
- **跟手度、视听与输入自适应**：阻尼 `Zoom-to-Cursor`、第 0 帧双环收缩指令波纹、暗底槽血条/`Alt` 全显、`SoundPlayback` 跨帧冷却与同类并发声道上限，以及静态 `isAndroidPlatform` 与动态 `effectiveTouchControls` 拆分支持 Android 外接键鼠自动接管。

## 构建与测试

在 `Engine/` 目录执行：

```powershell
.\gradlew.bat :client:test
```

平台启动与分发打包说明见 [PC 客户端](../pc/README.md) 与 [Android 应用](../android/README.md)。
