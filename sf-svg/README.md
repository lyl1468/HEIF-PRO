# SF 符号官方矢量（源文件）

这里的 `.svg` 全部是 **SF Symbols.app 自带的命令行工具**导出的官方设计模板，不是手描、不是位图：

```bash
S="/Applications/SF Symbols.app/Contents/Executables/sfsymbols"
"$S" export folder photo.on.rectangle rectangle.stack document.on.trash \
             arrow.trianglehead.2.clockwise.rotate.90 slider.horizontal.3 \
             --output-dir sf-svg
```

模板是一张 3300×2200 的设计图：九种字重 × 三种尺寸排成网格，外面还压着基线/边距辅助线。
App 里真正用到的是 `Regular-S`（S 档 = 小尺寸，笔画更粗，缩到 24dp 才不虚）。

## 转成 Android 资源

```bash
python3 tools/sf_svg_to_vector.py sf-svg app/src/main/res/drawable
```

脚本只做三件事：取 `Regular-S` 那一格 → 丢掉辅助线和其它字重 → 把字形左下角平移到 (0,0)。
路径坐标和曲线一位不改，所以图形和系统里的 SF Symbols 完全一致。
`document.on.trash` 额外保留了层级（文件实、垃圾桶 72%），其余单件符号纯色平铺。
