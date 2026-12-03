package com.expressradar.hyper.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.updateAll
import com.expressradar.hyper.refreshSurface

object WidgetUpdater {
    val receivers = listOf(ExpressVaultLargeReceiver::class.java, ExpressPickupStripReceiver::class.java, ExpressCompactReceiver::class.java)

    suspend fun refreshAll(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        refreshProviders { receiver, widget ->
            if (manager.getAppWidgetIds(ComponentName(context, receiver)).isNotEmpty()) widget.updateAll(context)
        }
    }

    internal suspend fun refreshProviders(
        refresh: suspend (Class<out GlanceAppWidgetReceiver>, GlanceAppWidget) -> Unit
    ) {
        val widgets = listOf(ExpressVaultLargeWidget(), ExpressPickupStripWidget(), ExpressCompactWidget())
        for ((receiver, widget) in receivers.zip(widgets)) {
            refreshSurface(receiver.simpleName) { refresh(receiver, widget) }
        }
    }

    fun canPin(context: Context) = AppWidgetManager.getInstance(context).isRequestPinAppWidgetSupported

    fun pin(context: Context, index: Int): Boolean =
        canPin(context) && AppWidgetManager.getInstance(context).requestPinAppWidget(
            ComponentName(context, receivers[index]), null, null
        )
}
