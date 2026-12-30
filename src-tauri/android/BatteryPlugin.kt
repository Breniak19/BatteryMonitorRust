package com.breniak19.voltio

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import app.tauri.annotation.Command
import app.tauri.annotation.Permission
import app.tauri.annotation.PermissionCallback
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.util.Locale
import kotlin.math.abs

@TauriPlugin(
  permissions = [
    Permission(
      strings = [Manifest.permission.POST_NOTIFICATIONS],
      alias = "notifications"
    )
  ]
)
class BatteryPlugin(private val activity: Activity) : Plugin(activity) {
  companion object {
    const val PREFS = "voltio_prefs"
    const val KEY_INTERVAL = "interval_ms"
    const val KEY_UNIT = "icon_unit"
    const val KEY_INVERT = "invert_sign"
    const val KEY_PAUSE_OFF = "pause_screen_off"
    const val KEY_ENABLED = "notification_enabled"
    const val CHANNEL_ID = "voltio_monitor"
    const val NOTIFICATION_ID = 3101
    const val ACTION_CONFIGURE = "com.breniak19.voltio.action.CONFIGURE"
    const val ACTION_RESTORE = "com.breniak19.voltio.action.RESTORE"
    const val ACTION_RESTART_SERVICE = "com.breniak19.voltio.action.RESTART_SERVICE"
    const val EXTRA_INTERVAL = "interval_ms"
    const val EXTRA_UNIT = "unit"
    const val EXTRA_INVERT = "invert"
    const val EXTRA_PAUSE_OFF = "pause_off"
  }

