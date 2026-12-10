package top.ntutn.updater.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import top.ntutn.updater.LinuxDebFallbackReason
import top.ntutn.updater.LinuxDebInstallError
import top.ntutn.updater.LinuxDebInstallResult
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopUpdateHostTest {
    @Test fun coalescesInstallClicksAndSupportsRetryAfterCancelOrFailure() = runTest {
        val gate = CompletableDeferred<LinuxDebInstallResult>()
        var attempts = 0
        val coordinator = DesktopDebInstallCoordinator(
            scope = this,
            install = {
                attempts++
                if (attempts == 1) gate.await()
                else LinuxDebInstallResult.Installed("demo-app", "0.5.0-1")
            },
            openDirectory = { true },
        )

        coordinator.startInstall()
        coordinator.startInstall()
        assertTrue(coordinator.installing)
        assertNull(coordinator.result)

        gate.complete(LinuxDebInstallResult.Cancelled)
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertFalse(coordinator.installing)
        assertEquals(LinuxDebInstallResult.Cancelled, coordinator.result)

        coordinator.startInstall()
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertFalse(coordinator.installing)
        assertEquals(LinuxDebInstallResult.Installed("demo-app", "0.5.0-1"), coordinator.result)
    }

    @Test fun tracksOpenSavedDownloadsFolderStates() = runTest {
        var shouldSucceed = false
        val coordinator = DesktopDebInstallCoordinator(
            scope = this,
            install = {
                LinuxDebInstallResult.SavedToDownloads(
                    "/tmp/demo.deb",
                    "demo.deb",
                    LinuxDebFallbackReason.InstallerUnavailable,
                )
            },
            openDirectory = { shouldSucceed },
        )

        coordinator.openSavedFolder(null)
        assertTrue(coordinator.openFolderFailed)
        assertFalse(coordinator.openingFolder)

        coordinator.openSavedFolder(File("/tmp"))
        advanceUntilIdle()
        assertTrue(coordinator.openFolderFailed)
        assertFalse(coordinator.openingFolder)

        shouldSucceed = true
        coordinator.openSavedFolder(File("/tmp"))
        advanceUntilIdle()
        assertFalse(coordinator.openFolderFailed)
        assertFalse(coordinator.openingFolder)
    }

    @Test fun loadsDesktopUpdateHostClassWithoutBytecodeErrors() {
        val hostClass = Class.forName("top.ntutn.updater.compose.DesktopUpdateHostKt")
        assertTrue(hostClass.declaredMethods.any { it.name == "DesktopUpdateHost" })
    }

    @Test fun mapsAllInstallStringsInChineseAndEnglish() {
        for (strings in listOf(DesktopInstallStrings.Chinese, DesktopInstallStrings.English)) {
            assertTrue(strings.installedMessage("demo", "1.2.0").contains("demo"))
            assertTrue(strings.installedMessage("demo", "1.2.0").contains("1.2.0"))
            for (reason in LinuxDebFallbackReason.entries) {
                assertTrue(strings.fallbackReason(reason).isNotBlank())
            }
            for (error in LinuxDebInstallError.entries) {
                assertTrue(strings.error(error).isNotBlank())
            }
            assertTrue(strings.error(LinuxDebInstallError.InstallFailed, 100).contains("100"))
        }
    }
}
