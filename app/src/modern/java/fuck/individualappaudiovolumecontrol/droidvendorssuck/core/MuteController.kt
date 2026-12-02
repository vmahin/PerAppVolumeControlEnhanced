package fuck.individualappaudiovolumecontrol.droidvendorssuck.core

import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * The single per-app mute implementation shared by the overlay, the in-app
 * list and the notification action receiver, so all three surfaces apply the
 * same target and keep the same shared state.
 *
 * The audio apply itself is asynchronous: [setMuted] persists the target and
 * queues an apply on the controller service's worker thread, which then reads
 * the real player volume back into [VolumeUiState.realPercent]. Because of
 * that delay, the icon must never be trusted from the tap alone - the real
 * read-back is the ground truth and overrides the requested state when they
 * disagree ([scheduleReadbackCheck]).
 */
object MuteController {

    private const val TAG_VOL_MUTE = "VolMute"

    /** How long after a tap we wait for the async apply + read-back to land. */
    private const val READBACK_DELAY_MS = 400L

    /**
     * Current mute state of an app, read from the shared per-app state
     * ([VolumeUiState]) - never from a view or a cached copy:
     * the read-back real volume when known, else the shared muted target,
     * else the stored target volume.
     */
    fun isMuted(key: VolumeStore.VolumeKey, store: VolumeStore): Boolean {
        val storageKey = key.storageKey()
        val real = VolumeUiState.realPercentOrNull(storageKey)
        if (real != null) return real <= 0
        val shared = VolumeUiState.mutedTargetOrNull(storageKey)
        if (shared != null) return shared
        return (store.getVolume(key) ?: 1f) <= 0f
    }

    /**
     * Sets the mute state of one app explicitly - never toggles.
     *
     *  - Mute = "volume 0 + remember": the current volume is remembered BEFORE
     *    zeroing it and never overwritten with 0 while muted.
     *  - Unmute restores the remembered volume; if the previous volume was 0
     *    or missing, 50% is used.
     *  - The shared per-app mute state and the [onApplied] icon callback are
     *    driven by the same [target], after the apply is queued, only here.
     */
    fun setMuted(
        key: VolumeStore.VolumeKey,
        target: Boolean,
        store: VolumeStore,
        reapply: () -> Unit,
        onApplied: (appliedPercent: Int) -> Unit
    ) {
        val storageKey = key.storageKey()
        var appliedPercent: Int
        if (target) {
            // Mute: remember the current volume BEFORE setting 0, and never
            // overwrite the remembered volume while muted (only positive
            // volumes are ever stored, never 0).
            val current = VolumeUiState.realPercentOrNull(storageKey)
                ?: ((store.getVolume(key) ?: 1f) * 100).toInt()
            if (current > 0) {
                VolumeUiState.setLastNonZeroPercent(storageKey, current)
            }
            appliedPercent = 0
        } else {
            // Unmute: restore the remembered volume; 50% if it was 0/missing.
            val restore = VolumeUiState.lastNonZeroPercentOrNull(storageKey)
                ?: (store.getVolume(key) ?: 1f).takeIf { it > 0f }?.let { (it * 100).toInt() }
                ?: 50
            appliedPercent = restore.coerceIn(1, 100)
        }
        store.setVolume(key, appliedPercent / 100f)
        // Shared state and icon come from the same target, after the apply is
        // queued, in this one place.
        VolumeUiState.setMutedTarget(storageKey, target)
        reapply()
        onApplied(appliedPercent)
    }

    /**
     * One delayed check of the real result after an apply. Logs the full
     * VolMute line (app, state before, target, real state after) and, when the
     * audio did not reach the target, warns and runs [onCorrected] so the UI
     * can rebuild the row and show the real mute state instead of the
     * optimistic target.
     */
    fun scheduleReadbackCheck(
        key: VolumeStore.VolumeKey,
        before: Boolean,
        target: Boolean,
        onCorrected: () -> Unit
    ) {
        val storageKey = key.storageKey()
        val packageName = key.packageName
        Handler(Looper.getMainLooper()).postDelayed({
            val real = VolumeUiState.realPercentOrNull(storageKey)
            val realAfter = if (real == null) null else real <= 0
            Log.i(
                TAG_VOL_MUTE,
                "app=$packageName before=${label(before)} target=${label(target)} " +
                    "realAfter=${if (realAfter == null) "unknown" else label(realAfter)}" +
                    (if (real == null) "" else " ($real%)")
            )
            if (realAfter != null && realAfter != target) {
                Log.w(
                    TAG_VOL_MUTE,
                    "app=$packageName target=${label(target)} realAfter=${label(realAfter)} " +
                        "mismatch - correcting icon to the real state"
                )
                onCorrected()
            }
        }, READBACK_DELAY_MS)
    }

    private fun label(muted: Boolean): String = if (muted) "muted" else "unmuted"
}
