# HEIF Pro / SonyHeifViewer — 源码交付说明

当前版本：**1.5.47（versionCode 334）**，包名 `com.heifviewer`。
平台：Android 原生，**纯 Kotlin + 原生 Canvas 自绘，零第三方依赖**（不用 Compose、不用 Glide/Coil）。

## 一、产品定位

安卓端索尼/苹果/大疆相机照片查看器，体验对标 iOS 原生相册：

- 索尼 HIF：10bit HEIF，HLG（PQ/HLG 双支持），HDR/SDR 切换
- 苹果 HEIC + 实况照片（图片 + 内嵌 .mov，长按播放、有声）
- DJI Ultra HDR JPG（GContainer 增益图）、HDR JPG、普通 JPG
- MP4 视频播放
- 图库：多档位网格缩放、收藏、精选集/相簿、回收站、多选移动/复制/删除

## 二、构建

```bash
./gradlew --offline -q assembleDebug        # 产物 app/build/outputs/apk/debug/app-debug.apk
```

- JDK 21，compileSdk 37 / targetSdk 34 / minSdk 30
- 原生库是**预编译好的** `app/src/main/jniLibs/{arm64-v8a,x86_64}/libheifviewer.so`，不走 CMake/externalNativeBuild。
  **改 Kotlin 不需要 NDK；`app/src/main/cpp` 下的 heif_jni.cpp 缺少 ffmpeg 静态库，当前环境无法重编 native。**

## 三、图片解码链路（核心，改动前先读这三个文件）

三级流水，每级独立线程池，都是「最新优先」，旧的请求直接作废：

| 级 | 入口 | 尺寸策略 | 线程 |
|---|---|---|---|
| 预览 | `JpegImage.preview` / `HeifLoader.preview` | 长边 1400，几十 ms 先出首帧 | previewWorker（2 线程） |
| 底图 | `JpegImage.decode` / `HeifLoader.decode` | 长边 `fullMaxDim` = 适屏 × 1.5（夹到屏幕长边 2520） | worker（单线程） |
| 补丁 | `JpegImage.decodeRegion` / `HeifLoader.region` | BitmapRegionDecoder 只解视口块，缩到 1:1 | regionWorker（单线程） |

- 分流入口：`HeifLoader.decode` 先判 `JpegImage.isJpeg(uri)`，JPG 走 `JpegImage.*`，HEIF/HEIC 走 native。
- 补丁请求：`PhotoSurface.maybeRequestDetail`，条件 `kView = fitW*scale/imgW >= 0.36`，视野外留 300px 余量；
  `ViewerActivity.requestDetail` 用 `detailCap()` 夹补丁长边（屏长边 × 1.24，夹在 2176~3674）。
- 缩放上限：`PhotoSurface.maxScale` = `max(1:1, min(fillScale, 1:1×1.5))`，主体封顶 1:1，保证像素级细节。
- 缩小用面积平均（`JpegImage.resample`/`areaTaps`，理想低通），放大只在小数舍入时走双三次（`cubicTaps`）。

## 四、HDR 显示链路（不要随意改公式）

JPG HDR = SDR 底图 + 增益图（GContainer 尾部 JPEG）合成，不是解出来的：

1. 解底图（DJI 常见 Display P3）→ `toSrgb` 转 sRGB → 线性化（`1.0 = 203nit` SDR 白）
2. `JpegImage.composeCore` 按 Android 官方 Gainmap 公式合成：
   `L = mix(ln(min), ln(max), G^gamma)`，`D = (B + epsSdr)·e^(L·W) − epsHdr`
3. `W = headroomWeight(peak, full, minR)`：屏幕余量权重（本机 4.6× 余量、8× 满血图 → W≈0.73），**这是"不发灰、只让真高光亮"的关键**
4. 超 SDR 白的部分过 `ToneCurve`（PQ 域）滚降到屏幕峰值
5. 输出 `Bitmap.Config.RGBA_F16` + `ColorSpace.LINEAR_EXTENDED_SRGB`，窗口 `applyColorMode()` 切 `COLOR_MODE_HDR`
6. 增益图查表：**双线性取增益 + 小数线性插值 + 三角分布抖动**（抖动用于打散 8bit 台阶，别删）

HIF 走 `HeifNative.decodeToBitmapHdr`，同样输出 LINEAR_EXTENDED_SRGB F16、同一个 `hdrPeak`、同样的 PQ 滚降，所以两种格式亮度曲线一致。

注意两个已修过的坑：
- `Gainmap.getRatioMin/Max` 返回的是**线性倍数**，不是 log2，套 `2^x` 会整体过曝发灰。
- `composeCore` 参数别叫 `w`（会和内部 `val w = base.width` 遮蔽）。

## 五、显示与手势层

- `ui/viewer/ViewerActivity.kt`：查看器宿主，HDR 切换、补丁调度、切图、chrome 动画
- `ui/viewer/PhotoSurface.kt`：单张图的绘制/缩放/补丁叠合（`onDraw` ≈ 500-568，补丁全程双线性，仅 ±0.2% 真 1:1 时对齐整像素）
- `ui/viewer/PhotoDeck.kt` / `ViewerRoot.kt`：多页横向翻页、进出场转场
- `ui/GalleryGridView.kt`（2829 行）+ `ui/PinchZoom.kt`（463 行）：多档位网格与捏合
- `ui/GlassBar.kt` / `GlassShell.kt` / `Frost.kt` / `Press.kt`：毛玻璃、果冻按压（120 帧要求）
- 图标：必须用苹果官方 SF Symbols **原始 SVG**（`sf-svg/` 目录），禁止自绘或加粗

## 六、已知性能瓶颈（下一步候选）

`JpegImage.composeCore` 的 HDR 合成是**单线程大 for 循环**。1:1 补丁 ≈ 560 万像素，每像素要做「双线性取增益 + 小数插值 + 3 次亮度映射 + 抖动」，导致松手后补丁要等一下才清晰。
`resample`/`filter` 已按行分 4 线程，**合成这段还没并行化——并行化是当前最划算的优化**。

## 七、调试手段（真机）

```bash
# 打印当前视图状态（scale/patch/base/视口等）并 dump cache/v_patch.png、v_base.png
adb shell am broadcast -a com.heifviewer.DEBUG_VIEWER --ez dump true
adb logcat -s VDump
adb exec-out run-as com.heifviewer cat cache/v_patch.png > /tmp/patch.png
# 切 HDR / SDR
adb shell am broadcast -a com.heifviewer.DEBUG_VIEWER --ez hdr true
```

`CHANGELOG.md` 记录了每个版本的根因与修法，改代码前先看最新几条。
