<p align="left">
  <img src="Engine/client/src/main/resources/icons/app-icon-128.png" alt="RustedWarfare-Reforge Official Icon" width="72" height="72">
</p>

# RustedWarfare-Reforge

> **Independent Kotlin RTS Engine & Client (`v0.11.24` · `1.0 RC` Candidate)**<br>
> 独立 Kotlin 即时战略引擎与多端客户端——不依赖任何原版运行时，离线本地权威模拟，支持外部内容包与可选用户自备素材。有时间我自己重写一下（）这AI自己给我补的README，我都没时间自己去写。

---

## 1. Project Overview & `1.0 RC` Scope / 项目定位与边界

`RustedWarfare-Reforge` is an independent clean-room RTS engine written in Kotlin (JVM 17 bytecode, built with JDK 25 / Gradle 9.3.1 / libGDX 1.13.1).

- **Independent Core (`Engine/core`)**: Pure headless deterministic simulation (movement, flow-field & funnel pathfinding, fog of war & knowledge isolation, combat, production, upgrades, modular attachments, nukes, global construction blueprint pool with multi-builder scheduling, and skirmish AI). Zero dependency on any original game runtime.
- **Shared Client (`Engine/client`)**: Unified libGDX UI & renderer for out-game lobby/map picker/settings/pack manager and in-game RTS HUD, global blueprint planning overlay, and offline all-AI spectator mode.
- **Supported Targets**:
  - **Windows PC (`Engine/pc`)**: LWJGL3 desktop client & distributable package (`:pc:installDist`, `:pc:installEngineOnlyDist`).
  - **Android (`Engine/android`)**: Touch client with **automatic external mouse/keyboard takeover** (attaching a physical mouse or keyboard hides all touch overlays and restores desktop hotkeys/UX).
  - **Linux Dedicated Server (`Engine/server`)**: Planned multiplayer authoritative server module (current `1.0 RC` focuses on offline skirmish, free sandbox, and all-AI spectator).
- **Strict Information Isolation (`ADR-015`)**: In any match with a human participant, fog-of-war, unexplored terrain, enemy economy, and hidden queues are strictly isolated inside the core projector. Real-time full-map view and scoreboard are only permitted in pure all-AI offline spectator matches or after match completion.

---

## 2. 5-Minute Quick Start / 快速上手

### Prerequisites / 环境要求

- **JDK 25** (required by Gradle toolchain; compiles Java 17 bytecode)
- **Windows 10/11 (x64)** for desktop client; **Android SDK (API 34 + Build Tools 36.0.0)** if building the Android APK
- **Python 3.10+** (standard library only) for test runners and verification scripts

### Build & Run Desktop Client / 构建与运行 Windows 客户端

```powershell
# 1. Run directly from the Engine Gradle root
cd Engine
.\gradlew.bat :pc:run

# 2. Or build a standalone Windows distribution (includes built-in public maps & content)
.\gradlew.bat :pc:installDist
.\pc\build\install\pc\bin\pc.bat

# 3. Engine-only distribution (bring your own external content packs)
.\gradlew.bat :pc:installEngineOnlyDist

# 4. One-click native Windows portable .exe bundle (JDK 25 jpackage + jlink, defaults to Desktop, zero .bat inside)
python -B Decompile/tools/package_portable_windows.py --smoke-test
# Or double-click Decompile/tools/一键打包绿色版.bat (pass --zip only if you also want a .zip archive; pass --output <dir> to override Desktop)
```

- **3 Clicks to Battle**: Launch `RustedWarfare-Reforge.exe` → `Skirmish` (`遭遇战`) → `Start Match` (`开始对战`, out-of-the-box 1v1 `NORMAL` AI + `$4,000`).
- **All-AI Spectator Arena**: In `Skirmish`, toggle `Spectator (All-AI)` (`观战席 (全 AI)`), add 2–10 AI seats, pick `FFA` or teams, and click `Start Spectating` (`开始观战`).
- **Developer / Sandbox Mode**: Toggle `Developer Mode` (`开发者模式`) in Skirmish `More Settings` (`更多设置`, locked per match) or pass `--development true` to unlock `F3` / `F3+B/R/D/G/H` debug overlays and the `/` sandbox console.

### Build Android Debug APK / 构建 Android 调试包

```powershell
$env:ANDROID_HOME = "<path-to-android-sdk>"
cd Engine
.\gradlew.bat :android:assembleDebug
# APK output: Engine/android/build/outputs/apk/debug/android-debug.apk
```

---

## 3. Controls & Hotkey Reference / 操作与快捷键速查

### Standard RTS Controls / 常规 RTS 操控

