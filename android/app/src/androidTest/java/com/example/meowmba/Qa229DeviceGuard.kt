package com.example.meowmba

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.platform.app.InstrumentationRegistry

/** Fail before touching preferences, assets or JNI on either owner installation. */
internal object Qa229DeviceGuard {
    const val PACKAGE = "com.example.meowmba.test229fix"

    fun requireTarget(): Context = InstrumentationRegistry.getInstrumentation().targetContext.also { context ->
        check(context.packageName == PACKAGE) {
            "This test only runs in $PACKAGE; refusing ${context.packageName}."
        }
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_TEST_ONLY != 0) {
            "The dedicated QA target must be marked android:testOnly=true."
        }
    }
}
