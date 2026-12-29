#!/usr/bin/env python3
"""Pure Python stdlib 4-Tab local offline HTML showcase generator for RustedWarfare-Reforge.

Generates a self-contained offline interactive inspection board (default: Engine/build/showcase/index.html)
strictly isolated inside .gitignore so private original assets are never committed to Git:
  - Tab 1: All 115 built-in reforge:core units with toggleable F3+B collision shapes (Circle/Capsule),
           contact buffer, heading arrow (matching ENG-TEST015-002 mech arrow suppression), crosshair,
           10px/20px pixel grid, height-offset comparison, dual-track asset toggle (Original vs Built-in),
           and live interactive slider tuning + one-click Copy Corrected JSON / Feedback Summary.
  - Tab 2: All 36 core sounds (#1-#21 authoritative world events + #22-#36 client UI/order/alert/settlement sounds)
           with dual-track native <audio> playback (#1-#30 original vs CC0, #31-#36 Reforge extended) and global volume control.
  - Tab 3: Extensible multi-directional movement showcase slot driven by data/movement-showcase.json.
  - Tab 4: Extensible UI screen & sound-cue linkage slot driven by data/ui-showcase.json.

Zero third-party dependencies, zero external build toolchain.
"""

from __future__ import annotations

import argparse
import base64
import itertools
import json
import os
import re
import shutil
import struct
import sys
from pathlib import Path
from typing import Any

# Canonical 36 core sound events in exact #1..#36 order (21 world + 15 UI/command/alert/settlement).
SOUND_CATALOG_META: list[tuple[int, str, str, str, str]] = [
    # (index, event_id, group, title_zh, trigger_zh)
    (1, "reforge:events/tank-fire", "world", "坦克主炮开火", "主战坦克、轻/重坦及常规火炮射击"),
    (2, "reforge:events/naval-main-fire", "world", "舰船主炮开火", "驱逐舰、战列舰与重型战列舰主炮齐射"),
    (3, "reforge:events/naval-missile-fire", "world", "导弹发射", "导弹艇、防空舰、导弹坦、潜艇与轰炸机投放"),
    (4, "reforge:events/nuke-launch", "world", "核弹发射警报", "核弹井点火发射战略核弹"),
    (5, "reforge:events/nuke-explode", "world", "核弹爆轰", "核弹命中目标产生大范围冲击波"),
    (6, "reforge:events/cannon-fire", "world", "重型加农炮开火", "重型火炮、猛犸坦及炮台主炮发射"),
    (7, "reforge:events/gun-fire", "world", "轻型机枪射击", "侦察单位、基础枪塔与轻型步战射击"),
    (8, "reforge:events/autocannon-fire", "world", "机炮连射", "防空机炮、武装直升机与蜘蛛机炮"),
    (9, "reforge:events/heavy-autocannon-fire", "world", "重型速射机炮", "重型机甲机炮与高射速重火力炮塔"),
    (10, "reforge:events/flak-cannon-fire", "world", "高射防空破片炮", "防空高射炮对空弹幕拦截"),
    (11, "reforge:events/missile-hit", "world", "导弹命中爆炸", "导弹/火箭弹击中单位或建筑"),
    (12, "reforge:events/plasma-fire", "world", "等离子武器发射", "等离子坦克、悬浮坦克与轻型能量炮"),
    (13, "reforge:events/heavy-plasma-fire", "world", "重型等离子开火", "重型悬浮坦、实验悬浮坦与重能炮塔"),
    (14, "reforge:events/lightning-burst", "world", "电弧/闪电武器放电", "两栖喷气机、雷电蜘蛛与闪电炮塔"),
    (15, "reforge:events/laser-deflect-charge", "world", "激光防御充能", "激光防御塔与单位护盾拦截充能"),
    (16, "reforge:events/point-defense-intercept", "world", "点防御激光拦截", "激光防御击落来袭炮弹或导弹"),
    (17, "reforge:events/unit-explode", "world", "单位摧毁爆炸", "中型/重型载具与实验单位被击毁"),
    (18, "reforge:events/unit-explode-small", "world", "小型单位爆裂", "轻型战车、无人机与小型单位被摧毁"),
    (19, "reforge:events/building-explode", "world", "建筑坍塌爆炸", "工厂、基地、炮塔或资源点被摧毁"),
    (20, "reforge:events/bug-die", "world", "生物/虫族死亡", "生物类单位被消灭（扩展保留事件）"),
    (21, "reforge:events/bug-attack", "world", "生物/虫族攻击", "生物类单位近距/吐息攻击（扩展保留事件）"),
    (22, "reforge:events/order-move", "ui", "移动指令确认", "右键空地或下达移动/巡逻命令"),
    (23, "reforge:events/order-attack", "ui", "攻击指令确认", "右键敌方单位或下达攻击移动命令"),
    (24, "reforge:events/order-attack-alt", "ui", "集火/强攻指令确认", "高优先攻击目标或备选攻击指令反馈"),
    (25, "reforge:events/ui-click", "ui", "界面通用点击", "点击主菜单、设置页与局内功能按钮"),
    (26, "reforge:events/ui-queue-add", "ui", "加入生产/建造队列", "工厂排兵或建筑蓝图确认落位"),
    (27, "reforge:events/ui-queue-remove", "ui", "取消队列/撤销", "右键退单、取消生产或拆除蓝图"),
    (28, "reforge:events/ui-error", "ui", "操作无效/资金不足", "资金不足、选址非法或指令被拒绝提示"),
    (29, "reforge:events/alert-warning", "ui", "战略/遇袭警报", "基地遇袭、核弹来袭或关键警告"),
    (30, "reforge:events/ui-message", "ui", "系统消息提示", "聊天消息、淘汰播报与局内系统通知"),
    (31, "reforge:events/ui-tab-switch", "ui", "页签/分段/下拉切换", "顶栏/侧栏页签、SegmentedControl、UnifiedDropdown 展开选定与观战视角热切"),
    (32, "reforge:events/ui-modal-open", "ui", "弹窗/面板展开", "打开二级弹窗、暂停菜单、全局建造面板及全 AI 观战终局中性收束"),
    (33, "reforge:events/ui-modal-close", "ui", "弹窗关闭/返回退栈", "关闭二级弹窗、收起建造面板、点击返回按钮与 ESC 退栈"),
    (34, "reforge:events/ui-match-start", "ui", "开始对局出征确认", "遭遇战大厅与测试沙盒点击「开始对局」通过校验进入加载"),
    (35, "reforge:events/ui-match-victory", "ui", "终局胜利凯旋收束", "人类对局终局结算横幅首次弹出且判定胜利"),
    (36, "reforge:events/ui-match-defeat", "ui", "终局战败/淘汰收束", "人类对局终局结算横幅首次弹出且判定战败或被淘汰"),
]

def steam_candidates():
    for key in ("RWRE_STEAM_ORIGINAL", "RWRE_SEA_ORIGINAL", "REFORGE_ORIGINAL_ASSETS"):
        value = os.environ.get(key, "").strip()
        if value:
            yield Path(value)

    roots = [Path(os.environ[key]) / "Steam" for key in ("ProgramFiles(x86)", "ProgramFiles") if os.environ.get(key)]
    roots += [Path.home() / ".local/share/Steam", Path.home() / "Library/Application Support/Steam"]
    if os.name == "nt":
        # Include non-system drives even for standalone Steam libraries.
        drives = os.listdrives() if hasattr(os, "listdrives") else (f"{letter}:\\" for letter in "ABCDEFGHIJKLMNOPQRSTUVWXYZ")
        roots.extend(Path(drive) / sub for drive in drives for sub in
                     ("SteamLibrary", "Steam", "Program Files/Steam", "Program Files (x86)/Steam", "Games/Steam"))
    for root in dict.fromkeys(roots):
        yield root / "steamapps/common/Rusted Warfare"
        try:
            text = (root / "steamapps/libraryfolders.vdf").read_text(encoding="utf-8-sig")
        except (OSError, UnicodeError):
            continue
        for value in re.findall(r'"path"\s+"([^"]+)"', text):
            library = Path(value.replace("\\\\", "\\"))
            if library.is_absolute():
                yield library / "steamapps/common/Rusted Warfare"


def read_png_dimensions(path: Path) -> tuple[int, int] | None:
    """Reads (width, height) from a PNG IHDR chunk using pure stdlib."""
    try:
        with path.open("rb") as fh:
            header = fh.read(24)
        if len(header) < 24 or header[:8] != b"\x89PNG\r\n\x1a\n" or header[12:16] != b"IHDR":
            return None
        w, h = struct.unpack(">II", header[16:24])
        return int(w), int(h)
    except OSError:
        return None


def detect_original_assets_dir(explicit: Path | None = None, public_only: bool = False) -> Path | None:
    """Detects a local PC Rusted Warfare install containing game-lib.jar, assets/, and res/."""
    if public_only:
        return None
    candidates: list[Path] = []
    if explicit is not None:
        candidates.append(explicit)
    for cand in itertools.chain(candidates, steam_candidates()):
        try:
            resolved = cand.resolve()
        except OSError:
            continue
        if (resolved / "game-lib.jar").is_file() and (resolved / "assets").is_dir() and (resolved / "res").is_dir():
            return resolved
    return None


def _load_merged_original_image_profile(repo: Path) -> tuple[dict[str, dict[str, Any]], dict[str, dict[str, Any]], dict[str, dict[str, Any]]]:
    """Merges original-profile.json + pc-original-images-profile.json identically to PcOriginalImageProfile.kt."""
    vis_dir = repo / "Engine" / "pc" / "src" / "main" / "resources" / "visuals"
    base_prof = json.loads((vis_dir / "original-profile.json").read_text(encoding="utf-8"))
    pc_prof = json.loads((vis_dir / "pc-original-images-profile.json").read_text(encoding="utf-8"))

    sources: dict[str, dict[str, Any]] = {s["id"]: dict(s) for s in base_prof.get("sources", [])}
    for s in pc_prof.get("mappingSources", []):
        sources[s["id"]] = dict(s)

    unit_outputs: dict[str, dict[str, Any]] = dict(base_prof.get("unitOutputs", {}))
    unit_outputs.update(pc_prof.get("mappingUnitOutputs", {}))

    unit_bindings: dict[str, dict[str, Any]] = dict(base_prof.get("unitBindings", {}))
    unit_bindings.update(pc_prof.get("mappingUnitBindings", {}))

    return sources, unit_outputs, unit_bindings


def _copy_asset_dedup(src: Path, dst_root: Path, rel_posix: str, copied: set[str]) -> str | None:
    """Copies src into dst_root/rel_posix once and returns forward-slash relative path from showcase root."""
    if not src.is_file():
        return None
    clean_rel = rel_posix.lstrip("/").replace("\\", "/")
    target = dst_root / clean_rel
    if clean_rel not in copied:
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, target)
        copied.add(clean_rel)
    return clean_rel


