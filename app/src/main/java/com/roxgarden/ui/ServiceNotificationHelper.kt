package com.roxgarden.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.util.Log
import com.roxgarden.MainActivity

/**
 * Semua pembuatan notifikasi milik GardenService (foreground service, alert HIGH importance,
 * dan alert spesifik "capture mati" / "auto-resume"). Dipindah verbatim dari GardenService
 * (Extract Class) — teks, channel ID, dan notification ID tidak boleh berubah.
 */
internal class ServiceNotificationHelper(private val context: Context) {

    companion object {
        private const val TAG = "GardenService"
    }

    fun buildNotification(): Notification {
        val channelId = "roxgarden_channel"
        val channel = NotificationChannel(channelId, "RoxGarden Service", NotificationManager.IMPORTANCE_LOW)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        return Notification.Builder(context, channelId)
            .setContentTitle("RoxGarden")
            .setContentText("Gardening berjalan...")
            .setSmallIcon(android.R.drawable.ic_menu_crop)
            .build()
    }

    // Notifikasi alert (importance HIGH) yang membuka app saat di-tap.
    fun postAlert(title: String, text: String, bigText: String) {
        val channelId = "roxgarden_alert"
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "RoxGarden Alert", NotificationManager.IMPORTANCE_HIGH)
        )
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = android.app.PendingIntent.getActivity(
            context, 0, tapIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(context, channelId)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(bigText))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(2, notif)
    }

    // Screen capture mati (projection putus) padahal loop masih jalan.
    fun notifyCaptureDead(captureFailStreak: Int) {
        Log.w(TAG, "Screen capture mati $captureFailStreak× beruntun → notifikasi user")
        postAlert(
            "⚠️ Screen capture mati",
            "MediaProjection putus — buka app & tekan START GARDENING lagi.",
            "Bot tidak bisa membaca layar (capture gagal $captureFailStreak× beruntun). " +
            "Buka RoxGarden, tekan STOP lalu START GARDENING, dan izinkan screen capture."
        )
    }

    // Proses bot sempat dibunuh sistem → sudah bangkit sendiri (capture root/screenshot API
    // tak butuh izin ulang). Notifikasi ini informasional — kalau sering muncul, sistemnya
    // memang agresif membunuh (RAM sempit / battery optimization).
    fun notifyAutoResumed() {
        postAlert(
            "✅ Bot bangkit sendiri",
            "Proses sempat dibunuh sistem — bot sudah jalan lagi otomatis.",
            "Tidak perlu tindakan. Kalau notifikasi ini sering muncul, kecualikan RoxGarden dari " +
            "battery optimization dan pastikan RAM device cukup."
        )
    }
}