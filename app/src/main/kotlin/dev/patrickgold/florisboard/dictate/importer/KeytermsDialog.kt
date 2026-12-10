package dev.patrickgold.florisboard.dictate.importer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.dictate.provider.KeytermSupport
import dev.patrickgold.florisboard.dictate.provider.Keyterms
import org.florisboard.lib.compose.stringRes

/**
 * The keyterms of one recording: names and terms that turn up in this file and nowhere else, sent on
 * top of the Wörterbuch.
 *
 * Edited as a copy and handed back only on a button, so back or a tap outside leaves the list as it
 * was. "Transcribe again" is the button that matters — a term only helps the next request — and
 * "Keep" is there for a list put together while the first run is still going.
 *
 * [support] says what the provider does with the list, because a field nobody reads would otherwise
 * look like a promise; [globalCount] is how many the Wörterbuch adds, so the total is never a surprise.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeytermsDialog(
    terms: List<String>,
    globalCount: Int,
    support: KeytermSupport,
    providerName: String,
    canRetranscribe: Boolean,
    onDismiss: () -> Unit,
    onKeep: (List<String>) -> Unit,
    onRetranscribe: (List<String>) -> Unit,
) {
    var edited by remember { mutableStateOf(terms) }
    var input by remember { mutableStateOf("") }

    // A comma or a new line starts the next term, as in the Wörterbuch: a pasted list goes in whole.
    fun commit() {
        val added = input.split(',', '\n', ';')
        input = ""
        edited = Keyterms.clean(edited + added)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringRes(R.string.dictate__import_terms_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringRes(R.string.dictate__import_terms_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { value ->
                            // A typed comma closes the term at once; the rest waits for Done or +.
                            if (value.endsWith(',')) {
                                input = value
                                commit()
                            } else {
                                input = value
                            }
                        },
                        singleLine = true,
                        placeholder = { Text(stringRes(R.string.dictate__import_terms_placeholder)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { commit() }),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { commit() }, enabled = input.isNotBlank()) {
                        Icon(Icons.Default.Add, contentDescription = stringRes(R.string.dictate__import_terms_add))
                    }
                }
                if (edited.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (term in edited) {
                            InputChip(
                                selected = false,
                                onClick = { edited = edited - term },
                                label = { Text(term) },
                                trailingIcon = {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringRes(R.string.dictate__import_terms_remove, "term" to term),
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (globalCount > 0) {
                    Text(
                        text = stringRes(R.string.dictate__import_terms_global, "count" to globalCount.toString()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    text = stringRes(
                        when (support) {
                            KeytermSupport.NATIVE -> R.string.dictate__import_terms_native
                            KeytermSupport.PROMPT -> R.string.dictate__import_terms_prompt
                            KeytermSupport.NONE -> R.string.dictate__import_terms_none
                        },
                        "provider" to providerName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (support == KeytermSupport.NONE) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        },
        confirmButton = {
            // What is still in the field counts: typing a term and pressing the button is adding it.
            TextButton(
                onClick = { onRetranscribe(Keyterms.clean(edited + input.split(',', '\n', ';'))) },
                enabled = canRetranscribe && support != KeytermSupport.NONE,
            ) {
                Text(stringRes(R.string.dictate__import_terms_retranscribe))
            }
        },
        dismissButton = {
            TextButton(onClick = { onKeep(Keyterms.clean(edited + input.split(',', '\n', ';'))) }) {
                Text(stringRes(R.string.dictate__import_terms_keep))
            }
        },
    )
}
