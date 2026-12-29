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
import struct
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib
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

MAIN_ICON_REL = Path("Engine/pc/src/main/resources/icons/app-icon.ico")
CONSOLE_ICON_REL = Path("Engine/pc/src/main/resources/icons/app-console.ico")
EXPECTED_ICO_SIZES = (16, 24, 32, 48, 64, 128, 256)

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


def format_console_launcher_properties(console_icon_path: Path | None = None) -> str:
    """Format jpackage --add-launcher properties using forward slashes so Java Properties never eats backslashes."""
    lines = ["win-console=true"]
    if console_icon_path is not None:
        lines.append(f"icon={console_icon_path.resolve().as_posix()}")
    return "\n".join(lines) + "\n"


def resolve_app_icons(repo: Path) -> tuple[Path, Path]:
    main_icon = (repo / MAIN_ICON_REL).resolve()
    console_icon = (repo / CONSOLE_ICON_REL).resolve()
    if not main_icon.is_file():
        raise RuntimeError(f"Missing official main Windows icon: {main_icon}")
    if not console_icon.is_file():
        raise RuntimeError(f"Missing official console Windows icon: {console_icon}")
    return main_icon, console_icon


def build_jpackage_command(
    jpackage_bin: Path,
    dest_dir: Path,
    input_dir: Path,
    runtime_dir: Path,
    main_jar: str,
    app_version: str,
    console_props_path: Path,
    icon_path: Path | None = None,
) -> list[str]:
    cmd = [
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
    if icon_path is not None:
        cmd.extend(["--icon", str(icon_path)])
    return cmd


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
    main_icon_src, console_icon_src = resolve_app_icons(repo)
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

        print(f"[3/6] Staging PC jars ({main_jar}) + dual .ico icons and invoking jpackage --type app-image ...")
        shutil.copytree(lib_src, staging_input)
        staged_main_icon = stage_root / "app-icon.ico"
        staged_console_icon = stage_root / "app-console.ico"
        shutil.copy2(main_icon_src, staged_main_icon)
        shutil.copy2(console_icon_src, staged_console_icon)

        console_props = stage_root / "console-launcher.properties"
        console_props.write_text(
            format_console_launcher_properties(staged_console_icon),
            encoding="utf-8",
            newline="\n",
        )

        cmd = build_jpackage_command(
            jpackage_bin=jpackage_bin,
            dest_dir=staging_dest,
            input_dir=staging_input,
            runtime_dir=staging_runtime,
            main_jar=main_jar,
            app_version=app_version,
            console_props_path=console_props,
            icon_path=staged_main_icon,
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
                    icon_path=staged_main_icon,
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


def _parse_ico_frame_hashes(ico_path: Path) -> set[str]:
    """Return SHA-256 digests of raw image payloads embedded inside an .ico file."""
    data = ico_path.read_bytes()
    if len(data) < 6:
        raise ValueError(f"Invalid ICO file (too short): {ico_path}")
    reserved, img_type, count = struct.unpack_from("<HHH", data, 0)
    if reserved != 0 or img_type != 1 or len(data) < 6 + count * 16:
        raise ValueError(f"Invalid ICO header: {ico_path}")
    digests: set[str] = set()
    for idx in range(count):
        _w, _h, _cc, _res, _pl, _bpp, size_res, img_off = struct.unpack_from("<BBBBHHII", data, 6 + idx * 16)
        if img_off + size_res > len(data):
            raise ValueError(f"ICO entry {idx} out of bounds: {ico_path}")
        digests.add(hashlib.sha256(data[img_off : img_off + size_res]).hexdigest())
    return digests


def _icon_payload_dimensions(payload: bytes) -> tuple[int, int] | None:
    if payload.startswith(b"\x89PNG\r\n\x1a\n") and len(payload) >= 24:
        w, h = struct.unpack_from(">II", payload, 16)
        return int(w), int(h)
    if len(payload) >= 16:
        bi_size, bi_w, bi_h = struct.unpack_from("<Iii", payload, 0)
        if bi_size >= 40 and bi_w > 0 and bi_h != 0:
            return int(bi_w), int(abs(bi_h) // 2)
    return None


def extract_pe_icon_resources(exe_path: Path) -> dict[str, Any]:
    """Pure-stdlib Windows PE/PE32+ resource parser extracting RT_GROUP_ICON (14) and RT_ICON (3) entries."""
    data = exe_path.read_bytes()
    if len(data) < 0x40 or data[:2] != b"MZ":
        raise RuntimeError(f"Not a valid Windows PE executable: {exe_path}")
    pe_off = struct.unpack_from("<I", data, 0x3C)[0]
    if pe_off + 24 > len(data) or data[pe_off : pe_off + 4] != b"PE\x00\x00":
        raise RuntimeError(f"Invalid PE signature in executable: {exe_path}")

    _machine, num_sections, _ts, _sym, _nsym, opt_hdr_size, _chars = struct.unpack_from(
        "<HHIIIHH", data, pe_off + 4
    )
    opt_off = pe_off + 24
    if opt_off + opt_hdr_size > len(data):
        raise RuntimeError(f"Truncated PE optional header: {exe_path}")
    magic = struct.unpack_from("<H", data, opt_off)[0]
    if magic == 0x20B:  # PE32+
        dd_off = opt_off + 112
    elif magic == 0x10B:  # PE32
        dd_off = opt_off + 96
    else:
        raise RuntimeError(f"Unsupported PE optional header magic 0x{magic:x}: {exe_path}")

    # Resource directory is DataDirectory[2]
    rsrc_rva, rsrc_size = struct.unpack_from("<II", data, dd_off + 2 * 8)
    if rsrc_rva == 0 or rsrc_size == 0:
        return {"groupIconCount": 0, "iconCount": 0, "sizes": [], "frameHashes": [], "combinedSha256": ""}

    sections: list[tuple[int, int, int, int]] = []
    sec_table_off = opt_off + opt_hdr_size
    for i in range(num_sections):
        so = sec_table_off + i * 40
        vsize, vrva, raw_size, raw_ptr = struct.unpack_from("<IIII", data, so + 8)
        sections.append((vrva, max(vsize, raw_size), raw_ptr, raw_size))

    def rva_to_off(rva: int) -> int:
        for vrva, span, raw_ptr, raw_size in sections:
            if vrva <= rva < vrva + span:
                rel = rva - vrva
                if rel < raw_size:
                    return raw_ptr + rel
        raise RuntimeError(f"Unable to map PE RVA 0x{rva:x} in {exe_path}")

    rsrc_base = rva_to_off(rsrc_rva)
    icon_payloads: list[bytes] = []
    group_icon_count = 0

    def walk_dir(dir_off: int, depth: int, res_type: int | None) -> None:
        nonlocal group_icon_count
        if dir_off + 16 > len(data):
            return
        _ch, _td, _maj, _min, num_named, num_id = struct.unpack_from("<IIHHHH", data, dir_off)
        total = num_named + num_id
        entry_base = dir_off + 16
        for idx in range(total):
            eo = entry_base + idx * 8
            if eo + 8 > len(data):
                break
            name_or_id, off_to_data = struct.unpack_from("<II", data, eo)
            cur_type = res_type if depth > 0 else (None if (name_or_id & 0x80000000) else name_or_id)
            if off_to_data & 0x80000000:
                walk_dir(rsrc_base + (off_to_data & 0x7FFFFFFF), depth + 1, cur_type)
            else:
                leaf_off = rsrc_base + off_to_data
                if leaf_off + 16 > len(data):
                    continue
                data_rva, data_size, _cp, _res = struct.unpack_from("<IIII", data, leaf_off)
                if cur_type == 14:  # RT_GROUP_ICON
                    group_icon_count += 1
                elif cur_type == 3:  # RT_ICON
                    file_off = rva_to_off(data_rva)
                    icon_payloads.append(data[file_off : file_off + data_size])

    walk_dir(rsrc_base, 0, None)
    sizes = sorted(
        dim[0] for payload in icon_payloads if (dim := _icon_payload_dimensions(payload)) is not None and dim[0] == dim[1]
    )
    frame_hashes = [hashlib.sha256(p).hexdigest() for p in icon_payloads]
    combined = hashlib.sha256("".join(sorted(frame_hashes)).encode("ascii")).hexdigest() if frame_hashes else ""
    return {
        "groupIconCount": group_icon_count,
        "iconCount": len(icon_payloads),
        "sizes": sizes,
        "frameHashes": frame_hashes,
        "combinedSha256": combined,
    }


def validate_bundle_exe_icons(target_dir: Path, repo: Path | None = None) -> dict[str, Any]:
    """Verify both packaged .exe launchers embed distinct non-default official S1 PE icon resources."""
    main_info = extract_pe_icon_resources(target_dir / MAIN_EXE_NAME)
    console_info = extract_pe_icon_resources(target_dir / CONSOLE_EXE_NAME)
    for label, info in ((MAIN_EXE_NAME, main_info), (CONSOLE_EXE_NAME, console_info)):
        if info["groupIconCount"] < 1:
            raise RuntimeError(f"{label} missing RT_GROUP_ICON PE resource")
        if tuple(info["sizes"]) != EXPECTED_ICO_SIZES:
            raise RuntimeError(
                f"{label} expected PE icon sizes {list(EXPECTED_ICO_SIZES)}, got {info['sizes']}"
            )
    if main_info["combinedSha256"] == console_info["combinedSha256"]:
        raise RuntimeError(
            f"{MAIN_EXE_NAME} and {CONSOLE_EXE_NAME} share identical PE icons; expected distinct console badge icon"
        )
    if repo is not None:
        main_src, console_src = resolve_app_icons(repo)
        expected_main_hashes = _parse_ico_frame_hashes(main_src)
        expected_console_hashes = _parse_ico_frame_hashes(console_src)
        if set(main_info["frameHashes"]) != expected_main_hashes:
            raise RuntimeError(f"{MAIN_EXE_NAME} PE RT_ICON frames do not match {MAIN_ICON_REL}")
        if set(console_info["frameHashes"]) != expected_console_hashes:
            raise RuntimeError(f"{CONSOLE_EXE_NAME} PE RT_ICON frames do not match {CONSOLE_ICON_REL}")
    return {
        "mainExe": {
            "sizes": main_info["sizes"],
            "combinedSha256": main_info["combinedSha256"],
        },
        "consoleExe": {
            "sizes": console_info["sizes"],
            "combinedSha256": console_info["combinedSha256"],
        },
        "distinct": True,
    }


def validate_bundle_structure(
    target_dir: Path,
    include_original: bool,
    *,
    check_pe_icons: bool = False,
    repo: Path | None = None,
) -> dict[str, Any] | None:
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
    if check_pe_icons:
        return validate_bundle_exe_icons(target_dir, repo=repo)
    return None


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


def portable_save_step(file: Path) -> int:
    data = file.read_bytes()
    if (len(data) < 76 or data[:8] != b"RWRESAVE" or hashlib.sha256(data[:-32]).digest() != data[-32:]
            or zlib.crc32(data[:-36]) != int.from_bytes(data[-36:-32], "big")):
        raise RuntimeError(f"Invalid quick save signature: {file}")
    version, size = struct.unpack_from(">II", data, 8)
    if version != 4 or not 1 <= size <= min(65536, len(data) - 76):
        raise RuntimeError(f"Invalid quick save header: {file}")
    header = json.loads(data[16:16 + size].decode("utf-8"))
    if header["slotId"] != "slot-1" or struct.unpack_from(">I", data, 16 + size)[0] != len(data) - 56 - size:
        raise RuntimeError(f"Unexpected quick save contents: {file}")
    return int(header["stepIndex"])


def check_save_locations(root: Path) -> None:
    saves = root / "userdata" / "RustedWarfare-Reforge" / "saves"
    leaks = [p for p in root.rglob("*.sav*") if p.is_file() and p.parent != saves]
    if leaks:
        raise RuntimeError(f"Portable saves outside userdata: {leaks[:5]}")


def exercise_quick_save(send: Any, root: Path, current: dict[str, Any]) -> dict[str, Any]:
    generation = int(current["generation"])
    target = root / "userdata" / "RustedWarfare-Reforge" / "saves" / "slot-1.sav"

    def press(name: str) -> None:
        result = send({"action": "key", "keycode": current[name], "generation": generation})
        if not result["input"]["downConsumed"]:
            raise RuntimeError(f"Portable input ignored: {name}")

    def wait_for(after: int, replaced: bool) -> dict[str, Any]:
        deadline = time.monotonic() + 90.0
        while time.monotonic() < deadline:
            state = send({"action": "status"})
            if state.get("loadError"):
                raise RuntimeError(f"Portable reload failed: {state['loadError']}")
            if (state.get("hasSession") and not state.get("loading") and int(state.get("stepIndex") or 0) > after
                    and (int(state["generation"]) > generation if replaced else int(state["generation"]) == generation)):
                return state
            time.sleep(0.05)
        raise TimeoutError(f"Portable match did not advance past step {after} (reload={replaced})")

    press("keyF5")
    first = portable_save_step(target)
    wait_for(first, False)
    press("keyF5")
    second = portable_save_step(target)
    if not int(current["stepIndex"]) <= first < second or portable_save_step(target.with_suffix(".sav.bak")) != first:
        raise RuntimeError("Portable quick save did not rotate to the expected backup")
    press("keyF9")
    resumed = wait_for(second, True)
    return {"slot": target.relative_to(root).as_posix(), "savedStep": second, "backupStep": first,
            "resumedStep": resumed["stepIndex"], "fromGeneration": generation, "toGeneration": resumed["generation"]}


def exercise_replay_playback(
    native_exe: Path,
    run_dir: Path,
    tmp_root: Path,
    env: dict[str, str],
    replay_file: Path,
) -> dict[str, Any]:
    """Launch packaged RustedWarfare-Reforge.exe directly with --replay and verify open + forward seek + backward rewind."""
    ev_replay_dir = tmp_root / "ev_replay"
    stdout_log = tmp_root / "replay_stdout.log"
    stderr_log = tmp_root / "replay_stderr.log"
    cli = [
        str(native_exe),
        "--mode",
        "sandbox",
        "--replay",
        str(replay_file),
        "--diagnostics",
        "false",
        "--background-input",
        "true",
        "--background-size",
        "1280x800",
        "--evidence",
        str(ev_replay_dir),
    ]
    with stdout_log.open("wb") as out_f, stderr_log.open("wb") as err_f:
        proc = subprocess.Popen(cli, cwd=str(run_dir), env=env, stdout=out_f, stderr=err_f)
        try:
            bridge = ev_replay_dir / "background-input"
            ready_file = bridge / "ready.json"
            deadline = time.monotonic() + 60.0
            while time.monotonic() < deadline:
                if ready_file.is_file():
                    break
                if proc.poll() is not None:
                    err_txt = stderr_log.read_text(encoding="utf-8", errors="replace")
                    out_txt = stdout_log.read_text(encoding="utf-8", errors="replace")
                    raise RuntimeError(
                        f"Portable replay smoke exited before ready.json (rc={proc.returncode})\nSTDOUT:\n{out_txt}\nSTDERR:\n{err_txt}"
                    )
                time.sleep(0.05)
            else:
                raise TimeoutError("Timed out waiting for portable replay smoke ready.json")

            ready = json.loads(ready_file.read_text(encoding="utf-8"))
            run_id = ready["runId"]
            req_id = 0

            def send(p: dict[str, Any]) -> dict[str, Any]:
                nonlocal req_id
                req_id += 1
                return _bridge_send(bridge, run_id, req_id, proc, p)

            # 1. Wait until replay session opens and HudReplayControlBar buttons are live
            deadline = time.monotonic() + 90.0
            open_st: dict[str, Any] | None = None
            while time.monotonic() < deadline:
                st = send({"action": "status"})
                if st.get("loadError"):
                    raise RuntimeError(f"Portable replay open loadError: {st['loadError']}")
                btns = st.get("uiButtons") or {}
                if st.get("hasSession") and not st.get("loading") and "replay-play-pause" in btns and "replay-scrubber" in btns:
                    open_st = st
                    break
                time.sleep(0.08)
            if open_st is None:
                raise TimeoutError("Portable replay smoke never activated HudReplayControlBar")

            gen = int(open_st["generation"])
            btns = open_st["uiButtons"]

            def click_btn(btn_id: str, buttons: dict[str, Any]) -> None:
                b = buttons.get(btn_id)
                if not b:
                    raise RuntimeError(f"Missing expected replay control button '{btn_id}' in {list(buttons.keys())}")
                send({"action": "click", "generation": gen, "button": "left", "x": int(b["x"]), "y": int(b["y"])})

            # 2. Pause playback and rewind to minSeekStep (0) to establish a deterministic baseline
            click_btn("replay-play-pause", btns)
            time.sleep(0.12)
            st_base = send({"action": "status"})
            base_step = int(st_base.get("stepIndex") or 0)
            for _ in range(6):
                if base_step <= 0:
                    break
                click_btn("replay-back-10s", st_base.get("uiButtons") or btns)
                time.sleep(0.12)
                st_base = send({"action": "status"})
                if st_base.get("loadError"):
                    raise RuntimeError(f"Portable replay baseline rewind loadError: {st_base['loadError']}")
                next_base = int(st_base.get("stepIndex") or 0)
                if next_base >= base_step:
                    base_step = next_base
                    break
                base_step = next_base

            # 3. Click scrubber midpoint (50% seek) and +10s forward seek, verifying monotonic forward step hits
            click_btn("replay-scrubber", st_base.get("uiButtons") or btns)
            deadline = time.monotonic() + 20.0
            mid_step = base_step
            while time.monotonic() < deadline:
                st_mid = send({"action": "status"})
                if st_mid.get("loadError"):
                    raise RuntimeError(f"Portable replay scrubber seek loadError: {st_mid['loadError']}")
                mid_step = int(st_mid.get("stepIndex") or 0)
                if mid_step > base_step + 15:
                    break
                time.sleep(0.06)
            if mid_step <= base_step + 15:
                raise RuntimeError(f"Portable replay scrubber seek did not advance stepIndex (base={base_step}, mid={mid_step})")

            click_btn("replay-fwd-10s", st_base.get("uiButtons") or btns)
            deadline = time.monotonic() + 20.0
            fwd_step = mid_step
            while time.monotonic() < deadline:
                st_fwd = send({"action": "status"})
                if st_fwd.get("loadError"):
                    raise RuntimeError(f"Portable replay forward seek loadError: {st_fwd['loadError']}")
                fwd_step = int(st_fwd.get("stepIndex") or 0)
                if fwd_step > mid_step + 15:
                    break
                time.sleep(0.06)
            if fwd_step <= mid_step + 15:
                raise RuntimeError(f"Portable replay +10s seek did not advance past midpoint (mid={mid_step}, fwd={fwd_step})")

            # 4. Backward rewind (-10s): first verify stepIndex drops below fwd_step, and if a >=1200-step
            # replay landed on rewound_step == mid_step after one -10s (-600 ticks), rewind once more below mid_step.
            click_btn("replay-back-10s", st_base.get("uiButtons") or btns)
            deadline = time.monotonic() + 20.0
            rewound_step = fwd_step
            while time.monotonic() < deadline:
                st_rew = send({"action": "status"})
                if st_rew.get("loadError"):
                    raise RuntimeError(f"Portable replay backward rewind loadError: {st_rew['loadError']}")
                rewound_step = int(st_rew.get("stepIndex") or 0)
                if rewound_step < fwd_step:
                    break
                time.sleep(0.06)
            if rewound_step >= fwd_step:
                raise RuntimeError(
                    f"Portable replay backward rewind did not decrease stepIndex (fwd={fwd_step}, rewound={rewound_step})"
                )
            if rewound_step >= mid_step:
                click_btn("replay-back-10s", st_base.get("uiButtons") or btns)
                deadline = time.monotonic() + 20.0
                while time.monotonic() < deadline:
                    st_rew = send({"action": "status"})
                    if st_rew.get("loadError"):
                        raise RuntimeError(f"Portable replay second backward rewind loadError: {st_rew['loadError']}")
                    rewound_step = int(st_rew.get("stepIndex") or 0)
                    if rewound_step < mid_step:
                        break
                    time.sleep(0.06)
            if rewound_step >= mid_step:
                raise RuntimeError(
                    f"Portable replay backward rewind failed to drop below mid_step (fwd={fwd_step}, mid={mid_step}, rewound={rewound_step})"
                )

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
            raise RuntimeError(f"Portable replay smoke exited with rc={proc.returncode}\nSTDERR:\n{err_txt}")

    return {
        "replayFile": replay_file.relative_to(run_dir).as_posix(),
        "baseStep": base_step,
        "scrubberMidStep": mid_step,
        "forwardSeekStep": fwd_step,
        "rewoundStep": rewound_step,
    }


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
        # 4. --diagnostics true archives a real .rwrereplay into portable userdata/ for replay seek/rewind smoke!
        cli = [
            str(native_exe),
            "--mode",
            "sandbox",
            "--diagnostics",
            "true",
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

                # Wait for menu/lobby ready & visuals prepared (auto-dismiss touch onboarding + 1.0s throttled retry)
                gen, start_btn = advance_main_menu_to_skirmish_lobby(send, timeout_sec=90.0, retry_interval_sec=1.0)

                send({"action": "click", "generation": gen, "button": "left", "x": int(start_btn["x"]), "y": int(start_btn["y"])})
                deadline = time.monotonic() + 90.0
                match_st = None
                sped_up = False
                while time.monotonic() < deadline:
                    st = send({"action": "status"})
                    if st.get("loadError"):
                        raise RuntimeError(f"Native .exe smoke test match loadError: {st['loadError']}")
                    if st.get("hasSession") and not st.get("loading"):
                        btns = st.get("uiButtons") or {}
                        if not sped_up and "set-speed:EIGHT" in btns:
                            b8 = btns["set-speed:EIGHT"]
                            send({"action": "click", "generation": int(st["generation"]), "button": "left", "x": int(b8["x"]), "y": int(b8["y"])})
                            sped_up = True
                        if int(st.get("stepIndex") or 0) >= 90:
                            match_st = st
                            break
                    time.sleep(0.08)
                if match_st is None:
                    raise TimeoutError("Native .exe smoke test never entered running match (>= 90 steps)")

                quick_save = exercise_quick_save(send, run_dir, match_st)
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

        replays_dir = run_dir / "userdata" / "RustedWarfare-Reforge" / "replays"
        recorded_replays = sorted(
            replays_dir.glob("*.rwrereplay"),
            key=lambda p: (p.stat().st_mtime_ns, p.name),
        ) if replays_dir.is_dir() else []
        if not recorded_replays:
            raise RuntimeError(f"Expected portable match to archive at least 1 .rwrereplay in {replays_dir}")
        # First archived replay belongs to generation 1 (starts at step 0 with >= 90 recorded steps)
        replay_smoke = exercise_replay_playback(
            native_exe=native_exe,
            run_dir=run_dir,
            tmp_root=tmp_root,
            env=env,
            replay_file=recorded_replays[0],
        )

        # Verify zero system LOCALAPPDATA pollution and portable userdata/ population!
        canary_entries = list(canary_localappdata.rglob("*"))
        if canary_entries:
            raise RuntimeError(
                f"Portable native .exe leaked files into external LOCALAPPDATA canary: {canary_entries[:10]}"
            )
        check_save_locations(run_dir)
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
            "quickSave": quick_save,
            "replayPlayback": replay_smoke,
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


def advance_main_menu_to_skirmish_lobby(
    send_fn: Any,
    *,
    timeout_sec: float = 90.0,
    retry_interval_sec: float = 1.0,
    poll_interval_sec: float = 0.1,
    clock_fn: Any = time.monotonic,
    sleep_fn: Any = time.sleep,
) -> tuple[int, dict[str, Any]]:
    """Dismiss optional touch onboarding modal and retry clicking Skirmish at 1.0s throttle until start-match is ready."""
    deadline = clock_fn() + timeout_sec
    last_btns: dict[str, Any] = {}
    last_onboarding_click_at = -1e9
    last_skirmish_click_at = -1e9
    while clock_fn() < deadline:
        st = send_fn({"action": "status"})
        gen = int(st["generation"])
        btns = st.get("uiButtons") or {}
        last_btns = btns
        if st.get("canStart") and not st.get("visualBusy") and "start-match" in btns:
            return gen, btns["start-match"]
        if not st.get("visualBusy"):
            now = clock_fn()
            if "touch-onboarding-modern" in btns and (now - last_onboarding_click_at) >= retry_interval_sec:
                ob = btns["touch-onboarding-modern"]
                send_fn({"action": "click", "generation": gen, "button": "left", "x": int(ob["x"]), "y": int(ob["y"])})
                last_onboarding_click_at = now
            elif "skirmish-setup" in btns and "start-match" not in btns and (now - last_skirmish_click_at) >= retry_interval_sec:
                # Launches to Main Menu; retry clicking Skirmish (`遭遇战`) at 1.0s intervals if a relayout swallowed a click.
                sk = btns["skirmish-setup"]
                send_fn({"action": "click", "generation": gen, "button": "left", "x": int(sk["x"]), "y": int(sk["y"])})
                last_skirmish_click_at = now
        sleep_fn(poll_interval_sec)
    raise TimeoutError(
        f"Native .exe smoke test never reached canStart=true (lastButtons={list((last_btns or {}).keys())})"
    )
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
    exe_icons_info = validate_bundle_structure(
        target_dir,
        include_original,
        check_pe_icons=(os.name == "nt"),
        repo=repo,
    )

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
        "exeIcons": exe_icons_info,
        "smokeTest": smoke_info,
        "zip": zip_info,
    }
    print(json.dumps(receipt, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
