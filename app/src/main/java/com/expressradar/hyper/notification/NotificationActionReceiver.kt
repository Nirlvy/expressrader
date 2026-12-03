package com.expressradar.hyper.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.expressradar.hyper.R
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.radar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ParcelActions.PICK_UP) return
        val id = ParcelActions.validParcelId(intent.getStringExtra(ParcelActions.PARCEL_ID)) ?: return
        val expected = UserPickupState.WAITING_PICKUP
        if (intent.getStringExtra(ParcelActions.EXPECTED) != expected.name) return
        val revision = intent.getLongExtra(ParcelActions.EXPECTED_REVISION, -1L)
        if (revision < 0L) return
        if (ParcelActions.locked(context)) {
            Toast.makeText(context, R.string.unlock_pickup, Toast.LENGTH_SHORT).show()
            return
        }
        val result = goAsync()
        context.radar.scope.launch {
            try {
                context.radar.prepareDatabase()
                if (ParcelActions.locked(context)) return@launch
                if (!context.radar.repository.markPickedUp(id, expected, revision)) {
                    context.radar.refresh()
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, "取件码已更新或已处理，请点击查看详情", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                result.finish()
            }
        }
    }
}
