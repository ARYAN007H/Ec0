import java.io.File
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
            implementation(project(":core")) {
                // Desktop app uses pure-Kotlin sockets/WS/Ktor — drop unused gRPC/protobuf/guava bloat (~10 MB).
                exclude(group = "io.grpc")
                exclude(group = "com.google.protobuf")
                exclude(module = "synergy-proto")
            }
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

// Ensure bundled native resources (e.g. ec0d) retain +x permissions in staging & distributables.
tasks.matching { it.name.contains("AppResources", ignoreCase = true) || it.name == "createReleaseDistributable" }.configureEach {
    doLast {
        layout.buildDirectory.dir("compose").get().asFile
            .walkTopDown()
            .filter { it.isFile && it.name == "ec0d" }
            .forEach { it.setExecutable(true, false) }
    }
}

// OpenJDK 17 jpackage LinuxDebBundler resets files under /opt/ec0/lib/app/resources/ to 0644.
// Repack the generated .deb with 0755 on ec0d, a convenience /opt/ec0/bin/ec0d symlink, and
// the systemd user service unit so `ec0d` executes cleanly on Debian/Ubuntu out of the box.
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
            val packagedEc0d = File(stageDir, "opt/ec0/lib/app/resources/ec0d")
            if (packagedEc0d.isFile) {
                execCmd("chmod", "0755", packagedEc0d.absolutePath)
                val binDir = File(stageDir, "opt/ec0/bin")
                binDir.mkdirs()
                execCmd("ln", "-sfn", "../lib/app/resources/ec0d", File(binDir, "ec0d").absolutePath)
            }
            val systemdSrc = rootProject.file("packaging/systemd/ec0d.service")
            if (systemdSrc.isFile) {
                val unitDir = File(stageDir, "usr/lib/systemd/user")
                unitDir.mkdirs()
                val unitDst = File(unitDir, "ec0d.service")
                systemdSrc.copyTo(unitDst, overwrite = true)
                execCmd("chmod", "0644", unitDst.absolutePath)
            }
            execCmd("dpkg-deb", "--root-owner-group", "-b", stageDir.absolutePath, debFile.absolutePath)
            stageDir.deleteRecursively()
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
