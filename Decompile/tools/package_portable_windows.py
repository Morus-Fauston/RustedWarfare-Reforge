#!/usr/bin/env python3
"""One-click native Windows x64 portable .exe packager for RustedWarfare-Reforge.

Builds a completely self-contained, zero-install Windows x64 portable folder (and optional .zip)
powered by JDK 25 `jlink` + `jpackage --type app-image`:
  - Native Windows GUI executable `RustedWarfare-Reforge.exe` (double-click, zero console flash)
  - Optional diagnostic console executable `RustedWarfare-Reforge-Console.exe` (`--add-launcher` + `win-console=true`)
  - Strictly ZERO `.bat` launchers inside the packaged bundle
  - Stripped custom Java 25 JRE via `jlink` (no system Java installation required)
  - Native portable `userdata/` self-redirection (`-Dreforge.portable=true` + `portable.mode`, zero C-drive pollution)
  - Automatic detection of bundled `Rusted Warfare/game-lib.jar` in private internal-test builds
  - Defaults to current user's Windows Desktop (`%USERPROFILE%\\Desktop\\RustedWarfare-Reforge-<ver>-win64-<edition>\\`)
    without generating an extra `.zip` unless `--zip` is explicitly passed (`--output` overrides output parent)
  - End-to-end real-GL offscreen `--smoke-test` launching the actual packaged `RustedWarfare-Reforge.exe`
    from a relocated temp directory containing Chinese characters and spaces
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path
from typing import Any

JLINK_MODULES = (
    "java.base",
    "java.desktop",
    "java.logging",
    "java.management",
    "java.xml",
    "jdk.management",
    "jdk.unsupported",
    "jdk.zipfs",
)

APP_NAME = "RustedWarfare-Reforge"
MAIN_EXE_NAME = f"{APP_NAME}.exe"
CONSOLE_LAUNCHER_NAME = f"{APP_NAME}-Console"
CONSOLE_EXE_NAME = f"{CONSOLE_LAUNCHER_NAME}.exe"
MAIN_CLASS = "com.rustedwarfare.reforge.pc.WindowsLauncherKt"
PORTABLE_MARKER_FILE = "portable.mode"

ORIGINAL_SUBDIRS = ("assets", "res")
ORIGINAL_REQUIRED_FILE = "game-lib.jar"


def detect_display_version(repo: Path) -> str:
    ver_file = (
        repo
        / "Engine"
        / "client"
        / "src"
        / "main"
        / "kotlin"
        / "com"
        / "rustedwarfare"
        / "reforge"
        / "client"
        / "ReforgeVersion.kt"
    )
    if ver_file.is_file():
        text = ver_file.read_text(encoding="utf-8")
        m = re.search(r'DISPLAY_VERSION\s*:\s*String\s*=\s*"([^"]+)"', text)
        if m:
            return m.group(1).strip()
    return "dev"


def format_jpackage_app_version(display_version: str) -> str:
    """Converts a display label like 'v0.8.18' into a jpackage-compatible numeric version.

    JDK `jpackage` requires MAJOR[.MINOR[.PATCH]] with numeric components and MAJOR >= 1 on
    Windows app-image/EXE metadata when major is 0 on some JDK builds; preserve exact numeric
    components when MAJOR >= 1 and normalize 0.x.y cleanly if needed, keeping valid digits only.
    """
    m = re.search(r"(\d+)(?:\.(\d+))?(?:\.(\d+))?", display_version.strip())
    if not m:
        return "1.0.0"
    major = int(m.group(1))
    minor = int(m.group(2)) if m.group(2) is not None else 0
    patch = int(m.group(3)) if m.group(3) is not None else 0
    if major == 0 and minor == 0 and patch == 0:
        return "1.0.0"
    return f"{major}.{minor}.{patch}"


def default_output_parent(repo: Path, userprofile: str | None = None) -> Path:
    """Prefers current Windows user Desktop when present; falls back to Engine/pc/build/portable."""
    if os.name == "nt":
        profile_str = userprofile if userprofile is not None else os.environ.get("USERPROFILE")
        if profile_str:
            desktop = Path(profile_str) / "Desktop"
            if desktop.is_dir():
                return desktop.resolve()
        home_desktop = Path.home() / "Desktop"
        if home_desktop.is_dir():
            return home_desktop.resolve()
    return (repo / "Engine" / "pc" / "build" / "portable").resolve()


def resolve_jdk_home(explicit: str | None = None) -> Path:
    candidates: list[Path] = []
    if explicit:
        candidates.append(Path(explicit))
    env_home = os.environ.get("JAVA_HOME")
    if env_home:
        candidates.append(Path(env_home))
    ms_root = Path(r"C:\Program Files\Microsoft")
    if ms_root.is_dir():
        for p in sorted(ms_root.glob("jdk-25*"), reverse=True):
            candidates.append(p)
        for p in sorted(ms_root.glob("jdk-*"), reverse=True):
            candidates.append(p)
    java_in_path = shutil.which("java")
    if java_in_path:
        candidates.append(Path(java_in_path).resolve().parent.parent)

    ext = ".exe" if os.name == "nt" else ""
    for cand in candidates:
        jlink = cand / "bin" / f"jlink{ext}"
        jpackage = cand / "bin" / f"jpackage{ext}"
        if jlink.is_file() and jpackage.is_file():
            return cand.resolve()
    raise RuntimeError(
        "Unable to locate a JDK with jlink and jpackage (tried --jdk, JAVA_HOME, C:\\Program Files\\Microsoft\\jdk-25*, PATH)."
    )


def find_main_jar(lib_dir: Path) -> str:
    """Locates the PC launcher JAR inside Gradle :pc:installDist's lib/ directory."""
    jars = sorted(p.name for p in lib_dir.glob("*.jar"))
    for exact in ("pc.jar", "RustedWarfare-Reforge.jar"):
        if exact in jars:
            return exact
    for name in jars:
        if re.fullmatch(r"pc(?:-[0-9A-Za-z._-]+)?\.jar", name):
            return name
    raise RuntimeError(f"Unable to locate PC main JAR in {lib_dir} (found: {jars[:10]})")


