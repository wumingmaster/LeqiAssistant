# RokidAssistant · 乐奇助手

乐奇助手包含 iPhone App、Android App 和 Rokid 眼镜配套。手机通过 Rokid SDK 发送拍照、相册同步和录音指令，眼镜配套负责读取眼镜相册并在本地网络上传输原片。

- `LeqiAssistant/` 是 iPhone App 源码，要求 iOS 17 或更高版本。
- `Android/` 是 Android 手机 App 源码，支持眼镜设置、直连取景、相册与录音、延时摄影、全景与照片处理、练唱、对讲、日历和桌面小组件。
- `GlassesCompanion/app/` 是眼镜配套源码，`GlassesCompanion/tools/` 包含 APK 构建脚本。

## 使用

- 首次点「连接 / 授权眼镜」，在 Hi Rokid 中确认授权。之后打开乐奇助手，会等待 SDK 恢复蓝牙连接，并在连接后打开眼镜端应用。
- 打开「拍照 → 眼镜相机取景器」，让 iPhone 和眼镜连接同一 Wi-Fi，即可在手机上看眼镜画面。手机快门需眼镜配套 0.63 或更新版本。首次使用时，请点取景页的「授权眼镜」并在 Hi Rokid 确认，在眼镜上允许使用相机。Glasses 2 使用配套 0.65 时会连续自动测光，取景无需先授权读取相册。轻点圆形快门，眼镜保存原片并恢复取景。配套 0.66 会将这张原片自动同步到 iPhone 的「照片」。首次同步时请允许乐奇助手添加照片；若同步中断，可用「同步眼镜相册」补传。
- 「原生拍照」只触发眼镜快门，由眼镜和 Hi Rokid 管理照片。
- 「拍照并传到相册」触发一次原生快门，再把眼镜原片通过本地 Wi-Fi 加密传到 iPhone。首次使用时需要允许添加照片和本地网络访问。
- iPhone 的「同步眼镜相册」需安装眼镜配套 0.53 或更新版本。它读取眼镜 `DCIM/Camera`，首次处理最近 24 小时的照片，每次最多检查 10 张，保存成功后再推进同步位置。使用本 App 已保存的原片指纹避免重复导入。通过 Hi Rokid 或其他应用导入的照片无法使用本 App 的指纹判断。
- 「开始录音」请求眼镜麦克风传送 PCM，录音最多 5 分钟。停止、离开 App 或蓝牙断开时保存已收到的音频，可分享最近的 WAV 文件。
- 当前 SDK 的公开拍照接口只能返回静态图片，实况照片暂未实现。iPhone 相册的实况照片需要配对的静态照片和短视频，现有拍照通道没有这些资源。

### 眼镜延时摄影

延时摄影需安装眼镜配套 0.56 或更新版本。在「拍照 → 眼镜延时摄影」设置间隔和总时长。相册准备好后立即触发第一张，后续按设定间隔拍照，最短间隔为 3 秒。拍摄期间请保持乐奇助手在前台，避免用眼镜另行拍照。照片先留在眼镜，结束后通过同一 Wi‑Fi 逐张导入。提前结束拍摄时会导入已经拍下的照片，提前结束导入时会使用已导入的照片成片。

成片采用 24 fps H.264 MP4，可在页面内预览、保存到相册或分享。最近一次成功生成的视频会留在 App 中。「上次拍摄结果」会记录快门请求数、眼镜写入数、导入张数和成片帧数。

使用眼镜配套 0.57 或更新版本拍摄并成功成片后，可在「最近的视频」预览并确认删除本次眼镜原片。删除前会校对视频和每张原片，首次使用需在眼镜上允许删除照片。中途断线后可以继续清理这一段对应的原片。

### 眼镜便签与日程

「眼镜便签」「眼镜日程」需安装眼镜配套 0.55 或更新版本，用于读取眼镜配套收到的 Rokid 同步记录。未收到对应记录时会显示提示。iPhone 主屏幕可添加同名小组件，打开乐奇助手完成同步后，小组件显示最近一次同步的摘要。

在「眼镜日程 → iPhone 系统日历」可授权并使用 Apple 日历编辑器新增、修改或删除手机日程。开启 Rokid AI App 的手机日历同步后，可由 Rokid 同步到眼镜。Rokid 自建便签及日程仍使用只读的眼镜同步记录。日程小组件优先显示已授权的 iPhone 系统日历。

