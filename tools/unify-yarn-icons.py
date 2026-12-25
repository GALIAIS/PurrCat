#!/usr/bin/env python3
"""PurrCat 线团猫主题单色 24x24 图标统一归一化与质检工具（零外部依赖，100% 保留手绘贝塞尔曲线）。

基于光学网格与安全边距规范，针对线团猫手绘墨线风定制：
  - 统一两档主线宽：标准轮廓 2.15 / 稀疏开放与方向符号 2.25；极少量次级细节（高光 1.85、通知终端符 1.95）；
  - 保留手绘 Q/C 曲线抖动与 round/round 圆头圆角笔触，绝不替换为外部几何图标；
  - 解析求导精确计算含 half-strokeWidth 的真实墨迹包围盒，确保全部落入安全画布 [1.75, 22.25]；
  - 光学居中至 (12.0, 12.0)（Play 三角保留 +0.55 右偏光学重心）；
  - 放大偏小的 Close（匹配 Add），收敛过粗/过重/偏心离群值。

用法：
  python3 tools/unify-yarn-icons.py          # 原地归一化并打印审计汇总
  python3 tools/unify-yarn-icons.py --check  # 仅校验，有违规则 exit 1
"""
from __future__ import annotations

import glob
import math
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DRAWABLE_DIR = os.path.join(ROOT, "app", "src", "main", "res", "drawable")

SAFE_MIN = 1.75
SAFE_MAX = 22.25
SAFE_SPAN = SAFE_MAX - SAFE_MIN  # 20.5

PRIMARY_SW = 2.15
SPARSE_SW = 2.25

SPARSE_ICONS = {
    "sol_yarn_ic_add.xml",
    "sol_yarn_ic_close.xml",
    "sol_yarn_ic_check.xml",
    "sol_yarn_ic_slash.xml",
    "sol_yarn_ic_arrow_back.xml",
    "sol_yarn_ic_arrow_forward.xml",
    "sol_yarn_ic_arrow_up.xml",
    "sol_yarn_ic_arrow_down.xml",
    "sol_yarn_ic_arrow_left.xml",
    "sol_yarn_ic_arrow_right.xml",
    "sol_yarn_ic_chevron_up.xml",
    "sol_yarn_ic_chevron_down.xml",
    "sol_yarn_ic_chevron_left.xml",
    "sol_yarn_ic_chevron_right.xml",
    "sol_yarn_sleep.xml",
}

# 手绘次级细节保留（索引 0 为主轮廓，1 为细节/眼睛/终端提示符）
SECONDARY_SW_OVERRIDES = {
    "sol_yarn_chat.xml": [PRIMARY_SW, SPARSE_SW],
    "sol_yarn_ic_search.xml": [PRIMARY_SW, 1.85],
    "sol_yarn_notif_runtime.xml": [PRIMARY_SW, 1.95],
}

# 光学重心微调偏移 (dx, dy)
OPTICAL_OFFSET = {
    "sol_yarn_ic_play.xml": (0.55, 0.0),
    "sol_yarn_ic_chevron_right.xml": (0.30, 0.0),
    "sol_yarn_ic_chevron_left.xml": (-0.30, 0.0),
}

# 显式光学放大目标（以无描边几何最长边计）
TARGET_MIN_SPAN = {
    "sol_yarn_ic_close.xml": 15.2,
}

# 排除彩色徽章、品牌插画与特殊表情微标
SKIP_FILES = {
    "sol_yarn_kitten.xml",
    "sol_yarn_launcher.xml",
    "sol_yarn_launcher_mono.xml",
    "sol_yarn_mark.xml",
    "sol_yarn_signature.xml",
    "sol_yarn_trail.xml",
    "sol_yarn_awake.xml",
    "sol_yarn_paw.xml",
}

