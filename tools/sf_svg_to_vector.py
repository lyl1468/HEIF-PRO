#!/usr/bin/env python3
"""把 SF Symbols 官方 sfsymbols export 出的模板 SVG，转成 Android vector drawable。

为什么不是随手描：官方模板是一张 3300×2200 的设计图，里面九种字重×三种尺寸排成九宫格，
还叠着基线/边距的辅助线。真正要的只是其中一格（默认取 Regular-S，也就是"24dp 这种小尺寸"
那一档，笔画更粗，缩到 24dp 才不虚）。本脚本只取那一格，路径坐标一位不改，只做平移，
把字形左下角挪到 (0,0)，其余全部丢掉。

用法：
  python3 tools/sf_svg_to_vector.py <官方 svg 目录> <输出 res/drawable 目录> [权重-尺寸]
"""
import re
import sys
from pathlib import Path


NUM = r'-?\d+\.?\d*(?:e-?\d+)?'


def tokenize(d):
    return re.findall(r'[MmLlHhVvCcSsQqTtAaZz]|' + NUM, d)


def parse_path(d):
    """返回 [(cmd, [绝对坐标...]), ...]，只保留 M/L/C/Q/Z（SF 符号用不到弧）。"""
    toks = tokenize(d)
    out = []
    i = 0
    cmd = None
    cx = cy = 0.0
    sx = sy = 0.0
    while i < len(toks):
        t = toks[i]
        if re.match(r'[A-Za-z]', t):
            cmd = t
            i += 1
            if cmd in 'Zz':
                out.append(('Z', []))
                cx, cy = sx, sy
                continue
        if cmd is None:
            raise ValueError('path 不是以命令开头: ' + d[:40])

        def take(n):
            nonlocal i
            vals = [float(v) for v in toks[i:i + n]]
            i += n
            return vals

        rel = cmd.islower()
        c = cmd.upper()
        if c == 'M':
            x, y = take(2)
            if rel:
                x, y = cx + x, cy + y
            cx, cy = sx, sy = x, y
            out.append(('M', [x, y]))
            # 后续隐式 L
            cmd = 'l' if rel else 'L'
        elif c == 'L':
            x, y = take(2)
            if rel:
                x, y = cx + x, cy + y
            cx, cy = x, y
            out.append(('L', [x, y]))
        elif c == 'H':
            x = take(1)[0]
            if rel:
                x = cx + x
            cx = x
            out.append(('L', [cx, cy]))
        elif c == 'V':
            y = take(1)[0]
            if rel:
                y = cy + y
            cy = y
            out.append(('L', [cx, cy]))
        elif c == 'C':
            x1, y1, x2, y2, x, y = take(6)
            if rel:
                x1, y1, x2, y2, x, y = cx + x1, cy + y1, cx + x2, cy + y2, cx + x, cy + y
            out.append(('C', [x1, y1, x2, y2, x, y]))
            cx, cy = x, y
        elif c == 'Q':
            x1, y1, x, y = take(4)
            if rel:
                x1, y1, x, y = cx + x1, cy + y1, cx + x, cy + y
            out.append(('Q', [x1, y1, x, y]))
            cx, cy = x, y
        else:
            raise ValueError('暂不支持的路径命令 ' + cmd)
    return out


def apply(m, x, y):
    a, b, c, d, e, f = m
    return a * x + c * y + e, b * x + d * y + f


def mul(m1, m2):
    """m1·m2（先 m2 后 m1）"""
    a1, b1, c1, d1, e1, f1 = m1
    a2, b2, c2, d2, e2, f2 = m2
    return (a1 * a2 + c1 * b2, b1 * a2 + d1 * b2,
            a1 * c2 + c1 * d2, b1 * c2 + d1 * d2,
            a1 * e2 + c1 * f2 + e1, b1 * e2 + d1 * f2 + f1)