| Input / Hotkey | Action / 功能 |
| :--- | :--- |
| `Left Click` / `Drag` | Select unit(s) / Box-select friendly units |
| `Shift + Left Click / Drag` | Toggle unit in selection / Add box to selection |
| `Ctrl + Left Click` / `Double Click` | Select all visible same-type friendly units (`+Shift` to append) |
| `HUD Type Chip` (`Click` / `Ctrl+Click` or `Double` / `Shift+Click` or `Right`) | Focus primary type / Keep only type / Remove type from selection (Touch: `0.45s` long-press to remove) |
| `Right Click` (ground / enemy / ally) | Move / Attack / Assist-build or repair (`Shift` queues waypoints; `Alt` cohort escort move; multi-selected factories set unified rally) |
| `Ctrl + 1..9, 0` / `Shift+Ctrl` / `Alt+Ctrl` | Save control group / Append to group / Steal units into group |
| `1..9, 0` (double-tap or re-press active) | Recall control group / Center camera on group |
| `S` / `A` / `P` / `G` / `D` | Stop / Attack-Move / Patrol / Guard / **Hold Position** (`原地坚守`) |
| `.` (Period) | Cycle through idle builders & center camera (also clickable top-left badge) |
| `F2` | Select all completed combat units |
| `H` | Center camera on primary base / Command Center |
| `WASD` / Arrow Keys / Middle Drag / Wheel | Pan camera & damped `Zoom-to-Cursor` |
| `Alt` (Hold) | Temporarily show all unit health bars (or set `Health Bars: Always` in Settings) |
| `Space` / `Backspace` / `T` or `Enter` / `ESC` | Pause / Alert quick-jump (reverse-chronological cycling, zero conflict with `Space` pause) / Open message feed history / Layered cancel or pause menu |
| `Alt + F` (or minimap bottom-right toggle button) | Toggle minimap color mode between Faction colors (`阵营色`) and Friend/Foe 3-color (`敌我三色`, persisted) |

### Global Blueprints & MDT-Style Planning / 全局待建蓝图与规划工具

All building plans live in a player-wide blueprint pool with zero upfront cost until a builder lays the foundation. Idle builders are deterministically scheduled across blueprints with automatic tier-predecessor placement and auto-upgrade chains.

| Hotkey | Action / 功能 |
| :--- | :--- |
| `B` | Toggle Global Build Panel (or click the compact `B` button on the credits row when any builder is alive; empty selection HUD stays uncluttered) |
| `Q` / `Shift + Q` | Eyedropper (`吸管`): pick building under cursor / Force T1 base tier |
| `C` / `Shift + C` | Area Copy (`区域复制`): drag-select buildings to stamp a composite template / Force T1 base tier |
| `R` / `Shift + R` | Rebuild Destroyed (`快速重建`): highlight & restore up to 64 destroyed completed buildings / Force T1 base tier |
| `Tab` (during placement / stamp / rebuild) | Toggle live preview between target high-tier building and T1 base tier |
| `Right Click` on blueprint (with builders selected) | Expedite blueprint (`加急施工`) — normal right-click in planning mode exits cleanly without accidental deletion |
| `Alt + Right Click` (click or drag) | Cancel single/box blueprints first, or erase stale own destroyed building ruin markers (`R` mode or fallback when no blueprint is hit) |
| `Delete` | 3-state delete: cancel selected blueprint / cancel under-construction building (refund) / dispatch reclaimable builder to reclaim completed building |

### Offline All-AI Spectator Controls / 离线全 AI 观战快捷键

| Hotkey / Control | Action / 功能 |
| :--- | :--- |
| `` ` `` or `0` | Full-map no-fog view (`全图无迷雾`) |
| `1` – `9` | Switch live fog-of-war perspective to seat `1`–`9` |
| Top Bar `1×` / `2×` / `4×` / `8×`, `+` / `-` | Select or step through offline simulation speeds in skirmish, sandbox and spectator mode |
| Top-Left Scoreboard Header | Collapse / expand live per-seat credits, income rate, mobile & building counts |
| `Left Click` any unit / factory | Read-only inspection of HP, shields, cargo, and active production/upgrade queues |

### Android Touch & External Keyboard/Mouse / Android 触控与键鼠接管

- **Settings → Input Mode**: `Auto` (default) / `Touch` / `Keyboard & Mouse`.
- In `Auto` mode on Android, attaching a physical USB or Bluetooth mouse/keyboard automatically hides the virtual camera joystick, touch control-group empty slots, touch preview card, and touch debug triggers, and restores desktop hotkeys and tooltips.

---

## 4. Visual Assets & Content Packs / 素材合规与内容扩展

- **Default Built-In Placeholder Visuals**: The repository ships exclusively with self-owned public placeholder visuals, public maps, and a self-owned core unit pack (`Engine/core/src/main/resources/content/reforge-core`). No copyrighted third-party binaries or assets are distributed here.
- **Optional User-Owned Original Assets**: If you own a legal copy of *Rusted Warfare* on your machine, you may optionally point the client to your local installation directory via `Settings -> Resource Packs` or CLI `--original-assets "<your-local-path>"`. The source directory is treated as strictly read-only, and extracted private caches stay under your local user AppData folder (`%LOCALAPPDATA%\RustedWarfare-Reforge\`).
- **Custom Content Packs**: Supports external INI / JSON / Hjson unit and expansion packs via `Settings -> Content Packs`. See [`SimulationTest/public/inputs/engine-only-packs/README.md`](SimulationTest/public/inputs/engine-only-packs/README.md) for pack layout examples.

---

## 5. Testing & Low-Memory Concurrency Guardrails / 测试与低配机并发保护

### Single-root test runner

Run from the repository root with JDK 25, Python 3.13 and the Android SDK. Gradle lives in `Engine/`. Public inputs stay in `SimulationTest/public/`. Missing public files fail the run. Both Python entry points use the same discovery, fixture and execution checks. Use a fresh directory for each explicit `--output`.

```powershell
# Fast warm-daemon targeted tests
python -B SimulationTest/tools/quick_test.py --core <TestClass>
python -B SimulationTest/tools/quick_test.py --client <TestClass>

