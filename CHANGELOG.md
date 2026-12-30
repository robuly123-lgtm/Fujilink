# Changelog / 更新日志

## 1.5.1 — 2026-12-31

### 中文

- 去掉 AUTO 确认弹窗和额外勾选。接入后直接在连接页选择保存位置，默认开启校验后自动释放缓存。改动机身设置时会在连接按钮上方列出本次选择。请先试拍验卡，手机可能是唯一副本。
- 实时监看点「连续取景 · 允许清除本次临时预览」即可授权本次逐帧刷新。「只读取景」保留不清理小图的选择，部分相机可能只返回首帧。改进拍照时取景与原图的交接，遇到机身短暂忙会有限复查；无法确认安全时保留原图缓存。
- 传图或取景中断时，可查看标有「拍后预览」的本地照片；恢复后自动切回实时画面。连拍看图时，下一张解码完成后一起切换画面、文件名和拍摄参数。
- 手机 USB 预读扩大到 128 KiB，保留原图双端校验和同步读取选项。机身缓存容量不变，高速连拍仍可能暂时拍满。增加取景和停止释放的诊断记录。持续监看、写卡和实际速度仍需用实体 X-T5 确认。

### English

- Removed the AUTO prompt and checkbox. Choose the recording destination on the connection screen. Verified buffer release stays on by default. Review any requested camera changes before connecting. Check the SD card after a test shot: the phone may hold the only copy.
- Choose continuous live view to authorize temporary preview cleanup for this connection. Read-only live view can stall on the first frame. Fujilink now checks for a pending preview at shutter time and briefly rechecks the camera after a busy response. It retains the original in RAM if safe release cannot be confirmed.
- A labeled local photo can appear during transfer or a live-view interruption. The monitor switches back when a fresh frame arrives. During a burst, the image, filename and exposure details change together after decoding.
- Increased phone-side USB read-ahead to 128 KiB. Both reread checks and synchronous compatibility mode remain available. Camera capacity is unchanged and fast bursts can still fill the buffer. Diagnostics retain more context for live-view and release failures. Continuous live view, card recording and throughput still need testing on a physical X-T5.

## 1.5.0 — 2026-12-30

### 中文

- **默认自动释放 X-T5 联机缓存。** 即拍即传和实时监看直接点主连接按钮，无需另勾选。用机身快门拍照，手机优先收取本次新拍的全部支持格式。手机落盘、源复读、发布及复核通过后，逐个移出机身临时副本。SD 卡和连接前的照片不受清理影响。更多选项可停用本次释放。
- **自选机身是否保留新照片。** 默认沿用机身设置。选择「手机 + SD 卡」或「仅存手机」并确认后，应用请求相应记录方式并核对读回值。设置可能在断开后保留。请实际验卡；未写卡时手机可能是唯一副本。
- 缩短已确认联机内存中队首新照片的等待时间。相机短暂忙且复读尚未收到数据时会有限重试；暂停时刚存完的照片在恢复后重新核对两端再释放。原图队列处理完再恢复取景，清除临时预览仍需另行选择。高速连拍仍可能暂时拍满，实际 X-T5 表现待验证。

### English

- **Automatic X-T5 buffer release is now the default.** Use the main connection button in either tether mode. Fujilink prioritizes new originals in all supported formats and releases each temporary copy after saving, rereading both sides and checking the published file. SD card photos and captures already present at connection are excluded. More options lets you connect without release.
- **Choose whether the camera keeps new photos on the SD card.** Keep the current camera setting by default, or confirm phone plus SD card or phone only. Fujilink checks the reported setting. It may persist after disconnecting. Check the actual card; the phone may hold the only copy. New destination controls are in Chinese.
- Shortened the wait for the first eligible file in the RAM queue. A busy camera gets up to two retries before any reread data arrives. If a pause interrupts release, both copies are rechecked on resume. Originals take priority over live view. Preview cleanup still requires separate consent. Fast bursts can still fill the buffer temporarily. Real X-T5 verification is pending.