def parse_matrix(s):
    m = re.search(r'matrix\(\s*(' + NUM + r')\s+(' + NUM + r')\s+(' + NUM + r')\s+(' + NUM + r')\s+(' + NUM + r')\s+(' + NUM + r')\s*\)', s)
    if m:
        return tuple(float(v) for v in m.groups())
    t = re.search(r'translate\(\s*(' + NUM + r')\s*(?:,|\s)\s*(' + NUM + r')?\s*\)', s)
    if t:
        return (1, 0, 0, 1, float(t.group(1)), float(t.group(2) or 0))
    sc = re.search(r'scale\(\s*(' + NUM + r')\s*(?:,|\s)\s*(' + NUM + r')?\s*\)', s)
    if sc:
        s1 = float(sc.group(1)); s2 = float(sc.group(2) or s1)
        return (s1, 0, 0, s2, 0, 0)
    return None


def flatten(paths):
    """把曲线按 24 段折线近似，只为算真实外框；输出路径仍然保留曲线。"""
    pts = []
    cx = cy = 0.0
    for cmd, v in paths:
        if cmd == 'M':
            cx, cy = v; pts.append((cx, cy))
        elif cmd == 'L':
            cx, cy = v; pts.append((cx, cy))
        elif cmd == 'C':
            x1, y1, x2, y2, x, y = v
            for k in range(1, 25):
                t = k / 24
                u = 1 - t
                pts.append((u * u * u * cx + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t * t * t * x,
                            u * u * u * cy + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t * t * t * y))
            cx, cy = x, y
        elif cmd == 'Q':
            x1, y1, x, y = v
            for k in range(1, 25):
                t = k / 24
                u = 1 - t
                pts.append((u * u * cx + 2 * u * t * x1 + t * t * x,
                            u * u * cy + 2 * u * t * y1 + t * t * y))
            cx, cy = x, y
    return pts


def build(svg_text, variant):
    """取 <g id="variant"> 这一格里的所有 path，返回 (paths, bbox)。"""
    i = svg_text.index('<g id="%s"' % variant)
    depth = 0
    seg_start = i
    # 简单扫描配对 </g>
    pos = i
    while True:
        nxt_open = svg_text.find('<g ', pos + 1)
        nxt_close = svg_text.find('</g>', pos + 1)
        if nxt_open != -1 and (nxt_close == -1 or nxt_open < nxt_close):
            depth += 1
            pos = nxt_open
        else:
            if depth == 0:
                end = nxt_close
                break
            depth -= 1
            pos = nxt_close
    seg = svg_text[seg_start:end]

    base = parse_matrix(re.search(r'transform="([^"]*)"', seg).group(1)) if 'transform="' in seg else (1, 0, 0, 1, 0, 0)

    result = []
    classes = []
    even_odd = []
    # 逐个 <path .../>，把外层 transform 一路乘下来（模板里通常只有一格 matrix）
    for m in re.finditer(r'<path([^>]*)/>', seg):
        attrs = m.group(1)
        dm = re.search(r'd="([^"]+)"', attrs)
        if not dm:
            continue
        sub = parse_path(dm.group(1))
        cm = re.search(r'hierarchical-([0-9])', attrs)
        if sub:
            result.append([(cmd, list(vals)) for cmd, vals in sub])
            classes.append(cm.group(1) if cm else '0')
            even_odd.append('evenodd' in (re.search(r'fill-rule="([^"]*)"', attrs).group(1) if 'fill-rule="' in attrs else ''))

    # 全部点（含曲线控制点）先用 base 变换，再算外框
    allpts = []
    for sp in result:
        for cmd, v in sp:
            for k in range(0, len(v), 2):
                allpts.append(apply(base, v[k], v[k + 1]))
    xs = [p[0] for p in allpts]; ys = [p[1] for p in allpts]
    return result, base, (min(xs), min(ys), max(xs), max(ys)), classes, even_odd


