package dev.aiharness.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** AGP packages the App variant's resource manifest, not its merged unit-test manifest. */
internal fun createRobolectricComposeRule(): ComposeContentTestRule {
    val compose = createComposeRule()
    return object : ComposeContentTestRule by compose {
        override fun apply(base: Statement, description: Description): Statement {
            val launch = compose.apply(base, description)
            return object : Statement() {
                override fun evaluate() {
                    val app = RuntimeEnvironment.getApplication()
                    val host = ComponentName(app, ComponentActivity::class.java)
                    // Match ui-test-manifest without adding a host activity to non-Debug APKs.
                    shadowOf(app.packageManager).addActivityIfNotPresent(host).apply {
                        exported = true
                        theme = android.R.style.Theme_Material_Light_NoActionBar
                    }
                    launch.evaluate()
                }
            }
        }
    }
}
