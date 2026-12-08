package com.farhannz.kaitou

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.farhannz.kaitou.helpers.Logger

/**
 * Remembers that the user granted screen capture (resultCode + result data
 * Intent) so the landing page can show the permission as granted.
 *
 * The stored token is NOT replayable: on Android 14+ a consent token is single
 * use, and feeding a consumed one back into getMediaProjection() either throws
 * or makes the platform show its own re-grant dialog. So this store is only a
 * "granted during this boot" record: a capture session is started exclusively
 * from a consent that arrived with the intent, and a capture without a live
 * session asks again through ConsentRequestActivity. The record is dropped
 * when the platform or the user revokes capture, and after a reboot.
 */
object MediaProjectionPermissionStore {
    private const val PREFS_FILE = "capture_consent"
    private const val KEY_RESULT_CODE = "resultCode"
    private const val KEY_DATA = "data"
    private const val KEY_BOOT_COUNT = "bootCount"

    private val logger = Logger(MediaProjectionPermissionStore::class.simpleName!!)

    fun save(context: Context, resultCode: Int, data: Intent) {
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_RESULT_CODE, resultCode)
            .putString(KEY_DATA, data.toUri(0))
            .putInt(KEY_BOOT_COUNT, currentBootCount(context))
            .apply()
    }

    /**
     * Returns the stored (resultCode, dataIntent) pair if a consent is present
     * and has not been invalidated by a reboot, null otherwise.
     */
    fun load(context: Context): Pair<Int, Intent>? {
        val prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_RESULT_CODE) || !prefs.contains(KEY_DATA)) return null
        if (prefs.getInt(KEY_BOOT_COUNT, -1) != currentBootCount(context)) {
            logger.DEBUG("Capture consent invalidated by reboot")
            return null
        }
        return try {
            val data = Intent.parseUri(prefs.getString(KEY_DATA, null), 0)
            prefs.getInt(KEY_RESULT_CODE, Int.MIN_VALUE) to data
        } catch (e: Exception) {
            logger.ERROR("Failed to unmarshal capture consent: ${e.message}")
            clear(context)
            null
        }
    }

    /**
     * Whether the user granted capture since the last reboot and has not
     * revoked it since. A true result does NOT mean a token can be reused:
     * a capture without a live session re-asks for consent.
     */
    fun isValid(context: Context): Boolean = load(context) != null

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun currentBootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
    } catch (e: Exception) {
        logger.WARNING("Failed to read BOOT_COUNT: ${e.message}")
        -1
    }
}
