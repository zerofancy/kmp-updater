package top.ntutn.updater

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

public data class LinuxDebInstallOptions(
    /** Overrides the resolved Downloads directory when falling back to saving the package. */
    public val fallbackDownloadsDirectory: File? = null,
)

public sealed interface LinuxDebInstallResult {
    public data class Installed(
        public val packageName: String,
        public val installedVersion: String,
    ) : LinuxDebInstallResult

    public data object Cancelled : LinuxDebInstallResult

    public data class SavedToDownloads(
        public val savedPath: String,
        public val fileName: String,
        public val reason: LinuxDebFallbackReason,
    ) : LinuxDebInstallResult

    public data class Failed(
        public val reason: LinuxDebInstallError,
        public val exitCode: Int? = null,
    ) : LinuxDebInstallResult
}

public enum class LinuxDebFallbackReason {
    UnsupportedPlatform,
    InstallerUnavailable,
    ElevationUnavailable,
}

public enum class LinuxDebInstallError {
    UnsupportedFile,
    FileUnavailable,
    InvalidDeb,
    ArchitectureMismatch,
    AuthorizationDenied,
    PackageManagerBusy,
    InstallFailed,
    FallbackSaveFailed,
    Busy,
}

/**
 * Installs a completed SDK `.deb` download on Debian-based Linux via `pkexec` + `apt-get`.
 * Falls back to saving the package into the user's Downloads directory when the platform,
 * system installer tools, or graphical elevation agent are unavailable.
 * Does not check package name ownership or compare against installed package versions.
 */
public suspend fun requestLinuxDebUpdateInstall(
    downloader: UpdateDownloader,
    file: DownloadedFile,
    options: LinuxDebInstallOptions = LinuxDebInstallOptions(),
): LinuxDebInstallResult = requestLinuxDebUpdateInstallInternal(
    downloader = downloader,
    file = file,
    options = options,
    environment = SystemLinuxDebEnvironment,
    installInProgress = INSTALL_IN_PROGRESS,
)

/** Default SDK action for terminating the old process after a `.deb` update is installed. */
public fun exitLinuxDebOldProcess(): Nothing = exitProcess(0)

