package dev.smsforwarder.ui

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.smsforwarder.rules.RuleDraft
import dev.smsforwarder.telegram.DeliveryStatus
import kotlinx.serialization.builtins.nullable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The Config Activity's content (Specification §2): a top bar, the selected
 * screen ([SetupScreen] or [RulesScreen]) and a bottom bar with one tab each.
 *
 * [landing] is the screen this launch opens on ([landingScreen]). It is used
 * only when no tab was saved, so a rotation keeps the tab the owner chose.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigScreen(
    viewModel: ConfigViewModel,
    checklist: SetupChecklist,
    landing: Screen,
    onRequestSms: () -> Unit,
    onRequestContacts: () -> Unit,
    onRequestBatteryOpt: () -> Unit,
    onManageUnusedAppRestrictions: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
) {
    var screen by rememberSaveable { mutableStateOf(landing) }

    // The rule open in the editor; saveable so it survives configuration changes.
    var editing by rememberSaveable(stateSaver = jsonSaver(RuleDraft.serializer().nullable)) {
        mutableStateOf<RuleDraft?>(null)
    }
    editing?.let { initial ->
        RuleEditorDialog(
            initial = initial,
            contactsGranted = checklist.contactsPermission,
            onRequestContacts = onRequestContacts,
            onSave = { rule ->
                viewModel.saveRule(rule)
                editing = null
            },
            onDismiss = { editing = null },
        )
    }

    // Keeps each tab's saveable state (its scroll position) while the other tab
    // is shown. Typed secrets are in `remember`, so leaving a tab drops them.
    val tabState = rememberSaveableStateHolder()
    Scaffold(
        topBar = { TopAppBar(title = { Text("SMS Forwarder") }) },
        bottomBar = {
            NavigationBar {
                for (tab in Screen.entries) {
                    NavigationBarItem(
                        selected = tab == screen,
                        onClick = { screen = tab },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.fillMaxSize().padding(padding)
        tabState.SaveableStateProvider(screen) {
            when (screen) {
                Screen.SETUP -> SetupScreen(
                    viewModel = viewModel,
                    checklist = checklist,
                    onRequestSms = onRequestSms,
                    onRequestContacts = onRequestContacts,
                    onRequestBatteryOpt = onRequestBatteryOpt,
                    onManageUnusedAppRestrictions = onManageUnusedAppRestrictions,
                    onOpenAppInfo = onOpenAppInfo,
                    onOpenNotificationAccess = onOpenNotificationAccess,
                    modifier = modifier,
                )
                Screen.RULES -> RulesScreen(
                    viewModel = viewModel,
                    onEditRule = { editing = it },
                    modifier = modifier,
                )
            }
        }
    }
}

private val Screen.label: String
    get() = when (this) {
        Screen.SETUP -> "Setup"
        Screen.RULES -> "Rules"
    }

private val Screen.icon: ImageVector
    get() = when (this) {
        Screen.SETUP -> Icons.Filled.Settings
        Screen.RULES -> AppIcons.Rule
    }

/**
 * The status card, first on both screens (Specification §2), so the **Forward
 * SMS** switch and what is missing are always in view.
 */
@Composable
internal fun StatusCard(viewModel: ConfigViewModel) {
    val status by viewModel.forwardingStatus.collectAsStateWithLifecycle()
    val chatLabel by viewModel.telegramChatLabel.collectAsStateWithLifecycle()
    val lastDelivery by viewModel.lastDelivery.collectAsStateWithLifecycle()
    val note by viewModel.statusNote.collectAsStateWithLifecycle()
    StatusCard(
        status = status,
        chatLabel = chatLabel,
        lastDelivery = lastDelivery,
        note = note,
        onToggle = viewModel::setForwardingEnabled,
    )
}

/**
 * The **Forward SMS** switch and what it does now (Specification §6 step 2,
 * §12.1 "Fail closed"). It turns on only when setup is complete; a switch left
 * on with incomplete setup shows as blocked and can be turned off.
 */
@Composable
private fun StatusCard(
    status: ForwardingStatus?,
    chatLabel: String,
    lastDelivery: DeliveryStatus.Last,
    note: String?,
    onToggle: (Boolean) -> Unit,
) {
    val text = when (status) {
        null -> "Loading…"
        is ForwardingStatus.NotSetUp -> "Not set up. Missing: ${SetupText.describeMissing(status.missing)}."
        is ForwardingStatus.Blocked ->
            "Blocked: Forward SMS is on, but no SMS is forwarded until setup is complete. " +
                "Missing: ${SetupText.describeMissing(status.missing)}."
        ForwardingStatus.Paused -> "Paused. Send the test message and finish the checklist, then turn on Forward SMS."
        ForwardingStatus.Forwarding -> "Forwarding to ${chatLabel.ifBlank { "your Telegram chat" }}"
    }
    val blocked = status is ForwardingStatus.Blocked || status is ForwardingStatus.NotSetUp
    val last = when (lastDelivery) {
        DeliveryStatus.Last.None -> null
        is DeliveryStatus.Last.Sent -> "Last send OK at ${clock(lastDelivery.atMillis)}"
        is DeliveryStatus.Last.Failed -> "Last send failed at ${clock(lastDelivery.atMillis)}: ${lastDelivery.reason}"
        is DeliveryStatus.Last.RejectedNoticeSent ->
            "Last send rejected at ${clock(lastDelivery.atMillis)}: ${lastDelivery.reason}. A failure notice was sent."
        is DeliveryStatus.Last.RejectedNoticeFailed ->
            "Last send rejected at ${clock(lastDelivery.atMillis)}: ${lastDelivery.reason}. " +
                "The failure notice failed too: ${lastDelivery.noticeReason}"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (blocked) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                }
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
            if (last != null) Text(last, style = MaterialTheme.typography.bodySmall)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Switch(
                    checked = status?.switchOn == true,
                    onCheckedChange = onToggle,
                    enabled = status?.switchEnabled == true,
                )
                Text(if (status is ForwardingStatus.Blocked) "Forward SMS (blocked)" else "Forward SMS")
            }
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun clock(millis: Long): String =
    clockFormat.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

/**
 * A secret field (Specification §12.1): password keyboard, no autocorrect or
 * suggestions, and no personalized learning, so the keyboard never learns the
 * value. Compose sets neither TYPE_TEXT_FLAG_NO_SUGGESTIONS nor
 * IME_FLAG_NO_PERSONALIZED_LEARNING, so [NoLearningTextInput] adds them.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    error: String?,
    onDone: () -> Unit,
) {
    InterceptPlatformTextInput(interceptor = NoLearningTextInput) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(label) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            isError = error != null,
            supportingText = error?.let { { Text(it) } },
        )
    }
}

/**
 * ORs the no-suggestions and no-learning flags into the EditorInfo after the
 * text field has filled it in. One shared instance: passing a new interceptor
 * restarts the input session.
 */
@OptIn(ExperimentalComposeUiApi::class)
private object NoLearningTextInput : PlatformTextInputInterceptor {
    override suspend fun interceptStartInputMethod(
        request: PlatformTextInputMethodRequest,
        nextHandler: PlatformTextInputSession,
    ): Nothing = nextHandler.startInputMethod(
        object : PlatformTextInputMethodRequest {
            override fun createInputConnection(outAttributes: EditorInfo): InputConnection {
                val connection = request.createInputConnection(outAttributes)
                outAttributes.inputType = outAttributes.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                outAttributes.imeOptions = outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                return connection
            }
        }
    )
}
