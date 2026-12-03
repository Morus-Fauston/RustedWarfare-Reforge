# 共享玩法核心 (`Engine/core/`)

无画面确定性玩法核心模块，不依赖 libGDX、Android 或任何原版运行时，供离线桌面/移动端与后续专用服务端共用。总入口见 [Engine](../README.md) 与根 [README.md](../../README.md)。

## 核心能力

- **内容加载（`core/content`）**：加载内置核心包及外部 INI / JSON / Hjson 单位包与 TMX/TSX 地图，严格校验结构并拒绝非法引用。
- **确定性模拟（`core/sim`）**：统一事务候选步与异常原子回滚，覆盖陆/海/空/悬停移动与多格足迹碰撞、战争迷雾（无迷雾/地形全明/记忆/硬核）与 `ADR-015` 玩家知识隔离、战斗/弹丸/点防御/护盾/核弹、多厂生产与升级链、模块挂载体、`HoldPosition`、玩家级全局待建蓝图池与异构多建造者确定性协同调度（含揭雾 `O(Δ)` 失效、已毁残迹、自适应前驱落地与友军让位），以及纯全 AI 离线观战授权闸门。
- **导航与寻路（`core/navigation`）**：分层流场、漏斗寻路、局部避让与空间索引。
- **通用遭遇战 AI（`core/ai`）**：纯数据驱动、零硬编码单位名、严守战争迷雾零透视的 `EASY` / `NORMAL` / `HARD` 三档遭遇战 AI。

公开代码入口见 [`ContentLoader.kt`](src/main/kotlin/com/rustedwarfare/reforge/core/content/ContentLoader.kt) 与 [`SimulationContext.kt`](src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt)。

## 构建与测试

在 `Engine/` 目录执行（JDK 25 工具链，输出 Java 17 字节码）：

```powershell
.\gradlew.bat :core:compileKotlin
.\gradlew.bat :core:test
```

默认自动回退公开测试夹具（`SimulationTest/public/inputs/`），低内存主机受 `Engine/build.gradle.kts` 的 `lowMemoryTestGate` 与物理内存 `maxParallelForks` 护栏保护（可通过 `REFORGE_HOST_MEMORY_GIB` 覆盖）。
