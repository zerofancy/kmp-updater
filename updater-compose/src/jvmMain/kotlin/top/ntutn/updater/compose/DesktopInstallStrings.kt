package top.ntutn.updater.compose

import top.ntutn.updater.LinuxDebFallbackReason
import top.ntutn.updater.LinuxDebInstallError

public data class DesktopInstallStrings(
    public val install: String = "安装更新",
    public val installing: String = "正在安装更新…",
    public val installingHint: String = "请在系统认证窗口中确认权限，安装完成前请勿强行中断。",
    public val cancelled: String = "已取消安装认证，可重新点击安装更新。",
    public val installedTitle: String = "更新已安装",
    public val installedDetail: String = "更新已安装，请退出当前应用后重新启动。",
    public val exitApp: String = "退出应用",
    public val exitLater: String = "稍后退出",
    public val savedToDownloads: String = "安装包已保存到下载目录：",
    public val openDownloadsFolder: String = "打开下载目录",
    public val openFolderFailed: String = "无法打开下载目录，请手动前往该路径安装。",
    public val fallbackUnsupportedPlatform: String = "当前系统不支持直接安装 DEB 包，已自动保存到下载目录。",
    public val fallbackInstallerUnavailable: String = "当前系统缺少 DEB 安装工具，已自动保存到下载目录。",
    public val fallbackElevationUnavailable: String = "当前环境缺少图形提权认证代理，已自动保存到下载目录。",
    public val unsupportedFile: String = "此文件不是可以安装的 DEB 更新包。",
    public val fileUnavailable: String = "下载文件已丢失或发生变化，请重新检查更新并下载。",
    public val invalidDeb: String = "无法读取此 DEB 更新包，请重新下载。",
    public val architectureMismatch: String = "此 DEB 包的系统架构与当前设备不匹配。",
    public val authorizationDenied: String = "系统提权认证未通过，请重试。",
    public val packageManagerBusy: String = "系统包管理器正被其他程序占用，请稍后重试。",
    public val installFailed: String = "系统安装未完成，请稍后重试。",
    public val fallbackSaveFailed: String = "无法将安装包保存到下载目录，请检查目录权限或磁盘空间。",
    public val busy: String = "正在处理此更新包，请稍后重试。",
) {
    public fun installedMessage(packageName: String, installedVersion: String): String =
        "$installedDetail\n$packageName ($installedVersion)"

    public companion object {
        public val Chinese: DesktopInstallStrings = DesktopInstallStrings()

        public val English: DesktopInstallStrings = DesktopInstallStrings(
            install = "Install update",
            installing = "Installing update…",
            installingHint = "Confirm permission in the system authentication dialog and wait until installation finishes.",
            cancelled = "Installation authentication was cancelled. You can try again.",
            installedTitle = "Update installed",
            installedDetail = "The update has been installed. Exit this app and relaunch to use the new version.",
            exitApp = "Exit app",
            exitLater = "Later",
            savedToDownloads = "Package saved to your Downloads folder:",
            openDownloadsFolder = "Open Downloads folder",
            openFolderFailed = "Could not open the Downloads folder. Open this path manually to install.",
            fallbackUnsupportedPlatform = "Direct DEB installation is not supported on this platform. The package was saved to Downloads.",
            fallbackInstallerUnavailable = "Required DEB installation tools are unavailable on this system. The package was saved to Downloads.",
            fallbackElevationUnavailable = "No graphical authentication agent is available. The package was saved to Downloads.",
            unsupportedFile = "This file is not an installable DEB update.",
            fileUnavailable = "The downloaded file is missing or has changed. Check for updates and download again.",
            invalidDeb = "Could not read this DEB package. Download it again.",
            architectureMismatch = "This DEB package does not match the system architecture.",
            authorizationDenied = "System authorization was denied. Try again.",
            packageManagerBusy = "The system package manager is busy. Try again in a moment.",
            installFailed = "Package installation failed. Try again later.",
            fallbackSaveFailed = "Could not save the package to your Downloads folder. Check permissions and disk space.",
            busy = "This update is already being installed. Try again in a moment.",
        )
    }
}

internal fun DesktopInstallStrings.fallbackReason(reason: LinuxDebFallbackReason): String = when (reason) {
    LinuxDebFallbackReason.UnsupportedPlatform -> fallbackUnsupportedPlatform
    LinuxDebFallbackReason.InstallerUnavailable -> fallbackInstallerUnavailable
    LinuxDebFallbackReason.ElevationUnavailable -> fallbackElevationUnavailable
}

internal fun DesktopInstallStrings.error(reason: LinuxDebInstallError, exitCode: Int? = null): String = when (reason) {
    LinuxDebInstallError.UnsupportedFile -> unsupportedFile
    LinuxDebInstallError.FileUnavailable -> fileUnavailable
    LinuxDebInstallError.InvalidDeb -> invalidDeb
    LinuxDebInstallError.ArchitectureMismatch -> architectureMismatch
    LinuxDebInstallError.AuthorizationDenied -> authorizationDenied
    LinuxDebInstallError.PackageManagerBusy -> packageManagerBusy
    LinuxDebInstallError.InstallFailed -> if (exitCode != null) "$installFailed (code $exitCode)" else installFailed
    LinuxDebInstallError.FallbackSaveFailed -> fallbackSaveFailed
    LinuxDebInstallError.Busy -> busy
}
