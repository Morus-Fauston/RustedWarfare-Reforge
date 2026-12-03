#!/usr/bin/env python3
"""One-click portable Windows x64 packager for RustedWarfare-Reforge.

Builds a completely self-contained, zero-install Windows x64 portable folder (and optional .zip)
with:
  - Stripped custom Java 25 JRE via `jlink` (no system Java installation required)
  - Full PC distribution (`lib/` + `test-scenarios/`)
  - Portable `userdata/` (`LOCALAPPDATA` redirected inside the folder; zero C-drive pollution)
  - Optional bundled original PC resource pack (`game-lib.jar` + `assets/` + `res/`) for private
    internal testing only (omitted by default for clean public-safe placeholder builds)
  - End-to-end real-GL offscreen `--smoke-test` using ONLY the bundled `runtime/bin/java.exe`
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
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

    for cand in candidates:
        jlink = cand / "bin" / ("jlink.exe" if os.name == "nt" else "jlink")
        if jlink.is_file():
            return cand.resolve()
    raise RuntimeError(
        "Unable to locate a JDK with jlink (tried --jdk, JAVA_HOME, C:\\Program Files\\Microsoft\\jdk-25*, PATH)."
    )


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


def build_jlink_runtime(jdk_home: Path, runtime_dir: Path) -> None:
    jlink = jdk_home / "bin" / ("jlink.exe" if os.name == "nt" else "jlink")
    if runtime_dir.exists():
        shutil.rmtree(runtime_dir)
    print(f"[2/6] Building stripped Java runtime via jlink -> {runtime_dir} ...")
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


def copy_pc_distribution(repo: Path, target_dir: Path) -> None:
    dist_dir = repo / "Engine" / "pc" / "build" / "install" / "pc"
    lib_src = dist_dir / "lib"
    if not lib_src.is_dir():
        raise RuntimeError(f"Missing :pc:installDist output: {lib_src} (remove --skip-gradle-build to build)")
    print(f"[3/6] Copying PC distribution from {dist_dir} ...")
    shutil.copytree(lib_src, target_dir / "lib")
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


def write_launchers_and_readme(target_dir: Path, version: str, include_original: bool) -> None:
    print(f"[5/6] Generating portable Windows launchers and README in {target_dir} ...")
    (target_dir / "userdata").mkdir(parents=True, exist_ok=True)

    visual_args = (
        '--visuals original --original-assets "%APP_DIR%Rusted Warfare"'
        if include_original
        else "--visuals placeholder"
    )
    jvm_args = (
        "--enable-native-access=ALL-UNNAMED "
        "-XX:+UseG1GC -XX:MaxGCPauseMillis=12 -Xms256m -Xmx2048m"
    )

    launch_silent = (
        "@echo off\r\n"
        "setlocal\r\n"
        "chcp 65001 >nul\r\n"
        'set "APP_DIR=%~dp0"\r\n'
        'if not exist "%APP_DIR%userdata" mkdir "%APP_DIR%userdata"\r\n'
        'set "LOCALAPPDATA=%APP_DIR%userdata"\r\n'
        'pushd "%APP_DIR%"\r\n'
        f'start "" "%APP_DIR%runtime\\bin\\javaw.exe" {jvm_args} '
        f'-cp "%APP_DIR%lib\\*" com.rustedwarfare.reforge.pc.WindowsLauncherKt '
        f'--mode sandbox {visual_args} %*\r\n'
        "popd\r\n"
        "endlocal\r\n"
    )
    (target_dir / "启动游戏.bat").write_text(launch_silent, encoding="utf-8", newline="")

    launch_console = (
        "@echo off\r\n"
        "setlocal\r\n"
        "chcp 65001 >nul\r\n"
        'set "APP_DIR=%~dp0"\r\n'
        'if not exist "%APP_DIR%userdata" mkdir "%APP_DIR%userdata"\r\n'
        'set "LOCALAPPDATA=%APP_DIR%userdata"\r\n'
        'pushd "%APP_DIR%"\r\n'
        f'"%APP_DIR%runtime\\bin\\java.exe" {jvm_args} '
        f'-cp "%APP_DIR%lib\\*" com.rustedwarfare.reforge.pc.WindowsLauncherKt '
        f'--mode sandbox {visual_args} %*\r\n'
        "set EXIT_CODE=%ERRORLEVEL%\r\n"
        "popd\r\n"
        "if not %EXIT_CODE%==0 (\r\n"
        "  echo.\r\n"
        "  echo [RustedWarfare-Reforge] 进程异常退出，退出码: %EXIT_CODE%\r\n"
        "  pause\r\n"
        ")\r\n"
        "endlocal\r\n"
        "exit /b %EXIT_CODE%\r\n"
    )
    (target_dir / "启动游戏(带日志控制台).bat").write_text(launch_console, encoding="utf-8", newline="")

    launch_dev = (
        "@echo off\r\n"
        "setlocal\r\n"
        "chcp 65001 >nul\r\n"
        'set "APP_DIR=%~dp0"\r\n'
        'if not exist "%APP_DIR%userdata" mkdir "%APP_DIR%userdata"\r\n'
        'set "LOCALAPPDATA=%APP_DIR%userdata"\r\n'
        'pushd "%APP_DIR%"\r\n'
        f'start "" "%APP_DIR%runtime\\bin\\javaw.exe" {jvm_args} '
        f'-cp "%APP_DIR%lib\\*" com.rustedwarfare.reforge.pc.WindowsLauncherKt '
        f'--mode sandbox --development true --diagnostics false {visual_args} %*\r\n'
        "popd\r\n"
        "endlocal\r\n"
    )
    (target_dir / "启动游戏(开发与调试模式).bat").write_text(launch_dev, encoding="utf-8", newline="")

    edition_note = (
        "【私有内测版声明】本绿色包仅限内部测试使用，内置原版表现资源与官方遭遇战地图，请勿公开分发或上传至公开仓库。\r\n"
        if include_original
        else "【公开占位版】本绿色包仅包含自有占位表现资源，可在 设置 -> 资源包 中挂载个人合法原版目录。\r\n"
    )
    readme_text = (
        f"RustedWarfare-Reforge {version} Windows 64位绿色便携版\r\n"
        "========================================================\r\n\r\n"
        f"{edition_note}\r\n"
        "一、如何启动（免安装 Java，解压即玩）\r\n"
        "  1. 双击「启动游戏.bat」直接进入主菜单（无黑框，首次启动提取资源缓存约 1-2 秒）。\r\n"
        "  2. 若遇到闪退或需要反馈日志，请双击「启动游戏(带日志控制台).bat」截图报错信息。\r\n"
        "  3. 需要 F3/F3+H 实时热点性能面板、`/` 沙盒控制台或测试场景时，请双击「启动游戏(开发与调试模式).bat」。\r\n"
        "  4. 所有用户设置与资源缓存均保存在本目录 userdata\\ 下，删除整个文件夹即可彻底卸载，不写入系统盘与注册表。\r\n\r\n"
        "二、开箱推荐体验\r\n"
        "  - 3 步开战：主菜单 -> 遭遇战 -> 开始对战（默认 1v1 普通 AI + $4,000，含全部官方遭遇战地图）。\r\n"
        "  - 10 席全 AI 观战：遭遇战 -> 开启「观战席 (全 AI)」-> 增至 2-10 席 -> 混战 -> 开始观战（支持 8x、视角热切 ` / 1-9 与左上经济兵力对比条）。\r\n\r\n"
        "三、常用快捷键速查\r\n"
        "  - 选区与编组：左键/框选 | Shift+左键增减 | Ctrl+左键或双击选同类 | Ctrl+1..9/0 编组（+Shift 追加 / +Alt 移入）\r\n"
        "  - 战斗与战术：S 停止 | A 攻击移动 | P 巡逻 | G 守卫 | D 原地坚守 | F2 全选战斗单位 | . 跳转闲置工兵 | H 回主基地 | Alt 按住全显血条\r\n"
        "  - 全局蓝图与规划：B 全局建造面板 | Q 吸管 | C 框选复制 | R 重建残迹 | Tab / Shift+Q/C/R 切高阶/T1 | 右键加急或退出 | Alt+右键删蓝图 | Delete 三态删除\r\n"
        "  - 离线观战：` 或 0 全图无迷雾 | 1-9 切单席实时迷雾视野 | 顶部 1x/2x/4x/8x 调速 | 左键只读检视任意阵营血量与队列\r\n"
        "  - 调试模式（需开发模式启动）：F3 调试面板 | F3+B 碰撞箱 | F3+R 路径 | F3+H 实时热点剖析\r\n"
    )
    (target_dir / "启动说明.txt").write_text(readme_text, encoding="utf-8", newline="")


def _bridge_send(bridge_dir: Path, run_id: str, req_id: int, proc: subprocess.Popen[bytes], payload: dict[str, Any]) -> dict[str, Any]:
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
    print(f"[6/6] Running real-GL offscreen smoke test from relocated clean copy ({source_desc}) ...")
    with tempfile.TemporaryDirectory(prefix="reforge-便携测试 空格-") as tmp_str:
        tmp_root = Path(tmp_str)
        if zip_path is not None and zip_path.is_file():
            with zipfile.ZipFile(zip_path, "r") as zf:
                zf.extractall(tmp_root)
            run_dir = tmp_root / target_dir.name
        else:
            run_dir = tmp_root / target_dir.name
            shutil.copytree(target_dir, run_dir)

        java_exe = run_dir / "runtime" / "bin" / ("java.exe" if os.name == "nt" else "java")
        ver_probe = subprocess.run([str(java_exe), "-version"], capture_output=True, text=True)
        if ver_probe.returncode != 0:
            raise RuntimeError(
                f"Relocated bundled JRE failed -version (rc={ver_probe.returncode}): {ver_probe.stderr or ver_probe.stdout}"
            )
        ev_dir = tmp_root / "ev"
        appdata = run_dir / "userdata"
        appdata.mkdir(parents=True, exist_ok=True)
        summary_path = tmp_root / "hotspot-summary.json"
        cli = [
            str(java_exe),
            "--enable-native-access=ALL-UNNAMED",
            "-XX:+UseG1GC",
            "-cp",
            str(run_dir / "lib" / "*"),
            "com.rustedwarfare.reforge.pc.WindowsLauncherKt",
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
            cli.extend(["--visuals", "original", "--original-assets", str(run_dir / "Rusted Warfare")])
            map_dir = run_dir / "Rusted Warfare" / "assets" / "maps" / "skirmish"
            sample_map = next(iter(sorted(map_dir.glob("*.tmx"))), None) if map_dir.is_dir() else None
            if sample_map is not None:
                cli.extend(["--map", str(sample_map)])
        else:
            cli.extend(["--visuals", "placeholder"])

        stdout_log = tmp_root / "stdout.log"
        stderr_log = tmp_root / "stderr.log"
        env = dict(os.environ, LOCALAPPDATA=str(appdata))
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
                            f"Portable smoke test exited before ready.json (rc={proc.returncode})\nSTDOUT:\n{out_txt}\nSTDERR:\n{err_txt}"
                        )
                    time.sleep(0.05)
                else:
                    raise TimeoutError("Timed out waiting for portable smoke test ready.json")

                ready = json.loads(ready_file.read_text(encoding="utf-8"))
                run_id = ready["runId"]
                req_id = 0

                def send(p: dict[str, Any]) -> dict[str, Any]:
                    nonlocal req_id
                    req_id += 1
                    return _bridge_send(bridge, run_id, req_id, proc, p)

                # Wait for menu/lobby ready & original visuals prepared
                deadline = time.monotonic() + 90.0
                start_btn = None
                gen = int(ready["generation"])
                while time.monotonic() < deadline:
                    st = send({"action": "status"})
                    gen = int(st["generation"])
                    btns = st.get("uiButtons") or {}
                    if st.get("canStart") and not st.get("visualBusy") and "start-match" in btns:
                        start_btn = btns["start-match"]
                        break
                    time.sleep(0.1)
                if start_btn is None:
                    raise TimeoutError("Portable smoke test never reached canStart=true")

                send({"action": "click", "generation": gen, "button": "left", "x": int(start_btn["x"]), "y": int(start_btn["y"])})
                deadline = time.monotonic() + 90.0
                match_st = None
                while time.monotonic() < deadline:
                    st = send({"action": "status"})
                    if st.get("loadError"):
                        raise RuntimeError(f"Portable smoke test match loadError: {st['loadError']}")
                    if st.get("hasSession") and not st.get("loading") and int(st.get("stepIndex") or 0) >= 15:
                        match_st = st
                        break
                    time.sleep(0.1)
                if match_st is None:
                    raise TimeoutError("Portable smoke test never entered running match")

                send({"action": "close"})
            finally:
                try:
                    proc.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
            if proc.returncode != 0:
                err_txt = stderr_log.read_text(encoding="utf-8", errors="replace")
                raise RuntimeError(f"Portable smoke test exited with rc={proc.returncode}\nSTDERR:\n{err_txt}")

        summary = json.loads(summary_path.read_text(encoding="utf-8")) if summary_path.is_file() else {}
        vis = summary.get("visualAssets") or {}
        expected_source = "original" if include_original else "placeholder"
        if vis and vis.get("source") != expected_source:
            raise RuntimeError(f"Expected visualAssets.source={expected_source}, got {vis}")
        return {
            "passed": True,
            "stepIndex": int(match_st.get("stepIndex") or 0),
            "visualAssets": vis,
            "mapId": summary.get("mapId"),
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
        description="Build a self-contained portable Windows x64 package for RustedWarfare-Reforge."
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
        help="Parent output directory (defaults to <repo>/Engine/pc/build/portable).",
    )
    parser.add_argument(
        "--version",
        default=None,
        help="Override version label (defaults to ReforgeVersion.DISPLAY_VERSION).",
    )
    parser.add_argument(
        "--jdk",
        default=None,
        help="Explicit JDK 25 home directory containing bin/jlink.exe.",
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
        help="Run an offscreen real-GL launch verification using the packaged bundled JRE.",
    )
    parser.add_argument(
        "--zip",
        action="store_true",
        help="Also pack the resulting portable folder into a .zip archive.",
    )
    args = parser.parse_args(argv)

    repo = args.repo.resolve()
    version = args.version or detect_display_version(repo)
    jdk_home = resolve_jdk_home(args.jdk)
    out_parent = (args.output.resolve() if args.output else (repo / "Engine" / "pc" / "build" / "portable"))
    out_parent.mkdir(parents=True, exist_ok=True)

    include_original = args.original_assets is not None
    edition = "internal" if include_original else "public"
    bundle_name = f"RustedWarfare-Reforge-{version}-win64-{edition}"
    target_dir = out_parent / bundle_name

    if not args.skip_gradle_build:
        run_gradle_install_dist(repo, jdk_home, stop_daemon_after=not args.keep_daemon)

    if target_dir.exists():
        shutil.rmtree(target_dir)
    target_dir.mkdir(parents=True, exist_ok=True)

    build_jlink_runtime(jdk_home, target_dir / "runtime")
    copy_pc_distribution(repo, target_dir)
    orig_info: dict[str, Any] = {"bundled": False}
    if include_original:
        orig_info = copy_original_assets(args.original_assets, target_dir)
    write_launchers_and_readme(target_dir, version, include_original)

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