def run_gradle_install_dist(repo: Path, jdk_home: Path, stop_daemon_after: bool) -> None:
    engine_dir = repo / "Engine"
    gradlew = engine_dir / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if not gradlew.is_file():
        raise RuntimeError(f"Gradle wrapper not found: {gradlew}")
    env = dict(os.environ, JAVA_HOME=str(jdk_home))
    print(f"[1/6] Building :pc:installDist in {engine_dir} ...")
    subprocess.run([str(gradlew), ":pc:installDist"], cwd=str(engine_dir), env=env, check=True)
    if stop_daemon_after:
        subprocess.run([str(gradlew), "--stop"], cwd=str(engine_dir), env=env, check=False)


def _remove_tree_force(path: Path) -> None:
    """Recursively remove a directory tree, clearing Windows read-only attributes set by jpackage."""
    if not path.exists():
        return

    def _on_readonly(func: Any, target: str, _exc: Any) -> None:
        os.chmod(target, stat.S_IWRITE | stat.S_IREAD)
        func(target)

    if sys.version_info >= (3, 12):
        shutil.rmtree(path, onexc=_on_readonly)
    else:
        shutil.rmtree(path, onerror=_on_readonly)


def _clear_readonly_tree(directory: Path) -> None:
    """Recursively clear read-only bits on a jpackage output tree before cross-drive move or user operations."""
    if not directory.exists():
        return
    for item in [directory, *directory.rglob("*")]:
        try:
            mode = item.stat().st_mode
            if not (mode & stat.S_IWRITE):
                os.chmod(item, mode | stat.S_IWRITE)
        except OSError:
            pass


