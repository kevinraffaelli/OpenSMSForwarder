package dev.smsforwarder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.smsforwarder.domain.Match
import dev.smsforwarder.domain.Predicate
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.domain.RulesJson
import dev.smsforwarder.rules.RuleDraft
import dev.smsforwarder.rules.RuleDraft.PredicateIssue
import dev.smsforwarder.rules.withEnabled
import kotlinx.coroutines.android.awaitFrame
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import java.util.UUID

/**
 * Saves a value as JSON in the saved-state Bundle, so an open editor survives
 * configuration changes. Only for rule drafts: rules aren't secrets (they are
 * stored in DataStore anyway), unlike the token and the key.
 */
fun <T> jsonSaver(serializer: KSerializer<T>): Saver<T, String> = Saver(
    save = { RulesJson.encodeToString(serializer, it) },
    restore = { RulesJson.decodeFromString(serializer, it) },
)

/** The condition open in [PredicateDialog]; [index] is null for a new one. */
@Serializable
private data class PredicateEdit(val index: Int? = null, val predicate: Predicate)

private val PredicateEditSaver = jsonSaver(PredicateEdit.serializer())
private val DraftSaver = jsonSaver(RuleDraft.serializer())

/**
 * The full-screen rule editor (Specification §5.1–§5.3): name, on/off, Match
 * all/any (D3) and the conditions, each with its own switch. Saving goes
 * through [RuleDraft.toRule], so a rule with no conditions is never saved and
 * an invalid regex is saved turned off.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleEditorDialog(
    initial: RuleDraft,
    contactsGranted: Boolean,
    onRequestContacts: () -> Unit,
    onSave: (Rule) -> Unit,
    onDismiss: () -> Unit,
) {
    val original = rememberSaveable(saver = DraftSaver) { initial }
    var draft by rememberSaveable(stateSaver = DraftSaver) { mutableStateOf(initial) }
    var showErrors by rememberSaveable { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable(stateSaver = jsonSaver(PredicateEdit.serializer().nullable)) {
        mutableStateOf<PredicateEdit?>(null)
    }
    val check = draft.check()

    fun close() {
        if (draft != original) confirmDiscard = true else onDismiss()
    }

    fun save() {
        when (val r = draft.toRule { UUID.randomUUID().toString() }) {
            is RuleDraft.SaveResult.Saved -> onSave(r.rule)
            is RuleDraft.SaveResult.Invalid -> showErrors = true
        }
    }

    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                contentWindowInsets = WindowInsets(0),
                topBar = {
                    TopAppBar(
                        windowInsets = WindowInsets(0),
                        navigationIcon = {
                            IconButton(onClick = ::close) {
                                Icon(Icons.Filled.Close, contentDescription = "Close editor")
                            }
                        },
                        title = { Text(if (initial.id == null) "New rule" else "Edit rule") },
                        actions = { TextButton(onClick = ::save) { Text("Save") } },
                    )
                },
            ) { padding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (showErrors && check.errors.isNotEmpty()) {
                        for (e in check.errors) {
                            MessageRow(RuleText.errorText(e), isError = true)
                        }
                    }
                    OutlinedTextField(
                        value = draft.name,
                        onValueChange = { draft = draft.copy(name = it) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Rule name") },
                        singleLine = true,
                        isError = showErrors && draft.name.isBlank(),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    )
                    SwitchRow(
                        label = "Rule is on",
                        checked = draft.enabled,
                        onCheckedChange = { draft = draft.copy(enabled = it) },
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        Match.entries.forEachIndexed { index, m ->
                            SegmentedButton(
                                selected = draft.match == m,
                                onClick = { draft = draft.copy(match = m) },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = Match.entries.size),
                            ) { Text("Match ${RuleText.matchLabel(m).lowercase()}") }
                        }
                    }
                    Text(RuleText.matchExplanation(draft.match), style = MaterialTheme.typography.bodySmall)

                    HorizontalDivider()
                    Text("Conditions", style = MaterialTheme.typography.titleSmall)
                    if (draft.predicates.isEmpty()) {
                        Text("No conditions yet.", style = MaterialTheme.typography.bodySmall)
                    }
                    draft.predicates.forEachIndexed { i, p ->
                        PredicateRow(
                            number = i + 1,
                            predicate = p,
                            contactsGranted = contactsGranted,
                            onToggle = { on ->
                                draft = draft.copy(predicates = draft.predicates.replaced(i, p.withEnabled(on)))
                            },
                            onEdit = { editing = PredicateEdit(i, p) },
                            onDelete = {
                                draft = draft.copy(predicates = draft.predicates.filterIndexed { j, _ -> j != i })
                            },
                        )
                    }
                    AddConditionButton(onPick = { type -> editing = PredicateEdit(null, RuleText.newPredicate(type)) })
                    for (w in check.warnings) {
                        MessageRow(RuleText.warningText(w), isError = false)
                    }
                }
            }
        }

        editing?.let { edit ->
            PredicateDialog(
                initial = edit.predicate,
                isNew = edit.index == null,
                contactsGranted = contactsGranted,
                onRequestContacts = onRequestContacts,
                onDone = { p ->
                    val index = edit.index
                    draft = draft.copy(
                        predicates = if (index == null) draft.predicates + p else draft.predicates.replaced(index, p)
                    )
                    editing = null
                },
                onDismiss = { editing = null },
            )
        }

        if (confirmDiscard) {
            AlertDialog(
                onDismissRequest = { confirmDiscard = false },
                title = { Text("Discard changes?") },
                text = { Text("Your changes to this rule aren't saved.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDiscard = false
                        onDismiss()
                    }) { Text("Discard") }
                },
                dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
            )
        }
    }
}

private fun <T> List<T>.replaced(index: Int, value: T): List<T> = mapIndexed { j, v -> if (j == index) value else v }

@Composable
private fun MessageRow(text: String, isError: Boolean) {
    val color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            imageVector = if (isError) AppIcons.Error else Icons.Filled.Warning,
            contentDescription = if (isError) "Error" else "Warning",
            tint = color,
        )
        Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

/** One condition in the editor: its own switch (§5.2 item 2), Edit and Delete. */
@Composable
private fun PredicateRow(
    number: Int,
    predicate: Predicate,
    contactsGranted: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val issue = RuleDraft.predicateIssue(predicate)
    val invalidRegex = issue is PredicateIssue.PatternInvalid
    val label = RuleText.typeLabel(RuleText.typeOf(predicate))
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("$number. $label", style = MaterialTheme.typography.labelLarge)
                Text(
                    RuleText.describe(predicate),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(
                // An invalid regex is always saved off (§5.3); fix the pattern to turn it on.
                checked = predicate.enabled && !invalidRegex,
                onCheckedChange = onToggle,
                enabled = !invalidRegex,
                modifier = Modifier.semantics { contentDescription = "Condition $number on" },
            )
            IconButton(onClick = onEdit) {
                Icon(Icons.Filled.Edit, contentDescription = "Edit condition $number")
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "Delete condition $number")
            }
        }
        if (issue != null) {
            Text(RuleText.issueText(issue), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (predicate is Predicate.SenderName && !contactsGranted) {
            Text(RuleText.CONTACTS_HINT, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun AddConditionButton(onPick: (PredicateType) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Text("Add condition", modifier = Modifier.padding(start = 8.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (type in PredicateType.entries) {
                DropdownMenuItem(
                    text = { Text(RuleText.typeLabel(type)) },
                    onClick = {
                        open = false
                        onPick(type)
                    },
                )
            }
        }
    }
}

/**
 * Edits one condition (Specification §5.3). Done is disabled while the input
 * would never match, except for an invalid regex, which is kept and saved off.
 */
@Composable
private fun PredicateDialog(
    initial: Predicate,
    isNew: Boolean,
    contactsGranted: Boolean,
    onRequestContacts: () -> Unit,
    onDone: (Predicate) -> Unit,
    onDismiss: () -> Unit,
) {
    var p by rememberSaveable(stateSaver = jsonSaver(Predicate.serializer())) { mutableStateOf(initial) }
    val issue = RuleDraft.predicateIssue(p)
    val blocking = issue != null && issue !is PredicateIssue.PatternInvalid
    val type = RuleText.typeOf(p)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(RuleText.typeLabel(type)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (val current = p) {
                    is Predicate.ContainsKeyword -> TextInput(
                        value = current.keyword,
                        onValueChange = { p = current.copy(keyword = it) },
                        label = "Keyword",
                        supporting = "Matches anywhere in the SMS text, ignoring case.",
                    )
                    is Predicate.FromNumber -> NumberInput(
                        value = current.number,
                        onValueChange = { p = current.copy(number = it) },
                        error = issue?.takeIf { current.number.isNotEmpty() }?.let { RuleText.issueText(it) },
                    )
                    is Predicate.Regex -> TextInput(
                        value = current.pattern,
                        onValueChange = { p = current.copy(pattern = it) },
                        label = "Pattern",
                        supporting = "Java regex, matched anywhere in the SMS text.",
                        error = (issue as? PredicateIssue.PatternInvalid)?.let { RuleText.issueText(it) },
                        plain = true,
                    )
                    is Predicate.SenderName -> {
                        TextInput(
                            value = current.name,
                            onValueChange = { p = current.copy(name = it) },
                            label = "Contact name",
                            supporting = "As saved in this phone's contacts, ignoring case.",
                        )
                        if (!contactsGranted) {
                            Text(RuleText.CONTACTS_HINT, style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = onRequestContacts) { Text("Grant contacts") }
                        }
                    }
                    is Predicate.TimeWindow -> TimeWindowInput(current, onChange = { p = it }, issue = issue)
                    is Predicate.ForwardAll -> Text(RuleText.FORWARD_ALL_NOTE)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDone(p) }, enabled = !blocking) { Text(if (isNew) "Add" else "Done") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun TextInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    supporting: String,
    error: String? = null,
    plain: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        isError = error != null,
        supportingText = { Text(error ?: supporting) },
        keyboardOptions = if (plain) {
            KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii)
        } else {
            KeyboardOptions.Default
        },
    )
}

/**
 * `fromNumber` (Specification §5.3): the phone keypad by default, with an ABC
 * toggle for alphanumeric sender IDs such as "MyBank" (owner decision D7).
 */
@Composable
private fun NumberInput(value: String, onValueChange: (String) -> Unit, error: String?) {
    var letters by rememberSaveable { mutableStateOf(value.any { it.isLetter() }) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var refocus by remember { mutableIntStateOf(0) }
    // Restart the input session after a toggle (clear focus, then take it back a
    // frame later), so the open keyboard switches at once.
    LaunchedEffect(refocus) {
        if (refocus > 0) {
            awaitFrame()
            focus.requestFocus()
        }
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        label = { Text("Number or sender ID") },
        singleLine = true,
        isError = error != null,
        supportingText = { Text(error ?: RuleText.NUMBER_HINT) },
        keyboardOptions = KeyboardOptions(
            keyboardType = if (letters) KeyboardType.Text else KeyboardType.Phone,
            autoCorrectEnabled = false,
        ),
        trailingIcon = {
            TextButton(
                onClick = {
                    letters = !letters
                    focusManager.clearFocus()
                    refocus++
                },
                modifier = Modifier.semantics {
                    contentDescription = if (letters) "Use the phone keypad" else "Use the letter keyboard"
                },
            ) { Text(if (letters) "123" else "ABC") }
        },
    )
}

/** `timeWindow` (Specification §5.3): start, end and ISO days 1..7. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimeWindowInput(current: Predicate.TimeWindow, onChange: (Predicate.TimeWindow) -> Unit, issue: PredicateIssue?) {
    var picking by rememberSaveable { mutableStateOf<String?>(null) } // "start" or "end"
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { picking = "start" }) { Text("From ${RuleText.formatMinutes(current.startMinutes)}") }
        OutlinedButton(onClick = { picking = "end" }) { Text("To ${RuleText.formatMinutes(current.endMinutes)}") }
    }
    if (current.endMinutes < current.startMinutes) {
        Text(RuleText.ENDS_NEXT_DAY, style = MaterialTheme.typography.bodySmall)
    }
    Text("Days", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (day in 1..7) {
            val selected = day in current.days
            FilterChip(
                selected = selected,
                onClick = { onChange(current.copy(days = if (selected) current.days - day else current.days + day)) },
                label = { Text(RuleText.dayName(day)) },
            )
        }
    }
    if (issue != null) {
        Text(RuleText.issueText(issue), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    Text(
        "Times are this phone's local time, inclusive to the minute. A window that ends the next day belongs " +
            "to the day it starts on.",
        style = MaterialTheme.typography.bodySmall,
    )
    picking?.let { which ->
        val minutes = if (which == "start") current.startMinutes else current.endMinutes
        TimePickerDialog(
            title = if (which == "start") "From" else "To",
            minutes = minutes,
            onConfirm = { m ->
                onChange(if (which == "start") current.copy(startMinutes = m) else current.copy(endMinutes = m))
                picking = null
            },
            onDismiss = { picking = null },
        )
    }
}

/** M3 1.3.0 has a TimePicker but no TimePickerDialog, so it goes in an AlertDialog. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimePickerDialog(title: String, minutes: Int, onConfirm: (Int) -> Unit, onDismiss: () -> Unit) {
    val state = rememberTimePickerState(initialHour = minutes / 60, initialMinute = minutes % 60, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { TimePicker(state = state) },
        confirmButton = { TextButton(onClick = { onConfirm(state.hour * 60 + state.minute) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
