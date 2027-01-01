package com.oneuivolume.panel

import android.content.Context
import android.os.PowerManager

/**
 * Profil daya. Saat Mode Hemat Baterai sistem menyala, app TIDAK berhenti:
 * ia hanya mengurangi pekerjaan (efek visual, sensor, refresh rate) dan tetap berjalan.
 */
object Power {
    @Volatile var saver = false

    fun refresh(ctx: Context) {
        saver = try {
            (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
        } catch (e: Exception) { false }
    }

    fun active(p: Prefs) = saver && p.autoSaver
    fun lite(p: Prefs) = p.liteMode || active(p)
    fun eco(p: Prefs) = p.motionEco || active(p)
    fun hi(p: Prefs) = p.highRefresh && !active(p)
}
