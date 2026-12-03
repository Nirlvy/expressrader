package com.expressradar.hyper.notification

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import com.expressradar.hyper.MainActivity
import com.expressradar.hyper.R
import com.expressradar.hyper.data.local.LogisticsStatus
import com.expressradar.hyper.data.local.ParcelWithNodes
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.data.local.waitingPickupOrder
import com.expressradar.hyper.data.local.isParcelProcessed
import com.expressradar.hyper.data.local.isParcelWaitingPickup

private data class FocusCapability(val protocol: Int, val canShowFocus: Boolean?)
data class NoticeCapability(val permission: Boolean, val channelEnabled: Boolean)

class HyperFocusNotificationManager(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun channel() {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "包裹动态", NotificationManager.IMPORTANCE_DEFAULT).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    private fun allowed(): Boolean = manager.areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    fun capabilities(): NoticeCapability {
        channel()
        return NoticeCapability(allowed(), channelEnabled())
    }

    private fun focus(): FocusCapability {
        val protocol = runCatching {
            Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
        }.getOrDefault(0)
        if (protocol < 3) return FocusCapability(protocol, null)
        val permitted = runCatching {
            context.contentResolver.call("content://miui.statusbar.notification.public".toUri(), "canShowFocus",
                null, Bundle().apply { putString("package", context.packageName) })
                ?.takeIf { it.containsKey("canShowFocus") }?.getBoolean("canShowFocus")
        }.getOrNull()
        return FocusCapability(protocol, permitted)
    }

    private fun channelEnabled() =
        (manager.getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_NONE) >
            NotificationManager.IMPORTANCE_NONE

    @SuppressLint("MissingPermission")
    fun refresh(parcels: List<ParcelWithNodes>, enabled: Boolean, focusEnabled: Boolean) {
        channel()
        val candidates = parcels.filter { !it.parcel.isDemo && !isParcelProcessed(it.parcel) }
        val waitingParcels = candidates.filter { isParcelWaitingPickup(it.parcel) && it.parcel.pickupCode != null }
        val entry = waitingParcels.minWithOrNull(waitingPickupOrder)
            ?: candidates.firstOrNull { !isParcelWaitingPickup(it.parcel) && it.parcel.logisticsStatus != LogisticsStatus.UNKNOWN }
        if (!enabled || !allowed() || !channelEnabled() || entry == null) {
            manager.cancel(NOTICE_ID)
            return
        }
        val parcel = entry.parcel
        val waiting = isParcelWaitingPickup(parcel)
        val status = if (waiting) "包裹待取件" else parcel.logisticsStatus.label
        val open = PendingIntent.getActivity(context, 0, MainActivity.parcelIntent(context, parcel.parcelId), PendingIntent.FLAG_IMMUTABLE)
        val publicVersion = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice).setContentTitle(context.getString(R.string.app_name))
            .setContentText("有包裹动态，解锁后查看").setContentIntent(open).build()
        val detail = if (waiting) "待取 ${waitingParcels.size} 件 · 点此查看取件码" else "在途 · $status"
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice).setContentTitle(status).setContentText(detail)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(publicVersion)
            .setContentIntent(open).setOnlyAlertOnce(true).setShowWhen(false)
        val progress = parcel.logisticsStatus.progress
        if (progress > 0) {
            if (Build.VERSION.SDK_INT >= 36) applyProgressStyle(builder, progress)
            else builder.setProgress(5, progress, false)
        }
        if (waiting && parcel.pickupCode != null) {
            val copy = PendingIntent.getActivity(context, 0, ParcelActions.copyIntent(context, parcel.parcelId), PendingIntent.FLAG_IMMUTABLE)
            val pickup = PendingIntent.getBroadcast(context, 0,
                ParcelActions.markPickedIntent(context, parcel.parcelId, UserPickupState.WAITING_PICKUP, parcel.pickupRevision),
                PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(action("复制取件码", copy)).addAction(action("已取", pickup))
        }
        val focusPayload = if (focusEnabled && focus().let { it.protocol >= 3 && it.canShowFocus == true }) {
            runCatching { HyperFocusPayloadBuilder.build(status, "有包裹动态，解锁后查看") }.getOrNull()
        } else null
        if (focusPayload != null) {
            builder.addExtras(Bundle().apply {
                putString(HyperFocusPayloadBuilder.EXTRA, focusPayload)
                putBundle("miui.focus.pics", Bundle().apply {
                    putParcelable(HyperFocusPayloadBuilder.ICON, Icon.createWithResource(context, R.drawable.ic_radar))
                })
            })
        }
        try {
            manager.notify(NOTICE_ID, builder.build())
        } catch (_: SecurityException) {
            // A permission can be revoked between the check and delivery.
            manager.cancel(NOTICE_ID)
        }
    }

    private fun action(title: String, intent: PendingIntent): Notification.Action {
        val builder = Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notice), title, intent)
        if (Build.VERSION.SDK_INT >= 31) builder.setAuthenticationRequired(true)
        return builder.build()
    }

    @RequiresApi(36)
    private fun applyProgressStyle(builder: Notification.Builder, progress: Int) {
        builder.setStyle(Notification.ProgressStyle()
            .setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(Color.rgb(52, 130, 255))))
            .setProgressPoints((1..5).map { Notification.ProgressStyle.Point(it * 20) })
            .setProgress(progress * 20))
    }

    companion object {
        const val CHANNEL = "parcel_updates"
        private const val NOTICE_ID = 1101
    }
}
