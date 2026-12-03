package com.expressradar.hyper.notification

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import com.expressradar.hyper.R
import com.expressradar.hyper.data.local.UserPickupState
import java.util.UUID

object ParcelActions {
    const val PARCEL_ID = "parcelId"
    const val EXPECTED = "expectedPickupState"
    const val EXPECTED_REVISION = "expectedRevision"
    const val COPY = "com.expressradar.hyper.COPY_CODE"
    const val PICK_UP = "com.expressradar.hyper.PICK_UP"

    fun copyIntent(context: Context, parcelId: String): Intent =
        intent(context, CopyCodeActivity::class.java, COPY, parcelId)

    fun markPickedIntent(
        context: Context, parcelId: String, expectedPickupState: UserPickupState, expectedRevision: Long
    ): Intent = intent(context, NotificationActionReceiver::class.java, PICK_UP, parcelId, path = "mark_picked")
        .let { it.setData(requireNotNull(it.data).buildUpon().appendPath(expectedRevision.toString()).build()) }
        .putExtra(EXPECTED, expectedPickupState.name)
        .putExtra(EXPECTED_REVISION, expectedRevision)

    private fun intent(context: Context, target: Class<*>, action: String, parcelId: String, path: String = action) =
        Intent(context, target).setAction(action)
            .setData(Uri.Builder().scheme("expressradar").authority("action").appendPath(path).appendPath(parcelId).build())
            .putExtra(PARCEL_ID, parcelId)

    fun validParcelId(value: String?): String? = value?.takeIf {
        runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
    }

    fun locked(context: Context): Boolean = context.getSystemService(KeyguardManager::class.java).let {
        it.isDeviceLocked || it.isKeyguardLocked
    }

    fun copySensitive(context: Context, label: String, value: String) {
        val clip = ClipData.newPlainText(label, value)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(
                if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE",
                true
            )
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
    }
}
