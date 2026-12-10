package top.ntutn.updater

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LinuxDebInstallerTest {
    @Test fun installsVerifiedDebWithPkexecAndAptGetWithoutCheckingPackageNameOrInstalledVersion() = runBlocking {
        withTempDir { root ->
            val downloader = createMockDebDownloader(root, payload = "deb-binary-v2".encodeToByteArray())
            val downloaded = downloadCompletedDeb(downloader)
            val env = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                commandHandler = { cmd ->
                    when {
                        cmd[0].endsWith("dpkg-deb") -> CommandOutput(0, "unrelated-package\n0.0.1-1\namd64\n", "")
                        cmd.contains("--print-architecture") -> CommandOutput(0, "amd64\n", "")
                        cmd.contains("--print-foreign-architectures") -> CommandOutput(0, "", "")
                        else -> error("Unexpected command: $cmd")
                    }
                },
                installHandler = { CommandOutput(0, "", "") },
            )

            val result = requestLinuxDebUpdateInstallInternal(
                downloader = downloader,
                file = downloaded,
                options = LinuxDebInstallOptions(),
                environment = env,
                installInProgress = AtomicBoolean(false),
            )

            assertEquals(LinuxDebInstallResult.Installed("unrelated-package", "0.0.1-1"), result)
            // Must never invoke dpkg-query or dpkg --compare-versions.
            assertFalse(env.commands.any { it.any { arg -> arg.contains("dpkg-query") || arg == "--compare-versions" } })
            assertEquals(1, env.installCommands.size)
            assertEquals(
                listOf(
                    "/usr/bin/pkexec",
                    "/usr/bin/env",
                    "DEBIAN_FRONTEND=noninteractive",
                    "/usr/bin/apt-get",
                    "install",
                    "-y",
                    "--no-install-recommends",
                    "-o", "Dpkg::Options::=--force-confdef",
                    "-o", "Dpkg::Options::=--force-confold",
                    "--",
                    File(downloaded.localPath).canonicalPath,
                ),
                env.installCommands.single(),
            )
            downloader.close()
        }
    }

    @Test fun rootProcessSkipsPkexecAndDisplayRequirement() = runBlocking {
        withTempDir { root ->
            val downloader = createMockDebDownloader(root)
            val downloaded = downloadCompletedDeb(downloader)
            val env = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                isRoot = true,
                envVars = emptyMap(),
                executables = mapOf(
                    "dpkg-deb" to "/usr/bin/dpkg-deb",
                    "dpkg" to "/usr/bin/dpkg",
                    "apt-get" to "/usr/bin/apt-get",
                    "env" to "/usr/bin/env",
                ),
                commandHandler = { cmd ->
                    when {
                        cmd[0].endsWith("dpkg-deb") -> CommandOutput(0, "demo\n2.0.0-1\nall\n", "")
                        else -> error("Unexpected command: $cmd")
                    }
                },
                installHandler = { CommandOutput(0, "", "") },
            )

            val result = requestLinuxDebUpdateInstallInternal(
                downloader, downloaded, LinuxDebInstallOptions(), env, AtomicBoolean(false),
            )
            assertEquals(LinuxDebInstallResult.Installed("demo", "2.0.0-1"), result)
            assertEquals("/usr/bin/env", env.installCommands.single().first())
            downloader.close()
        }
    }

    @Test fun rejectsInvalidDebAndArchitectureMismatchAndAcceptsForeignArchitecture() = runBlocking {
        withTempDir { root ->
            val downloader = createMockDebDownloader(root)
            val downloaded = downloadCompletedDeb(downloader)

            val corruptEnv = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                commandHandler = { CommandOutput(2, "", "dpkg-deb: error: not a Debian format archive") },
            )
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.InvalidDeb),
                requestLinuxDebUpdateInstallInternal(downloader, downloaded, LinuxDebInstallOptions(), corruptEnv, AtomicBoolean(false)),
            )
            assertTrue(corruptEnv.installCommands.isEmpty())

            val mismatchEnv = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                commandHandler = { cmd ->
                    when {
                        cmd[0].endsWith("dpkg-deb") -> CommandOutput(0, "demo\n1.0.0\narm64\n", "")
                        cmd.contains("--print-architecture") -> CommandOutput(0, "amd64\n", "")
                        cmd.contains("--print-foreign-architectures") -> CommandOutput(0, "i386\n", "")
                        else -> error("Unexpected command: $cmd")
                    }
                },
            )
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.ArchitectureMismatch),
                requestLinuxDebUpdateInstallInternal(downloader, downloaded, LinuxDebInstallOptions(), mismatchEnv, AtomicBoolean(false)),
            )
            assertTrue(mismatchEnv.installCommands.isEmpty())

            val foreignEnv = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                commandHandler = { cmd ->
                    when {
                        cmd[0].endsWith("dpkg-deb") -> CommandOutput(0, "demo\n1.0.0\narm64\n", "")
                        cmd.contains("--print-architecture") -> CommandOutput(0, "amd64\n", "")
                        cmd.contains("--print-foreign-architectures") -> CommandOutput(0, "arm64\n", "")
                        else -> error("Unexpected command: $cmd")
                    }
                },
                installHandler = { CommandOutput(0, "", "") },
            )
            assertEquals(
                LinuxDebInstallResult.Installed("demo", "1.0.0"),
                requestLinuxDebUpdateInstallInternal(downloader, downloaded, LinuxDebInstallOptions(), foreignEnv, AtomicBoolean(false)),
            )
            downloader.close()
        }
    }

    @Test fun classifiesPkexecCancelAuthDeniedLockBusyAndInstallFailed() = runBlocking {
        withTempDir { root ->
            val downloader = createMockDebDownloader(root)
            val downloaded = downloadCompletedDeb(downloader)
            fun envWithInstall(output: CommandOutput) = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                commandHandler = { cmd ->
                    when {
                        cmd[0].endsWith("dpkg-deb") -> CommandOutput(0, "demo\n1.0.0\namd64\n", "")
                        cmd.contains("--print-architecture") -> CommandOutput(0, "amd64\n", "")
                        else -> CommandOutput(0, "", "")
                    }
                },
                installHandler = { output },
            )

            assertEquals(
                LinuxDebInstallResult.Cancelled,
                requestLinuxDebUpdateInstallInternal(
                    downloader, downloaded, LinuxDebInstallOptions(), envWithInstall(CommandOutput(126, "", "")), AtomicBoolean(false),
                ),
            )
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.AuthorizationDenied, 127),
                requestLinuxDebUpdateInstallInternal(
                    downloader,
                    downloaded,
                    LinuxDebInstallOptions(),
                    envWithInstall(CommandOutput(127, "", "Error executing command as another user: Not authorized")),
                    AtomicBoolean(false),
                ),
            )
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.PackageManagerBusy, 100),
                requestLinuxDebUpdateInstallInternal(
                    downloader,
                    downloaded,
                    LinuxDebInstallOptions(),
                    envWithInstall(CommandOutput(100, "", "E: Could not get lock /var/lib/dpkg/lock-frontend. It is held by process 42")),
                    AtomicBoolean(false),
                ),
            )
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.InstallFailed, 100),
                requestLinuxDebUpdateInstallInternal(
                    downloader,
                    downloaded,
                    LinuxDebInstallOptions(),
                    envWithInstall(CommandOutput(100, "", "E: Unmet dependencies.")),
                    AtomicBoolean(false),
                ),
            )
            downloader.close()
        }
    }

    @Test fun fallsBackToDownloadsOnUnsupportedPlatformMissingToolsHeadlessAndMissingPolkitAgent() = runBlocking {
        withTempDir { root ->
            val payload = "real-deb-bytes-12345".encodeToByteArray()
            val downloader = createMockDebDownloader(root, payload = payload)
            val downloaded = downloadCompletedDeb(downloader)
            val downloadsDir = File(root, "downloads")

            // 1. Non-Linux -> UnsupportedPlatform
            val macEnv = FakeLinuxDebEnvironment(home = File(root, "home"), isLinux = false)
            val r1 = assertIs<LinuxDebInstallResult.SavedToDownloads>(
                requestLinuxDebUpdateInstallInternal(
                    downloader, downloaded, LinuxDebInstallOptions(fallbackDownloadsDirectory = downloadsDir), macEnv, AtomicBoolean(false),
                ),
            )
            assertEquals(LinuxDebFallbackReason.UnsupportedPlatform, r1.reason)
            assertEquals(downloaded.fileName, r1.fileName)
            assertContentEquals(payload, File(r1.savedPath).readBytes())
            assertTrue(downloaded.exists())

            // 2. Missing apt-get -> InstallerUnavailable, avoids overwriting first saved file
            val noAptEnv = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                executables = mapOf("dpkg-deb" to "/usr/bin/dpkg-deb", "dpkg" to "/usr/bin/dpkg", "pkexec" to "/usr/bin/pkexec", "env" to "/usr/bin/env"),
            )
            val r2 = assertIs<LinuxDebInstallResult.SavedToDownloads>(
                requestLinuxDebUpdateInstallInternal(
                    downloader, downloaded, LinuxDebInstallOptions(fallbackDownloadsDirectory = downloadsDir), noAptEnv, AtomicBoolean(false),
                ),
            )
            assertEquals(LinuxDebFallbackReason.InstallerUnavailable, r2.reason)
            assertTrue(r2.fileName.endsWith(" (1).deb"))
            assertContentEquals(payload, File(r2.savedPath).readBytes())

            // 3. No DISPLAY/WAYLAND_DISPLAY -> ElevationUnavailable
            val headlessEnv = FakeLinuxDebEnvironment(home = File(root, "home"), envVars = emptyMap())
            val r3 = assertIs<LinuxDebInstallResult.SavedToDownloads>(
                requestLinuxDebUpdateInstallInternal(
                    downloader, downloaded, LinuxDebInstallOptions(fallbackDownloadsDirectory = downloadsDir), headlessEnv, AtomicBoolean(false),
                ),
            )
            assertEquals(LinuxDebFallbackReason.ElevationUnavailable, r3.reason)
            assertTrue(r3.fileName.endsWith(" (2).deb"))

            // 4. pkexec exit 127 with missing polkit agent -> ElevationUnavailable
            val noAgentEnv = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                commandHandler = { cmd ->
                    when {
                        cmd[0].endsWith("dpkg-deb") -> CommandOutput(0, "demo\n1.0.0\namd64\n", "")
                        cmd.contains("--print-architecture") -> CommandOutput(0, "amd64\n", "")
                        else -> CommandOutput(0, "", "")
                    }
                },
                installHandler = { CommandOutput(127, "", "Error executing command as another user: No authentication agent found.") },
            )
            val r4 = assertIs<LinuxDebInstallResult.SavedToDownloads>(
                requestLinuxDebUpdateInstallInternal(
                    downloader, downloaded, LinuxDebInstallOptions(fallbackDownloadsDirectory = downloadsDir), noAgentEnv, AtomicBoolean(false),
                ),
            )
            assertEquals(LinuxDebFallbackReason.ElevationUnavailable, r4.reason)
            assertTrue(r4.fileName.endsWith(" (3).deb"))

            // 5. Unwritable/invalid downloads target (regular file) -> FallbackSaveFailed
            val fileNotDir = File(root, "not-a-dir").apply { writeText("occupied") }
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.FallbackSaveFailed),
                requestLinuxDebUpdateInstallInternal(
                    downloader, downloaded, LinuxDebInstallOptions(fallbackDownloadsDirectory = fileNotDir), macEnv, AtomicBoolean(false),
                ),
            )
            downloader.close()
        }
    }

    @Test fun resolvesXdgDownloadsDirectoryFromConfigUserDirAndHomeFallback() = runBlocking {
        withTempDir { root ->
            val home = File(root, "home").apply { mkdirs() }
            val configDir = File(home, ".config").apply { mkdirs() }
            File(configDir, "user-dirs.dirs").writeText(
                """
                # Comment line
                XDG_DESKTOP_DIR="${'$'}HOME/Desktop"
                XDG_DOWNLOAD_DIR="${'$'}HOME/下载"
                """.trimIndent(),
            )
            val env = FakeLinuxDebEnvironment(home = home)
            assertEquals(
                File(home, "下载").absolutePath,
                resolveDownloadsDirectory(LinuxDebInstallOptions(), env)?.absolutePath,
            )

            // Without config file, uses xdg-user-dir DOWNLOAD
            File(configDir, "user-dirs.dirs").delete()
            val xdgDir = File(root, "custom-xdg-downloads")
            val xdgCmdEnv = FakeLinuxDebEnvironment(
                home = home,
                executables = FakeLinuxDebEnvironment.DEFAULT_EXECUTABLES + ("xdg-user-dir" to "/usr/bin/xdg-user-dir"),
                commandHandler = { CommandOutput(0, "${xdgDir.absolutePath}\n", "") },
            )
            assertEquals(xdgDir.absolutePath, resolveDownloadsDirectory(LinuxDebInstallOptions(), xdgCmdEnv)?.absolutePath)

            // Without config or xdg-user-dir, falls back to ~/Downloads
            val plainEnv = FakeLinuxDebEnvironment(home = home)
            assertEquals(File(home, "Downloads").absolutePath, resolveDownloadsDirectory(LinuxDebInstallOptions(), plainEnv)?.absolutePath)
        }
    }

    @Test fun rejectsForeignHandlesWrongExtensionSymlinkModifiedAndDeletedFiles() = runBlocking {
        withTempDir { root ->
            val downloader1 = createMockDebDownloader(File(root, "d1"))
            val downloader2 = createMockDebDownloader(File(root, "d2"))
            val deb = downloadCompletedDeb(downloader1)
            val appImage = downloadCompletedDeb(downloader1, packageType = "appimage")
            val env = FakeLinuxDebEnvironment(home = File(root, "home"))

            // Foreign downloader
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.UnsupportedFile),
                requestLinuxDebUpdateInstallInternal(downloader2, deb, LinuxDebInstallOptions(), env, AtomicBoolean(false)),
            )
            // Custom forged DownloadedFile
            val forged = object : DownloadedFile by deb {}
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.UnsupportedFile),
                requestLinuxDebUpdateInstallInternal(downloader1, forged, LinuxDebInstallOptions(), env, AtomicBoolean(false)),
            )
            // Non-deb extension
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.UnsupportedFile),
                requestLinuxDebUpdateInstallInternal(downloader1, appImage, LinuxDebInstallOptions(), env, AtomicBoolean(false)),
            )
            // Symlink replacement
            val symlinkDeb = downloadCompletedDeb(downloader1)
            val targetOutside = File(root, "outside.deb").apply { writeBytes(ByteArray(symlinkDeb.sizeBytes.toInt()) { 7 }) }
            val realFile = File(symlinkDeb.localPath)
            assertTrue(realFile.delete())
            Files.createSymbolicLink(realFile.toPath(), targetOutside.toPath())
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.UnsupportedFile),
                requestLinuxDebUpdateInstallInternal(downloader1, symlinkDeb, LinuxDebInstallOptions(), env, AtomicBoolean(false)),
            )
            // Modified size & deleted
            val file = File(deb.localPath)
            file.appendBytes(byteArrayOf(9))
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.FileUnavailable),
                requestLinuxDebUpdateInstallInternal(downloader1, deb, LinuxDebInstallOptions(), env, AtomicBoolean(false)),
            )
            assertTrue(file.delete())
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.FileUnavailable),
                requestLinuxDebUpdateInstallInternal(downloader1, deb, LinuxDebInstallOptions(), env, AtomicBoolean(false)),
            )
            downloader1.close()
            downloader2.close()
        }
    }

    @Test fun enforcesConcurrencyMutexHoldsTaskLockAndDoesNotKillCommittedInstallOnCancellation() = runBlocking {
        withTempDir { root ->
            val downloader = createMockDebDownloader(root)
            val downloaded = downloadCompletedDeb(downloader)
            val started = CompletableDeferred<Unit>()
            val releaseInstall = CompletableDeferred<CommandOutput>()
            var installFinished = false
            val env = FakeLinuxDebEnvironment(
                home = File(root, "home"),
                commandHandler = { cmd ->
                    when {
                        cmd[0].endsWith("dpkg-deb") -> CommandOutput(0, "demo\n1.0.0\namd64\n", "")
                        cmd.contains("--print-architecture") -> CommandOutput(0, "amd64\n", "")
                        else -> CommandOutput(0, "", "")
                    }
                },
                installHandler = {
                    started.complete(Unit)
                    val out = releaseInstall.await()
                    installFinished = true
                    out
                },
            )
            val mutex = AtomicBoolean(false)
            val job = launch {
                requestLinuxDebUpdateInstallInternal(downloader, downloaded, LinuxDebInstallOptions(), env, mutex)
            }
            started.await()

            // Concurrent install returns Busy.
            assertEquals(
                LinuxDebInstallResult.Failed(LinuxDebInstallError.Busy),
                requestLinuxDebUpdateInstallInternal(downloader, downloaded, LinuxDebInstallOptions(), env, mutex),
            )
            // Task lock blocks concurrent deletion while install runs.
            assertEquals(
                DownloadErrorKind.Busy,
                assertFailsWith<DownloadFailure> { downloader.delete(downloaded) }.error.kind,
            )

            // Cancelling caller waits for the committed install command to finish before releasing locks.
            val cancelTask = async { job.cancelAndJoin() }
            assertFalse(installFinished)
            releaseInstall.complete(CommandOutput(0, "", ""))
            cancelTask.await()
            assertTrue(installFinished)
            assertFalse(mutex.get())

            // Locks are released afterwards; delete now succeeds.
            downloader.delete(downloaded)
            assertFalse(downloaded.exists())
            downloader.close()
        }
    }

    @Test fun realDpkgDebSmokeTestWhenAvailableOnLinux() = runBlocking {
        val dpkgDeb = File("/usr/bin/dpkg-deb")
        if (!System.getProperty("os.name").equals("Linux", ignoreCase = true) || !dpkgDeb.canExecute()) return@runBlocking
        withTempDir { root ->
            val staging = File(root, "pkg-root")
            File(staging, "DEBIAN").apply {
                mkdirs()
                File(this, "control").writeText(
                    """
                    Package: kmp-updater-smoke
                    Version: 0.5.0-1
                    Section: utils
                    Priority: optional
                    Architecture: all
                    Maintainer: Test <test@example.com>
                    Description: Smoke test package
                    """.trimIndent() + "\n",
                )
            }
            val builtDeb = File(root, "smoke.deb")
            val buildProc = ProcessBuilder(dpkgDeb.absolutePath, "--build", staging.absolutePath, builtDeb.absolutePath)
                .redirectErrorStream(true)
                .start()
            assertEquals(0, buildProc.waitFor(), buildProc.inputStream.bufferedReader().readText())

            val downloader = createMockDebDownloader(File(root, "dl"), payload = builtDeb.readBytes())
            val downloaded = downloadCompletedDeb(downloader)
            val realProbeEnv = object : LinuxDebEnvironment {
                override val isLinux = true
                override val isRoot = false
                override fun env(name: String) = if (name == "DISPLAY") ":0" else System.getenv(name)
                override fun userHome() = File(root, "home")
                override fun findExecutable(name: String) = when (name) {
                    "dpkg-deb" -> dpkgDeb.absolutePath
                    "dpkg" -> "/usr/bin/dpkg"
                    "apt-get" -> "/usr/bin/apt-get"
                    "env" -> "/usr/bin/env"
                    "pkexec" -> "/usr/bin/pkexec"
                    else -> null
                }
                override suspend fun runCommand(command: List<String>, timeoutMs: Long): CommandOutput {
                    val process = ProcessBuilder(command).start()
                    val stdout = process.inputStream.bufferedReader().readText()
                    val stderr = process.errorStream.bufferedReader().readText()
                    return CommandOutput(process.waitFor(), stdout, stderr)
                }
                override suspend fun runInstallCommand(command: List<String>) = CommandOutput(0, "", "")
            }

            val result = requestLinuxDebUpdateInstallInternal(
                downloader, downloaded, LinuxDebInstallOptions(), realProbeEnv, AtomicBoolean(false),
            )
            assertEquals(LinuxDebInstallResult.Installed("kmp-updater-smoke", "0.5.0-1"), result)
            downloader.close()
        }
    }

    private fun createMockDebDownloader(
        directory: File,
        payload: ByteArray = "mock-deb-payload".encodeToByteArray(),
    ): UpdateDownloader {
        val client = HttpClient(MockEngine {
            respond(
                content = payload,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentLength, payload.size.toString()),
            )
        }) {
            followRedirects = false
        }
        return createDesktopUpdateDownloader(directory, DownloadOptions(), client)
    }

    private suspend fun downloadCompletedDeb(
        downloader: UpdateDownloader,
        packageType: String = "deb",
    ): DownloadedFile {
        val release = downloadRelease().copy(
            target = UpdateTarget(UpdateOs.Linux, UpdateArch.X86_64),
            packageType = packageType,
        )
        return assertIs<DownloadResult.Completed>(downloader.download(release)).file
    }

    private suspend fun withTempDir(block: suspend (File) -> Unit) {
        val dir = Files.createTempDirectory("kmp-updater-deb-test-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class FakeLinuxDebEnvironment(
        private val home: File,
        override val isLinux: Boolean = true,
        override val isRoot: Boolean = false,
        private val envVars: Map<String, String> = mapOf("DISPLAY" to ":0"),
        private val executables: Map<String, String> = DEFAULT_EXECUTABLES,
        private val commandHandler: suspend (List<String>) -> CommandOutput = { CommandOutput(0, "", "") },
        private val installHandler: suspend (List<String>) -> CommandOutput = { CommandOutput(0, "", "") },
    ) : LinuxDebEnvironment {
        val commands = mutableListOf<List<String>>()
        val installCommands = mutableListOf<List<String>>()

        override fun env(name: String): String? = envVars[name]
        override fun userHome(): File = home
        override fun findExecutable(name: String): String? = executables[name]

        override suspend fun runCommand(command: List<String>, timeoutMs: Long): CommandOutput {
            commands.add(command)
            return commandHandler(command)
        }

        override suspend fun runInstallCommand(command: List<String>): CommandOutput {
            installCommands.add(command)
            return installHandler(command)
        }

        companion object {
            val DEFAULT_EXECUTABLES = mapOf(
                "dpkg-deb" to "/usr/bin/dpkg-deb",
                "dpkg" to "/usr/bin/dpkg",
                "apt-get" to "/usr/bin/apt-get",
                "env" to "/usr/bin/env",
                "pkexec" to "/usr/bin/pkexec",
            )
        }
    }
}
