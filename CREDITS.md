# 致谢、上游参考与许可 / Credits, References & Licensing

## 中文

Fujilink 是独立开发的 Android 应用，**不是 `petabyt/libfuji` 的 fork**。相机通信与照片处理参考了[协议文档](docs/PROTOCOL.md)所列的公开资料。应用未集成下列相机驱动或 ExifTool。源码包随附 Gradle 8.11.1 Wrapper 构建工具，保留 Gradle 发行版的 [LICENSE](gradle/wrapper/LICENSE) 和 [NOTICE](gradle/wrapper/NOTICE)。

|上游项目 / 资料|仓库标注的许可证|本项目参考的内容|
|---|---|---|
| [petabyt/libfuji](https://github.com/petabyt/libfuji) | MIT | 富士相机 USB 模式值 `D16E` 等公开协议记录 |
| [gphoto/libgphoto2](https://github.com/gphoto/libgphoto2) | LGPL-2.1 | 富士 PTP 属性、事件、取景流程、`DeleteObject` 参数和 X-T5 公开能力记录；eirikmik 的 [#1356 复现](https://github.com/gphoto/libgphoto2/issues/1356) 与 [#1363 试验](https://github.com/gphoto/libgphoto2/pull/1363) |
| [gphoto/gphoto2](https://github.com/gphoto/gphoto2) 与 libgphoto2 社区记录 | 命令行程序 [GPL-2.0](https://github.com/gphoto/gphoto2/blob/master/COPYING)；库 LGPL-2.1 | [GFX 50R JPEG](https://github.com/gphoto/gphoto2/issues/456)、[X-T3 RAF](https://github.com/gphoto/libgphoto2/issues/653)、[X-T4 RAF](https://github.com/gphoto/libgphoto2/issues/505) 的 PTP 字段及 [X-S10 队列顺序观察](https://github.com/gphoto/libgphoto2/pull/1541)。仅核对协议事实，未分发帖子附件 |
| [openfugaku/openfugaku-tools](https://github.com/openfugaku/openfugaku-tools) | GPL-2.0 | 富士联机属性、SD 卡记录值、X-T5 社区问题记录 |
| [mikefsq/ptp](https://github.com/mikefsq/ptp) | MIT | 社区富士 PTP 操作记录 |
| [Phil Harvey / ExifTool](https://github.com/exiftool/exiftool/blob/master/lib/Image/ExifTool/FujiFilm.pm) | `FujiFilm.pm` 声明按 Perl 本身的条款分发 | 富士 MakerNote 标签含义与名称对照 |
| [Android AOSP](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/mtp/) | Apache-2.0（Android 开源项目，以上游文件为准） | 平台 `MtpDevice` 公共 API 与公开行为文档 |
| [Gradle](https://github.com/gradle/gradle) | Apache-2.0 | 生成的 Gradle Wrapper 启动脚本与 `gradle/wrapper/gradle-wrapper.jar`，仅作为构建工具 |

兼容性对照：XPilot 4.1.1 的富士 USB 取景停止参数和拍后目录检查。未取得其代码或资源的再分发许可；本项目独立实现协议行为，不包含其应用包、代码或资源。

此外参考了 [FUJIFILM X-T5 在线手册](https://fujifilm-dsc.com/zhs/manual/x-t5/) 和 [X-T5 4.32 USB 属性记录](https://gist.github.com/Panolix/218aae667edb62c8e0d936d0c423eb92) 等公开说明。FUJIFILM、X-T5 及相关名称为其权利人的商标；本项目与富士胶片公司无隶属关系，也未获其官方认证。

**以后如果加入复用代码：** 仅仅在 README 写一句“参考了某项目”不足以履行代码许可。若未来复制、翻译或改写任何上游项目的代码，请在引入前记录来源仓库、版本或提交号、原作者、许可证、涉及文件与改动，并在 `THIRD_PARTY_NOTICES.md` 和发布包中附上原许可证与版权声明。MIT 代码必须保留版权和许可声明；LGPL/GPL 代码涉及额外义务，未经核查不要直接并入。仅阅读公开协议资料并独立实现时，不声称是上游的 fork，也不虚构代码使用关系。

Fujilink 自身代码尚未声明开源许可证；第三方名称和资料仍归各自权利人。`gradle/`、`gradlew*` 等第三方构建文件保留各自的许可与声明。`app/build.gradle.kts` 声明的 AndroidX、Jetpack Compose、Kotlin、Room、协程与 ExifInterface 等 Maven 依赖在构建时取得，各自保留原有许可证。

## English

Fujilink is an independently developed Android app and **is not a fork of `petabyt/libfuji`**. The [protocol notes](docs/PROTOCOL.md) list public references for camera communication and photo metadata. The app does not bundle the camera drivers below or ExifTool. The source archive includes the Gradle 8.11.1 Wrapper for builds, with the Gradle distribution’s [LICENSE](gradle/wrapper/LICENSE) and [NOTICE](gradle/wrapper/NOTICE).

|Upstream project / reference|License reported upstream|Used here as reference for|
|---|---|---|
| [petabyt/libfuji](https://github.com/petabyt/libfuji) | MIT | Public Fujifilm USB mode values such as `D16E` |
| [gphoto/libgphoto2](https://github.com/gphoto/libgphoto2) | LGPL-2.1 | Fujifilm PTP properties/events, live-view flow, `DeleteObject` arguments and X-T5 capability records; eirikmik’s [issue #1356](https://github.com/gphoto/libgphoto2/issues/1356) and [experiments in PR #1363](https://github.com/gphoto/libgphoto2/pull/1363) |
| [gphoto/gphoto2](https://github.com/gphoto/gphoto2) and libgphoto2 community reports | CLI [GPL-2.0](https://github.com/gphoto/gphoto2/blob/master/COPYING); library LGPL-2.1 | Observed PTP fields for [GFX 50R JPEG](https://github.com/gphoto/gphoto2/issues/456), [X-T3 RAF](https://github.com/gphoto/libgphoto2/issues/653) and [X-T4 RAF](https://github.com/gphoto/libgphoto2/issues/505), plus [X-S10 queue order](https://github.com/gphoto/libgphoto2/pull/1541). No discussion attachments are distributed. |
| [openfugaku/openfugaku-tools](https://github.com/openfugaku/openfugaku-tools) | GPL-2.0 | Fujifilm tether properties, SD recording values and community X-T5 issue records |
| [mikefsq/ptp](https://github.com/mikefsq/ptp) | MIT | Community Fujifilm PTP operation notes |
| [Phil Harvey / ExifTool](https://github.com/exiftool/exiftool/blob/master/lib/Image/ExifTool/FujiFilm.pm) | `FujiFilm.pm`: same terms as Perl itself | Fujifilm MakerNote tag meanings and names |
| [Android AOSP](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/mtp/) | Apache-2.0 (Android Open Source Project; see upstream files) | Public `MtpDevice` APIs and documented behavior |
| [Gradle](https://github.com/gradle/gradle) | Apache-2.0 | Generated Gradle Wrapper scripts and `gradle/wrapper/gradle-wrapper.jar`, used only for building |

Compatibility reference: XPilot 4.1.1, for the Fujifilm USB live-view stop parameter and post-shutter catalog check. No redistribution rights are assumed. Fujilink implements the protocol independently and includes no XPilot package, code or assets.

Public references also include the [FUJIFILM X-T5 online manual](https://fujifilm-dsc.com/zhs/manual/x-t5/) and the [X-T5 4.32 USB property record](https://gist.github.com/Panolix/218aae667edb62c8e0d936d0c423eb92). FUJIFILM, X-T5 and related marks belong to their owners; this project is not affiliated with or certified by FUJIFILM.

**If third-party code is added later:** a README acknowledgement alone does not satisfy a code license. Before copying, translating or adapting upstream code, record the source repository, version or commit, author, license, affected files and changes; include the upstream license and copyright notice in `THIRD_PARTY_NOTICES.md` and release packages. MIT code requires keeping its copyright and license notice; LGPL/GPL code brings additional obligations and must be reviewed before use. Independent implementations from public protocol references should not claim to be upstream forks or invent code lineage.

No open-source license has been declared for Fujilink's own code. Third-party names and references remain the property of their respective owners. Third-party build files under `gradle/` and `gradlew*` keep their own notices and licenses. Maven dependencies declared in `app/build.gradle.kts` (AndroidX, Jetpack Compose, Kotlin, Room, coroutines, ExifInterface and others) are resolved at build time and keep their own licenses.
