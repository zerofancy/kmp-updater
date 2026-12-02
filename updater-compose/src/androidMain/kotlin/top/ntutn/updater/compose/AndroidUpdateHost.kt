package top.ntutn.updater.compose

import android.app.Activity
import android.os.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.ntutn.updater.AndroidInstallResult
import top.ntutn.updater.AndroidInstallSessionState
import top.ntutn.updater.AndroidInstallSessionStatus
import top.ntutn.updater.AndroidInstallSettingsResult
import top.ntutn.updater.UpdateOs
import top.ntutn.updater.acknowledgeAndroidUpdateInstallStatus
import top.ntutn.updater.cancelAndroidUpdateInstall
import top.ntutn.updater.continueAndroidUpdateInstall
import top.ntutn.updater.observeAndroidUpdateInstallStatus
import top.ntutn.updater.openAndroidInstallPermissionSettings
import top.ntutn.updater.requestAndroidUpdateInstall
import java.io.IOException

/** Keep mounted across foreground changes. Pass whether [activity] is resumed as [foreground]. */
@Composable
public fun AndroidUpdateHost(
    controller: UpdateController,
    activity: Activity,
    foreground: Boolean,
    strings: UpdateStrings = UpdateStrings.Chinese,
    downloadStrings: DownloadStrings = DownloadStrings.Chinese,
    installStrings: AndroidInstallStrings = AndroidInstallStrings.Chinese,
) {
    var installStatus by remember(activity) { mutableStateOf<AndroidInstallSessionStatus?>(null) }
    LaunchedEffect(activity, foreground) {
        if (foreground) observeAndroidUpdateInstallStatus(activity).collect { installStatus = it }
    }
    var showSessionRequest by remember(activity) { mutableStateOf(0) }
    val feedbackVisible = AndroidInstallSessionFeedback(activity, foreground, installStatus, showSessionRequest, installStrings)
    val showDownload = foreground && !feedbackVisible
    val sessionPending = installStatus?.state?.let {
        it != AndroidInstallSessionState.Succeeded && it != AndroidInstallSessionState.Failed
    } == true
    val state by controller.state.collectAsState()
    val available = state as? UpdateUiState.Available
    if (!controller.downloadEnabled || available == null) {
        if (showDownload) UpdateHost(controller, strings)
        return
    }

    val download by controller.downloadState.collectAsState()
    val completed = download as? UpdateDownloadState.Completed
    val release = available.release
    if (completed == null || release.target.os != UpdateOs.Android || release.packageType != "apk") {
        if (showDownload) DownloadDialog(controller, available, download, strings, downloadStrings)
        return
    }

    key(controller, activity, release, completed.file) {
        // Feedback hides only the dialog, not the preparation scope or its remembered state.
        val completion = rememberAndroidInstallCompletion(
            activity, foreground, sessionPending, { showSessionRequest++ }, completed, installStrings, controller::dismiss,
        )
        if (showDownload) DownloadDialog(controller, available, completed, strings, downloadStrings, completion)
    }
}

