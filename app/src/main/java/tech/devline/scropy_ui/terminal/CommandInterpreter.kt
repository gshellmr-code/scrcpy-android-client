package tech.devline.scropy_ui.terminal

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tech.devline.scropy_ui.StreamActivity
import tech.devline.scropy_ui.adb.AdbAuthHelper
import tech.devline.scropy_ui.adb.AdbConnection
import tech.devline.scropy_ui.adb.AdbPairing
import tech.devline.scropy_ui.adb.AdbStream
import tech.devline.scropy_ui.adb.AdbSync
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

// ─── Terminal data model ──────────────────────────────────────────────────────

/** Target used by the terminal's `scrcpy` command to launch the mirror player. */
sealed interface StreamTarget {
    data class Tcp(val host: String, val port: Int) : StreamTarget
    data class Usb(val device: UsbDevice) : StreamTarget
}

/** Color role of one output line in the terminal view. */
enum class LineKind { NORMAL, ECHO, ERROR, INFO, BANNER, DIM }

/** One rendered line of terminal output. */
data class TermLine(val text: String, val kind: LineKind)

/** What the pane must do after a command finished. */
enum class ExecOutcome { OK, CLEAR, EXIT }

// ─── Welcome banner (Termux style) ────────────────────────────────────────────

fun terminalWelcome(): List<TermLine> = buildList {
    add(TermLine("Welcome to Scrcpy Terminal!", LineKind.BANNER))
    add(TermLine("Termux-style workspace for ADB & Scrcpy — there is no real shell here.", LineKind.DIM))
    add(TermLine("Commands run through the embedded ADB/Scrcpy interpreter.", LineKind.DIM))
    add(TermLine("Works with no device attached: 'adb pair' + 'adb connect' set up a target.", LineKind.DIM))
    add(TermLine("", LineKind.NORMAL))
    add(TermLine("Working with ADB:", LineKind.INFO))
    add(TermLine("  adb devices                    list attached devices", LineKind.NORMAL))
    add(TermLine("  adb connect <host>:<port>      connect to a device over TCP", LineKind.NORMAL))
    add(TermLine("  adb pair <host>:<port> <code>  pair wireless debugging (Android 11+)", LineKind.NORMAL))
    add(TermLine("  adb shell <command>            run a one-shot command on the device", LineKind.NORMAL))
    add(TermLine("  adb push/pull <src> <dst>      copy files to/from the device", LineKind.NORMAL))
    add(TermLine("  adb install <local.apk>        install an APK from app storage", LineKind.NORMAL))
    add(TermLine("  adb logcat                     stream device logs (Ctrl+C to stop)", LineKind.NORMAL))
    add(TermLine("  adb help                       full adb command list", LineKind.NORMAL))
    add(TermLine("", LineKind.NORMAL))
    add(TermLine("Working with Scrcpy:", LineKind.INFO))
    add(TermLine("  scrcpy                         start screen mirroring", LineKind.NORMAL))
    add(TermLine("  scrcpy --help                  scrcpy options", LineKind.NORMAL))
    add(TermLine("", LineKind.NORMAL))
    add(TermLine("Type 'help' for all commands, 'exit' to close this session.", LineKind.DIM))
}

// ─── Interpreter ──────────────────────────────────────────────────────────────

/**
 * A Termux-style interpreter that only understands ADB and Scrcpy commands.
 * It never spawns a local shell: ADB commands run over the app's own
 * [AdbConnection], `adb shell ...` executes ON THE DEVICE, and `scrcpy`
 * launches the app's mirror player.
 */
