package top.ntutn.updater

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/** Persistent state of the most recent SDK Session installation (Android 12+). */
public enum class AndroidInstallSessionState {
    Installing, UserActionRequired, Confirming, Succeeded, Failed,
}

public data class AndroidInstallSessionStatus(
    public val sessionId: Int,
    public val versionCode: Long,
    public val state: AndroidInstallSessionState,
    /** PackageInstaller status code; null until a callback has arrived. */
    public val platformStatus: Int?,
    /** Acknowledgement applies only to this terminal state, not a later recovered success. */
    public val acknowledged: Boolean = false,
)

private val submissionMutex = Mutex()
private val recordLock = Any()
private val installChanges = MutableStateFlow(0L)
private val receiverExecutor = Executors.newSingleThreadExecutor()
// These are process-local; the persisted record is authoritative after process replacement.
private var preparingSession: Int? = null
private var confirmation: Pair<Int, Intent>? = null
private const val CALLBACK_ACTION = "top.ntutn.updater.INSTALL_STATUS"
private fun Context.installPreferences() = getSharedPreferences("kmp-updater-install", Context.MODE_PRIVATE)

/**
 * Read-only snapshot, including reconciliation against the installed version and Session existence.
 * Does not abandon Sessions or write preferences. Performs blocking disk/Binder reads: call off main.
 * Use [observeAndroidUpdateInstallStatus] for UI observation; all SDK install APIs belong in one process.
 */
@Suppress("DEPRECATION")
public fun getAndroidUpdateInstallStatus(context: Context): AndroidInstallSessionStatus? = synchronized(recordLock) {
    val prefs = context.installPreferences()
    val id = prefs.getInt("session", -1)
    if (id == -1) return@synchronized null
    val version = prefs.getLong("version", 0)
    val recorded = parseInstallState(prefs.getString("state", null))
    val installed = context.packageManager.getPackageInfo(context.packageName, 0)
    val installedVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
    val session = context.packageManager.packageInstaller.getSessionInfo(id)
    val state = reconcileInstallState(
        recorded, installedVersion, version, session != null,
        sessionSealed = Build.VERSION.SDK_INT < 31 || session?.isSealed == true,
        preparing = preparingSession == id,
    )
    AndroidInstallSessionStatus(
        id, version, state,
        if (prefs.contains("status")) prefs.getInt("status", 0) else null,
        isInstallStatusAcknowledged(state, prefs.getString("acknowledged", null)),
    )
}

/**
 * Observes in-process SDK changes and polls Android only while a Session is pending.
 * Collection performs all blocking reads on IO. Recollect on returning to the foreground to reconcile
 * changes made while this process was stopped; terminal/empty records do not poll.
 */
public fun observeAndroidUpdateInstallStatus(context: Context): Flow<AndroidInstallSessionStatus?> {
    val application = context.applicationContext
    return installStatusUpdates(installChanges) { getAndroidUpdateInstallStatus(application) }.flowOn(Dispatchers.IO)
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun installStatusUpdates(
    changes: Flow<Long>,
    snapshot: () -> AndroidInstallSessionStatus?,
): Flow<AndroidInstallSessionStatus?> = changes.transformLatest {
    do {
        val status = snapshot()
        emit(status)
        if (status == null || status.state.isTerminal()) break
        delay(1_000)
    } while (true)
}.distinctUntilChanged()

/** Persist that the user closed this terminal result, without losing version reconciliation data. */
public suspend fun acknowledgeAndroidUpdateInstallStatus(context: Context, status: AndroidInstallSessionStatus): Unit =
    withContext(Dispatchers.IO) {
        synchronized(recordLock) {
            val current = getAndroidUpdateInstallStatus(context) ?: return@synchronized
            if (!canAcknowledgeInstallStatus(current, status)) return@synchronized
            if (!context.installPreferences().edit().putString("acknowledged", current.state.name).commit()) {
                throw IOException("Could not acknowledge install status")
            }
            installChanges.update { it + 1 }
        }
    }

@RequiresApi(31)
internal suspend fun submitAndroidInstallSession(activity: Activity, apk: File, version: Long): AndroidInstallResult =
    withContext(Dispatchers.IO) {
        if (!submissionMutex.tryLock()) return@withContext AndroidInstallResult.Failed(AndroidInstallError.Busy)
        val context = activity.applicationContext
        val installer = context.packageManager.packageInstaller
        var sessionId: Int? = null
        var committed = false
        try {
            val previous = getAndroidUpdateInstallStatus(context)
            if (previous != null) {
                if (!previous.state.isTerminal()) return@withContext AndroidInstallResult.Failed(AndroidInstallError.Busy)
                // Reclaim interrupted preparations and failed Sessions before replacing their record.
                if (installer.getSessionInfo(previous.sessionId) != null) installer.abandonSession(previous.sessionId)
            }
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(apk.length())
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            sessionId = id
            synchronized(recordLock) {
                preparingSession = id
                confirmation = null
                // Record before copying so a dead process cannot leave an untracked preparation.
                if (!context.installPreferences().edit().clear().putInt("session", id)
                        .putLong("version", version).putString("state", "Installing").commit()
                ) throw IOException("Could not persist install session")
                installChanges.update { it + 1 }
            }
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                    session.fsync(output)
                }
                val unavailable = withContext(Dispatchers.Main.immediate) { activity.isFinishing || activity.isDestroyed }
                if (unavailable) return@withContext AndroidInstallResult.Failed(AndroidInstallError.ActivityUnavailable)
                currentCoroutineContext().ensureActive()
                session.commit(installCallback(context, id).intentSender)
                committed = true
                AndroidInstallResult.Dispatched
            }
        } catch (_: IOException) {
            AndroidInstallResult.Failed(AndroidInstallError.FileUnavailable)
        } catch (_: SecurityException) {
            AndroidInstallResult.Failed(AndroidInstallError.LaunchDenied)
        } catch (_: IllegalStateException) {
            AndroidInstallResult.Failed(AndroidInstallError.InstallerUnavailable)
        } finally {
            if (!committed) sessionId?.let { id ->
                runCatching { installer.abandonSession(id) }
                recordInstallState(context, id, AndroidInstallSessionState.Failed)
            }
            synchronized(recordLock) { preparingSession = null }
            submissionMutex.unlock()
        }
    }

