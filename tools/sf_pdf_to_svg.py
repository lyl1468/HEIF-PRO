#!/usr/bin/env python3
"""把 sfsymbols export 出的 PDF（任意字重）转成一个能被 sf_svg_to_vector.py 吃的 SVG。

为什么要绕这一道：官方模板 SVG 只有 Black / Regular / Ultralight 三档字重，
"细体（light）"这一档没有模板。但 `sfsymbols export --format pdf --weight light`
渲染出来的是真矢量（内容流里就是 m/l/c 路径指令，不是位图），所以从这里取轮廓，
路径坐标一位不改，只是把 PDF 的坐标系（y 向上）翻成 SVG 的（y 向下），
再包一个 <g id="Light-S"> 让下游脚本按同一套逻辑取。

用法：
  python3 tools/sf_pdf_to_svg.py <pdf 目录> <输出 svg 目录> [组名，默认 Light-S]
"""
import re
import sys
import zlib
from pathlib import Path

NUM = rb'-?\d*\.?\d+'


def streams(pdf):
    """逐段取出 FlateDecode 的内容流（这个 PDF 只有正文流是压缩的）。"""
    out = []
    for m in re.finditer(rb'<<(.*?)>>\s*stream\r?\n', pdf, re.S):
        hdr, start = m.group(1), m.end()
        lm = re.search(rb'/Length (\d+)', hdr)
        if not lm:
            continue
        raw = pdf[start:start + int(lm.group(1))]
        if b'FlateDecode' in hdr:
            try:
                out.append(zlib.decompress(raw))
            except zlib.error:
                pass
        else:
            out.append(raw)
    return out


def media_box(pdf):
    m = re.search(rb'/MediaBox\s*\[\s*(' + NUM + rb')\s+(' + NUM + rb')\s+(' + NUM + rb')\s+(' + NUM + rb')\s*\]', pdf)
    if not m:
        raise SystemExit('找不到 /MediaBox')
    return tuple(float(v) for v in m.groups())


def path_from_stream(content, height):
    """把 PDF 内容流读成若干条 SVG 路径（y 轴就地翻转）。

    这套 PDF 的画法是「画形状 → W n 设成裁剪区 → 用矩形把它填满」，一组一组来：
    一枚符号有几件东西（i 的圆环、i 的竖笔、点）就有几组。所以规则是——
    W 之前那条路径才是字形，W 之后那个填充矩形丢掉；没有 W 的流则原样取。
    """
    toks = re.findall(NUM + rb'|[A-Za-z\'"*]+', content)
    nums = []
    cur = []
    shapes = []
    has_clip = False
    clipping = False
    cx = cy = 0.0
    start = (0.0, 0.0)
    for t in toks:
        try:
            nums.append(float(t))
            continue
        except ValueError:
            pass
        op = t.decode('latin-1')
        if op == 'W':
            has_clip = True
            if cur:
                shapes.append(' '.join(cur))
            cur = []
            clipping = True
        elif op in ('n', 'f', 'F', 'f*', 'S', 's'):
            cur = []
            clipping = False
        elif op == 'm' and len(nums) >= 2 and not clipping:
            x, y = nums[-2], nums[-1]
            cur.append('M %.3f %.3f' % (x, height - y))
            start = (x, y)
            cx, cy = x, y
        elif op == 'l' and len(nums) >= 2 and not clipping:
            x, y = nums[-2], nums[-1]
            cur.append('L %.3f %.3f' % (x, height - y))
            cx, cy = x, y
        elif op == 'c' and len(nums) >= 6 and not clipping:
            x1, y1, x2, y2, x, y = nums[-6:]
            cur.append('C %.3f %.3f %.3f %.3f %.3f %.3f' % (
                x1, height - y1, x2, height - y2, x, height - y))
            cx, cy = x, y
        elif op == 'v' and len(nums) >= 4 and not clipping:  # 首控制点 = 当前点
            x2, y2, x, y = nums[-4:]
            cur.append('C %.3f %.3f %.3f %.3f %.3f %.3f' % (
                cx, height - cy, x2, height - y2, x, height - y))
            cx, cy = x, y
        elif op == 'y' and len(nums) >= 4 and not clipping:  # 末控制点 = 终点
            x1, y1, x, y = nums[-4:]
            cur.append('C %.3f %.3f %.3f %.3f %.3f %.3f' % (
                x1, height - y1, x, height - y, x, height - y))
            cx, cy = x, y
        elif op == 'h' and not clipping:
            cur.append('Z')
            cx, cy = start
        if op not in ('m', 'l', 'c', 'v', 'y'):
            nums = []
    if not has_clip and cur:
        shapes.append(' '.join(cur))
    return shapes


def main():
    src = Path(sys.argv[1])
    dst = Path(sys.argv[2])
    group = sys.argv[3] if len(sys.argv) > 3 else 'Light-S'
    dst.mkdir(parents=True, exist_ok=True)
    for pdf_path in sorted(src.glob('*.pdf')):
        pdf = pdf_path.read_bytes()
        x0, y0, x1, y1 = media_box(pdf)
        w, h = x1 - x0, y1 - y0
        body = []
        for stream in streams(pdf):
            if b'm' not in stream and b'c' not in stream:
                continue
            body += path_from_stream(stream, h)
        if not body:
            print('跳过（没有路径）', pdf_path.name)
            continue
        # 每件东西（圆环 / 竖笔 / 点）各自一条 <path>，环用 even-odd 出孔
        svg = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %.4f %.4f">' % (w, h),
               '<g id="%s">' % group]
        for d in body:
            svg.append('<path fill-rule="evenodd" d="%s"/>' % d)
        svg.append('</g></svg>')
        out = dst / (pdf_path.stem + '.svg')
        out.write_text('\n'.join(svg))
        print('写', out.name, len(body), '条子路径')


if __name__ == '__main__':
    main()