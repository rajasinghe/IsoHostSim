package lk.cba.isohostsim.update

import lk.cba.isohostsim.BuildInfo
import lk.cba.isohostsim.data.StudioPaths
import lk.cba.isohostsim.data.model.AppSettings
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

//gimhan added — in-app updates from an internal share.

/**
 * Finds, downloads and installs a newer build published to the update share.
 *
 * The share is either a folder (a UNC path such as `\\server\share\PosTestingPlatform`, or a mounted
 * folder on Linux) or an http(s) URL. It holds `latest.json` and the installers next to it; the
 * `publishUpdate` Gradle task writes both.
 *
 * Installing hands off to a small script that waits for this process to exit, runs the native
 * installer (MSI per-user upgrade on Windows, dnf/apt through pkexec on Linux) and starts the app
 * again. The installer is what replaces the files, so settings in `~/.pos-testing-platform` are untouched.
 */
object UpdateService {

    /** Environment override, handy for testing a build against a different share. */
    const val SOURCE_ENV = "POS_TESTING_PLATFORM_UPDATE_SOURCE"

    val currentVersion: String get() = BuildInfo.VERSION

    /** Where updates come from: the Settings value, else the environment, else the build default. */
    val source: String
        get() = AppSettings.updateSource.trim().ifEmpty {
            System.getenv(SOURCE_ENV)?.trim().orEmpty().ifEmpty { BuildInfo.UPDATE_SOURCE.trim() }
        }

    private val osName = System.getProperty("os.name").orEmpty().lowercase()
    private val isWindows = osName.contains("win")
    private val isLinux = osName.contains("linux")

    /** The installed launcher, set by the jpackage launcher. Null when run from Gradle or an IDE. */
    val installedLauncher: File?
        get() = System.getProperty("jpackage.app-path")?.let(::File)?.takeIf { it.isFile }

    /** Which installer format this installation came from, or null if it can't update itself. */
    val packageKind: PackageKind? by lazy {
        val launcher = installedLauncher ?: return@lazy null
        when {
            isWindows -> PackageKind.MSI
            isLinux && succeeds("rpm", "-qf", launcher.absolutePath) -> PackageKind.RPM
            isLinux && succeeds("dpkg", "-S", launcher.absolutePath) -> PackageKind.DEB
            else -> null
        }
    }

    sealed interface CheckResult {
        data object NotConfigured : CheckResult
        data object UpToDate : CheckResult
        data class Available(val pkg: UpdatePackage, val kind: PackageKind) : CheckResult
        /** A newer version exists, but this copy can't install it (run from source, or macOS). */
        data class AvailableManualOnly(val version: String) : CheckResult
        data class Failed(val message: String) : CheckResult
    }

    fun check(): CheckResult {
        val src = source
        if (src.isEmpty()) return CheckResult.NotConfigured
        val manifest = try {
            UpdateManifest.parse(openSource(src, UpdateManifest.FILE_NAME).first.use { it.readBytes().decodeToString() })
        } catch (e: Exception) {
            return CheckResult.Failed("Could not read ${UpdateManifest.FILE_NAME} from $src: ${e.message ?: e::class.simpleName}")
        }
        val kind = packageKind
        if (kind == null) {
            // Not an installed copy: report the newest version on offer, but don't try to install.
            val newest = listOfNotNull(manifest.msi, manifest.rpm, manifest.deb)
                .maxWithOrNull { a, b -> Versions.compare(a.version, b.version) }
            return if (newest != null && Versions.isNewer(newest.version, currentVersion)) {
                CheckResult.AvailableManualOnly(newest.version)
            } else CheckResult.UpToDate
        }
        val pkg = manifest.packageFor(kind) ?: return CheckResult.UpToDate
        return if (Versions.isNewer(pkg.version, currentVersion)) CheckResult.Available(pkg, kind) else CheckResult.UpToDate
    }