@RequiresApi(31)
private fun installCallback(context: Context, id: Int): PendingIntent = PendingIntent.getBroadcast(
    context, id, Intent(context, UpdateInstallReceiver::class.java).setAction(CALLBACK_ACTION),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
)

/**
 * Call from a foreground user action. Does blocking work on IO and starts the system UI on main.
 * After process death this first requests a replacement confirmation Intent; observe status again.
 * If recovery fails, the Session is abandoned and marked Failed so installation can be retried.
 */
public suspend fun continueAndroidUpdateInstall(activity: Activity): AndroidInstallResult = withContext(Dispatchers.IO) {
    if (Build.VERSION.SDK_INT < 31) return@withContext AndroidInstallResult.Failed(AndroidInstallError.InstallerUnavailable)
    if (!submissionMutex.tryLock()) return@withContext AndroidInstallResult.Failed(AndroidInstallError.Busy)
    var recovering: Int? = null
    try {
        if (withContext(Dispatchers.Main.immediate) { activity.isFinishing || activity.isDestroyed }) {
            return@withContext AndroidInstallResult.Failed(AndroidInstallError.ActivityUnavailable)
        }
        val status = getAndroidUpdateInstallStatus(activity)
            ?: return@withContext AndroidInstallResult.Failed(AndroidInstallError.InstallerUnavailable)
        if (status.state !in listOf(AndroidInstallSessionState.UserActionRequired, AndroidInstallSessionState.Confirming)) {
            return@withContext AndroidInstallResult.Failed(AndroidInstallError.Busy)
        }
        val intent = synchronized(recordLock) { confirmation?.takeIf { it.first == status.sessionId }?.second }
        if (intent == null) {
            recovering = status.sessionId
            // Switch to Installing while waiting, preventing an endless recommit loop if no callback arrives.
            recordInstallState(activity, status.sessionId, AndroidInstallSessionState.Installing)
            activity.packageManager.packageInstaller.openSession(status.sessionId).use {
                it.commit(installCallback(activity, status.sessionId).intentSender)
            }
            recovering = null
            AndroidInstallResult.Dispatched
        } else {
            withContext(Dispatchers.Main.immediate) {
                if (activity.isFinishing || activity.isDestroyed) {
                    AndroidInstallResult.Failed(AndroidInstallError.ActivityUnavailable)
                } else {
                    activity.startActivity(intent)
                    AndroidInstallResult.Dispatched
                }
            }.also { result ->
                if (result == AndroidInstallResult.Dispatched) {
                    recordInstallState(activity, status.sessionId, AndroidInstallSessionState.Confirming, onlyIf = status.state)
                }
            }
        }
    } catch (_: android.content.ActivityNotFoundException) {
        AndroidInstallResult.Failed(AndroidInstallError.InstallerUnavailable)
    } catch (_: SecurityException) {
        AndroidInstallResult.Failed(AndroidInstallError.LaunchDenied)
    } catch (_: IOException) {
        AndroidInstallResult.Failed(AndroidInstallError.ConfirmationUnavailable)
    } catch (_: IllegalStateException) {
        AndroidInstallResult.Failed(AndroidInstallError.ConfirmationUnavailable)
    } finally {
        recovering?.let { id ->
            runCatching { activity.packageManager.packageInstaller.abandonSession(id) }
            recordInstallState(activity, id, AndroidInstallSessionState.Failed)
        }
        submissionMutex.unlock()
    }
}