  private fun notificationsGranted(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  private fun permissionResult(): JSObject {
    val result = JSObject()
    result.put("granted", notificationsGranted())
    return result
  }

  @Command
  fun notificationPermissionStatus(invoke: Invoke) {
    invoke.resolve(permissionResult())
  }

  @Command
  fun ensureNotificationPermission(invoke: Invoke) {
    if (notificationsGranted() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      invoke.resolve(permissionResult())
      return
    }
    activity.runOnUiThread {
      try {
        requestPermissionForAlias("notifications", invoke, "notificationPermissionResult")
      } catch (e: Exception) {
        invoke.reject("No se pudo solicitar el permiso de notificaciones: ${e.message}")
      }
    }
  }

  @PermissionCallback
  fun notificationPermissionResult(invoke: Invoke) {
    invoke.resolve(permissionResult())
  }

  @Command
  fun getBatterySnapshot(invoke: Invoke) {
    val args = invoke.getArgs()
    val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val invert = if (args.has("invert")) {
      args.optBoolean("invert", false)
    } else {
      prefs.getBoolean(KEY_INVERT, false)
    }
    val snap = BatteryReader.read(activity, invert)
    val result = JSObject()
    result.put("timestamp", snap.timestamp)
    result.put("power_w", snap.powerW)
    result.put("current_a", snap.currentA)
    result.put("current_ma", snap.currentMa)
    result.put("voltage_v", snap.voltageV)
    result.put("temperature_c", snap.temperatureC)
    result.put("level", snap.level)
    result.put("status", snap.status)
    result.put("charging", snap.charging)
    result.put("energy_wh", snap.energyWh)
    result.put("remaining_mah", snap.remainingMah)
    invoke.resolve(result)
  }

  @Command
  fun configureService(invoke: Invoke) {
    val args = invoke.getArgs()
    val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val intervalMs = args.optInt("intervalMs", prefs.getInt(KEY_INTERVAL, 1000)).coerceIn(500, 60000)
    val unit = args.optString("unit", prefs.getString(KEY_UNIT, "W") ?: "W")
    val invert = if (args.has("invert")) {
      args.optBoolean("invert", false)
    } else {
      prefs.getBoolean(KEY_INVERT, false)
    }
    val pauseOff = if (args.has("pauseOnScreenOff")) {
      args.optBoolean("pauseOnScreenOff", true)
    } else {
      prefs.getBoolean(KEY_PAUSE_OFF, true)
    }
    val enabled = if (args.has("enabled")) {
      args.optBoolean("enabled", false)
    } else {
      prefs.getBoolean(KEY_ENABLED, false)
    }
    prefs.edit()
      .putInt(KEY_INTERVAL, intervalMs)
      .putString(KEY_UNIT, unit)
      .putBoolean(KEY_INVERT, invert)
      .putBoolean(KEY_PAUSE_OFF, pauseOff)
      .putBoolean(KEY_ENABLED, enabled)
      .apply()

    val granted = notificationsGranted()
    val result = JSObject()
    if (enabled) {
      if (!granted) {
        result.put("active", false)
        result.put("granted", false)
        invoke.resolve(result)
        return
      }
      try {
        val intent = Intent(activity, BatteryMonitorService::class.java).apply {
          action = ACTION_CONFIGURE
          putExtra(EXTRA_INTERVAL, intervalMs)
          putExtra(EXTRA_UNIT, unit)
          putExtra(EXTRA_INVERT, invert)
          putExtra(EXTRA_PAUSE_OFF, pauseOff)
        }
        BatteryMonitorService.cancelRestart(activity)
        ContextCompat.startForegroundService(activity, intent)
        result.put("active", true)
        result.put("granted", true)
      } catch (e: Exception) {
        result.put("active", false)
        result.put("granted", granted)
        result.put("error", e.message ?: "No se pudo iniciar el servicio")
      }
    } else {
      BatteryMonitorService.cancelRestart(activity)
      try {
        activity.stopService(Intent(activity, BatteryMonitorService::class.java))
      } catch (_: Exception) {
      }
      result.put("active", false)
      result.put("granted", granted)
    }
    invoke.resolve(result)
  }
}

internal data class BatterySnapshot(
  val timestamp: Long,
  val powerW: Double,
  val currentA: Double,
  val currentMa: Double,
  val voltageV: Double,
  val temperatureC: Double,
  val level: Int,
  val status: String,
  val charging: Boolean,
  val energyWh: Double,
  val remainingMah: Double
)

internal object BatteryReader {
  fun read(context: Context, invertSign: Boolean): BatterySnapshot {
    val sticky = try {
      context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (_: Exception) {
      null
    }
    val levelRaw = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val level = if (levelRaw >= 0 && scale > 0) {
      ((levelRaw * 100f / scale).toInt()).coerceIn(0, 100)
    } else {
      0
    }
    val voltageMv = sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
    val voltageV = if (voltageMv > 0) voltageMv / 1000.0 else 0.0
    val tempRaw = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
    val temperatureC = tempRaw / 10.0
    val statusRaw = sticky?.getIntExtra(
      BatteryManager.EXTRA_STATUS,
      BatteryManager.BATTERY_STATUS_UNKNOWN
    ) ?: BatteryManager.BATTERY_STATUS_UNKNOWN
    val charging = statusRaw == BatteryManager.BATTERY_STATUS_CHARGING ||
      statusRaw == BatteryManager.BATTERY_STATUS_FULL
    val status = when (statusRaw) {
      BatteryManager.BATTERY_STATUS_CHARGING -> "Cargando"
      BatteryManager.BATTERY_STATUS_FULL -> "Completa"
      BatteryManager.BATTERY_STATUS_DISCHARGING -> "Descargando"
      BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Descargando"
      else -> if (level >= 100) "Completa" else "Descargando"
    }

    val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    val currentRaw = try {
      bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
    } catch (_: Exception) {
      0
    }
    val absRaw = abs(currentRaw.toDouble())
    // Muchos Android devuelven microamperios; algunos dispositivos devuelven miliamperios.
    val currentAbsA = when {
      absRaw <= 0.0 || absRaw >= 2147483647.0 -> 0.0
      absRaw >= 10000.0 -> absRaw / 1_000_000.0
      else -> absRaw / 1000.0
    }
    val sign = (if (charging) 1.0 else -1.0) * (if (invertSign) -1.0 else 1.0)
    val currentA = currentAbsA * sign
    val currentMa = currentA * 1000.0
    val powerW = currentA * voltageV

    val chargeCounter = try {
      bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: Int.MIN_VALUE
    } catch (_: Exception) {
      Int.MIN_VALUE
    }
    val remainingMah = if (chargeCounter != Int.MIN_VALUE && chargeCounter > 0) {
      chargeCounter / 1000.0
    } else {
      5000.0 * level / 100.0
    }
    val energyWh = if (voltageV > 0.0) {
      remainingMah / 1000.0 * voltageV
    } else {
      remainingMah / 1000.0 * 3.7
    }
    return BatterySnapshot(
      timestamp = System.currentTimeMillis(),
      powerW = powerW,
      currentA = currentA,
      currentMa = currentMa,
      voltageV = voltageV,
      temperatureC = temperatureC,
      level = level,
      status = status,
      charging = charging,
      energyWh = energyWh,
      remainingMah = remainingMah
    )
  }

  fun formatIconValue(snap: BatterySnapshot, unit: String): String {
    return when (unit) {
      "A" -> String.format(Locale.US, "%.1f", abs(snap.currentA))
      "mA" -> String.format(Locale.US, "%.0f", abs(snap.currentMa))
      "mAh" -> String.format(Locale.US, "%.0f", abs(snap.remainingMah))
      else -> {
        val w = abs(snap.powerW)
        if (w >= 100.0) String.format(Locale.US, "%.0f", w) else String.format(Locale.US, "%.1f", w)
      }
    }
  }

  fun formatNotificationBody(snap: BatterySnapshot): String {
    val signW = if (snap.powerW >= 0) "+" else ""
    val signA = if (snap.currentA >= 0) "+" else ""
    val signMa = if (snap.currentMa >= 0) "+" else ""
    return String.format(
      Locale.US,
      "%s · %s%.1f W · %s%.2f A (%s%.0f mA) · %.2f V · %.1f °C",
      snap.status, signW, snap.powerW, signA, snap.currentA, signMa, snap.currentMa,
      snap.voltageV, snap.temperatureC
    )
  }
}

class BatteryMonitorService : Service() {
  companion object {
    private const val RESTART_REQUEST_CODE = 3102
    private const val RESTART_DELAY_MS = 500L

    private fun restartPendingIntent(context: Context): PendingIntent {
      val app = context.applicationContext ?: context
      val intent = Intent(app, BatteryRestartReceiver::class.java).apply {
        action = BatteryPlugin.ACTION_RESTART_SERVICE
      }
      val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      } else {
        PendingIntent.FLAG_UPDATE_CURRENT
      }
      return PendingIntent.getBroadcast(app, RESTART_REQUEST_CODE, intent, flags)
    }

