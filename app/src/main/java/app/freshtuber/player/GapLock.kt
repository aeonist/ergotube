package app.freshtuber.player

import android.content.Context
import android.os.PowerManager

/**
 * Keeps the phone awake between two items played in the background. While a song or video
 * plays, the player holds its own wake lock; in the gap after it ends (looking up the next one,
 * the autoplay countdown) nothing does, and with the screen off the phone can fall asleep in
 * the middle of the lookup, so the next item never starts. Held with a timeout, so a lookup that
 * never ends cannot keep the phone awake.
 */
class GapLock(context: Context, tag: String) {
    private val wake = context.applicationContext.getSystemService(PowerManager::class.java)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ErgoTube:$tag")
        ?.apply { setReferenceCounted(false) }

    fun hold(timeoutMs: Long = TIMEOUT_MS) {
        runCatching { wake?.acquire(timeoutMs) }
    }

    fun release() {
        runCatching { if (wake?.isHeld == true) wake.release() }
    }

    private companion object {
        const val TIMEOUT_MS = 45_000L
    }
}
