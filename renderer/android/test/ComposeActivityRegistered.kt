package dev.darkpyonix.composerust.android

import android.content.ComponentName
import androidx.activity.ComponentActivity
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * Registers the activity the Compose test rule starts, before it starts it.
 *
 * ui-test-manifest declares that activity in a manifest that Android's Gradle plugin merges
 * into a unit test's. This module is not built by that plugin, so Robolectric reads no
 * manifest and cannot resolve the activity. The rule tells Robolectric's package manager about
 * it instead. It has to be the outer rule, so it runs before the Compose rule launches.
 */
class ComposeActivityRegistered : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            val application = RuntimeEnvironment.getApplication()
            shadowOf(application.packageManager)
                .addActivityIfNotPresent(ComponentName(application, ComponentActivity::class.java))
            base.evaluate()
        }
    }
}