    /**
     * Copies the installer into `~/.pos-testing-platform/updates`, checking its SHA-256 against the
     * manifest so a half-copied or corrupted file is never run.
     */
    fun download(pkg: UpdatePackage, onProgress: (copied: Long, total: Long) -> Unit = { _, _ -> }): File {
        val dir = File(StudioPaths.home, "updates").apply { mkdirs() }
        val name = File(pkg.file).name
        val target = File(dir, name)
        val part = File(dir, "$name.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val (stream, total) = openSource(source, pkg.file)
        stream.use { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                var copied = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    copied += n
                    onProgress(copied, total)
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(pkg.sha256.trim(), ignoreCase = true)) {
            part.delete()
            throw IllegalStateException("Checksum mismatch for $name — the file on the share is incomplete or changed. Try again.")
        }
        target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true); part.delete()
        }
        return target
    }

    /**
     * Starts the installer once this process has exited, then relaunches the app. The caller must
     * exit the app straight after this returns, or the installer will wait for it.
     */
    fun installAfterExit(installer: File, kind: PackageKind) {
        val launcher = installedLauncher ?: error("Only an installed copy can update itself.")
        val pid = ProcessHandle.current().pid()
        val dir = installer.parentFile
        val log = File(dir, "install-${installer.nameWithoutExtension}.log")
        when (kind) {
            PackageKind.MSI -> startWindowsInstall(installer, launcher, pid, dir, log)
            PackageKind.RPM, PackageKind.DEB -> startLinuxInstall(installer, kind, launcher, pid, dir, log)
        }
    }

    // ---------------------------------------------------------------- Windows

    private fun startWindowsInstall(msi: File, launcher: File, @Suppress("UNUSED_PARAMETER") pid: Long, dir: File, log: File) {
        val installDir = launcher.parentFile.absolutePath.trimEnd('\\')
        val script = File(dir, "install-update.cmd")
        // One line per step, so a failed update can be diagnosed afterwards.
        val steps = File(dir, "install-update-steps.log").apply { delete() }
        val exe = launcher.absolutePath
        script.writeText(
            listOf(
                "@echo off",
                "rem Written by POS Testing Platform to install an update. Safe to delete.",
                // Reopen this script in a minimised window, so a console doesn't pop up over the desktop.
                "if not \"%~1\"==\"min\" ( start \"Updating POS Testing Platform\" /min \"%~f0\" min & exit /b )",
                "set \"STEPS=${steps.absolutePath}\"",
                ">>\"%STEPS%\" echo %date% %time% started",
                // Wait until no copy of the app is running. Windows keeps a running program's .exe open
                // for reading only, so opening it for writing fails until every copy has exited. This
                // needs neither tasklist nor WMI, which can hang on a struggling machine. Opening for
                // append and writing nothing leaves the file untouched.
                "set /a waited=0",
                ":wait",
                "2>nul ( >>\"$exe\" (call ) ) && goto closed",
                "set /a waited+=1",
                // Give up waiting after ~90 s: the installer's Restart Manager then closes what's left.
                "if %waited% geq 90 ( >>\"%STEPS%\" echo %date% %time% app still open after 90 s, the installer will close it& goto install )",
                "ping -n 2 127.0.0.1 >nul",
                "goto wait",
                ":closed",
                ">>\"%STEPS%\" echo %date% %time% app closed",
                ":install",
                "msiexec /i \"${msi.absolutePath}\" INSTALLDIR=\"$installDir\" /passive /norestart /l*v \"${log.absolutePath}\"",
                // Redirect first: "code 0>>file" would be read as a redirect of stream 0.
                ">>\"%STEPS%\" echo %date% %time% installer finished with code %errorlevel%",
                "start \"\" \"$exe\"",
                "exit",
            ).joinToString("\r\n", postfix = "\r\n"),
        )

        // The jpackage launcher runs the JVM inside a job object that kills every child process when
        // the app exits, so a plain ProcessBuilder child would die before it could install anything.
        // Explorer opens the script from the desktop shell, outside that job. WMI is the fallback.
        fun started(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (steps.isFile && steps.readText().contains("started")) return true
                Thread.sleep(250)
            }
            return false
        }
        runCatching { ProcessBuilder("explorer.exe", script.absolutePath).start() }
        if (started(15_000)) return

        runCatching {
            val cmdLine = "cmd.exe /c \"${script.absolutePath}\"".replace("'", "''")
            val ps = "\$r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = '$cmdLine' }; " +
                "exit [int]\$r.ReturnValue"
            val encoded = Base64.getEncoder().encodeToString(ps.toByteArray(Charsets.UTF_16LE))
            val proc = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            // Never block the app on a hung WMI call.
            if (!proc.waitFor(30, TimeUnit.SECONDS)) proc.destroyForcibly()
        }
        if (started(15_000)) return
        throw IllegalStateException("Could not start the installer. You can run it yourself: ${msi.absolutePath}")
    }

    // ---------------------------------------------------------------- Linux

    private fun startLinuxInstall(pkg: File, kind: PackageKind, launcher: File, pid: Long, dir: File, log: File) {
        // The launcher is <install dir>/bin/<name>.
        val install = linuxInstallCommand(pkg, kind, launcher.absoluteFile.parentFile.parentFile)
        val script = File(dir, "install-update.sh")
        script.writeText(
            """
            |#!/bin/sh
            |# Written by POS Testing Platform to install an update. Safe to delete.
            |while kill -0 $pid 2>/dev/null; do sleep 1; done
            |$install
            |nohup ${shellQuote(launcher.absolutePath)} >/dev/null 2>&1 &
            |""".trimMargin(),
        )
        script.setExecutable(true)
        ProcessBuilder("setsid", "-f", "sh", script.absolutePath)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
    }

    /**
     * The command that installs a downloaded Linux package, behind a single password prompt.
     * pkexec shows the desktop's prompt; dnf and apt treat a newer local package as an upgrade.
     *
     * RPM: the RPM jpackage builds removes the app menu entry in its uninstall script without
     * checking for an upgrade. RPM runs the old package's uninstall script after the new package's
     * install script, so an upgrade deletes the entry the new version has just added. Installing the
     * entry again from the app's own .desktop file, after the upgrade, puts it back. Only the app's
     * file sits directly in lib; the bundled runtime's .desktop files are in a subfolder.
     *
     * DEB runs the old package's prerm before the new postinst, so the entry survives as it is.
     */
    internal fun linuxInstallCommand(pkg: File, kind: PackageKind, installDir: File): String = when (kind) {
        PackageKind.RPM -> {
            val script = "dnf install -y \"\$1\" || rpm -U \"\$1\"; s=\$?; " +
                "for f in \"\$2\"/lib/*.desktop; do [ -f \"\$f\" ] && xdg-desktop-menu install \"\$f\"; done; " +
                "exit \$s"
            "pkexec sh -c ${shellQuote(script)} sh ${shellQuote(pkg.absolutePath)} ${shellQuote(installDir.absolutePath)}"
        }
        else -> "pkexec apt-get install -y ${shellQuote(pkg.absolutePath)}"
    }

    /** Quotes a value for sh, so spaces and quotes in it stay part of one word. */
    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    // ---------------------------------------------------------------- source access

    private fun isUrl(src: String) = src.startsWith("http://", true) || src.startsWith("https://", true)

    private fun resolveUrl(src: String, name: String): URI = URI(src.trimEnd('/') + "/").resolve(name)

    /** Opens [name] under [src]; the size is -1 when the server doesn't say. */
    private fun openSource(src: String, name: String): Pair<InputStream, Long> =
        if (isUrl(src)) {
            val conn = resolveUrl(src, name).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.useCaches = false
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode} for $name")
            conn.inputStream to conn.contentLengthLong
        } else {
            val file = File(src, name)
            file.inputStream() to file.length()
        }

    private fun succeeds(vararg cmd: String): Boolean = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)
}
