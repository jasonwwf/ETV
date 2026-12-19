# ETV 播放源与台标维护目录

本目录用于维护 ETV 的原始播放源、备用源、测活筛选脚本、内置台标抓取脚本与品牌源文件，**不会被打包进 APK**。

## 目录结构

- `check_sources.py`：纯 Python 标准库编写的并发真直播测活、防错台与分辨率探测脚本（拒收 VOD/`#EXT-X-ENDLIST` 假流、双采样实时滚动校验，直接解析 HLS Master Playlist 及 MPEG-TS / FLV / MP4 中的 H.264 / H.265 SPS 帧头，无需安装 `ffprobe`）。
- `build_logos.py`：并发抓取、裁边并压缩内置频道台标为透明 WebP，输出至 `app/src/main/assets/logos/`（支持读取 `HTTP_PROXY` / `HTTPS_PROXY` 环境变量）。
- `assets/`：ETV 品牌原图素材（`etv_icon_1024.png`、`etv_banner_1280x720.png`）。
- `archive/`：原始本地源与历史脚本归档。
- `backup_domestic_other.m3u`：实测可用但分辨率低于 1080p 或未识别分辨率的国内备用频道。
- `backup_international.m3u`：国际频道归档（不纳入默认国内高清列表）。
- `report.json`：最近一次测活与筛选的统计报告。

## App 内实际打包的源文件

- `app/src/main/res/raw/channels.txt`：默认内置播放列表，分为 6 大组（央视频道置顶且 `CCTV4K` / `CCTV8K` 居首），仅保留实测真滚动且 **≥ 1080p** 的国内高清频道。
- `app/src/main/res/raw/sources.txt`：实测可用的外部在线订阅源 URL 清单，供用户在 App 内「设置 → 节目源」或局域网 Web 配置页中按需手动切换。
- `app/src/main/assets/logos/`：内置压缩透明 WebP 频道台标及 `index.txt` 索引。

## 如何重新测活与更新

在项目根目录运行：

```bash
python sources/check_sources.py
python sources/build_logos.py
```
