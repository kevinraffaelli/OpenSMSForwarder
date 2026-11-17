package dev.smsforwarder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.smsforwarder.domain.Rule
import dev.smsforwarder.persistence.RulesState
import dev.smsforwarder.rules.RuleDraft

/**
 * The **Rules** screen (Specification §2, §5): the status card, the stored
 * rules and **Add rule**. [onEditRule] opens the rule editor, which
 * [ConfigScreen] owns so that an open draft survives a tab or configuration
 * change.
 */
@Composable
internal fun RulesScreen(
    viewModel: ConfigViewModel,
    onEditRule: (RuleDraft) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rulesState by viewModel.rulesState.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { StatusCard(viewModel) }
        item {
            Text("Rules", style = MaterialTheme.typography.titleMedium)
        }
        when (val state = rulesState) {
            null -> Unit // Still loading: show no rules rather than an empty list.
            is RulesState.Loaded -> {
                if (state.rules.isEmpty()) {
                    item {
                        Text(
                            "No rules yet: no SMS is forwarded. Add a rule to choose which SMSs are.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                items(state.rules, key = { it.id }) { rule ->
                    RuleCard(
                        rule = rule,
                        onToggle = viewModel::toggleRule,
                        onEdit = { onEditRule(RuleDraft.of(rule)) },
                        onDelete = viewModel::deleteRule,
                    )
                }
                item {
                    OutlinedButton(onClick = { onEditRule(RuleDraft()) }) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                        Text("Add rule", modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
            RulesState.Unreadable -> item {
                UnreadableRulesCard(onReset = viewModel::resetRules)
            }
        }
    }
}

/**
 * A stored rule (Specification §5.1): name, Match all/any, the enabled
 * conditions, and badges for an invalid regex (saved off, §5.3), a rule that
 * never matches (D4) or a missing contacts permission (§9).
 */
@Composable
private fun RuleCard(
    rule: Rule,
    onToggle: (String) -> Unit,
    onEdit: () -> Unit,
    onDelete: (String) -> Unit,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    Card(onClick = onEdit, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(rule.name, style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Match ${RuleText.matchLabel(rule.match).lowercase()} · ${RuleText.summary(rule)}",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = { onToggle(rule.id) },
                    modifier = Modifier.semantics { contentDescription = "Rule ${rule.name} on" },
                )
                IconButton(onClick = onEdit) {
                    Icon(Icons.Filled.Edit, contentDescription = "Edit rule ${rule.name}")
                }
                IconButton(onClick = { confirmDelete = true }) {
                    Icon(Icons.Filled.Delete, contentDescription = "Delete rule ${rule.name}")
                }
            }
            for (badge in RuleText.badges(rule)) {
                val error = badge != RuleBadge.NEEDS_CONTACTS
                val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(
                        imageVector = if (error) AppIcons.Error else Icons.Filled.Warning,
                        contentDescription = null,
                        tint = color,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(RuleText.badgeText(badge), style = MaterialTheme.typography.bodySmall, color = color)
                }
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete rule?") },
            text = { Text("\"${rule.name}\" is deleted. This can't be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete(rule.id)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/**
 * Shown when the stored rules can't be decoded. Until they are reset, no SMS is
 * forwarded (fail closed, Specification §5.2).
 */
@Composable
private fun UnreadableRulesCard(onReset: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Text("Saved rules couldn't be read", style = MaterialTheme.typography.titleSmall)
            }
            Text(
                "No SMS is forwarded until the rules are reset and added again.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = { confirming = true }) { Text("Reset rules") }
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Reset rules?") },
            text = { Text("This deletes all saved rules. You'll need to add them again.") },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    onReset()
                }) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text("Cancel") }
            },
        )
    }
}