## 1.4.1 — 2026-12-30

### 中文

- 修正首张原图保存后就停止自动释放的问题。部分富士相机会给普通照片填写非零 `AssociationType`。新版按照片格式识别文件，单独检查保护状态，并在复读手机已发布原图时核对文件头。实际目录、SD 卡、受保护和未经完整校验的文件仍不处理。
- 即拍即传和实时监看按机身的 Still 列表顺序处理缓存。机身确认后再查目录，原对象消失或编号由另一文件接替才计数。屏幕分别显示已移出的文件数和机身报告的剩余空间。诊断区分列表异常、保护状态、文件变化和机身拒绝。
- 每次连接仍需勾选 **本次校验后自动释放联机缓存（X-T5）**。机身记录设置保持不变。**未写卡时手机可能是唯一副本。** 先试拍一张，等余量回升，再分批试拍。持续高速拍摄仍可能短时拍满；实际 X-T5 表现待验证。

### English

- Fixed a check that could stop auto-release after the first verified capture. Some Fujifilm cameras report a nonzero `AssociationType` on regular photos. Fujilink now checks the image format, protection status and the header of the published phone file. Folders, SD cards, protected files and unverified captures remain excluded.
- Both tether modes follow the camera’s Still list order. After an acknowledgement, a file counts as released only when it disappears or a different file takes its handle. The screen shows that count and the free slots reported by the camera. Diagnostics distinguish list errors, protection, changed files and camera refusals.
- Select **Auto-release verified captures this session (X-T5)** on each connection. Recording settings stay unchanged. **The phone may hold the only copy if the camera did not write to the card.** Test one shot and check that free slots return before shooting in small batches. Sustained bursts may still fill the buffer temporarily. Real X-T5 testing is pending.

## 1.4.0 — 2026-12-30

### 中文

- 新增 X-T5 **本次校验后自动释放联机缓存**，即拍即传和实时监看均可逐次勾选，默认关闭。启用后自动收取新拍的全部支持格式，强制复读相机原图，不改变原有写卡设置。
- 对本次新增的照片，手机完成同步落盘、双重复读、发布、入库并重新核对已发布文件后，复查机身存储区和对象，只请求删除匹配的内置 Still RAM 副本。保留 SD 卡、旧照片、未核验和身份不明的对象。**未写卡时手机可能是唯一副本。** 通信重开须重新授权。
- 每次释放后立即重查目录和可用缓存，处理 RAW + JPEG 编号复用。原图优先，拍后取景遇暂时拒绝时有限等待并尝试恢复。连续取景的小图清理仍需独立勾选。增加缓存状态和脱敏诊断。
- 改进 X-T5 拍后停止取景的处理。收到 `A002` 时复核取景对象和新照片，区分正常拍摄完成与设备重置。不能确认内存类型时仍接收新原图，保留机身副本并提示。
- 实机仍需验证。先用非重要照片试拍，核对手机与实卡原件、观察缓存是否回升。低缓存或异常时停拍，等校验完成，在应用内安全断开。确认机身退出联机再关机拔线。

### English

- **Auto-release verified captures** is an optional, per-connection X-T5 setting in both Shoot & transfer and Live monitor. It defaults to off. Enabling it transfers all supported new shots and requires a camera reread. It leaves the camera’s recording settings unchanged.
- After syncing, verifying both rereads, publishing, indexing and rechecking the phone file, Fujilink checks storage and object identity again. It requests deletion of only the matching new copy in internal Still RAM. It excludes SD cards, existing photos and unverified or ambiguous objects. **The phone may hold the only copy if the camera did not write to the card.** Reopening the connection revokes permission.
- Rescan the catalog and buffer after each release, including when RAW + JPEG files reuse a handle. Give originals priority and allow a bounded live-view restart after temporary refusals. Continuous preview cleanup needs separate permission. Added buffer status and redacted diagnostics.
- Check for a shutter interruption on X-T5 when stopping live view returns `A002`. Distinguish capture completion from a device reset. If RAM cannot be confirmed, still receive new originals and warn that the camera copies remain.
- Real-camera validation is pending. Test with disposable photos, check originals on both phone and SD card and watch for free slots to return. Stop on low space or errors, wait for verification and disconnect in the app. Confirm the camera has left tethered mode before power-off and unplugging.

