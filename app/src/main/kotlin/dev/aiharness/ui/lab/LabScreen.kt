package dev.aiharness.ui.lab

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

@Composable
fun LabScreen(modifier: Modifier = Modifier) {
    GroupedList(modifier) {
        item("lan") {
            GroupedSection(header = stringResource(R.string.lab_lan_title)) {
                row {
                    Text(
                        text = stringResource(R.string.lab_lan_hint),
                        modifier = Modifier.fillMaxWidth().padding(Tokens.spaceLg),
                        style = AppType.Body,
                    )
                }
            }
        }
    }
}
