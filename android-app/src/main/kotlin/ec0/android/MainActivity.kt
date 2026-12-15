/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * ec0 Android Activity shell:
 *   - Hosts [AndroidAppState] with graceful startup recovery UI.
 *   - Routes between [AndroidOnboardingScreen], [RemoteInputScreen],
 *     [PairedDevicesScreen], [ContinuityCaptureSheet], and shared [Ec0App].
 *   - Handles permissions, MediaProjection grants, Share Sheet intents,
 *     and foreground clipboard sync.
 */
package ec0.android

import android.Manifest
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ec0.ui.Ec0App
import ec0.ui.theme.Ec0Seed
import ec0.ui.theme.Ec0Theme
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class MainActivity : ComponentActivity() {
    private var appState: AndroidAppState? = null
    private var scope: CoroutineScope? = null
    private var pendingPick: ((Any?) -> Unit)? = null

    private val pickFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val payload: Any? = when (uris.size) {
            0 -> null
            1 -> uris.first()
            else -> uris
        }
        pendingPick?.invoke(payload)
        pendingPick = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        appState?.onCameraPermissionResult(
            granted = granted,
            shouldShowRationale = runCatching {
                shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
            }.getOrDefault(false),
        )
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            Ec0CompanionService.startProjectionMirrorWithGrant(result.resultCode, data)
        } else {
            Ec0CompanionService.dismissPendingProjectionMirror()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { requestPostNotificationsIfNeeded() }

        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            android.util.Log.e("ec0.MainActivity", "Unhandled coroutine error", throwable)
        }
        val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)
        scope = activityScope
        val settingsStore = AndroidSettingsStore(applicationContext.ec0SettingsDataStore)
        val ec0StoreDir = File(applicationContext.filesDir, "ec0")
        val stateResult = runCatching {
            AndroidAppState(
                context = applicationContext,
                scope = activityScope,
                settingsStore = settingsStore,
                ec0StoreDir = ec0StoreDir,
            )
        }
        val state = stateResult.getOrNull()
        if (state == null) {
            val errMsg = stateResult.exceptionOrNull()?.let { "${it::class.simpleName}: ${it.message.orEmpty()}" }
                ?: "Unexpected initialization error"
            android.util.Log.e("ec0.MainActivity", "Startup recovery triggered: $errMsg", stateResult.exceptionOrNull())
            setContent {
                val systemDark = isSystemInDarkTheme()
                Ec0Theme(dark = systemDark) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Text(
                                text = "ec0 couldn't finish starting",
                                style = MaterialTheme.typography.headlineSmall,
                            )
                            Text(
                                text = "Something on this device blocked local startup. Tap Retry to start cleanly.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = errMsg.take(220),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Button(onClick = { recreate() }) {
                                Text("Retry")
                            }
                        }
                    }
                }
            }
            return
        }
        appState = state
        val activityRef = WeakReference<android.app.Activity>(this)
        state.biometricActivityProvider = { activityRef.get() }
        state.cameraRequestHandler = {
            runCatching { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
        }
        runCatching { state.handleSharedIntent(intent) }

        setContent {
            val settings by state.settings.collectAsState()
            val trustedPeerCount by state.trustedPeerCount.collectAsState()
            val systemDark = isSystemInDarkTheme()
            var onboardingCompleted by rememberSaveable { mutableStateOf(false) }
            var hadTrustedPeer by rememberSaveable { mutableStateOf(trustedPeerCount > 0) }
            LaunchedEffect(trustedPeerCount) {
                if (trustedPeerCount > 0) {
                    hadTrustedPeer = true
                } else if (hadTrustedPeer) {
                    hadTrustedPeer = false
                    onboardingCompleted = false
                }
            }
            val showRemoteInput by state.showRemoteInput.collectAsState()
            val showDeviceManagement by state.showDeviceManagement.collectAsState()
            val mediaSession by state.mediaSession.collectAsState()
            val pendingProjection by Ec0CompanionService.pendingProjectionMirror.collectAsState()

            LaunchedEffect(pendingProjection) {
                if (pendingProjection != null) {
                    val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
                    if (mgr != null) {
                        runCatching { mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent()) }
                    }
                }
            }

            val showPhoneOnboarding = trustedPeerCount == 0 && !onboardingCompleted
            val effectiveDark = settings.darkTheme ?: systemDark
            SideEffect {
                runCatching {
                    val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !effectiveDark
                    controller.isAppearanceLightNavigationBars = !effectiveDark
                }
            }
            val dynamicScheme = remember(effectiveDark, settings.dynamicColor) {
                if (settings.dynamicColor) {
                    buildAndroidDynamicColorScheme(this@MainActivity, effectiveDark)
                } else {
                    null
                }
            }

            if (showRemoteInput) {
                Ec0Theme(
                    dark = effectiveDark,
                    seed = Ec0Seed.fromId(settings.themeSeed),
                    dynamicColorScheme = dynamicScheme,
                ) {
                    RemoteInputScreen(
                        node = state.companionRuntime.node,
                        connectedPeerId = state.connectedDesktopDeviceId.collectAsState().value,
                        peerCapabilities = state.desktopCapabilities.collectAsState().value,
                        onClose = { state.showRemoteInput.value = false },
                        mediaSession = mediaSession,
                        onMediaControl = { action, vol -> state.sendMediaControl(action, vol) },
                    )
                }
                return@setContent
            }
            if (showDeviceManagement) {
                Ec0Theme(
                    dark = effectiveDark,
                    seed = Ec0Seed.fromId(settings.themeSeed),
                    dynamicColorScheme = dynamicScheme,
                ) {
                    PairedDevicesScreen(
                        peers = state.peerManagement.peers.collectAsState().value,
                        onUnpair = { state.peerManagement.unpair(it) },
                        onSetCapability = { deviceId, wireName, granted ->
                            state.peerManagement.setCapability(deviceId, wireName, granted)
                        },
                        onClose = { state.showDeviceManagement.value = false },
                    )
                }
                return@setContent
            }

            val incomingCapture by Ec0CompanionService.incomingCaptureRequest.collectAsState()
            val incomingUnlock by state.companionRuntime.node.biometricUnlockService.incomingChallenge.collectAsState()
            LaunchedEffect(incomingUnlock?.challengeHex) {
                if (incomingUnlock != null) {
                    state.respondBiometricUnlock(approved = true)
                }
            }

            if (incomingCapture != null) {
                Ec0Theme(
                    dark = effectiveDark,
                    seed = Ec0Seed.fromId(settings.themeSeed),
                    dynamicColorScheme = dynamicScheme,
                ) {
                    ContinuityCaptureSheet(
                        request = incomingCapture!!,
                        onDeliver = { result, onComplete ->
                            Ec0CompanionService.deliverCaptureResultAsync(result, onComplete)
                        },
                        onCancel = { Ec0CompanionService.cancelCaptureRequest() },
                    )
                }
                return@setContent
            }

            if (showPhoneOnboarding) {
                Ec0Theme(
                    dark = effectiveDark,
                    seed = Ec0Seed.fromId(settings.themeSeed),
                    dynamicColorScheme = dynamicScheme,
                ) {
                    AndroidOnboardingScreen(
                        state = state,
                        onContinueToApp = { onboardingCompleted = true },
                    )
                }
            } else {
                Ec0App(
                    bridge = state,
                    pickFile = { onPicked ->
                        pendingPick = onPicked
                        pickFileLauncher.launch(arrayOf("*/*"))
                    },
                    compact = true,
                    dynamicColorScheme = dynamicScheme,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        appState?.handleSharedIntent(intent)
    }

    private fun requestPostNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = runCatching {
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            }.getOrDefault(true)
            if (!granted) {
                runCatching {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Ec0CompanionService.onMainActivityFocusChanged(focused = true)
        appState?.refreshCameraGrant(
            shouldShowRationale = runCatching {
                shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
            }.getOrDefault(false),
        )
        appState?.refreshSetupChecksNow()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) readClipboardFromActivityAndPush()
    }

    private fun readClipboardFromActivityAndPush() {
        val clip = runCatching {
            (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip
        }.getOrNull() ?: return
        if (clip.itemCount == 0) return
        val description = clip.description
        val sensitive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null && appState?.settings?.value?.autoRelayScreenshots != false) {
            val mime = (0 until description.mimeTypeCount)
                .map { description.getMimeType(it) }
                .firstNotNullOfOrNull { ClipboardImagePolicy.normalizeSupportedImageMime(it) }
                ?: runCatching { contentResolver.getType(uri) }
                    .getOrNull()
                    ?.let { ClipboardImagePolicy.normalizeSupportedImageMime(it) }
            if (mime != null) {
                Ec0CompanionService.pushClipboardImageFromActivity(uri, mime, sensitive)
                return
            }
        }
        val text = runCatching {
            item.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        if (text.isNotBlank()) {
            Ec0CompanionService.pushClipboardFromActivity(text, sensitive)
        }
    }

    override fun onPause() {
        Ec0CompanionService.onMainActivityFocusChanged(focused = false)
        super.onPause()
    }

    override fun onDestroy() {
        scope?.cancel()
        appState?.release()
        appState = null
        super.onDestroy()
    }
}

/**
 * Builds an authentic Android 12+ (API 31+) Material You dynamic [ColorScheme]
 * directly from Android's `android.R.color.system_accent*` / `system_neutral*`
 * wallpaper tonal palettes.
 */
private fun buildAndroidDynamicColorScheme(context: Context, dark: Boolean): ColorScheme? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    return runCatching {
        fun c(resId: Int) = Color(context.getColor(resId))
        if (dark) {
            darkColorScheme(
                primary = c(android.R.color.system_accent1_200),
                onPrimary = c(android.R.color.system_accent1_800),
                primaryContainer = c(android.R.color.system_accent1_700),
                onPrimaryContainer = c(android.R.color.system_accent1_100),
                secondary = c(android.R.color.system_accent2_200),
                onSecondary = c(android.R.color.system_accent2_800),
                secondaryContainer = c(android.R.color.system_accent2_700),
                onSecondaryContainer = c(android.R.color.system_accent2_100),
                tertiary = c(android.R.color.system_accent3_200),
                onTertiary = c(android.R.color.system_accent3_800),
                tertiaryContainer = c(android.R.color.system_accent3_700),
                onTertiaryContainer = c(android.R.color.system_accent3_100),
                background = c(android.R.color.system_neutral1_900),
                onBackground = c(android.R.color.system_neutral1_100),
                surface = c(android.R.color.system_neutral1_900),
                onSurface = c(android.R.color.system_neutral1_100),
                surfaceVariant = c(android.R.color.system_neutral2_700),
                onSurfaceVariant = c(android.R.color.system_neutral2_200),
                surfaceContainerLowest = c(android.R.color.system_neutral1_1000),
                surfaceContainerLow = c(android.R.color.system_neutral1_900),
                surfaceContainer = c(android.R.color.system_neutral1_800),
                surfaceContainerHigh = c(android.R.color.system_neutral1_800),
                surfaceContainerHighest = c(android.R.color.system_neutral1_700),
                outline = c(android.R.color.system_neutral2_400),
                outlineVariant = c(android.R.color.system_neutral2_700),
            )
        } else {
            lightColorScheme(
                primary = c(android.R.color.system_accent1_600),
                onPrimary = c(android.R.color.system_accent1_0),
                primaryContainer = c(android.R.color.system_accent1_100),
                onPrimaryContainer = c(android.R.color.system_accent1_900),
                secondary = c(android.R.color.system_accent2_600),
                onSecondary = c(android.R.color.system_accent2_0),
                secondaryContainer = c(android.R.color.system_accent2_100),
                onSecondaryContainer = c(android.R.color.system_accent2_900),
                tertiary = c(android.R.color.system_accent3_600),
                onTertiary = c(android.R.color.system_accent3_0),
                tertiaryContainer = c(android.R.color.system_accent3_100),
                onTertiaryContainer = c(android.R.color.system_accent3_900),
                background = c(android.R.color.system_neutral1_10),
                onBackground = c(android.R.color.system_neutral1_900),
                surface = c(android.R.color.system_neutral1_10),
                onSurface = c(android.R.color.system_neutral1_900),
                surfaceVariant = c(android.R.color.system_neutral2_100),
                onSurfaceVariant = c(android.R.color.system_neutral2_700),
                surfaceContainerLowest = c(android.R.color.system_neutral1_0),
                surfaceContainerLow = c(android.R.color.system_neutral1_50),
                surfaceContainer = c(android.R.color.system_neutral1_100),
                surfaceContainerHigh = c(android.R.color.system_neutral1_100),
                surfaceContainerHighest = c(android.R.color.system_neutral1_200),
                outline = c(android.R.color.system_neutral2_500),
                outlineVariant = c(android.R.color.system_neutral2_200),
            )
        }
    }.getOrNull()
}