## 1.3.0 — 2026-12-30

### 中文

- 打开应用先选 **即拍即传** 或 **实时监看**，也可独立读卡。已连接时返回应用不会切换模式；断开后点左上角可重选。两种联机方式都要逐次确认写卡风险。
- **即拍即传** 不请求取景或清理。等待目录扫描完成后用机身快门拍照，新拍的所有支持格式会自动传到手机。旧的手动导入、格式过滤和关闭预览设置不会阻止本次收图，其他模式保留原设置。暂停仍有效。
- 校验后最新照片直接铺满横屏，保留写卡、缓存和校验提示。点「显示完整」查看全部构图，双指缩放、拖动或双击到 100%。光圈、快门、ISO 和胶片模拟来自照片 EXIF 与富士 MakerNote，缺失显示 `—`。RAF 使用内嵌 JPEG 预览。显示裁切和缩放均不改动原图。
- 改善同一次连接中发现新照片后、入队前发生通信中断时的恢复。易失源复读遇到对象消失或暂时拒绝时，仅在首遍完整、落盘一致且无内容冲突时保留手机副本，并明确标注复读未完成。
- X-T5 实时取景仍可能被机身拒绝。联机可能不写卡，请先试拍验卡；停拍、等校验完成、在应用内安全断开，确认会话关闭再关机拔线。

### English

- Choose **Shoot & transfer** or **Live monitor** at launch. Card import remains separate. Returning to an active connection keeps its mode. Disconnect safely and tap the top-left mode to switch. Each tethered session requires confirmation of the card risk.
- **Shoot & transfer** sends no live-view or preview-cleanup requests. After the initial scan, use the camera shutter. All supported new originals transfer automatically. Manual import, format filters and disabled previews from other modes are temporarily overridden. Their settings and an explicit pause are preserved.
- Each verified photo fills the screen with card, buffer and verification status. Tap **Fit photo** for the entire frame, pinch, drag or double-tap for 100%. Aperture, shutter, ISO and film simulation come from EXIF and Fujifilm MakerNotes. Unavailable fields show `—`. RAF uses its embedded JPEG. Display cropping and zoom leave the original untouched.
- A transport retry can recover a newly detected volatile shot interrupted before queue insertion. If the volatile source disappears or temporarily refuses a second read, a complete first copy is kept only after matching disk verification and conflict checks. Incomplete source checks are labeled.
- The X-T5 may still refuse live view. Tethering may skip the SD card. Test the card, stop shooting, wait for verification and disconnect safely in the app before powering off and unplugging.

## 1.2.0 — 2026-12-29

### 中文

- 新增「软件设置 → 取景器 → 使用取景器（实时取景）」菜单开关，默认开启。断开连接后可切换；关闭后本次连接不发送任何取景开始、结束或临时预览清理请求，不依赖实时取景是否可用。
- 不用取景器仍使用 USB TETHER 自动传输：每张新拍的 JPEG/RAF 等原图继续按既有设置自动上传、核对长度/SHA-256、落盘与源文件复读。校验完成后，监看页直接显示最新原图、文件名及曝光三要素（快门、光圈、ISO）。
- 轻点监看页原图打开可缩放查看器，支持双指、双击到 100% 与平移，并在查看器显示同一组曝光参数。尚未收到新照片时显示等待机身快门提示。
- 关闭取景器时，联机确认框显示“仅收照片”，不显示取景临时预览清理选项；写卡风险和自动传输规则仍需确认。原图无损写入、双格式/双卡、持久队列、去重、安全断开和全部权限边界不变。无新增权限、网络、账号、Root 或固件/供电改动。

### English