internal data class CommandOutput(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

internal interface LinuxDebEnvironment {
    val isLinux: Boolean
    val isRoot: Boolean
    fun env(name: String): String?
    fun userHome(): File?
    fun findExecutable(name: String): String?
    suspend fun runCommand(command: List<String>, timeoutMs: Long): CommandOutput
    suspend fun runInstallCommand(command: List<String>): CommandOutput
}

internal suspend fun requestLinuxDebUpdateInstallInternal(
    downloader: UpdateDownloader,
    file: DownloadedFile,
    options: LinuxDebInstallOptions,
    environment: LinuxDebEnvironment,
    installInProgress: AtomicBoolean,
): LinuxDebInstallResult {
    val store = (downloader as? HttpUpdateDownloader)?.store as? JvmDownloadFileStore
        ?: return LinuxDebInstallResult.Failed(LinuxDebInstallError.UnsupportedFile)
    if (!installInProgress.compareAndSet(false, true)) {
        return LinuxDebInstallResult.Failed(LinuxDebInstallError.Busy)
    }
    try {
        return store.withCompletedPackage(file, expectedExtension = ".deb") { handoff ->
            installVerifiedDeb(handoff.file, file.fileName, options, environment)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: PackageHandoffFailure) {
        return LinuxDebInstallResult.Failed(when (failure.reason) {
            PackageHandoffError.Unsupported -> LinuxDebInstallError.UnsupportedFile
            PackageHandoffError.Unavailable -> LinuxDebInstallError.FileUnavailable
            PackageHandoffError.Busy -> LinuxDebInstallError.Busy
        })
    } catch (_: IOException) {
        return LinuxDebInstallResult.Failed(LinuxDebInstallError.FileUnavailable)
    } catch (_: SecurityException) {
        return LinuxDebInstallResult.Failed(LinuxDebInstallError.FileUnavailable)
    } finally {
        installInProgress.set(false)
    }
}

private suspend fun installVerifiedDeb(
    debFile: File,
    fileName: String,
    options: LinuxDebInstallOptions,
    environment: LinuxDebEnvironment,
): LinuxDebInstallResult {
    currentCoroutineContext().ensureActive()
    if (!environment.isLinux) {
        return saveDebToDownloads(debFile, fileName, options, environment, LinuxDebFallbackReason.UnsupportedPlatform)
    }

    val dpkgDeb = environment.findExecutable("dpkg-deb")
    val dpkg = environment.findExecutable("dpkg")
    val aptGet = environment.findExecutable("apt-get")
    val envBin = environment.findExecutable("env")
    val pkexec = if (environment.isRoot) null else environment.findExecutable("pkexec")
    if (dpkgDeb == null || dpkg == null || aptGet == null || envBin == null || (!environment.isRoot && pkexec == null)) {
        return saveDebToDownloads(debFile, fileName, options, environment, LinuxDebFallbackReason.InstallerUnavailable)
    }

    if (!environment.isRoot &&
        environment.env("DISPLAY").isNullOrBlank() &&
        environment.env("WAYLAND_DISPLAY").isNullOrBlank()
    ) {
        return saveDebToDownloads(debFile, fileName, options, environment, LinuxDebFallbackReason.ElevationUnavailable)
    }

    val canonicalDebPath = debFile.canonicalPath
    val metadata = readDebMetadata(dpkgDeb, canonicalDebPath, environment)
        ?: return LinuxDebInstallResult.Failed(LinuxDebInstallError.InvalidDeb)

    if (metadata.architecture != "all") {
        val supported = readSupportedDebArchitectures(dpkg, environment)
            ?: return saveDebToDownloads(debFile, fileName, options, environment, LinuxDebFallbackReason.InstallerUnavailable)
        if (metadata.architecture !in supported) {
            return LinuxDebInstallResult.Failed(LinuxDebInstallError.ArchitectureMismatch)
        }
    }

    val aptCommand = listOf(
        envBin,
        "DEBIAN_FRONTEND=noninteractive",
        aptGet,
        "install",
        "-y",
        "--no-install-recommends",
        "-o", "Dpkg::Options::=--force-confdef",
        "-o", "Dpkg::Options::=--force-confold",
        "--",
        canonicalDebPath,
    )
    val installCommand = if (environment.isRoot) aptCommand else listOf(pkexec!!) + aptCommand

    currentCoroutineContext().ensureActive()
    // Once submitted, never interrupt or kill pkexec/apt-get/dpkg; keep locks held until exit.
    val output = withContext(NonCancellable) {
        environment.runInstallCommand(installCommand)
    }
    currentCoroutineContext().ensureActive()

    return when {
        output.exitCode == 0 -> LinuxDebInstallResult.Installed(metadata.packageName, metadata.version)
        !environment.isRoot && output.exitCode == PKEXEC_CANCELLED -> LinuxDebInstallResult.Cancelled
        !environment.isRoot && output.exitCode == PKEXEC_AUTH_FAILED -> {
            if (isMissingPolkitAgent(output.stderr)) {
                saveDebToDownloads(debFile, fileName, options, environment, LinuxDebFallbackReason.ElevationUnavailable)
            } else {
                LinuxDebInstallResult.Failed(LinuxDebInstallError.AuthorizationDenied, exitCode = output.exitCode)
            }
        }
        isPackageManagerLockBusy(output.stderr) -> {
            LinuxDebInstallResult.Failed(LinuxDebInstallError.PackageManagerBusy, exitCode = output.exitCode)
        }
        else -> LinuxDebInstallResult.Failed(LinuxDebInstallError.InstallFailed, exitCode = output.exitCode)
    }
}

private data class DebMetadata(
    val packageName: String,
    val version: String,
    val architecture: String,
)

private suspend fun readDebMetadata(
    dpkgDeb: String,
    canonicalDebPath: String,
    environment: LinuxDebEnvironment,
): DebMetadata? {
    val output = environment.runCommand(
        listOf(dpkgDeb, "--show", "--showformat=\${Package}\n\${Version}\n\${Architecture}\n", "--", canonicalDebPath),
        timeoutMs = 15_000L,
    )
    if (output.exitCode != 0) return null
    val lines = output.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    if (lines.size != 3) return null
    val (packageName, version, architecture) = lines
    if (packageName.any { it.isWhitespace() || it.isISOControl() } ||
        version.any { it.isWhitespace() || it.isISOControl() } ||
        architecture.any { it.isWhitespace() || it.isISOControl() }
    ) {
        return null
    }
    return DebMetadata(packageName, version, architecture)
}

private suspend fun readSupportedDebArchitectures(
    dpkg: String,
    environment: LinuxDebEnvironment,
): Set<String>? {
    val native = environment.runCommand(listOf(dpkg, "--print-architecture"), timeoutMs = 5_000L)
    if (native.exitCode != 0) return null
    val nativeArch = native.stdout.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
    val foreign = environment.runCommand(listOf(dpkg, "--print-foreign-architectures"), timeoutMs = 5_000L)
    val foreignArches = if (foreign.exitCode == 0) {
        foreign.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    } else emptyList()
    return buildSet {
        add(nativeArch)
        addAll(foreignArches)
    }
}

internal suspend fun resolveDownloadsDirectory(
    options: LinuxDebInstallOptions,
    environment: LinuxDebEnvironment,
): File? {
    options.fallbackDownloadsDirectory?.let { return it }
    val home = environment.userHome()
    if (environment.isLinux && home != null) {
        val configHome = environment.env("XDG_CONFIG_HOME")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(::File)
            ?: File(home, ".config")
        parseXdgDownloadsDir(File(configHome, "user-dirs.dirs"), home)?.let { return it }
        environment.findExecutable("xdg-user-dir")?.let { xdgUserDir ->
            val output = environment.runCommand(listOf(xdgUserDir, "DOWNLOAD"), timeoutMs = 3_000L)
            if (output.exitCode == 0) {
                val path = output.stdout.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                if (path != null && File(path).isAbsolute) return File(path)
            }
        }
    }
    return home?.let { File(it, "Downloads") }
}

internal fun parseXdgDownloadsDir(configFile: File, home: File): File? = runCatching {
    if (!configFile.isFile || configFile.length() > MAX_XDG_CONFIG_BYTES) return@runCatching null
    var resolved: File? = null
    configFile.forEachLine { rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachLine
        if (!line.startsWith("XDG_DOWNLOAD_DIR=")) return@forEachLine
        val rawValue = line.removePrefix("XDG_DOWNLOAD_DIR=").trim()
        val unquoted = if (rawValue.length >= 2 && rawValue.startsWith('"') && rawValue.endsWith('"')) {
            unescapeXdgValue(rawValue.substring(1, rawValue.length - 1))
        } else {
            rawValue
        }
        val expanded = when {
            unquoted == "\$HOME" -> home.absolutePath
            unquoted.startsWith("\$HOME/") -> File(home, unquoted.removePrefix("\$HOME/")).absolutePath
            else -> unquoted
        }
        val candidate = File(expanded)
        if (candidate.isAbsolute) resolved = candidate
    }
    resolved
}.getOrNull()

private fun unescapeXdgValue(value: String): String {
    val out = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        if (ch == '\\' && index + 1 < value.length) {
            out.append(value[index + 1])
            index += 2
        } else {
            out.append(ch)
            index++
        }
    }
    return out.toString()
}

private suspend fun saveDebToDownloads(
    source: File,
    fileName: String,
    options: LinuxDebInstallOptions,
    environment: LinuxDebEnvironment,
    reason: LinuxDebFallbackReason,
): LinuxDebInstallResult = withContext(Dispatchers.IO) {
    try {
        val rawDirectory = resolveDownloadsDirectory(options, environment)
            ?: return@withContext LinuxDebInstallResult.Failed(LinuxDebInstallError.FallbackSaveFailed)
        if (rawDirectory.exists() && !rawDirectory.isDirectory) {
            return@withContext LinuxDebInstallResult.Failed(LinuxDebInstallError.FallbackSaveFailed)
        }
        if (!rawDirectory.isDirectory && !rawDirectory.mkdirs() && !rawDirectory.isDirectory) {
            return@withContext LinuxDebInstallResult.Failed(LinuxDebInstallError.FallbackSaveFailed)
        }
        val directory = rawDirectory.canonicalFile
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val extension = if (dot > 0) fileName.substring(dot) else ""

        val tempFile = File(directory, ".kmp-updater-${UUID.randomUUID()}.part")
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            for (index in 0..MAX_DUPLICATE_SUFFIX) {
                val candidateName = if (index == 0) fileName else "$stem ($index)$extension"
                val targetPath = directory.toPath().resolve(candidateName)
                if (publishWithoutOverwrite(tempFile.toPath(), targetPath)) {
                    return@withContext LinuxDebInstallResult.SavedToDownloads(
                        savedPath = targetPath.toFile().absolutePath,
                        fileName = candidateName,
                        reason = reason,
                    )
                }
            }
            LinuxDebInstallResult.Failed(LinuxDebInstallError.FallbackSaveFailed)
        } finally {
            runCatching { tempFile.delete() }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        LinuxDebInstallResult.Failed(LinuxDebInstallError.FallbackSaveFailed)
    } catch (_: SecurityException) {
        LinuxDebInstallResult.Failed(LinuxDebInstallError.FallbackSaveFailed)
    }
}

private fun publishWithoutOverwrite(tempPath: java.nio.file.Path, targetPath: java.nio.file.Path): Boolean {
    try {
        Files.createLink(targetPath, tempPath)
        return true
    } catch (_: FileAlreadyExistsException) {
        return false
    } catch (_: UnsupportedOperationException) {
        // Filesystem does not support hard links; fall back to non-overwriting move.
    } catch (_: IOException) {
        // Some FUSE/FAT mounts throw IOException (EPERM/EXDEV/ENOTSUP) on createLink.
    }
    if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return false
    return try {
        Files.move(tempPath, targetPath)
        true
    } catch (_: FileAlreadyExistsException) {
        false
    }
}

internal fun isMissingPolkitAgent(stderr: String): Boolean {
    val lower = stderr.lowercase()
    return lower.contains("no authentication agent found") ||
        lower.contains("refusing to render service to dead parents") ||
        (lower.contains("authentication agent") && (lower.contains("unavailable") || lower.contains("cannot spawn")))
}

internal fun isPackageManagerLockBusy(stderr: String): Boolean {
    val lower = stderr.lowercase()
    return lower.contains("could not get lock") ||
        lower.contains("unable to acquire the dpkg frontend lock") ||
        lower.contains("unable to lock the administration directory") ||
        lower.contains("is locked by another process") ||
        lower.contains("waiting for cache lock")
}

private object SystemLinuxDebEnvironment : LinuxDebEnvironment {
    override val isLinux: Boolean
        get() = System.getProperty("os.name")?.equals("Linux", ignoreCase = true) == true

    override val isRoot: Boolean
        get() = isLinux && readEffectiveUid() == 0

    override fun env(name: String): String? = System.getenv(name)

    override fun userHome(): File? = System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let(::File)

    override fun findExecutable(name: String): String? {
        for (dir in STANDARD_BIN_DIRS) {
            val candidate = File(dir, name)
            if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
        }
        val path = System.getenv("PATH") ?: return null
        for (entry in path.split(File.pathSeparatorChar)) {
            if (entry.isBlank()) continue
            val candidate = File(entry, name)
            if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
        }
        return null
    }

    override suspend fun runCommand(command: List<String>, timeoutMs: Long): CommandOutput =
        runInterruptible(Dispatchers.IO) {
            val process = try {
                ProcessBuilder(command).start()
            } catch (_: IOException) {
                return@runInterruptible CommandOutput(-1, "", "")
            }
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val stdoutReader = startBoundedReader(process.inputStream, stdout)
            val stderrReader = startBoundedReader(process.errorStream, stderr)
            try {
                val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                    return@runInterruptible CommandOutput(-1, "", "timeout")
                }
                stdoutReader.join(2_000)
                stderrReader.join(2_000)
                CommandOutput(
                    exitCode = process.exitValue(),
                    stdout = stdout.toByteArray().decodeToString(),
                    stderr = stderr.toByteArray().decodeToString(),
                )
            } catch (interrupted: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                throw interrupted
            }
        }

    override suspend fun runInstallCommand(command: List<String>): CommandOutput = withContext(Dispatchers.IO) {
        val builder = ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val devNull = File("/dev/null")
        if (devNull.exists()) builder.redirectInput(devNull)
        val process = try {
            builder.start()
        } catch (_: IOException) {
            return@withContext CommandOutput(-1, "", "exec-io-error")
        }
        val stderr = ByteArrayOutputStream()
        val stderrReader = startBoundedReader(process.errorStream, stderr)
        var interrupted = false
        val exitCode = try {
            var code = -1
            while (true) {
                try {
                    code = process.waitFor()
                    break
                } catch (_: InterruptedException) {
                    // Never kill a committed pkexec/apt-get/dpkg process; finish waiting cleanly.
                    interrupted = true
                }
            }
            code
        } finally {
            runCatching { stderrReader.join(2_000) }
            if (interrupted) Thread.currentThread().interrupt()
        }
        CommandOutput(exitCode = exitCode, stdout = "", stderr = stderr.toByteArray().decodeToString())
    }
}

