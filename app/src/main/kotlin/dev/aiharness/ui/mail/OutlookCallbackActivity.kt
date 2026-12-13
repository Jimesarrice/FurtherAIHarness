package dev.aiharness.ui.mail

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import dagger.hilt.android.AndroidEntryPoint
import dev.aiharness.MainActivity
import javax.inject.Inject

/**
 * Receives only the Outlook OAuth redirect. It validates and hands the code and state to [OutlookCallbackBroker] in memory,
 * then returns to the app and finishes. It makes no network call, shows nothing, logs nothing and triggers no other action.
 * The authorization model decides whether the state matches an in-progress request and performs the exchange in the foreground.
 */
@AndroidEntryPoint
class OutlookCallbackActivity : ComponentActivity() {
    @Inject lateinit var broker: OutlookCallbackBroker

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(incoming: Intent?) {
        if (incoming?.action == Intent.ACTION_VIEW) broker.deliver(incoming.dataString)
        // A fresh intent without the redirect data: nothing from the callback travels any further.
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