    fun scheduleRestart(context: Context, delayMs: Long = RESTART_DELAY_MS) {
      try {
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences(BatteryPlugin.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(BatteryPlugin.KEY_ENABLED, false)) return
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = restartPendingIntent(app)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        try {
          if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
            alarmManager.setExactAndAllowWhileIdle(
              AlarmManager.ELAPSED_REALTIME_WAKEUP,
              triggerAt,
              pending
            )
          } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
          }
        } catch (_: Exception) {
          alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
        }
      } catch (_: Exception) {
      }
    }

    fun cancelRestart(context: Context) {
      try {
        val app = context.applicationContext ?: context
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        alarmManager.cancel(restartPendingIntent(app))
      } catch (_: Exception) {
      }
    }
  }

  private val handler = Handler(Looper.getMainLooper())
  private var intervalMs = 1000L
  private var unit = "W"
  private var invert = false
  private var pauseOnScreenOff = true
  private var screenOff = false
  private var running = false
  private var screenReceiver: BroadcastReceiver? = null

  private val tick = object : Runnable {
    override fun run() {
      if (!running) return
      if (screenOff && pauseOnScreenOff) return
      updateNotification()
      handler.postDelayed(this, intervalMs)
    }
  }

  override fun onCreate() {
    super.onCreate()
    loadPrefs()
    ensureChannel()
    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_SCREEN_OFF)
      addAction(Intent.ACTION_SCREEN_ON)
    }
    screenReceiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        when (intent?.action) {
          Intent.ACTION_SCREEN_OFF -> {
            screenOff = true
            if (pauseOnScreenOff) {
              handler.removeCallbacks(tick)
            }
          }
          Intent.ACTION_SCREEN_ON -> {
            screenOff = false
            if (running) {
              handler.removeCallbacks(tick)
              handler.post(tick)
            }
          }
        }
      }
    }
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
      } else {
        registerReceiver(screenReceiver, filter)
      }
    } catch (_: Exception) {
    }
    promoteToForeground(buildNotification(BatteryReader.read(this, invert)))
  }

  private fun promoteToForeground(notification: Notification): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        startForeground(
          BatteryPlugin.NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
      } else {
        startForeground(BatteryPlugin.NOTIFICATION_ID, notification)
      }
      true
    } catch (_: Exception) {
      false
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == BatteryPlugin.ACTION_CONFIGURE) {
      intervalMs = intent.getIntExtra(BatteryPlugin.EXTRA_INTERVAL, intervalMs.toInt())
        .coerceIn(500, 60000).toLong()
      unit = intent.getStringExtra(BatteryPlugin.EXTRA_UNIT) ?: unit
      invert = intent.getBooleanExtra(BatteryPlugin.EXTRA_INVERT, invert)
      pauseOnScreenOff = intent.getBooleanExtra(BatteryPlugin.EXTRA_PAUSE_OFF, pauseOnScreenOff)
    } else {
      loadPrefs()
    }
    running = true
    handler.removeCallbacks(tick)
    val snap = BatteryReader.read(this, invert)
    val notification = buildNotification(snap)
    if (!promoteToForeground(notification)) {
      running = false
      stopSelf()
      return START_NOT_STICKY
    }
    handler.postDelayed(tick, intervalMs)
    return START_STICKY
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    val prefs = getSharedPreferences(BatteryPlugin.PREFS, Context.MODE_PRIVATE)
    if (!prefs.getBoolean(BatteryPlugin.KEY_ENABLED, false)) {
      stopSelf()
      return
    }
    loadPrefs()
    running = true
    handler.removeCallbacks(tick)
    if (!(screenOff && pauseOnScreenOff)) {
      handler.post(tick)
    }
    scheduleRestart(this, RESTART_DELAY_MS)
  }

  override fun onDestroy() {
    running = false
    handler.removeCallbacks(tick)
    try {
      screenReceiver?.let { unregisterReceiver(it) }
    } catch (_: Exception) {
    }
    screenReceiver = null
    val enabled = getSharedPreferences(BatteryPlugin.PREFS, Context.MODE_PRIVATE)
      .getBoolean(BatteryPlugin.KEY_ENABLED, false)
    if (enabled) {
      scheduleRestart(this, RESTART_DELAY_MS)
    }
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun loadPrefs() {
    val p = getSharedPreferences(BatteryPlugin.PREFS, Context.MODE_PRIVATE)
    intervalMs = p.getInt(BatteryPlugin.KEY_INTERVAL, 1000).coerceIn(500, 60000).toLong()
    unit = p.getString(BatteryPlugin.KEY_UNIT, "W") ?: "W"
    invert = p.getBoolean(BatteryPlugin.KEY_INVERT, false)
    pauseOnScreenOff = p.getBoolean(BatteryPlugin.KEY_PAUSE_OFF, true)
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(BatteryPlugin.CHANNEL_ID) != null) return
    val channel = NotificationChannel(
      BatteryPlugin.CHANNEL_ID,
      "Monitor de batería",
      NotificationManager.IMPORTANCE_LOW
    )
    channel.description = "Uso de batería en tiempo real"
    channel.setShowBadge(false)
    manager.createNotificationChannel(channel)
  }

  private fun updateNotification() {
    try {
      val snap = BatteryReader.read(this, invert)
      NotificationManagerCompat.from(this).notify(
        BatteryPlugin.NOTIFICATION_ID,
        buildNotification(snap)
      )
    } catch (_: Exception) {
    }
  }

  private fun buildNotification(snap: BatterySnapshot): Notification {
    val value = BatteryReader.formatIconValue(snap, unit)
    val body = BatteryReader.formatNotificationBody(snap)
    val builder = NotificationCompat.Builder(this, BatteryPlugin.CHANNEL_ID)
      .setSmallIcon(IconCompat.createWithBitmap(drawNumberIcon(value)))
      .setContentTitle("Voltio · " + snap.status)
      .setContentText(body)
      .setStyle(NotificationCompat.BigTextStyle().bigText(body))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setShowWhen(false)
      .setSilent(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setCategory(NotificationCompat.CATEGORY_STATUS)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    val launch = packageManager.getLaunchIntentForPackage(packageName)
    if (launch != null) {
      val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      } else {
        PendingIntent.FLAG_UPDATE_CURRENT
      }
      builder.setContentIntent(PendingIntent.getActivity(this, 0, launch, flags))
    }
    return builder.build()
  }

  private fun drawNumberIcon(rawText: String): Bitmap {
    val text = rawText.trim().ifEmpty { "0" }
    val size = 128
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
      color = Color.WHITE
      textAlign = Paint.Align.LEFT
      typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }
    val maxW = size * 0.97f
    val maxH = size * 0.95f
    val bounds = android.graphics.Rect()
    if (text.length >= 4) {
      val split = (text.length + 1) / 2
      val lines = listOf(text.substring(0, split), text.substring(split))
      val gap = size * 0.015f
      val lineMaxH = (maxH - gap) / 2f
      var textSize = size * 0.86f
      while (textSize > 8f) {
        paint.textSize = textSize
        var fits = true
        for (line in lines) {
          paint.getTextBounds(line, 0, line.length, bounds)
          if (bounds.width() > maxW || bounds.height() > lineMaxH) {
            fits = false
            break
          }
        }
        if (fits) break
        textSize -= 2f
      }
      paint.textSize = textSize
      val halfH = size / 2f
      for ((index, line) in lines.withIndex()) {
        paint.getTextBounds(line, 0, line.length, bounds)
        val targetLeft = (size - bounds.width()) / 2f
        val extra = if (index == 0) -gap / 2f else gap / 2f
        val targetTop = index * halfH + (halfH - bounds.height()) / 2f + extra
        canvas.drawText(line, targetLeft - bounds.left, targetTop - bounds.top, paint)
      }
    } else {
      var textSize = size * 1.0f
      while (textSize > 8f) {
        paint.textSize = textSize
        paint.getTextBounds(text, 0, text.length, bounds)
        if (bounds.width() <= maxW && bounds.height() <= maxH) break
        textSize -= 2f
      }
      paint.textSize = textSize
      paint.getTextBounds(text, 0, text.length, bounds)
      val x = (size - bounds.width()) / 2f - bounds.left
      val y = (size - bounds.height()) / 2f - bounds.top
      canvas.drawText(text, x, y, paint)
    }
    return bitmap
  }
}

class BatteryRestartReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val app = context.applicationContext ?: context
    val prefs = app.getSharedPreferences(BatteryPlugin.PREFS, Context.MODE_PRIVATE)
    if (!prefs.getBoolean(BatteryPlugin.KEY_ENABLED, false)) return
    try {
      val serviceIntent = Intent(app, BatteryMonitorService::class.java).apply {
        action = BatteryPlugin.ACTION_RESTORE
        putExtra(BatteryPlugin.EXTRA_INTERVAL, prefs.getInt(BatteryPlugin.KEY_INTERVAL, 1000))
        putExtra(BatteryPlugin.EXTRA_UNIT, prefs.getString(BatteryPlugin.KEY_UNIT, "W") ?: "W")
        putExtra(BatteryPlugin.EXTRA_INVERT, prefs.getBoolean(BatteryPlugin.KEY_INVERT, false))
        putExtra(BatteryPlugin.EXTRA_PAUSE_OFF, prefs.getBoolean(BatteryPlugin.KEY_PAUSE_OFF, true))
      }
      ContextCompat.startForegroundService(app, serviceIntent)
    } catch (_: Exception) {
    }
  }
}
