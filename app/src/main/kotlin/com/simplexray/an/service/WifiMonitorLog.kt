package com.simplexray.an.service

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Main process only. Never record network names, addresses, config paths or exception messages. */
internal object WifiMonitorLog {
    private const val TAG = "WifiVpnMonitor"
    private const val EVENTS = "events"
    private const val PID = "monitor_pid"
    private const val SINCE = "monitor_since"
    private fun prefs(context: Context) = context.getSharedPreferences("wifi_monitor_log", Context.MODE_PRIVATE)

    fun recent(context: Context): String = prefs(context).getString(EVENTS, "").orEmpty()

    @Synchronized
    fun record(context: Context, event: String) {
        Log.i(TAG, event)
        val prior = recent(context)
        if (prior.substringBefore('\n').substringAfter("  ") == event) return
        val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date())
        val events = sequenceOf("$time  $event") + prior.lineSequence().filter { it.isNotBlank() }
        prefs(context).edit().putString(EVENTS, events.take(8).joinToString("\n")).apply()
    }

    fun started(context: Context, source: String) {
        val storage = prefs(context)
        val oldPid = storage.getInt(PID, 0)
        if (oldPid != 0) {
            // A killed process doesn't get onDestroy. Correlate only this monitor's process.
            val exit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    context.getSystemService(ActivityManager::class.java)
                        ?.getHistoricalProcessExitReasons(context.packageName, oldPid, 1)
                        ?.firstOrNull {
                            it.processName == context.packageName && it.timestamp >= storage.getLong(SINCE, 0L)
                        }?.let { "reason=${it.reason} status=${it.status}" }
                }.getOrNull()
            } else null
            record(context, "Previous monitor interrupted (${exit ?: "unknown reason"})")
        }
        storage.edit().putInt(PID, Process.myPid()).putLong(SINCE, System.currentTimeMillis()).apply()
        record(context, "Monitoring started ($source)")
    }

    fun stopped(context: Context) {
        prefs(context).edit().remove(PID).remove(SINCE).apply()
        record(context, "Monitoring stopped")
    }
}