def build_jlink_runtime(jdk_home: Path, runtime_dir: Path) -> None:
    ext = ".exe" if os.name == "nt" else ""
    jlink = jdk_home / "bin" / f"jlink{ext}"
    if runtime_dir.exists():
        _remove_tree_force(runtime_dir)
    print(f"[2/6] Building stripped Java 25 runtime via jlink -> {runtime_dir} ...")
    cmd = [
        str(jlink),
        "--add-modules",
        ",".join(JLINK_MODULES),
        "--no-header-files",
        "--no-man-pages",
        "--compress=zip-6",
        "--output",
        str(runtime_dir),
    ]
    subprocess.run(cmd, check=True)
    javaw = runtime_dir / "bin" / ("javaw.exe" if os.name == "nt" else "java")
    if not javaw.is_file():
        raise RuntimeError(f"jlink runtime missing launcher binary: {javaw}")


def build_jpackage_command(
    jpackage_bin: Path,
    dest_dir: Path,
    input_dir: Path,
    runtime_dir: Path,
    main_jar: str,
    app_version: str,
    console_props_path: Path,
) -> list[str]:
    return [
        str(jpackage_bin),
        "--type",
        "app-image",
        "--dest",
        str(dest_dir),
        "--name",
        APP_NAME,
        "--app-version",
        app_version,
        "--vendor",
        "Fauston Morus & Rust Tech",
        "--description",
        "RustedWarfare-Reforge Windows Portable Client",
        "--input",
        str(input_dir),
        "--main-jar",
        main_jar,
        "--main-class",
        MAIN_CLASS,
        "--runtime-image",
        str(runtime_dir),
        "--java-options",
        "--enable-native-access=ALL-UNNAMED",
        "--java-options",
        "-XX:+UseG1GC",
        "--java-options",
        "-XX:MaxGCPauseMillis=12",
        "--java-options",
        "-Xms256m",
        "--java-options",
        "-Xmx2048m",
        "--java-options",
        "-Dreforge.portable=true",
        "--add-launcher",
        f"{CONSOLE_LAUNCHER_NAME}={console_props_path}",
    ]


def build_jpackage_app_image(
    repo: Path,
    jdk_home: Path,
    target_dir: Path,
    display_version: str,
) -> None:
    dist_dir = repo / "Engine" / "pc" / "build" / "install" / "pc"
    lib_src = dist_dir / "lib"
    if not lib_src.is_dir():
        raise RuntimeError(f"Missing :pc:installDist output: {lib_src} (remove --skip-gradle-build to build)")
    main_jar = find_main_jar(lib_src)
    ext = ".exe" if os.name == "nt" else ""
    jpackage_bin = jdk_home / "bin" / f"jpackage{ext}"
    app_version = format_jpackage_app_version(display_version)

    # Use an ASCII temp staging folder so jpackage never trips on non-ASCII Windows Desktop paths.
    with tempfile.TemporaryDirectory(prefix="reforge-jpackage-stage-") as stage_str:
        stage_root = Path(stage_str)
        staging_runtime = stage_root / "runtime"
        staging_input = stage_root / "input"
        staging_dest = stage_root / "dest"
        staging_dest.mkdir(parents=True, exist_ok=True)

        build_jlink_runtime(jdk_home, staging_runtime)

        print(f"[3/6] Staging PC jars ({main_jar}) and invoking jpackage --type app-image ...")
        shutil.copytree(lib_src, staging_input)
        console_props = stage_root / "console-launcher.properties"
        console_props.write_text("win-console=true\n", encoding="utf-8")

        cmd = build_jpackage_command(
            jpackage_bin=jpackage_bin,
            dest_dir=staging_dest,
            input_dir=staging_input,
            runtime_dir=staging_runtime,
            main_jar=main_jar,
            app_version=app_version,
            console_props_path=console_props,
        )
        res = subprocess.run(cmd, capture_output=True, text=True)
        if res.returncode != 0:
            # Some Windows jpackage versions reject 0.x.y in PE version resource; retry with 1.0.0 if major==0.
            if app_version.startswith("0."):
                retry_cmd = build_jpackage_command(
                    jpackage_bin=jpackage_bin,
                    dest_dir=staging_dest,
                    input_dir=staging_input,
                    runtime_dir=staging_runtime,
                    main_jar=main_jar,
                    app_version="1.0.0",
                    console_props_path=console_props,
                )
                if (staging_dest / APP_NAME).exists():
                    _remove_tree_force(staging_dest / APP_NAME)
                res2 = subprocess.run(retry_cmd, capture_output=True, text=True)
                if res2.returncode != 0:
                    raise RuntimeError(
                        f"jpackage failed (rc={res2.returncode})\nSTDOUT:\n{res2.stdout}\nSTDERR:\n{res2.stderr}"
                    )
            else:
                raise RuntimeError(
                    f"jpackage failed (rc={res.returncode})\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
                )

        produced_dir = staging_dest / APP_NAME
        if not produced_dir.is_dir():
            raise RuntimeError(f"jpackage completed without expected app-image dir: {produced_dir}")

        # Clear read-only attributes BEFORE shutil.move so cross-drive moves (e.g. C:\Temp -> D:\...)
        # do not fail with PermissionError when shutil.move falls back to copytree + rmtree(src).
        _clear_readonly_tree(produced_dir)
        if target_dir.exists():
            _remove_tree_force(target_dir)
        target_dir.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(produced_dir), str(target_dir))
        _clear_readonly_tree(target_dir)

    scenarios_src = dist_dir / "test-scenarios"
    if scenarios_src.is_dir():
        shutil.copytree(scenarios_src, target_dir / "test-scenarios")


