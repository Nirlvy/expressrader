package com.expressradar.hyper

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.net.toUri
import com.expressradar.hyper.capture.SmsPickupParser
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.ui.ExpressScreen
import com.expressradar.hyper.ui.hyper.HyperTheme

class MainActivity : ComponentActivity() {
    private val shared = mutableStateOf<String?>(null)
    private val target = mutableStateOf<String?>(null)
    private val resumeCount = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        )
        if (savedInstanceState == null) accept(intent)
        setContent {
            HyperTheme {
                ExpressScreen(
                    radar = radar, sharedText = shared.value, consumeShare = { shared.value = null },
                    parcelTarget = target.value, consumeTarget = { target.value = null }, resumeCount = resumeCount.intValue
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }

    override fun onResume() {
        super.onResume()
        resumeCount.intValue++
        radar.refresh()
        radar.refreshOnResume()
    }

    private fun accept(intent: Intent) {
        if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            shared.value = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(SmsPickupParser.MAX_TEXT + 1)
        }
        if (intent.action == OPEN_HOME) target.value = HOME_TARGET
        if (intent.action == OPEN_PARCEL) target.value = ParcelActions.validParcelId(intent.getStringExtra(ParcelActions.PARCEL_ID))
    }

    companion object {
        internal const val HOME_TARGET = "home"
        private const val OPEN_HOME = "com.expressradar.hyper.OPEN_HOME"
        fun homeIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
            .setAction(OPEN_HOME).setData("expressradar://home".toUri())

        private const val OPEN_PARCEL = "com.expressradar.hyper.OPEN_PARCEL"
        fun parcelIntent(context: Context, id: String): Intent = Intent(context, MainActivity::class.java)
            .setAction(OPEN_PARCEL).setData("expressradar://parcel/$id".toUri())
            .putExtra(ParcelActions.PARCEL_ID, id)
    }
}
