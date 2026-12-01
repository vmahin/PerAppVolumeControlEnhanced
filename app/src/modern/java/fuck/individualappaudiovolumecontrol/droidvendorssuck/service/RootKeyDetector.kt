package fuck.individualappaudiovolumecontrol.droidvendorssuck.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.OverlayPrefs
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.RootShell
import kotlin.concurrent.thread

/**
 * Root-based hardware volume-key detection.
 *
 * Watches `su -c getevent` output directly on rooted devices so the volume
 * buttons trigger the existing overlay without the Accessibility service.
 * When root is unavailable it falls back to the Accessibility path (the
 * existing [VolumeKeyAccessibilityService]), per [Config.fallBackToAccessibility].
 *
 * The detector runs in the app process, which the foreground controller
 * service keeps alive. [startDetector] is idempotent (safe to call on every
 * Activity resume); [stopDetector] tears the getevent process down.
 */
object RootKeyDetector {
    private const val TAG = "RootKeys"
    private const val LONG_PRESS_THRESHOLD_MS = 400L
    private const val RESTART_BASE_DELAY_MS = 200L
    private const val MAX_RESTART_ATTEMPTS = 5
    private const val DEVICE_SCAN_TIMEOUT_MS = 3000L

    enum class KeyAction { PRESSED, RELEASED }

    data class KeyEvent(
        val action: KeyAction,
        val keyCode: Int,
        val keyName: String,
        val timestampMs: Long,
        val isLongPress: Boolean = false,
    )

    data class Config(
        val useRoot: Boolean = true,
        val fallBackToAccessibility: Boolean = true,
    )

    @Volatile
    private var running = false

    @Volatile
    private var currentProcess: Process? = null

