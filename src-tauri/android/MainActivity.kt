package com.breniak19.voltio

import android.content.Intent
import android.os.Bundle
import androidx.activity.enableEdgeToEdge

class MainActivity : TauriActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
  }

  override fun onDestroy() {
    val prefs = getSharedPreferences(BatteryPlugin.PREFS, MODE_PRIVATE)
    val keepAlive = prefs.getBoolean(BatteryPlugin.KEY_ENABLED, false)
    if (!keepAlive) {
      try {
        stopService(Intent(this, BatteryMonitorService::class.java))
      } catch (_: Exception) {
      }
    }
    super.onDestroy()
  }
}