private fun startBoundedReader(stream: InputStream, sink: ByteArrayOutputStream): Thread =
    Thread({
        runCatching {
            stream.use { input ->
                val buffer = ByteArray(4096)
                var remaining = MAX_CAPTURE_BYTES
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (remaining > 0) {
                        val toWrite = minOf(read, remaining)
                        sink.write(buffer, 0, toWrite)
                        remaining -= toWrite
                    }
                }
            }
        }
    }, "kmp-updater-proc-io").apply {
        isDaemon = true
        start()
    }

private fun readEffectiveUid(): Int? = runCatching {
    val status = File("/proc/self/status")
    if (!status.isFile) return@runCatching null
    status.useLines { lines ->
        val uidLine = lines.firstOrNull { it.startsWith("Uid:") } ?: return@useLines null
        val parts = uidLine.removePrefix("Uid:").trim().split(Regex("\\s+"))
        parts.getOrNull(1)?.toIntOrNull()
    }
}.getOrNull()

private val INSTALL_IN_PROGRESS = AtomicBoolean(false)
private val STANDARD_BIN_DIRS = listOf("/usr/bin", "/bin", "/usr/sbin", "/sbin")
private const val PKEXEC_CANCELLED = 126
private const val PKEXEC_AUTH_FAILED = 127
private const val MAX_CAPTURE_BYTES = 64 * 1024
private const val MAX_XDG_CONFIG_BYTES = 64 * 1024L
private const val COPY_BUFFER_BYTES = 64 * 1024
private const val MAX_DUPLICATE_SUFFIX = 999
