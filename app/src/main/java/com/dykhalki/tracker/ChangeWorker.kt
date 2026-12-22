package com.dykhalki.tracker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Проверяет, изменился ли файл на Яндекс Диске (по дате изменения и контрольной сумме).
 * Если изменился, показывает уведомление.
 */
class ChangeWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    companion object {
        private const val CHANNEL_ID = "changes"
        private const val PREFS = "state"
        private const val KEY_LAST = "last"
        private const val KEY_BASELINE = "baseline"
        private const val PERIODIC_NAME = "check-periodic"
        private const val BASELINE_NAME = "check-baseline"

        private val net = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Проверка раз в 15 минут (минимум, который разрешает Android). */
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<ChangeWorker>(15, TimeUnit.MINUTES)
                .setConstraints(net)
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, req
            )
        }

        /**
         * Запоминает текущее состояние файла как «уже видел», чтобы не присылать
         * уведомление о ваших собственных правках. Вызывается при открытии приложения
         * и через минуту после закрытия.
         */
        fun markSeen(ctx: Context, delaySeconds: Long) {
            val req = OneTimeWorkRequestBuilder<ChangeWorker>()
                .setConstraints(net)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_BASELINE to true))
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                BASELINE_NAME, ExistingWorkPolicy.REPLACE, req
            )
        }
    }

    override fun doWork(): Result {
        val baselineOnly = inputData.getBoolean(KEY_BASELINE, false)
        val current = try {
            fetchState()
        } catch (e: Exception) {
            return Result.success() // нет сети или ошибка Яндекса: попробуем в следующий раз
        }

        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getString(KEY_LAST, null)
        prefs.edit().putString(KEY_LAST, current).apply()

        if (!baselineOnly && last != null && last != current) {
            notifyChanged()
        }
        return Result.success()
    }

    private fun fetchState(): String {
        val api = "https://cloud-api.yandex.net/v1/disk/public/resources" +
                "?fields=modified,md5,size&public_key=" +
                URLEncoder.encode(MainActivity.SHEET_URL, "UTF-8")
        val conn = URL(api).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        if (conn.responseCode != 200) throw RuntimeException("code ${conn.responseCode}")
        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        return json.optString("modified") + "|" + json.optString("md5") + "|" + json.optString("size")
    }

    private fun notifyChanged() {
        val ctx = applicationContext
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Изменения в таблице", NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Таблица изменилась")
            .setContentText("В таблице «Дыхалки» есть новые изменения")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(1, n)
    }
}
