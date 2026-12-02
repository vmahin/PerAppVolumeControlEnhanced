package fuck.individualappaudiovolumecontrol.droidvendorssuck.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.DeferredPreferenceStore
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.MuteController
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.NotificationPrefs
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.SetupStatus
import fuck.individualappaudiovolumecontrol.droidvendorssuck.core.VolumeStore

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_PAGE_NEXT -> {
                updateNotificationPage(context, 1)
                PlaybackControllerService.requestNotificationRefresh(context)
                return
            }
            ACTION_PAGE_PREV -> {
                updateNotificationPage(context, -1)
                PlaybackControllerService.requestNotificationRefresh(context)
                return
            }
        }
        val packageName = intent.getStringExtra(EXTRA_PACKAGE) ?: return
        val rawUserId = intent.getIntExtra(EXTRA_USER_ID, USER_ID_NONE)
        val userId = if (rawUserId == USER_ID_NONE) null else rawUserId
        val store = VolumeStore(context)
        val key = VolumeStore.VolumeKey(packageName, userId)
        if (!SetupStatus.isControlReady(context)) {
            Toast.makeText(
                context,
                "Controls disabled; open Setup Check",
                Toast.LENGTH_SHORT
            ).show()
        }
        when (intent.action) {
            ACTION_ADJUST -> {
                val delta = intent.getFloatExtra(EXTRA_DELTA, 0f)
                val current = store.getVolume(key) ?: 1f
                val next = (current + delta).coerceIn(0f, 1f)
                store.setVolume(key, next)
                rememberNonZeroIfNeeded(context, key, next)
                PlaybackControllerService.requestReapply(context)
            }
            ACTION_SET -> {
                val percent = intent.getIntExtra(EXTRA_PERCENT, 100)
                val next = (percent.coerceIn(0, 100) / 100f)
                store.setVolume(key, next)
                rememberNonZeroIfNeeded(context, key, next)
                PlaybackControllerService.requestReapply(context)
            }
            ACTION_TOGGLE_MUTE -> {
                // Compute the target ONCE per tap from the shared per-app mute
                // state, then apply it explicitly (never a toggle), exactly like
                // the overlay and the in-app list. The notification label is
                // rebuilt by the controller service after each apply with the
                // fresh real volume, so no view correction is needed here.
                val before = MuteController.isMuted(key, store)
                val target = !before
                MuteController.setMuted(
                    key,
                    target,
                    store,
                    { PlaybackControllerService.requestReapply(context) }
                ) { /* notification label is rebuilt by the service */ }
                MuteController.scheduleReadbackCheck(key, before, target) { }
            }
        }
    }

    private fun rememberNonZeroIfNeeded(context: Context, key: VolumeStore.VolumeKey, value: Float) {
        if (value > 0f) {
            rememberNonZero(context, key, value)
        }
    }

    private fun rememberNonZero(context: Context, key: VolumeStore.VolumeKey, value: Float) {
        deferredStore(context).update { put(key.storageKey(), value) }
    }

    private fun updateNotificationPage(context: Context, delta: Int) {
        val prefs = NotificationPrefs(context)
        val current = prefs.getPage()
        val next = (current + delta).coerceAtLeast(0)
        prefs.setPage(next)
    }

    companion object {
        const val ACTION_ADJUST = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.NOTIF_ADJUST"
        const val ACTION_SET = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.NOTIF_SET"
        const val ACTION_TOGGLE_MUTE = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.NOTIF_TOGGLE_MUTE"
        const val ACTION_PAGE_NEXT = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.NOTIF_PAGE_NEXT"
        const val ACTION_PAGE_PREV = "fuck.individualappaudiovolumecontrol.droidvendorssuck.action.NOTIF_PAGE_PREV"
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_USER_ID = "user_id"
        const val EXTRA_DELTA = "delta"
        const val EXTRA_PERCENT = "percent"
        const val USER_ID_NONE = -1
        private const val PREFS_NAME = "notif_volume"

        @Volatile
        private var store: DeferredPreferenceStore? = null

        private fun deferredStore(context: Context): DeferredPreferenceStore {
            return store ?: DeferredPreferenceStore(context.applicationContext, PREFS_NAME)
                .also { store = it }
        }
    }
}