CMD_RE = re.compile(r"[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")
ARITY = {
    "M": 2, "m": 2, "L": 2, "l": 2, "H": 1, "h": 1, "V": 1, "v": 1,
    "C": 6, "c": 6, "S": 4, "s": 4, "Q": 4, "q": 4, "T": 2, "t": 2,
    "A": 7, "a": 7, "Z": 0, "z": 0,
}


def fmt(v: float) -> str:
    if abs(v) < 1e-9:
        v = 0.0
    s = f"{v:.2f}".rstrip("0").rstrip(".")
    return "0" if s in ("", "-0") else s


def parse_tokens(d: str) -> list[tuple[str, list[float]]]:
    toks = CMD_RE.findall(d)
    out: list[tuple[str, list[float]]] = []
    i = 0
    cmd = ""
    while i < len(toks):
        t = toks[i]
        if t.isalpha():
            cmd = t
            i += 1
            if cmd in ("Z", "z"):
                out.append((cmd, []))
                continue
        n = ARITY[cmd]
        if n == 0:
            break
        nums = [float(toks[i + k]) for k in range(n)]
        i += n
        out.append((cmd, nums))
        if cmd == "M":
            cmd = "L"
        elif cmd == "m":
            cmd = "l"
    return out


def to_abs_cmds(d: str) -> list[tuple[str, list[float]]]:
    """转为绝对命令（保留 M/L/C/S/Q/T/A/Z 语义与手绘曲线控制点）。"""
    segs = parse_tokens(d)
    out: list[tuple[str, list[float]]] = []
    cx = cy = sx = sy = 0.0
    for cmd, nums in segs:
        if cmd == "M":
            cx, cy = nums[0], nums[1]
            sx, sy = cx, cy
            out.append(("M", [cx, cy]))
        elif cmd == "m":
            cx, cy = cx + nums[0], cy + nums[1]
            sx, sy = cx, cy
            out.append(("M", [cx, cy]))
        elif cmd == "L":
            cx, cy = nums[0], nums[1]
            out.append(("L", [cx, cy]))
        elif cmd == "l":
            cx, cy = cx + nums[0], cy + nums[1]
            out.append(("L", [cx, cy]))
        elif cmd == "H":
            cx = nums[0]
            out.append(("L", [cx, cy]))
        elif cmd == "h":
            cx += nums[0]
            out.append(("L", [cx, cy]))
        elif cmd == "V":
            cy = nums[0]
            out.append(("L", [cx, cy]))
        elif cmd == "v":
            cy += nums[0]
            out.append(("L", [cx, cy]))
        elif cmd == "C":
            cx, cy = nums[4], nums[5]
            out.append(("C", list(nums)))
        elif cmd == "c":
            abs_n = [cx + nums[0], cy + nums[1], cx + nums[2], cy + nums[3], cx + nums[4], cy + nums[5]]
            cx, cy = abs_n[4], abs_n[5]
            out.append(("C", abs_n))
        elif cmd == "S":
            cx, cy = nums[2], nums[3]
            out.append(("S", list(nums)))
        elif cmd == "s":
            abs_n = [cx + nums[0], cy + nums[1], cx + nums[2], cy + nums[3]]
            cx, cy = abs_n[2], abs_n[3]
            out.append(("S", abs_n))
        elif cmd == "Q":
            cx, cy = nums[2], nums[3]
            out.append(("Q", list(nums)))
        elif cmd == "q":
            abs_n = [cx + nums[0], cy + nums[1], cx + nums[2], cy + nums[3]]
            cx, cy = abs_n[2], abs_n[3]
            out.append(("Q", abs_n))
        elif cmd == "T":
            cx, cy = nums[0], nums[1]
            out.append(("T", [cx, cy]))
        elif cmd == "t":
            cx, cy = cx + nums[0], cy + nums[1]
            out.append(("T", [cx, cy]))
        elif cmd == "A":
            cx, cy = nums[5], nums[6]
            out.append(("A", list(nums)))
        elif cmd == "a":
            abs_n = [nums[0], nums[1], nums[2], nums[3], nums[4], cx + nums[5], cy + nums[6]]
            cx, cy = abs_n[5], abs_n[6]
            out.append(("A", abs_n))
        elif cmd in ("Z", "z"):
            cx, cy = sx, sy
            out.append(("Z", []))
    return out


