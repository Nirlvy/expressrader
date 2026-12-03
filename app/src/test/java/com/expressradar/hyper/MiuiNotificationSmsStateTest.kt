package com.expressradar.hyper

import android.app.AppOpsManager
import com.expressradar.hyper.ui.MiuiNotificationSmsState.*
import com.expressradar.hyper.ui.checkMiuiNotificationSmsState
import org.junit.Assert.assertEquals
import org.junit.Test

class MiuiNotificationSmsStateTest {
    @Test fun detectsXiaomiFamilyFromEitherBuildFieldAndSkipsOtherDevices() {
        assertEquals(NOT_MIUI, checkMiuiNotificationSmsState("Google", "Pixel") { error("Should not probe") })
        assertEquals(ALLOWED, checkMiuiNotificationSmsState("XIAOMI", "Unknown") { AppOpsManager.MODE_ALLOWED })
        assertEquals(ALLOWED, checkMiuiNotificationSmsState("Unknown", "Redmi") { AppOpsManager.MODE_ALLOWED })
        assertEquals(ALLOWED, checkMiuiNotificationSmsState("Unknown", "poco") { AppOpsManager.MODE_ALLOWED })
    }

    @Test fun distinguishesDeniedFromUnavailableOrUnrecognizedModes() {
        for (mode in listOf(AppOpsManager.MODE_ERRORED, AppOpsManager.MODE_IGNORED)) {
            assertEquals(DENIED, checkMiuiNotificationSmsState("Xiaomi", "Xiaomi") { mode })
        }
        for (mode in listOf(AppOpsManager.MODE_DEFAULT, AppOpsManager.MODE_FOREGROUND, -1, 10018, null)) {
            assertEquals(UNKNOWN, checkMiuiNotificationSmsState("Xiaomi", "Xiaomi") { mode })
        }
        assertEquals(UNKNOWN, checkMiuiNotificationSmsState("Xiaomi", "Xiaomi") { throw SecurityException() })
        assertEquals(UNKNOWN, checkMiuiNotificationSmsState("Xiaomi", "Xiaomi") { throw NoSuchMethodException() })
        assertEquals(UNKNOWN, checkMiuiNotificationSmsState("Xiaomi", "Xiaomi") { throw NoSuchMethodError() })
    }
}
