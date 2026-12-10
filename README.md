# KMP Updater

面向 Compose Multiplatform 的应用更新 SDK：查询最新版本、提示用户，支持应用内下载和系统浏览器下载。
支持 Android（minSdk 24）及 JVM 桌面的 Linux、Windows、macOS；架构为 ARM64 / X86_64。
版本按正数 Long `versionCode` 比较，`versionName` 只展示，不解析 SemVer。

## 模块与依赖

- `updater` / `com.github.zerofancy.kmp-updater:kmp-updater:v0.5.0`：提供更新检测、流式下载、文件校验及 Android / Linux DEB 安装 API。
- `updater-compose` / `com.github.zerofancy.kmp-updater:kmp-updater-compose:v0.5.0`：可选 Material 3 提示与状态控制器，传递依赖核心。
- `sample-shared`、`sample-android`、`sample-desktop`：可配置的 Android / 桌面示例。

在宿主的 `settings.gradle.kts` 添加 JitPack 仓库：

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.zerofancy.kmp-updater") }
        }
    }
}
```

JitPack 版本包含标签的 `v` 前缀，使用上述各库坐标以保留 KMP 平台变体。
也可从源码执行 `publishToMavenLocal`，以 `io.github.zerofancy:kmp-updater[-compose]:0.5.0`
坐标配合 `mavenLocal()` 消费。[GitHub Releases](https://github.com/zerofancy/kmp-updater/releases)
同时提供 0.5.0 的离线 Maven 仓库 ZIP，解压后可添加 `maven { url = uri("/path/to/kmp-updater-0.5.0-maven") }`。
源码构建需要 JDK 21、Android SDK 37；
库 JVM 字节码目标为 11，桌面示例使用 JDK 21 打包。Compose Multiplatform 1.12.1、Material 3 1.9.0、
Kotlin 2.4.20 为本版验证基线，版本集中在 `gradle/libs.versions.toml`。

## 最小接入

```kotlin
commonMain.dependencies {
    implementation("com.github.zerofancy.kmp-updater:kmp-updater-compose:v0.5.0")
    // 无默认 UI 时只引用 kmp-updater。
}
```

宿主必须提供服务端软件内部名、本地版本、安装包类型及目标。服务地址可配置，遵循
[updater-server 更新 API](../updater-server/docs/update-api.html)，例如 `https://zp.ntutn.top`。

```kotlin
val detection = detectUpdateTarget()
val target = when (detection) {
    is TargetDetection.Supported -> detection.target
    TargetDetection.UnsupportedPlatform -> return // 宿主显示不支持，或显式配置受支持目标。
}
val config = UpdaterConfig(
    baseUrl = "https://zp.ntutn.top",
    software = "your-software",       // 替换为实际服务端标识
    currentVersion = UpdateVersion(100, "1.0.0"),
    target = target,
    packageType = "apk",             // 从构建 / 安装变体传入，桌面可能为 appimage / dmg / msi 等。
)
val checker = createUpdateChecker(config)
try {
    when (val result = checker.check()) {
        is UpdateCheckResult.Available -> showYourUpdateUi(result.release)
        is UpdateCheckResult.UpToDate -> showYourNoUpdateUi()
        UpdateCheckResult.NoMatchingPackage -> showYourNoPackageUi()
        is UpdateCheckResult.Failed -> handleError(result.error)
    }
} finally {
    checker.close()
}
```

这些 `showYour…` / `handleError` 为宿主自己的函数。查询只发 software、os、arch、packageType，
每次精确匹配一个序列；不会换包类型、跨架构求最高版本或自动降级。当前服务无通道、最低系统、
强制更新、签名兼容性字段，发布方应保证所选序列适合当前安装来源。
自动架构探测反映运行进程；Rosetta / Windows ARM 上的 x64 JVM 默认沿用进程架构，宿主可覆盖。
32 位 Android / ARMv7 / x86 不支持，不会发宽查询。

