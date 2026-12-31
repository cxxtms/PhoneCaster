package com.phonecaster.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.IntentCompat

/** Keeps the app running while it casts, and holds the permission to record the page's sound. */
class CastService : Service() {
  private val controller
    get() = (application as PhoneCasterApp).controller

  private lateinit var wakeLock: PowerManager.WakeLock
  private lateinit var wifiLock: WifiManager.WifiLock

  override fun onCreate() {
    super.onCreate()
    // Without these the phone would stop sending soon after its screen goes off.
    wakeLock =
      getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneCaster:casting")
    wakeLock.acquire(MAX_CAST_MILLIS)
    @Suppress("DEPRECATION") // The newer mode only works while the app is on screen.
    wifiLock =
      getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhoneCaster:casting")
    wifiLock.acquire()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      controller.stop()
      stopSelf()
      return START_NOT_STICKY
    }
    val consent = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_CONSENT, Intent::class.java) }
    var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    if (consent != null) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    startForeground(NOTIFICATION_ID, notification(), type)
    controller.onServiceStarted(consent?.let(::projection))
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    controller.stop()
    if (wakeLock.isHeld) wakeLock.release()
    if (wifiLock.isHeld) wifiLock.release()
    super.onDestroy()
  }

  private fun projection(consent: Intent): MediaProjection? =
    runCatching {
        getSystemService(MediaProjectionManager::class.java)
          .getMediaProjection(android.app.Activity.RESULT_OK, consent)
      }
      .getOrNull()

  private fun notification(): Notification {
    val channel = NotificationChannel(CHANNEL_ID, "投屏", NotificationManager.IMPORTANCE_LOW)
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    val open =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
      )
    val stop =
      PendingIntent.getService(
        this,
        1,
        Intent(this, CastService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE,
      )
    val icon = Icon.createWithResource(this, R.drawable.ic_cast)
    return Notification.Builder(this, CHANNEL_ID)
      .setSmallIcon(icon)
      .setContentTitle("正在投屏")
      .setContentText("可以放心用别的 app，投屏会继续")
      .setContentIntent(open)
      .setOngoing(true)
      .addAction(Notification.Action.Builder(icon, "停止投屏", stop).build())
      .build()
  }

  companion object {
    private const val ACTION_STOP = "com.phonecaster.app.STOP"
    private const val EXTRA_CONSENT = "consent"
    private const val CHANNEL_ID = "casting"
    private const val NOTIFICATION_ID = 1
    private const val MAX_CAST_MILLIS = 12 * 60 * 60 * 1000L

    fun start(context: Context, soundConsent: Intent?) {
      context.startForegroundService(
        Intent(context, CastService::class.java).putExtra(EXTRA_CONSENT, soundConsent)
      )
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, CastService::class.java))
    }
  }
}
