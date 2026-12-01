package lk.cba.isohostsim.update

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinuxInstallCommandTest {

    private val pkg = File("/home/qa user/updates/pos-testing-platform-1.1.5-1.x86_64.rpm")
    private val installDir = File("/opt/pos testing's platform")

    @Test fun `rpm update asks for the password once and restores the menu entry`() {
        val cmd = UpdateService.linuxInstallCommand(pkg, PackageKind.RPM, installDir)
        assertEquals(1, Regex("pkexec").findAll(cmd).count(), cmd)
        assertTrue("xdg-desktop-menu install" in cmd, cmd)
        assertTrue("'/home/qa user/updates/pos-testing-platform-1.1.5-1.x86_64.rpm'" in cmd, cmd)
        assertTrue("'/opt/pos testing'\\''s platform'" in cmd, cmd)
    }

    @Test fun `deb update is unchanged`() {
        assertEquals(
            "pkexec apt-get install -y '/home/qa user/updates/pos-testing-platform-1.1.5-1.x86_64.rpm'",
            UpdateService.linuxInstallCommand(pkg, PackageKind.DEB, installDir),
        )
    }

    /** Runs the real command with stand-ins for pkexec, dnf, rpm and xdg-desktop-menu. */
    private fun runWithStubs(dnfExit: Int): Pair<Int, List<String>> {
        val root = Files.createTempDirectory("linux-install").toFile()
        try {
            val bin = File(root, "bin").apply { mkdirs() }
            val log = File(root, "calls.log")
            fun stub(name: String, body: String) = File(bin, name).apply {
                writeText("#!/bin/sh\n$body\n")
                setExecutable(true)
            }
            stub("pkexec", "exec \"\$@\"")
            stub("dnf", "echo \"dnf \$*\" >> '${log.path}'; exit $dnfExit")
            stub("rpm", "echo \"rpm \$*\" >> '${log.path}'; exit 0")
            stub("xdg-desktop-menu", "echo \"xdg-desktop-menu \$*\" >> '${log.path}'")
            val app = File(root, "opt/pos testing's platform")
            File(app, "lib/runtime/legal").mkdirs()
            File(app, "lib/pos-testing-platform-POS_Testing_Platform.desktop").writeText("[Desktop Entry]\n")
            File(app, "lib/runtime/legal/java.desktop").writeText("legal\n")
            val rpmFile = File(root, "updates dir/pos-testing-platform-1.1.5-1.x86_64.rpm")

            val cmd = UpdateService.linuxInstallCommand(rpmFile, PackageKind.RPM, app)
            val proc = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true)
                .apply { environment()["PATH"] = bin.path + File.pathSeparator + System.getenv("PATH") }
                .start()
            proc.inputStream.readBytes()
            val exit = proc.waitFor()
            val calls = if (log.exists()) log.readLines() else emptyList()
            return exit to calls.map { it.replace(root.path, "<root>") }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `rpm command installs the package then reinstalls only the app's menu entry`() {
        if (!File("/bin/sh").exists()) return
        val (exit, calls) = runWithStubs(dnfExit = 0)
        assertEquals(0, exit)
        assertEquals(
            listOf(
                "dnf install -y <root>/updates dir/pos-testing-platform-1.1.5-1.x86_64.rpm",
                "xdg-desktop-menu install <root>/opt/pos testing's platform/lib/pos-testing-platform-POS_Testing_Platform.desktop",
            ),
            calls,
        )
    }

    @Test fun `rpm command falls back to rpm -U when dnf fails`() {
        if (!File("/bin/sh").exists()) return
        val (exit, calls) = runWithStubs(dnfExit = 1)
        assertEquals(0, exit)
        assertEquals("rpm -U <root>/updates dir/pos-testing-platform-1.1.5-1.x86_64.rpm", calls[1])
        assertTrue(calls.last().startsWith("xdg-desktop-menu install"), calls.toString())
    }
}