## Compose 提示

平台入口创建浏览器适配器：Android 使用 `createAndroidBrowserOpener(context)`，
桌面使用 `createDesktopBrowserOpener()`，再传给公共 UI。

```kotlin
@Composable
fun Updates(config: UpdaterConfig, browserOpener: BrowserOpener, foreground: Boolean) {
    val checker = remember(config) { createUpdateChecker(config) }
    DisposableEffect(checker) { onDispose { checker.close() } }
    val controller = rememberUpdateController(checker, browserOpener)
    val state by controller.state.collectAsState()

    Button(
        onClick = { controller.check(CheckTrigger.Manual) },
        enabled = state !is UpdateUiState.Checking,
    ) { Text("检查更新") }
    if (foreground) UpdateHost(controller, strings = UpdateStrings.Chinese)

    // 可选：宿主决定何时执行一次启动检测，不在重组中直接调用 check。
    // LaunchedEffect(controller) { controller.check(CheckTrigger.Silent) }
}
```

`UpdateHost` 应放在宿主 `MaterialTheme` 下，仅在前台挂载，后台结果会保留到恢复前台。
Android 示例按 Activity onStart/onStop 控制，桌面示例按当前 JVM 活跃窗口及其 owner 控制。
浏览器适配器、checker 保持稳定引用；更换配置或适配器会释放旧控制器、取消旧任务。
控制器操作须在 UI 线程调用；`dispose()` 不会关闭宿主拥有的 checker。

手动检测显示进度、无更新 / 失败反馈；静默检测只在有更新时弹窗。
重复检测合并；Silent 在途遇到 Manual 时提升反馈；关闭不持久忽略该版本。
`lastResult: StateFlow` 保留结果供诊断。浏览器接受请求后产生一次
`events` 的 `BrowserDispatched` 事件，单一消费者收集；它不表示下载或安装完成。

文案可用 `UpdateStrings.English` 或 `UpdateStrings.Chinese.copy(...)` 自定义。
说明优先使用纯文本，Markdown 仅原样展示；不执行 HTML、不自动激活说明内链接。
浏览器失败会保留更新弹窗，提供重试与可选择复制的地址。

## 应用内下载

下载器与检查器独立创建。Android 下载使用应用内部更新目录，不需要存储或安装权限；
桌面由宿主指定可写根目录，SDK 只管理其中自己的子目录。

```kotlin
// androidMain：只保留 applicationContext。
val downloader = createAndroidUpdateDownloader(context)
// jvmMain：选择适合当前安装方式的目录。
val downloader = createDesktopUpdateDownloader(java.io.File(updateDirectory))
```

仅引用核心的宿主可直接下载检查结果中的 `UpdateRelease`：

```kotlin
when (val result = downloader.download(release) { progress ->
    // downloadedBytes / totalBytes；后者可为 null。回调不保证在 UI 线程。
    showProgress(progress)
}) {
    is DownloadResult.Completed -> useLocalFile(result.file)
    is DownloadResult.Failed -> showDownloadError(result.error)
}
```

Compose 使用新的下载重载；旧的两参数 `rememberUpdateController` 仍是浏览器模式。

```kotlin
val controller = rememberUpdateController(checker, browserOpener, downloader)
if (foreground) {
    UpdateHost(
        controller = controller,
        strings = UpdateStrings.Chinese,
        downloadStrings = DownloadStrings.Chinese,
        // 可选：完成操作由宿主提供；返回 false 时展示交接失败。
        // completedAction = CompletedDownloadAction("打开下载目录") { file -> ... },
    )
}
```

`downloadState` 独立暴露 Idle、Downloading、Cancelling、Finalizing、Completed、Failed；
原 `UpdateUiState` 不增加分支。`startDownload()`、`cancelDownload()`、`retryDownload()`
对应下载、取消和从头重试。Completed 保留 `DownloadedFile`，含绝对路径、文件名、实际大小及
`exists()`；完成操作前重新确认文件存在。取消传播 `CancellationException`，不作为失败反馈。