def copy_original_assets(original_dir: Path, target_dir: Path) -> dict[str, Any]:
    src = original_dir.resolve()
    jar = src / ORIGINAL_REQUIRED_FILE
    if not jar.is_file():
        raise RuntimeError(
            f"Original PC asset directory missing '{ORIGINAL_REQUIRED_FILE}': {src}"
        )
    dest = target_dir / "Rusted Warfare"
    dest.mkdir(parents=True, exist_ok=True)
    print(f"[4/6] Bundling private internal-test original assets from {src} -> {dest} ...")
    shutil.copy2(jar, dest / ORIGINAL_REQUIRED_FILE)
    file_count = 1
    total_bytes = jar.stat().st_size
    for sub in ORIGINAL_SUBDIRS:
        sub_src = src / sub
        if not sub_src.is_dir():
            raise RuntimeError(f"Original PC asset directory missing '{sub}/': {src}")
        sub_dest = dest / sub
        shutil.copytree(sub_src, sub_dest)
        for f in sub_dest.rglob("*"):
            if f.is_file():
                file_count += 1
                total_bytes += f.stat().st_size
    return {
        "bundled": True,
        "sourceDir": str(src),
        "fileCount": file_count,
        "totalBytes": total_bytes,
    }


def write_portable_metadata_and_readme(target_dir: Path, version: str, include_original: bool) -> None:
    print(f"[5/6] Finalizing portable marker, userdata/ and README in {target_dir} ...")
    (target_dir / "userdata").mkdir(parents=True, exist_ok=True)
    (target_dir / PORTABLE_MARKER_FILE).write_text(
        f"portable=true\nversion={version}\n",
        encoding="utf-8",
        newline="\n",
    )

    edition_note = (
        "【私有内测版声明】本绿色包仅限内部测试使用，内置原版表现资源与官方遭遇战地图，请勿公开分发或上传至公开仓库。\r\n"
        if include_original
        else "【公开占位版】本绿色包仅包含自有占位表现资源，可在 设置 -> 资源包 中挂载个人合法原版目录。\r\n"
    )
    readme_text = (
        f"RustedWarfare-Reforge {version} Windows 64位原生绿色便携版\r\n"
        "============================================================\r\n\r\n"
        f"{edition_note}\r\n"
        "一、如何启动（原生 .exe · 免安装 Java · 解压即玩）\r\n"
        f"  1. 直接双击「{MAIN_EXE_NAME}」进入主菜单（原生无黑框，首次启动提取资源缓存约 1-2 秒）。\r\n"
        f"  2. 若遇到闪退或需要查看终端日志，请双击「{CONSOLE_EXE_NAME}」。\r\n"
        "  3. 需要 F3/F3+B/R/D/G/H 调试层或 `/` 沙盒控制台时，可在 遭遇战 -> 更多设置 开启「开发者模式」（本局锁定）。\r\n"
        "  4. 所有用户设置与资源缓存自动保存在同目录 userdata\\ 下，删除整个文件夹即可彻底卸载，不写入系统盘与注册表。\r\n"
        "  5. 同目录存在 Rusted Warfare\\game-lib.jar 时自动启用原版表现资源（CLI 传入 --visuals placeholder 可强制切换占位资源）。\r\n\r\n"
        "二、开箱推荐体验\r\n"
        "  - 3 步开战：主菜单 -> 遭遇战 -> 开始对战（默认 1v1 普通 AI + $4,000，内置同源真地貌自绘预览）。\r\n"
        "  - 全 AI 观战：遭遇战 -> 开启「观战席 (全 AI)」-> 增至 2-10 席 -> 混战/分队 -> 开始观战（支持 8x、视角热切 ` / 1-9 与中立结算）。\r\n\r\n"
        "三、常用快捷键速查\r\n"
        "  - 选区与编组：左键/框选 | Shift+左键增减 | Ctrl+左键或双击选同类 | Ctrl+1..9/0 编组（+Shift 追加 / +Alt 移入）\r\n"
        "  - 战斗与战术：S 停止 | A 攻击移动 | P 巡逻 | G 守卫 | D 原地坚守 | F2 全选战斗单位 | . 跳转闲置工兵 | H 回主基地 | Alt 按住全显血条\r\n"
        "  - 全局蓝图与规划：B 全局建造面板 | Q 吸管 | C 框选复制 | R 重建残迹 | Tab / Shift+Q/C/R 切高阶/T1 | 右键加急或退出 | Alt+右键删蓝图 | Delete 三态删除\r\n"
        "  - 离线观战：` 或 0 全图无迷雾 | 1-9 切单席实时迷雾视野 | 顶部 1x/2x/4x/8x 调速 | 左键只读检视任意阵营血量与队列\r\n"
        "  - 开发者调试（对局开启开发者模式或 --development true）：F3 调试面板 | F3+B 碰撞箱 | F3+R 路径 | F3+H 实时热点剖析 | / 沙盒指令台\r\n"
    )
    (target_dir / "启动说明.txt").write_text(readme_text, encoding="utf-8", newline="")