def _quad_eval(p0: float, p1: float, p2: float, t: float) -> float:
    mt = 1.0 - t
    return mt * mt * p0 + 2 * mt * t * p1 + t * t * p2


def _cubic_eval(p0: float, p1: float, p2: float, p3: float, t: float) -> float:
    mt = 1.0 - t
    return mt**3 * p0 + 3 * mt**2 * t * p1 + 3 * mt * t**2 * p2 + t**3 * p3


def _cubic_extrema(p0: float, p1: float, p2: float, p3: float) -> list[float]:
    a = -p0 + 3 * p1 - 3 * p2 + p3
    b = 2 * (p0 - 2 * p1 + p2)
    c = p1 - p0
    if abs(a) < 1e-9:
        if abs(b) > 1e-9:
            t = -c / b
            return [t] if 0 < t < 1 else []
        return []
    disc = b * b - 4 * a * c
    if disc < 0:
        return []
    sq = math.sqrt(disc)
    return [t for t in ((-b - sq) / (2 * a), (-b + sq) / (2 * a)) if 0 < t < 1]


def _arc_points(x1: float, y1: float, rx: float, ry: float, phi_deg: float, fa: int, fs: int, x2: float, y2: float) -> list[tuple[float, float]]:
    if rx <= 1e-9 or ry <= 1e-9:
        return [(x2, y2)]
    rx, ry = abs(rx), abs(ry)
    phi = math.radians(phi_deg % 360.0)
    cos_p, sin_p = math.cos(phi), math.sin(phi)
    dx2, dy2 = (x1 - x2) / 2.0, (y1 - y2) / 2.0
    x1p = cos_p * dx2 + sin_p * dy2
    y1p = -sin_p * dx2 + cos_p * dy2
    lam = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
    if lam > 1.0:
        s = math.sqrt(lam)
        rx *= s
        ry *= s
    num = max(0.0, rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p)
    den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    coef = math.sqrt(num / den) if den > 1e-12 else 0.0
    if fa == fs:
        coef = -coef
    cxp = coef * (rx * y1p) / ry
    cyp = coef * -(ry * x1p) / rx
    cx = cos_p * cxp - sin_p * cyp + (x1 + x2) / 2.0
    cy = sin_p * cxp + cos_p * cyp + (y1 + y2) / 2.0

    def ang(ux: float, uy: float, vx: float, vy: float) -> float:
        dot = ux * vx + uy * vy
        mag = math.hypot(ux, uy) * math.hypot(vx, vy)
        a = math.acos(max(-1.0, min(1.0, dot / mag))) if mag > 1e-12 else 0.0
        return -a if ux * vy - uy * vx < 0 else a

    t1 = ang(1.0, 0.0, (x1p - cxp) / rx, (y1p - cyp) / ry)
    dt = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
    if fs == 0 and dt > 0:
        dt -= 2 * math.pi
    elif fs == 1 and dt < 0:
        dt += 2 * math.pi
    pts = []
    for k in range(1, 33):
        t = t1 + dt * (k / 32.0)
        xp, yp = rx * math.cos(t), ry * math.sin(t)
        pts.append((cos_p * xp - sin_p * yp + cx, sin_p * xp + cos_p * yp + cy))
    return pts