    fun startDetector(
        service: Context,
        onEvent: (KeyEvent) -> Unit,
        config: Config = Config(),
    ) {
        if (running) {
            Log.i(TAG, "Detector already running")
            return
        }
        if (!config.useRoot) {
            Log.i(TAG, "useRoot=false; not starting root key detector")
            return
        }
        if (!RootShell.isAvailable()) {
            markProcessRunning(service, false)
            if (config.fallBackToAccessibility) {
                Log.i(TAG, "Root unavailable, falling back to accessibility mode")
            } else {
                Log.w(TAG, "Root unavailable and fallBackToAccessibility=false")
            }
            return
        }

        running = true
        thread(name = "RootKeyDetector") {
            var attempts = 0
            while (running) {
                val devicePaths = discoverVolumeDevices()
                if (devicePaths.isEmpty()) {
                    Log.w(TAG, "No volume key devices found via getevent -p")
                    markProcessRunning(service, false)
                    return@thread
                }
                val process = startGeteventProcess(devicePaths)
                if (process == null) {
                    Log.e(TAG, "Failed to start getevent process")
                    markProcessRunning(service, false)
                    return@thread
                }
                currentProcess = process
                markProcessRunning(service, true)
                Log.i(TAG, "Watching volume keys: ${devicePaths.joinToString(", ")}")
                readEvents(process, onEvent)
                if (!running) break
                attempts += 1
                val backoffMs = RESTART_BASE_DELAY_MS * (1L shl minOf(attempts, 4))
                Log.w(TAG, "getevent exited; restart in ${backoffMs}ms (attempt $attempts)")
                if (attempts >= MAX_RESTART_ATTEMPTS) {
                    Log.e(TAG, "Max restart attempts reached, giving up")
                    markProcessRunning(service, false)
                    running = false
                    return@thread
                }
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    running = false
                    return@thread
                }
            }
            markProcessRunning(service, false)
        }
    }

    fun stopDetector(service: Context) {
        running = false
        try {
            currentProcess?.destroy()
        } catch (_: Throwable) {
            // Best effort.
        }
        currentProcess = null
        markProcessRunning(service, false)
    }

    private fun markProcessRunning(service: Context, processRunning: Boolean) {
        runCatching {
            OverlayPrefs(service.applicationContext).setRootKeyProcessRunning(processRunning)
        }
    }

    /** Discovers input devices exposing both volume keys via `su -c getevent -p`. */
    private fun discoverVolumeDevices(): List<String> {
        val result = RootShell.run("getevent -p", timeoutMs = DEVICE_SCAN_TIMEOUT_MS)
        if (result.exitCode != 0 || result.stdout.isBlank()) {
            Log.w(TAG, "getevent -p failed: ${result.stdout.take(100)}")
            return emptyList()
        }

        val volumeDevices = mutableListOf<String>()
        var currentDevice: String? = null
        var hasVolUp = false
        var hasVolDown = false

        fun finishDevice() {
            val device = currentDevice
            if (device != null && hasVolUp && hasVolDown && !volumeDevices.contains(device)) {
                volumeDevices.add(device)
            }
            currentDevice = null
            hasVolUp = false
            hasVolDown = false
        }

        for (rawLine in result.stdout.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            // Device block start: modern "add device N: /dev/input/eventN" or
            // legacy "Input device Found: /dev/input/eventN".
            if (line.startsWith("add device ") || line.startsWith("Input device Found:")) {
                finishDevice()
                currentDevice = line.substringAfter(':').trim()
                    .takeIf { it.startsWith("/dev/input/") }
                continue
            }
            if (currentDevice != null) {
                if (line.contains("KEY_VOLUMEUP")) hasVolUp = true
                if (line.contains("KEY_VOLUMEDOWN")) hasVolDown = true
            }
        }
        finishDevice()

        Log.i(TAG, "Found ${volumeDevices.size} devices with both volume up and down keys")
        return volumeDevices
    }

    private fun startGeteventProcess(devicePaths: List<String>): Process? {
        val cmd = if (devicePaths.size == 1) {
            "getevent -lq ${devicePaths[0]}"
        } else {
            "getevent -l ${devicePaths.joinToString(" ")}"
        }
        return try {
            ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start getevent process", e)
            null
        }
    }

    /**
     * Reads labeled EV_KEY lines until the process exits. Emits [KeyAction.PRESSED]
     * on DOWN and [KeyAction.RELEASED] on UP (with the long-press flag); REPEAT
     * and non-volume keys are ignored. Handles both prefixed (multi-device
     * `getevent -l`) and unprefixed (single-device `getevent -lq`) output.
     */
    private fun readEvents(process: Process, onEvent: (KeyEvent) -> Unit) {
        val readerThread = thread(name = "RootKeyDetector-Reader") {
            var lastDownTime = 0L
            try {
                process.inputStream.bufferedReader().use { reader ->
                    while (running) {
                        val line = reader.readLine() ?: break
                        val tokens = line.trim().split(Regex("\\s+"))
                        val evIndex = tokens.indexOf("EV_KEY")
                        if (evIndex < 0 || evIndex + 2 >= tokens.size) continue
                        val keyName = tokens[evIndex + 1]
                        val keyAction = tokens[evIndex + 2]
                        if (keyName != "KEY_VOLUMEUP" && keyName != "KEY_VOLUMEDOWN") continue
                        val now = SystemClock.elapsedRealtime()
                        val keyCode = if (keyName == "KEY_VOLUMEUP") {
                            android.view.KeyEvent.KEYCODE_VOLUME_UP
                        } else {
                            android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                        }
                        when (keyAction) {
                            "DOWN" -> {
                                lastDownTime = now
                                onEvent(KeyEvent(KeyAction.PRESSED, keyCode, keyName, now))
                            }
                            "UP" -> {
                                val durationMs = if (lastDownTime > 0L) now - lastDownTime else 0L
                                onEvent(
                                    KeyEvent(
                                        action = KeyAction.RELEASED,
                                        keyCode = keyCode,
                                        keyName = keyName,
                                        timestampMs = now,
                                        isLongPress = durationMs >= LONG_PRESS_THRESHOLD_MS,
                                    )
                                )
                                lastDownTime = 0L
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error reading getevent output", e)
            }
        }
        try {
            process.waitFor()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        readerThread.join(500)
    }
}