下载使用固定大小缓冲区写盘，网络读取结束、关闭文件、核对字节数并重命名后才报告成功。
总大小未知时显示已下载字节数与不确定进度。默认上限 4 GiB，可用 `DownloadOptions.maxBytes`
调整；连接超时 15 秒、读空闲超时 60 秒，没有查询的 10 秒总时限。下载不自动重试；429 重试入口遵守
Retry-After 冷却。最多手动跟随 5 次安全 HTTP(S) 重定向，不允许 HTTPS 降级。
HTML / JSON 下载页面会失败并保留浏览器回退。

`UpdateRelease.checksum` 携带服务端声明的 SHA-256 或 SHA-512 摘要。
下载器边写盘边计算摘要，匹配后才会发布完成文件。摘要不符返回 `DownloadErrorKind.ChecksumMismatch`，
清理临时文件。旧发布没有 checksum 时继续下载；声明不完整、格式无效或算法不支持时，
查询返回 `UpdateErrorKind.InvalidResponse`。Android 系统在安装时还会检查 APK 签名兼容性。

每个下载器只运行一个下载，直接并发调用返回 Busy。取消 / 失败清理临时文件，完成文件不会随
关闭弹窗删除。`delete(file)` 只接受该下载器创建的文件；下次初始化清理残留临时文件和超过
7 天的 SDK 完成文件，保留期可配置。长期保留的文件应由宿主复制到自己的目录。

检查器、下载器和注入客户端均由创建者管理。离开组合会取消 remember 控制器的任务；仅因
前后台切换卸载 `UpdateHost` 不取消任务，但不保证系统后台保活。跨 Android 旋转保留状态时，
由宿主 ViewModel 持有控制器及 scope。确定性释放时先 `downloader.close()`，再在协程中
`downloader.awaitIdle()` 等待任务及文件清理完成，最后关闭宿主注入的客户端，不阻塞主线程。

## Android APK 安装

宿主可以把下载器交付的、同应用 ID 且版本更高的完整单 APK 交给 Android。
启用安装的宿主在 Android Manifest 中声明权限，SDK 会合并私有 FileProvider 和安装结果 Receiver。

```xml
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
<!-- Android 12+ 免确认更新的条件之一，并非静默安装开关；仍由系统判定。 -->
<uses-permission android:name="android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION" />
```

Compose 宿主在 Android 源集使用 `AndroidUpdateHost`。保持入口在组合中，通过 Activity 的
`onResume` / `onPause` 更新 `foreground`。用户在下载完成后点击「安装更新」。

```kotlin
val controller = rememberUpdateController(checker, browserOpener, downloader)
AndroidUpdateHost(
    controller = controller,
    activity = activity,
    foreground = foreground,
)
```

自定义界面可从当前前台 Activity 的用户操作调用
`requestAndroidUpdateInstall(activity, file)`，其中 `file` 来自 Android 下载器的
`DownloadResult.Completed`。API 26 起收到 `AndroidInstallResult.PermissionRequired` 时，
在用户点击设置按钮后从主线程调用 `openAndroidInstallPermissionSettings(activity)`。
返回前台后让用户再次点击安装，SDK 会重新读取授权。API 24–25 由系统处理全局未知来源设置。

