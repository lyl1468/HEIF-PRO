# HEIF PRO

> 安卓上最好的 HEIF 查看器：还原 10-bit HDR 原片细节，像 iOS 相册一样顺滑。

[官网](https://4mpy5gw4tkg8s.doubao.link/app/app_17mnvqurfms) · [Releases](https://github.com/lyl1468/HEIF-PRO/releases) · [License: MIT](LICENSE)

一个面向 Android 的原生相册与照片查看器，专注把专业相机、苹果、大疆等设备拍下的 HEIF / HEIC / HDR 照片在手机上原样还原，同时提供胶片滤镜、三路影调调节与 HDR 原片导出。

## 截图

<table>
  <tr>
    <td><img src="docs/screenshots/gallery.jpg" width="230" alt="图库网格"></td>
    <td><img src="docs/screenshots/filter.jpg" width="230" alt="富士胶片滤镜"></td>
    <td><img src="docs/screenshots/tone.jpg" width="230" alt="三路影调调节"></td>
  </tr>
</table>

## 功能特性

- **HEIF 10-bit HDR 原样还原** —— 专业相机 HIF 4:2:2 HLG、苹果 HEIC、大疆 Ultra HDR、实况照片，细节都呈现。
- **一键导出 JPG HDR** —— 批量导出，原图细节还原，画质最优。
- **富士胶片直出** —— 一键胶片味，就是文艺感。
- **阴影 / 中间调 / 高光，三路分开调** —— 各调各的，影调细节更好掌握。
- **像 iOS 相册一样顺** —— 极致性能、优雅交互、丝般顺滑。

## 支持的格式

| 来源 | 格式 |
| --- | --- |
| 专业相机 | HIF / HEIF（10-bit、4:2:2、HLG / PQ HDR） |
| 苹果 | HEIC、实况照片 Live Photo（图片 + 内嵌 MOV，长按播放） |
| 大疆 | Ultra HDR JPG（Gainmap 增益图合成）、HDR JPG |
| 通用 | JPG / JPEG、MP4 HDR 视频 |

## 下载

- **GitHub Releases**：[下载最新 APK](https://github.com/lyl1468/HEIF-PRO/releases/latest)
- **百度网盘（国内备用）**：https://pan.baidu.com/s/5sjZL9SMw8Drg3YNvYyuKSQ
- **官网**：https://4mpy5gw4tkg8s.doubao.link/app/app_17mnvqurfms
- 支持 Android 9 及以上

## 技术栈

- Kotlin + 原生 Canvas 自绘，零 Compose、零第三方图片库（无 Glide / Coil）。
- 三级流水解码：预览首帧 → 底图 → 视口区域补丁，最新优先、旧请求即时作废。
- 原生 HEIF 解码库；输出 `RGBA_F16` + `LINEAR_EXTENDED_SRGB`，按 Android Gainmap 官方公式合成 HDR。
- 毛玻璃、果冻按压、多档位网格缩放等交互均为原生实现。

## 构建

```bash
./gradlew assembleDebug
```

构建环境、解码链路与 HDR 显示细节见 [README-AI.md](README-AI.md)。

## License

[MIT](LICENSE) © 2026 HEIF PRO contributors
