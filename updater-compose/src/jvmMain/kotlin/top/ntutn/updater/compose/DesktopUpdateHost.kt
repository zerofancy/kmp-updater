package top.ntutn.updater.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import top.ntutn.updater.LinuxDebInstallOptions
import top.ntutn.updater.LinuxDebInstallResult
import top.ntutn.updater.TargetDetection
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.detectUpdateTarget
import top.ntutn.updater.exitLinuxDebOldProcess
import top.ntutn.updater.requestLinuxDebUpdateInstall
import java.awt.Desktop
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Desktop Compose update host. Keep mounted across foreground changes so system elevation prompts
 * (which briefly unfocus the app window) do not cancel an active installation.
 *
 * When a Linux `.deb` download completes, provides direct `pkexec` + `apt-get` installation with
 * automatic fallback to saving into the Downloads folder, and defaults [onExitAfterInstall] to
 * exiting the old process via [exitLinuxDebOldProcess]. Other platforms and package types delegate
 * to the standard [UpdateHost] and optional [completedAction].
 */
@Composable
public fun DesktopUpdateHost(
    controller: UpdateController,
    foreground: Boolean,
    strings: UpdateStrings = UpdateStrings.Chinese,
    downloadStrings: DownloadStrings = DownloadStrings.Chinese,
    installStrings: DesktopInstallStrings = DesktopInstallStrings.Chinese,
    linuxDebInstallOptions: LinuxDebInstallOptions = LinuxDebInstallOptions(),
    completedAction: CompletedDownloadAction? = null,
    onExitAfterInstall: () -> Unit = { exitLinuxDebOldProcess() },
) {
    val state by controller.state.collectAsState()
    val available = state as? UpdateUiState.Available
    val downloader = controller.downloader
    if (downloader == null || available == null) {
        if (foreground) UpdateHost(controller, strings)
        return
    }

    val download by controller.downloadState.collectAsState()
    val completed = download as? UpdateDownloadState.Completed
    val release = available.release
    if (completed == null || release.target.os != UpdateOs.Linux || release.packageType != "deb") {
        if (foreground) UpdateHost(controller, strings, downloadStrings, completedAction)
        return
    }

    key(controller, downloader, release, completed.file) {
        val scope = rememberCoroutineScope()
        val installState = remember(scope, downloader, completed.file, linuxDebInstallOptions) {
            DesktopDebInstallCoordinator(
                scope = scope,
                install = { requestLinuxDebUpdateInstall(downloader, completed.file, linuxDebInstallOptions) },
                openDirectory = ::openDesktopDirectory,
            )
        }
        // Keep the coordinator mounted when foreground is false so Polkit focus loss never cancels installation.
        if (foreground) {
            when (val result = installState.result) {
                is LinuxDebInstallResult.Installed -> {
                    AlertDialog(
                        modifier = Modifier.onPreviewKeyEvent {
                            if (it.key == Key.Escape && it.type == KeyEventType.KeyUp) {
                                controller.dismiss()
                                true
                            } else false
                        },
                        onDismissRequest = controller::dismiss,
                        title = { Text(installStrings.installedTitle) },
                        text = { Text(installStrings.installedMessage(result.packageName, result.installedVersion)) },
                        confirmButton = {
                            TextButton(onClick = onExitAfterInstall) { Text(installStrings.exitApp) }
                        },
                        dismissButton = {
                            TextButton(onClick = controller::dismiss) { Text(installStrings.exitLater) }
                        },
                    )
                }
                is LinuxDebInstallResult.SavedToDownloads -> {
                    val completion = DownloadCompletion(
                        label = if (installState.openingFolder) downloadStrings.actionRunning else installStrings.openDownloadsFolder,
                        enabled = !installState.openingFolder,
                        onClick = { installState.openSavedFolder(File(result.savedPath).parentFile) },
                        details = {
                            Text(installStrings.fallbackReason(result.reason))
                            Text(installStrings.savedToDownloads, style = MaterialTheme.typography.bodySmall)
                            SelectionContainer { Text(result.savedPath) }
                            if (installState.openFolderFailed) {
                                Text(installStrings.openFolderFailed, color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissible = true,
                        dismissLabel = downloadStrings.done,
                    )
                    DownloadDialog(controller, available, completed, strings, downloadStrings, completion)
                }
                else -> {
                    val installing = installState.installing
                    val completion = DownloadCompletion(
                        label = if (installing) installStrings.installing else installStrings.install,
                        enabled = !installing && !completed.actionRunning,
                        onClick = installState::startInstall,
                        details = {
                            when {
                                installing -> {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text(installStrings.installingHint, style = MaterialTheme.typography.bodySmall)
                                }
                                result == LinuxDebInstallResult.Cancelled -> Text(installStrings.cancelled)
                                result is LinuxDebInstallResult.Failed -> {
                                    Text(
                                        installStrings.error(result.reason, result.exitCode),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        },
                        dismissible = !installing,
                        dismissLabel = downloadStrings.done,
                    )
                    DownloadDialog(controller, available, completed, strings, downloadStrings, completion)
                }
            }
        }
    }
}

internal class DesktopDebInstallCoordinator(
    private val scope: CoroutineScope,
    private val install: suspend () -> LinuxDebInstallResult,
    private val openDirectory: suspend (File) -> Boolean,
) {
    var installing by mutableStateOf(false)
        private set
    var result by mutableStateOf<LinuxDebInstallResult?>(null)
        private set
    var openingFolder by mutableStateOf(false)
        private set
    var openFolderFailed by mutableStateOf(false)
        private set

    fun startInstall() {
        if (installing || !scope.isActive) return
        installing = true
        result = null
        openFolderFailed = false
        scope.launch {
            try {
                result = install()
            } finally {
                installing = false
            }
        }
    }

    fun openSavedFolder(directory: File?) {
        if (openingFolder || !scope.isActive) return
        if (directory == null) {
            openFolderFailed = true
            return
        }
        openingFolder = true
        openFolderFailed = false
        scope.launch {
            try {
                openFolderFailed = !openDirectory(directory)
            } catch (_: Exception) {
                openFolderFailed = true
            } finally {
                openingFolder = false
            }
        }
    }
}

internal suspend fun openDesktopDirectory(directory: File): Boolean = runInterruptible(Dispatchers.IO) {
    if (!directory.isDirectory) return@runInterruptible false
    val openedByAwt = runCatching {
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) false
        else {
            Desktop.getDesktop().open(directory)
            true
        }
    }.getOrDefault(false)
    if (openedByAwt) return@runInterruptible true

    val command = when ((detectUpdateTarget() as? TargetDetection.Supported)?.target?.os) {
        UpdateOs.Linux -> "xdg-open"
        UpdateOs.MacOS -> "/usr/bin/open"
        else -> null
    } ?: return@runInterruptible false

    runCatching {
        val process = ProcessBuilder(command, directory.absolutePath)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroy()
        }
    }.getOrDefault(false)
}
