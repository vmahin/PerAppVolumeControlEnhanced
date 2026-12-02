package fuck.individualappaudiovolumecontrol.droidvendorssuck.core

/**
 * Shared, process-wide per-app volume UI state used by the main-screen list,
 * the volume overlay and the controller service so all three surfaces agree.
 *
 * The persisted per-app target volume lives in [VolumeStore] (the single source
 * of truth every surface reads and writes). This object adds the two pieces of
 * state that the store cannot hold:
 *
 *  - [touching]: which volume rows a user is currently dragging. The periodic
 *    list refreshes skip those rows so a rebuild can never destroy a slider
 *    mid-drag or write a stale value back into it.
 *  - [realPercent]: the last volume actually read back from the player after an
 *    apply (0-100). When an apply fails or the app changed its own volume, the
 *    sliders show this real value instead of the un-applied target, so the UI
 *    reflects reality and never silently disagrees with it.
 *  - [lastNonZeroPercent]: the last non-zero volume (0-100) remembered before a
 *    mute. The mute buttons in the main list, the overlay and the notification
 *    all read and write this single shared map, so all three surfaces restore
 *    the same value after unmute.
 *  - [mutedTarget]: the shared per-app mute state. [MuteController.setMuted]
 *    writes it once per tap, from the same target used for the apply and the
 *    icon, so the overlay, the main list and the notification always agree on
 *    what mute state was requested (the read-back real volume is the ground
 *    truth and overrides it when the audio did not reach the target).
 *
 * All access is synchronized; the controller service writes [setRealPercent]
 * from its apply worker thread while the UI reads it on the main thread.
 */
object VolumeUiState {
    private val lock = Any()
    private val touching = mutableSetOf<String>()
    private val realPercent = mutableMapOf<String, Int>()
    private val lastNonZeroPercent = mutableMapOf<String, Int>()
    private val mutedTarget = mutableMapOf<String, Boolean>()

    /** Marks a volume row (by [VolumeStore.VolumeKey.storageKey]) as being dragged or released. */
    fun setTouching(storageKey: String, active: Boolean) {
        synchronized(lock) {
            if (active) touching.add(storageKey) else touching.remove(storageKey)
        }
    }

    fun isTouching(storageKey: String): Boolean = synchronized(lock) { storageKey in touching }

    /** True while any slider anywhere (main screen or overlay) is being dragged. */
    fun anyTouching(): Boolean = synchronized(lock) { touching.isNotEmpty() }

    /** Records the volume (0-100) actually read back from the player after an apply. */
    fun setRealPercent(storageKey: String, percent: Int) {
        synchronized(lock) { realPercent[storageKey] = percent }
    }

    /** Last read-back real volume for a row, or null if no read-back happened yet. */
    fun realPercentOrNull(storageKey: String): Int? = synchronized(lock) { realPercent[storageKey] }

    fun clearRealPercent(storageKey: String) {
        synchronized(lock) { realPercent.remove(storageKey) }
    }

    /** Remembers the last non-zero volume (0-100) of a row before it was muted.
     *  Shared by the main list, overlay and notification mute buttons. */
    fun setLastNonZeroPercent(storageKey: String, percent: Int) {
        synchronized(lock) { lastNonZeroPercent[storageKey] = percent }
    }

    /** Last remembered non-zero volume (0-100) to restore on unmute, or null. */
    fun lastNonZeroPercentOrNull(storageKey: String): Int? =
        synchronized(lock) { lastNonZeroPercent[storageKey] }

    fun clearLastNonZeroPercent(storageKey: String) {
        synchronized(lock) { lastNonZeroPercent.remove(storageKey) }
    }

    /** Shared per-app mute state, written once per tap from the same target that
     *  drives the apply and the icon (see [MuteController]). */
    fun setMutedTarget(storageKey: String, muted: Boolean) {
        synchronized(lock) { mutedTarget[storageKey] = muted }
    }

    /** Last requested mute state for a row, or null if not set yet. */
    fun mutedTargetOrNull(storageKey: String): Boolean? =
        synchronized(lock) { mutedTarget[storageKey] }

    fun clearMutedTarget(storageKey: String) {
        synchronized(lock) { mutedTarget.remove(storageKey) }
    }
}