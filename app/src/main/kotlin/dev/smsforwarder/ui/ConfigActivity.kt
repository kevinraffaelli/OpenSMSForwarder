package dev.smsforwarder.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.PackageManagerCompat
import androidx.core.content.UnusedAppRestrictionsConstants
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.smsforwarder.SmsForwarderApp
import dev.smsforwarder.notify.MessageNotificationListener
import dev.smsforwarder.persistence.ThemeMode
import dev.smsforwarder.ui.theme.SmsForwarderTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The single Config Activity (Specification §2, §4). Its Compose UI has two
 * screens, one per tab, both headed by the gated forwarding switch:
 *  - **Setup**: connecting the Telegram bot (token, chat detection);
 *    encryption setup, that is the Mini App URL, the write-only key and the
 *    test message (§4 steps 4–5, §12.1, §13.6); the unattended-setup checklist
 *    (SMS permission, battery, app hibernation, restricted settings,
 *    reminders) — Specification §9; and the theme (§8);
 *  - **Rules**: editing the forwarding rules (§5).
 *
 * Closing the Activity has no effect on SMS handling: the manifest-declared
 * SMS receiver runs whether or not the app is open.
 */
class ConfigActivity : ComponentActivity() {

    private val app get() = (application as SmsForwarderApp)

    private var checklist by mutableStateOf(SetupChecklist())

    /** The first complete checklist of this launch: [landing] waits for it. */
    private val firstChecklist = CompletableDeferred<SetupChecklist>()

    /** The stored theme (Specification §8); null until DataStore has been read. */
    private var themeMode by mutableStateOf<ThemeMode?>(null)

    /**
     * The screen this launch opens on (Specification §2), decided once, when the
     * stored config and the checklist are both known; null until then.
     */
    private var landing by mutableStateOf<Screen?>(null)

    private val smsPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshChecklist() }

    private val contactsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshChecklist() } // senderName conditions simply evaluate false without it (§5.3).

    override fun onCreate(savedInstanceState: Bundle?) {
        // Keep the splash up until the stored theme is known, so a dark choice
        // doesn't flash light first, and until the landing screen is decided,
        // so the app never opens on one tab and jumps to the other.
        installSplashScreen().setKeepOnScreenCondition { themeMode == null || landing == null }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = app.container
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.configRepository.theme.collect { themeMode = it }
            }
        }
        lifecycleScope.launch {
            val missing = container.configRepository.missingItems.first()
            landing = landingScreen(missing, firstChecklist.await())
        }

        // Asking once also surfaces Android 15's restricted-settings block,
        // which is what makes "Allow restricted settings" appear in App info.
        if (!hasSmsPermission()) smsPermLauncher.launch(Manifest.permission.RECEIVE_SMS)

        setContent {
            val darkTheme = when (themeMode ?: ThemeMode.SYSTEM) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            // System-bar icons follow the chosen theme, not only the system one.
            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { darkTheme },
                    navigationBarStyle = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { darkTheme },
                )
                onDispose {}
            }
            SmsForwarderTheme(darkTheme = darkTheme) {
                // Composed only once the landing screen is known; the splash covers the wait.
                landing?.let { landing ->
                    ConfigScreen(
                        viewModel = rememberConfigViewModel(container),
                        checklist = checklist,
                        landing = landing,
                        onRequestSms = { smsPermLauncher.launch(Manifest.permission.RECEIVE_SMS) },
                        onRequestContacts = { contactsLauncher.launch(Manifest.permission.READ_CONTACTS) },
                        onRequestBatteryOpt = ::requestIgnoreBatteryOptimizations,
                        onManageUnusedAppRestrictions = ::openUnusedAppRestrictions,
                        onOpenAppInfo = ::openAppInfo,
                        onOpenNotificationAccess = ::openNotificationAccess,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshChecklist()
    }

    private fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun refreshChecklist() {
        checklist = checklist.copy(
            smsPermission = hasSmsPermission(),
            batteryUnrestricted = getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(packageName) == true,
            showRestrictedSettingsHint = Build.VERSION.SDK_INT >= 35, // Android 15 (VANILLA_ICE_CREAM)
            contactsPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED,
            notificationAccess = getSystemService(NotificationManager::class.java)
                ?.isNotificationListenerAccessGranted(notificationListener()) == true,
            sensitiveNotificationsAllowed = sensitiveNotificationsAllowed(),
        )
        lifecycleScope.launch {
            val status = runCatching {
                PackageManagerCompat.getUnusedAppRestrictionsStatus(this@ConfigActivity).await()
            }.getOrNull()
            checklist = checklist.copy(
                unusedAppRestrictionsOff = when (status) {
                    UnusedAppRestrictionsConstants.DISABLED -> true
                    UnusedAppRestrictionsConstants.API_30_BACKPORT,
                    UnusedAppRestrictionsConstants.API_30,
                    UnusedAppRestrictionsConstants.API_31 -> false
                    else -> null // ERROR / FEATURE_NOT_AVAILABLE: nothing to switch off.
                }
            )
            firstChecklist.complete(checklist) // Does nothing after the first refresh.
        }
    }

    // The unattended forwarder needs network access during Doze (Specification §9);
    // the app is sideloaded, so the Play policy behind this lint doesn't apply.
    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        )
    }

    private fun openUnusedAppRestrictions() {
        runCatching {
            startActivity(IntentCompat.createManageUnusedAppRestrictionsIntent(this, packageName))
        }.onFailure { openAppInfo() }
    }

    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun notificationListener() = ComponentName(this, MessageNotificationListener::class.java)

    /** Specification §14.5: this app's own page under Notification access, or the list. */
    private fun openNotificationAccess() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    notificationListener().flattenToString(),
                )
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
    }

    /**
     * Whether Android lets this app's listener see one-time codes
     * (Specification §14.5). Android 15+ hides them unless this app-op is
     * allowed, which only adb can do; null before Android 15 and when the
     * app-op can't be read.
     */
    private fun sensitiveNotificationsAllowed(): Boolean? {
        if (Build.VERSION.SDK_INT < 35) return null // Android 15 (VANILLA_ICE_CREAM)
        val appOps = getSystemService(AppOpsManager::class.java) ?: return null
        return runCatching {
            appOps.unsafeCheckOpNoThrow(OP_RECEIVE_SENSITIVE_NOTIFICATIONS, Process.myUid(), packageName) ==
                AppOpsManager.MODE_ALLOWED
        }.getOrNull()
    }

    private companion object {
        // androidx.activity's default navigation-bar scrims (used for 3-button navigation).
        val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
        val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)

        /** `AppOpsManager.OPSTR_RECEIVE_SENSITIVE_NOTIFICATIONS`, which the SDK hides. */
        const val OP_RECEIVE_SENSITIVE_NOTIFICATIONS = "android:receive_sensitive_notifications"
    }
}
