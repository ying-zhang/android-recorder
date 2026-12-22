<!-- SPDX-License-Identifier: Apache-2.0 -->
# 构建与验证（2026-12-21）

> 当前修复及 release 安装结果见 [确认问题修复记录](../../../docs/confirmed-fixes-2026-12-22.md)。下方 19 项等数量是历史结果，不是当前总数。

> 本页为 12 月 21 日的历史构建/设备记录。12 月 22 日界面、设置、自选目录和立体声修改的验证见 [要求落实记录](UI-REQUIREMENTS-2026-12-22.md)：19 项测试、debug 构建和 lint 通过。随后已构建 release，保留数据覆盖安装到 Redmi 10（Android 16），APK 校验与基础启动检查通过，见 [最新安装记录](../../../docs/release-install-2026-12-22.md)。下方截图/实测描述不代表最新构建。

当前版本：versionCode 2 / versionName 1.2-cn.2；应用名“录音”。release 包名为 `cn.ying.Recorder`，debug 为 `cn.ying.Recorder.debug`。

## 构建环境

JDK 21、Gradle 9.8.2、AGP 9.4.0、SDK 37，targetSdk 36 / minSdk 31。使用单 worker、768 MB Gradle JVM、进程内 Kotlin 编译器以适应本机内存限制。release 构建完成 R8 与 lintVitalRelease。

release 继续复用日历/时钟签名。证书 SHA-256：`d6f7bd1dbba5e377a122a39d265ede6bcbdd77a649cdddbf31469d51cf9db2ef`。私钥与配置未提交。远程 CI 和 Soong 整机编译未验证。

## 界面与设备验证

- Redmi 10 / Android 16 / 三键导航实测：首页录音按钮完整位于导航栏上方；录音页暂停、停止按钮大小相同并居中分布，间距加宽且使用不同背景色。
- 首页月份标题现在单独显示在卡片上方，不属于任何一条录音卡片。首页和回收站共用带描边卡片样式，回收站用麦克风图标，并保留直接“恢复”和“彻底删除”按钮。
- 列表右上菜单顺序为“设置”“回收站”“删除所有”。
- 导出使用 `ACTION_CREATE_DOCUMENT` 文件保存对话框，复制 M4A 字节到用户选择的文档 URI。MediaStore 列表排除 Downloads 路径，避免旧版本导出副本重复显示。
- 播放页移除“屏幕常亮”开关；MediaPlayer 使用 partial wake lock，播放前台服务与 MediaSession 负责息屏播放和系统媒体控制。循环开关单独占一行并在边框卡片内对齐。
- release 已重新安装于测试设备。此前安装的 debug 包已卸载；系统预装包 `org.lineageos.recorder` 对当前用户卸载。

未覆盖的端到端项目包括：保存对话框选定实际文件夹后检查新文件内容、播放器息屏长时间播放、最近删除恢复/永久删除完整操作。设备为 user build 且 `ro.debuggable=0`，无法 root；预装 APK 仍保留在 `/product` 系统镜像中，OTA 或恢复出厂后可能重新出现。

release/debug APK 副本与 SHA-256 记录于外层 `dist/Recorder-CN-*`。本次未提交或推送代码。
