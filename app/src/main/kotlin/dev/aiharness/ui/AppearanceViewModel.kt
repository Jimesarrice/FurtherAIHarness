package dev.aiharness.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.data.settings.SettingsStore
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/**
 * App 根部的轻量外观读取器。
 *
 * 主页与对话页只需要外观相关设置（运行光效、主页触摸光效、主题/强度），
 * 不需要完整的 [dev.aiharness.ui.settings.SettingsViewModel]（后者会注入供应商、助手、
 * 本机模型、探测器、密钥库、语音等一大批依赖并启动多条 flow）。
 *
 * 这里只注入 [SettingsStore]，暴露同一份 `AppSettings` 快照，避免在应用根部为了读几个
 * 开关而实例化整条设置依赖链。设置页仍使用完整的 ViewModel。
 */
@HiltViewModel
class AppearanceViewModel @Inject constructor(
    store: SettingsStore,
) : ViewModel() {
    val settings: StateFlow<AppSettings> = store.settings.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AppSettings.DEFAULT,
    )
}
