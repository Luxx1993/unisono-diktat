package dev.patrickgold.florisboard.dictate.importer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.dictate.provider.TranscriptFormat
import org.florisboard.lib.compose.florisScrollbar
import org.florisboard.lib.compose.stringRes

/**
 * A transcript with speakers and timestamps: `[mm:ss] Sprecher 1: Text`, one paragraph each.
 *
 * What is shown is exactly the text that copy, share and the saved file take ([TranscriptFormat]),
 * so the search hits computed on that text sit on the right characters here too. The timestamps
 * are links to that moment in the recording and the names open the rename dialog; everything else
 * reads like the plain transcript, in the same frame and with the same scrollbar as
 * [TranscriptField], which takes over when the user chooses to edit.
 */
@Composable
fun SegmentedTranscript(
    formatted: TranscriptFormat.Formatted,
    matches: List<IntRange>,
    activeMatch: Int,
    onSeek: (seconds: Double) -> Unit,
    onSpeaker: (key: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val colors = MaterialTheme.colorScheme
    // The links are built once per text; these keep them calling the screen's current handlers.
    val seek by rememberUpdatedState(onSeek)
    val speaker by rememberUpdatedState(onSpeaker)

    val annotated = remember(formatted, matches, activeMatch, colors) {
        buildAnnotatedString {
            append(formatted.text)
            // The time in the mono face, so the stamps line up as a column of their own and read
            // as a control rather than as part of the sentence.
            val stampStyle = TextLinkStyles(
                SpanStyle(color = colors.primary, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium),
            )
            for (stamp in formatted.stamps) {
                addLink(LinkAnnotation.Clickable("t${stamp.range.first}", stampStyle) { seek(stamp.seconds) }, stamp.range.first, stamp.range.last + 1)
            }
            val nameStyle = TextLinkStyles(SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.onSurface))
            for (mark in formatted.speakers) {
                addLink(LinkAnnotation.Clickable("s${mark.range.first}", nameStyle) { speaker(mark.speaker) }, mark.range.first, mark.range.last + 1)
            }
            matches.forEachIndexed { index, range ->
                val end = (range.last + 1).coerceAtMost(formatted.text.length)
                if (range.first >= end) return@forEachIndexed
                addStyle(
                    SpanStyle(
                        background = if (index == activeMatch) colors.primary else colors.primaryContainer,
                        color = if (index == activeMatch) colors.onPrimary else colors.onPrimaryContainer,
                    ),
                    range.first,
                    end,
                )
            }
        }
    }

    // The current search hit brought into view, as in [TranscriptField].
    LaunchedEffect(activeMatch, matches, layout) {
        val result = layout ?: return@LaunchedEffect
        val range = matches.getOrNull(activeMatch) ?: return@LaunchedEffect
        val top = runCatching { result.getBoundingBox(range.first).top }.getOrNull() ?: return@LaunchedEffect
        val target = (top.toInt() - scroll.viewportSize / 3).coerceIn(0, scroll.maxValue)
        scroll.animateScrollTo(target)
    }

    Box(
        modifier = modifier
            .border(1.dp, colors.outlineVariant, RoundedCornerShape(12.dp))
            .background(colors.surface, RoundedCornerShape(12.dp))
            .verticalScroll(scroll)
            .florisScrollbar(scroll, isVertical = true),
    ) {
        Text(
            text = annotated,
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            style = LocalTextStyle.current.copy(color = colors.onSurface),
            onTextLayout = { layout = it },
        )
    }
}

/**
 * Renaming one speaker, everywhere they speak.
 *
 * Opens with the current name selected, so typing replaces it outright. An empty name goes back to
 * the numbered default rather than leaving a paragraph that starts with a colon.
 */
@Composable
fun RenameSpeakerDialog(
    current: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var value by remember { mutableStateOf(TextFieldValue(current, TextRange(0, current.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringRes(R.string.dictate__import_rename_title)) },
        text = {
            androidx.compose.foundation.layout.Column {
                Text(
                    text = stringRes(R.string.dictate__import_rename_hint, "name" to current),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 12.dp))
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onRename(value.text.trim()) }) { Text(stringRes(R.string.action__save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringRes(R.string.action__cancel)) }
        },
    )
}
