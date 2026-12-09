package com.lab.ringcollect.ui001

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ResolveInfo
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.model.session.TimeSource
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneId

/** Fixed synthetic clock; fails closed if production requests an unsupported operation. */
internal fun fixedTime(now: Long, zone: ZoneId): TimeSource = Proxy.newProxyInstance(
    TimeSource::class.java.classLoader,
    arrayOf(TimeSource::class.java),
) { _, method, args ->
    when (method.name) {
        "nowUtcMs" -> now
        "zone" -> zone
        "offsetMinutesAt" -> zone.rules.getOffset(Instant.ofEpochMilli(args!![0] as Long)).totalSeconds / 60
        "toString" -> "UI001SyntheticTime"
        else -> error("Unexpected TimeSource method: ${method.name}")
    }
} as TimeSource

/** Register only the test host before ActivityScenarioRule attempts its explicit launcher intent. */
internal class Ui001ComposeHostRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val component = ComponentName(context, ComponentActivity::class.java)
            val packageManager = shadowOf(context.packageManager)
            val info = packageManager.addActivityIfNotPresent(component).apply {
                enabled = true
                exported = true
                applicationInfo = context.applicationInfo
            }
            packageManager.addOrUpdateActivity(info)
            packageManager.addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                addCategory(Intent.CATEGORY_DEFAULT)
            })
            packageManager.addResolveInfoForIntent(Intent.makeMainActivity(component), ResolveInfo().apply {
                activityInfo = info
                isDefault = true
            })
            base.evaluate()
        }
    }
}