def validate_bundle_structure(target_dir: Path, include_original: bool) -> None:
    main_exe = target_dir / MAIN_EXE_NAME
    console_exe = target_dir / CONSOLE_EXE_NAME
    if not main_exe.is_file():
        raise RuntimeError(f"Portable bundle missing native launcher: {main_exe}")
    if not console_exe.is_file():
        raise RuntimeError(f"Portable bundle missing console launcher: {console_exe}")
    if not (target_dir / "app").is_dir():
        raise RuntimeError(f"Portable bundle missing jpackage app/ directory: {target_dir}")
    if not (target_dir / "runtime").is_dir():
        raise RuntimeError(f"Portable bundle missing jlink runtime/ directory: {target_dir}")
    if not (target_dir / PORTABLE_MARKER_FILE).is_file():
        raise RuntimeError(f"Portable bundle missing marker file: {target_dir / PORTABLE_MARKER_FILE}")
    bat_files = list(target_dir.rglob("*.bat"))
    if bat_files:
        raise RuntimeError(f"Portable bundle must contain ZERO .bat launchers, found: {bat_files}")
    if include_original and not (target_dir / "Rusted Warfare" / ORIGINAL_REQUIRED_FILE).is_file():
        raise RuntimeError("Internal bundle missing Rusted Warfare/game-lib.jar")


