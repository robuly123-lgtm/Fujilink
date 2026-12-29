# X-T5 通信依据与安全边界

范围：USB Host、PTP/MTP 文件接收、X-T5 的实体快门和 USB 取景。下方区分厂商说明、公开实现、历史实机记录和本版软件测试。硬件行为请按[实机验收清单](TESTING.md)逐项验证。本文链接仅作协议资料参考；项目独立实现、上游署名与许可证状态见 [CREDITS.md](../CREDITS.md)。

## 连接模式

* 富士 [连接智能手机（USB）](https://fujifilm-dsc.com/zhs/manual/x-t5/connections/usage_usb/index.html) 明确写到 Android、OTG、USB 读卡器、USB PTP 和 MTP 导入。该模式适合读取卡内已有文件。若某设备仅枚举为 USB Mass Storage（类 08）且不提供 PTP/MTP，本版本不会自行挂载磁盘、解析文件系统或尝试写盘。
* [网络/USB 设定菜单](https://fujifilm-dsc.com/zhs/manual/x-t5/connections/network_usb_menu/index.html) 及 [连线拍摄](https://fujifilm-dsc.com/zhs/manual/x-t5/connections/tethere/index.html) 说明，AUTO 在主机关机或未连接时恢复机内记录。**这一说明不能推导出在线时一定写卡**。FIXED 断线后仍可保持联机，可能完全不记录。Fujilink 要求选择 AUTO，并在每次联机确认风险后才开启联机工作流。USB 物理接入本身可能先于 Android 回调改变机身工作状态；应用无法拦截这个变化。
* 公开 [X-T5 #899](https://github.com/gphoto/libgphoto2/issues/899) 的 AUTO 和 [#1347](https://github.com/gphoto/libgphoto2/issues/1347) 的 FIXED 均报告 `04CB:02FC`。此 ID 无法区分 AUTO 与 FIXED，因此即使应用上次选择读卡，也在授权后直接要求联机确认。其他富士设备在读卡路径先无会话读取 GetDeviceInfo；若发现富士联机属性、捕获能力，也要求用户确认。实际会话再核对存储区和可读的模式属性。读卡路径从不启动联机监听或改变机身参数。连线模式必须由用户在机身选择。

## 实机联调记录（2026-12-27，FUJIFILM X-T5 经 USB 直连 Android API 37 手机，未记录机身固件）

- **连接**：USB ID `04CB:02FC`，Bulk OUT/IN 512 B、Interrupt IN 24 B，已授权。`OpenSession`、`GetDeviceInfo`（23 项操作、0 类事件声明）、`D212` 属性可用，`GetObjectHandles` 与中断事件 `0x4002` 均实际收到。机身默认 `D16E=5`、`D20C=4`、`D207=1`、`D20E=12`，存储区 `10000001`（Still）与 `10000002`（Live）。用户经确认框请求 `D20C=1` 后读回 1。
- **原图传输**：1.1.1 将同步 Bulk IN 单次请求减至 16 KiB 后，JPEG 原图可以传输。两轮共 15 次「传输与落盘一致 · 源文件复读一致」。旧日志只有秒级时间，且合并连续重复消息，不能据此计算准确速度。传输中直接拔线造成一次中断（`已收 4538880 / 19095993 字节`），该临时对象重连后已不可用。
- **取景**：退出相机菜单后 `InitiateOpenCapture 0x101C(0,0)` 被接受，从 `0x80000001` 读到首帧 JPEG；随后读取仍是同一帧。2.5 秒无新帧后应用清屏并发送 `TerminateOpenCapture 0x1018`，机身已确认。连续取景的授权路径和实际帧率尚待实机复测。
- **缓存**：未删除任何机身对象，`D20E` 随拍摄从 12 递减；重连后机身重新报 12。缓存 ≤ 2 时应用警告，0 时提示停止拍摄。
- **异常**：直接拔线（传输中途与空闲时各一次）后机身一度无法关机。1.1.4 增加断开中的独立状态，未收到关闭确认时提示检查机身。读写期间禁止拔线、断电、取电池。
- **读卡模式**：本轮未测试。`GetPartialObject 0x101B` 未被 X-T5 4.32 公开记录声明，实际联机也未声明；读卡路径仍需在真实机身验证。
- 以上为一次人工测试的观察，未经过完整回归；`docs/TESTING.md` 注明尚待验证项目。

## Android 端传输

1. `UsbManager` 枚举，检查 Still Image 或 MTP 接口，系统授权通过后启动 `connectedDevice` 类型前台服务。只允许单个 USB 会话。接入新的 USB 设备不会继承上次的联机确认。
2. 读卡优先 [Android MtpDevice](https://developer.android.com/reference/android/mtp/MtpDevice)。设备报告 `GetPartialObject 0x101B` 时按 1 MiB 分段；不支持、拒绝或分段中断时走 `importFile(handle, ParcelFileDescriptor)` 的有界系统管道。管道的生产者独占 USB，消费者逐块计量、算摘要和写入。使用 [AOSP MtpDevice.cpp](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/mtp/MtpDevice.cpp) 的公开顺序 FD 写入行为。原生 `readEvent` 等待与 Bulk 下载错开，避免两个请求竞争同一原生完成队列。不同手机的系统实现需要实测。
3. Android 的 `MtpDeviceInfo` 不公开厂商属性列表和 GetDevicePropValue，原生打开会主动读属性描述。富士联机、手动启用兼容 PTP、部分原生打开失败场景下，使用 Kotlin USB Bulk 实现。小端容器长、类型、操作、事务号均检查，Bulk 首包支持单独头部或头部加数据，后续每次请求最多 16 KiB；数据集和缩略图有大小上限。事件由 USB 中断端点接收。大文件不会用 `MtpDevice.getObject()` 一次性读入。拒绝未知长度及超出标准容器长度的对象。
4. 常用操作：GetDeviceInfo `1001`，Open/CloseSession `1002/1003`，GetStorageIDs/Info `1004/1005`，GetObjectHandles `1007`，GetObjectInfo `1008`，GetObject `1009`，GetThumb `100A`，GetDevicePropDesc/Value `1014/1015`。`1016` 仅供下述用户明确选择的两项；未提供任意指令入口。`100B DeleteObject` 仅有一个受限调用点：已授权连续取景时删除取景临时预览对象 `0x80000001`（须先完整读取并验证 JPEG、确认仍在 Live 存储区、设备操作集声明 `100B`），其他任何地方都无法发送。无 FormatStore、SendObject、遥控快门、固件操作或曝光设置写入；从不删除照片、联机 Still 缓存中的原图或存储卡对象。
5. 联机建立句柄基线，接收 `ObjectAdded 4002`、`ObjectInfoChanged 4009`、`RequestObjectTransfer 400B`、`CaptureComplete 400D` 等事件，同时约每 550 ms 做句柄集合差分。单个文件占用 USB 时延后扫描。监测对象换号和移除，照片大小须非零，并在传输前复核对象身份及稳定大小。`0x2019` 忙、`0x200F` 拒绝访问等可能为暂态，延后读取。在 [libgphoto2 的富士事件处理](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/library.c#L7497-L7539) 也可见部分富士机身不发送 ObjectAdded。[X-T5 固件 4.32 的社区报告](https://github.com/openfugaku/openfugaku-tools/issues/1655) 未列出部分对象读取能力。两项均需按实际相机报告确认。
6. 连接、指令、响应和属性数据按一个会话串行处理。短写、读取超时或失步后，当前通道停止发送，包括 CloseSession，释放接口后再尝试连接。一次物理接入内遇到短时传输错误可自动重建会话，连续失败最多重试 3 次；拔线后须重新枚举、授权和确认。16 KiB 是本应用针对已测组合选择的保守上限，其他设备的实际限制可能不同。重开前限时排空残留，若 `OpenSession` 返回 `0x201E`，尝试关闭残留会话再重开一次。
7. 正常断开先停止接受新工作，保留前台服务和当前文件的处理流程，在会话、USB 接口和连接关闭后通知界面。PTP 取景结束或会话关闭未获确认时提示异常。已验证文件和未完成队列分别处理；此流程无法阻止物理拔线或意外断电。

### 传输和校验

- 1.1.4 在新拍文件的 260 ms 稳定期内继续接收事件，登记同批后续对象。每个对象单独计时，发送首个 GetObject 前重新核对元数据和长度。该优化不并发发送 PTP 指令。
- X-T5 `04CB:02FC`、确认联机模式 5、Still 区、原图 ≥ 1 MiB、首个会话且未开启「兼容 PTP」时，**仅第二遍 GetObject 的数据段**尝试 [UsbRequest](https://developer.android.com/reference/android/hardware/usb/UsbRequest) 预读。首遍始终走原同步通道。先验证首包、事务号和声明长度，再排队最多 4 × 16 KiB，按已排队容量限制范围。按提交顺序回收，短读按实际长度推进；尾块和响应保持同步。共用的完成队列若先返回中断请求，保留原事件至下一次事件处理。预读缓冲直接交给复用窗口复制。
- 系统拒绝排队时，先收完已接受请求，再同步读取剩余字节。预读超时、空完成、顺序异常时停用该通道，禁止在未知偏移处重试。自动重开使用同步读取，校验冲突也会禁用本次会话的预读。开启「兼容 PTP」可以主动禁用预读。应用不提高单请求上限，也不把源复读写回原件。
- 对于至少 1 MiB 的原件，`TransferWindow` 复用 **3 个 256 KiB** 缓冲块。每次回调先复制有效区，USB 端可立即复用输入缓冲。独立消费者按原顺序更新 SHA-256，首遍同时写入手机。三个缓冲均占用时，读取方等待归还。短尾块也必须处理，写入异常会传回当前任务。较小文件直接校验并合并写入。
- `MediaStore` 使用新建的 `IS_PENDING` 项。首遍需要完整的相机成功响应及正确长度，写入后刷新并执行 `fsync`。关闭文件后重新打开，使用独立复用缓冲计算整份文件 SHA-256，再读取 EXIF 拍摄时间。两项工作可与默认的第二遍 USB 源读取重叠。仅联机易失源在复读中断时可保留已完整接收且落盘一致的副本；有部分数据则额外核对相同长度的落盘前缀，内容冲突拒绝发布。未完成的复读不会标记为一致。
- 只有完整校验通过的项目才记入可发布日志。发布后复查名称、目录和可见状态，再以 Room 事务写入照片和来源并移除任务、日志。若最后几步中断，重试或启动恢复时先重读并核对已记录的本地原件。如果本地内容已变更，保留异常记录，避免再次下载或覆盖已有文件。
- 联机时优先传原件，等待队列处理完再取相机缩略图。目录不变时复用差分结果；只在相机图库有订阅时生成新的完整列表与已导入索引。易失对象消失后重现，或已知临时编号收到新的 `ObjectAdded` 时，即使名称、时间与大小相同也要重新核对内容。无事件且两次扫描间发生完全相同元数据的替换，应用仍可能无法察觉。

## X-T5 取景

* 参考 [X-T5 4.32 能力记录](https://gist.github.com/Panolix/218aae667edb62c8e0d936d0c423eb92)、[预览对象报告](https://github.com/openfugaku/openfugaku-tools/issues/1655) 和 [libgphoto2 富士取景流程](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/library.c#L4128-L4199)。只有用户确认联机并允许取景、USB ID 为 `04CB:02FC`、设备报告 FUJIFILM X-T5、`D16E=5`、声明取景所需操作且列出 Live 存储区，才可请求取景。缺一项则只保留原图流程。未使用 USB 网络相机模式。
* 使用 `InitiateOpenCapture 101C(0,0)` 请求富士取景，保存成功事务号；不发送 `InitiateCapture 100E`、电影录制或快门控制。仅对 `80000001` 读对象信息，核对 Live 存储区、类型与长度后读取。要求 JPEG 首尾标记、长度一致且不超过 2 MiB。解码限制每边 4096、总像素不超过 4,194,304。帧只留在内存，独立于原图索引、队列和相册。
* 取景与原图共用一个串行 USB 会话。只在监看屏前台获取取景帧，调度间隔至少约 65 ms，不能据此推算实际帧率。离开监看、锁屏、下载原件前或正常关闭时，使用 `TerminateOpenCapture 1018(起始事务号)` 结束已成功启动的取景。通信失步时放弃该通道，重连后优先恢复照片任务；取景请求本身导致的通信中断需要用户手动重试取景。
* 1.1.6 在确认联机且会话建立后默认打开监看。先处理已到达的快门事件，原图和源复读完成后，在恢复取景前复查目录，接收没有中断事件的同批文件。`101C` 返回 `2019`（机身忙）时约每 250 ms 重试，限于首次取帧的 2.5 秒窗口；拒绝访问不自动重试。实时画面上的拍后小图只读取已校验的手机文件，保存后约 2.5 秒内显示，下一次传输开始时隐藏。
* 1.1.4 默认只读取景。仅用户逐次勾选「连续取景：允许清除本次临时预览」后，若机身声明 `100B`、Live 区 `10000002` 和固定句柄相符、对象未受保护且格式为 `3801/3808`，在完整读取并检查 JPEG 首尾、尺寸及扫描头后，才可发送 `DeleteObject 0x100B(0x80000001, 0)`。参数参考 libgphoto2 的 `ptp_deleteobject`。无任意句柄入口。拒绝后同一会话只读，自动重连不再授权。前一对象释放获确认时下一帧即使字节相同也可刷新；否则按内容变化判断，约 2.5 秒未更新则清屏。若机身拒绝结束取景，同一会话不再启动。
* 1.1.6 的 X-T5 实机诊断记录了 7 张约 14–17 MB JPEG 均“传输与落盘一致 · 源文件复读一致”；取景则记录到 `101C` 被接受后首次 `1008 → 2009`、`1018 → A002`，以及未勾选清理时显示首帧后 2.5 秒清屏。`2009` 是对象尚未生成时的暂时响应，不能直接判为取景不可用。[libgphoto2 富士取景流程](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/library.c#L4162-L4199) 也对 `InvalidObjectHandle` 与 `DeviceBusy/AccessDenied` 有界轮询，本项目据此独立实现等待策略。
* 1.1.7 在 `GetObjectInfo`、`GetObject` 遇到 `2008/2009/200f/2019` 时视为尚未就绪，返回空帧，由原来的 2.5 秒新鲜度窗口限制轮询；不会绕过 Live 区、格式、保护标志或 JPEG 校验，也不发清理请求。`TerminateOpenCapture 1018` 对 `2019` 或 `A002`（暂时拒绝）使用同一启动事务号最多再试 4 次，间隔 100/250/500/1000 ms，总等待约 1.85 秒；只有收到成功响应才允许下一次 `101C`。全部尝试仍失败则保留未确认状态、阻止取景，关闭会话也不谎报成功。未授权清理或机身拒绝后，界面明确提示首帧限制；诊断只记录首帧字节数和清理授权状态。
* 1.1.8 的新 X-T5 诊断显示两次连接均已允许清理临时预览并收到首帧（96,937 / 157,647 字节），拍照后停止取景均返回 `1018 → A001`，此后同一连接不再取景；期间 4 张约 15–17 MB JPEG 仍完成双校验。将 `A001`（相机未就绪，可能在显示照片、菜单或回放）与 `A002`、`2019` 一起纳入同一组有限停止重试。若最终仍未确认，用户点「重试取景」时先重试该停止任务，成功后才重新 `101C`，否则保持锁定；不会读取或删除新对象。重新启动 `101C` 遇 `A001/A002/2019` 时约每 250 ms 重试，仍限于原 2.5 秒窗口，其他拒绝及失步不重试。公开 X-T5 实现中，[libgphoto2](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/library.c#L5534-L5538) 使用启动事务号，[openfugaku USB tether](https://github.com/openfugaku/openfugaku-tools/blob/main/crates/fuji-ptp/src/tether.rs) 使用 `0`；本项目保留在空闲真机上已见成功确认的启动事务号，不凭猜测切换停止参数。
* 供电边界：1.1.8 日志中两次 `USB 已拔出` 后即未枚举到 `04CB:02FC`，应用没有设备可打开。Android 应用未设置 USB 供电/数据角色，也不能读取或阻止厂商的仅充电/OTG 策略。富士手册「网络/USB 设置 → USB 供电/设置」定义 AUTO 为自动切换供电/通信，`电源关/通信开` 允许数据但不从所连设备取电，`电源开/通信关` 禁止数据；联机期间自动关机设定也生效。故障时由用户核对 OTG、线缆和机身设置，应用不修改固件或供电参数。
* 1.1.9 收到 `ACTION_USB_DEVICE_ATTACHED` 时，对符合 PTP/富士条件的设备执行显式重新检测；物理接入视为新事件，会清除上次权限拒绝、异常或断开留下的忽略状态，即使设备路径 `deviceName` 复用也不会被旧忽略状态拦住。若设备未枚举为 USB Host 可见的 PTP 设备，应用仍无法凭空访问；断线和无设备提示直接给出机身 `USB 供电/设置 → 电源关/通信开`、OTG 与线缆检查项。应用不含修改系统 OTG、USB 角色或相机供电设置的代码或权限。
* 1.1.10 的 X-T5 诊断（1.1.9，已授权清理、首帧 88,906 / 98,437 字节）显示：拍照后 `1018` 持续返回 `A002/A001`，数分钟内多次重试均失败，旧逻辑因此永久阻止下一次 `101C`。1.1.10 的 `stopPreview` 分别用原启动事务号和 `0` 发送 `1018`，最多两轮（轮间 100 ms，同一调用内不并发启动）；任一参数成功即结束取景。两轮四种请求都只得到 `2019/A001/A002` 时，清除本地待停止占用并留下脱敏诊断，之后引擎恢复预览或用户点「重试取景」时可受控尝试新的 `101C`；若机身仍忙、写卡或处于显示/回放，会拒绝新请求并重试，只有成功 `101C` 后才读取预览。其他非暂时拒绝仍保持未确认，需重连；`CloseSession` 成功返回后会话才算关闭。此变更依据日志与两项公开实现采用不同停止参数的记录，真机是否立即接受新启动仍待验证。
* 1.2.0 增加 `Options.useViewfinder`（SharedPreferences 键 `viewfinder`，默认开启），在“软件设置 → 取景器”中仅当未连接且不忙时切换。关闭后下次确认联机时 `Consent.monitor=false`，`SessionQueue.monitorSession=null`，`DirectPort` 不创建取景源（`PtpPipe.allowMonitor=false`），引擎 `viewfinder=null`、`LinkState.liveSupported=false`，因此不会发送 `101C`、`1018` 或 `100B`，仅继续既有 PTP 会话、目录扫描、事件/差分与自动原图接收/校验。风险确认框在关闭时不显示取景清理选项且按钮为“已选 AUTO，仅收照片”。监看页显示最新已校验原图（`autoPreview` 开启时），曝光三要素从该照片 EXIF 的 ExposureTime/FNumber/PhotographicSensitivity（或 ISOSpeedRatings）读取；缺失显示 `—`，不写回原图。点按打开既有原图查看器（双指/双击 100%），其中同样显示曝光条。该设置不改变写入、校验、队列、去重、删除边界或权限。

## 富士扩展

实现根据公开数据格式独立编写，未将任何相机驱动或其二进制打进 APK。以下值为社区观测，**不属于富士对本应用的兼容性承诺**。

|字段|解释与使用|
|---|---|
|`0xD16E`|`5` 联机、`6` RAW 转换、`8` 网络相机。参考 [libfuji 模式读取](https://github.com/petabyt/libfuji/blob/a3bd237/lib/fuji_usb.c#L116-L133)。`5` 也不能区分 AUTO / FIXED。|
|`0x10000001` / `0x10000002`|#899 中分别为 Still / Live 内存存储区。照片导入排除 Live 和 `0x80000001` 实时预览对象。存储区序号不宣称等于机身实际物理卡槽。|
|`0xD207`|[libgphoto2 config.c](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/config.c#L2549-L2553)：机身优先 1、USB 优先 2。只在用户要求机身优先时尝试 1。|
|`0xD20C`|联机记录目标。社区 [SdRecording 定义](https://github.com/openfugaku/openfugaku-tools/blob/9f5ce2ebc389ded2868e9819dc6a7b193d70029d/crates/fuji-ptp/src/tether.rs#L19-L30) 报告 1 RAW+JPEG、2 RAW、3 JPEG、4 仅主机。#899 报告 X-T5 的可写枚举 1–4。默认只读。仅用户明确勾选时才尝试 1；值 1 无法证明有卡、未满、原图格式完整或文件成功落卡，尤其 HEIF 需独立验证。|
|`0xD20E`、`0xD36B`|剩余缓存张数、机身电量信息。参见 [属性表](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/ptp.h) 和 #899。电量优先标准 `0x5001`，可用时取 `D36B` 字符串首个合法百分比。未报告则不显示。|
|`0xC004`|富士 ObjectAdded 事件，参见 [事件表](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/ptp.h#L1459)。仅触发提前扫描与复查，忽略事件参数。其他厂商可能复用同一编号。|
|`0xD212`|CurrentState，只在已核实的 X-T5 联机模式、机身声明该属性与读取操作时查询。按 [ptp_fuji_getevents](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/ptp.c) 解出小端 `u16` 数量和等量的 `u16 属性 + u32 值`。只检测列表里是否出现 `D20E`。|

**事件降级**：空闲时两次 `D212` 查询至少间隔约 225 ms。出现 `D20E` 时，提前扫描，并单独读取剩余缓存。列表长度不符、属性不支持或拒绝访问时停用该查询；相机忙时跳过当次。若通信本身中断，丢弃已失去同步的会话，本次连接自动重试期间不再轮询该项。目录差分独立运行。上述间隔是调度目标，不能推算实际快门延迟或持续吞吐量。协议研究另参照 [社区富士 PTP 记录](https://github.com/mikefsq/ptp/blob/main/fuji/OPERATION.md)。

**可选请求**：每次联机默认关闭。仅在富士 USB、型号精确为 X-T5、厂商为 FUJIFILM、模式值为 5、声明属性和相应操作、描述为可写 UINT16 且枚举与已知表完全一致时，才能尝试对应的固定值 1；每项发送后读回。发送前即消耗该项授权；即使没有收到答复，重连也不会重发。重连后若读到的值与已请求的设置不符，停止并要求重新确认。用户请求的连接设置可能留在机身上；不会在断线时自动改回「仅主机」。变更两项时可能部分成功，失败后务必重新核对机身。无须这些设置时使用只读路径。

**缓存限制**：部分驱动在取回临时对象后发送 DeleteObject 用于释放缓冲。Fujilink 只删除取景临时预览对象（见上文），不删除 Still 缓存中的原图，即使对方称目标是内存。某些固件因此可能填满缓存、停止发出新对象或拒绝后续拍摄。高速连拍的手机队列无法扩大相机缓冲容量。机身报告剩余缓存 ≤ 2 时提示暂停，0 时提示已满；全屏预览也显示警告。缓存值可能晚于实际状态，不能将其视为写卡成功或可继续拍摄的保证。

**公开样本交叉核对**：[X-T5 4.32 USB 属性记录](https://gist.github.com/Panolix/218aae667edb62c8e0d936d0c423eb92) 中的 `xt5-432-full-prop-dump-usb.json` 报告 `1007/1008/1009/100A`，事件列表为空，未声明 `101B`。USB 样本中 `D16E=5`、`D207=1`、`D20C=4`、`D20E=12`、`D212=0000`，`D207/D20C` 的描述为可写 UINT16，枚举分别为 `[1,2]`、`[1,2,3,4]`。这些值来自他人的一个会话，不能当作当前机身信息。应用只用连接当时读取的数据。即使未收到事件也持续扫描，另对临时存储区轮换复查少量对象，识别在两次扫描之间被复用的编号。

**临时源消失**：仅在已取得第一遍完整成功响应、长度吻合、写入同步完成的前提下，若相机临时对象在第二遍读取前被替换或释放，或者复读遇到明确的拒绝、忙、断线，应用仍完成手机复读。第二遍若全部字节已到，即使最终响应丢失也要比较摘要，冲突时禁止发布。缺少第二遍成功响应时明确记录原因，不标为源复读通过。卡上固定原件的复读失败会保留任务等待重试。

## libgphoto2、NDK 和许可评估

* [官方支持表](https://www.gphoto.org/proj/libgphoto2/support.php) 列出 Fuji Fujifilm X-T5（Image Capture、Liveview、Configuration），[驱动条目](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/camlibs/ptp2/library.c) 包含 `04cb:02fc`。#1347 报告了特定固件上的拒绝访问。机型入表不足以证明 Android 实体快门、连拍、写卡和多格式全部可用。
* Android 集成需要按 ABI 构建 libusb、libgphoto2_port、libgphoto2 与所需的 PTP 驱动，经用户授权的 USB FD、适配层与 JNI 连接，处理 FD 所有权、热插拔、事件取消、原图流和 16 KiB 页兼容性。必须关闭当前原生会话后才可交出接口。要专门审计默认初始化、控制优先级、临时对象释放等副作用。
* [项目许可说明](https://www.gphoto.org/) 和 [COPYING](https://github.com/gphoto/libgphoto2/blob/7119a5004f529420bf52496890b0bb3ab3cb072f/COPYING) 标示库采用 GNU LGPL（仓库附 2.1 版，部分源文件标注 2 或更高版本），命令行程序 gphoto2 为 GPL。若将来分发，逐项核对实际版本、驱动及依赖，随包提供声明和许可文本、对应源码及修改或有效的获取方式，并满足用户替换库、重新链接及调试修改版本的权利；静态链接需额外提供合适的可重新链接材料。当前 APK 没有链接、移植或分发这些库和程序。
* 本版选择原生 MTP 与小范围标准 PTP 直连。优先在真实机身上测量事件、速度和响应，若仍有兼容缺口，再针对具体故障评估是否引入原生库。

## 元数据

EXIF 由 AndroidX ExifInterface 读取。RAF 用大端头偏移 84/88 定位内嵌 JPEG，限制读取范围。MakerNote 仅解析 FUJIFILM 签名和带界限检查的 SHORT 项，胶片模拟、黑白模式及白平衡参考 [ExifTool 富士标签表](https://exiftool.org/TagNames/FujiFilm.html)。未知值显示 `—`。直方图、剪切提示、放大均针对显示预览。不会把预览或星级写回照片。
