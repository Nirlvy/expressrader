package com.expressradar.hyper.notification

import android.app.KeyguardManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.expressradar.hyper.R
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.radar
import kotlinx.coroutines.launch

class CopyCodeActivity : ComponentActivity() {
    private var copying = false
    private var unlocking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || copying || unlocking) return
        if (ParcelActions.locked(this)) {
            unlocking = true
            getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        unlocking = false
                        window.decorView.post { if (hasWindowFocus()) copy() }
                    }
                    override fun onDismissCancelled() { finish() }
                    override fun onDismissError() {
                        Toast.makeText(this@CopyCodeActivity, R.string.unlock_copy, Toast.LENGTH_SHORT).show()
                        finish()
                    }
                })
        } else copy()
    }

    private fun copy() {
        if (copying || ParcelActions.locked(this)) return
        copying = true
        lifecycleScope.launch {
            val id = ParcelActions.validParcelId(intent.getStringExtra(ParcelActions.PARCEL_ID))
            val parcel = id?.let { radar.repository.find(it) }
            val code = parcel?.pickupCode?.takeIf { parcel.userPickupState == UserPickupState.WAITING_PICKUP }
            if (code != null && hasWindowFocus() && !ParcelActions.locked(this@CopyCodeActivity)) {
                ParcelActions.copySensitive(this@CopyCodeActivity, "取件码", code)
            } else if (code == null) {
                Toast.makeText(this@CopyCodeActivity, R.string.code_unavailable, Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }
}
