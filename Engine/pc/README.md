# PC 客户端与打包入口 (`Engine/pc/`)

Windows LWJGL3 桌面客户端启动器与分发打包模块，共用 `core` 与 `client`（libGDX 1.13.1，Java 17 字节码，JDK 25 工具链）。总入口见 [Engine](../README.md) 与根 [README.md](../../README.md)。

## 构建与启动

在 `Engine/` 目录运行：

```powershell
# 直接运行桌面客户端
.\gradlew.bat :pc:run

# 打包完整 Windows 分发（附带公开示例场景与自有核心包）
.\gradlew.bat :pc:installDist

# 打包仅引擎分发（由用户外部指定内容包目录）
.\gradlew.bat :pc:installEngineOnlyDist
```

安装完成后，可在仓库根目录启动：

```powershell
.\Engine\pc\build\install\pc\bin\pc.bat
# 或仅引擎版：
.\Engine\pc\build\install\reforge-engine\bin\pc.bat
```

- `installDist` 包含启动脚本与依赖库，不包含 JRE，需本机可用的 `JAVA_HOME` 或 `PATH` 中的 Java（推荐使用 JDK 25）。
- 仅引擎分发的内容包组织示例见 [`SimulationTest/public/inputs/engine-only-packs/README.md`](../../SimulationTest/public/inputs/engine-only-packs/README.md)。

## 桌面回归

唯一 Gradle 构建根是 `Engine/`。回到仓库根目录，从 [quick_test.py](../../SimulationTest/tools/quick_test.py) 按类快筛，或用 [public_batch.py](../../SimulationTest/ci/public_batch.py) 跑公开矩阵。分层与回执见[测试说明](../../SimulationTest/README.md)。

```powershell
python -B SimulationTest/tools/quick_test.py --client CollisionBoxViewTest
python -B SimulationTest/ci/public_batch.py --kind gl-visual --pc CatalogVisualTest
```

第二条命令需要有 OpenGL 支持的桌面环境。

## 常用启动参数

| 参数 | 说明 |
| :--- | :--- |
| `--mode sandbox` | 启动模式（默认 `sandbox` 进入主菜单） |
| `--development true` | 开启开发/测试沙盒入口、`F3` / `F3+B/R/D/G/H` 调试视图与 `/` 沙盒控制台 |
| `--inputs <DIR>` | 显式指定玩法内容目录 |
| `--map <TMX>` | 预选遭遇战地图路径 |
| `--visuals placeholder\|original` | 临时覆盖本次运行的画面素材来源（不覆盖持久化设置） |
| `--original-assets <DIR>` | 临时指定用户本地合法原版素材目录（只读扫描，不修改原目录） |
| `--diagnostics false` | 关闭逐帧 JSONL 诊断落盘（推荐用于压测与日常运行） |
| `--evidence <DIR>` | 将运行诊断与清单写入指定新目录 |

## 画面素材与资源包

- 默认随包使用完全自有的**公开占位素材**，开箱即玩，不要求准备任何外部原版文件。
- 若本机持有合法的原版 *Rusted Warfare* 文件，可在游戏内 `设置 -> 资源包` 导入本地目录，或启动时通过 `--original-assets "<目录>"` 临时启用。
- 原目录仅以只读方式扫描，提取的私有缓存与用户设置存放在 `%LOCALAPPDATA%\RustedWarfare-Reforge\`，不会写回原目录，也不会随公开仓库分发。

## 操控与玩法功能

完整 RTS 群选、多厂同步排单、常显全局待建蓝图（`B`/`Q`/`C`/`R`/`Shift`/`Tab`/`Alt+右键`/`Delete`）、离线全 AI 观战（`` ` ``/`0`/`1–9` 视角热切、对比条与 `8×` 加速）及快捷键速查表见根 [README.md](../../README.md#3-controls--hotkey-reference--操作与快捷键速查)。
