# Changelog / 更新日志

## 1.1.6 — 2026-12-29

### 中文

- 确认联机风险并成功建立会话后，默认自动进入监看。选择「仅收照片」或读卡导入时不启用取景；同一连接自动重试时不会打断正在查看的页面。
- 实时取景时，已校验的照片以可点开的小图显示，不再自动全屏覆盖取景。传下一张时隐藏上一张小图。
- 原图与复读优先使用 USB。恢复取景前检查是否还有新文件，减少双格式和连拍间的反复切换。机身短暂忙时限时重试启动取景。
- 保留逐次写卡风险确认。取景默认只读，清理临时预览仍需单独授权。取景帧不进入原图队列和相册。

### English

- After you confirm the tethering risks and the connection succeeds, Monitor opens by default. Photos-only and card reader modes keep live view off. Automatic retries respect the page you are using.
- Verified shots appear as tappable thumbnails during live view. They no longer replace the viewfinder, and the previous thumbnail clears when the next transfer starts.
- Original transfers and source verification take priority on the shared USB connection. Before resuming live view, the app checks for additional files from bursts or RAW+JPEG pairs. It retries live view briefly if the camera reports busy.
- Each connection still requires confirmation. Live view defaults to read-only; temporary preview cleanup requires separate permission. Preview frames stay out of the transfer queue and album.

## 1.1.5 — 2026-12-29

### 中文

- 新增简体中文与英文界面，跟随 Android 系统语言自动切换：简体中文和英文设备分别显示对应语言，其他语言回退到中文。
- 翻译覆盖监看、连接与传输、相机图库、传输任务、本地相册、软件设置、连接指南、USB 诊断、照片信息、通知与错误提示。
- 保留 1.1.4 的现有功能、界面布局、USB 授权与无损校验流程。不新增应用内语言开关、网络权限或其他功能。

### English

- Added Simplified Chinese and English interfaces that follow the Android system language: Simplified Chinese and English devices show their matching language, and other languages fall back to Chinese.
- Translations cover Monitor, Connection, Camera gallery, Transfer queue, Local album, Settings, the connection guide, USB diagnostics, photo information, notifications and error messages.
- Preserves the existing features, layout, USB permissions and lossless verification flow from 1.1.4. No in-app language switch, network permission or other features were added.

## 1.1.4 — 2026-12-29

### 中文

- 连拍或双格式的两个文件接连到达时，可重叠等待各自稳定，再逐个校验原图。
- X-T5 大原图的第二遍源复读在受支持的环境尝试提前排队 USB 请求；首遍和「兼容 PTP」路径仍使用同步读取，保留 SHA-256、同步写入及复读校验。
- 连续取景的临时预览清理改为每次连接单独授权、默认关闭；加强拒绝后降级、断开状态、失败任务处理和源复读冲突检查。

### English

- When two files arrive together in a burst or RAW+JPEG pair, their settling waits now overlap while each original is still verified separately.
- The second-pass source reread of large X-T5 originals can queue USB reads ahead on supported setups. The first pass and Compatible PTP path stay synchronous; SHA-256 checks, fsync and source reread verification remain intact.
- Clearing the temporary live-view preview now requires separate per-connection consent and is off by default. Added stricter read-only fallback, closing state, failed-task handling and source reread conflict checks.