- Added Settings → Viewfinder → Use viewfinder (live view), enabled by default. Change it while disconnected. When off, the connection sends no live-view start, stop or temporary preview cleanup requests and does not depend on live view being available.
- Photos-only operation still uses USB TETHER automatic transfer: each new JPEG/RAF original is uploaded with the existing automatic rules, length/SHA-256 checks, durable save and source reread. After verification, Monitor shows the latest original, its filename, and the exposure triangle (shutter, aperture, ISO).
- Tap the photo on Monitor to open the zoomable viewer. Pinch or double-tap to 100%, pan, and see the same exposure values in the viewer. Before a photo arrives, Monitor prompts you to use the camera shutter.
- With viewfinder off, the connection dialog says Photos only and omits preview-cleanup consent; card-write risk and automatic-transfer rules still apply. Lossless original saving, formats/dual cards, durable queue, deduplication, safe disconnect and all permission boundaries are unchanged. No new permissions, network, accounts, root or firmware/power changes.

## 1.1.10 — 2026-12-29

### 中文

- 新实机日志证明：1.1.9 持续用启动事务号发送 `1018` 重试，拍照后即使等待两分钟、反复手动重试也只返回 `A002/A001`，因此整次连接的取景永久锁死。
- 修正结束取景协议处理：分别尝试启动事务号和 `0` 两种参数（公开 X-T5 USB 实现存在两种记录）。两种参数都被暂时拒绝时，不再把旧取景当作永久占用，允许后续受控重试 `101C` 重新开启取景；同一调用中不会在停止尚未返回时并发启动。
- 只有收到成功 `101C` 后才恢复画面读取；如果相机仍在写卡、显示照片或回放而拒绝新启动，界面显示原因和「重试取景」，不会显示旧帧。`1018` 成功或最终被暂时拒绝后，关闭会话仍以 `CloseSession` 的确认为准。
- 保留 1.1.9 的物理重新接入重检、仅充电提示、`A001/A002/2019` 启动退避、逐次清理授权和无损原图双校验。没有新增权限或修改相机供电/固件。

### English

- The new X-T5 log showed that 1.1.9 kept retrying `1018` only with the start transaction: after a photo, even minutes later and after repeated manual retries, the camera returned only `A002/A001`, locking live view for the whole session.
- Fixed live-view stop handling to try both the start transaction and `0`, which appear in public X-T5 USB implementations. When both forms are temporarily refused, the app no longer treats the old capture as permanently owned and allows a later guarded `101C` start. No new start is sent concurrently before a stop request returns.
- Frames resume only after a successful `101C`. If the camera is still writing, displaying a photo or in playback and rejects the new start, the app reports the reason and offers Retry live view; stale frames stay hidden. After a successful stop or exhausted temporary stop refusals, session closure is reported from the confirmed `CloseSession`.
- Preserves 1.1.9 rediscovery on fresh USB attach, charging-only guidance, start backoff for `A001/A002/2019`, per-connection cleanup consent and lossless dual verification. No new permissions, camera power changes or firmware changes.

## 1.1.9 — 2026-12-29

### 中文

- USB 物理重新接入时始终重新检测并记录状态，不再沿用上次权限拒绝或错误后的忽略状态；从仅充电切回数据模式后，同一设备重新接入也能重新触发连接。
- 断线和“未检测到相机”提示、应用内连接指南直接写明 X-T5 设置路径：`网络/USB 设置 → USB 供电/设置 → 电源关/通信开`。这适用于手机只显示充电、反复掉线的情况，同时提醒不要选择禁止数据传输的「电源开/通信关」。
- 再次确认 Android 没有向第三方应用开放 USB 供电/数据角色切换或 OTG 开关；本版未修改相机固件、USB 供电参数或系统设置，只让应用在设备可用时可靠重连并给出正确操作。
- 保留 1.1.8 的拍照后 `A001/A002/2019` 停止确认、取景退避及全部安全与无损传输规则。

### English

