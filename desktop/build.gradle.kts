import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    jvm()

    sourceSets {
        jvmMain.dependencies {
            implementation(project(":core"))
            implementation(project(":ui"))
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.kotlinx.serialization.json)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.core)
        }
    }

    jvmToolchain(17)
}

compose.desktop {
    application {
        mainClass = "ec0.desktop.MainKt"
        jvmArgs(
            "-XX:+UseG1GC",
            "-XX:+UseStringDeduplication",
            "-XX:MaxRAMPercentage=25.0",
        )
        buildTypes.release.proguard {
            isEnabled.set(true)
            optimize.set(true)
            obfuscate.set(false)
            configurationFiles.from(project.file("proguard-rules.pro"))
        }
        nativeDistributions {
            // Minimal jlink runtime modules required by Compose Desktop + HTTP receiver + crypto.
            modules(
                "java.desktop",
                "java.logging",
                "java.management",
                "java.naming",
                "java.prefs",
                "jdk.crypto.ec",
                "jdk.httpserver",
                "jdk.unsupported",
            )
            targetFormats(
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Deb,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Rpm,
            )
            packageName = "ec0"
            packageVersion = "1.0.0"
            description = "Apple-grade Continuity Ecosystem for Android and Linux"
            vendor = "ec0"
            // Packages platform-specific native resources (e.g. desktop/resources/linux-x64/ec0d)
            // directly into /opt/ec0/lib/app/resources/ inside .deb, .rpm, and distributables.
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            linux {
                debMaintainer = "ARYAN007H <ARYAN007H@users.noreply.github.com>"
                menuGroup = "Network"
                appCategory = "Network"
            }
        }
    }
}

// Ensure bundled native resources (ec0d, ec0-mcp, and ec0-relay) retain +x permissions in staging & distributables.
tasks.matching { it.name.contains("AppResources", ignoreCase = true) || it.name == "createReleaseDistributable" }.configureEach {
    doLast {
        layout.buildDirectory.dir("compose").get().asFile
            .walkTopDown()
            .filter { it.isFile && (it.name == "ec0d" || it.name == "ec0-mcp" || it.name == "ec0-relay") }
            .forEach { it.setExecutable(true, false) }
    }
}

// OpenJDK 17 jpackage LinuxDebBundler resets files under /opt/ec0/lib/app/resources/ to 0644.
// Repack the generated .deb with:
//   - 0755 on ec0d, ec0-mcp, ec0-relay + /opt/ec0/bin/* and /usr/bin/* symlinks
//   - systemd user unit (/usr/lib/systemd/user/ec0d.service)
//   - udev uinput rule (/lib/udev/rules.d/99-ec0-uinput.rules)
//   - Debian 12 / Ubuntu 22.04+ compatible library alternatives for *t64 transitions
tasks.matching { it.name == "packageReleaseDeb" }.configureEach {
    doLast {
        val debDir = layout.buildDirectory.dir("compose/binaries/main-release/deb").get().asFile
        if (!debDir.isDirectory) return@doLast
        debDir.listFiles { f -> f.isFile && f.extension == "deb" }?.forEach { debFile ->
            val stageDir = File(debDir, ".repack-${debFile.nameWithoutExtension}")
            stageDir.deleteRecursively()
            fun execCmd(vararg args: String) {
                val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
                val output = proc.inputStream.bufferedReader().readText()
                val exit = proc.waitFor()
                if (exit != 0) {
                    error("Command '${args.joinToString(" ")}' failed (exit $exit): $output")
                }
            }
            execCmd("dpkg-deb", "-R", debFile.absolutePath, stageDir.absolutePath)
            val optBinDir = File(stageDir, "opt/ec0/bin")
            val usrBinDir = File(stageDir, "usr/bin")
            usrBinDir.mkdirs()
            if (File(optBinDir, "ec0").isFile) {
                execCmd("ln", "-sfn", "/opt/ec0/bin/ec0", File(usrBinDir, "ec0").absolutePath)
            }
            listOf("ec0d", "ec0-mcp", "ec0-relay").forEach { nativeBin ->
                val packaged = File(stageDir, "opt/ec0/lib/app/resources/$nativeBin")
                if (packaged.isFile) {
                    execCmd("chmod", "0755", packaged.absolutePath)
                    optBinDir.mkdirs()
                    execCmd("ln", "-sfn", "../lib/app/resources/$nativeBin", File(optBinDir, nativeBin).absolutePath)
                    execCmd("ln", "-sfn", "/opt/ec0/bin/$nativeBin", File(usrBinDir, nativeBin).absolutePath)
                }
            }
            val systemdSrc = rootProject.file("packaging/systemd/ec0d.service")
            if (systemdSrc.isFile) {
                val unitDir = File(stageDir, "usr/lib/systemd/user")
                unitDir.mkdirs()
                val unitDst = File(unitDir, "ec0d.service")
                systemdSrc.copyTo(unitDst, overwrite = true)
                execCmd("chmod", "0644", unitDst.absolutePath)
            }
            val udevSrc = rootProject.file("packaging/udev/99-ec0-uinput.rules")
            if (udevSrc.isFile) {
                val udevDir = File(stageDir, "lib/udev/rules.d")
                udevDir.mkdirs()
                val udevDst = File(udevDir, "99-ec0-uinput.rules")
                udevSrc.copyTo(udevDst, overwrite = true)
                execCmd("chmod", "0644", udevDst.absolutePath)
            }
            // Relax Ubuntu 24.04 t64 transitional library names so the .deb installs on Debian 12 / Ubuntu 22.04 LTS too.
            val controlFile = File(stageDir, "DEBIAN/control")
            if (controlFile.isFile) {
                val updated = controlFile.readText()
                    .replace(Regex("""\blibasound2t64\b(?!\s*\|)"""), "libasound2t64 | libasound2")
                    .replace(Regex("""\blibpng16-16t64\b(?!\s*\|)"""), "libpng16-16t64 | libpng16-16")
                controlFile.writeText(updated)
            }
            execCmd("dpkg-deb", "--root-owner-group", "-b", stageDir.absolutePath, debFile.absolutePath)
            stageDir.deleteRecursively()
        }
    }
}

