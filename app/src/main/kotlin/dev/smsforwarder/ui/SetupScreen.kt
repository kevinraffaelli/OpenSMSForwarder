package dev.smsforwarder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.smsforwarder.persistence.ConfigItem
import dev.smsforwarder.persistence.ThemeMode

/**
 * The **Setup** screen (Specification §2): the status card, then the cards in
 * §4's order (Telegram, Encryption, the §9 checklist), the optional
 * notification card (§14.5) and Appearance.
 */
@Composable
internal fun SetupScreen(
    viewModel: ConfigViewModel,
    checklist: SetupChecklist,
    onRequestSms: () -> Unit,
    onRequestContacts: () -> Unit,
    onRequestBatteryOpt: () -> Unit,
    onManageUnusedAppRestrictions: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val missingItems by viewModel.missingItems.collectAsStateWithLifecycle()
    val chatId by viewModel.telegramChatId.collectAsStateWithLifecycle()
    val chatLabel by viewModel.telegramChatLabel.collectAsStateWithLifecycle()
    val botUsername by viewModel.botUsername.collectAsStateWithLifecycle()
    val telegramNote by viewModel.telegramNote.collectAsStateWithLifecycle()
    val encryptionNote by viewModel.encryptionNote.collectAsStateWithLifecycle()
    val keyId by viewModel.encryptionKeyId.collectAsStateWithLifecycle()
    val miniAppUrl by viewModel.miniAppUrl.collectAsStateWithLifecycle()
    val theme by viewModel.theme.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { StatusCard(viewModel) }
        // The setup cards follow Specification §4's order; they wait for the
        // stored config so a saved secret never flashes up as an empty field.
        missingItems?.let { missing ->
            item {
                TelegramCard(
                    tokenSet = ConfigItem.TOKEN !in missing,
                    botUsername = botUsername,
                    chatConfigured = chatId != null,
                    chatLabel = chatLabel,
                    note = telegramNote,
                    onSaveToken = viewModel::saveToken,
                    onDetectChat = { viewModel.detectChat() },
                )
            }
            item {
                EncryptionCard(
                    savedUrl = miniAppUrl,
                    keyId = keyId,
                    ready = missing.isEmpty(),
                    note = encryptionNote,
                    onSaveUrl = viewModel::saveMiniAppUrl,
                    onSaveKey = viewModel::saveKey,
                    onRemoveKey = { viewModel.removeKey() },
                    onSendTest = { viewModel.sendTest() },
                )
            }
        }
        item {
            SetupChecklistCard(
                checklist = checklist,
                onRequestSms = onRequestSms,
                onRequestBatteryOpt = onRequestBatteryOpt,
                onManageUnusedAppRestrictions = onManageUnusedAppRestrictions,
                onOpenAppInfo = onOpenAppInfo,
                onRequestContacts = onRequestContacts,
            )
        }
        item {
            NotificationCard(checklist = checklist, onOpenNotificationAccess = onOpenNotificationAccess)
        }
        item {
            AppearanceCard(theme = theme, onSelect = { viewModel.setTheme(it) })
        }
    }
}

/**
 * Specification §4 steps 1–3. The token field is write-only (§12.1): once a
 * token is saved, only "Token saved" and **Replace** are shown.
 */
