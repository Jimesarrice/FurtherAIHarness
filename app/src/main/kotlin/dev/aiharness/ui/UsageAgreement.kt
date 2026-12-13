package dev.aiharness.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.theme.Tokens

/** Bump when [R.string.agreement_body] changes in substance; users then confirm it again. */
const val USAGE_AGREEMENT_VERSION = 2

/** Shown full screen on first launch. All disclaimers live here instead of being spread over settings. */
@Composable
fun UsageAgreementScreen(onAccept: () -> Unit, onDecline: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = Tokens.spaceXl),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        ) {
            Text(
                stringResource(R.string.agreement_title),
                Modifier.padding(top = Tokens.spaceXl),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(stringResource(R.string.agreement_intro), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                stringResource(R.string.agreement_body),
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onAccept, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.agreement_accept)) }
            TextButton(onClick = onDecline, modifier = Modifier.fillMaxWidth().padding(bottom = Tokens.spaceMd)) {
                Text(stringResource(R.string.agreement_decline))
            }
        }
    }
}

/** Read-only copy for Settings → About. */
@Composable
fun UsageAgreementSheet(onDismiss: () -> Unit) {
    AppSheet(onDismissRequest = onDismiss, title = stringResource(R.string.agreement_title)) {
        Text(
            stringResource(R.string.agreement_body),
            Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
    }
}
