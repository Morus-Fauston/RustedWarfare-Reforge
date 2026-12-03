# 独立引擎代码与总构建入口 (`Engine/`)

本目录包含 RustedWarfare-Reforge 的独立 Kotlin 引擎与多端宿主工程，不以任何原版运行时为依赖。总览与完整快捷键/上手指南见根 [README.md](../README.md)。

| 模块 | 用途 |
| :--- | :--- |
| [core](core/README.md) | 无画面确定性玩法核心（移动/导航、战争迷雾与知识隔离、战斗、经济/建造/全局蓝图池与异构工兵协同调度、升级/模块挂载体、核弹、九期通用遭遇战 AI） |
| [client](client/README.md) | 共享 libGDX 客户端表现、遭遇战大厅/地图选择/设置/资源与内容包管理、RTS 群选/多厂排单、常显蓝图 MDT 规划工具与离线全 AI 观战 UI |
| [pc](pc/README.md) | Windows LWJGL3 客户端启动器与独立分发打包 |
| [android](android/README.md) | Android 启动器、外接键鼠自动接管、APK 构建与纯主机校验 |
| [server](server/README.md) | 规划中的 Linux 专用服务端模块（联网权威阶段实施） |

## 工程基线

- **工具链**：Gradle Wrapper `9.3.1` · Kotlin `2.3.20` · AGP `9.1.1` · libGDX `1.13.1`
- **JDK 与字节码**：使用 **JDK 25** 执行构建；`core` / `client` / `pc` 与 `android` 统一输出 **Java 17** 字节码。

## 构建、启动与测试

以下命令在 `Engine/` 目录执行：

```powershell
# 启动 Windows 桌面客户端（主菜单 -> 遭遇战 -> 3 次点击直达战斗，或一键切入全 AI 观战席）
.\gradlew.bat :pc:run

# 构建并验证多模块
.\gradlew.bat :core:test :client:test :pc:installDist

# 运行 PC 端测试（含真 OpenGL 渲染与资源包测试）
.\gradlew.bat :pc:test

# 构建 Android Debug APK 并执行纯主机校验（需配置 ANDROID_HOME 或 local.properties）
.\gradlew.bat :android:testDebugUnitTest :android:assembleDebug :android:verifySandboxHostChecks
```

### 低内存机器并发保护

- `Engine/build.gradle.kts` 内置 `lowMemoryTestGate`（Gradle `BuildService`）并与 `core` / `client` 的 `maxParallelForks` 联动：在 `<= 18 GiB` 物理内存主机上直跑 `./gradlew.bat test` 时自动串行化并发 `Test` 任务并钳制测试 JVM 数量，防止多模块并行触发 OOM/Swap；
- 支持通过环境变量 `REFORGE_HOST_MEMORY_GIB` 或 `-Dreforge.host.memory.gib=<GiB>` 覆盖检测值；
- 日常局部回归推荐使用热 Daemon 入口 [`SimulationTest/tools/quick_test.py`](../SimulationTest/tools/quick_test.py)，公开场景与批量验证入口见 [`SimulationTest/README.md`](../SimulationTest/README.md)。
