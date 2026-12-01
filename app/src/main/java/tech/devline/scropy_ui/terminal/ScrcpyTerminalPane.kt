package tech.devline.scropy_ui.terminal

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.devline.scropy_ui.adb.AdbConnection

// ─── Termux-style palette ─────────────────────────────────────────────────────

private val TermBg = Color(0xFF101418)
private val TermBar = Color(0xFF171C22)
private val TermText = Color(0xFFE4E4E4)
private val TermGreen = Color(0xFF66BB6A)
private val TermRed = Color(0xFFFF6B6B)
private val TermTeal = Color(0xFF80CBC4)
private val TermDim = Color(0xFF7E8A94)
private val TermBanner = Color(0xFFA5D6A7)

private fun colorFor(kind: LineKind): Color = when (kind) {
    LineKind.NORMAL, LineKind.ECHO -> TermText
    LineKind.ERROR -> TermRed
    LineKind.INFO -> TermTeal
    LineKind.BANNER -> TermBanner
    LineKind.DIM -> TermDim
}

// ─── Session model ────────────────────────────────────────────────────────────

/** One Termux-like session: its own scrollback, input line, history and interpreter. */
class TermSession(
    val id: Int,
    context: Context,
    connection: AdbConnection?,
    target: StreamTarget?,
) {
    val lines = mutableStateListOf<TermLine>().apply { addAll(terminalWelcome()) }
    var input by mutableStateOf("")
    var busy by mutableStateOf(false)
    var historyIndex = -1
    var job: Job? = null
    val interpreter = TerminalInterpreter(context, connection, target)
}

// ─── Pane ─────────────────────────────────────────────────────────────────────

/**
 * A Termux-styled interactive terminal tab.
 *
 * Pure UI over [TerminalInterpreter]: no real shell, no PTY, no subprocess.
 * Multiple sessions (Termux style), prompt `scrcpy@android$❯`, extra-keys row,
 * command history (Up/Down), Tab completion, Ctrl+C interruption.
 *
 * [connection] may be null in the always-available root Terminal tab: the
 * session then establishes its own target with `adb pair` / `adb connect`.
 */
