package com.oneuivolume.panel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Kalau notifikasi penjaga digeser hilang (Android 14+ mengizinkan), pasang lagi. */
class RepostReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        VolumeAccessibilityService.instance?.repostNotification()
    }
}
