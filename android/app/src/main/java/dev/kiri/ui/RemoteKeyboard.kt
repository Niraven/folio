package dev.kiri.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.text.BreakIterator

/** Send the same per-character Unicode key pairs used by the host's own input path. */
internal fun textKeys(text: String, modifiers: Int = DeckModifier.NONE): List<DeckKey> {
    val breaks = BreakIterator.getCharacterInstance().apply { setText(text) }
    val keys = mutableListOf<DeckKey>()
    var start = breaks.first()
    var end = breaks.next()
    while (end != BreakIterator.DONE) {
        keys += DeckKey(0, modifiers = modifiers, isDown = true, text = text.substring(start, end))
        keys += DeckKey(0, modifiers = modifiers, isDown = false)
        start = end
        end = breaks.next()
    }
    return keys
}

internal fun specialKeyChord(keycode: Int, modifiers: Int): List<DeckKey> =
    DeckKey(keycode = keycode, modifiers = modifiers).taps()

/** Calm obsidian keybar + on-demand text sender (macOS & Linux aware). */
@Composable
fun RemoteKeyboard(
    modifier: Modifier = Modifier,
    inputEnabled: Boolean,
    dictating: Boolean,
    isLinux: Boolean = false,
    onDictate: () -> Unit,
    onKey: (DeckKey) -> Unit,
    onClose: () -> Unit = {}
) {
    val colors = KiriTheme.colors
    var text by remember { mutableStateOf("") }
    var armedModifiers by remember { mutableIntStateOf(DeckModifier.NONE) }
    val focus = remember { FocusRequester() }

    BackHandler(enabled = true) { onClose() }

    val sendText = {
        if (inputEnabled && text.isNotEmpty()) {
            textKeys(text, armedModifiers).forEach(onKey)
            text = ""
            armedModifiers = DeckModifier.NONE
        }
    }

    val sendSpecial = { keycode: Int ->
        if (inputEnabled) {
            specialKeyChord(keycode, armedModifiers).forEach(onKey)
            armedModifiers = DeckModifier.NONE
        }
    }

    LaunchedEffect(Unit) { focus.requestFocus() }

    Surface(
        modifier = modifier
            .widthIn(max = 560.dp)
            .border(1.dp, colors.hairline, RoundedCornerShape(14.dp)),
        shape = RoundedCornerShape(14.dp),
        color = colors.surface.copy(alpha = 0.96f)
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            @Composable
            fun KeyChip(label: String, armed: Boolean = false, enabled: Boolean = inputEnabled, onClick: () -> Unit) {
                Box(
                    modifier = Modifier
                        .height(40.dp)
                        .clip(KiriTheme.shapes.chip)
                        .background(if (armed) colors.cobalt else colors.elevated)
                        .border(
                            1.dp,
                            if (armed) colors.cobalt else colors.hairline,
                            KiriTheme.shapes.chip
                        )
                        .clickable(enabled = enabled, onClick = onClick)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = KiriTheme.type.numericSmall,
                        color = colors.ink
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    KeyChip(if (dictating) "Cancel dictation" else "Dictate", armed = dictating, onClick = onDictate)
                    val modItems = if (isLinux) {
                        listOf(
                            "Super" to DeckModifier.CMD,
                            "Ctrl" to DeckModifier.CTRL,
                            "Alt" to DeckModifier.OPT,
                            "Shift" to DeckModifier.SHIFT
                        )
                    } else {
                        listOf(
                            "⌘" to DeckModifier.CMD,
                            "⌃" to DeckModifier.CTRL,
                            "⌥" to DeckModifier.OPT,
                            "⇧" to DeckModifier.SHIFT
                        )
                    }
                    for ((glyph, bit) in modItems) {
                        val isArmed = DeckModifier.has(armedModifiers, bit)
                        KeyChip(glyph, armed = isArmed) {
                            armedModifiers = armedModifiers xor bit
                        }
                    }

                    val navKeys = listOf(
                        "Esc" to DeckKeycode.ESC,
                        "Tab" to DeckKeycode.TAB,
                        "⌫" to DeckKeycode.DELETE,
                        "↵" to DeckKeycode.RETURN,
                        "←" to DeckKeycode.LEFT_ARROW,
                        "↑" to DeckKeycode.UP_ARROW,
                        "↓" to DeckKeycode.DOWN_ARROW,
                        "→" to DeckKeycode.RIGHT_ARROW
                    )
                    for ((label, code) in navKeys) {
                        KeyChip(label) { sendSpecial(code) }
                    }
                }
                KeyChip("✕", enabled = true) { onClose() }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.weight(1f).focusRequester(focus),
                    singleLine = true,
                    placeholder = {
                        Text(
                            if (armedModifiers != DeckModifier.NONE) {
                                val modText = if (isLinux) {
                                    buildList {
                                        if (DeckModifier.has(armedModifiers, DeckModifier.CTRL)) add("Ctrl")
                                        if (DeckModifier.has(armedModifiers, DeckModifier.OPT)) add("Alt")
                                        if (DeckModifier.has(armedModifiers, DeckModifier.SHIFT)) add("Shift")
                                        if (DeckModifier.has(armedModifiers, DeckModifier.CMD)) add("Super")
                                    }.joinToString("+")
                                } else {
                                    DeckModifier.glyphs(armedModifiers)
                                }
                                "Key with $modText…"
                            } else {
                                if (isLinux) "Type to Linux…" else "Type to Mac…"
                            },
                            color = colors.inkFaint,
                            style = KiriTheme.type.body
                        )
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { sendText() }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.cobalt,
                        unfocusedBorderColor = colors.hairline,
                        focusedTextColor = colors.ink,
                        unfocusedTextColor = colors.ink,
                        cursorColor = colors.cobalt
                    )
                )
                Button(
                    onClick = sendText,
                    enabled = inputEnabled && text.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.cobalt,
                        contentColor = colors.ink
                    )
                ) {
                    Text("Send")
                }
            }
        }
    }
}