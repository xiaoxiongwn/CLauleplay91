# HiFi Music — Android MVP 0.4.0

面向 HarmonyOS 2.0.0 / Android 设备的中文 DLNA 音乐推送原型。手机与 Naim Mu-so 2 连接同一 Wi-Fi 路由器即可测试；不依赖 Google Play 服务。

## 0.4.0 本次改进

- 播放界面前台时，手机音量 + / - 按键尝试通过 DLNA RenderingControl 控制音箱音量。
- 自动发现设备描述中的 RenderingControl 服务，并提供读取音箱音量功能。
- 文件选择器改为可浏览普通音频文件及 CUE 文件；CUE 中文文本兼容 UTF-8 / GB18030。
- 选择 CUE 后显示曲目编号和歌曲名称，并提示选择对应的整轨音频文件。
- 当前 CUE 实际分轨播放先支持标准 RIFF/WAVE PCM 文件：根据 INDEX 01 时间计算音频片段，生成虚拟 WAV 头并通过 HTTP Range 提供对应片段。
- ISO 文件可被选择并识别，但当前明确提示尚未解析，不会误把 ISO 当普通音频推送。

## 使用 CUE

1. 手机和 Naim 音箱连接同一 Wi-Fi。
2. 在 HiFi Music 中选择 `.cue` 文件。
3. App 读取 CUE 曲目名称后，会要求再选择与 CUE 对应的整轨 `.wav` 文件。
4. 在曲目列表中选择要播放的歌曲，再点击发送到音箱。

注意：当前分轨播放仅支持标准 RIFF/WAVE 文件。若 CUE 对应的是 FLAC/APE，暂时会提示不支持；多 FILE CUE、非标准 WAV、CD 音轨 pregap/INDEX 00 的精细处理还需后续完善。CUE 和 WAV 需要由用户分别授权选择，Android SAF 不允许应用擅自遍历 U 盘相邻文件。

## 音量按键

当 HiFi Music 处于前台时，按手机音量 + / - 会尝试发送 UPnP RenderingControl 的 GetVolume / SetVolume。设备必须公布并实现 RenderingControl 服务；若 Naim 固件未开放该控制，App 会显示错误，不会静默假装成功。前台以外的系统级按键控制暂未实现。

## ISO

ISO 不是单一音频格式。CD、SACD、DVD-Audio 镜像的内部结构和音轨编码不同。0.4.0 仅允许选择并识别 ISO，尚未提取音轨。后续需要先确认用户 ISO 的类型，再决定提取为 WAV/FLAC/DSF 的方案。

## 编译 APK

在 GitHub 新建仓库并上传本项目，进入 Actions，运行 `Build Android APK`。完成后下载 `HiFiMusic-debug-apk` artifact 中的 `app-debug.apk`。

本地需安装 JDK 17、Android SDK 35 和 Gradle 8.9，执行：

```bash
gradle assembleDebug
```

## 当前限制

- 当前仍是联调原型，不是完整音乐库播放器；暂未实现后台常驻、播放队列、进度条、专辑封面。
- Naim 是否支持音量控制必须实机验证。
- CUE 分轨播放目前只针对单文件标准 WAV 做了实现；FLAC/APE 分轨需要专门的容器/解码处理。
- ISO 尚未解析；不应把 ISO 文件直接推送给音箱。
- 音箱能发现不代表一定支持所选格式。APE/DSD 等格式需要按 Naim 实际支持列表验证。
- 原始字节传输不等于已经证明音箱端没有重采样。
- HTTP 服务在 Activity 销毁时停止；测试播放期间请先不要强制关闭 App。


## 0.4.0 更新
- 增加媒体会话远程音量控制，尝试将系统音量键映射到 DLNA RenderingControl。
- 增加媒体播放前台服务、CPU WakeLock 与 Wi-Fi Lock，改善息屏后台传输稳定性。
- 增加 15 秒快进 / 快退（设备需支持 AVTransport Seek / REL_TIME）。
- 增加普通音频多选播放列表，以及 CUE 曲目上一首 / 下一首。
- ISO 暂不处理，等待真实样本后再确定解析方案。

注意：后台播放、音量键和 Seek 均需在目标华为设备及 Naim 音箱上实测；部分音箱可能不支持 DLNA 时间定位。


后台播放说明：播放启动前台服务，申请部分 CPU 唤醒锁及 Wi-Fi 高性能锁；Android 通知栏会显示“HiFi Music 正在播放”。华为系统如仍主动清理后台，请将 HiFi Music 设为允许后台运行，并在电池优化/应用启动管理中允许自启动和后台活动。

播放列表说明：在系统文件选择器中可一次多选普通音频文件，上一首/下一首按所选顺序切换；选择单个 CUE 文件后仍按 CUE 音轨顺序切换。


## 0.4.1
- 修复 HarmonyOS/Android 文件选择器中 ISO 文件因 MIME 类型过滤而显示为灰色、无法选择的问题。主音乐文件选择器现在允许选择任意文件；应用仍会按文件类型判断后续处理方式。
- 注意：0.4.1 仅修复 ISO 文件选择。ISO 镜像内部音轨解析/播放尚未实现，选中后会提示当前版本暂不支持解析，不代表音箱已成功播放 ISO。


## 0.5.0
- 支持双声道、未压缩 DSD 的 SACD ISO：解析曲目并实时封装为 DSF 推送（DSD 数据不做 PCM 转换）。
- 暂不支持 DST 压缩盘、多声道区域、CD / DVD-Audio 镜像；曲目名以编号显示。
- 独立的 FLAC / DSF 文件直接推送，MIME 按音箱 GetProtocolInfo 选择。

## 0.6.0
- 支持 DST 压缩的 SACD ISO（解压为原始 DSD）。DstDecoder.kt 移植自 FFmpeg，按 LGPL 2.1+ 授权。