def _resolve_original_output_spec(
    output_id: str | None,
    sources: dict[str, dict[str, Any]],
    unit_outputs: dict[str, dict[str, Any]],
    original_dir: Path | None,
    showcase_root: Path,
    copied: set[str],
) -> dict[str, Any] | None:
    if not output_id or original_dir is None:
        return None
    out = unit_outputs.get(output_id)
    if not out:
        return None
    src_entry = sources.get(out.get("source", ""))
    if not src_entry:
        return None
    src_rel = src_entry["path"]
    src_file = original_dir / src_rel
    dst_rel = _copy_asset_dedup(src_file, showcase_root, f"assets/original/{src_rel}", copied)
    if dst_rel is None:
        return None
    rect = out.get("rect")
    target = out.get("target")
    frames = max(1, int(out.get("frames", 1)))
    dims = read_png_dimensions(src_file) or (int(src_entry.get("width", 0)), int(src_entry.get("height", 0)))
    if rect and len(rect) == 4:
        sx, sy, sw, sh = [int(v) for v in rect]
        if frames > 1 and sw > 0:
            sw = max(1, sw // frames)
    else:
        sx, sy = 0, 0
        sw = max(1, dims[0] // frames) if dims[0] else 1
        sh = max(1, dims[1]) if dims[1] else 1
    if target and len(target) == 2:
        dw, dh = int(target[0]), int(target[1])
        if frames > 1 and dw > 0 and rect and dw == int(rect[2]):
            dw = max(1, dw // frames)
    else:
        dw, dh = sw, sh
    return {
        "src": dst_rel,
        "sx": sx,
        "sy": sy,
        "sw": sw,
        "sh": sh,
        "dw": dw,
        "dh": dh,
        "frames": frames,
        "operation": out.get("operation", "crop"),
    }


def _resolve_builtin_image_spec(
    unit_json_path: Path,
    rel_img: str | None,
    reforge_core_root: Path,
    showcase_root: Path,
    copied: set[str],
    total_frames: int = 1,
    logical_size: tuple[int, int] | None = None,
) -> dict[str, Any] | None:
    if not rel_img or str(rel_img).strip().upper() == "NONE":
        return None
    resolved = (unit_json_path.parent / rel_img).resolve()
    try:
        sub = resolved.relative_to(reforge_core_root.resolve()).as_posix()
    except ValueError:
        return None
    dst_rel = _copy_asset_dedup(resolved, showcase_root, f"assets/builtin/{sub}", copied)
    if dst_rel is None:
        return None
    dims = read_png_dimensions(resolved)
    frames = max(1, int(total_frames))
    if dims:
        sw = max(1, dims[0] // frames)
        sh = max(1, dims[1])
    else:
        sw, sh = 32, 32
    dw, dh = logical_size if logical_size else (sw, sh)
    return {
        "src": dst_rel,
        "sx": 0,
        "sy": 0,
        "sw": sw,
        "sh": sh,
        "dw": dw,
        "dh": dh,
        "frames": frames,
    }


def _classify_unit(data: dict[str, Any], unit_id: str) -> str:
    core = data.get("core", {})
    mov = data.get("movement", {})
    mtype = str(mov.get("movementType", "NONE")).upper()
    is_building = bool(core.get("isBuilding", False))
    tech = int(core.get("techLevel", 1))
    price = int(core.get("price", 0))
    if core.get("isAttachmentModule") or "module" in unit_id.lower() and mtype == "NONE":
        return "module"
    if is_building or mtype == "NONE":
        return "building"
    if bool(mov.get("canDive", False)) or "sub" in unit_id.lower() or "nautilus" in unit_id.lower():
        return "sub"
    if mtype == "AIR":
        return "air"
    if mtype == "WATER":
        return "naval"
    if tech >= 3 or price >= 10000 or "experimental" in unit_id.lower() or "modularspider" in unit_id.lower():
        return "experimental"
    return "land"


def _compute_weapon_mounts(weapons: list[dict[str, Any]]) -> dict[str, tuple[float, float]]:
    """Resolves absolute (mountX, mountY) for each weapon, honoring attachedTo parent chains."""
    by_name: dict[str, dict[str, Any]] = {}
    for idx, w in enumerate(weapons):
        name = str(w.get("name", str(idx)))
        by_name[name] = w
    resolved: dict[str, tuple[float, float]] = {}

    def resolve_one(name: str, depth: int = 0) -> tuple[float, float]:
        if name in resolved:
            return resolved[name]
        w = by_name.get(name)
        if not w or depth > 8:
            return (0.0, 0.0)
        x = float(w.get("x", 0.0))
        y = float(w.get("y", 0.0))
        parent = w.get("attachedTo")
        if parent and str(parent) in by_name and str(parent) != name:
            px, py = resolve_one(str(parent), depth + 1)
            x += px
            y += py
        resolved[name] = (x, y)
        return (x, y)

    for name in by_name:
        resolve_one(name)
    return resolved


def collect_units(
    repo: Path,
    showcase_root: Path,
    original_dir: Path | None,
    copied: set[str],
) -> list[dict[str, Any]]:
    reforge_core = repo / "Engine" / "core" / "src" / "main" / "resources" / "content" / "reforge-core"
    units_dir = reforge_core / "units"
    sources, unit_outputs, unit_bindings = _load_merged_original_image_profile(repo)

    records: list[dict[str, Any]] = []
    for unit_path in sorted(units_dir.glob("*.json")):
        data = json.loads(unit_path.read_text(encoding="utf-8"))
        core = data.get("core", {})
        gfx = data.get("graphics", {})
        mov = data.get("movement", {})
        weapons = data.get("weapons", [])
        if not isinstance(weapons, list):
            weapons = []

        unit_id = str(core.get("name", unit_path.stem))
        binding = unit_bindings.get(unit_id, {})

        radius = float(core.get("radius", 10.0))
        display_radius = float(core.get("displayRadius", radius))
        collision_shape = str(mov.get("collisionShape", "circle")).lower()
        if collision_shape not in ("circle", "capsule"):
            collision_shape = "circle"
        col_len = float(mov.get("collisionLength", radius * 2.0))
        col_wid = float(mov.get("collisionWidth", radius * 2.0))
        is_building = bool(core.get("isBuilding", False))
        strict_exterior_wall = bool(mov.get("strictExteriorWall", False))
        hard_core_scale = 1.0 if strict_exterior_wall else float(mov.get("hardCoreScale", 0.70))
        hard_core_shape_override = str(mov.get("hardCoreShape", "")).lower()
        can_turn_in_place = bool(mov.get("canTurnInPlace", True))
        if collision_shape == "capsule":
            cap_radius = min(col_len, col_wid) * 0.5
            breathing_padding = cap_radius * 0.25 if not is_building else 0.0
            if strict_exterior_wall or hard_core_scale >= 1.0 - 1e-9:
                hc_shape, hc_r, hc_len, hc_wid = "capsule", cap_radius, col_len, col_wid
            elif hard_core_shape_override == "capsule" or (not hard_core_shape_override and not can_turn_in_place):
                hc_shape = "capsule"
                hc_len = col_len * hard_core_scale
                hc_wid = col_wid * hard_core_scale
                hc_r = min(hc_len, hc_wid) * 0.5
            else:
                hc_shape = "circle"
                hc_r = cap_radius * hard_core_scale
                hc_len = hc_r * 2.0
                hc_wid = hc_r * 2.0
        else:
            breathing_padding = radius * 0.25 if not is_building else 0.0
            hc_shape = "circle"
            hc_r = radius * hard_core_scale
            hc_len = hc_r * 2.0
            hc_wid = hc_r * 2.0
        image_scale = float(gfx.get("imageScale", 1.0))
        image_offset_y = float(gfx.get("imageOffsetY", 0.0))
        total_frames = max(1, int(gfx.get("total_frames", 1)))
        mtype = str(mov.get("movementType", "NONE")).upper()
        target_height = float(mov.get("targetHeight", 0.0))
        surface_height = float(mov.get("surfaceHeight", 0.0))
        submerged_height = float(mov.get("submergedHeight", 0.0))
        if mtype == "AIR" and target_height == 0.0:
            target_height = 22.0
        actions = data.get("actions", [])
        has_dive_action = isinstance(actions, list) and any(
            isinstance(a, dict) and str(a.get("name", "")).lower() in ("dive", "surface")
            for a in actions
        )
        can_dive = bool(mov.get("canDive", False)) or submerged_height < 0.0 or target_height < 0.0 or has_dive_action
        is_mech = bool(data.get("legs") or data.get("arm"))
        # Show heading arrow on all mobile units (including mechs); hide only on immobile buildings / MovementType.NONE.
        show_heading_arrow = (not is_building) and (mtype != "NONE")
        default_height = submerged_height if (can_dive and submerged_height < 0.0) else target_height

        # Built-in layers (some v2 units declare image under core instead of graphics)
        builtin_back = _resolve_builtin_image_spec(
            unit_path, gfx.get("image_back") or core.get("image_back"), reforge_core, showcase_root, copied, total_frames=1
        )
        builtin_body = _resolve_builtin_image_spec(
            unit_path, gfx.get("image") or core.get("image"), reforge_core, showcase_root, copied, total_frames=total_frames
        )
        # Original layers
        orig_back = _resolve_original_output_spec(
            binding.get("back"), sources, unit_outputs, original_dir, showcase_root, copied
        )
        orig_body = _resolve_original_output_spec(
            binding.get("body"), sources, unit_outputs, original_dir, showcase_root, copied
        )

        # Visible turrets (matching CompositeUnitIconBuilder / UnitSceneProjector mount logic)
        mounts = _compute_weapon_mounts(weapons)
        default_turret_rel = gfx.get("image_turret") or core.get("image_turret")
        weapon_turret_bindings = binding.get("weaponTurrets", {}) if isinstance(binding.get("weaponTurrets"), dict) else {}
        orig_default_turret_id = binding.get("turret")

        turrets: list[dict[str, Any]] = []
        seen_default_turret = False
        for idx, w in enumerate(weapons):
            if bool(w.get("invisible", False)):
                continue
            wname = str(w.get("name", str(idx)))
            w_img_rel = w.get("image") or default_turret_rel
            if not w_img_rel or str(w_img_rel).strip().upper() == "NONE":
                continue
            if w.get("image") is None:
                if seen_default_turret:
                    continue
                seen_default_turret = True
            mx, my = mounts.get(wname, (float(w.get("x", 0.0)), float(w.get("y", 0.0))))
            w_scale = float(w.get("imageScale", image_scale))
            b_tur = _resolve_builtin_image_spec(
                unit_path, w_img_rel, reforge_core, showcase_root, copied, total_frames=1
            )
            orig_tur_id = weapon_turret_bindings.get(wname) or (orig_default_turret_id if w.get("image") is None else None)
            o_tur = _resolve_original_output_spec(
                orig_tur_id, sources, unit_outputs, original_dir, showcase_root, copied
            )
            if b_tur or o_tur:
                turrets.append({
                    "name": wname,
                    "mountX": mx,
                    "mountY": my,
                    "scale": w_scale,
                    "builtin": b_tur,
                    "original": o_tur,
                })
        # If graphics.image_turret exists and no non-invisible weapon consumed it (e.g. turret-only visuals)
        if default_turret_rel and not seen_default_turret and not turrets:
            b_tur = _resolve_builtin_image_spec(
                unit_path, default_turret_rel, reforge_core, showcase_root, copied, total_frames=1
            )
            o_tur = _resolve_original_output_spec(
                orig_default_turret_id, sources, unit_outputs, original_dir, showcase_root, copied
            )
            if b_tur or o_tur:
                turrets.append({
                    "name": "turret",
                    "mountX": 0.0,
                    "mountY": 0.0,
                    "scale": image_scale,
                    "builtin": b_tur,
                    "original": o_tur,
                })

        # Building tile footprint (matches ConstructionPlacement.snap/footprint 20px grid)
        building_footprint = None
        raw_fp = core.get("footprint")
        if is_building and isinstance(raw_fp, str):
            parts = [p.strip() for p in raw_fp.split(",")]
            if len(parts) == 4:
                try:
                    fp_l, fp_t, fp_r, fp_b = (int(v) for v in parts)
                    raw_off_x = core.get("buildingToFootprintOffsetX")
                    raw_off_y = core.get("buildingToFootprintOffsetY")
                    if raw_off_x is None and raw_off_y is None:
                        off_x, off_y = 10.0, 10.0
                    else:
                        off_x = float(raw_off_x) if raw_off_x is not None else 0.0
                        off_y = float(raw_off_y) if raw_off_y is not None else 0.0
                    cols = max(1, fp_r - fp_l + 1)
                    rows = max(1, fp_b - fp_t + 1)
                    building_footprint = {
                        "left": fp_l,
                        "top": fp_t,
                        "right": fp_r,
                        "bottom": fp_b,
                        "offX": off_x,
                        "offY": off_y,
                        "cols": cols,
                        "rows": rows,
                        "minX": fp_l * 20.0 - off_x,
                        "minY": fp_t * 20.0 - off_y,
                        "width": cols * 20.0,
                        "height": rows * 20.0,
                    }
                except ValueError:
                    building_footprint = None

        category = _classify_unit(data, unit_id)
        records.append({
            "id": unit_id,
            "file": unit_path.name,
            "nameEn": str(core.get("displayText", unit_id)),
            "nameZh": str(core.get("displayText_zh", core.get("displayText", unit_id))),
            "descZh": str(core.get("displayDescription_zh", "")).replace("[[", "").replace("]]", " ").strip(),
            "category": category,
            "price": int(core.get("price", 0)),
            "maxHp": float(core.get("maxHp", 0.0)),
            "mass": float(core.get("mass", 0.0)),
            "techLevel": int(core.get("techLevel", 1)),
            "isBuilding": is_building,
            "buildingFootprint": building_footprint,
            "isMech": is_mech,
            "movementType": mtype,
            "moveSpeed": float(mov.get("moveSpeed", 0.0)),
            "canTurnInPlace": can_turn_in_place,
            "canDive": can_dive,
            "defaultHeight": default_height,
            "surfaceHeight": surface_height,
            "submergedHeight": submerged_height,
            "radius": radius,
            "displayRadius": display_radius,
            "collisionShape": collision_shape,
            "collisionLength": col_len,
            "collisionWidth": col_wid,
            "hardCoreScale": hard_core_scale,
            "strictExteriorWall": strict_exterior_wall,
            "hardCoreShape": hc_shape,
            "hardCoreRadius": hc_r,
            "hardCoreLength": hc_len,
            "hardCoreWidth": hc_wid,
            "bufferPadding": breathing_padding,
            "imageScale": image_scale,
            "imageOffsetY": image_offset_y,
            "totalFrames": total_frames,
            "showHeadingArrow": show_heading_arrow,
            "layers": {
                "builtin": {"back": builtin_back, "body": builtin_body},
                "original": {"back": orig_back, "body": orig_body},
                "turrets": turrets,
            },
        })
    return records


def collect_sounds(
    repo: Path,
    showcase_root: Path,
    original_dir: Path | None,
    copied: set[str],
) -> list[dict[str, Any]]:
    sounds_dir = repo / "Engine" / "client" / "src" / "main" / "resources" / "sounds"
    sounds_manifest = json.loads((sounds_dir / "sounds.json").read_text(encoding="utf-8"))
    sound_files = sounds_manifest.get("sounds", {})
    event_map = sounds_manifest.get("events", {})

    res_prof_path = repo / "Engine" / "pc" / "src" / "main" / "resources" / "visuals" / "pc-original-resources-profile.json"
    res_prof = json.loads(res_prof_path.read_text(encoding="utf-8"))
    orig_events = {row["eventId"]: row["sourcePath"] for row in res_prof.get("events", [])}

    records: list[dict[str, Any]] = []
    for idx, event_id, group, title_zh, trigger_zh in SOUND_CATALOG_META:
        sound_ref = event_map.get(event_id, {}).get("sound", "")
        wav_name = sound_files.get(sound_ref, {}).get("file", "")
        builtin_rel = None
        if wav_name:
            builtin_rel = _copy_asset_dedup(
                sounds_dir / wav_name, showcase_root, f"assets/builtin/sounds/{wav_name}", copied
            )
        orig_rel = None
        orig_src_path = orig_events.get(event_id)
        if original_dir is not None and orig_src_path:
            orig_rel = _copy_asset_dedup(
                original_dir / orig_src_path, showcase_root, f"assets/original/{orig_src_path}", copied
            )
        records.append({
            "index": idx,
            "eventId": event_id,
            "shortId": event_id.split("/")[-1],
            "group": group,
            "titleZh": title_zh,
            "triggerZh": trigger_zh,
            "builtinFile": builtin_rel,
            "originalFile": orig_rel,
            "originalSourceRel": orig_src_path if original_dir is not None else None,
        })
    return records


def build_default_movement_slot() -> dict[str, Any]:
    return {
        "schemaVersion": 1,
        "title": "多向移动与导航轨迹展示槽位",
        "description": "将真 GL 多向移动关键帧、2 秒标红接触图或 GIF 放入 assets/movement/ 并在本 JSON 的 items 数组登记后，刷新即可自动渲染对比。",
        "items": [],
        "plannedSamples": [
            {"id": "heavy-artillery-scrape", "title": "重型火炮侧后剐蹭零抽搐脱困（ENG-TEST015-003）", "directions": ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]},
            {"id": "carrier-k-turn-bay", "title": "实验航母 & 战列舰狭窄港湾 K-Turn 倒车转向", "directions": ["N", "E", "S", "W"]},
            {"id": "submarine-dive-surface", "title": "潜艇潜航/上浮高度同步与水下穿行", "directions": ["Surface", "Submerged"]},
        ],
    }


def build_default_ui_slot(sounds: list[dict[str, Any]]) -> dict[str, Any]:
    ui_sounds = [s for s in sounds if s["group"] == "ui"]
    return {
        "schemaVersion": 1,
        "title": "客户端界面 & 提示音效联动槽位",
        "description": "将主菜单、遭遇战大厅、设置页、局内 HUD 与终局结算截图放入 assets/ui/ 并在本 JSON 的 screens 数组登记后，即可与 #22~#36 界面音效联动试听。",
        "screens": [],
        "linkedUiSounds": [
            {
                "index": s["index"],
                "eventId": s["eventId"],
                "shortId": s["shortId"],
                "titleZh": s["titleZh"],
                "triggerZh": s["triggerZh"],
                "builtinFile": s["builtinFile"],
                "originalFile": s["originalFile"],
            }
            for s in ui_sounds
        ],
    }


OFFICIAL_APP_ICON_SVG_REL = Path("Engine/client/src/main/resources/icons/app-icon.svg")


def load_inline_favicon_data_uri(repo: Path) -> str:
    """Load the public S1 SVG icon and encode it as an inline Data URI for HTML favicon."""
    svg_path = repo / OFFICIAL_APP_ICON_SVG_REL
    if not svg_path.is_file():
        return ""
    encoded = base64.b64encode(svg_path.read_bytes()).decode("ascii")
    return f"data:image/svg+xml;base64,{encoded}"


def render_html(payload: dict[str, Any], favicon_data_uri: str = "") -> str:
    data_json = json.dumps(payload, ensure_ascii=False).replace("</", "<\\/")
    favicon_tag = (
        f'\n<link rel="icon" type="image/svg+xml" href="{favicon_data_uri}">'
        if favicon_data_uri
        else ""
    )
    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">{favicon_tag}
<title>RustedWarfare-Reforge · 本地离线交互检阅展示板</title>
<style>
  :root {{
    --bg: #0d1217;
    --panel: #151c24;
    --panel-alt: #1b242f;
    --border: #2a3644;
    --text: #e6edf3;
    --muted: #8b9bb0;
    --accent: #38bdf8;
    --amber: #f5b841;
    --green: #34d399;
    --danger: #f87171;
    --mono: ui-monospace, SFMono-Regular, Menlo, Consolas, "JetBrains Mono", monospace;
    --sans: "Segoe UI", "Microsoft YaHei UI", system-ui, -apple-system, sans-serif;
  }}
  * {{ box-sizing: border-box; }}
  body {{
    margin: 0;
    background: var(--bg);
    color: var(--text);
    font-family: var(--sans);
    font-size: 13px;
    line-height: 1.45;
  }}
  header {{
    position: sticky;
    top: 0;
    z-index: 30;
    background: #10161d;
    border-bottom: 1px solid var(--border);
    padding: 10px 18px;
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
  }}
  .brand {{
    display: flex;
    align-items: baseline;
    gap: 10px;
  }}
  .brand h1 {{
    margin: 0;
    font-size: 15px;
    font-weight: 700;
    letter-spacing: 0.02em;
  }}
  .brand .meta {{
    font-family: var(--mono);
    font-size: 11px;
    color: var(--muted);
  }}
  .tabs {{
    display: flex;
    gap: 6px;
    flex-wrap: wrap;
  }}
  .tab-btn {{
    background: var(--panel);
    color: var(--muted);
    border: 1px solid var(--border);
    padding: 6px 12px;
    border-radius: 4px;
    cursor: pointer;
    font-size: 12px;
    font-weight: 600;
  }}
  .tab-btn:hover {{ color: var(--text); border-color: #42556b; }}
  .tab-btn.active {{
    background: #1a2d3d;
    color: var(--accent);
    border-color: var(--accent);
  }}
  .track-bar {{
    display: flex;
    align-items: center;
    gap: 8px;
    font-size: 12px;
  }}
  .seg {{
    display: inline-flex;
    border: 1px solid var(--border);
    border-radius: 4px;
    overflow: hidden;
  }}
  .seg button {{
    background: var(--panel);
    color: var(--muted);
    border: none;
    padding: 5px 10px;
    cursor: pointer;
    font-size: 12px;
  }}
  .seg button.active {{
    background: var(--accent);
    color: #06131c;
    font-weight: 700;
  }}
  .seg button:disabled {{
    opacity: 0.4;
    cursor: not-allowed;
  }}
  main {{
    padding: 14px 18px 40px;
    max-width: 1760px;
    margin: 0 auto;
  }}
  .tab-pane {{ display: none; }}
  .tab-pane.active {{ display: block; }}
  .toolbar {{
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 6px;
    padding: 10px 12px;
    margin-bottom: 14px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }}
  .toolbar-row {{
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
  }}
  .cat-btn {{
    background: var(--panel-alt);
    color: var(--muted);
    border: 1px solid var(--border);
    padding: 4px 10px;
    border-radius: 4px;
    cursor: pointer;
    font-size: 12px;
  }}
  .cat-btn.active {{
    background: #233344;
    color: var(--text);
    border-color: var(--accent);
  }}
  input[type="search"], select {{
    background: var(--bg);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 4px;
    padding: 5px 9px;
    font-size: 12px;
  }}
  input[type="search"] {{ min-width: 220px; }}
  label.chk {{
    display: inline-flex;
    align-items: center;
    gap: 5px;
    font-size: 12px;
    color: var(--text);
    cursor: pointer;
    padding: 2px 6px;
    border-radius: 4px;
    background: var(--panel-alt);
    border: 1px solid var(--border);
  }}
  .count-badge {{
    margin-left: auto;
    font-family: var(--mono);
    font-size: 12px;
    color: var(--muted);
  }}
  .unit-grid {{
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(228px, 1fr));
    gap: 12px;
  }}
  .unit-card {{
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 6px;
    overflow: hidden;
    display: flex;
    flex-direction: column;
    cursor: pointer;
    transition: border-color 0.12s;
  }}
  .unit-card:hover {{ border-color: var(--accent); }}
  .unit-card.modified {{ border-color: var(--amber); }}
  .card-canvas-wrap {{
    background: #10161c;
    display: flex;
    align-items: center;
    justify-content: center;
    height: 168px;
    position: relative;
    border-bottom: 1px solid var(--border);
  }}
  .card-canvas-wrap canvas {{ image-rendering: pixelated; }}
  .card-mini-tools {{
    position: absolute;
    top: 6px;
    right: 6px;
    display: flex;
    gap: 4px;
  }}
  .mini-btn {{
    background: rgba(13, 18, 23, 0.85);
    color: var(--muted);
    border: 1px solid var(--border);
    border-radius: 3px;
    font-size: 10px;
    padding: 2px 5px;
    cursor: pointer;
    font-family: var(--mono);
  }}
  .mini-btn.on {{ color: var(--amber); border-color: var(--amber); }}
  .card-body {{
    padding: 8px 10px;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }}
  .card-title {{
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    gap: 6px;
  }}
  .card-title strong {{ font-size: 13px; }}
  .card-id {{
    font-family: var(--mono);
    font-size: 11px;
    color: var(--muted);
  }}
  .card-spec {{
    font-family: var(--mono);
    font-size: 11px;
    color: #b7c6d8;
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }}
  .tag {{
    display: inline-block;
    padding: 1px 5px;
    border-radius: 3px;
    font-size: 10px;
    font-family: var(--mono);
    border: 1px solid var(--border);
    color: var(--muted);
  }}
  .tag.capsule {{ color: var(--amber); border-color: #6b5221; }}
  .tag.offset {{ color: var(--accent); border-color: #1e4d6b; }}
  /* Inspector modal */
  .modal-backdrop {{
    position: fixed;
    inset: 0;
    background: rgba(5, 8, 12, 0.78);
    z-index: 60;
    display: none;
    align-items: center;
    justify-content: center;
    padding: 18px;
  }}
  .modal-backdrop.open {{ display: flex; }}
  .modal {{
    background: var(--panel);
    border: 1px solid #3a4a5e;
    border-radius: 8px;
    width: min(1040px, 96vw);
    max-height: 92vh;
    overflow: auto;
    display: grid;
    grid-template-columns: 1.15fr 1fr;
  }}
  @media (max-width: 820px) {{
    .modal {{ grid-template-columns: 1fr; }}
  }}
  .modal-stage {{
    background: #0b1015;
    padding: 14px;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 10px;
    border-right: 1px solid var(--border);
  }}
  .modal-stage canvas {{
    border: 1px solid var(--border);
    background: #10171f;
    image-rendering: pixelated;
  }}
  .modal-controls {{
    padding: 14px 16px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }}
  .modal-header {{
    display: flex;
    justify-content: space-between;
    align-items: center;
    border-bottom: 1px solid var(--border);
    padding-bottom: 8px;
  }}
  .ctrl-row {{
    display: grid;
    grid-template-columns: 118px 1fr 56px;
    align-items: center;
    gap: 8px;
    font-size: 12px;
  }}
  .ctrl-row code {{
    font-family: var(--mono);
    text-align: right;
    color: var(--amber);
  }}
  .btn {{
    background: var(--panel-alt);
    color: var(--text);
    border: 1px solid var(--border);
    padding: 6px 11px;
    border-radius: 4px;
    cursor: pointer;
    font-size: 12px;
    font-weight: 600;
  }}
  .btn:hover {{ border-color: var(--accent); }}
  .btn.primary {{
    background: var(--accent);
    color: #06131c;
    border-color: var(--accent);
  }}
  pre.json-out {{
    margin: 0;
    background: var(--bg);
    border: 1px solid var(--border);
    border-radius: 4px;
    padding: 8px;
    font-family: var(--mono);
    font-size: 11px;
    color: #c9d8e8;
    max-height: 150px;
    overflow: auto;
    white-space: pre-wrap;
  }}
  /* Sound table */
  .sound-group-title {{
    margin: 16px 0 8px;
    font-size: 14px;
    border-left: 3px solid var(--accent);
    padding-left: 8px;
  }}
  table.sound-table {{
    width: 100%;
    border-collapse: collapse;
    background: var(--panel);
    border: 1px solid var(--border);
  }}
  table.sound-table th, table.sound-table td {{
    padding: 8px 10px;
    border-bottom: 1px solid var(--border);
    text-align: left;
    font-size: 12px;
  }}
  table.sound-table th {{
    background: var(--panel-alt);
    color: var(--muted);
    font-weight: 600;
  }}
  .play-btn {{
    background: #192938;
    color: var(--accent);
    border: 1px solid #2b4a63;
    border-radius: 4px;
    padding: 4px 9px;
    cursor: pointer;
    font-size: 12px;
  }}
  .play-btn:hover {{ background: #21374c; }}
  .play-btn.orig {{ color: var(--amber); border-color: #6b5221; background: #272013; }}
  .play-btn:disabled {{ opacity: 0.35; cursor: not-allowed; }}
  .slot-box {{
    background: var(--panel);
    border: 1px dashed #3d4f63;
    border-radius: 6px;
    padding: 16px;
    margin-bottom: 14px;
  }}
  .slot-grid {{
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
    gap: 12px;
    margin-top: 12px;
  }}
  .slot-card {{
    background: var(--panel-alt);
    border: 1px solid var(--border);
    border-radius: 6px;
    padding: 12px;
  }}
  .toast {{
    position: fixed;
    bottom: 18px;
    right: 18px;
    background: #143025;
    color: var(--green);
    border: 1px solid #22664a;
    padding: 8px 14px;
    border-radius: 5px;
    font-size: 12px;
    z-index: 90;
    display: none;
  }}
</style>
</head>
<body>
<header>
  <div class="brand">
    <h1>RustedWarfare-Reforge 本地检阅展示板</h1>
    <span class="meta" id="headerMeta"></span>
  </div>
  <nav class="tabs" role="tablist">
    <button class="tab-btn active" data-tab="units">Tab 1 · 单位 &amp; 碰撞箱 (<span id="tabUnitCount">0</span>)</button>
    <button class="tab-btn" data-tab="sounds">Tab 2 · 音效双轨试听 (<span id="tabSoundCount">0</span>)</button>
    <button class="tab-btn" data-tab="movement">Tab 3 · 多向移动展示槽位</button>
    <button class="tab-btn" data-tab="ui">Tab 4 · 界面 &amp; 提示音效联动</button>
  </nav>
  <div class="track-bar">
    <span>素材轨道:</span>
    <div class="seg">
      <button id="trackOriginalBtn">原版素材</button>
      <button id="trackBuiltinBtn">自有占位</button>
    </div>
  </div>
</header>

<main>
  <!-- TAB 1: UNITS & COLLISION BOXES -->
  <section id="pane-units" class="tab-pane active">
    <div class="toolbar">
      <div class="toolbar-row" id="categoryBar"></div>
      <div class="toolbar-row">
        <input type="search" id="unitSearch" placeholder="按 ID / 中文名 / 英文名搜索...">
        <label style="font-size:12px;color:var(--muted)">缩放:
          <select id="zoomSelect">
            <option value="1">1×</option>
            <option value="2" selected>2×</option>
            <option value="3">3×</option>
            <option value="4">4×</option>
          </select>
        </label>
        <label class="chk"><input type="checkbox" id="ovCollision" checked>碰撞箱</label>
        <label class="chk"><input type="checkbox" id="ovBuffer">接触缓冲圈</label>
        <label class="chk"><input type="checkbox" id="ovArrow" checked>方向箭头</label>
        <label class="chk"><input type="checkbox" id="ovCrosshair" checked>中心十字线</label>
        <label class="chk"><input type="checkbox" id="ovGrid">像素网格 (10/20px)</label>
        <label class="chk"><input type="checkbox" id="ovHeight" checked>高度偏移对照</label>
        <span class="count-badge" id="unitShownCount"></span>
      </div>
    </div>
    <div class="unit-grid" id="unitGrid"></div>
  </section>

  <!-- TAB 2: SOUNDS -->
  <section id="pane-sounds" class="tab-pane">
    <div class="toolbar">
      <div class="toolbar-row">
        <input type="search" id="soundSearch" placeholder="搜索声音事件 ID / 中文名 / 触发场景...">
        <label style="font-size:12px;color:var(--muted);display:inline-flex;align-items:center;gap:6px;">
          音量: <input type="range" id="soundVol" min="0" max="100" value="80"> <code id="soundVolLabel">80%</code>
        </label>
        <span class="count-badge" id="soundStatusText"></span>
      </div>
    </div>
    <h2 class="sound-group-title">一、权威世界声音事件（#1 ~ #21）</h2>
    <table class="sound-table">
      <thead><tr><th style="width:48px">#</th><th style="width:230px">事件 ID</th><th style="width:160px">中文名称</th><th>触发场景</th><th style="width:230px">双轨一键试听</th></tr></thead>
      <tbody id="soundWorldBody"></tbody>
    </table>
    <h2 class="sound-group-title">二、客户端本地界面 / 指令 / 警报 / 结算音效（#22 ~ #36）</h2>
    <table class="sound-table">
      <thead><tr><th style="width:48px">#</th><th style="width:230px">事件 ID</th><th style="width:160px">中文名称</th><th>触发场景</th><th style="width:230px">双轨一键试听</th></tr></thead>
      <tbody id="soundUiBody"></tbody>
    </table>
  </section>

  <!-- TAB 3: MOVEMENT SLOT -->
  <section id="pane-movement" class="tab-pane">
    <div class="slot-box">
      <h2 style="margin:0 0 6px;font-size:15px;" id="mvTitle">多向移动展示槽位</h2>
      <p style="margin:0 0 10px;color:var(--muted);" id="mvDesc"></p>
      <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center;">
        <span class="tag">数据源: data/movement-showcase.json</span>
        <label class="btn" style="display:inline-block;">本地加载 movement-showcase.json <input type="file" id="mvFileInput" accept=".json" style="display:none;"></label>
      </div>
      <div class="slot-grid" id="mvSlotGrid"></div>
    </div>
  </section>

  <!-- TAB 4: UI + SOUND SLOT -->
  <section id="pane-ui" class="tab-pane">
    <div class="slot-box">
      <h2 style="margin:0 0 6px;font-size:15px;" id="uiTitle">界面 &amp; 提示音效联动展示槽位</h2>
      <p style="margin:0 0 10px;color:var(--muted);" id="uiDesc"></p>
      <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center;">
        <span class="tag">数据源: data/ui-showcase.json</span>
        <label class="btn" style="display:inline-block;">本地加载 ui-showcase.json <input type="file" id="uiFileInput" accept=".json" style="display:none;"></label>
      </div>
      <div class="slot-grid" id="uiScreenGrid"></div>
    </div>
    <h3 style="margin:12px 0 8px;font-size:13px;color:var(--muted);">已联动界面音效快捷试听（#22 ~ #36）</h3>
    <div class="slot-grid" id="uiSoundQuickGrid"></div>
  </section>
</main>

<!-- UNIT INSPECTOR MODAL -->
<div class="modal-backdrop" id="inspectorBackdrop">
  <div class="modal" role="dialog" aria-modal="true">
    <div class="modal-stage">
      <canvas id="inspectorCanvas" width="460" height="420"></canvas>
      <div class="toolbar-row" style="justify-content:center;">
        <label style="font-size:12px;color:var(--muted)">检阅倍率:
          <select id="inspZoom">
            <option value="2">2×</option>
            <option value="3" selected>3×</option>
            <option value="4">4×</option>
            <option value="6">6×</option>
          </select>
        </label>
        <label style="font-size:12px;color:var(--muted)">朝向角:
          <input type="range" id="inspHeading" min="0" max="360" step="5" value="0" style="width:120px;">
          <code id="inspHeadingVal" style="font-family:var(--mono);color:var(--accent)">0°</code>
        </label>
      </div>
      <div id="inspMetaText" style="font-family:var(--mono);font-size:11px;color:var(--muted);text-align:center;"></div>
    </div>
    <div class="modal-controls">
      <div class="modal-header">
        <div>
          <strong id="inspName" style="font-size:15px;"></strong>
          <div id="inspId" style="font-family:var(--mono);font-size:11px;color:var(--muted);"></div>
        </div>
        <button class="btn" id="inspCloseBtn">关闭 (Esc)</button>
      </div>
      <div class="ctrl-row">
        <span>碰撞形状</span>
        <select id="editShape">
          <option value="circle">circle (圆形)</option>
          <option value="capsule">capsule (胶囊)</option>
        </select>
        <code id="valShape"></code>
      </div>
      <div class="ctrl-row">
        <span>radius (半径)</span>
        <input type="range" id="editRadius" min="4" max="80" step="0.5">
        <code id="valRadius"></code>
      </div>
      <div class="ctrl-row">
        <span>collisionLength</span>
        <input type="range" id="editLen" min="8" max="200" step="1">
        <code id="valLen"></code>
      </div>
      <div class="ctrl-row">
        <span>collisionWidth</span>
        <input type="range" id="editWid" min="6" max="140" step="1">
        <code id="valWid"></code>
      </div>
      <div class="ctrl-row">
        <span>imageOffsetY</span>
        <input type="range" id="editOffY" min="-30" max="30" step="0.5">
        <code id="valOffY"></code>
      </div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:4px;">
        <button class="btn primary" id="copyJsonBtn">复制修正 JSON</button>
        <button class="btn" id="copySummaryBtn">复制意见摘要</button>
        <button class="btn" id="resetEditBtn">恢复默认值</button>
      </div>
      <pre class="json-out" id="inspJsonPreview"></pre>
    </div>
  </div>
</div>

<div class="toast" id="toast"></div>
<audio id="audioPlayer" preload="none"></audio>

<script id="showcase-data" type="application/json">{data_json}</script>
<script>
(function() {{
  const DATA = JSON.parse(document.getElementById('showcase-data').textContent);
  const state = {{
    tab: 'units',
    track: DATA.meta.hasOriginalAssets ? 'original' : 'builtin',
    category: 'all',
    search: '',
    zoom: 2,
    overlays: {{
      collision: true,
      buffer: false,
      arrow: true,
      crosshair: true,
      grid: false,
      height: true
    }},
    cardOverrides: {{}},
    edits: {{}},
    inspectedId: null,
    inspZoom: 3,
    inspHeading: 0,
    soundSearch: '',
    soundVolume: 0.8
  }};

  const imgCache = new Map();
  function getImage(src) {{
    if (!src) return null;
    let entry = imgCache.get(src);
    if (!entry) {{
      const img = new Image();
      entry = {{ img, loaded: false, failed: false }};
      img.onload = () => {{ entry.loaded = true; scheduleRedraw(); }};
      img.onerror = () => {{ entry.failed = true; }};
      img.src = src;
      imgCache.set(src, entry);
    }}
    return entry;
  }}

  let redrawQueued = false;
  function scheduleRedraw() {{
    if (redrawQueued) return;
    redrawQueued = true;
    requestAnimationFrame(() => {{
      redrawQueued = false;
      redrawAllVisibleCards();
      if (state.inspectedId) drawInspector();
    }});
  }}

  function showToast(msg) {{
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.style.display = 'block';
    clearTimeout(el._timer);
    el._timer = setTimeout(() => {{ el.style.display = 'none'; }}, 2200);
  }}

  function copyText(text, label) {{
    if (navigator.clipboard && navigator.clipboard.writeText) {{
      navigator.clipboard.writeText(text).then(() => showToast('已复制: ' + label)).catch(() => fallbackCopy(text, label));
    }} else {{
      fallbackCopy(text, label);
    }}
  }}
  function fallbackCopy(text, label) {{
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    try {{ document.execCommand('copy'); showToast('已复制: ' + label); }}
    catch (e) {{ showToast('复制失败，请手动选中文本框'); }}
    document.body.removeChild(ta);
  }}

  function safeMediaSrc(raw) {{
    if (typeof raw !== 'string') return null;
    const s = raw.trim();
    if (!s) return null;
    if (/^data:image\\/(png|jpeg|jpg|gif|webp);base64,[A-Za-z0-9+/=]+$/i.test(s)) return s;
    if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(s) || s.startsWith('//') || s.includes('..')) return null;
    return s;
  }}

  function getUnitEffective(u) {{
    const ed = state.edits[u.id];
    const eff = ed ? Object.assign({{}}, u, ed) : Object.assign({{}}, u);
    eff.showHeadingArrow = (!eff.isBuilding) && (eff.movementType !== 'NONE');
    return eff;
  }}

  function isUnitModified(u) {{
    const ed = state.edits[u.id];
    if (!ed) return false;
    return ed.collisionShape !== u.collisionShape ||
      ed.radius !== u.radius ||
      ed.collisionLength !== u.collisionLength ||
      ed.collisionWidth !== u.collisionWidth ||
      ed.imageOffsetY !== u.imageOffsetY;
  }}

  function drawLayer(ctx, spec, cx, cy, scale, offsetPxX, offsetPxY) {{
    if (!spec || !spec.src) return;
    const entry = getImage(spec.src);
    if (!entry || !entry.loaded) return;
    const dw = spec.dw * scale;
    const dh = spec.dh * scale;
    ctx.drawImage(entry.img, spec.sx, spec.sy, spec.sw, spec.sh, cx + offsetPxX - dw * 0.5, cy + offsetPxY - dh * 0.5, dw, dh);
  }}

  function drawCapsule(ctx, lenPx, widPx, strokeStyle, lineWidth, dashed) {{
    const major = Math.max(lenPx, widPx);
    const minor = Math.min(lenPx, widPx);
    const r = minor * 0.5;
    const halfSeg = Math.max(0, (major - minor) * 0.5);
    ctx.save();
    ctx.strokeStyle = strokeStyle;
    ctx.lineWidth = lineWidth;
    if (dashed) ctx.setLineDash([4, 3]);
    ctx.beginPath();
    if (lenPx >= widPx) {{
      // Facing North (-Y): capsule spine along Y axis
      ctx.arc(0, -halfSeg, r, Math.PI, 0, false);
      ctx.arc(0, halfSeg, r, 0, Math.PI, false);
    }} else {{
      ctx.arc(-halfSeg, 0, r, Math.PI * 0.5, Math.PI * 1.5, false);
      ctx.arc(halfSeg, 0, r, -Math.PI * 0.5, Math.PI * 0.5, false);
    }}
    ctx.closePath();
    ctx.stroke();
    ctx.restore();
  }}

  function drawUnitCanvas(canvas, unit, zoom, headingDeg, ov) {{
    const u = getUnitEffective(unit);
    const ctx = canvas.getContext('2d');
    const W = canvas.width;
    const H = canvas.height;
    ctx.clearRect(0, 0, W, H);
    ctx.imageSmoothingEnabled = false;

    const cx = W * 0.5;
    const cy = H * 0.5;

    // Pixel grid (10px minor / 20px tile major)
    if (ov.grid) {{
      const step10 = 10 * zoom;
      const step20 = 20 * zoom;
      ctx.save();
      ctx.lineWidth = 1;
      for (let x = cx % step10; x < W; x += step10) {{
        const major = Math.abs((x - cx) % step20) < 0.5;
        ctx.strokeStyle = major ? 'rgba(120,160,200,0.22)' : 'rgba(120,160,200,0.09)';
        ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, H); ctx.stroke();
      }}
      for (let y = cy % step10; y < H; y += step10) {{
        const major = Math.abs((y - cy) % step20) < 0.5;
        ctx.strokeStyle = major ? 'rgba(120,160,200,0.22)' : 'rgba(120,160,200,0.09)';
        ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(W, y); ctx.stroke();
      }}
      ctx.restore();
    }}

    const hWorld = (ov.height && Math.abs(u.defaultHeight) > 0.1) ? u.defaultHeight : 0;
    const bodyCy = cy - hWorld * zoom * 0.55;
    const groundCy = cy + hWorld * zoom * 0.45;
    const rad = headingDeg * Math.PI / 180;

    // Ground shadow reference when height offset is active
    if (hWorld !== 0) {{
      ctx.save();
      ctx.translate(cx, groundCy);
      ctx.rotate(rad);
      ctx.fillStyle = 'rgba(0,0,0,0.38)';
      ctx.strokeStyle = 'rgba(148,163,184,0.45)';
      ctx.setLineDash([3, 3]);
      ctx.beginPath();
      ctx.ellipse(0, 0, (u.collisionShape === 'capsule' ? u.collisionWidth * 0.5 : u.radius) * zoom, (u.collisionShape === 'capsule' ? u.collisionLength * 0.5 : u.radius) * zoom, 0, 0, Math.PI * 2);
      ctx.fill();
      ctx.stroke();
      ctx.restore();
      ctx.save();
      ctx.strokeStyle = 'rgba(148,163,184,0.35)';
      ctx.setLineDash([2, 2]);
      ctx.beginPath(); ctx.moveTo(cx, groundCy); ctx.lineTo(cx, bodyCy); ctx.stroke();
      ctx.restore();
    }}

    // Unit sprites (rotated around bodyCy)
    const trackKey = (state.track === 'original' && u.layers.original.body) ? 'original' : 'builtin';
    const layerSet = u.layers[trackKey];
    ctx.save();
    ctx.translate(cx, bodyCy);
    ctx.rotate(rad);
    const bodyOffY = -u.imageOffsetY * u.imageScale * zoom;
    drawLayer(ctx, layerSet.back, 0, 0, zoom * u.imageScale, 0, 0);
    drawLayer(ctx, layerSet.body, 0, 0, zoom * u.imageScale, 0, bodyOffY);
    for (const t of u.layers.turrets) {{
      const tSpec = (state.track === 'original' && t.original) ? t.original : t.builtin;
      if (!tSpec) continue;
      const tScale = zoom * (t.scale || u.imageScale);
      drawLayer(ctx, tSpec, 0, 0, tScale, t.mountX * zoom, -t.mountY * zoom);
    }}

    // Contact buffer
    if (ov.buffer && u.bufferPadding > 0) {{
      if (u.collisionShape === 'capsule') {{
        drawCapsule(ctx, (u.collisionLength + u.bufferPadding * 2) * zoom, (u.collisionWidth + u.bufferPadding * 2) * zoom, 'rgba(56,189,248,0.55)', 1.25, true);
      }} else {{
        ctx.save();
        ctx.strokeStyle = 'rgba(56,189,248,0.55)';
        ctx.lineWidth = 1.25;
        ctx.setLineDash([4, 3]);
        ctx.beginPath();
        ctx.arc(0, 0, (u.radius + u.bufferPadding) * zoom, 0, Math.PI * 2);
        ctx.stroke();
        ctx.restore();
      }}
    }}

    // Collision shape (buildings also draw authoritative square tile footprint in emerald)
    if (ov.collision) {{
      if (u.buildingFootprint) {{
        const fp = u.buildingFootprint;
        const rx = fp.minX * zoom;
        const ry = fp.minY * zoom;
        const rw = fp.width * zoom;
        const rh = fp.height * zoom;
        ctx.save();
        ctx.fillStyle = 'rgba(52,211,153,0.10)';
        ctx.fillRect(rx, ry, rw, rh);
        ctx.strokeStyle = 'rgba(52,211,153,0.32)';
        ctx.lineWidth = 1;
        for (let c = 1; c < fp.cols; c++) {{
          const gx = rx + c * 20 * zoom;
          ctx.beginPath(); ctx.moveTo(gx, ry); ctx.lineTo(gx, ry + rh); ctx.stroke();
        }}
        for (let r = 1; r < fp.rows; r++) {{
          const gy = ry + r * 20 * zoom;
          ctx.beginPath(); ctx.moveTo(rx, gy); ctx.lineTo(rx + rw, gy); ctx.stroke();
        }}
        ctx.strokeStyle = '#34d399';
        ctx.lineWidth = 1.8;
        ctx.strokeRect(rx, ry, rw, rh);
        ctx.restore();
      }}
      if (u.collisionShape === 'capsule') {{
        drawCapsule(ctx, u.collisionLength * zoom, u.collisionWidth * zoom, '#f5b841', 1.8, false);
      }} else {{
        ctx.save();
        ctx.strokeStyle = u.buildingFootprint ? 'rgba(245,184,65,0.72)' : '#f5b841';
        ctx.lineWidth = u.buildingFootprint ? 1.3 : 1.8;
        if (u.buildingFootprint) ctx.setLineDash([4, 3]);
        ctx.beginPath();
        ctx.arc(0, 0, u.radius * zoom, 0, Math.PI * 2);
        ctx.stroke();
        ctx.restore();
      }}
      if (!u.buildingFootprint && !u.strictExteriorWall && u.hardCoreScale < 0.999) {{
        if (u.hardCoreShape === 'capsule') {{
          drawCapsule(ctx, u.hardCoreLength * zoom, u.hardCoreWidth * zoom, 'rgba(255,122,56,0.9)', 1.25, false);
        }} else {{
          ctx.save();
          ctx.strokeStyle = 'rgba(255,122,56,0.9)';
          ctx.lineWidth = 1.25;
          ctx.beginPath();
          ctx.arc(0, 0, u.hardCoreRadius * zoom, 0, Math.PI * 2);
          ctx.stroke();
          ctx.restore();
        }}
      }}
    }}

    // Heading arrow (matching ENG-TEST015-002 showHeadingArrow rule)
    if (ov.arrow && u.showHeadingArrow) {{
      const frontDist = (u.collisionShape === 'capsule' ? u.collisionLength * 0.5 : u.radius) * zoom;
      const tipY = -frontDist - Math.max(7, 4 * zoom);
      const baseY = -frontDist - 1.5;
      const wing = Math.max(4, 2.4 * zoom);
      ctx.save();
      ctx.strokeStyle = '#f5b841';
      ctx.lineWidth = 1.8;
      ctx.beginPath();
      ctx.moveTo(-wing, baseY);
      ctx.lineTo(0, tipY);
      ctx.lineTo(wing, baseY);
      ctx.stroke();
      ctx.restore();
    }}
    ctx.restore();

    // Center crosshair
    if (ov.crosshair) {{
      ctx.save();
      ctx.strokeStyle = 'rgba(56,189,248,0.65)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(cx - 8, bodyCy); ctx.lineTo(cx + 8, bodyCy);
      ctx.moveTo(cx, bodyCy - 8); ctx.lineTo(cx, bodyCy + 8);
      ctx.stroke();
      ctx.restore();
    }}
  }}

  const CATEGORIES = [
    {{ id: 'all', label: '全部' }},
    {{ id: 'land', label: '陆军' }},
    {{ id: 'naval', label: '海军' }},
    {{ id: 'sub', label: '潜艇' }},
    {{ id: 'air', label: '空军' }},
    {{ id: 'building', label: '建筑' }},
    {{ id: 'experimental', label: '实验' }},
    {{ id: 'capsule', label: '胶囊专属' }},
    {{ id: 'module', label: '模块/附着' }}
  ];

  function matchesUnit(u) {{
    if (state.category === 'capsule') {{
      if (getUnitEffective(u).collisionShape !== 'capsule') return false;
    }} else if (state.category !== 'all' && u.category !== state.category) {{
      return false;
    }}
    if (state.search) {{
      const q = state.search.toLowerCase();
      if (!u.id.toLowerCase().includes(q) && !u.nameZh.toLowerCase().includes(q) && !u.nameEn.toLowerCase().includes(q)) {{
        return false;
      }}
    }}
    return true;
  }}

  function renderCategoryBar() {{
    const bar = document.getElementById('categoryBar');
    bar.innerHTML = '';
    for (const c of CATEGORIES) {{
      const count = DATA.units.filter(u => c.id === 'all' ? true : (c.id === 'capsule' ? getUnitEffective(u).collisionShape === 'capsule' : u.category === c.id)).length;
      const btn = document.createElement('button');
      btn.className = 'cat-btn' + (state.category === c.id ? ' active' : '');
      btn.textContent = `${{c.label}} (${{count}})`;
      btn.onclick = () => {{ state.category = c.id; renderCategoryBar(); renderUnitGrid(); }};
      bar.appendChild(btn);
    }}
  }}

  const visibleCardCanvases = [];
  function renderUnitGrid() {{
    const grid = document.getElementById('unitGrid');
    grid.innerHTML = '';
    visibleCardCanvases.length = 0;
    const list = DATA.units.filter(matchesUnit);
    document.getElementById('unitShownCount').textContent = `显示 ${{list.length}} / ${{DATA.units.length}} 单位`;

    for (const u of list) {{
      const eff = getUnitEffective(u);
      const card = document.createElement('div');
      card.className = 'unit-card' + (isUnitModified(u) ? ' modified' : '');
      const wrap = document.createElement('div');
      wrap.className = 'card-canvas-wrap';
      const canvas = document.createElement('canvas');
      canvas.width = 216;
      canvas.height = 164;
      wrap.appendChild(canvas);

      const tools = document.createElement('div');
      tools.className = 'card-mini-tools';
      const boxBtn = document.createElement('button');
      const cardBoxOn = state.cardOverrides[u.id]?.collision ?? state.overlays.collision;
      boxBtn.className = 'mini-btn' + (cardBoxOn ? ' on' : '');
      boxBtn.textContent = 'BOX';
      boxBtn.title = '单卡开关碰撞箱';
      boxBtn.onclick = (ev) => {{
        ev.stopPropagation();
        const cur = state.cardOverrides[u.id]?.collision ?? state.overlays.collision;
        state.cardOverrides[u.id] = Object.assign({{}}, state.cardOverrides[u.id], {{ collision: !cur }});
        boxBtn.className = 'mini-btn' + (!cur ? ' on' : '');
        const ov = Object.assign({{}}, state.overlays, state.cardOverrides[u.id]);
        drawUnitCanvas(canvas, u, state.zoom, 0, ov);
      }};
      tools.appendChild(boxBtn);
      wrap.appendChild(tools);

      const body = document.createElement('div');
      body.className = 'card-body';
      const titleRow = document.createElement('div');
      titleRow.className = 'card-title';
      const titleStrong = document.createElement('strong');
      titleStrong.textContent = u.nameZh;
      const idSpan = document.createElement('span');
      idSpan.className = 'card-id';
      idSpan.textContent = u.id;
      titleRow.appendChild(titleStrong);
      titleRow.appendChild(idSpan);

      const specRow = document.createElement('div');
      specRow.className = 'card-spec';
      const shapeTag = document.createElement('span');
      shapeTag.className = eff.collisionShape === 'capsule' ? 'tag capsule' : 'tag';
      shapeTag.textContent = eff.collisionShape === 'capsule'
        ? `capsule ${{eff.collisionLength}}×${{eff.collisionWidth}}`
        : `circle r=${{eff.radius}}`;
      specRow.appendChild(shapeTag);
      if (u.buildingFootprint) {{
        const fpTag = document.createElement('span');
        fpTag.className = 'tag';
        fpTag.style.borderColor = '#34d399';
        fpTag.style.color = '#34d399';
        fpTag.textContent = `fp ${{u.buildingFootprint.cols}}×${{u.buildingFootprint.rows}}`;
        specRow.appendChild(fpTag);
      }}
      if (eff.imageOffsetY !== 0) {{
        const offTag = document.createElement('span');
        offTag.className = 'tag offset';
        offTag.textContent = `offY=${{eff.imageOffsetY}}`;
        specRow.appendChild(offTag);
      }}
      if (Math.abs(u.defaultHeight) > 0.1) {{
        const hTag = document.createElement('span');
        hTag.className = 'tag';
        hTag.textContent = `h=${{u.defaultHeight}}`;
        specRow.appendChild(hTag);
      }}
      body.appendChild(titleRow);
      body.appendChild(specRow);

      card.appendChild(wrap);
      card.appendChild(body);
      card.onclick = () => openInspector(u.id);
      grid.appendChild(card);

      visibleCardCanvases.push({{ canvas, unit: u }});
      const ov = Object.assign({{}}, state.overlays, state.cardOverrides[u.id] || {{}});
      drawUnitCanvas(canvas, u, state.zoom, 0, ov);
    }}
  }}

  function redrawAllVisibleCards() {{
    for (const item of visibleCardCanvases) {{
      const ov = Object.assign({{}}, state.overlays, state.cardOverrides[item.unit.id] || {{}});
      drawUnitCanvas(item.canvas, item.unit, state.zoom, 0, ov);
    }}
  }}

  // Inspector Modal
  function openInspector(unitId) {{
    state.inspectedId = unitId;
    state.inspHeading = 0;
    document.getElementById('inspHeading').value = '0';
    document.getElementById('inspHeadingVal').textContent = '0°';
    syncInspectorControls();
    document.getElementById('inspectorBackdrop').classList.add('open');
    drawInspector();
  }}
  function closeInspector() {{
    state.inspectedId = null;
    document.getElementById('inspectorBackdrop').classList.remove('open');
  }}
  function getInspectedUnit() {{
    return DATA.units.find(u => u.id === state.inspectedId) || null;
  }}
  function syncInspectorControls() {{
    const u = getInspectedUnit();
    if (!u) return;
    const eff = getUnitEffective(u);
    document.getElementById('inspName').textContent = `${{u.nameZh}} (${{u.nameEn}})`;
    document.getElementById('inspId').textContent = `${{u.id}} · ${{u.file}} · ${{u.movementType}} · canTurnInPlace=${{u.canTurnInPlace}} · arrow=${{eff.showHeadingArrow}}`;
    document.getElementById('editShape').value = eff.collisionShape;
    document.getElementById('editRadius').value = String(eff.radius);
    document.getElementById('editLen').value = String(eff.collisionLength);
    document.getElementById('editWid').value = String(eff.collisionWidth);
    document.getElementById('editOffY').value = String(eff.imageOffsetY);
    updateInspectorPreviewText();
  }}
  function updateInspectorPreviewText() {{
    const u = getInspectedUnit();
    if (!u) return;
    const eff = getUnitEffective(u);
    document.getElementById('inspId').textContent = `${{u.id}} · ${{u.file}} · ${{u.movementType}} · canTurnInPlace=${{u.canTurnInPlace}} · arrow=${{eff.showHeadingArrow}}`;
    document.getElementById('valShape').textContent = eff.collisionShape;
    document.getElementById('valRadius').textContent = String(eff.radius);
    document.getElementById('valLen').textContent = String(eff.collisionLength);
    document.getElementById('valWid').textContent = String(eff.collisionWidth);
    document.getElementById('valOffY').textContent = String(eff.imageOffsetY);
    document.getElementById('inspMetaText').textContent = `price=${{u.price}} · hp=${{u.maxHp}} · mass=${{u.mass}} · scale=${{u.imageScale}} · height=${{u.defaultHeight}}`;
    const patch = buildUnitPatchJson(u, eff);
    document.getElementById('inspJsonPreview').textContent = JSON.stringify(patch, null, 2);
  }}
  function buildUnitPatchJson(orig, eff) {{
    const out = {{ unitId: orig.id, file: orig.file }};
    out.core = {{ radius: eff.radius, displayRadius: eff.radius }};
    if (eff.imageOffsetY !== 0 || orig.imageOffsetY !== 0) {{
      out.graphics = {{ imageOffsetY: eff.imageOffsetY }};
    }}
    out.movement = {{ collisionShape: eff.collisionShape }};
    if (eff.collisionShape === 'capsule') {{
      out.movement.collisionLength = eff.collisionLength;
      out.movement.collisionWidth = eff.collisionWidth;
    }}
    return out;
  }}
  function drawInspector() {{
    const u = getInspectedUnit();
    if (!u) return;
    drawUnitCanvas(document.getElementById('inspectorCanvas'), u, state.inspZoom, state.inspHeading, state.overlays);
  }}
  function applyInspectorEdit() {{
    const u = getInspectedUnit();
    if (!u) return;
    state.edits[u.id] = {{
      collisionShape: document.getElementById('editShape').value,
      radius: parseFloat(document.getElementById('editRadius').value),
      collisionLength: parseFloat(document.getElementById('editLen').value),
      collisionWidth: parseFloat(document.getElementById('editWid').value),
      imageOffsetY: parseFloat(document.getElementById('editOffY').value)
    }};
    updateInspectorPreviewText();
    drawInspector();
    renderCategoryBar();
    renderUnitGrid();
  }}

  // Audio playback
  function playAudio(src, label) {{
    if (!src) {{ showToast('当前轨道缺少音频文件'); return; }}
    const player = document.getElementById('audioPlayer');
    player.pause();
    player.src = src;
    player.volume = state.soundVolume;
    player.currentTime = 0;
    player.play().then(() => showToast('正在播放: ' + label)).catch(err => showToast('播放受阻: ' + err.message));
  }}

  function renderSoundTables() {{
    const q = state.soundSearch.toLowerCase();
    const worldBody = document.getElementById('soundWorldBody');
    const uiBody = document.getElementById('soundUiBody');
    worldBody.innerHTML = '';
    uiBody.innerHTML = '';
    let shown = 0;
    for (const s of DATA.sounds) {{
      if (q && !s.eventId.toLowerCase().includes(q) && !s.titleZh.toLowerCase().includes(q) && !s.triggerZh.toLowerCase().includes(q)) {{
        continue;
      }}
      shown++;
      const tr = document.createElement('tr');
      const tdIdx = document.createElement('td');
      tdIdx.style.fontFamily = 'var(--mono)';
      tdIdx.style.color = 'var(--muted)';
      tdIdx.textContent = '#' + s.index;
      const tdId = document.createElement('td');
      tdId.style.fontFamily = 'var(--mono)';
      tdId.textContent = s.shortId;
      const tdTitle = document.createElement('td');
      const strongTitle = document.createElement('strong');
      strongTitle.textContent = s.titleZh;
      tdTitle.appendChild(strongTitle);
      const tdTrigger = document.createElement('td');
      tdTrigger.style.color = 'var(--muted)';
      tdTrigger.textContent = s.triggerZh;
      const actionTd = document.createElement('td');
      actionTd.style.display = 'flex';
      actionTd.style.gap = '6px';
      const origBtn = document.createElement('button');
      origBtn.className = 'play-btn orig';
      origBtn.textContent = s.index > 30 ? 'Reforge 扩展' : '▶ 原版音效';
      origBtn.disabled = !s.originalFile;
      origBtn.onclick = () => playAudio(s.originalFile, `#${{s.index}} ${{s.titleZh}} (原版)`);
      const builtBtn = document.createElement('button');
      builtBtn.className = 'play-btn';
      builtBtn.textContent = '▶ 自有 CC0';
      builtBtn.disabled = !s.builtinFile;
      builtBtn.onclick = () => playAudio(s.builtinFile, `#${{s.index}} ${{s.titleZh}} (自有 CC0)`);
      actionTd.appendChild(origBtn);
      actionTd.appendChild(builtBtn);
      tr.appendChild(tdIdx);
      tr.appendChild(tdId);
      tr.appendChild(tdTitle);
      tr.appendChild(tdTrigger);
      tr.appendChild(actionTd);
      (s.group === 'world' ? worldBody : uiBody).appendChild(tr);
    }}
    document.getElementById('soundStatusText').textContent = `显示 ${{shown}} / ${{DATA.sounds.length}} 项音效`;
  }}

  function renderMovementSlot(slotData) {{
    document.getElementById('mvTitle').textContent = slotData.title || '多向移动展示槽位';
    document.getElementById('mvDesc').textContent = slotData.description || '';
    const grid = document.getElementById('mvSlotGrid');
    grid.replaceChildren();
    const items = Array.isArray(slotData.items) ? slotData.items : [];
    if (items.length > 0) {{
      for (const it of items) {{
        const div = document.createElement('div');
        div.className = 'slot-card';
        const titleEl = document.createElement('strong');
        titleEl.textContent = String(it.title || it.id || '');
        div.appendChild(titleEl);
        const capEl = document.createElement('div');
        capEl.style.color = 'var(--muted)';
        capEl.style.fontSize = '12px';
        capEl.style.margin = '4px 0';
        capEl.textContent = String(it.caption || '');
        div.appendChild(capEl);
        const safeSrc = safeMediaSrc(it.media);
        if (safeSrc) {{
          const img = document.createElement('img');
          img.src = safeSrc;
          img.alt = String(it.title || it.id || '');
          img.style.maxWidth = '100%';
          img.style.border = '1px solid var(--border)';
          img.style.borderRadius = '4px';
          div.appendChild(img);
        }}
        grid.appendChild(div);
      }}
    }} else {{
      for (const p of (slotData.plannedSamples || [])) {{
        const div = document.createElement('div');
        div.className = 'slot-card';
        const head = document.createElement('div');
        head.style.display = 'flex';
        head.style.justifyContent = 'space-between';
        const titleEl = document.createElement('strong');
        titleEl.textContent = String(p.title || '');
        const tagEl = document.createElement('span');
        tagEl.className = 'tag';
        tagEl.textContent = '待填帧';
        head.appendChild(titleEl);
        head.appendChild(tagEl);
        const dirs = document.createElement('div');
        dirs.style.marginTop = '6px';
        dirs.style.fontFamily = 'var(--mono)';
        dirs.style.fontSize = '11px';
        dirs.style.color = 'var(--muted)';
        dirs.textContent = '预设方向: ' + (Array.isArray(p.directions) ? p.directions.join(' / ') : '');
        div.appendChild(head);
        div.appendChild(dirs);
        grid.appendChild(div);
      }}
    }}
  }}

  function renderUiSlot(slotData) {{
    document.getElementById('uiTitle').textContent = slotData.title || '界面 & 提示音效联动';
    document.getElementById('uiDesc').textContent = slotData.description || '';
    const screenGrid = document.getElementById('uiScreenGrid');
    screenGrid.replaceChildren();
    const linkedSounds = Array.isArray(slotData.linkedUiSounds) ? slotData.linkedUiSounds : [];
    const soundLookup = new Map();
    for (const s of DATA.sounds) {{
      soundLookup.set(s.eventId, s);
      soundLookup.set(s.shortId, s);
    }}
    for (const s of linkedSounds) {{
      if (s && s.eventId) soundLookup.set(s.eventId, s);
      if (s && s.shortId) soundLookup.set(s.shortId, s);
    }}
    const screens = Array.isArray(slotData.screens) ? slotData.screens : [];
    if (screens.length > 0) {{
      for (const sc of screens) {{
        const div = document.createElement('div');
        div.className = 'slot-card';
        const titleEl = document.createElement('strong');
        titleEl.textContent = String(sc.title || sc.id || '');
        div.appendChild(titleEl);
        const safeImg = safeMediaSrc(sc.image);
        if (safeImg) {{
          const img = document.createElement('img');
          img.src = safeImg;
          img.alt = String(sc.title || sc.id || '');
          img.style.maxWidth = '100%';
          img.style.marginTop = '6px';
          img.style.border = '1px solid var(--border)';
          img.style.borderRadius = '4px';
          div.appendChild(img);
        }}
        if (Array.isArray(sc.soundIds) && sc.soundIds.length > 0) {{
          const cueWrap = document.createElement('div');
          cueWrap.style.display = 'flex';
          cueWrap.style.flexWrap = 'wrap';
          cueWrap.style.gap = '6px';
          cueWrap.style.marginTop = '8px';
          for (const sid of sc.soundIds) {{
            const snd = soundLookup.get(String(sid));
            if (!snd) continue;
            const btn = document.createElement('button');
            btn.className = 'play-btn';
            btn.textContent = `▶ #${{snd.index}} ${{snd.titleZh}}`;
            const targetFile = (state.track === 'original' && snd.originalFile) ? snd.originalFile : (snd.builtinFile || snd.originalFile);
            btn.disabled = !targetFile;
            btn.onclick = () => {{
              const file = (state.track === 'original' && snd.originalFile) ? snd.originalFile : (snd.builtinFile || snd.originalFile);
              playAudio(file, `#${{snd.index}} ${{snd.titleZh}}`);
            }};
            cueWrap.appendChild(btn);
          }}
          if (cueWrap.childElementCount > 0) div.appendChild(cueWrap);
        }}
        screenGrid.appendChild(div);
      }}
    }} else {{
      const placeholders = ['主菜单与版本页', '遭遇战大厅与阵营配置', '设置面板（含空闲建造者徽标开关）', '局内 HUD（资金 +xx/s 与建造栏）'];
      for (const name of placeholders) {{
        const div = document.createElement('div');
        div.className = 'slot-card';
        const head = document.createElement('div');
        head.style.display = 'flex';
        head.style.justifyContent = 'space-between';
        const titleEl = document.createElement('strong');
        titleEl.textContent = name;
        const tagEl = document.createElement('span');
        tagEl.className = 'tag';
        tagEl.textContent = '待补图';
        head.appendChild(titleEl);
        head.appendChild(tagEl);
        const hint = document.createElement('div');
        hint.style.marginTop = '6px';
        hint.style.fontSize = '11px';
        hint.style.color = 'var(--muted)';
        hint.textContent = '放入 assets/ui/ 并写入 data/ui-showcase.json 即可联动展示';
        div.appendChild(head);
        div.appendChild(hint);
        screenGrid.appendChild(div);
      }}
    }}
    const quickGrid = document.getElementById('uiSoundQuickGrid');
    quickGrid.replaceChildren();
    for (const s of linkedSounds) {{
      const div = document.createElement('div');
      div.className = 'slot-card';
      const head = document.createElement('div');
      head.style.display = 'flex';
      head.style.justifyContent = 'space-between';
      const titleEl = document.createElement('strong');
      titleEl.textContent = `#${{s.index}} ${{s.titleZh}}`;
      const tagEl = document.createElement('span');
      tagEl.className = 'tag';
      tagEl.textContent = String(s.shortId || '');
      head.appendChild(titleEl);
      head.appendChild(tagEl);
      const trigEl = document.createElement('div');
      trigEl.style.color = 'var(--muted)';
      trigEl.style.fontSize = '11px';
      trigEl.style.margin = '4px 0 8px';
      trigEl.textContent = String(s.triggerZh || '');
      const row = document.createElement('div');
      row.style.display = 'flex';
      row.style.gap = '6px';
      const b1 = document.createElement('button');
      b1.className = 'play-btn orig';
      b1.textContent = s.index > 30 ? 'Reforge 扩展' : '▶ 原版';
      b1.disabled = !s.originalFile;
      b1.onclick = () => playAudio(s.originalFile, `#${{s.index}} ${{s.titleZh}} (原版)`);
      const b2 = document.createElement('button');
      b2.className = 'play-btn';
      b2.textContent = '▶ 自有 CC0';
      b2.disabled = !s.builtinFile;
      b2.onclick = () => playAudio(s.builtinFile, `#${{s.index}} ${{s.titleZh}} (自有 CC0)`);
      row.appendChild(b1); row.appendChild(b2);
      div.appendChild(head);
      div.appendChild(trigEl);
      div.appendChild(row);
      quickGrid.appendChild(div);
    }}
  }}

  // Wire header & controls
  document.getElementById('tabUnitCount').textContent = String(DATA.units.length);
  document.getElementById('tabSoundCount').textContent = String(DATA.sounds.length);
  document.getElementById('headerMeta').textContent = `${{DATA.meta.version}} · 模式: ${{DATA.meta.hasOriginalAssets ? '双轨 (原版 + 自有)' : '公开纯自有占位'}}`;

  const origTrackBtn = document.getElementById('trackOriginalBtn');
  const builtTrackBtn = document.getElementById('trackBuiltinBtn');
  origTrackBtn.disabled = !DATA.meta.hasOriginalAssets;
  function syncTrackButtons() {{
    origTrackBtn.classList.toggle('active', state.track === 'original');
    builtTrackBtn.classList.toggle('active', state.track === 'builtin');
  }}
  origTrackBtn.onclick = () => {{ if (!origTrackBtn.disabled) {{ state.track = 'original'; syncTrackButtons(); redrawAllVisibleCards(); if (state.inspectedId) drawInspector(); }} }};
  builtTrackBtn.onclick = () => {{ state.track = 'builtin'; syncTrackButtons(); redrawAllVisibleCards(); if (state.inspectedId) drawInspector(); }};
  syncTrackButtons();

  document.querySelectorAll('.tab-btn').forEach(btn => {{
    btn.onclick = () => {{
      state.tab = btn.dataset.tab;
      document.querySelectorAll('.tab-btn').forEach(b => b.classList.toggle('active', b === btn));
      document.querySelectorAll('.tab-pane').forEach(p => p.classList.toggle('active', p.id === 'pane-' + state.tab));
    }};
  }});

  document.getElementById('unitSearch').oninput = (e) => {{ state.search = e.target.value.trim(); renderUnitGrid(); }};
  document.getElementById('zoomSelect').onchange = (e) => {{ state.zoom = parseInt(e.target.value, 10); redrawAllVisibleCards(); }};
  for (const [id, key] of [['ovCollision','collision'],['ovBuffer','buffer'],['ovArrow','arrow'],['ovCrosshair','crosshair'],['ovGrid','grid'],['ovHeight','height']]) {{
    document.getElementById(id).onchange = (e) => {{
      state.overlays[key] = e.target.checked;
      if (key === 'collision') state.cardOverrides = {{}};
      renderUnitGrid();
      if (state.inspectedId) drawInspector();
    }};
  }}

  document.getElementById('inspCloseBtn').onclick = closeInspector;
  document.getElementById('inspectorBackdrop').onclick = (e) => {{ if (e.target.id === 'inspectorBackdrop') closeInspector(); }};
  document.addEventListener('keydown', (e) => {{ if (e.key === 'Escape' && state.inspectedId) closeInspector(); }});
  document.getElementById('inspZoom').onchange = (e) => {{ state.inspZoom = parseInt(e.target.value, 10); drawInspector(); }};
  document.getElementById('inspHeading').oninput = (e) => {{
    state.inspHeading = parseInt(e.target.value, 10);
    document.getElementById('inspHeadingVal').textContent = state.inspHeading + '°';
    drawInspector();
  }};
  for (const id of ['editShape','editRadius','editLen','editWid','editOffY']) {{
    document.getElementById(id).oninput = applyInspectorEdit;
    document.getElementById(id).onchange = applyInspectorEdit;
  }}
  document.getElementById('resetEditBtn').onclick = () => {{
    if (!state.inspectedId) return;
    delete state.edits[state.inspectedId];
    syncInspectorControls();
    drawInspector();
    renderCategoryBar();
    renderUnitGrid();
    showToast('已恢复默认碰撞参数');
  }};
  document.getElementById('copyJsonBtn').onclick = () => {{
    const u = getInspectedUnit();
    if (!u) return;
    copyText(JSON.stringify(buildUnitPatchJson(u, getUnitEffective(u)), null, 2), u.id + ' 修正 JSON');
  }};
  document.getElementById('copySummaryBtn').onclick = () => {{
    const u = getInspectedUnit();
    if (!u) return;
    const eff = getUnitEffective(u);
    const line = `[单位微调意见] ${{u.id}} (${{u.nameZh}}): shape=${{eff.collisionShape}}, radius=${{eff.radius}}, len=${{eff.collisionLength}}, wid=${{eff.collisionWidth}}, imageOffsetY=${{eff.imageOffsetY}}`;
    copyText(line, u.id + ' 意见摘要');
  }};

  document.getElementById('soundSearch').oninput = (e) => {{ state.soundSearch = e.target.value.trim(); renderSoundTables(); }};
  document.getElementById('soundVol').oninput = (e) => {{
    const v = parseInt(e.target.value, 10);
    state.soundVolume = v / 100;
    document.getElementById('soundVolLabel').textContent = v + '%';
  }};

  function hookJsonFileLoader(inputId, renderer) {{
    document.getElementById(inputId).onchange = (e) => {{
      const file = e.target.files && e.target.files[0];
      if (!file) return;
      const reader = new FileReader();
      reader.onload = () => {{
        try {{
          renderer(JSON.parse(String(reader.result)));
          showToast('已加载外部数据: ' + file.name);
        }} catch (err) {{
          showToast('JSON 解析失败: ' + err.message);
        }}
      }};
      reader.readAsText(file, 'utf-8');
    }};
  }}
  hookJsonFileLoader('mvFileInput', renderMovementSlot);
  hookJsonFileLoader('uiFileInput', renderUiSlot);

  renderCategoryBar();
  renderUnitGrid();
  renderSoundTables();
  renderMovementSlot(DATA.movementSlot);
  renderUiSlot(DATA.uiSlot);
}})();
</script>
</body>
</html>
"""


def _read_display_version(repo: Path) -> str:
    vf = repo / "Engine" / "client" / "src" / "main" / "kotlin" / "com" / "rustedwarfare" / "reforge" / "client" / "ReforgeVersion.kt"
    if vf.is_file():
        for line in vf.read_text(encoding="utf-8").splitlines():
            if "DISPLAY_VERSION" in line and '"' in line:
                return line.split('"')[1].strip()
    return "dev"


def generate_showcase(
    repo: Path,
    output_dir: Path,
    original_assets: Path | None = None,
    public_only: bool = False,
) -> dict[str, Any]:
    repo = repo.resolve()
    output_dir = output_dir.resolve()
    output_dir.mkdir(parents=True, exist_ok=True)
    if public_only:
        stale_orig = output_dir / "assets" / "original"
        if stale_orig.exists():
            shutil.rmtree(stale_orig)
    data_dir = output_dir / "data"
    data_dir.mkdir(parents=True, exist_ok=True)

    detected_orig = detect_original_assets_dir(original_assets, public_only=public_only)
    copied: set[str] = set()

    units = collect_units(repo, output_dir, detected_orig, copied)
    sounds = collect_sounds(repo, output_dir, detected_orig, copied)
    movement_slot = build_default_movement_slot()
    ui_slot = build_default_ui_slot(sounds)

    # Preserve existing custom Tab 3/4 slot JSONs if already populated by maintainer.
    mv_json_path = data_dir / "movement-showcase.json"
    if mv_json_path.is_file():
        try:
            existing_mv = json.loads(mv_json_path.read_text(encoding="utf-8"))
            if isinstance(existing_mv, dict) and existing_mv.get("items"):
                movement_slot = existing_mv
        except json.JSONDecodeError:
            pass
    ui_json_path = data_dir / "ui-showcase.json"
    if ui_json_path.is_file():
        try:
            existing_ui = json.loads(ui_json_path.read_text(encoding="utf-8"))
            if isinstance(existing_ui, dict) and existing_ui.get("screens"):
                existing_ui["linkedUiSounds"] = ui_slot["linkedUiSounds"]
                ui_slot = existing_ui
        except json.JSONDecodeError:
            pass

    payload = {
        "meta": {
            "version": _read_display_version(repo),
            "publicOnly": bool(public_only),
            "hasOriginalAssets": detected_orig is not None,
            "unitCount": len(units),
            "soundCount": len(sounds),
        },
        "units": units,
        "sounds": sounds,
        "movementSlot": movement_slot,
        "uiSlot": ui_slot,
    }

    (data_dir / "units.json").write_text(json.dumps(units, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (data_dir / "sounds.json").write_text(json.dumps(sounds, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    mv_json_path.write_text(json.dumps(movement_slot, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    ui_json_path.write_text(json.dumps(ui_slot, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    favicon_data_uri = load_inline_favicon_data_uri(repo)
    html = render_html(payload, favicon_data_uri=favicon_data_uri)
    index_path = output_dir / "index.html"
    index_path.write_text(html, encoding="utf-8")

    # Verify zero broken asset links inside generated showcase directory
    missing_assets: list[str] = []
    for u in units:
        for track in ("builtin", "original"):
            for slot in ("back", "body"):
                spec = u["layers"][track].get(slot)
                if spec and spec.get("src") and not (output_dir / spec["src"]).is_file():
                    missing_assets.append(spec["src"])
        for t in u["layers"]["turrets"]:
            for track in ("builtin", "original"):
                spec = t.get(track)
                if spec and spec.get("src") and not (output_dir / spec["src"]).is_file():
                    missing_assets.append(spec["src"])
    for s in sounds:
        for key in ("builtinFile", "originalFile"):
            rel = s.get(key)
            if rel and not (output_dir / rel).is_file():
                missing_assets.append(rel)
    for sc in ui_slot.get("screens", []):
        if isinstance(sc, dict):
            img_rel = sc.get("image")
            if img_rel and not (output_dir / img_rel).is_file():
                missing_assets.append(str(img_rel))

    return {
        "status": "ok" if not missing_assets else "missing-assets",
        "indexHtml": str(index_path),
        "outputDir": str(output_dir),
        "hasOriginalAssets": detected_orig is not None,
        "unitCount": len(units),
        "capsuleUnitCount": sum(1 for u in units if u["collisionShape"] == "capsule"),
        "soundCount": len(sounds),
        "copiedAssetCount": len(copied),
        "missingAssets": missing_assets,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate the 4-Tab local offline interactive showcase board (pure Python stdlib)."
    )
    parser.add_argument(
        "--repo",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="Repository root containing Engine/ (defaults to this script's repo root).",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="Target directory (defaults to <repo>/Engine/build/showcase, strictly gitignored).",
    )
    parser.add_argument(
        "--original-assets",
        type=Path,
        default=None,
        help="Optional local PC Rusted Warfare install directory containing game-lib.jar, assets/, res/.",
    )
    parser.add_argument(
        "--public",
        action="store_true",
        help="Export built-in placeholder assets only (never touch or reference local original assets).",
    )
    parser.add_argument("--print-original-dir", action="store_true",
                        help="Only print the first local packaging candidate containing game-lib.jar.")
    args = parser.parse_args(argv)
    if args.print_original_dir:
        if not args.public:
            for path in steam_candidates():
                if (path / "game-lib.jar").is_file():
                    sys.stdout.reconfigure(encoding="utf-8")
                    print(path.resolve())
                    break
        return 0
    repo = args.repo.resolve()
    out_dir = args.output.resolve() if args.output else (repo / "Engine" / "build" / "showcase")
    receipt = generate_showcase(
        repo=repo,
        output_dir=out_dir,
        original_assets=args.original_assets,
        public_only=args.public,
    )
    print(json.dumps(receipt, ensure_ascii=False, indent=2))
    return 0 if receipt["status"] == "ok" else 1


if __name__ == "__main__":
    raise SystemExit(main())
