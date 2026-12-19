<p align="center">
  <img src="sources/assets/etv_banner_1280x720.png" alt="ETV Banner" width="720" />
</p>

<h1 align="center">ETV</h1>

<p align="center">
  轻量纯净的 Android TV / 触屏原生电视直播播放器 · 无内置升级弹窗 · 无外部数据上报
</p>

<p align="center">
  简体中文 | <a href="README.en.md">English</a> | <a href="HISTORY.md">更新日志</a>
</p>

---

## 功能特性

- **多协议高清播放与自动快切备用源**
  - 基于 Media3 ExoPlayer + FFmpeg 软解扩展，支持 HLS (M3U8) / DASH / RTSP / RTMP / HTTP Progressive，支持软硬解切换。
  - 单条失效线路快速重试（2 次）并自动切换当前频道备用线路；单条流连续缓冲卡顿满 8 秒自动切换下一条备用源，减少黑屏干等。
- **实测真直播 ≥ 1080p 国内高清默认列表**
  - 内置 6 大分组（`📺 央视频道`、`📡 卫视频道`、`🌏 港澳台`、`🏀 体育频道`、`🎬 影视剧场`、`🏙️ 地方频道`），央视频道置顶且 `CCTV4K` / `CCTV8K` 居首。
  - 默认收录经离线实测的 **213 台 / 570 条** 真滚动高清直播流：拒绝 VOD/`#EXT-X-ENDLIST` 假流、双采样实时滚动核验、URL 语义防错台，更高清频道与线路自动排在最前。
- **内置 175 张高清台标（本地秒开）**
  - 全部央视、卫视、港澳台、体育及主流影视/地方台台标均已裁边压缩为透明 WebP 打入 `assets/logos/`，0 外网依赖秒开；无现成台标的频道自动以频道简称徽章兜底，杜绝空白框。
- **右上角实时网络质量监控**
  - 常驻显示 **4 格彩色信号图标 + 播放器真实下载网速 + 当前时间**，直接基于 Media3 实际拉流字节与缓冲余量计算，零额外网络请求，卡顿时一眼分辨是“正在高速拉流”还是“已断流卡死”。
- **专为电视遥控器打磨的交互**
  - 点开 App 进入直播时自动弹出频道组选择菜单，无操作 10 秒自动隐藏。
  - 数字键快速跳台：结合总频道数智能判断，无后续歧义时 **0 秒秒跳**，否则仅等 **1.5 秒** 自动切台。
- **每日无感更新高清源 & 外部源管理**
  - 每 24 小时后台低并发从订阅源探测并补充实测 ≥ 1080p 真滚动国内流，独立连接池 + 原子写盘，不影响当前播放（可在「设置 → 每日更新高清源」开关）。
  - 支持通过「设置 → 节目源」或局域网 Web 配置页（端口 `34567`）管理在线订阅源、导入 M3U / TXT / JSON 文本或本地文件。
- **隐私纯净**
  - 已彻底移除应用内自动升级、崩溃日志上报及一切后台遥测请求。

---

## 遥控器快捷键

| 按键 | 功能说明 |
| :--- | :--- |
| `左键` | 直播全屏态呼出左侧频道组选择菜单（10 秒无操作自动隐藏） |
| `中间键 / 确认键` | 直播全屏态打开当前频道节目单；数字输入态立即跳台 |
| `右键` / `菜单键` | 直播全屏态打开设置面板；在频道列表内按右键可收藏/取消收藏 |
| `上 / 下键`、`CH+ / CH-` | 切换上一频道 / 下一频道 |
| `数字键 0–9` | 输入频道号快速选台 |
| `搜索键` | 打开频道名称/分组搜索 |
| `字幕 / 信息键` | 切换字幕开关与多字幕轨 |
| `返回键` | 关闭当前浮层；全屏播放时连按两次退出 |

> 触屏设备同时支持双击打开频道列表、左右滑动调节亮度与音量。

---

## 播放源与台标维护

原始源、备用源、测活探测脚本与内置台标抓取脚本均维护在 [`sources/`](sources/README.md) 目录（不会打入 APK）：

```bash
# 重新测活并筛选 >= 1080p 真滚动国内直播源，自动更新 res/raw/channels.txt 与 sources.txt
python sources/check_sources.py

# 重新抓取并压缩内置高清 WebP 台标至 app/src/main/assets/logos/（可选通过 HTTP_PROXY/HTTPS_PROXY 指定代理）
python sources/build_logos.py
```

---

## 构建方式

要求 JDK 17+ 与 Android SDK (Compile SDK 35)：

```bash
# 构建 Debug 包
./gradlew assembleDebug

# 构建 Release 包（如需正式签名，在项目根目录新建 keystore.properties 配置 storeFile/storePassword/keyAlias/keyPassword）
./gradlew assembleRelease
```

---

## 技术栈

- **语言与框架**：Kotlin + AndroidX + ViewBinding + Coroutines
- **播放器内核**：AndroidX Media3 ExoPlayer (HLS / DASH / RTSP / RTMP) + FFmpeg 软解扩展
- **网络与本地服务**：OkHttp + Gson + Glide + ZXing + NanoHTTPD（局域网 Web 配置端口 `34567`）
- **应用包名**：`com.etv.tv`
- **系统支持**：Android 5.0 (API 21) ～ Android 15 (API 35)

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。上游项目版权归属与第三方开源组件声明详见 [NOTICE](NOTICE)。