def bbox_of_abs(cmds: list[tuple[str, list[float]]]) -> tuple[float, float, float, float] | None:
    minx = miny = float("inf")
    maxx = maxy = float("-inf")
    cx = cy = 0.0
    prev_c = prev_q = None
    found = False

    def acc(x: float, y: float) -> None:
        nonlocal minx, miny, maxx, maxy, found
        found = True
        minx = min(minx, x)
        miny = min(miny, y)
        maxx = max(maxx, x)
        maxy = max(maxy, y)

    for cmd, n in cmds:
        if cmd == "M":
            cx, cy = n[0], n[1]
            acc(cx, cy)
            prev_c = prev_q = None
        elif cmd == "L":
            cx, cy = n[0], n[1]
            acc(cx, cy)
            prev_c = prev_q = None
        elif cmd == "C":
            x1, y1, x2, y2, x3, y3 = n
            acc(x3, y3)
            for t in _cubic_extrema(cx, x1, x2, x3) + _cubic_extrema(cy, y1, y2, y3):
                acc(_cubic_eval(cx, x1, x2, x3, t), _cubic_eval(cy, y1, y2, y3, t))
            prev_c = (x2, y2)
            prev_q = None
            cx, cy = x3, y3
        elif cmd == "S":
            x1, y1 = (2 * cx - prev_c[0], 2 * cy - prev_c[1]) if prev_c else (cx, cy)
            x2, y2, x3, y3 = n
            acc(x3, y3)
            for t in _cubic_extrema(cx, x1, x2, x3) + _cubic_extrema(cy, y1, y2, y3):
                acc(_cubic_eval(cx, x1, x2, x3, t), _cubic_eval(cy, y1, y2, y3, t))
            prev_c = (x2, y2)
            prev_q = None
            cx, cy = x3, y3
        elif cmd == "Q":
            x1, y1, x2, y2 = n
            acc(x2, y2)
            for den, p0, p1 in ((cx - 2 * x1 + x2, cx, x1), (cy - 2 * y1 + y2, cy, y1)):
                if abs(den) > 1e-9:
                    t = (p0 - p1) / den
                    if 0 < t < 1:
                        acc(_quad_eval(cx, x1, x2, t), _quad_eval(cy, y1, y2, t))
            prev_q = (x1, y1)
            prev_c = None
            cx, cy = x2, y2
        elif cmd == "T":
            x1, y1 = (2 * cx - prev_q[0], 2 * cy - prev_q[1]) if prev_q else (cx, cy)
            x2, y2 = n
            acc(x2, y2)
            for den, p0, p1 in ((cx - 2 * x1 + x2, cx, x1), (cy - 2 * y1 + y2, cy, y1)):
                if abs(den) > 1e-9:
                    t = (p0 - p1) / den
                    if 0 < t < 1:
                        acc(_quad_eval(cx, x1, x2, t), _quad_eval(cy, y1, y2, t))
            prev_q = (x1, y1)
            prev_c = None
            cx, cy = x2, y2
        elif cmd == "A":
            for px, py in _arc_points(cx, cy, n[0], n[1], n[2], int(n[3]), int(n[4]), n[5], n[6]):
                acc(px, py)
            cx, cy = n[5], n[6]
            prev_c = prev_q = None
        elif cmd == "Z":
            prev_c = prev_q = None
    return (minx, miny, maxx, maxy) if found else None


def transform_abs(cmds: list[tuple[str, list[float]]], cx0: float, cy0: float, scale: float, tx: float, ty: float) -> str:
    def pt(x: float, y: float) -> tuple[float, float]:
        return ((x - cx0) * scale + tx, (y - cy0) * scale + ty)

    parts = []
    for cmd, n in cmds:
        if cmd in ("M", "L", "T"):
            x, y = pt(n[0], n[1])
            parts.append(f"{cmd}{fmt(x)},{fmt(y)}")
        elif cmd == "C":
            x1, y1 = pt(n[0], n[1])
            x2, y2 = pt(n[2], n[3])
            x3, y3 = pt(n[4], n[5])
            parts.append(f"C{fmt(x1)},{fmt(y1)} {fmt(x2)},{fmt(y2)} {fmt(x3)},{fmt(y3)}")
        elif cmd in ("S", "Q"):
            x1, y1 = pt(n[0], n[1])
            x2, y2 = pt(n[2], n[3])
            parts.append(f"{cmd}{fmt(x1)},{fmt(y1)} {fmt(x2)},{fmt(y2)}")
        elif cmd == "A":
            rx, ry = n[0] * scale, n[1] * scale
            x2, y2 = pt(n[5], n[6])
            parts.append(f"A{fmt(rx)},{fmt(ry)} {fmt(n[2])} {int(n[3])},{int(n[4])} {fmt(x2)},{fmt(y2)}")
        elif cmd == "Z":
            parts.append("Z")
    return " ".join(parts)


