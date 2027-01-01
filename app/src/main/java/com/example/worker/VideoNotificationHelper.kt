package com.example.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.local.VideoEntity
import com.example.data.model.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class VideoNotificationHelper(private val context: Context) {

    private val imageClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notif_channel_desc)
            }
            manager.createNotificationChannel(channel)

            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val alarmAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val alarmChannel = NotificationChannel(
                BREAKOUT_CHANNEL_ID,
                context.getString(R.string.breakout_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.breakout_channel_desc)
                enableLights(true)
                lightColor = Color.RED
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 180, 600, 180, 800)
                setSound(alarmUri, alarmAttrs)
                setBypassDnd(true)
            }
            manager.createNotificationChannel(alarmChannel)

            val greatAlarmChannel = NotificationChannel(
                GREAT_ALARM_CHANNEL_ID,
                context.getString(R.string.great_alarm_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.great_alarm_channel_desc)
                enableLights(true)
                lightColor = Color.YELLOW
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 700, 150, 700, 150, 900)
                setSound(alarmUri, alarmAttrs)
                setBypassDnd(true)
            }
            manager.createNotificationChannel(greatAlarmChannel)
        }
    }

    suspend fun notifyNewVideo(video: VideoEntity) {
        if (!hasNotificationPermission()) return
        ensureChannel()

        val watchUrl = "https://www.youtube.com/watch?v=${video.videoId}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            video.videoId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subsText = video.channelSubs?.let { Formatters.formatCompact(it) } ?: "—"
        val timeText = SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()).format(Date(video.publishedAt))
        val body = buildString {
            append(video.channelName)
            append(" • ")
            append(context.getString(R.string.notif_new_video_subs, subsText))
            append("\n")
            append(context.getString(R.string.notif_new_video_time, timeText))
        }

        val thumbnail = fetchThumbnail(video.thumbnailUrl)

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_radar_notif)
            .setContentTitle(video.title)
            .setContentText(video.channelName)
            .setSubText(context.getString(R.string.notif_new_video_subs, subsText))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)

        if (thumbnail != null) {
            builder.setLargeIcon(thumbnail)
                .setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(thumbnail)
                        .bigLargeIcon(null as Bitmap?)
                        .setSummaryText(body)
                )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }

        try {
            NotificationManagerCompat.from(context).notify(video.videoId.hashCode(), builder.build())
        } catch (_: SecurityException) {
            // Permission revoked mid-flight
        }
    }

    suspend fun notifyBreakoutAlarm(video: VideoEntity) {
        if (!hasNotificationPermission()) return
        ensureChannel()

        val watchUrl = "https://www.youtube.com/watch?v=${video.videoId}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val reqCode = ("breakout_" + video.videoId).hashCode()
        val pendingIntent = PendingIntent.getActivity(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subsText = video.channelSubs?.let { Formatters.formatCompact(it) } ?: "—"
        val velocityText = Formatters.formatVelocity(video.viewsPerHour)
        val viewsText = Formatters.formatCompact(video.views)
        val headline = context.getString(R.string.breakout_notif_title, subsText)
        val body = "${video.title}\n${video.channelName} • $velocityText/ساعة • $viewsText مشاهدة"

        val thumbnail = fetchThumbnail(video.thumbnailUrl)
        val builder = NotificationCompat.Builder(context, BREAKOUT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_radar_notif)
            .setColor(Color.RED)
            .setContentTitle(headline)
            .setContentText("${video.channelName} • $velocityText/ساعة ($viewsText مشاهدة)")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVibrate(longArrayOf(0, 600, 180, 600, 180, 800))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(
                R.drawable.ic_radar_notif,
                context.getString(R.string.breakout_open_now),
                pendingIntent
            )

        if (thumbnail != null) {
            builder.setLargeIcon(thumbnail)
                .setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(thumbnail)
                        .bigLargeIcon(null as Bitmap?)
                        .setSummaryText(body)
                )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }

        try {
            NotificationManagerCompat.from(context).notify(reqCode, builder.build())
        } catch (_: SecurityException) {
            // Permission revoked mid-flight
        }
    }

    suspend fun notifyGreatAlarm(video: VideoEntity) {
        if (!hasNotificationPermission()) return
        ensureChannel()

        val watchUrl = "https://www.youtube.com/watch?v=${video.videoId}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val reqCode = ("great_alarm_" + video.videoId).hashCode()
        val pendingIntent = PendingIntent.getActivity(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subsText = video.channelSubs?.let { Formatters.formatCompact(it) } ?: "—"
        val velocityText = Formatters.formatVelocity(video.viewsPerHour)
        val viewsText = Formatters.formatCompact(video.views)
        val headline = context.getString(R.string.great_alarm_notif_title, subsText)
        val body = "${video.title}\n${video.channelName} • $velocityText/ساعة • $viewsText مشاهدة"

        val thumbnail = fetchThumbnail(video.thumbnailUrl)
        val builder = NotificationCompat.Builder(context, GREAT_ALARM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_radar_notif)
            .setColor(Color.rgb(245, 158, 11))
            .setContentTitle(headline)
            .setContentText("${video.channelName} • $velocityText/ساعة ($viewsText مشاهدة)")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVibrate(longArrayOf(0, 700, 150, 700, 150, 900))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(
                R.drawable.ic_radar_notif,
                context.getString(R.string.breakout_open_now),
                pendingIntent
            )

        if (thumbnail != null) {
            builder.setLargeIcon(thumbnail)
                .setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(thumbnail)
                        .bigLargeIcon(null as Bitmap?)
                        .setSummaryText(body)
                )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }

        try {
            NotificationManagerCompat.from(context).notify(reqCode, builder.build())
        } catch (_: SecurityException) {
            // Permission revoked mid-flight
        }
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private suspend fun fetchThumbnail(url: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url).get().build()
            imageClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.byteStream()?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val CHANNEL_ID = "new_videos_channel"
        const val BREAKOUT_CHANNEL_ID = "breakout_alarm_channel"
        const val GREAT_ALARM_CHANNEL_ID = "great_alarm_channel"
    }
}
