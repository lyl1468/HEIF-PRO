# 检查更新 / 发版说明

App 内设置菜单的「检查更新」读取 GitHub Releases 最新 release 里的 `update.json`，下载 APK 校验 SHA-256 后拉起系统安装器；GitHub 连不上时可点「百度网盘下载」走备用分享链接。

## 1. 打包时注入更新源

```bash
./gradlew assembleRelease
# 需要临时覆盖时再传参数：
# -PupdateManifestUrl=https://github.com/lyl1468/HEIF-PRO/releases/latest/download/update.json
# -PupdateFallbackUrl=https://pan.baidu.com/s/5sjZL9SMw8Drg3YNvYyuKSQ
```

- `updateManifestUrl` 默认指向 `https://github.com/lyl1468/HEIF-PRO/releases/latest/download/update.json`。
- `updateFallbackUrl` 默认指向当前百度网盘分享链接；也可以留空覆盖，此时界面不显示「百度网盘下载」按钮。
- 更新源必须 HTTPS；只有 `http://192.168.*` / `10.*` / `localhost` 这类局域网地址允许明文，仅用于真机联调。
- 版本号默认来自 `app/build.gradle.kts`，联调可用 `-PappVersionCode=590 -PappVersionName=1.5.303` 覆盖。

## 2. 发一个新版本

1. 提升 `app/build.gradle.kts` 的 `versionCode`（必须比线上大）和 `versionName`。
2. 打包 release APK，记下文件名和路径。
3. 生成 `update.json`（与 APK 一起传到同一个 GitHub Release）：

```bash
APK="HEIF PRO_x.y.z.apk"
SHA=$(shasum -a 256 "$APK" | awk '{print $1}')
SIZE=$(stat -f%z "$APK")
cat > update.json <<JSON
{
  "versionCode": 590,
  "versionName": "1.5.303",
  "notes": "• 第一条更新内容\n• 第二条更新内容",
  "apkUrl": "https://github.com/lyl1468/HEIF-PRO/releases/download/v1.5.302/HEIF-PRO-1.5.302.apk",
  "sha256": "$SHA",
  "size": $SIZE,
  "fallbackUrl": "https://pan.baidu.com/s/5sjZL9SMw8Drg3YNvYyuKSQ"
}
JSON
```

4. GitHub 网页新建 Release：Tag 用 `v1.5.303`，上传 APK 和 `update.json`，发布后 `releases/latest/download/update.json` 即生效。
5. APK 同时传一份到百度网盘，把分享链接填到 `update.json` 的 `fallbackUrl` 和打包参数 `updateFallbackUrl`（两处一致即可，清单里的优先）。