class TerminalInterpreter(
    private val context: Context,
    baseConnection: AdbConnection?,
    private val streamTarget: StreamTarget?,
) {
    companion object {
        const val PROMPT = "scrcpy@android\$❯"

        /** First tokens offered by Tab-completion. */
        val COMMANDS = listOf(
            "help", "clear", "cls", "history", "version", "about",
            "exit", "quit", "adb", "scrcpy",
        )

        /** `adb <sub>` tokens offered by Tab-completion. */
        val ADB_SUBCOMMANDS = listOf(
            "devices", "connect", "disconnect", "pair", "shell", "push", "pull",
            "install", "get-state", "get-serialno", "version", "logcat", "help",
        )
    }

    private val base = baseConnection

    /**
     * Connection used by commands. Starts as the workspace connection, or null in
     * the always-available (connectionless) root Terminal — there, `adb connect`
     * establishes the target.
     */
    var connection: AdbConnection? = baseConnection
        private set

    /** Connection created by `adb connect` (closed with `close()` / `disconnect`). */
    private var owned: AdbConnection? = null

    /** TCP target created by `adb connect`, used by `scrcpy` when no stream target is attached. */
    private var ownedTarget: StreamTarget.Tcp? = null

    /** Per-session command history (oldest first). */
    val history = mutableListOf<String>()

    /** Stream of the currently running long command, for Ctrl+C. */
    @Volatile
    private var activeStream: AdbStream? = null

    /** Abort the running command (Ctrl+C): closes the active ADB stream. */
    fun cancel() {
        activeStream?.let { s -> runCatching { s.close() } }
        activeStream = null
    }

    /** Close connections this interpreter opened. The workspace connection is never touched. */
    fun close() {
        cancel()
        owned?.let { c -> runCatching { c.close() } }
        owned = null
        ownedTarget = null
    }

    /** The live connection, or a friendly error when this session has no target yet. */
    private fun conn(): AdbConnection =
        connection ?: throw IOException("no device connection — run 'adb connect <host>:<port>' first")

    // ── Entry point ────────────────────────────────────────────────────────

    suspend fun exec(rawLine: String, emit: (TermLine) -> Unit): ExecOutcome =
        withContext(Dispatchers.IO) { dispatch(rawLine, emit) }

    private suspend fun dispatch(rawLine: String, emit: (TermLine) -> Unit): ExecOutcome {
        val line = rawLine.trim()
        if (line.isEmpty()) return ExecOutcome.OK

        if (history.lastOrNull() != line) history.add(line)
        if (history.size > 200) history.removeAt(0)

        val tokens = tokenize(line)
        if (tokens.isEmpty()) return ExecOutcome.OK

        return when (val cmd = tokens[0]) {
            "help" -> { help(emit); ExecOutcome.OK }
            "clear", "cls" -> ExecOutcome.CLEAR
            "history" -> { historyCmd(emit); ExecOutcome.OK }
            "version", "about" -> { versionInfo(emit); ExecOutcome.OK }
            "exit", "quit" -> ExecOutcome.EXIT

            "adb" -> {
                try {
                    adbCmd(tokens, emit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    emitErr(emit, "adb: ${e.message ?: "I/O error"}")
                } catch (e: Exception) {
                    emitErr(emit, "adb: ${e.message ?: e::class.simpleName ?: "error"}")
                }
                ExecOutcome.OK
            }

            "scrcpy" -> {
                try {
                    scrcpyCmd(tokens, emit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emitErr(emit, "scrcpy: ${e.message ?: e::class.simpleName ?: "error"}")
                }
                ExecOutcome.OK
            }

            else -> {
                emitErr(emit, "command not found: $cmd — type 'help' for the command list")
                ExecOutcome.OK
            }
        }
    }

    // ── Builtins ───────────────────────────────────────────────────────────

    private fun help(emit: (TermLine) -> Unit) {
        emit(TermLine("Scrcpy Terminal — available commands", LineKind.BANNER))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Session", LineKind.INFO))
        emit(TermLine("  help              show this help", LineKind.NORMAL))
        emit(TermLine("  clear, cls        clear the screen", LineKind.NORMAL))
        emit(TermLine("  history           show command history", LineKind.NORMAL))
        emit(TermLine("  version           show version info", LineKind.NORMAL))
        emit(TermLine("  exit, quit        close this session", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("ADB (embedded client)", LineKind.INFO))
        emit(TermLine("  adb devices                    list attached devices", LineKind.NORMAL))
        emit(TermLine("  adb connect <host>:<port>      connect over TCP", LineKind.NORMAL))
        emit(TermLine("  adb disconnect                 drop the terminal's TCP link", LineKind.NORMAL))
        emit(TermLine("  adb pair <host>:<port> <code>  pair wireless debugging", LineKind.NORMAL))
        emit(TermLine("  adb shell <command>            run a command ON THE DEVICE", LineKind.NORMAL))
        emit(TermLine("  adb push <local> <remote>      copy a file to the device", LineKind.NORMAL))
        emit(TermLine("  adb pull <remote> <local>      copy a file from the device", LineKind.NORMAL))
        emit(TermLine("  adb install <local.apk>        install an APK", LineKind.NORMAL))
        emit(TermLine("  adb get-state                  show connection state", LineKind.NORMAL))
        emit(TermLine("  adb get-serialno               show device serial", LineKind.NORMAL))
        emit(TermLine("  adb logcat                     stream logs (Ctrl+C to stop)", LineKind.NORMAL))
        emit(TermLine("  adb version | adb help         version / full adb help", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Scrcpy", LineKind.INFO))
        emit(TermLine("  scrcpy [options]               start screen mirroring", LineKind.NORMAL))
        emit(TermLine("  scrcpy --help                  scrcpy options", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("No real shell: local paths live in this app's storage.", LineKind.DIM))
        emit(TermLine("adb shell runs on the connected device, not on this phone's UI.", LineKind.DIM))
    }

    private fun historyCmd(emit: (TermLine) -> Unit) {
        if (history.isEmpty()) {
            emitDim(emit, "(no history)")
            return
        }
        history.forEachIndexed { i, h ->
            emitOut(emit, "  ${(i + 1).toString().padStart(3)}  $h")
        }
    }

    private fun versionInfo(emit: (TermLine) -> Unit) {
        emit(TermLine("Scrcpy Terminal 1.0.0", LineKind.BANNER))
        emitOut(emit, "scrcpy-android-client v2 (ADB + Scrcpy workspace)")
        emitOut(emit, "Embedded ADB/Scrcpy interpreter — no real shell, no local commands.")
        emitOut(emit, "Prompt: $PROMPT")
    }

    private fun adbHelp(emit: (TermLine) -> Unit) {
        emit(TermLine("Android Debug Bridge usage: adb [options] <command>", LineKind.BANNER))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Device management", LineKind.INFO))
        emit(TermLine("  adb devices                    list attached devices", LineKind.NORMAL))
        emit(TermLine("  adb connect <host>:<port>      connect to a TCP device", LineKind.NORMAL))
        emit(TermLine("  adb disconnect                 disconnect terminal TCP link", LineKind.NORMAL))
        emit(TermLine("  adb pair <host>:<port> <code>  pair with wireless debugging", LineKind.NORMAL))
        emit(TermLine("  adb get-state                  show connection state", LineKind.NORMAL))
        emit(TermLine("  adb get-serialno               show device serial", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Files & apps", LineKind.INFO))
        emit(TermLine("  adb push <local> <remote>      copy file to device", LineKind.NORMAL))
        emit(TermLine("  adb pull <remote> <local>      copy file from device", LineKind.NORMAL))
        emit(TermLine("  adb install <local.apk>        install an APK", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Device shell (runs ON the device)", LineKind.INFO))
        emit(TermLine("  adb shell <command>            run a one-shot shell command", LineKind.NORMAL))
        emit(TermLine("  adb logcat [-c] [-d] [filter]  stream or clear device logs", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Misc", LineKind.INFO))
        emit(TermLine("  adb version                    show version", LineKind.NORMAL))
        emit(TermLine("  adb help                       show this help", LineKind.NORMAL))
    }

    private fun scrcpyHelp(emit: (TermLine) -> Unit) {
        emit(TermLine("scrcpy - Android screen mirroring (embedded)", LineKind.BANNER))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Usage: scrcpy [options]", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("Options:", LineKind.INFO))
        emit(TermLine("  -s, --serial <id>   target device serial (must match the connected device)", LineKind.NORMAL))
        emit(TermLine("  -h, --help          show this help", LineKind.NORMAL))
        emit(TermLine("", LineKind.NORMAL))
        emit(TermLine("The mirror opens in this app's player view. The connection comes from", LineKind.DIM))
        emit(TermLine("the active session (Wi-Fi TCP or USB) or your last 'adb connect'.", LineKind.DIM))
        emit(TermLine("Audio is enabled; size and fps use the app defaults in this build.", LineKind.DIM))
    }

    // ── adb ────────────────────────────────────────────────────────────────

    private suspend fun adbCmd(tokens: List<String>, emit: (TermLine) -> Unit) {
        val sub = tokens.getOrNull(1)
        if (sub == null) {
            adbHelp(emit)
            return
        }
        when (sub) {
            "help" -> adbHelp(emit)
            "version" -> adbVersion(emit)
            "devices" -> adbDevices(emit)
            "connect" -> adbConnect(tokens, emit)
            "disconnect" -> adbDisconnect(emit)
            "pair" -> adbPair(tokens, emit)
            "shell" -> adbShell(tokens, emit)
            "push" -> adbPush(tokens, emit)
            "pull" -> adbPull(tokens, emit)
            "install" -> adbInstall(tokens, emit)
            "get-state" -> adbGetState(emit)
            "get-serialno" -> adbGetSerial(emit)
            "logcat" -> adbLogcat(tokens, emit)
            else -> emitErr(emit, "adb: unknown command '$sub' — try 'adb help'")
        }
    }

    private fun adbVersion(emit: (TermLine) -> Unit) {
        emitOut(emit, "Android Debug Bridge version 1.0.41")
        emitOut(emit, "Version 36.0.0 (Scropy embedded adb client)")
        emitOut(emit, "Installed as in-app interpreter (tech.devline.scropy_ui)")
        emitOut(emit, "Running on ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
    }

    private fun adbDevices(emit: (TermLine) -> Unit) {
        emitOut(emit, "List of devices attached")
        try {
            val props = shellCapture(
                "getprop ro.serialno; getprop ro.product.model; getprop ro.product.device"
            ).lines().map { it.trim() }
            val serial = props.getOrNull(0).orEmpty()
            if (serial.isEmpty()) {
                emitDim(emit, "(connection open, but device serial unavailable)")
                return
            }
            val model = props.getOrNull(1).orEmpty()
            val product = props.getOrNull(2).orEmpty()
            val sb = StringBuilder(serial).append("\tdevice")
            if (model.isNotEmpty()) sb.append(" model:").append(model)
            if (product.isNotEmpty()) sb.append(" product:").append(product)
            sb.append(" transport_id:1")
            emitOut(emit, sb.toString())
        } catch (_: IOException) {
            emitDim(emit, "(no live connection — use 'adb connect <host>:<port>' or reconnect)")
        }
    }

    private suspend fun adbConnect(tokens: List<String>, emit: (TermLine) -> Unit) {
        val addr = tokens.getOrNull(2)
        if (addr == null) {
            emitErr(emit, "usage: adb connect <host>:<port>")
            return
        }
        val parsed = parseHostPort(addr)
        if (parsed == null) {
            emitErr(emit, "adb: invalid address '$addr' (expected <host>:<port>)")
            return
        }
        val (host, port) = parsed
        emitOut(emit, "connecting to $host:$port...")
        val newConn = AdbConnection.connectTcp(context, host, port)
        owned?.let { runCatching { it.close() } }
        owned = newConn
        connection = newConn
        ownedTarget = StreamTarget.Tcp(host, port)
        emitOut(emit, "connected to $host:$port")
    }

    private fun adbDisconnect(emit: (TermLine) -> Unit) {
        val o = owned
        if (o == null) {
            emitErr(emit, "error: no terminal-owned connection (only 'adb connect' links can be dropped)")
            return
        }
        runCatching { o.close() }
        owned = null
        ownedTarget = null
        connection = base
        emitOut(emit, "disconnected")
    }

    private suspend fun adbPair(tokens: List<String>, emit: (TermLine) -> Unit) {
        val addr = tokens.getOrNull(2)
        val code = tokens.getOrNull(3)
        if (addr == null || code == null) {
            emitErr(emit, "usage: adb pair <host>:<port> <pairing-code>")
            return
        }
        val parsed = parseHostPort(addr)
        if (parsed == null) {
            emitErr(emit, "adb: invalid address '$addr' (expected <host>:<port>)")
            return
        }
        val (host, port) = parsed
        emitOut(emit, "pairing with $host:$port ...")
        val (priv, pub) = AdbAuthHelper.getOrCreateKeys(context)
        AdbPairing.pair(host, port, code, priv, pub)
        emitOut(emit, "Successfully paired to $host:$port")
    }

    private fun adbShell(tokens: List<String>, emit: (TermLine) -> Unit) {
        val cmd = tokens.drop(2).joinToString(" ")
        if (cmd.isBlank()) {
            emitErr(emit, "adb shell: missing command (interactive shell is not available)")
            emitDim(emit, "example: adb shell ls /sdcard")
            return
        }
        val stream = conn().open("shell:$cmd")
        readStreamLines(stream, emit, LineKind.NORMAL)
    }

    private fun adbPush(tokens: List<String>, emit: (TermLine) -> Unit) {
        val localArg = tokens.getOrNull(2)
        val remote = tokens.getOrNull(3)
        if (localArg == null || remote == null) {
            emitErr(emit, "usage: adb push <local> <remote>")
            return
        }
        val file = resolveLocal(localArg)
        if (file == null) {
            emitErr(emit, "adb push: local file not found or not readable: $localArg")
            emitDim(emit, "local paths are inside this app's storage (${context.filesDir})")
            return
        }
        pushFile(file, remote, emit)
        emitOut(emit, "${file.length()} bytes pushed to $remote")
    }

    private fun pushFile(file: File, remote: String, emit: (TermLine) -> Unit) {
        val stream = conn().open("sync:")
        activeStream = stream
        try {
            val sync = AdbSync(stream.inputStream, stream.outputStream)
            var lastStep = -1
            FileInputStream(file).use { src ->
                sync.pushFileFrom(src, remote) { sent ->
                    val total = file.length().coerceAtLeast(1)
                    val pct = ((sent * 100) / total).toInt()
                    val step = pct / 10
                    if (step > lastStep) {
                        lastStep = step
                        emit(TermLine("$remote: $pct%", LineKind.DIM))
                    }
                }
            }
            sync.quit()
        } finally {
            activeStream = null
            runCatching { stream.close() }
        }
    }

    private fun adbPull(tokens: List<String>, emit: (TermLine) -> Unit) {
        val remote = tokens.getOrNull(2)
        if (remote == null) {
            emitErr(emit, "usage: adb pull <remote> [local]")
            return
        }
        val localArg = tokens.getOrNull(3) ?: remote.substringAfterLast('/')
        val dest = if (localArg.startsWith("/")) File(localArg) else File(context.filesDir, localArg)
        dest.parentFile?.mkdirs()

        val stream = conn().open("sync:")
        activeStream = stream
        try {
            val sync = AdbSync(stream.inputStream, stream.outputStream)
            FileOutputStream(dest).use { out ->
                sync.pullFileTo(remote, out)
            }
            sync.quit()
        } catch (e: IOException) {
            emitErr(emit, "adb pull: ${e.message ?: "transfer failed"}")
            emitDim(emit, "writing to ${dest.absolutePath}")
            return
        } finally {
            activeStream = null
            runCatching { stream.close() }
        }
        emitOut(emit, "${dest.length()} bytes pulled to ${dest.absolutePath}")
    }

    private fun adbInstall(tokens: List<String>, emit: (TermLine) -> Unit) {
        val localArg = tokens.getOrNull(2)
        if (localArg == null) {
            emitErr(emit, "usage: adb install <local.apk>")
            return
        }
        val apk = resolveLocal(localArg)
        if (apk == null) {
            emitErr(emit, "adb install: APK not found or not readable: $localArg")
            emitDim(emit, "local paths are inside this app's storage (${context.filesDir})")
            return
        }
        val remoteTmp = "/data/local/tmp/scropy_term_install.apk"
        emitOut(emit, "pushing ${apk.name} (${apk.length()} bytes)...")
        pushFile(apk, remoteTmp, emit)

        emitOut(emit, "installing ${apk.name} ...")
        val output = shellCapture("pm install -r $remoteTmp")
        output.lines().filter { it.isNotBlank() }.forEach { emitOut(emit, it) }
        runCatching { shellCapture("rm -f $remoteTmp") }
    }

    private fun adbGetState(emit: (TermLine) -> Unit) {
        try {
            val probe = shellCapture("echo ok").trim()
            if (probe == "ok") emitOut(emit, "device")
            else emitErr(emit, "error: device offline")
        } catch (_: IOException) {
            emitErr(emit, "error: device offline")
        }
    }

    private fun adbGetSerial(emit: (TermLine) -> Unit) {
        try {
            val serial = shellCapture("getprop ro.serialno").trim()
            if (serial.isEmpty()) emitErr(emit, "error: device offline")
            else emitOut(emit, serial)
        } catch (_: IOException) {
            emitErr(emit, "error: device offline")
        }
    }

    private fun adbLogcat(tokens: List<String>, emit: (TermLine) -> Unit) {
        val args = tokens.drop(2)
        if (args.contains("-c")) {
            shellCapture("logcat -c")
            emitOut(emit, "log cleared")
            return
        }
        emitDim(emit, "--- logcat (Ctrl+C to stop) ---")
        val suffix = if (args.isEmpty()) "" else " " + args.joinToString(" ")
        val stream = conn().open("shell:logcat$suffix")
        readStreamLines(stream, emit, LineKind.NORMAL)
    }

    // ── scrcpy ─────────────────────────────────────────────────────────────

    private fun scrcpyCmd(tokens: List<String>, emit: (TermLine) -> Unit) {
        val args = tokens.drop(1)
        if (args.any { it == "-h" || it == "--help" }) {
            scrcpyHelp(emit)
            return
        }

        var serial: String? = null
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when (a) {
                "-s", "--serial" -> {
                    val v = args.getOrNull(i + 1)
                    if (v == null) {
                        emitErr(emit, "scrcpy: option '$a' requires a value")
                        return
                    }
                    serial = v
                    i++
                }
                else -> {
                    emitErr(emit, "scrcpy: unknown option '$a' (see 'scrcpy --help')")
                    return
                }
            }
            i++
        }

        if (serial != null) {
            val actual = runCatching { shellCapture("getprop ro.serialno").trim() }.getOrNull()
            if (!actual.isNullOrEmpty() && actual != serial) {
                emitInfo(emit, "warning: serial '$serial' does not match connected device '$actual'")
            }
        }
        launchStream(emit)
    }

    private fun launchStream(emit: (TermLine) -> Unit) {
        val target = streamTarget ?: ownedTarget
        when (target) {
            null -> emitErr(
                emit,
                "scrcpy: no stream target — run 'adb connect <host>:<port>' first (or open a workspace)"
            )

            is StreamTarget.Tcp -> {
                val intent = Intent(context, StreamActivity::class.java)
                    .putExtra(StreamActivity.EXTRA_HOST, target.host)
                    .putExtra(StreamActivity.EXTRA_PORT, target.port)
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                emitInfo(emit, "Starting scrcpy mirror on ${target.host}:${target.port} ...")
            }

            is StreamTarget.Usb -> {
                val intent = Intent(context, StreamActivity::class.java)
                    .putExtra(StreamActivity.EXTRA_USB_DEVICE, target.device)
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                emitInfo(emit, "Starting scrcpy mirror over USB ...")
            }
        }
    }

    // ── Low-level helpers ──────────────────────────────────────────────────

    /** One-shot `adb shell` capture: returns the full output as a string. */
    private fun shellCapture(cmd: String): String {
        val stream = conn().open("shell:$cmd")
        activeStream = stream
        try {
            val buf = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                val n = stream.inputStream.read(chunk)
                if (n < 0) break
                buf.write(chunk, 0, n)
            }
            return buf.toString("UTF-8")
        } finally {
            activeStream = null
            runCatching { stream.close() }
        }
    }

    /** Stream an ADB stream to [emit] line by line until EOF (Ctrl+C closes the stream). */
    private fun readStreamLines(stream: AdbStream, emit: (TermLine) -> Unit, kind: LineKind) {
        activeStream = stream
        try {
            val chunk = ByteArray(8192)
            val sb = StringBuilder()
            while (true) {
                val n = stream.inputStream.read(chunk)
                if (n < 0) break
                for (idx in 0 until n) {
                    when (val c = chunk[idx].toInt().toChar()) {
                        '\n' -> {
                            emit(TermLine(sb.toString(), kind))
                            sb.setLength(0)
                        }
                        '\r' -> Unit
                        else -> sb.append(c)
                    }
                }
            }
            if (sb.isNotEmpty()) emit(TermLine(sb.toString(), kind))
        } finally {
            activeStream = null
            runCatching { stream.close() }
        }
    }

    /** Resolve a user-supplied local path against the app sandbox. */
    private fun resolveLocal(path: String): File? {
        val rel = path.removePrefix("~/")
        val candidates = mutableListOf<File>()
        if (path.startsWith("/")) {
            candidates += File(path)
        } else {
            candidates += File(rel)
            candidates += File(context.filesDir, rel)
            candidates += File(context.cacheDir, rel)
            context.getExternalFilesDir(null)?.let { candidates += File(it, rel) }
        }
        candidates += File(context.filesDir, rel)
        return candidates.firstOrNull { it.exists() && it.isFile && it.canRead() }
    }

    private fun emitOut(emit: (TermLine) -> Unit, text: String) =
        emit(TermLine(text, LineKind.NORMAL))

    private fun emitErr(emit: (TermLine) -> Unit, text: String) =
        emit(TermLine(text, LineKind.ERROR))

    private fun emitInfo(emit: (TermLine) -> Unit, text: String) =
        emit(TermLine(text, LineKind.INFO))

    private fun emitDim(emit: (TermLine) -> Unit, text: String) =
        emit(TermLine(text, LineKind.DIM))
}

// ─── Shared helpers ───────────────────────────────────────────────────────────

/** Split a command line into tokens, honouring single and double quotes. */
internal fun tokenize(line: String): List<String> {
    val tokens = mutableListOf<String>()
    val sb = StringBuilder()
    var inSingle = false
    var inDouble = false
    for (ch in line) {
        when {
            ch == '\'' && !inDouble -> inSingle = !inSingle
            ch == '"' && !inSingle -> inDouble = !inDouble
            ch.isWhitespace() && !inSingle && !inDouble -> {
                if (sb.isNotEmpty()) {
                    tokens.add(sb.toString())
                    sb.setLength(0)
                }
            }
            else -> sb.append(ch)
        }
    }
    if (sb.isNotEmpty()) tokens.add(sb.toString())
    return tokens
}

/** Parse `host:port`; returns null when malformed. */
internal fun parseHostPort(addr: String): Pair<String, Int>? {
    val idx = addr.lastIndexOf(':')
    if (idx <= 0 || idx == addr.length - 1) return null
    val port = addr.substring(idx + 1).toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    return addr.substring(0, idx) to port
}