`AndroidInstallResult.Dispatched` 仅表示请求已提交，不代表安装成功。
Android 12（API 31）及以上把完整 APK 写入 `PackageInstaller.Session` 并请求免确认自更新；
是否免确认由系统决定，需满足权限、目标 SDK 等
[Android 官方条件](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams#setRequireUserAction(int))。
不满足条件时仍会要求系统确认。包名、版本预检保留，签名最终由 Android 校验。

`AndroidUpdateHost` 在前台显示持久化的安装状态；需要确认时点击「继续安装」打开系统界面，
失败或取消后可重试。关闭成功 / 失败提示会持久化确认，重启或旋转后不会重复弹出同一结果；
失败后来恢复为成功时仍会提示新结果。关闭待处理提示后，可从下载完成页点击「查看安装状态」重新打开。
等待系统结果时提供「取消安装」，用于退出卡住的 Session，而不是用固定超时误判仍在进行的安装。
后台只保存状态，不主动启动界面。应保持 Host 挂载，以便重启后恢复结果。

只用核心库的宿主在前台收集 `observeAndroidUpdateInstallStatus(context)`；它在 IO 上读取状态，
仅在待处理时轮询，终态 / 无记录时等待 SDK 状态变化，返回前台后重新收集以核对系统状态。
也可在 IO 线程调用只读的 `getAndroidUpdateInstallStatus(context)`；该函数不会放弃 Session 或写盘。
在 `UserActionRequired` / `Confirming` 时从前台用户操作调用挂起函数 `continueAndroidUpdateInstall(activity)`。
进程重建后首次继续操作会尝试重新提交原 Session 以重新获得系统确认 Intent；观察到待确认后再次继续。
恢复失败会放弃旧 Session 并报告失败，允许重新发起安装；若系统没有回调，可调用挂起函数
`cancelAndroidUpdateInstall(context, sessionId)` 显式取消。若 Android 拒绝取消，则保留待处理状态，避免并发安装。
关闭终态提示时调用挂起函数 `acknowledgeAndroidUpdateInstallStatus(context, status)`；
它只确认对应 Session 的当前终态，不会隐藏新 Session 或后续恢复的成功结果。
状态含 `sessionId`、目标 `versionCode`、`acknowledged` 和可空的 `platformStatus`，后者保留 Android 的状态码。
成功回调丢失时，通过实际已安装版本恢复成功状态。每次仅允许一个 SDK 安装 Session；所有入口应在同一进程使用。

Android 12 以下仍用 APK Intent，用户在系统界面确认；此路径不提供 Session 结果，
交接后保护原 APK 24 小时，避免系统异步读取时文件消失。
Session 路径在提交前已复制 APK，不需要额外保护原文件；准备失败或取消会放弃未提交的 Session。
[Android 安装 spec](docs/specs/android-apk-install.html)。

## Linux DEB 安装

JVM 桌面宿主在 Debian / Ubuntu 及其衍生发行版上，可以把桌面下载器交付的 `.deb` 交给系统安装流程。

Compose 桌面宿主在 `jvmMain` 使用 `DesktopUpdateHost`（保持挂载，窗口因系统认证框暂时失焦时不取消安装）：

```kotlin
val controller = rememberUpdateController(checker, browserOpener, downloader)
DesktopUpdateHost(
    controller = controller,
    foreground = foreground,
    // 默认提供退出旧进程实现（exitLinuxDebOldProcess()），宿主可按需覆盖。
    onExitAfterInstall = ::exitApplication,
)
```

自定义界面可直接调用 `requestLinuxDebUpdateInstall(downloader, file, options)`：
- 预检仅核对 SDK 下载文件归属与完整性、`.deb` 归档有效性及系统架构兼容；不检查包名归属或比较本机已装版本。
- 主路径使用 `pkexec /usr/bin/env DEBIAN_FRONTEND=noninteractive /usr/bin/apt-get install -y ... -- <path>`（root 环境跳过 `pkexec`），明确返回 `Installed`、`Cancelled`（用户取消认证）或分类失败（认证拒绝、包管理器锁占用、安装失败等）。已提交的系统安装进程不会被强杀。
- 当平台不是 Linux、缺少 Debian 安装工具或缺少图形提权认证代理时，自动将 `.deb` 原子无覆盖保存到用户下载目录（按 `options.fallbackDownloadsDirectory` → `XDG_DOWNLOAD_DIR` → `~/Downloads` 解析），返回 `SavedToDownloads` 并在 UI 提供「打开下载目录」。
- 安装成功后由 `exitLinuxDebOldProcess()` 提供默认退出旧进程实现（`exitProcess(0)`），宿主可覆盖。
[Linux DEB 安装 spec](docs/specs/linux-deb-install.html)。

## 网络、URL 与生命周期

默认只允许 HTTPS。`baseUrl` 是 origin，可带端口及根 `/`，不支持子路径、凭据、查询或片段。
开发环境需要显式 `allowInsecureHttp = true`，浏览器工厂也需设置相同选项。
Android 宿主还需允许测试地址的明文流量；示例仅 Debug manifest 启用，库不替宿主打开明文策略。
INTERNET 权限由核心 manifest 合并。下载 URL 可使用外部存储域名，scheme 仅 HTTP(S)。

总查询超时默认 10 秒，可传正有限 `kotlin.time.Duration`。查询不自动重试或跟随重定向；
响应读取上限 256 KiB。未知字段兼容，但版本、目标、数组和关键字段严格校验。
404 / NO_MATCHING_PACKAGE 独立返回，不误报“已是最新版”；其他失败由 `UpdateError.kind`
分类，并保留 HTTP status、服务错误码；429 的 Retry-After 保留在 retryAt 中，控制器遵守冷却。
取消传播 CancellationException；close 可重复调用，并取消该 checker 的在途请求。

可通过 `createUpdateChecker(config, client)` 注入 HttpClient；其生命周期由宿主管理。
注入客户端必须关闭自动重定向、重试，并且不要安装面向该公开端点的 Cookie 或认证插件。
下载器注入客户端也遵守上述约定，应与业务认证客户端分开创建。
SDK 不持久缓存检查结果、定时检测或收集遥测。完整下载 URL 可能含签名，宿主日志应避免输出。

浏览器模式不验证页面、文件内容或安装结果。Android 交给 ACTION_VIEW；
桌面优先 Desktop.browse，Linux / macOS 明确失败时回退到 xdg-open / open。
命令使用参数数组且有超时，默认 URL 关联可能启动浏览器或已注册的链接处理应用。

## 构建、示例与验证

```bash
./gradlew :updater:jvmTest :updater:testAndroidHostTest \
  :updater-compose:jvmTest :updater-compose:testAndroidHostTest
./gradlew :sample-android:assembleDebug :sample-desktop:createDistributable
./gradlew :updater:publishToMavenLocal :updater-compose:publishToMavenLocal
# 真正通过 Maven 坐标消费两个库；仅此模式启用 mavenLocal()。
./gradlew -PusePublishedUpdater=true :sample-android:assembleDebug :sample-desktop:classes
```

配置 Android SDK：设置 ANDROID_HOME 或忽略的 local.properties 中的 sdk.dir。
Windows 使用 gradlew.bat。Linux 打包产物在
`sample-desktop/build/compose/binaries/main/app/KmpUpdaterSample/bin/KmpUpdaterSample`。

本地真实服务联调需要相邻 `updater-server` 仓库：

```bash
# 单独终端：临时数据库，仅监听 127.0.0.1:18082；不修改生产发布记录。
./scripts/run-server-fixture.sh /path/to/updater-server
# 另一终端：已连接 Android 设备，打开屏幕，允许系统首次测试 / 浏览器启动确认。
adb reverse tcp:18082 tcp:18082
./gradlew :sample-android:connectedDebugAndroidTest
# Linux 示例：应用配置 → 检查更新 → 下载更新
UPDATER_SAMPLE_URL=http://127.0.0.1:18082 ./gradlew :sample-desktop:run
# 真实 HTTP + 文件系统：成功文件内容、HTML 拒绝、重定向、取消清理和重试。
./gradlew :sample-desktop:verifyInAppDownload
# Linux 实际 xdg-open 回退路径验证：需要 DISPLAY 与默认浏览器。
./gradlew :sample-desktop:verifyLinuxBrowserFallback
```

fixture 为 sdk-demo 发布 versionCode=10，支持 Android / 桌面目标的测试包。
本地 1 可见更新，10 相等，11 高于服务；zip 无匹配；sdk-missing 不存在。
sdk-demo 为 1 MiB 确定性二进制，sdk-known 提供已知长度，sdk-slow 为 4 MiB 慢速未知长度流；
sdk-html、sdk-failed、sdk-redirect 分别验证 HTML 页面、HTTP 错误和重定向。
这些合成文件用于验证下载。示例可取消勾选“应用内下载”验证原浏览器模式。
fixture 用 Gradle init 脚本添加临时构建源，不修改服务端源码，停止后留下可删除的临时数据库。

验证真实覆盖安装时，使用同一签名构建示例的两个版本并保存各自的 APK。

```bash
apk_dir="$(mktemp -d)"
./gradlew :sample-android:assembleDebug
cp sample-android/build/outputs/apk/debug/sample-android-debug.apk "$apk_dir/base.apk"
./gradlew -PsampleVersionCode=8 :sample-android:assembleDebug
cp sample-android/build/outputs/apk/debug/sample-android-debug.apk "$apk_dir/update.apk"
KMP_UPDATER_FIXTURE_APK="$apk_dir/update.apk" KMP_UPDATER_FIXTURE_APK_VERSION_CODE=8 \
  ./scripts/run-server-fixture.sh /path/to/updater-server
```

fixture 运行后，在测试设备上先安装 `base.apk`，再运行 `adb reverse tcp:18082 tcp:18082`，
用下面的命令启动示例。点击「应用配置」「检查更新」「下载更新」「安装更新」，按 Android
提示授权并确认。重新启动后检查已装 `versionCode` 为 8。

```bash
adb shell am start -n top.ntutn.updater.sample/.MainActivity \
  --es baseUrl http://127.0.0.1:18082 --es software sdk-apk
adb shell dumpsys package top.ntutn.updater.sample
```

[应用内下载方案](docs/specs/v0.2-in-app-download.html)、[初版 Spec](docs/specs/v0.1-browser-update.html)。验证报告、截图和测试汇总仅本地保留于
`docs/verification/`，由 Git 忽略；复现命令与测试源码正常入库。

## 发布

库通过 [JitPack](https://jitpack.io/#zerofancy/kmp-updater/v0.5.0) 分发，未发布 Maven Central。
`jitpack.yml` 配置 JDK 21、安装 Android SDK 37，只发布两个库的六个 Android / JVM / KMP 模块。
JitPack 构建会设置 POM 与 Gradle Module Metadata 的平台引用和传递依赖，并额外提供无分类名的
源码 ZIP，避开服务端改写源码 JAR 链接的问题；标准源码 JAR 也会保留。普通源码构建仍使用
`io.github.zerofancy`。更新版本并完成测试后，先推送提交，以提交号触发 JitPack 验证，
再创建新的 `v版本` 标签并验证该标签的构建与 Android / JVM 消费；不要移动已发布标签。

需要离线 Maven 仓库 ZIP 时，可另外打包并附到 GitHub Release：

```bash
./gradlew :updater:publishToMavenLocal :updater-compose:publishToMavenLocal
python3 scripts/package-maven-release.py 0.5.0
```

打包脚本会检查模块元数据、同版本依赖与共享下载源码，产物为
`build/releases/kmp-updater-0.5.0-maven.zip` 和对应 `.zip.sha256`。
用解压目录单独验证消费者后，将上述两个文件附到对应 GitHub Release。

## 来源与许可证

基于 [Kotlin 官方库模板](https://github.com/Kotlin/multiplatform-library-template)
的 `226096493bde3c37595a968759ae2cf2c7618139` 创建。
本项目新增代码采用 [MIT License](LICENSE)。模板保留部分的原始 Apache-2.0
许可与来源见 [NOTICE](NOTICE)、[UPSTREAM-LICENSE.txt](UPSTREAM-LICENSE.txt)。
