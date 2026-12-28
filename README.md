# Fujilink 1.1.5 · FUJIFILM X-T5 有线监看与原图导入

Fujilink 是独立开发的 Android 应用，使用 USB-C 连接 X-T5，支持横屏监看、按机身快门后自动接收原图，以及从存储卡导入照片。项目与富士公司没有隶属关系，未获其官方认证。

**首次使用请先阅读[风险与安全断开](docs/RISKS.md)。联机拍摄可能不写入 SD 卡。** 请先用已备份的卡和非重要照片试拍。直接拔线曾造成传输中断和机身无法关机。

[使用说明](docs/USER_GUIDE.md) · [X-T5 连接教程](docs/XT5.md) · [实机验收清单](docs/TESTING.md) · [协议依据](docs/PROTOCOL.md) · [更新日志](CHANGELOG.md) · [参考与许可](CREDITS.md)

打开应用直接横屏监看，手机左右横放都可以。未接相机时显示「未连接」，授权、模式和通信异常直接显示在屏幕上。**只在 Android 10+ 手机安装 `Fujilink-1.1.5.apk`，可覆盖升级 1.1.4 及更早的同签名版本。** 手机需支持 USB Host / OTG。X-T5 使用自带 USB 模式，无需安装软件或刷机。日常使用不需要电脑、账号、Root 或网络。

**界面语言**：支持简体中文与英文，自动跟随 Android 系统语言（简体中文设备显示中文，English 设备显示英文，其他语言回退中文），无需在应用内切换。1.1.5 只增加中英文国际化，不改变 1.1.4 的传输、校验、授权和操作流程。

**1.1.4 传输提速（本版保留）**：两个文件接连到达时，可同时等待机身写入稳定，每个文件仍需单独核对。X-T5 大原图首遍保留同步读取，默认的第二遍源文件校验尝试提前排队 USB 请求。手机落盘复读和拍摄时间读取可与源复读重叠。若遇到兼容问题，安全断开后打开「软件设置 → 兼容 PTP」，再连接即可全程同步读取。建议保留「额外复读相机源文件」。

## 监看和即拍即传

1. 备份存储卡。在 X-T5「网络/USB 设置 → 连接模式」选择 **USB TETHER 自动拍摄（AUTO）**，不要选固定模式。关机，用 USB-C 数据线连接手机，再开机。
2. 打开 Fujilink，允许系统 USB 访问。核对机身模式，阅读写卡风险。**需要连续刷新时，逐次勾选「连续取景：允许清除本次临时预览」**，再点「已选 AUTO，开始监看」。退出机身菜单，等待目录扫描完成。未勾选时只读取景，有些机身只会提供首帧。关闭「请求实时取景」可仅收照片。
3. 用机身快门试拍。原图传输优先，取景会暂停。看到「原图已校验」可轻点照片放大。若取景不可用，屏幕说明原因，保持接收照片。
4. **切勿直接拔线。** 先停拍，等待队列清空并核对原件，轻点画面展开操作区，点连接状态并确认「断开」。等到应用提示「会话已关闭」并确认机身已退出联机，再关闭相机，最后拔线。出现「正在断开」或关闭失败时请保持连接。直接拔线曾使 X-T5 无法关机。

**请先读[联机步骤和实卡核验](docs/XT5.md)。联机可能不写卡。** 手机每次重新接入均要求确认风险。原图若只留在机身临时缓存，关机、断线或缓存满可能丢片。先用非重要照片核实手机与实体卡两端的原件。看到「缓存仅余 2」即停拍；剩余数量和重连后是否恢复取决于机身。

应用不删除相机照片、存储卡或联机缓存中的原图，不格式化、不上传文件、不遥控快门、不调曝光。默认不写机身设置，仅在联机风险框内主动选择并额外确认后，才可能请求更改记录目标或控制优先级；这些连接设置可能保留。唯一可选的删除操作是经本次授权后清除取景区的临时预览 `0x80000001`，默认关闭，重连失效。传输任务页「忽略失败任务」只移除失败记录。

轻点实时画面可显示或收起控制区，点「未连接」可重新检测。右上角 **⋯** 可进入连接指南、连接与传输、相机图库、传输任务、本地相册和软件设置。只需读取卡内照片时，在「连接与传输」选「读卡导入」，机身选「USB 读卡器」。默认自动导入未传输的原件到 `Pictures/Fujilink/年-月-日/`。读卡模式不提供实时取景。

## 下载与文档