/**
 * Explicit escape hatch for a pending/stalled Session; never infers failure merely from elapsed time.
 * The id guards against cancelling a newer installation. If Android refuses abandonment, keep the
 * pending state and report failure rather than permitting two concurrent installations.
 */
public suspend fun cancelAndroidUpdateInstall(context: Context, sessionId: Int): AndroidInstallResult = withContext(Dispatchers.IO) {
    if (!submissionMutex.tryLock()) return@withContext AndroidInstallResult.Failed(AndroidInstallError.Busy)
    try {
        val current = getAndroidUpdateInstallStatus(context)
        if (current == null || current.sessionId != sessionId || current.state.isTerminal()) {
            return@withContext AndroidInstallResult.Failed(AndroidInstallError.Busy)
        }
        context.packageManager.packageInstaller.abandonSession(sessionId)
        recordInstallState(context, sessionId, AndroidInstallSessionState.Failed)
        AndroidInstallResult.Dispatched
    } catch (_: SecurityException) {
        AndroidInstallResult.Failed(AndroidInstallError.LaunchDenied)
    } catch (_: IllegalStateException) {
        AndroidInstallResult.Failed(AndroidInstallError.Busy)
    } finally {
        submissionMutex.unlock()
    }
}

private fun recordInstallState(
    context: Context,
    id: Int,
    state: AndroidInstallSessionState,
    onlyIf: AndroidInstallSessionState? = null,
) = synchronized(recordLock) {
    val prefs = context.installPreferences()
    if (prefs.getInt("session", -1) != id) return@synchronized
    val recorded = parseInstallState(prefs.getString("state", null))
    if (onlyIf != null && recorded != onlyIf) return@synchronized
    if (recorded == AndroidInstallSessionState.Succeeded && state != recorded) return@synchronized
    if (state != AndroidInstallSessionState.UserActionRequired && state != AndroidInstallSessionState.Confirming) confirmation = null
    prefs.edit().putString("state", state.name).remove("acknowledged").commit()
    installChanges.update { it + 1 }
}

/** Manifest receiver. Disk writes run off main; goAsync keeps the process alive until persisted. */
public class UpdateInstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CALLBACK_ACTION) return
        val pending = goAsync()
        val application = context.applicationContext
        receiverExecutor.execute {
            try {
                synchronized(recordLock) {
                    val prefs = application.installPreferences()
                    val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                    if (id == -1 || id != prefs.getInt("session", -1)) return@synchronized
                    val code = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    val recorded = parseInstallState(prefs.getString("state", null))
                    val next = if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    } else null
                    val state = when {
                        next != null -> AndroidInstallSessionState.UserActionRequired
                        code == PackageInstaller.STATUS_SUCCESS -> AndroidInstallSessionState.Succeeded
                        else -> AndroidInstallSessionState.Failed
                    }
                    if (!shouldAcceptInstallCallback(recorded, state)) return@synchronized
                    confirmation = next?.let { id to it }
                    // Duplicate callbacks must not undo acknowledgement of the same terminal state.
                    prefs.edit().putString("state", state.name).putInt("status", code).commit()
                    installChanges.update { it + 1 }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

internal fun parseInstallState(value: String?): AndroidInstallSessionState =
    AndroidInstallSessionState.entries.firstOrNull { it.name == value } ?: AndroidInstallSessionState.Failed

internal fun AndroidInstallSessionState.isTerminal(): Boolean =
    this == AndroidInstallSessionState.Succeeded || this == AndroidInstallSessionState.Failed

internal fun isInstallStatusAcknowledged(state: AndroidInstallSessionState, acknowledged: String?): Boolean =
    state.isTerminal() && state.name == acknowledged

internal fun canAcknowledgeInstallStatus(current: AndroidInstallSessionStatus, shown: AndroidInstallSessionStatus): Boolean =
    current.sessionId == shown.sessionId && current.versionCode == shown.versionCode &&
        current.state == shown.state && current.state.isTerminal()

internal fun shouldAcceptInstallCallback(recorded: AndroidInstallSessionState, incoming: AndroidInstallSessionState): Boolean =
    recorded != AndroidInstallSessionState.Succeeded && !(recorded.isTerminal() && !incoming.isTerminal())

internal fun reconcileInstallState(
    recorded: AndroidInstallSessionState,
    installedVersion: Long,
    requestedVersion: Long,
    sessionExists: Boolean,
    sessionSealed: Boolean = true,
    preparing: Boolean = false,
): AndroidInstallSessionState = when {
    requestedVersion > 0 && installedVersion >= requestedVersion -> AndroidInstallSessionState.Succeeded
    recorded == AndroidInstallSessionState.Succeeded -> AndroidInstallSessionState.Succeeded
    !sessionExists || (!sessionSealed && !preparing) -> AndroidInstallSessionState.Failed
    else -> recorded
}