@Composable
private fun rememberAndroidInstallCompletion(
    activity: Activity,
    foreground: Boolean,
    sessionPending: Boolean,
    showSession: () -> Unit,
    completed: UpdateDownloadState.Completed,
    strings: AndroidInstallStrings,
    dismiss: () -> Unit,
): DownloadCompletion? {
    // Retain permission and handoff feedback while the Android screen is open.
    var installResult by remember { mutableStateOf<AndroidInstallResult?>(null) }
    var settingsResult by remember { mutableStateOf<AndroidInstallSettingsResult?>(null) }
    if (!foreground) return null

    // Only the pending preparation belongs to this foreground composition.
    val scope = rememberCoroutineScope()
    var preparing by remember { mutableStateOf(false) }
    var screenDispatched by remember { mutableStateOf(false) }

    return DownloadCompletion(
        label = if (preparing) strings.preparing else if (sessionPending) strings.viewInstallStatus else strings.install,
        enabled = !preparing && !screenDispatched && !completed.actionRunning,
        onClick = {
            if (sessionPending) {
                showSession()
            } else if (scope.isActive && !preparing && !screenDispatched && !completed.actionRunning) {
                preparing = true
                installResult = null
                settingsResult = null
                scope.launch {
                    try {
                        val result = requestAndroidUpdateInstall(activity, completed.file)
                        // Session state controls retries; unlike an Activity launch it need not pause us.
                        screenDispatched = result == AndroidInstallResult.Dispatched && Build.VERSION.SDK_INT < 31
                        installResult = result
                    } finally {
                        preparing = false
                    }
                }
            }
        },
        details = {
            when (val result = installResult) {
                AndroidInstallResult.Dispatched -> Text(strings.dispatched)
                AndroidInstallResult.PermissionRequired -> {
                    Text(strings.permissionRequired)
                    TextButton(
                        enabled = !preparing && !screenDispatched,
                        onClick = {
                            if (scope.isActive && !preparing && !screenDispatched &&
                                installResult == AndroidInstallResult.PermissionRequired
                            ) {
                                val status = openAndroidInstallPermissionSettings(activity)
                                settingsResult = status
                                screenDispatched = status == AndroidInstallSettingsResult.Opened
                            }
                        },
                    ) { Text(strings.openPermissionSettings) }
                    settingsResult?.let(strings::error)?.let { message ->
                        Text(message, color = MaterialTheme.colorScheme.error)
                    }
                }
                is AndroidInstallResult.Failed -> Text(strings.error(result.reason), color = MaterialTheme.colorScheme.error)
                null -> Unit
            }
        },
        onDismiss = {
            scope.cancel()
            dismiss()
        },
    )
}

/** Session feedback is independent of the download controller, so it survives process recreation. */
@Composable
private fun AndroidInstallSessionFeedback(
    activity: Activity,
    foreground: Boolean,
    status: AndroidInstallSessionStatus?,
    showSessionRequest: Int,
    strings: AndroidInstallStrings,
): Boolean {
    val scope = rememberCoroutineScope()
    var dismissed by remember(activity, showSessionRequest) { mutableStateOf<AndroidInstallSessionStatus?>(null) }
    var error by remember(status?.sessionId, status?.state) { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    val current = status
    if (!foreground || current == null || current.acknowledged || current == dismissed) return false
    val terminal = current.state == AndroidInstallSessionState.Succeeded || current.state == AndroidInstallSessionState.Failed
    val needsAction = current.state == AndroidInstallSessionState.UserActionRequired ||
        current.state == AndroidInstallSessionState.Confirming
    val close: () -> Unit = {
        if (!working) {
            if (terminal) {
                working = true
                scope.launch {
                    try {
                        acknowledgeAndroidUpdateInstallStatus(activity.applicationContext, current)
                        dismissed = current
                    } catch (_: IOException) {
                        error = strings.statusSaveFailed
                    } finally {
                        working = false
                    }
                }
            } else {
                // Hiding a pending status is not acknowledging its eventual result.
                dismissed = current
                error = null
            }
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(strings.install) },
        text = {
            Text(error ?: when (current.state) {
                AndroidInstallSessionState.Installing -> strings.installing
                AndroidInstallSessionState.UserActionRequired, AndroidInstallSessionState.Confirming -> strings.confirmationRequired
                AndroidInstallSessionState.Succeeded -> strings.installed
                AndroidInstallSessionState.Failed -> strings.installFailed
            })
        },
        confirmButton = {
            if (needsAction) TextButton(enabled = !working, onClick = {
                working = true
                scope.launch {
                    try {
                        val result = continueAndroidUpdateInstall(activity)
                        error = (result as? AndroidInstallResult.Failed)?.let { strings.error(it.reason) }
                    } finally {
                        working = false
                    }
                }
            }) { Text(strings.continueInstall) }
            else TextButton(enabled = !working, onClick = close) { Text(strings.close) }
        },
        dismissButton = {
            if (!terminal) TextButton(enabled = !working, onClick = {
                working = true
                scope.launch {
                    try {
                        val result = cancelAndroidUpdateInstall(activity.applicationContext, current.sessionId)
                        error = (result as? AndroidInstallResult.Failed)?.let { strings.error(it.reason) }
                    } finally {
                        working = false
                    }
                }
            }) { Text(strings.cancelInstall) }
        },
    )
    return true
}