@Composable
private fun TelegramCard(
    tokenSet: Boolean,
    botUsername: String?,
    chatConfigured: Boolean,
    chatLabel: String,
    note: String?,
    onSaveToken: (String) -> String?,
    onDetectChat: () -> Unit,
) {
    // remember, never rememberSaveable: a typed secret must not reach the saved-state Bundle.
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var replacing by remember { mutableStateOf(false) }
    fun save() {
        error = onSaveToken(token)
        if (error == null) {
            token = ""
            replacing = false
        }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Telegram bot", style = MaterialTheme.typography.titleSmall)
            Text(
                "1. In Telegram, open @BotFather, send /newbot and copy the token it gives you.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (tokenSet && !replacing) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (botUsername != null) "Token saved · @$botUsername" else "Token saved",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = { replacing = true }) { Text("Replace") }
                }
            } else {
                SecretTextField(
                    value = token,
                    onValueChange = { token = it; error = null },
                    label = "Bot token",
                    error = error,
                    onDone = ::save,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = ::save, enabled = token.isNotBlank()) { Text("Save & check token") }
                    if (replacing) {
                        TextButton(onClick = { token = ""; error = null; replacing = false }) { Text("Cancel") }
                    }
                }
            }
            Text(
                "2. Send /start to your bot from your own Telegram account, then tap Detect chat.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = onDetectChat, enabled = tokenSet) { Text("Detect chat") }
            if (chatConfigured) Text("Chat: $chatLabel", style = MaterialTheme.typography.bodyMedium)
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Specification §4 steps 4–5: the Mini App URL (§13.6), the write-only key
 * (§12.1) and the full-size test message (§12.3). The phone holds one key: a
 * saved key shows only its ID and **Remove key**, and the key field comes back
 * once it is removed.
 */
@Composable
private fun EncryptionCard(
    savedUrl: String?,
    keyId: String?,
    ready: Boolean,
    note: String?,
    onSaveUrl: (String) -> String?,
    onSaveKey: (String) -> String?,
    onRemoveKey: () -> Unit,
    onSendTest: () -> Unit,
) {
    var url by remember(savedUrl) { mutableStateOf(savedUrl.orEmpty()) }
    var urlError by remember { mutableStateOf<String?>(null) }
    fun saveUrl() {
        urlError = onSaveUrl(url)
    }
    // remember, never rememberSaveable: a typed secret must not reach the saved-state Bundle.
    var key by remember { mutableStateOf("") }
    var keyError by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    fun saveKey() {
        keyError = onSaveKey(key)
        if (keyError == null) key = ""
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Encryption", style = MaterialTheme.typography.titleSmall)
            Text(
                "3. Enter the Mini App URL and the key from your password manager. " +
                    "They can only be changed here, on this phone.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = url,
                onValueChange = { url = it; urlError = null },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Mini App URL") },
                placeholder = { Text("https://example.com/sms/") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { saveUrl() }),
                isError = urlError != null,
                supportingText = (urlError ?: "Saved".takeIf { savedUrl != null && url == savedUrl })
                    ?.let { { Text(it) } },
            )
            Button(onClick = ::saveUrl, enabled = url.isNotBlank() && url != savedUrl) { Text("Save URL") }

            if (keyId != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Key set · ID $keyId",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = { confirmRemove = true }) { Text("Remove key") }
                }
            } else {
                SecretTextField(
                    value = key,
                    onValueChange = { key = it; keyError = null },
                    label = "Encryption key (64 hex digits)",
                    error = keyError,
                    onDone = ::saveKey,
                )
                Button(onClick = ::saveKey, enabled = key.isNotBlank()) { Text("Save key") }
            }

            Text(
                "4. Send the test message. On your phone, open Part 1 in Telegram (the Mini App asks for " +
                    "the key once) and check that its key ID matches the one above, then open Part 3.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = onSendTest, enabled = ready) { Text("Send test message") }
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (confirmRemove) {
        // Removing also turns Forward SMS off, in the same write (Specification §12.1).
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove the key?") },
            text = { Text("Forwarding stops. Messages already sent stay readable in the Mini App.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    onRemoveKey()
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
        )
    }
}

/**
 * Specification §9: live status for items 1–3, reminders for items 4–8, then
 * **Forward SMS** (§4 step 6).
 */
@Composable
private fun SetupChecklistCard(
    checklist: SetupChecklist,
    onRequestSms: () -> Unit,
    onRequestBatteryOpt: () -> Unit,
    onManageUnusedAppRestrictions: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onRequestContacts: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("5. Unattended setup", style = MaterialTheme.typography.titleSmall)
            ChecklistRow("SMS permission", checklist.smsPermission, "Grant", onRequestSms)
            ChecklistRow("Battery: Unrestricted", checklist.batteryUnrestricted, "Open", onRequestBatteryOpt)
            checklist.unusedAppRestrictionsOff?.let { off ->
                ChecklistRow("\"Pause app activity if unused\" is off", off, "Open", onManageUnusedAppRestrictions)
            }
            if (checklist.showRestrictedSettingsHint && !checklist.smsPermission) {
                Text(
                    "If Android blocks the SMS permission: App info → ⋮ → Allow restricted settings, then grant it again.",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = onOpenAppInfo) { Text("App info") }
            }
            Text("Also check:", style = MaterialTheme.typography.bodyMedium)
            for (reminder in CHECKLIST_REMINDERS) {
                Text("• $reminder", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "6. Then turn on Forward SMS at the top.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (!checklist.contactsPermission) {
                TextButton(onClick = onRequestContacts) { Text("Grant contacts (only for sender-name rules)") }
            }
        }
    }
}

/**
 * Specification §14.5: the optional second trigger. Notification access is its
 * only switch; on Android 15+ one-time codes also need an app-op that only adb
 * can set.
 */
@Composable
private fun NotificationCard(checklist: SetupChecklist, onOpenNotificationAccess: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Messages that aren't SMS (optional)", style = MaterialTheme.typography.titleSmall)
            Text(
                "With notification access, this app also reads the message notifications of this phone's " +
                    "messaging app (RCS chats, and codes Android holds back from apps) and of WhatsApp. " +
                    "Your rules apply to them too. It reads no other app's notifications.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (checklist.notificationAccess) "Notification access: on" else "Notification access: off",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = onOpenNotificationAccess) { Text("Open") }
            }
            if (checklist.notificationAccess) {
                when (checklist.sensitiveNotificationsAllowed) {
                    true -> Text("One-time codes in notifications: readable", style = MaterialTheme.typography.bodyMedium)
                    false -> {
                        Text(
                            "One-time codes in notifications: hidden by Android",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            "To read them, run this once from a computer, then turn notification access off " +
                                "and on again:\n$SENSITIVE_NOTIFICATIONS_COMMAND",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    null -> Unit // Before Android 15 nothing is hidden.
                }
                Text(
                    "Muted chats, a chat that is open, and WhatsApp with previews off show nothing to read.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** Specification §14.5: only adb can allow this app-op. */
private const val SENSITIVE_NOTIFICATIONS_COMMAND =
    "adb shell cmd appops set --user 0 dev.smsforwarder RECEIVE_SENSITIVE_NOTIFICATIONS allow"

/** Specification §9 items 4–8, which the app can't check itself. */
private val CHECKLIST_REMINDERS = listOf(
    "A screen lock is fine: after a reboot, SMS only arrive once this phone has been unlocked. Avoid a SIM PIN.",
    "The test message opened in the Mini App, with the same key ID as shown here.",
    "Never force-stop this app: it then gets no SMS until it is opened again.",
    "Two-step verification is on for your Telegram account.",
    "The Mini App's address stays yours: keep the hosting account, and renew the domain if it has one.",
)

@Composable
private fun ChecklistRow(label: String, ok: Boolean, action: String, onAction: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = if (ok) "Done" else "Needs attention",
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        if (!ok) TextButton(onClick = onAction) { Text(action) }
    }
}

/** The stored theme (Specification §8, UI prefs). */
@Composable
private fun AppearanceCard(theme: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Appearance", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = mode == theme,
                        onClick = { onSelect(mode) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = ThemeMode.entries.size),
                    ) {
                        Text(
                            when (mode) {
                                ThemeMode.SYSTEM -> "System"
                                ThemeMode.LIGHT -> "Light"
                                ThemeMode.DARK -> "Dark"
                            }
                        )
                    }
                }
            }
        }
    }
}