在 Xcode 的两个目标中使用同一开发团队，并为 `LeqiAssistant` 和 `OrganizerWidgets` 注册、启用同一个 App Group，默认标识为 `group.party.xiaoyu.glasses.leqiassistant`。如果使用自己的 App Group，请在 `OrganizerWidgets/AppGroup.entitlements` 和 `LeqiAssistant/OrganizerWidgetData.swift` 中使用相同的标识。

## 快捷指令

在「快捷指令 → App」中选择「乐奇助手」。包含「眼镜原声拍照」和「眼镜原声拍照传回手机」。之前使用「眼镜家居」动作的自建快捷指令可选择新版对应动作。URL 入口是 `leqiassistant://capture`（原生拍照）和 `leqiassistant://photo`（拍照并传输）。

## 构建 Android App

[下载 Android 0.2.5 签名 APK](https://github.com/wumingmaster/RokidAssistant/releases/download/android-v0.2.5/RokidAssistant-Android-0.2.5.apk) · [iOS 与安卓功能对照及实测记录](Android/PORTING.md)。支持 Android 9 或以上的 arm64 手机。先在 Rokid AI 配对眼镜，再打开乐奇助手点「连接并设置眼镜」。手机内置眼镜配套 0.70。配套缺失时，助手会发送并安装 APK。检测到旧版时，用户确认后可同签名覆盖升级。升级成功后，手机会显示眼镜实际运行的版本。

安卓主界面顶部有六个页签，右上角显示眼镜与手机热点的连接状态，设备页左下角显示应用名称和版本。设备负责授权、安装配套和手机直连。拍摄提供取景和快门。相册负责照片、视频同步和眼镜截图。创作提供延时摄影、全景、夜景、星轨和慢镜头。音频集中录音、对讲、练唱和蓝牙输出。日常包含便签、日程和 Home Assistant。切换页签会保留输入和同步进度，桌面快门和小组件会直接打开相应页签。

在「拍摄」页点「全屏取景」或点实时画面即可放大。底部「拍照」会将原片同步到手机。0.2.5 开始，助手进入前台时会检查 fir.im 的公开版本。发现更高的构建号时，页签上方会出现「查看更新」。点击后可在 fir.im 下载。成功检查后六小时内复用结果。

**同步还没导入的照片和视频**。在「相册」页点「同步相册」。首次会扫描眼镜系统相册内可读取的全部照片和视频，包括较早的拍摄记录。后续按内容指纹跳过已经成功导入的项目。传输中可点「暂停相册同步」。断线会自动重试，退出助手后，下次点同步也会从已保存的文件偏移继续。照片存入手机的“图片/乐奇助手”，视频存入“影片/乐奇助手”。

如需为新导入的照片保留原片拍摄位置，先勾选「新同步的照片保留拍摄位置」，再按眼镜提示授权并重新同步。默认使用系统允许读取的照片数据。已导入的项目会继续跳过。通过其他应用导入的项目可能没有本助手的同步记录。

**安卓 0.2.5 和眼镜配套 0.70**。在「相册」点「同步相册」，助手会优先使用已有网络，户外可自动建立手机热点，把尚未同步的照片和视频导入手机。在「拍摄」页点「开启眼镜取景器」。助手会先检查手机与眼镜是否已经互通。需要直连时会创建本地热点，通过已授权的蓝牙连接把联网信息交给眼镜，眼镜会在搜索热点时暂时保持唤醒，回连成功后自动开始取景。手机会显示眼镜是否已收到热点信息。首次使用按系统提示允许附近设备和眼镜相机权限。需手动入网时，可在「设备」页点「复制热点密码」。停止取景后可继续使用该热点同步相册，用完在「设备」页关闭。「相册」页传输进度统一以 M 显示，1 M 等于 1,048,576 字节。

**安卓 0.2.1 没有路由器时取景**：在乐奇助手点「创建手机直连网络（无路由器）」，允许附近设备访问（旧版 Android 按系统提示授权）。让眼镜加入页面显示的网络并输入密码，再点「开启眼镜取景器」。这个本地热点不需要互联网，也可用于回传原片。用完先停止取景，再关闭直连网络。如果手机已开启个人热点，也可以让眼镜加入已有热点。

- 「官方蓝牙拍照（存手机）」可以通过蓝牙取得一张照片。需要眼镜保存原片时，使用「一键拍照（仅存眼镜）」或「一键拍照并回传原片」，让眼镜和手机连接同一 Wi-Fi 或手机直连网络。两种一键快门都会等眼镜相册确认写入。
- 拍摄和相册支持取景快门、原片同步、眼镜截图，以及从视频生成全景。水印可以关闭。延时摄影先记录本次快门返回的原片编号，再按编号导入并生成 24 fps 视频。删除本次原片时会核对成片、眼镜身份和原片指纹。
- 「水平 360° 全景」使用 13 张按顺序拍摄的照片，最后一张应对准第一张。夜景降噪和星轨合成使用同机位的 2–16 张照片。慢镜头使用高帧率原视频。
- 可从桌面添加眼镜便签、日程小组件，或长按应用图标发起拍照。系统日历使用手机已安装的日历编辑器。对讲机使用与 iOS 相同的房间邀请链接，异地对讲需要能访问房间服务器。
- 使用 JDK 17、Gradle 8.11.1、Android SDK Platform 35、NDK 27.2.12479018 和 CMake 3.22.1 构建。在仓库根目录运行 `gradle -p Android assembleDebug` 或 `gradle -p Android assembleRelease`。公开分发前使用维护者的发布证书签名。

Home Assistant 数据同步可在本机的 Gradle 用户配置 `~/.gradle/gradle.properties` 中设置 `leqi.homeStatusUrl=https://your-server.example/v1/status`，也可通过构建参数传入。只支持 HTTPS；不配置时其他功能仍可使用。服务令牌通过 App 输入并使用 Android Keystore 加密保存，不要将真实地址、令牌或签名文件提交到仓库。该公开工程默认不包含个人服务地址。

## 构建 iPhone App

安装 Xcode 和 CocoaPods。在仓库根目录执行以下命令，恢复锁定的 RGCxrClient 1.0.1、RGCoreKit 0.0.2 及其依赖。

```sh
pod install
xcodebuild -workspace LeqiAssistant.xcworkspace -scheme LeqiAssistant -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO build
```

要在真机运行，打开 `LeqiAssistant.xcworkspace`，选择 `LeqiAssistant` 和目标 iPhone，并在 Xcode 的 Signing & Capabilities 中使用你的开发团队和可用的 Bundle ID。

- [Rokid CXR-L SDK](https://developerdoc.rokid.com/sdk?lang=en)
- [Apple Photos Live Photo 配对资源](https://developer.apple.com/documentation/photos/phassetresourcetype/pairedvideo)

## 构建眼镜配套

准备 Python 3、JDK、Android SDK Platform 35 和 Build Tools 35.0.0。把从 Rokid 获取的 CXR 眼镜端 AAR 解压到 `GlassesCompanion/sdk/`，其中应包含 `classes.jar` 和 `jni/arm64-v8a/`。在仓库之外准备 APK 签名目录，包含 `key.p12` 和 `password` 文件。覆盖升级需使用与已安装版本一致的签名。

```sh
python3 GlassesCompanion/tools/build_dev_apk.py \
  --code 70 --version 0.70 \
  --sdk "$ANDROID_SDK_ROOT" \
  --signer-dir "$LEQI_APK_SIGNER_DIR" \
  --output /tmp/rokid-companion-0.70.apk
```

连接支持调试的 Rokid 眼镜后，可用 `adb install -r /tmp/rokid-companion-0.70.apk` 安装。仓库包含源码、构建配置与安卓手机内置的公开配套 APK。眼镜 SDK 和签名材料在本地管理。

### 可选的家居和局域网更新

拍照、相册同步和录音可直接使用。启用家居直连、喂食器或开发用局域网更新时，在本地创建 `GlassesCompanion/local-config.json`，按需填写对应地址。文件已加入 Git 忽略列表。也可以用 `--config` 指向仓库之外的 JSON 文件。

```json
{
  "home_url": "https://home.example.org",
  "feeder_url": "https://feeder.example.org/api/status",
  "updater_url": "http://updates.example.org:18764"
}
```

家居和喂食器使用 HTTPS。开发用更新地址支持 HTTP 或 HTTPS，HTTP 仅对配置中的更新主机放行。地址中请勿包含凭据。
