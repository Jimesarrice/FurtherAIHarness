package dev.aiharness.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.EmptyState
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.navigation.Destination

/**
 * 未交付屏幕的占位。
 *
 * 刻意把「哪个里程碑交付」写在脸上：M0 是可安装空壳，不能让人误以为功能已经在了。
 * 供应商页额外给一个去模型管理的入口，保证二级路由在 M0 就能被走到、被验收。
 */
@Composable
fun PlaceholderScreen(
    destination: Destination,
    modifier: Modifier = Modifier,
    onNavigate: ((String) -> Unit)? = null,
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        ) {
            EmptyState(
                icon = destination.icon,
                title = stringResource(destination.labelRes),
                body = stringResource(R.string.common_milestone_placeholder, destination.milestone) +
                    "\n" + stringResource(R.string.common_coming_soon),
            )
            if (destination == Destination.PROVIDERS && onNavigate != null) {
                TextButton(
                    onClick = { onNavigate(Destination.MODELS.route) },
                    modifier = Modifier.padding(top = Tokens.spaceSm),
                ) {
                    Text(stringResource(Destination.MODELS.labelRes))
                }
            }
        }
    }
}