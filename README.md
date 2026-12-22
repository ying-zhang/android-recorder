<!-- SPDX-License-Identifier: Apache-2.0 -->
# Recorder 国内开发版

基于 [LineageOS Recorder](https://github.com/LineageOS/android_packages_apps_Recorder)，本地 fork 为 [ying-zhang/android-recorder](https://github.com/ying-zhang/android-recorder)。初始提交 `28c19e7e57839cb28c924b2bea9f34846966e6ca`。源码及原有版权声明保留，许可见 `LICENSES/Apache-2.0.txt`。

应用显示名称：**录音**。

## 安装标识

| 构建 | applicationId | versionName |
| --- | --- | --- |
| release | `cn.ying.Recorder` | `1.2-cn.2` |
| debug | `cn.ying.Recorder.debug` | `1.2-cn.2` |

大小写按当前约定保留。源码 namespace 和类名仍为 `org.lineageos.recorder`，与同仓库的日历、时钟处理方式一致。桌面长按“录音列表”快捷方式按变体分别指向新包名。

新包与系统录音机、debug 版可以共存。设置不迁移；上游列表按 MediaStore 的 `OWNER_PACKAGE_NAME` 过滤，因此不会自动列出系统录音机创建的文件。现有系统录音文件不会被删除。

## 构建

使用 JDK 21、Android SDK platform 37、Gradle 9.8.2、AGP 9.4.0（与时钟一致，AGP 内置 Kotlin）；minSdk 31，targetSdk 36。`local.properties` 配置本机 `sdk.dir`，不要提交。

在本目录运行：

```sh
./gradlew :app:assembleRelease :app:assembleDebug
```

产物在 `app/build/outputs/apk/{release,debug}/`。本仓库环境的副本在 `../../dist/Recorder-CN-{release,debug}.apk`。本次为同版本本地覆盖测试；对外发布时应递增 `versionCode`。

独立构建不再加载只为整机生成 Android.bp 的 generatebp 插件；保留原始 `app/Android.bp` 与带 package 的源码 manifest，Gradle 在 build/ 下生成去掉 package 属性的副本。Soong 整机编译仍使用上游包名，未执行验证。

## Release 签名

本机复用日历、时钟现有 RSA-3072 release key（别名 `ying-release`），不生成新私钥。公开证书在 `signing/`；SHA-256：

```text
d6f7bd1dbba5e377a122a39d265ede6bcbdd77a649cdddbf31469d51cf9db2ef
```

在 LineageOS-CN 中自动加载 `../../tools/release-signing.gradle` 与仓库 `.local/signing/release.properties`。私钥与密码留在被忽略的 `.local/signing/`，继续使用同一密钥才能覆盖升级。

本目录作为独立 Git 项目克隆时，使用随附 `tools/release-signing.gradle`，默认读取本目录 `.local/signing/release.properties`。也可设置 `CN_YING_SIGNING_PROPERTIES` 指向安全提供的配置。属性需要 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`；相对 storeFile 以属性文件目录为基准。不要提交属性文件或私钥。没有签名配置时 release 明确失败；debug 不依赖 release key。

GitHub 工作流只构建 debug，不上传 release 私钥，已取消上游 generateBp 检查；修改后的远程 CI 尚未运行。

## 功能计划与验证

当前实现了列表首页、M4A/AAC 录音、暂停/继续、重点与分段标记、应用内播放、跳转/倍速/循环、后台播放与通知控制、命名模板与保存目录、分享/导出和“最近删除”恢复/永久删除。按用户要求移除了搜索入口。列表使用接近时钟的圆角填色卡片，月份标题位于卡片外；点开录音保持暂停，需点播放才开始出声。录音页保留暂停/继续和停止两枚按钮，主页录音按钮避让系统导航栏。导出使用系统“创建文档”对话框，导出副本不登记到自选目录的录音索引。播放页提供循环开关、可拖动波形与倍速状态保持；倍率从低到高排列为 0.75×、1.0×、1.5×、2.0×，仅当前倍率填色高亮，点击当前倍率保持选中。息屏续播由音频前台服务管理。

设置是带返回导航的常规页面，采用接近日历、时钟的分组列表：标题与摘要左对齐、开关统一靠右，文件名模板点击后编辑。主题仅提供浅色和深色，不再提供主题色选择；旧版“跟随系统”首次升级时转换为当时的浅/深色。位置标记功能及定位权限已移除；文件名模板提供日期时间与中文星期占位符，{yy} 为两位年份，{EEE} 固定输出周一至周日；兼容自定义模板中的 {yyyy} 四位年份。设置页不显示安全副本说明，容量与保留策略仍按下文执行。

格式为 M4A 容器 / AAC 编码，44.1 kHz；提供单声道和立体声，默认立体声；码率可选 64/128/192 kbps，默认 192 kbps，保留用户已选码率；界面分别标注“节省空间”“标准音质”“高音质”。硬件及音频源可能不支持双声道；启动失败会提示尝试单声道，不会假称已录成立体声。未提供 WAV、剪裁、降噪、转写、同步和自动通话录音。

默认文件名为 `{yyyy}{MM}{dd}_{HH}{mm}{ss}_{loc}`，先日期时间、后位置或默认名，便于按名称排序。旧版默认模板自动迁移，自定义模板与已有录音文件名保留。

默认通过 MediaStore 保存到公共 `Recordings/`，作为正式录音，不自动淘汰。可通过系统文件夹选择器授权其他目录，文件直接写入该目录，不再创建 `Recordings/<子目录>`。使用自选目录时，在 MediaStore Recordings 保留多份近期安全副本，总计最多 200,000,000 字节（200 MB），超限淘汰最旧副本；只清理仍可确认原件可读且长度一致的副本。单个文件超限或剩余空间不足时跳过副本并提示。无法确认原件完整的副本转为正式录音保护，不再自动淘汰；因此正式录音不受该缓存上限约束。列表隐藏可用原件的重复副本，系统文件管理器可查看。自选目录不可用时自动改存普通 Recordings 原件并提示。彻底删除原件也会删除关联副本，移入回收站则保留。此策略是同设备冗余，不替代异地备份。目录更改仅影响新录音，旧目录的授权与录音索引保留。旧版子目录设置不迁移，已有音频仍按原位置列出。Android 限制的目录以系统选择器允许的范围为准。

默认目录的最近删除沿用 MediaStore，通常约 30 天由系统清理。自选目录跨文件提供器没有统一回收 API，采用应用内索引隐藏，音频保留在原目录，需在回收站恢复或彻底删除，不自动宣称 30 天到期。两条路径均保留重点/分段至彻底删除。自选目录索引存在应用私有数据中；清除应用数据或卸载会丢失索引及授权，但不会删除目录内音频，可用文件管理器找回文件。

可选的“来电时自动暂停”需电话状态权限，仅暂停录音，不改系统铃声或勿扰。录音使用唤醒锁，暂停会释放唤醒锁；来电/短暂占用结束后由用户继续。已完成录制的文件在发布前记录恢复日志；保存失败保留音频与标记，下次启动重试到公共 Recordings。开始新录音不会清理待恢复文件。录制中进程被强杀、M4A 尚未完成封装的文件仍不能保证恢复。

GKUIRecorder 分析与来源见 [代码审阅](docs/GKUIRecorder-review.md)。构建及实机验证范围见 [验证记录](docs/BUILD-VALIDATION.md)。

本目录保留用户下载的独立 `.git`，未移动其历史、提交或推送。外层 LineageOS-CN 仍为单独仓库；发布本项目请以本目录 Git 状态为准。