PATH_TAG_RE = re.compile(r"<path\b[^>]*/>", re.S)
SW_ATTR_RE = re.compile(r'android:strokeWidth="([^"]+)"')
PD_ATTR_RE = re.compile(r'android:pathData="([^"]+)"')


def target_stroke_widths(fname: str, count: int) -> list[float]:
    if fname in SECONDARY_SW_OVERRIDES:
        ov = SECONDARY_SW_OVERRIDES[fname]
        return [ov[i] if i < len(ov) else PRIMARY_SW for i in range(count)]
    val = SPARSE_SW if fname in SPARSE_ICONS else PRIMARY_SW
    return [val] * count


def process_file(fp: str, check_only: bool) -> list[str]:
    fname = os.path.basename(fp)
    text = open(fp, encoding="utf-8").read()
    tags = list(PATH_TAG_RE.finditer(text))
    if not tags:
        return [f"{fname}: no <path> tags"]

    parsed_paths = []
    stroke_idx = 0
    for m in tags:
        tag = m.group(0)
        pd_m = PD_ATTR_RE.search(tag)
        if not pd_m:
            continue
        cmds = to_abs_cmds(pd_m.group(1))
        has_stroke = "android:strokeColor=" in tag
        sw_m = SW_ATTR_RE.search(tag)
        sw = float(sw_m.group(1)) if sw_m else 0.0
        parsed_paths.append((m.start(), m.end(), tag, cmds, has_stroke, sw, stroke_idx if has_stroke else -1))
        if has_stroke:
            stroke_idx += 1

    desired_sws = target_stroke_widths(fname, stroke_idx)

    # 计算联合精确包围盒
    minx = miny = float("inf")
    maxx = maxy = float("-inf")
    max_sw = 0.0
    for _, _, _, cmds, has_stroke, sw, s_idx in parsed_paths:
        bb = bbox_of_abs(cmds)
        if not bb:
            continue
        eff_sw = desired_sws[s_idx] if has_stroke else 0.0
        pad = eff_sw / 2.0
        max_sw = max(max_sw, eff_sw)
        minx = min(minx, bb[0] - pad)
        miny = min(miny, bb[1] - pad)
        maxx = max(maxx, bb[2] + pad)
        maxy = max(maxy, bb[3] + pad)

    ink_w = maxx - minx
    ink_h = maxy - miny
    cx0 = (minx + maxx) / 2.0
    cy0 = (miny + maxy) / 2.0

    # 无描边几何跨度（用于显式光学放大如 Close）
    g_minx = minx + max_sw / 2.0
    g_maxx = maxx - max_sw / 2.0
    g_miny = miny + max_sw / 2.0
    g_maxy = maxy - max_sw / 2.0
    geom_max = max(g_maxx - g_minx, g_maxy - g_miny)

    scale = 1.0
    if fname in TARGET_MIN_SPAN and geom_max > 0:
        scale = TARGET_MIN_SPAN[fname] / geom_max
    # 确保缩放后含 half-strokeWidth 严格落入 [SAFE_MIN, SAFE_MAX]
    if max(ink_w, ink_h) > 0:
        geom_w = max(0.01, ink_w - max_sw)
        geom_h = max(0.01, ink_h - max_sw)
        max_allowed = SAFE_SPAN - max_sw
        if max(geom_w * scale, geom_h * scale) > max_allowed:
            scale = min(scale, max_allowed / max(geom_w, geom_h))

    dx, dy = OPTICAL_OFFSET.get(fname, (0.0, 0.0))
    # 确保偏移不突破安全边界
    half_final_w = (max(0.0, ink_w - max_sw) * scale + max_sw) / 2.0
    half_final_h = (max(0.0, ink_h - max_sw) * scale + max_sw) / 2.0
    max_dx = max(0.0, (SAFE_SPAN / 2.0) - half_final_w)
    max_dy = max(0.0, (SAFE_SPAN / 2.0) - half_final_h)
    dx = max(-max_dx, min(max_dx, dx))
    dy = max(-max_dy, min(max_dy, dy))
    tx = 12.0 + dx
    ty = 12.0 + dy

    if check_only:
        issues = []
        for _, _, _, _, has_stroke, sw, s_idx in parsed_paths:
            if has_stroke and abs(sw - desired_sws[s_idx]) > 1e-6:
                issues.append(f"sw={sw}!=target({desired_sws[s_idx]})")
        if minx < SAFE_MIN - 0.12 or miny < SAFE_MIN - 0.12 or maxx > SAFE_MAX + 0.12 or maxy > SAFE_MAX + 0.12:
            issues.append(f"bounds=[{minx:.2f}..{maxx:.2f},{miny:.2f}..{maxy:.2f}]")
        if abs(cx0 - tx) > 0.45 or abs(cy0 - ty) > 0.45:
            issues.append(f"center=({cx0:.2f},{cy0:.2f})!=({tx:.2f},{ty:.2f})")
        return [f"{fname}: {', '.join(issues)}"] if issues else []

    # 仅在需要调整线宽、缩放、居中或修复越界时改写 XML
    out_of_bounds = minx < SAFE_MIN or miny < SAFE_MIN or maxx > SAFE_MAX or maxy > SAFE_MAX
    need_geom = out_of_bounds or abs(scale - 1.0) > 0.008 or abs(cx0 - tx) > 0.30 or abs(cy0 - ty) > 0.30
    need_sw = any(has_stroke and abs(sw - desired_sws[s_idx]) > 1e-6 for _, _, _, _, has_stroke, sw, s_idx in parsed_paths)
    if not need_geom and not need_sw:
        return []

    new_text = text
    for start, end, tag, cmds, has_stroke, sw, s_idx in reversed(parsed_paths):
        updated = tag
        if has_stroke and abs(sw - desired_sws[s_idx]) > 1e-6:
            updated = SW_ATTR_RE.sub(f'android:strokeWidth="{fmt(desired_sws[s_idx])}"', updated, count=1)
        if need_geom:
            new_pd = transform_abs(cmds, cx0, cy0, scale, tx, ty)
            updated = PD_ATTR_RE.sub(f'android:pathData="{new_pd}"', updated, count=1)
        new_text = new_text[:start] + updated + new_text[end:]

    open(fp, "w", encoding="utf-8").write(new_text)
    return [f"{fname}: scale={scale:.3f} shift=({tx-cx0:+.2f},{ty-cy0:+.2f}) sw={desired_sws}"]


def main() -> int:
    check_only = "--check" in sys.argv
    files = sorted(
        fp for fp in glob.glob(os.path.join(DRAWABLE_DIR, "sol_yarn_*.xml"))
        if not os.path.basename(fp).startswith("sol_yarn_agent_")
        and os.path.basename(fp) not in SKIP_FILES
    )
    events = []
    for fp in files:
        events.extend(process_file(fp, check_only))

    if check_only:
        print(f"CHECKED {len(files)} monochrome yarn drawables | violations={len(events)}")
        for e in events:
            print("  FAIL:", e)
        return 1 if events else 0

    print(f"NORMALIZED {len(events)} / {len(files)} monochrome yarn drawables:")
    for e in events:
        print(" ", e)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
