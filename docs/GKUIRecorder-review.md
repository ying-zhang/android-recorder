<!-- SPDX-License-Identifier: Apache-2.0 -->
# GKUIRecorder 改动审阅

审阅日期：2026-12-21。项目：[gx-bangsong/GKUIRecorder](https://github.com/gx-bangsong/GKUIRecorder)，默认分支 `lineage-23.2`，固定提交 [`fe07a462c4004f1dffe29fd9fa8723be08ce3bb0`](https://github.com/gx-bangsong/GKUIRecorder/tree/fe07a462c4004f1dffe29fd9fa8723be08ce3bb0)。经系统代理读取远程并克隆到外层仓库 `.local/reviews/GKUIRecorder`。仅作源码分析，没有编译或运行该 fork，也没有把功能代码合并进当前 Recorder。

相对当前 fork 初始提交 `28c19e7`，树差异 206 个文件、增加 28,723 行、删除 51 行；其中生产 Kotlin 路径 67 个文件、增加 9,149 行、删除 44 行。数字是两个快照间的差异，包含资源、测试、工作流和上游翻译差异，不等同作者净新增。最初功能提交为 `060bde3`；后续播放器和 ASR 又有多轮演进，不适合一次性整体 cherry-pick。

## 已确认的开发范围与分阶段清单

功能参考图：`C:\Desktop\小米录音机截屏`，共 5 张。两张应用界面分别展示录音列表和进行中的录音；两张系统通知展示录音中暂停/停止控件和录音完成状态；最后一张是录音设置。截屏中出现的列表筛选是“全部／录音机／通话／应用”，正在录音时中央有计时与波形、标记、停止和暂停。录完后列表项有即时播放按钮。设置项包含听筒模式、录音来电时静音、录后重命名提示、M4A、音质、应用通话录音、已同步录音清理、“最近删除”和隐私设置。**“清除本地已同步录音／同步”不纳入范围**。Android 通知示例用于说明 ongoing / completion 两个状态，不要求仿制 MIUI 的胶囊样式。

### 阶段 1：录音基本体验与列表/详情

1. **主界面以已有录音列表为首页**：顶部标题、搜索／筛选、日期分组，底部或悬浮录音按钮；无录音时给清晰空状态。默认提供“全部／本应用录音”，只有已接通并能返回的来源再显示“通话／其他应用”，避免空筛选。已有列表按 MediaStore `OWNER_PACKAGE_NAME` 过滤，新包默认只看到自己产生的录音。
2. **录音详情和内置播放**：点列表项目打开独立播放器；列表行另留快速播放。加入进度/拖动、剩余/总时长、播放暂停、倍速和系统媒体焦点。此为基础能力，与来源录音、导出与标记共享 Uri/详情状态。
3. **正在录音界面**：清晰计时和振幅波形；暂停／继续、停止、重点标记和分段标记。通知栏提供相同的暂停/继续/停止及回到应用入口；持续录音用 ongoing 通知，结束后另发完成通知及打开录音动作。标记以单调时钟记毫秒，暂停期间不累计，并在会话中安全持久化，防止服务异常退出后全丢。
4. **录音默认格式改为 M4A/AAC**：现有 `GoodQualityRecorder` 已实际输出 `.m4a`，但 `recordInHighQuality` 默认值为 true，`HighQualityRecorder` 才写较大的 WAV。把默认质量偏好设为 AAC/M4A；现有 PCM WAV 作为用户显式选择的高质量选项（是否保留应独立验证兼容性）。保持 MediaStore MIME、扩展名、列表时长与播放行为一致。无需为现有 M4A 再造编码器。不要仅改扩展名伪装格式。
5. **设置页**：质量/格式选择；文件名模板与存储目录；录音时是否静音来电（普通来电静音与录制通话音频分开表述）；保存后重命名提示；听筒/扬声器播放选择。设置尽量少，权限按功能第一次使用时请求。

### 阶段 2：管理录音

1. 列表搜索、来源筛选（仅实现可验证来源）、重命名、多选删除与确认。
2. **最近删除**：回收站列表显示名称、删除日期和原位置；恢复前检查 MediaStore 名称冲突，恢复成功才移除回收站记录；永久删除再二次确认；定期清除策略由设置明确告知。通过 MediaStore/应用私有小型索引实现软删除；需验证 Android 版本、`IS_TRASHED` 支持和 MediaStore 授权恢复语义。避免在私有目录挪走唯一文件副本导致 Android 媒体扫描器、系统相册或其他播放器断链。
3. 导出到 Downloads 并系统分享。可选国内应用快捷分享作为增强，不作播放/分享的唯一入口。

### 阶段 3：播放器与标记细化

完整波形和标记时间线；拖到重点标记或章节；重复播放；锁屏／后台连续播放。先保证 audio focus 让出、音频中断恢复、耳机拔出自动暂停、通知/系统媒体控件正确；进程被杀后恢复需求另行决定。标记编辑、章节删除和录音剪切不纳入本阶段。可复用 GKUIRecorder 的播放器控制与时间线结构，但不直接整体拷入。

### 通话录音：测试机权限审计及结论

已用 ADB 读取设备 `a471503a0604`（Redmi 10 / `selene`，Android 16/API 36，user build，`release-keys`）的包管理器状态：

- 当前系统 Recorder 为 `/product/app/Recorder/Recorder.apk`，uid 10392，包名 `org.lineageos.recorder`。它是 product 系统应用，但 `ApplicationInfo` 标志没有 `PRIVILEGED`。
- 它的请求权限里只有 `READ_PHONE_STATE` 与 `RECORD_AUDIO`，**没有** `android.permission.CAPTURE_AUDIO_OUTPUT`；当前安装权限表也未授予该权限。读取 framework 权限定义可见它是 `signature|privileged|role` 级别，不是用户弹窗权限。
- `/product/priv-app` 下没有 Recorder；`/product/etc/permissions` 没有 Recorder 对应的 privapp 白名单。尝试 `adb root` 被 user build 拒绝；设备不可直接 remount/system 修改。
- 这个 fork 当前只以 `DEFAULT` source 用 `MediaRecorder` 或 `AudioRecord` 录外部麦克风；它没有通话广播接收器、特权权限声明或电话音频 source 选择。

**结论**：测试机当前固件条件下，安装普通 `cn.ying.Recorder` APK 并授权麦克风权限，不能可信地实现通话双方音频录制。仅 `READ_PHONE_STATE` 只能获知电话状态，并不会提供上行/下行通话音频。要尝试，需要在 ROM 构建中把应用放到 `/product/priv-app/`（或 `/system/priv-app/`）、声明 `CAPTURE_AUDIO_OUTPUT`、加入对应 `privapp-permissions-*.xml` 白名单，并评估 platform/privileged 权限签名要求；同时实现电话状态/IMS/多 SIM 生命周期监听，针对 modem/VoLTE/VoWiFi 选择可用音源，管理前后台服务、暂停和通知。刷入修改 ROM 后再用双方受控测试通话逐项验证录音来源、方向、音量与权限拒绝情形。当前 ROM 中 Dialer 相关白名单不能自动给 Recorder 授权。**现有应用的普通 APK 单独开发路径不能实现这项功能**；通话录音列为 ROM 集成和设备实验项目，不放进普通 release 承诺。应用自身可先提供来电时暂停/停止普通麦克风录音的选择。

### 暂不实施

- 离线 ASR 与模型下载（第三阶段不启动，先不加 sherpa/ONNX 体积和运行时）；
- 裁剪、降噪、增益处理和转写；
- 本地录音云端同步与“清除已同步录音”；
- 通话录音普通 APK 支持。它仅在后续 ROM 集成实验通过后另列交付范围。

每阶段都用本 fork 构建并在 Redmi 10 上验证列表刷新、锁屏录音、通知操作、播放中断、MediaStore 读写、重启/进程回收和边界状态。先移植 GKUIRecorder 的打点、播放器、命名/目录、导出 UI/服务结构；与上述 M4A 默认和最近删除一起按阶段实现。功能先完成再逐项复查其 Apache/MIT/SenseVoice 许可证，避免把 ASR 权重带入未使用构建。

## 离线转写值得复用的部分

当前实现为主 APK 内嵌 sherpa-onnx 1.13.8 原生运行时 + SenseVoiceSmall INT8（2024-07-17）+ Silero VAD。主应用当前 ASR 代码路径在设备上完成推理，联网用于按需下载模型；历史上存在的独立 engine APK 和云上传方案不应跟着移植。支持 auto/zh/en/yue/ja/ko，输入统一为 16 kHz 单声道，VAD 切成最长约 25 秒语音片段。支持的是片段时间定位，不是字级强制对齐。

- `asr/model/`：模型目录、断点下载、压缩包及解压文件校验、限额与路径检查、staging 安装、READY 状态。模型不塞进 APK。
- `TranscriptionScheduler/Worker`：WorkManager 排队；全局锁限制推理并发；录音优先、用户暂停、温控等待/节流。
- `asr/transcription/`：每条录音单独 JSON、AtomicFile 写入、损坏隔离、部分结果检查点、失败后恢复及删除联动。
- `SegmentLookup`、`PlaybackControl`：播放进度与段落高亮、点击跳转，已有相应 JVM/设备测试源文件（本次未运行这些测试）。

模型压缩包约 163.0 MB，VAD 约 0.64 MB，解压后的主模型约 239.2 MB；APK 还会增加 native runtime。fork 仅打包 arm64-v8a。低端 Redmi 10 上的速度、峰值内存、长录音耗电和发热尚无本次实测，不能把仓库演示当作此设备可用性结论。国内网络建议优先保留离线模型导入，再配置可信下载渠道与同一文件校验，避免把第三方代理写死。

许可证需分别保留：应用和 sherpa-onnx 为 Apache-2.0，ONNX Runtime / Silero 包含 MIT，SenseVoice 权重按 FunASR Model Open Source License Agreement v1.1；权重不是 Apache-2.0。详见对方 `THIRD_PARTY_NOTICES.md`，移植时应连同实际依赖的许可文本一起核对。

## 移植前应修整的具体问题

1. **打点时间与恢复**：`addMarker()` 使用 `elapsedTime * 1000L`，精度为整秒；录音时标记先放内存，停止录音并注册 MediaStore 后才保存到 SharedPreferences。应改为不含暂停时长的单调毫秒时钟，并在打点时增量持久化，验证进程退出恢复。
2. **后台播放的系统集成**：源码全局检索未发现 AudioFocus、MediaSession 或 AUDIO_BECOMING_NOISY 处理。移植时补焦点竞争、来电、耳机拔出与系统媒体控件验证；当前全进程单例不能视为进程被杀后的播放恢复方案。
3. **音频编辑范围**：降噪为 80 Hz 高通 + 噪声门，并非神经网络人声增强。`measureGateThreshold()` 仍保存并排序每块能量，长录音内存随时长增长；`fmt` chunk 读取没有小尺寸上限。移植时限制 WAV 参数、chunk 大小及总输出尺寸，覆盖损坏文件和 RIFF 4 GiB 边界。
4. **清理旧权限与设置**：当前 manifest 仍有 `REQUEST_INSTALL_PACKAGES`、`usesCleartextTraffic=true` 和通话权限。独立离线转写版本仅需模型下载时应去掉不再使用的安装 APK 能力、明文网络和系统通话分支。
5. **不能直接照文档判定实现状态**：`docs/ASR_ARCHITECTURE.md` 还写“模型 hash 未填”，但当前 `ModelCatalog.kt` 已填好 archive、model、tokens、VAD 的摘要与大小；`validateManifest()` 可使用独立下载项补全 VAD 大小。这段文档已滞后。摘要来源完整性和实际下载仍需发布前独立验证。
6. **构建与发布沿用当前工程**：不采用其以 Git 提交数生成版本号、缺签名时退回 debug key 的方式；继续显式递增 versionCode 和缺 key 就拒绝 release。generatebp、旧 engine 项目、CI 脚本与不相关语言资源不应整体搬入。

## 建议开发批次与验收

1. 打点 + 精简播放器 + 命名/目录 + 导出：验证暂停后时间点、通知栏打点、后台/锁屏播放、拖动/倍速/循环、删除与导出，以及 release/debug/系统版共存。
2. 编辑工具：另存副本，不覆盖原录音；验证 WAV/AAC 边界、长文件、裁剪后标记位移、增益削波及取消/失败清理。
3. ASR：先本地模型导入和完整性验证，再接 WorkManager 与结果页；验证无网、空间不足、中断恢复、录音抢占、进程退出、过热等待和中文/粤语/英文样本；在测试 Redmi 10 实测后决定默认开关及线程数。

建议第一轮吸收“打点 + 播放器 + 命名/目录 + 导出”，离线转写作为独立里程碑。当前提交仅准备开发基线，没有提前合入这些功能。
