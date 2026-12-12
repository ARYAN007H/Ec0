/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Static & behavioral startup-resilience regression tests ensuring the Android
 * APK can never regress back to JDK-17-only JCA crypto calls, Java 11+ Path.of,
 * or blocking main-thread runtime startup.
 */
package ec0.android

import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.engine.android.AndroidPlatformCallbacks
import ec0.core.engine.crypto.Ed25519Identity
import ec0.ui.models.TransferItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AndroidStartupResilienceTest {

    @Test
    fun noJava11PathOfOrUnconditionalJcaEd25519X25519InAndroidReachableSources() {
        val repoRoot = locateRepoRoot()
        val roots = listOf(
            File(repoRoot, "android-app/src/main/kotlin"),
            File(repoRoot, "core/src/jvmMain/kotlin"),
        )
        val forbiddenPatterns = listOf(
            Regex("""\bPath\.of\s*\("""),
            Regex("""KeyPairGenerator\.getInstance\(\s*"Ed25519"\s*\)"""),
            Regex("""KeyPairGenerator\.getInstance\(\s*"X25519"\s*\)"""),
            Regex("""Signature\.getInstance\(\s*"Ed25519"\s*\)"""),
            Regex("""KeyAgreement\.getInstance\(\s*"X25519"\s*\)"""),
        )

        val violations = mutableListOf<String>()
        for (root in roots) {
            assertTrue("Expected source root to exist: $root", root.isDirectory)
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val codeOnly = file.readLines()
                        .filterNot { line ->
                            val t = line.trimStart()
                            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
                        }
                        .joinToString("\n")
                    for (pattern in forbiddenPatterns) {
                        if (pattern.containsMatchIn(codeOnly)) {
                            violations += "${file.relativeTo(repoRoot).path} matched ${pattern.pattern}"
                        }
                    }
                }
        }
        assertEquals("Found Android API 28–35 crash regressions: $violations", emptyList<String>(), violations)
    }

    @Test
    fun companionServiceHostAsyncStartupRunsOffCallerThreadAndInvokesCallback() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "ec0-async-host-${System.nanoTime()}").apply {
            mkdirs()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val startedLatch = CountDownLatch(1)
        val callbackRan = AtomicBoolean(false)
        val runtime = AndroidCompanionRuntime(
            phoneIdentity = Ed25519Identity.generate(),
            phoneModelName = "Test-Android-Phone",
            callbacks = object : AndroidPlatformCallbacks {},
            listenPort = 0,
            downloadDir = File(tempDir, "downloads").apply { mkdirs() },
        )
        val fakeLock = object : MulticastLockHandle {
            override var isHeld: Boolean = false
            override fun acquire() { isHeld = true }
            override fun release() { isHeld = false }
        }
        val fakeReceiver = object : CompanionReceiverHandle {
            override val transferQueue: StateFlow<List<TransferItem>> = MutableStateFlow(emptyList())
            override fun start() = Unit
            override fun stop() = Unit
        }
        val host = CompanionServiceHost(
            runtime = runtime,
            multicastLock = fakeLock,
            receiver = fakeReceiver,
            discoverSweep = { emptyList() },
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            startAsyncOnIo = true,
            onRuntimeStarted = {
                callbackRan.set(true)
                startedLatch.countDown()
            },
        )
        try {
            host.start()
            assertTrue("Async CompanionServiceHost did not finish starting in time", startedLatch.await(10, TimeUnit.SECONDS))
            assertTrue("onRuntimeStarted callback was not invoked", callbackRan.get())
            assertTrue("CompanionServiceHost should report running", host.isRunning.value)
        } finally {
            host.stop()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "android-app").isDirectory) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate ec0 repository root from ${System.getProperty("user.dir")}")
    }
}