# 层级渲染（SF 的 hierarchical）：同一枚符号里前排实、后排淡。
# 只有"两件东西叠在一起"的符号才需要（document.on.trash 就是文件压在垃圾桶上），
# 单件符号一律纯色平铺，不给自己找灰边。
HIERARCHY = ('document.on.trash',)
ALPHA = {'0': 0.72, '1': 1.0, '2': 0.55}  # 模板里 0 是垫底那件（垃圾桶），1 是压在上面那件（文件）


def to_vector(svg_text, variant, box_dp, name):
    paths, base, box, classes, even_odd = build(svg_text, variant)
    minx, miny, maxx, maxy = box
    # 精确外框（曲线细分）
    pts = []
    for sp in paths:
        tp = [(cmd, [apply(base, v[k], v[k + 1])[0] if k % 2 == 0 else apply(base, v[k - 1], v[k])[1]
                     for k in range(len(v))]) for cmd, v in sp]
        pts += flatten(tp)
    xs = [p[0] for p in pts]; ys = [p[1] for p in pts]
    minx, miny, maxx, maxy = min(xs), min(ys), max(xs), max(ys)
    w = maxx - minx; h = maxy - miny
    # 所有图标统一装进同一个方形"光学框"：宽的那个顶满宽，高那个顶满高，
    # 这样一排按钮里的图标看起来是同一个大小，而不是被各自的比例带偏。
    if w >= h:
        width_dp = box_dp
        height_dp = box_dp * h / w
    else:
        height_dp = box_dp
        width_dp = box_dp * w / h

    out = ['<?xml version="1.0" encoding="utf-8"?>',
           '<!-- %s：由 %s 的官方模板 SVG（%s 档）转换而来，路径坐标仅做平移 -->' % (name, name, variant),
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
           '    android:width="%.2fdp"' % width_dp,
           '    android:height="%.2fdp"' % height_dp,
           '    android:viewportWidth="%.4f"' % w,
           '    android:viewportHeight="%.4f">' % h]
    for idx, sp in enumerate(paths):
        alpha = ALPHA.get(classes[idx], 1.0) if name in HIERARCHY else 1.0
        d = []
        for cmd, v in sp:
            if cmd == 'Z':
                d.append('Z')
                continue
            coords = []
            for k in range(0, len(v), 2):
                x, y = apply(base, v[k], v[k + 1])
                coords.append('%.2f,%.2f' % (x - minx, y - miny))
            d.append(cmd + ' ' + ' '.join(coords))
        out.append('    <path')
        out.append('        android:fillColor="#FFFFFF"')
        if even_odd[idx]:
            out.append('        android:fillType="evenOdd"')
        if alpha < 1.0:
            out.append('        android:fillAlpha="%.2f"' % alpha)
        out.append('        android:pathData="%s" />' % ' '.join(d))
    out.append('</vector>')
    return '\n'.join(out) + '\n'