@Composable
fun ScrcpyTerminalPane(
    connection: AdbConnection?,
    streamTarget: StreamTarget?,
    modifier: Modifier = Modifier,
    onLastSessionExit: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }

    var nextId by remember { mutableIntStateOf(1) }
    val sessions = remember(connection) {
        mutableStateListOf(TermSession(0, context, connection, streamTarget))
    }
    var activeId by remember { mutableIntStateOf(0) }
    val activeSession = sessions.firstOrNull { it.id == activeId } ?: sessions.first()

    // Release ADB connections opened by `adb connect` when the pane goes away.
    DisposableEffect(sessions) {
        onDispose { sessions.forEach { it.interpreter.close() } }
    }

    // ── Scrolling ──────────────────────────────────────────────────────────
    val listState = rememberLazyListState()
    LaunchedEffect(activeSession.id, activeSession.lines.size) {
        val last = activeSession.lines.size - 1
        if (last >= 0) listState.scrollToItem(last)
    }

    // ── Actions ────────────────────────────────────────────────────────────

    fun interrupt() {
        val s = activeSession
        if (s.busy) {
            s.interpreter.cancel()
            s.job?.cancel()
        } else {
            s.lines.add(TermLine("^C", LineKind.DIM))
            s.input = ""
        }
    }

    fun historyMove(older: Boolean) {
        val s = activeSession
        val hist = s.interpreter.history
        if (hist.isEmpty()) return
        var idx = s.historyIndex
        if (older) {
            idx = if (idx < 0) hist.size - 1 else (idx - 1).coerceAtLeast(0)
        } else {
            if (idx < 0) return
            idx++
            if (idx >= hist.size) {
                s.historyIndex = -1
                s.input = ""
                return
            }
        }
        s.historyIndex = idx
        s.input = hist[idx]
    }

    fun complete() {
        val s = activeSession
        val cur = s.input
        val parts = cur.split(" ", limit = 2)
        if (parts.size == 1) {
            val matches = TerminalInterpreter.COMMANDS.filter { it.startsWith(cur) }
            when {
                matches.size == 1 -> s.input = matches[0] + " "
                matches.size > 1 -> {
                    s.lines.add(TermLine("${TerminalInterpreter.PROMPT} $cur", LineKind.ECHO))
                    s.lines.add(TermLine(matches.joinToString("   "), LineKind.INFO))
                }
            }
        } else if (parts[0] == "adb") {
            val prefix = parts[1]
            val matches = TerminalInterpreter.ADB_SUBCOMMANDS.filter { it.startsWith(prefix) }
            when {
                matches.size == 1 -> s.input = "adb ${matches[0]} "
                matches.size > 1 -> {
                    s.lines.add(TermLine("${TerminalInterpreter.PROMPT} $cur", LineKind.ECHO))
                    s.lines.add(TermLine(matches.joinToString("   "), LineKind.INFO))
                }
            }
        }
    }

    fun closeSession(s: TermSession) {
        s.job?.cancel()
        s.interpreter.close()
        val idx = sessions.indexOf(s).coerceAtLeast(0)
        sessions.remove(s)
        if (sessions.isEmpty()) {
            // Last session ended: leave a fresh terminal behind and go back to Shell.
            val fresh = TermSession(nextId++, context, connection, streamTarget)
            sessions.add(fresh)
            activeId = fresh.id
            onLastSessionExit()
        } else {
            activeId = sessions[idx.coerceAtMost(sessions.size - 1)].id
        }
    }

    fun addSession() {
        val s = TermSession(nextId++, context, connection, streamTarget)
        sessions.add(s)
        activeId = s.id
    }

    fun submit() {
        val s = activeSession
        if (s.busy) return
        val raw = s.input
        s.lines.add(TermLine("${TerminalInterpreter.PROMPT} $raw", LineKind.ECHO))
        s.input = ""
        s.historyIndex = -1
        if (raw.isBlank()) return

        // Emit on the main thread, in order, while the command runs on IO.
        val emit: (TermLine) -> Unit = { line -> scope.launch { s.lines.add(line) } }
        s.busy = true
        s.job = scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) { s.interpreter.exec(raw, emit) }
                when (outcome) {
                    ExecOutcome.CLEAR -> s.lines.clear()
                    ExecOutcome.EXIT -> closeSession(s)
                    ExecOutcome.OK -> Unit
                }
            } catch (e: CancellationException) {
                s.lines.add(TermLine("^C", LineKind.DIM))
            } catch (e: Exception) {
                s.lines.add(
                    TermLine("error: ${e.message ?: e::class.simpleName ?: "failed"}", LineKind.ERROR)
                )
            } finally {
                s.busy = false
                s.job = null
            }
        }
    }

    // ── UI ─────────────────────────────────────────────────────────────────

    val tapToFocus = remember { MutableInteractionSource() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(TermBg)
            .clickable(interactionSource = tapToFocus, indication = null) {
                focusRequester.requestFocus()
            },
    ) {
        // Session strip (Termux-style session switcher)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(TermBar)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            sessions.forEach { s ->
                val isActive = s.id == activeId
                Text(
                    text = " ${s.id + 1} ",
                    color = if (isActive) Color(0xFF0D1117) else TermDim,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .background(
                            color = if (isActive) TermGreen else Color.Transparent,
                            shape = RoundedCornerShape(6.dp),
                        )
                        .clickable { activeId = s.id }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.width(2.dp))
            Text(
                text = "✕",
                color = if (sessions.size > 1) TermDim else TermDim.copy(alpha = 0.45f),
                fontSize = 14.sp,
                modifier = Modifier
                    .clickable { closeSession(activeSession) }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
            Text(
                text = "+",
                color = TermGreen,
                fontSize = 17.sp,
                modifier = Modifier
                    .clickable { addSession() }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = "session ${activeSession.id + 1}/${sessions.size}",
                color = TermDim,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        // Scrollback
        SelectionContainer {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                itemsIndexed(activeSession.lines) { _, line ->
                    Text(
                        text = line.text.ifEmpty { " " },
                        color = colorFor(line.kind),
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        // Prompt + input
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = TerminalInterpreter.PROMPT,
                color = TermGreen,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.width(6.dp))
            BasicTextField(
                value = activeSession.input,
                onValueChange = { activeSession.input = it },
                singleLine = true,
                textStyle = TextStyle(
                    color = TermText,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                ),
                cursorBrush = SolidColor(TermGreen),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            ev.key == Key.Enter || ev.key == Key.NumPadEnter -> {
                                submit(); true
                            }
                            ev.key == Key.Tab -> {
                                complete(); true
                            }
                            ev.key == Key.DirectionUp -> {
                                historyMove(older = true); true
                            }
                            ev.key == Key.DirectionDown -> {
                                historyMove(older = false); true
                            }
                            ev.nativeKeyEvent.isCtrlPressed && ev.key == Key.C -> {
                                interrupt(); true
                            }
                            ev.nativeKeyEvent.isCtrlPressed && ev.key == Key.L -> {
                                if (!activeSession.busy) activeSession.lines.clear()
                                true
                            }
                            else -> false
                        }
                    },
            )
            if (activeSession.busy) {
                Spacer(Modifier.width(6.dp))
                Text("…", color = TermDim, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            }
        }

        // Extra-keys row (Termux style)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(TermBar)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExtraKey("ESC") {
                if (activeSession.busy) interrupt() else activeSession.input = ""
            }
            ExtraKey("TAB") { complete() }
            ExtraKey("⌃C") { interrupt() }
            ExtraKey("⌃L") {
                if (!activeSession.busy) activeSession.lines.clear()
            }
            ExtraKey("↑") { historyMove(older = true) }
            ExtraKey("↓") { historyMove(older = false) }
            ExtraKey("/") { activeSession.input += "/" }
            ExtraKey("-") { activeSession.input += "-" }
            ExtraKey("|") { activeSession.input += "|" }
            ExtraKey("~") { activeSession.input += "~" }
            ExtraKey(":") { activeSession.input += ":" }
        }
    }
}

@Composable
private fun ExtraKey(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = TermText,
        fontSize = 13.sp,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier
            .background(TermBg, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}