- A fresh physical USB attach now always runs discovery and records its state instead of reusing a previous denial or error dismissal. The same device reattaching after switching from charging-only back to data mode can reconnect.
- Disconnect and “no camera detected” messages, plus the in-app guide, now name the X-T5 path: `Network/USB Setting → USB Power Supply/Comm Setting → POWER SUPPLY OFF/COMM ON`. This targets charging-only and repeated drop-offs, and warns against `POWER SUPPLY ON/COMM OFF`, which disables data.
- Android does not expose USB power/data role switching or the OTG switch to third-party apps. This release does not modify camera firmware, USB power settings or system settings; it makes reconnection reliable when the device is offered and gives the right manual steps.
- Preserves the 1.1.8 post-capture `A001/A002/2019` stop confirmation, live-view backoff and all safety/lossless transfer rules.

## 1.1.8 — 2026-12-29

### 中文

- 根据新的 X-T5 诊断，拍照后结束取景返回 `0xA001`（相机当前未就绪，可能正在显示照片或回放）。现在将 `A001` 与 `A002`、忙状态一起作有限重试确认，不再因一次暂时拒绝锁住整次连接。
- 若结束取景最终仍未确认，继续禁止开启新取景，但点「重试取景」会先确认旧取景已结束，确认成功后才重新启动。
- 重新开启取景遇到暂时未就绪或拒绝时，在约 2.5 秒窗口内间隔重试，减少拍照或图像回看结束后的误报。
- 手机未检测到相机时补充 OTG、USB 供电设置提示。应用无法改变 Android 或机身的 USB 供电/数据角色；若手机只显示充电，请检查机身 USB 供电设置、OTG 与线缆。
- 保留默认只读、逐次清理授权、无损双校验及拍照不中断原图传输。

### English

- A new X-T5 report showed `0xA001` while ending live view after a shot (camera not ready, possibly displaying a photo or playback). `A001` is now retried with the same bounded confirmation as `A002` and busy responses, instead of locking the session after one temporary refusal.
- If ending live view is still unconfirmed, starting a new preview remains blocked. Tapping Retry live view first confirms the previous stop and only starts again after confirmation succeeds.
- Temporary not-ready or refusal responses when starting live view are retried at intervals within the existing 2.5-second window, reducing false errors after a shot or image review.
- Added clearer OTG and camera USB power-setting guidance when no camera is detected. The app cannot change the USB power/data role of Android or the camera. If the phone only shows charging, check the camera USB power setting, OTG and cable.
- Preserves read-only defaults, per-connection cleanup consent, lossless dual verification and original transfers during photo capture.

## 1.1.7 — 2026-12-29

### 中文

- 修正刚开启取景或清理上一帧后，机身尚未生成预览对象时被过早判为“实时取景不可用”的问题。在原有约 2.5 秒窗口内等待并重查，有效新帧才会显示。
- 结束取景遇到相机暂时拒绝或忙时，按原启动事务号有限重试并等待确认；只有确认结束才允许下一次启动。若最终仍未确认，继续禁止继续取景并提示核对原图后安全重连。
- 默认仍只读取景。未授权或机身拒绝清理临时预览时，提示会明确说明“只返回首帧”和重新连接时单独勾选授权；诊断增加首帧字节数及本次清理是否获准。
- 保留原图直接写入、双校验、拍后小图不抢画面、联机默认监看、中英文界面与全部既有授权。无新增权限或网络功能。

### English

- Fixed live view being reported unavailable when the camera has not yet created the preview object after OpenCapture or cleanup. The app now waits and rechecks within the existing 2.5-second window and shows only a validated new frame.
- When ending live view is temporarily refused or busy, the app retries with the original start transaction and waits for confirmation. A new capture starts only after a confirmed stop. If confirmation still fails, live view stays disabled and the app asks you to check originals and reconnect safely.
- Read-only preview remains the default. If preview cleanup was not granted or is refused by the camera, the message explicitly explains the one-frame limit and how to grant cleanup on the next connection. Diagnostics now record the first frame size and whether cleanup was allowed.
- Preserves direct original transfer, dual verification, small post-capture thumbnails, monitoring on connection, bilingual UI and existing consent. No new permissions or network features.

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