def main():
    src = Path(sys.argv[1]); dst = Path(sys.argv[2])
    variant = sys.argv[3] if len(sys.argv) > 3 else 'Regular-S'
    sizes = {'photo.on.rectangle': 24, 'rectangle.stack': 24, 'document.on.trash': 28,
             'folder': 24, 'arrow.trianglehead.2.clockwise.rotate.90': 24,
             'slider.horizontal.3': 24,
             # 图库右上角「设置」：苹果相册筛选图标 line.3.horizontal.decrease
             'line.3.horizontal.decrease': 24,
             # 查看器那三颗：同一个 26dp 光学框，一颗不多一颗不少
             'info.circle': 26, 'heart': 26, 'heart.fill': 26, 'trash': 26,
             # 回收站查看器里的「恢复」，和上面三颗同一档 26dp 光学框
             'arrow.uturn.backward': 26,
             # 影调页撤销/重做：两颗都是官方 SF Symbols 模板，同一档 26dp 光学框
             'arrow.uturn.forward': 26,
             # 底栏「影调」：半明半暗圆，表达明暗影调
             'circle.lefthalf.filled': 24,
             # 「添加到精选集」：查看器底栏 / 图库多选共用这一颗，同样 26dp 框
             'plus.circle': 26,
             # 查看器底栏那几颗的"细一档"版本（Ultralight 字重），只给底栏用
             'square.and.arrow.up': 24, 'photo.stack': 22,
             # 底栏 tab 的"面性"版本（参考 iOS 相册底栏：两张实心相片 / 实心堆叠框）
             'photo.fill.on.rectangle.fill': 24, 'rectangle.stack.fill': 24,
             # 裁剪子工具：拉直 / 垂直透视 / 水平透视
             'circle.and.line.horizontal.fill': 24, 'trapezoid.and.line.vertical.fill': 24, 'trapezoid.and.line.horizontal.fill': 24,
             # 裁剪页顶栏：逆时针旋转；比例面板纵/横方向图标
             'rotate.left': 24, 'rectangle.portrait.fill': 24, 'rectangle.fill': 24,
             'eye': 24, 'square.lefthalf.filled': 24,
             'checkmark.rectangle': 24, 'checkmark.rectangle.portrait': 24,
             # 影调微调：阴影/中间调/高光 + 亮度/饱和度/色相
             'circle.bottomhalf.filled': 24, 'circle.lefthalf.striped.horizontal': 24,
             'circle.tophalf.filled': 24, 'sun.max.fill': 22, 'drop.halffull': 22, 'paintpalette.fill': 22}
    names = {'photo.on.rectangle': 'ic_tab_gallery_sf', 'rectangle.stack': 'ic_tab_collection_sf',
             'document.on.trash': 'ic_document_trash', 'folder': 'ic_folder_sf',
             'arrow.trianglehead.2.clockwise.rotate.90': 'ic_reload_sf',
             'slider.horizontal.3': 'ic_slider_horizontal_3',
             'line.3.horizontal.decrease': 'ic_line_3_horizontal_decrease',
             'info.circle': 'ic_info_sf', 'heart': 'ic_heart_sf', 'heart.fill': 'ic_heart_fill_sf',
             'trash': 'ic_trash_sf',
             'arrow.uturn.backward': 'ic_restore_sf',
             'arrow.uturn.forward': 'ic_redo_sf',
             'circle.lefthalf.filled': 'ic_tone_half_sf',
             'plus.circle': 'ic_plus_circle_sf',
             'square.and.arrow.up': 'ic_share_sf', 'photo.stack': 'ic_photo_stack',
             'photo.fill.on.rectangle.fill': 'ic_tab_gallery_fill',
             'rectangle.stack.fill': 'ic_tab_collection_fill',
             'circle.and.line.horizontal.fill': 'ic_crop_straighten',
             'trapezoid.and.line.vertical.fill': 'ic_perspective_vertical',
             'trapezoid.and.line.horizontal.fill': 'ic_perspective_horizontal',
             'rotate.left': 'ic_rotate_left',
             'rectangle.portrait.fill': 'ic_orient_portrait_off',
             'rectangle.fill': 'ic_orient_landscape_off',
             'checkmark.rectangle': 'ic_orient_landscape_on',
             'checkmark.rectangle.portrait': 'ic_orient_portrait_on',
             'eye': 'ic_view_original',
             'square.lefthalf.filled': 'ic_view_original',
             'circle.bottomhalf.filled': 'ic_tone_shadow',
             'circle.lefthalf.striped.horizontal': 'ic_tone_mid',
             'circle.tophalf.filled': 'ic_tone_highlight',
             'sun.max.fill': 'ic_tone_brightness',
             'drop.halffull': 'ic_tone_saturation',
             'paintpalette.fill': 'ic_tone_hue'}
    for svg in sorted(src.glob('*.svg')):
        key = svg.stem
        if key not in names:
            continue
        xml = to_vector(svg.read_text(), variant, sizes[key], key)
        target = dst / (names[key] + '.xml')
        target.write_text(xml)
        print('写', target.name, len(xml), '字节')


if __name__ == '__main__':
    main()