def _bridge_send(
    bridge_dir: Path,
    run_id: str,
    req_id: int,
    proc: subprocess.Popen[bytes],
    payload: dict[str, Any],
) -> dict[str, Any]:
    body = dict(payload, runId=run_id, id=req_id)
    tmp = bridge_dir / f"request-{req_id}.json.tmp"
    req = bridge_dir / f"request-{req_id}.json"
    resp = bridge_dir / f"response-{req_id}.json"
    tmp.write_text(json.dumps(body, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp, req)
    deadline = time.monotonic() + 45.0
    while time.monotonic() < deadline:
        if resp.is_file():
            try:
                data = json.loads(resp.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError):
                time.sleep(0.02)
                continue
            req.unlink(missing_ok=True)
            resp.unlink(missing_ok=True)
            if not data.get("ok", False):
                raise RuntimeError(f"Smoke test request #{req_id} failed: {data}")
            return data
        if proc.poll() is not None:
            raise RuntimeError(f"Portable client exited early during smoke test (rc={proc.returncode})")
        time.sleep(0.03)
    raise TimeoutError(f"Timed out waiting for portable smoke test response #{req_id}")


def smoke_test_portable(target_dir: Path, include_original: bool, zip_path: Path | None = None) -> dict[str, Any]:
    source_desc = str(zip_path) if zip_path is not None else str(target_dir)
    print(f"[6/6] Running real-GL offscreen native .exe smoke test from relocated Chinese+space copy ({source_desc}) ...")
    with tempfile.TemporaryDirectory(prefix="reforge-便携测试 空格-") as tmp_str:
        tmp_root = Path(tmp_str)
        if zip_path is not None and zip_path.is_file():
            with zipfile.ZipFile(zip_path, "r") as zf:
                zf.extractall(tmp_root)
            run_dir = tmp_root / target_dir.name
        else:
            run_dir = tmp_root / target_dir.name
            shutil.copytree(target_dir, run_dir)

        validate_bundle_structure(run_dir, include_original)

        native_exe = run_dir / MAIN_EXE_NAME
        ev_dir = tmp_root / "ev"
        canary_localappdata = tmp_root / "canary_localappdata"
        canary_localappdata.mkdir(parents=True, exist_ok=True)
        summary_path = tmp_root / "hotspot-summary.json"

        # Launch the real native .exe directly WITHOUT --visuals, WITHOUT --original-assets,
        # WITHOUT JAVA_HOME, and with LOCALAPPDATA pointed at an isolated canary directory to prove:
        # 1. Native .exe binds bundled jlink runtime/ with zero system Java dependency;
        # 2. Portable mode self-redirects userdata/ inside run_dir (zero canary_localappdata writes);
        # 3. Internal bundle auto-detects Rusted Warfare/game-lib.jar automatically!
        cli = [
            str(native_exe),
            "--mode",
            "sandbox",
            "--diagnostics",
            "false",
            "--background-input",
            "true",
            "--background-size",
            "1280x800",
            "--evidence",
            str(ev_dir),
            "--hotspot-summary",
            str(summary_path),
        ]
        if include_original:
            map_dir = run_dir / "Rusted Warfare" / "assets" / "maps" / "skirmish"
            sample_map = next(iter(sorted(map_dir.glob("*.tmx"))), None) if map_dir.is_dir() else None
            if sample_map is not None:
                cli.extend(["--map", str(sample_map)])

        stdout_log = tmp_root / "stdout.log"
        stderr_log = tmp_root / "stderr.log"
        env = {k: v for k, v in os.environ.items() if k.upper() != "JAVA_HOME"}
        env["LOCALAPPDATA"] = str(canary_localappdata)

        with stdout_log.open("wb") as out_f, stderr_log.open("wb") as err_f:
            proc = subprocess.Popen(cli, cwd=str(run_dir), env=env, stdout=out_f, stderr=err_f)
            try:
                bridge = ev_dir / "background-input"
                ready_file = bridge / "ready.json"
                deadline = time.monotonic() + 60.0
                while time.monotonic() < deadline:
                    if ready_file.is_file():
                        break
                    if proc.poll() is not None:
                        err_txt = stderr_log.read_text(encoding="utf-8", errors="replace")
                        out_txt = stdout_log.read_text(encoding="utf-8", errors="replace")
                        raise RuntimeError(
                            f"Native .exe smoke test exited before ready.json (rc={proc.returncode})\nSTDOUT:\n{out_txt}\nSTDERR:\n{err_txt}"
                        )
                    time.sleep(0.05)
                else:
                    raise TimeoutError("Timed out waiting for native .exe smoke test ready.json")

                ready = json.loads(ready_file.read_text(encoding="utf-8"))
                run_id = ready["runId"]
                req_id = 0

                def send(p: dict[str, Any]) -> dict[str, Any]:
                    nonlocal req_id
                    req_id += 1
                    return _bridge_send(bridge, run_id, req_id, proc, p)

                # Wait for menu/lobby ready & visuals prepared
                deadline = time.monotonic() + 90.0
                start_btn = None
                gen = int(ready["generation"])
                clicked_skirmish = False
                while time.monotonic() < deadline:
                    st = send({"action": "status"})
                    gen = int(st["generation"])
                    btns = st.get("uiButtons") or {}
                    if st.get("canStart") and not st.get("visualBusy") and "start-match" in btns:
                        start_btn = btns["start-match"]
                        break
                    if not clicked_skirmish and not st.get("visualBusy") and "skirmish-setup" in btns:
                        # Launches to Main Menu; click Skirmish (`遭遇战`) to enter Skirmish Lobby!
                        sk = btns["skirmish-setup"]
                        send({"action": "click", "generation": gen, "button": "left", "x": int(sk["x"]), "y": int(sk["y"])})
                        clicked_skirmish = True
                    time.sleep(0.1)
                if start_btn is None:
                    raise TimeoutError(f"Native .exe smoke test never reached canStart=true (lastButtons={list((btns or {}).keys())})")

                send({"action": "click", "generation": gen, "button": "left", "x": int(start_btn["x"]), "y": int(start_btn["y"])})
                deadline = time.monotonic() + 90.0
                match_st = None
                while time.monotonic() < deadline:
                    st = send({"action": "status"})
                    if st.get("loadError"):
                        raise RuntimeError(f"Native .exe smoke test match loadError: {st['loadError']}")
                    if st.get("hasSession") and not st.get("loading") and int(st.get("stepIndex") or 0) >= 15:
                        match_st = st
                        break
                    time.sleep(0.1)
                if match_st is None:
                    raise TimeoutError("Native .exe smoke test never entered running match")

                send({"action": "close"})
                try:
                    proc.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=10)
            finally:
                if proc.poll() is None:
                    proc.kill()
                    try:
                        proc.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        pass
                time.sleep(0.25)
            if proc.returncode != 0:
                err_txt = stderr_log.read_text(encoding="utf-8", errors="replace")
                raise RuntimeError(f"Native .exe smoke test exited with rc={proc.returncode}\nSTDERR:\n{err_txt}")

        # Verify zero system LOCALAPPDATA pollution and portable userdata/ population!
        canary_entries = list(canary_localappdata.rglob("*"))
        if canary_entries:
            raise RuntimeError(
                f"Portable native .exe leaked files into external LOCALAPPDATA canary: {canary_entries[:10]}"
            )
        portable_userdata = run_dir / "userdata" / "RustedWarfare-Reforge"
        if not portable_userdata.is_dir():
            raise RuntimeError(f"Expected portable userdata directory to be populated: {portable_userdata}")

        if not summary_path.is_file():
            raise RuntimeError(f"Expected smoke test summary file to be written: {summary_path}")
        summary = json.loads(summary_path.read_text(encoding="utf-8"))
        vis = summary.get("visualAssets")
        expected_source = "original" if include_original else "placeholder"
        if not isinstance(vis, dict) or vis.get("source") != expected_source:
            raise RuntimeError(f"Expected visualAssets.source={expected_source}, got {vis}")
        return {
            "passed": True,
            "launcher": MAIN_EXE_NAME,
            "relocatedPath": str(run_dir),
            "stepIndex": int(match_st.get("stepIndex") or 0),
            "visualAssets": vis,
            "mapId": summary.get("mapId"),
            "canaryLocalAppDataFiles": 0,
            "portableUserdataPopulated": True,
        }


