# 模拟测试与公开回归

[Engine](../Engine/README.md) 是唯一 Gradle 构建根。场景测试由 [scenario-test](../Engine/scenario-test/) 运行。本目录维护[公开输入](public/inputs/)、测试选择、资源预算与回执核对。桌面启动参数见 [PC 客户端](../Engine/pc/README.md)，默认模式为 `--mode sandbox`。

## 按类快筛

从仓库根目录执行。使用 JDK 25、Python 3.13，包含 Android 的任务还需配置 Android SDK。让 Gradle Daemon 在一轮开发期间保持热驻。

```powershell
python -B SimulationTest/tools/quick_test.py --core DiagnosticSceneProjectorTest --client CollisionBoxViewTest
python -B SimulationTest/tools/quick_test.py --core CoreSeamAndLazyObservationTest
```

[quick_test.py](tools/quick_test.py) 与批量入口共享发现和执行逻辑。本地常规类选择可在同一夹具、同一执行环境下一次构建完成。混合选择先发现再分组。定向快筛可复用输入指纹，缓存以相对路径、长度与纳秒修改时间判断变化。若工具原位改写文件并保留长度和时间，请用完整批次复核。

## 分层执行

```powershell
python -B SimulationTest/ci/public_batch.py --kind pr
python -B SimulationTest/ci/public_batch.py --kind long
python -B SimulationTest/ci/public_batch.py --kind all
python -B SimulationTest/ci/public_batch.py --kind all --all-formats --scenario-test PublicScenariosTest
python -B SimulationTest/ci/public_batch.py --kind python
```

| 选择 | 覆盖 |
| --- | --- |
| `pr` | 常规机制和短场景 |
| `long` | 连续长场景 |
| `all` | 上述两层的 JVM 测试，默认按代表格式运行 |
| `--all-formats` | 展开全部格式。上例限定公开场景，去掉类筛选可覆盖其他三格式测试 |
| `python` | 按文件运行 Python 测试，需要独占的文件单独执行 |
| `gl-visual` | 需要真实桌面和 OpenGL 的窗口回归 |
| `heavy-bench` | 单列的重型基准 |

[public_batch.py](ci/public_batch.py) 默认采用 `--schedule-mode unified`，按预算在构建内调度。可用 `--schedule-mode static` 做对照。用 `--test-forks` 请求每个任务的并发上限（1 至 4），实际并发受主机预算约束。不要同时启动多个写同一构建目录的 Gradle 进程。

完整 JVM 批次和 CI 在执行前后核对输入的全字节 SHA-256。按控制台的 `Ledger` 路径检查计划和回执，确认无遗漏、重复、跳过或失败。场景按拍在内存中核对，常规运行无需生成完整诊断轨迹。公开回归只使用可分发输入，覆盖范围不包括原版兼容性、实体设备或实际联网。