# Named public mechanism suite
python -B SimulationTest/tools/quick_test.py --suite production-combat

# Regular JVM tests, Android host tests and short scenarios
python -B SimulationTest/ci/public_batch.py --kind pr --shards 7 --mechanism-shards 4
python -B SimulationTest/ci/public_batch.py --kind python
# Short and long scenarios, including equivalent content formats
python -B SimulationTest/tools/quick_test.py --kind all --all-formats --scenario-test PublicScenariosTest
# Production dependency graph and final archive checks
.\Engine\gradlew.bat -p Engine detekt verifyRuntimePurity
python -B Engine/verify_release.py --desktop <portable.zip> --apk <application.apk>
```

The regular scenario matrix contains 93 short and 17 long cases. Use `--kind all` for regular plus long coverage. With `--all-formats` the matrix expands to 213 short and 33 long cases. Successful Core and Session cases check observations in memory. Archive replay tests still exercise disk I/O. CI compares compiled tests with JUnit discovery, splits by measured duration and checks the exact set of successful cases. Timing benchmarks and real OpenGL checks are separate selections.

### Adaptive Intensity & Low-RAM Host Protection (`<= 16.5 GiB` Machines)

Running `./gradlew test` directly across multiple Gradle subprojects on `<= 16 GiB` laptops can otherwise spawn too many concurrent test JVMs and trigger heavy swap thrashing. The single Gradle root (`Engine/`, including `:research`) and both Python runners share unified adaptive intensity tiers (`eco` / `balanced` / `full` / `auto`) with a dual-factor physical RAM clamp over `(totalGiB, availGiB)`:

| Host Profile / Mode | Effective Tier | Resident Test JVMs Cap | Build / Test Workers | Concurrent Gradle `Test` Tasks |
| :--- | :--- | :--- | :--- | :--- |
| `<= 12 GiB` total RAM | `eco` + hard clamp | `1` | `<= 2` | `1` (serialized via `engineLowMemoryTestGate`) |
| `<= 16.5 GiB` total RAM (16 GB laptops) | `eco` + hard clamp | `<= 2` (`1` if `availGiB < 9`) | `<= 3` | `1` (serialized via `engineLowMemoryTestGate`) |
| AC default (`> 16.5 GiB` & `availGiB >= 8`) | `balanced` (65% CPU cap) | `<= 4` (clamped by live `availGiB`) | `8` / `6` | `2` |
| Explicit `--intensity full` (`>= 31 GiB`) | `full` (85% CPU cap) | `<= 8` (clamped by live `availGiB`) | `12` / `8` | `3` |

You can simulate or override detected memory at any time without editing build files (pass `-Preforge.allow.memory.overcommit=true` only if intentionally bypassing the physical clamp):

```powershell
$env:REFORGE_HOST_MEMORY_GIB = "16"
$env:REFORGE_HOST_AVAIL_MEMORY_GIB = "8"
.\gradlew.bat :core:test :client:test
# Or pass as JVM system properties:
.\gradlew.bat "-Dreforge.host.memory.gib=16" "-Dreforge.host.avail.memory.gib=8" :core:test :client:test
```

---

## 6. Repository Map / 仓库目录导览

| Path | Description |
| :--- | :--- |
| [`Engine/README.md`](Engine/README.md) | Multi-module Kotlin engine & Gradle build guide (`core`, `client`, `pc`, `android`, `server`) |
| [`Engine/pc/README.md`](Engine/pc/README.md) | Windows LWJGL3 client packaging, CLI flags & visual pack usage |
| [`Engine/android/README.md`](Engine/android/README.md) | Android build, APK verification & host-side sandbox checks |
| [`SimulationTest/README.md`](SimulationTest/README.md) | Automated simulation suites, scenario runner & stress tools |
| [`CHANGELOG.md`](CHANGELOG.md) | Detailed release & milestone changelog |
| [`LICENSE`](LICENSE) / [`NOTICE`](NOTICE) | Apache License 2.0 terms and copyright/attribution notice (`Copyright 2026 Fauston Morus`) |

---

## 7. Known Limitations & License / 已知限制与开源许可

- **License (`Apache-2.0`)**:
  - All self-owned engine, client, and tooling source code in this repository is licensed under the **Apache License, Version 2.0** — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE) (`Copyright 2026 Fauston Morus`).
- **Known Limitations (`1.0 RC`)**:
  - Online multiplayer networking & Linux dedicated server (`Engine/server`) are scheduled post-`1.0 RC`; current release provides full offline skirmish, free sandbox, and offline all-AI spectator mode.
  - Android physical device testing with external USB/Bluetooth mouse & keyboard hot-plug is verified via JVM unit tests, host checks, and desktop Android-simulation GL captures; device-specific OEM quirks may still vary.
- **Third-Party Open-Source Components & Built-In Audio**:
  - Built with Kotlin & Kotlin Standard Library (Apache 2.0), libGDX & gdx-freetype (Apache 2.0), LWJGL 3 (BSD-3-Clause), `org.hjson:hjson` (MIT), `kotlinx-serialization-json` (Apache 2.0), JUnit 5 (EPL 2.0), and bundled fonts (Noto Sans SC / JetBrains Mono under SIL OFL 1.1). Full bundled notice files are packaged in the PC and Android distributions.
  - Built-in public sound effects (`Engine/client/src/main/resources/sounds/*.wav`) are deterministically synthesized from verified `CC0 1.0 Universal` samples; full provenance is recorded in [`Engine/client/src/main/resources/sounds/THIRD_PARTY_AUDIO.md`](Engine/client/src/main/resources/sounds/THIRD_PARTY_AUDIO.md).
- **User-Supplied Original Assets & Affiliation Notice**:
  - Optional user-owned *Rusted Warfare* assets referenced locally via `--original-assets` or `Settings -> Resource Packs` are strictly excluded from this repository's Apache-2.0 license and distribution scope.
  - This project is an independent clean-room reimplementation and is not affiliated with or endorsed by Corroding Games.

---

## 8. Research Benchmark & Citation / 科研评测基准与学术引用

RustedWarfare-Reforge ships a pure-headless, zero-OpenGL research module (`:Engine:research`) together with **`RWRE-Bench v1`** (100% self-owned Apache-2.0 procedural maps + built-in `reforge:core` unit pack, zero commercial asset dependency):

- **Track A (Kinematics & Multi-Agent Navigation)**: Pluggable `LocalAvoidancePolicy` / `FlowCostModulator`, public 2D/3D `OrcaLinearProgram`, 4-dimension metrics (`KinematicsMetrics`), `ExperimentManifest.json`, and compact deterministic micro-replays (`CompactMicroReplay`).
- **Track B (Imperfect-Information Search & Tournaments)**: Physically fog-scrubbed `SimulationContext.forkForForwardSearch` (zero hidden-enemy leak & zero parent-world pollution), `ForwardSearchRolloutEvaluator`, and multi-seed side-swapping Round-Robin / Elo `TournamentRunner`.
- **Track C (Cross-Language RL / Planning Environment)**: `ResearchEnvironment` with 3-tier action space (atomic commands, shared flow-field group orders, global construction blueprints), strict `PlayerAuthorizedObservation` vs `OmniscientEvalMetrics` separation, illegal-command rejection accounting, zero-copy primitive `FlatObservationBuffer` (`FloatArray`/`IntArray`/`DoubleArray`), and the zero-dependency Python stdlib JSONL client in `Engine/research/python/`.

```bash
# Run headless Kotlin research tests & materialize worker classpath
./Engine/gradlew -p Engine :research:test :research:writeWorkerClasspath

# Run pure standard-library Python bridge verification
python -B -m unittest discover -s Engine/research/python/tests
```

If you use RustedWarfare-Reforge or `RWRE-Bench v1` in academic work, please cite using [`CITATION.cff`](CITATION.cff) or:

```bibtex
@software{sun_rustedwarfare_reforge,
  author  = {Sun, Sijie},
  title   = {RustedWarfare-Reforge: Headless Deterministic RTS Kinematics and Multi-Agent Research Platform},
  version = {0.11.24},
  year    = {2026},
  license = {Apache-2.0},
  url     = {https://github.com/Morus-Fauston/RustedWarfare-Reforge}
}
```