|文件|用途|
|---|---|
|GitHub Releases 中的 `Fujilink-1.1.5.apk`|已签名手机安装包，包名 `studio.fujilink`，版本码 7，最低 API 29，目标 API 35；同时提供 SHA-256|
|本仓库源码|Android Studio 工程、Gradle Wrapper、单元与设备测试、协议依据和构建脚本；不包含发布签名或本机私有配置|
|两个同名 `.sha256` 文件|分别用于核对 APK 与源码包|
|[风险与安全断开](docs/RISKS.md) · [使用说明](docs/USER_GUIDE.md) · [连接教程](docs/XT5.md)|授权、写卡风险、操作、校验、断开和故障排查|
|[实机清单与软件测试](docs/TESTING.md) · [协议与许可](docs/PROTOCOL.md) · [更新日志](CHANGELOG.md)|已测范围、待验证硬件行为、技术依据及中英文版本变更|
|[图标](docs/assets/Fujilink.png) · [首页](docs/assets/home.png) · [菜单](docs/assets/menu.png) · [连接指南](docs/assets/guide.png) · [设置](docs/assets/settings.png) · [连接与传输](docs/assets/connection.png)|512 × 512 图标和模拟器离线界面截图|

使用 PowerShell `Get-FileHash .\Fujilink-1.1.5.apk -Algorithm SHA256` 可核对下载后的文件。发布 APK 的签名证书 SHA-256：

```text
56f91498e5cc92fe66fb3bb921551564749e79b2d6f83d7f39b9a50990051bf7
```

## 功能与验证边界

- 可手动选择、自动导入或仅接收连接后新拍的照片。支持 JPEG、RAF、HEIF / HEIC / HIF 等文件。双格式按两个原件处理。只显示机身实际开放的存储区。
- 按原字节流复制，不重编码。核对长度、接收流与手机落盘 SHA-256，默认额外复读相机源。源不可复读时显示原因。失败任务保留，重试从该文件开头开始。同名不同内容用不同子目录保留原名。
- 本地预览可用 1:1 缩放、滑动、直方图、明暗剪切提示、九宫格和双图对比。RAF 使用内嵌 JPEG，HEIF 解码取决于手机。预览工具不回写原图。
- 早期版本在真实 FUJIFILM X-T5 与一台 Android API 37 手机的日志中有 15 次 JPEG 原图校验成功记录。1.1.4 的 USB 预读、实际速度、连续取景和安全断开仍需真机验证；读卡模式、RAF / HEIF / 双格式、双卡、连拍和机身缓存上限也需实测。应用不带演示相机或模拟传输记录。
- 1.1.5 的中英文资源、格式参数、系统语言跟随、未连接页、连接与设置、队列、相册、指南及照片信息已在模拟器核对；应用不提供强制切换语言，不新增任何权限。

## 来源、上游参考与许可

Fujilink 是本仓库独立实现的 Android 应用，**不是 `petabyt/libfuji` 的 fork**，不包含 `libfuji`、`libgphoto2`、`openfugaku-tools`、`mikefsq/ptp` 或 ExifTool 的源代码、驱动或二进制。协议值、事件与属性表、取景流程、临时预览清理参数和 EXIF 标签含义参考了这些项目的公开资料，具体链接和上游标注的许可证（包括 MIT、LGPL-2.1、GPL-2.0 等）见 [参考、致谢与许可](CREDITS.md) 和 [协议依据](docs/PROTOCOL.md)。如果以后加入复用代码，须按该文件记录来源并保留上游许可证；只在 README 写“参考”不能替代代码许可。

## 从源码构建

解压源码包，在 Android Studio 打开含 `settings.gradle.kts` 的根目录。使用 JDK 17、Android SDK Platform 35、Build Tools 35.0.0 和 Platform Tools。通过 Android Studio 配置 SDK，或设置 `ANDROID_HOME`、`JAVA_HOME` 与 `PATH`。首次下载 Gradle 和依赖需要网络。运行 APK 本身没有网络权限。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
.\gradlew.bat :app:connectedDebugAndroidTest
```

第二条要求已启动测试模拟器或接入专用测试设备。测试会在目标设备创建、清理独立测试文件，请勿连接相机运行。调试包 `app/build/outputs/apk/debug/app-debug.apk` 使用独立包名 `studio.fujilink.debug`。macOS / Linux 可用 `sh gradlew` 替代 `.\gradlew.bat`。

发布密钥保存在开发者电脑的 `.signing/`，密码设置位于 `signing.properties`。两者均已由 `.gitignore` 排除，不会上传。**请分开加密备份，切勿提交或公开。** 保持同一签名并提高版本码才能覆盖升级；源码接收方如需独立签名，可在自己的副本中执行一次 `tools/New-LocalSigningKey.ps1`。新密钥生成的应用不能覆盖已有正式安装。

```powershell
.\tools\New-LocalSigningKey.ps1
.\gradlew.bat :app:lintRelease :app:assembleRelease
```

独立签名只需执行一次。`tools/Build.ps1 -DeviceTests` 可合并执行测试和构建；已有完整依赖缓存时可加 `-Offline`。工程使用 Kotlin 2.1.21、Compose Material 3、Room 2.7.2、协程与 Flow，Gradle 8.11.1、AGP 8.9.2。`app/src/main` 是运行代码，`app/src/test` 和 `app/src/androidTest` 只参与测试。贡献前请保留无损校验和只读默认值，不在问题中上传个人照片、序列号、签名材料或本机状态。