def create_zip_archive(folder: Path, zip_path: Path) -> dict[str, Any]:
    if zip_path.exists():
        zip_path.unlink()
    print(f"[ZIP] Creating archive {zip_path} ...")
    root_name = folder.name
    file_count = 0
    with zipfile.ZipFile(zip_path, mode="w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for p in sorted(folder.rglob("*")):
            arcname = f"{root_name}/{p.relative_to(folder).as_posix()}"
            if p.is_dir():
                if not any(p.iterdir()):
                    zf.writestr(arcname + "/", "")
            else:
                zf.write(p, arcname)
                file_count += 1
    h = hashlib.sha256()
    with zip_path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return {
        "path": str(zip_path),
        "bytes": zip_path.stat().st_size,
        "sha256": h.hexdigest(),
        "files": file_count,
    }


def dir_stats(folder: Path) -> tuple[int, int]:
    count = 0
    total = 0
    for p in folder.rglob("*"):
        if p.is_file():
            count += 1
            total += p.stat().st_size
    return count, total


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Build a self-contained native Windows x64 portable .exe package for RustedWarfare-Reforge."
    )
    parser.add_argument(
        "--repo",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Repository or worktree root containing Engine/ (defaults to this script's repo root).",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="Parent output directory (defaults to Windows user Desktop when available, else Engine/pc/build/portable).",
    )
    parser.add_argument(
        "--version",
        default=None,
        help="Override version label (defaults to ReforgeVersion.DISPLAY_VERSION).",
    )
    parser.add_argument(
        "--jdk",
        default=None,
        help="Explicit JDK 25 home directory containing bin/jlink.exe and bin/jpackage.exe.",
    )
    parser.add_argument(
        "--original-assets",
        type=Path,
        default=None,
        help="Optional PC Rusted Warfare install directory (with game-lib.jar, assets/, res/) for private internal-test builds.",
    )
    parser.add_argument(
        "--skip-gradle-build",
        action="store_true",
        help="Reuse existing Engine/pc/build/install/pc without invoking Gradle.",
    )
    parser.add_argument(
        "--keep-daemon",
        action="store_true",
        help="Keep Gradle daemon running after :pc:installDist.",
    )
    parser.add_argument(
        "--smoke-test",
        action="store_true",
        help="Run an offscreen real-GL launch verification using the packaged native RustedWarfare-Reforge.exe.",
    )
    parser.add_argument(
        "--zip",
        action="store_true",
        help="Also pack the resulting portable folder into a .zip archive (off by default).",
    )
    args = parser.parse_args(argv)

    repo = args.repo.resolve()
    version = args.version or detect_display_version(repo)
    jdk_home = resolve_jdk_home(args.jdk)
    out_parent = args.output.resolve() if args.output else default_output_parent(repo)
    out_parent.mkdir(parents=True, exist_ok=True)

    include_original = args.original_assets is not None
    edition = "internal" if include_original else "public"
    bundle_name = f"{APP_NAME}-{version}-win64-{edition}"
    target_dir = out_parent / bundle_name

    if not args.skip_gradle_build:
        run_gradle_install_dist(repo, jdk_home, stop_daemon_after=not args.keep_daemon)

    build_jpackage_app_image(repo, jdk_home, target_dir, version)
    orig_info: dict[str, Any] = {"bundled": False}
    if include_original:
        orig_info = copy_original_assets(args.original_assets, target_dir)
    write_portable_metadata_and_readme(target_dir, version, include_original)
    validate_bundle_structure(target_dir, include_original)

    zip_info: dict[str, Any] = {"skipped": True}
    zip_path: Path | None = None
    if args.zip:
        zip_path = out_parent / f"{bundle_name}.zip"
        zip_info = create_zip_archive(target_dir, zip_path)

    smoke_info: dict[str, Any] = {"skipped": True}
    if args.smoke_test:
        smoke_info = smoke_test_portable(target_dir, include_original, zip_path=zip_path)

    file_count, total_bytes = dir_stats(target_dir)
    receipt = {
        "bundleName": bundle_name,
        "version": version,
        "edition": edition,
        "launcher": MAIN_EXE_NAME,
        "consoleLauncher": CONSOLE_EXE_NAME,
        "repo": str(repo),
        "jdkHome": str(jdk_home),
        "outputDir": str(target_dir),
        "fileCount": file_count,
        "totalBytes": total_bytes,
        "totalMiB": round(total_bytes / (1024 * 1024), 2),
        "originalAssets": orig_info,
        "smokeTest": smoke_info,
        "zip": zip_info,
    }
    print(json.dumps(receipt, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