// Mirror the .deb post-processing for .rpm packages so Fedora/openSUSE/RHEL installs
// also receive 0755 native binaries, /usr/bin/* symlinks, systemd user unit, and udev rule.
tasks.matching { it.name == "packageReleaseRpm" }.configureEach {
    doLast {
        val rpmDir = layout.buildDirectory.dir("compose/binaries/main-release/rpm").get().asFile
        if (!rpmDir.isDirectory) return@doLast
        fun hasTool(name: String): Boolean = runCatching {
            ProcessBuilder("which", name).redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
        if (!hasTool("rpm2cpio") || !hasTool("cpio") || !hasTool("rpmbuild")) {
            logger.warn("Skipping RPM post-processing: rpm2cpio/cpio/rpmbuild not available")
            return@doLast
        }
        rpmDir.listFiles { f -> f.isFile && f.extension == "rpm" }?.forEach { rpmFile ->
            val workDir = File(rpmDir, ".repack-${rpmFile.nameWithoutExtension}")
            workDir.deleteRecursively()
            val rootDir = File(workDir, "root").apply { mkdirs() }
            val topDir = File(workDir, "rpmbuild").apply { mkdirs() }
            fun execCmd(vararg args: String, dir: File = workDir): String {
                val proc = ProcessBuilder(*args).directory(dir).redirectErrorStream(true).start()
                val output = proc.inputStream.bufferedReader().readText()
                val exit = proc.waitFor()
                if (exit != 0) {
                    error("Command '${args.joinToString(" ")}' failed (exit $exit): $output")
                }
                return output
            }
            val extractProc = ProcessBuilder("sh", "-c", "rpm2cpio \"\$1\" | cpio -idmu --quiet", "sh", rpmFile.absolutePath)
                .directory(rootDir)
                .redirectErrorStream(true)
                .start()
            val extractOut = extractProc.inputStream.bufferedReader().readText()
            if (extractProc.waitFor() != 0) {
                error("RPM extract failed: $extractOut")
            }
            val optBinDir = File(rootDir, "opt/ec0/bin")
            val usrBinDir = File(rootDir, "usr/bin").apply { mkdirs() }
            if (File(optBinDir, "ec0").isFile) {
                execCmd("ln", "-sfn", "/opt/ec0/bin/ec0", File(usrBinDir, "ec0").absolutePath)
            }
            listOf("ec0d", "ec0-mcp", "ec0-relay").forEach { nativeBin ->
                val packaged = File(rootDir, "opt/ec0/lib/app/resources/$nativeBin")
                if (packaged.isFile) {
                    execCmd("chmod", "0755", packaged.absolutePath)
                    optBinDir.mkdirs()
                    execCmd("ln", "-sfn", "../lib/app/resources/$nativeBin", File(optBinDir, nativeBin).absolutePath)
                    execCmd("ln", "-sfn", "/opt/ec0/bin/$nativeBin", File(usrBinDir, nativeBin).absolutePath)
                }
            }
            val systemdSrc = rootProject.file("packaging/systemd/ec0d.service")
            if (systemdSrc.isFile) {
                val unitDir = File(rootDir, "usr/lib/systemd/user").apply { mkdirs() }
                val unitDst = File(unitDir, "ec0d.service")
                systemdSrc.copyTo(unitDst, overwrite = true)
                execCmd("chmod", "0644", unitDst.absolutePath)
            }
            val udevSrc = rootProject.file("packaging/udev/99-ec0-uinput.rules")
            if (udevSrc.isFile) {
                val udevDir = File(rootDir, "lib/udev/rules.d").apply { mkdirs() }
                val udevDst = File(udevDir, "99-ec0-uinput.rules")
                udevSrc.copyTo(udevDst, overwrite = true)
                execCmd("chmod", "0644", udevDst.absolutePath)
            }

            val rpmName = execCmd("rpm", "-qp", "--qf", "%{NAME}", rpmFile.absolutePath).trim().ifEmpty { "ec0" }
            val rpmVersion = execCmd("rpm", "-qp", "--qf", "%{VERSION}", rpmFile.absolutePath).trim().ifEmpty { "1.0.0" }
            val rpmRelease = execCmd("rpm", "-qp", "--qf", "%{RELEASE}", rpmFile.absolutePath).trim().ifEmpty { "1" }
            val rpmSummary = execCmd("rpm", "-qp", "--qf", "%{SUMMARY}", rpmFile.absolutePath).trim()
                .ifEmpty { "Apple-grade Continuity Ecosystem for Android and Linux" }
            val rpmLicense = execCmd("rpm", "-qp", "--qf", "%{LICENSE}", rpmFile.absolutePath).trim().ifEmpty { "GPL-3.0-only" }

            val fileEntries = mutableListOf<String>()
            Files.walk(rootDir.toPath()).use { stream ->
                stream.forEach { p ->
                    if (p != rootDir.toPath() && (Files.isSymbolicLink(p) || Files.isRegularFile(p))) {
                        val rel = "/" + rootDir.toPath().relativize(p).toString().replace('\\', '/')
                        fileEntries.add("\"$rel\"")
                    }
                }
            }
            val specFile = File(workDir, "ec0-repack.spec")
            specFile.writeText(
                buildString {
                    appendLine("%define _build_id_links none")
                    appendLine("%define __os_install_post %{nil}")
                    appendLine("AutoReqProv: no")
                    appendLine("Name: $rpmName")
                    appendLine("Version: $rpmVersion")
                    appendLine("Release: $rpmRelease")
                    appendLine("Summary: $rpmSummary")
                    appendLine("License: $rpmLicense")
                    appendLine()
                    appendLine("%description")
                    appendLine(rpmSummary)
                    appendLine()
                    appendLine("%install")
                    appendLine("mkdir -p %{buildroot}")
                    appendLine("cp -a \"${rootDir.absolutePath}/.\" %{buildroot}/")
                    appendLine()
                    appendLine("%files")
                    fileEntries.sorted().forEach { appendLine(it) }
                },
            )
            execCmd(
                "rpmbuild",
                "-bb",
                "--define",
                "_topdir ${topDir.absolutePath}",
                "--define",
                "_rpmdir ${topDir.absolutePath}/RPMS",
                specFile.absolutePath,
            )
            val rebuilt = File(topDir, "RPMS").walkTopDown().firstOrNull { it.isFile && it.extension == "rpm" }
                ?: error("rpmbuild produced no output RPM for ${rpmFile.name}")
            rebuilt.copyTo(rpmFile, overwrite = true)
            workDir.deleteRecursively()
        }
    }
}

// ProGuard rewrites bytecode inside signed third-party JARs (notably bcprov-jdk18on for ML-KEM-768),
// invalidating their original META-INF/*.SF/*.DSA signatures. Strip stale signatures and manifest
// digests from ProGuard output JARs so the JVM JarVerifier loads lightweight ML-KEM classes cleanly.
tasks.matching { it.name == "proguardReleaseJars" }.configureEach {
    doLast {
        val proguardDir = layout.buildDirectory.dir("compose/tmp/main-release/proguard").get().asFile
        if (!proguardDir.isDirectory) return@doLast
        proguardDir.listFiles { f -> f.isFile && f.extension == "jar" }?.forEach { jarFile ->
            val hasSignature = ZipFile(jarFile).use { zf ->
                zf.entries().asSequence().any { e ->
                    val name = e.name.uppercase()
                    name.startsWith("META-INF/") && (
                        name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA") || name.endsWith(".EC")
                    )
                }
            }
            if (!hasSignature) return@forEach
            val tmpFile = File(jarFile.parentFile, "${jarFile.name}.unsigned.tmp")
            ZipFile(jarFile).use { zf ->
                ZipOutputStream(tmpFile.outputStream().buffered()).use { zos ->
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val upper = entry.name.uppercase()
                        if (upper.startsWith("META-INF/") && (
                                upper.endsWith(".SF") ||
                                    upper.endsWith(".DSA") ||
                                    upper.endsWith(".RSA") ||
                                    upper.endsWith(".EC") ||
                                    upper == "META-INF/SERVICES/JAVA.SECURITY.PROVIDER"
                            )
                        ) {
                            continue
                        }
                        if (upper == "META-INF/MANIFEST.MF") {
                            // Keep only the main manifest section (drop per-entry SHA-256-Digest stanzas).
                            val raw = zf.getInputStream(entry).bufferedReader().readText()
                            val mainSection = raw.split(Regex("\r?\n\r?\n"), limit = 2).first().trimEnd() + "\r\n\r\n"
                            zos.putNextEntry(ZipEntry(entry.name))
                            zos.write(mainSection.toByteArray(Charsets.UTF_8))
                            zos.closeEntry()
                            continue
                        }
                        val copy = ZipEntry(entry.name)
                        zos.putNextEntry(copy)
                        if (!entry.isDirectory) {
                            zf.getInputStream(entry).use { it.copyTo(zos) }
                        }
                        zos.closeEntry()
                    }
                }
            }
            if (!tmpFile.renameTo(jarFile)) {
                tmpFile.copyTo(jarFile, overwrite = true)
                tmpFile.delete()
            }
        }
    }
}
