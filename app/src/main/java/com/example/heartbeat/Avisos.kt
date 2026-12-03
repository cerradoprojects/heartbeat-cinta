package com.example.heartbeat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** Avisos avulsos na barra de notificações (o da medição em andamento é do [MonitorService]). */
object Avisos {

    private const val CANAL_ATUALIZACAO = "heartbeat_atualizacao"
    private const val ID_ATUALIZADO = 2001

    fun appAtualizado(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CANAL_ATUALIZACAO) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CANAL_ATUALIZACAO,
                        "Atualizações do aplicativo",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply { setShowBadge(false) }
                )
            }
        }
        val aviso = NotificationCompat.Builder(context, CANAL_ATUALIZACAO)
            .setSmallIcon(R.drawable.ic_heart_notification)
            .setContentTitle("HeartBeat atualizado")
            .setContentText("Versão ${BuildConfig.VERSION_NAME} instalada. Toque para abrir.")
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    1,
                    MonitorService.openAppIntent(context),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(ID_ATUALIZADO, aviso) }
    }
}
