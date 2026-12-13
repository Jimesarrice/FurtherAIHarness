package dev.aiharness.ui

import dev.aiharness.device.allowsMeetingAudio
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.aiharness.BuildConfig
import dev.aiharness.R as AppR
import dev.aiharness.shortcut.AppShortcuts
import dev.aiharness.core.data.settings.AppSettings
import dev.aiharness.core.engine.LocalTtsActivity
import dev.aiharness.core.engine.SpeechInputRoute
import dev.aiharness.device.speech.AndroidOnDeviceSpeechPlatform
import dev.aiharness.device.speech.OnDeviceSpeechInputEngine
import dev.aiharness.device.speech.Qwen3AsrShortDecoder
import dev.aiharness.device.speech.Qwen3AsrSpeechInputEngine
import dev.aiharness.device.speech.SenseVoiceDecoder
import dev.aiharness.device.speech.SenseVoiceSpeechInputEngine
import dev.aiharness.device.speech.verifiedChatStreamingOnlyDictationSource
import dev.aiharness.device.speech.verifiedChatStreamingDictationSource
import dev.aiharness.device.speech.CloudDictationDependencies
import dev.aiharness.device.speech.RealtimeDictationDependencies
import dev.aiharness.core.ui.components.ConfirmationHapticEffect
import dev.aiharness.core.ui.effects.GlowEngine
import dev.aiharness.core.ui.effects.GlowIntensity
import dev.aiharness.core.ui.effects.GlowPhase
import dev.aiharness.core.ui.effects.GlowState
import dev.aiharness.core.ui.effects.RunGlowOverlay
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.feature.assistants.AssistantEditorScreen
import dev.aiharness.feature.assistants.AssistantsScreen
import dev.aiharness.feature.chat.ChatActivity
import dev.aiharness.feature.chat.ChatAttachment
import dev.aiharness.feature.chat.ChatHomeScreen
import dev.aiharness.feature.chat.DeepyPet
import dev.aiharness.feature.chat.DeepyStatus
import dev.aiharness.feature.chat.PendingChatPrompt
import dev.aiharness.feature.chat.SessionsUiState
import dev.aiharness.feature.chat.ChatDictationBinding
import dev.aiharness.feature.chat.DictationModelDownload
import dev.aiharness.feature.chat.ChatDictationSource
import dev.aiharness.feature.chat.ChatScreen
import dev.aiharness.feature.chat.SessionDrawer
import dev.aiharness.feature.chat.SessionGroupDialog
import dev.aiharness.feature.chat.R as ChatR
import dev.aiharness.feature.chat.SessionsViewModel
import dev.aiharness.feature.providers.ModelsScreen
import dev.aiharness.feature.providers.ProvidersScreen
import dev.aiharness.ui.interpret.InterpretScreen
import dev.aiharness.ui.interpret.InterpretViewModel
import dev.aiharness.ui.interpret.WorkspaceDocumentRoute
import dev.aiharness.feature.workspace.MeetingDetailScreen
import dev.aiharness.feature.workspace.MeetingTranscriptSource
import dev.aiharness.feature.workspace.WorkspaceScreen
import dev.aiharness.navigation.Destination
import dev.aiharness.navigation.NavSpec
import dev.aiharness.navigation.destinationNavSpec
import dev.aiharness.navigation.enterTransition
import dev.aiharness.navigation.exitTransition
import dev.aiharness.navigation.settingsRouteAvailable
import dev.aiharness.feature.providers.DeepSeekToolsScreen
import dev.aiharness.ui.device.DeviceScreen
import dev.aiharness.ui.lab.LabScreen
import dev.aiharness.ui.settings.DefaultAssistantHeader
import dev.aiharness.ui.settings.SettingsCategoryScreen
import dev.aiharness.ui.settings.UNIFIED_TRASH_ROUTE
import dev.aiharness.ui.settings.SettingsChoice
import dev.aiharness.ui.settings.SettingsChoiceScreen
import dev.aiharness.ui.settings.SettingsRowAppearance
import dev.aiharness.ui.settings.deviceSettingsViewModel
import dev.aiharness.ui.settings.SettingsScreen
import dev.aiharness.ui.settings.SettingsViewModel
import dev.aiharness.device.SpeechAssets.ModelPack
import dev.aiharness.ui.settings.MODEL_DOWNLOADS_ROUTE
import dev.aiharness.ui.settings.modelDownloadsRoute
import dev.aiharness.ui.settings.target
import dev.aiharness.ui.settings.settingsCategoryTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch


private val PrimaryDestinations = listOf(
    Destination.PROVIDERS,
    Destination.ASSISTANTS,
    Destination.SETTINGS,
)

/**
 * 应用骨架：左侧对话/工作区抽屉 + 右上角省略号二级菜单。
 *
 * 与旧版底部五 tab 的区别：
 * - 对话历史不再占一屏，抽屉里直接列出全部会话；
 * - 供应商、助手、设置收进右上角菜单，主界面只保留对话与工作区；
 * - 聊天页也可直接打开抽屉切会话，返回箭头只用于真正的二级页。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun AiHarnessApp(
    modifier: Modifier = Modifier,
    capabilities: dev.aiharness.device.CapabilityBroker? = null,
    widgetDestination: Destination? = null,
    onWidgetDestinationHandled: () -> Unit = {},
    // Pending action from a desktop long-press shortcut (AppShortcuts.ACTION_*).
    shortcutAction: String? = null,
    onShortcutActionHandled: () -> Unit = {},
    meetingTranscriptSource: MeetingTranscriptSource? = null,
) {
    VideoChatDialog()
    val navController = rememberNavController()
    val hostLifecycle = LocalLifecycleOwner.current.lifecycle
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val current = Destination.fromRoute(currentRoute) ?: Destination.SESSIONS
    val currentSessionId = backStackEntry?.arguments?.getString("sessionId")
    MediaProviderDocsDialog(currentSessionId)
    if (current == Destination.CHAT && currentSessionId != null) {
        PdfSignDialog(currentSessionId)
        DocScanDialog(currentSessionId)
    }
    val appName = stringResource(AppR.string.app_name)
    val versionName = BuildConfig.VERSION_NAME

    val concurrencyRequest by dev.aiharness.core.engine.LocalInferenceGuard.confirmation.collectAsStateWithLifecycle()
    concurrencyRequest?.let { request ->
        ConfirmationHapticEffect(request)
        androidx.compose.material3.AlertDialog(
            onDismissRequest={dev.aiharness.core.engine.LocalInferenceGuard.respond(request,false)},
            title={Text("内存可能不够")},
            text={Text("同时运行语音识别和本地大模型可能内存不足，应用可能退出。仍要同时运行吗？")},
            confirmButton={androidx.compose.material3.TextButton(onClick={dev.aiharness.core.engine.LocalInferenceGuard.respond(request,true)}){Text("继续")}},
            dismissButton={androidx.compose.material3.TextButton(onClick={dev.aiharness.core.engine.LocalInferenceGuard.respond(request,false)}){Text("取消")}},
        )
    }
    val meetingModels: dev.aiharness.ui.settings.MeetingModelsViewModel = hiltViewModel()
    val appContext = LocalContext.current.applicationContext
    val cloudDictation: CloudDictationDependencies = hiltViewModel()
    val realtimeDictation: RealtimeDictationDependencies = hiltViewModel()
    val dictationSource = remember(realtimeDictation, cloudDictation, appContext, meetingModels.recorder, meetingModels.assets, meetingModels.localModels) {
        val meter = dev.aiharness.device.speech.DictationLevelMeter()
        val decoder = Qwen3AsrShortDecoder(meetingModels.assets, meetingModels.localModels)
        val onDevice = AndroidOnDeviceSpeechPlatform(appContext)
        val assets = meetingModels.assets
        ChatDictationSource(
            systemEngine = OnDeviceSpeechInputEngine(appContext, meter),
            senseVoiceEngine = SenseVoiceSpeechInputEngine(
                appContext, meetingModels.assets, meetingModels.recorder,
                SenseVoiceDecoder(meetingModels.assets, meetingModels.localModels), meter,
            ),
            qwenEngine = Qwen3AsrSpeechInputEngine(appContext, meetingModels.assets, meetingModels.recorder, decoder, meter),
            streamingOnlySource = verifiedChatStreamingOnlyDictationSource(appContext, meetingModels.assets, meetingModels.recorder, meetingModels.localModels, meter),
            streamingSource = verifiedChatStreamingDictationSource(appContext, meetingModels.assets, meetingModels.recorder, meetingModels.localModels, meter),
            cloudSource = cloudDictation.source,
            localLevel = meter.level,
            cloudLevel = cloudDictation.level,
            realtimeSource = realtimeDictation.source,
            realtimeLevel = realtimeDictation.level,
            isFallbackReady = { route, streamingOnly ->
                when (route) {
                    SpeechInputRoute.SYSTEM_ON_DEVICE -> onDevice.hasRecordAudioPermission() && onDevice.isOnDeviceRecognitionAvailable()
                    SpeechInputRoute.LOCAL_QWEN -> onDevice.hasRecordAudioPermission() && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        !assets.running.value && assets.ready(asr = true)
                    }
                    SpeechInputRoute.LOCAL_SENSEVOICE -> onDevice.hasRecordAudioPermission() && assets.senseVoiceReady(withVad = true)
                    SpeechInputRoute.LOCAL_STREAMING -> onDevice.hasRecordAudioPermission() && assets.chatStreamingReady(streamingOnly)
                    else -> false
                }
            },
            withIdleMicrophone = meetingModels.recorder::withIdleMicrophone,
        )
    }
    dev.aiharness.ui.settings.MeetingModelOnboarding(meetingModels) { navController.navigate(it) }
    val sessionsViewModel: SessionsViewModel = hiltViewModel()
    val sessionsState by sessionsViewModel.state.collectAsStateWithLifecycle()
    val tasksViewModel:dev.aiharness.feature.chat.ChatTasksViewModel=hiltViewModel()
    val taskActivity = tasksViewModel.activity.collectAsStateWithLifecycle()
    val sessionArchives: SessionArchiveUiDependencies = hiltViewModel()
    val archives by sessionArchives.archives.collectAsStateWithLifecycle(initialValue = emptyList())
    var ordinaryNewSessionIds by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    // 根部只读外观设置（运行光效、主页触摸光效）；完整设置 ViewModel 留给设置页与助手页自行注入。
    val appearance: AppearanceViewModel = hiltViewModel()
    val glowSettings = appearance.settings.collectAsStateWithLifecycle()
    ChatActivityHaptics(tasksViewModel.activity)
    val petEnabled = glowSettings.value.chatPetEnabled
    var petExpanded by rememberSaveable { mutableStateOf(false) }
    val petActivity = if (petEnabled) deepyActivity(taskActivity.value, currentSessionId) else null
    val petStatus = if (petEnabled) rememberDeepyStatus(petActivity, concurrencyRequest != null) else DeepyStatus.IDLE
    val petContent by rememberUpdatedState<(@Composable () -> Unit)?>(if (petEnabled) {
        {
            DeepyPet(
                petStatus,
                petExpanded,
                onToggle = { petExpanded = !petExpanded },
                taskProgress = petActivity?.taskProgress,
            )
        }
    } else null)
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val density = LocalDensity.current
    val windowWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val drawerWidth = (windowWidth * 0.75f).coerceAtMost(340.dp)
    val drawerWidthPx = with(density) { drawerWidth.roundToPx().toFloat() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(currentRoute, currentSessionId) {
        val visible=currentSessionId.takeIf { current == Destination.CHAT }
        sessionsViewModel.onVisibleSessionChanged(visible)
        meetingModels.recorder.onVisibleSessionChanged(visible)
    }

    val creatingSession = sessionsState.creating
    var pendingPrompts by remember { mutableStateOf<Map<String, Pair<PendingChatPrompt, AutoCloseable?>>>(emptyMap()) }
    DisposableEffect(Unit) {
        onDispose { pendingPrompts.values.forEach { (_, lease) -> lease?.close() } }
    }

    val openChat: (String) -> Unit = { id ->
        val entry = navController.currentBackStackEntry
        if (entry?.destination?.route != Destination.CHAT.route || entry.arguments?.getString("sessionId") != id) {
            navController.navigate("chat/$id") {
                // A different session needs a fresh back-stack entry and SavedStateHandle.
                // SingleTop matches the destination, not its sessionId argument.
                popUpTo(Destination.SESSIONS.route) { inclusive = false }
            }
            sessionsViewModel.onSessionOpened(id)
        }
    }
    // This marker is only set by the ordinary new-chat path, never a meeting, fork, or restore.
    val newChatId = currentSessionId?.takeIf { current == Destination.CHAT && it in ordinaryNewSessionIds }
    val acceptedInput = newChatId?.let { id ->
        key(id) {
            val committed by remember(id) { sessionsViewModel.observeHasUserInput(id) }
                .collectAsStateWithLifecycle(initialValue = null)
            LaunchedEffect(id, committed) {
                if (committed == true) ordinaryNewSessionIds = ArrayList(ordinaryNewSessionIds - id)
            }
            committed
        }
    }
    val groupSession = sessionsState.sessions.firstOrNull { it.id == newChatId }
        ?.takeIf { showNewChatGroup(newChatId, it.id, acceptedInput) }
    val currentArgs = backStackEntry?.arguments
    val screenTitle = if (!settingsRouteAvailable(current, currentArgs?.getString("category"), currentArgs?.getString("key"))) {
        stringResource(Destination.SETTINGS.labelRes)
    } else when (current) {
        Destination.SESSIONS -> appName
        Destination.CHAT -> sessionsState.sessions
            .firstOrNull { it.id == currentSessionId }
            ?.title
            ?.takeIf { it.isNotBlank() }
            ?: stringResource(Destination.CHAT.labelRes)
        Destination.SETTINGS_CATEGORY -> settingsCategoryTitle(backStackEntry?.arguments?.getString("category"))
            ?: stringResource(Destination.SETTINGS.labelRes)
        Destination.SETTINGS_CHOICE -> {
            val args = backStackEntry?.arguments
            val choice = SettingsChoice.resolve(args?.getString("category"), args?.getString("key"))
            choice?.titleRes?.let { stringResource(it) } ?: choice?.title ?: stringResource(current.labelRes)
        }
        Destination.MODEL_DOWNLOADS -> stringResource(dev.aiharness.core.ui.R.string.s7_model_downloads)
        Destination.COMPONENT_GALLERY -> stringResource(dev.aiharness.core.ui.R.string.ds_gallery_title)
        else -> stringResource(current.labelRes)
    }
    val startNewChat: (String?, ChatAttachment?) -> Unit = { prompt, attachment ->
        if (!creatingSession) {
            sessionsViewModel.clearError()
            val initial = prompt?.trim().orEmpty()
            val origin = navController.currentBackStackEntry
            sessionsViewModel.createSessionWithHandoff(initialDraft = initial) { id, lease ->
                val stillCurrent = navController.currentBackStackEntry === origin
                ordinaryNewSessionIds = ArrayList(ordinaryNewSessionIds + id)
                val pending = sessionsViewModel.state.value.pendingPromptForNewChat(id, attachment, autoSend = stillCurrent)
                if (pending != null) pendingPrompts = pendingPrompts + (id to (pending to lease.takeIf { attachment != null }))
                if (stillCurrent) openChat(id)
                pending != null && attachment != null
            }
        }
    }
    suspend fun removeFromDrawer(id: String, remove: suspend () -> Boolean) {
        val entry = navController.currentBackStackEntry
        removeForSessionNavigation(
            entry = entry,
            removesCurrentChat = entry?.destination?.route == Destination.CHAT.route && entry.arguments?.getString("sessionId") == id,
            currentEntry = { navController.currentBackStackEntry },
            remove = remove,
            onRemoved = { ordinaryNewSessionIds = ArrayList(ordinaryNewSessionIds - id) },
            leave = {
                navController.navigate(Destination.SESSIONS.route) {
                    popUpTo(Destination.SESSIONS.route) { inclusive = false }
                    launchSingleTop = true
                }
            },
        )
    }
    val navigatePrimary: (Destination) -> Unit = { destination ->
        navController.navigate(destination.route) {
            popUpTo(Destination.SESSIONS.route) { inclusive = false }
            launchSingleTop = true
        }
    }
    LaunchedEffect(widgetDestination) {
        val target = widgetDestination ?: return@LaunchedEffect
        if (target !in setOf(Destination.TODO, Destination.AUTOMATION)) return@LaunchedEffect
        if (Destination.fromRoute(navController.currentDestination?.route) != target) {
            navigatePrimary(target)
        }
        onWidgetDestinationHandled()
        scope.launch { drawerState.close() }
    }

    val startNewMeeting: () -> Unit = {
        sessionsViewModel.createSessionWithHandoff { id, lease ->
            scope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val local = meetingModels.assets.ready(true)
                    meetingModels.recorder.files.create(id, local)
                }
                openChat(id)
            }.invokeOnCompletion { lease.close() }
            true
        }
    }

    // Handle desktop long-press shortcut actions.
    LaunchedEffect(shortcutAction) {
        when (shortcutAction) {
            AppShortcuts.ACTION_NEW_CHAT -> {
                startNewChat(null, null)
                scope.launch { drawerState.close() }
                onShortcutActionHandled()
            }
            AppShortcuts.ACTION_NEW_MEETING -> {
                startNewMeeting()
                scope.launch { drawerState.close() }
                onShortcutActionHandled()
            }
        }
    }

    Box(modifier.fillMaxSize()) {
        ModalNavigationDrawer(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
            drawerState = drawerState,
            gesturesEnabled = !current.isDetail,
            scrimColor = Color.Black.copy(alpha = 0.3f),
            drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.width(drawerWidth).fillMaxHeight(),
                    drawerShape = RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp),
                    drawerContainerColor = MaterialTheme.colorScheme.surface,
                    windowInsets = WindowInsets(0, 0, 0, 0),
                ) {
                    SessionDrawer(
                        sessions = sessionsState.sessions,
                        error = sessionsState.error,
                        selectedSessionId = currentSessionId,
                        appName = appName,
                        versionName = versionName,
                        onClose = { scope.launch { drawerState.close() } },
                        onNewChat = { startNewChat(null, null) },
                        onNewMeeting = startNewMeeting,
                        onRenameSession = {id,title->sessionsViewModel.renameSession(id,title){scope.launch(kotlinx.coroutines.Dispatchers.IO){if(meetingModels.recorder.files.exists(id))meetingModels.recorder.files.project(id)}}},
                        onOpenSession = openChat,
                        onOpenWorkspace = {
                            if (current != Destination.WORKSPACE) navigatePrimary(Destination.WORKSPACE)
                        },
                        onOpenTodo = { if (current != Destination.TODO) navigatePrimary(Destination.TODO) },
                        onOpenInterpret = { if (current != Destination.INTERPRET) navigatePrimary(Destination.INTERPRET) },
                        onOpenAutomation = { if (current != Destination.AUTOMATION) navigatePrimary(Destination.AUTOMATION) },
                        previewDeletion = sessionsViewModel::previewDeletion,
                        onDeleteSession = { id, fingerprint ->
                            removeFromDrawer(id) {
                                tasksViewModel.registry.removeWhenIdle(id) { sessionsViewModel.deleteConfirmed(id, fingerprint) }
                            }
                        },
                        groups = sessionsState.sessionGroups,
                        preferences = sessionsState.sessionListPreferences,
                        archives = archives,
                        drawerOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open,
                        onCreateGroup = sessionsViewModel::createGroup,
                        onAssignGroup = { id, groupId -> sessionsViewModel.assignGroup(id, groupId) },
                        onGroupingEnabled = sessionsViewModel::setGroupingEnabled,
                        onFlatSort = sessionsViewModel::setFlatSort,
                        onGroupCollapsed = sessionsViewModel::setGroupCollapsed,
                        onMoveGroup = sessionsViewModel::moveGroup,
                        onMoveSession = sessionsViewModel::moveSession,
                        onArchiveSession = { id -> removeFromDrawer(id) { sessionArchives.service.archive(id); true } },
                        onRestoreSession = { id -> restoreForSessionDrawer(id, sessionArchives.service::restore, sessionsViewModel::reloadRestoredDraft) },
                    )
                }
            },
        ) {
            Scaffold(
                modifier = Modifier.graphicsLayer {
                    val offset = drawerState.currentOffset
                    val fraction = if (reducedMotion || !offset.isFinite() || drawerWidthPx <= 0f) {
                        0f
                    } else {
                        (1f + offset / drawerWidthPx).coerceIn(0f, 1f)
                    }
                    translationX = drawerWidthPx * fraction * if (rtl) -1f else 1f
                    scaleX = 1f - 0.06f * fraction
                    scaleY = scaleX
                    transformOrigin = TransformOrigin(if (rtl) 1f else 0f, 0.5f)
                },
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    androidx.compose.foundation.layout.Column{
                    val isSettingsNavigation = current == Destination.SETTINGS ||
                        current == Destination.SETTINGS_CATEGORY || current == Destination.SETTINGS_CHOICE
                    dev.aiharness.core.ui.components.LargeTitleTopBar(
                        title = if (current == Destination.SETTINGS) "" else screenTitle,
                        largeTitle = false,
                        frostedNavigation = isSettingsNavigation,
                        containerColor = if (isSettingsNavigation) MaterialTheme.colorScheme.background
                            else dev.aiharness.core.ui.theme.AppTheme.extendedColors.groupedBackground,
                        titleLeading = if (groupSession == null) null else {
                            val session = groupSession
                            val owner = backStackEntry
                            @Composable {
                                key(owner, session.id) {
                                    var choosingGroup by remember { mutableStateOf(false) }
                                    val groups = sessionsState.sessionGroups
                                    val name = groups.firstOrNull { it.id == session.groupId }?.name
                                        ?: stringResource(ChatR.string.drawer_ungrouped)
                                    androidx.compose.material3.IconButton(onClick = { choosingGroup = true }) {
                                        Icon(AppIcons.Folder, stringResource(ChatR.string.drawer_new_chat_group, name))
                                    }
                                    if (choosingGroup) SessionGroupDialog(groups, session.groupId, { choosingGroup = false }) { groupId ->
                                        if (navController.currentBackStackEntry === owner) {
                                            sessionsViewModel.assignGroup(session.id, groupId, beforeFirstInput = true)
                                        }
                                    }
                                }
                            }
                        },
                        navigationIcon = {
                            CircleIconButton(
                                icon = if (current.drawerTab) AppIcons.Menu else AppIcons.Back,
                                contentDescription = stringResource(
                                    if (current.drawerTab) dev.aiharness.core.ui.R.string.common_menu
                                    else dev.aiharness.core.ui.R.string.common_back
                                ),
                                onClick = {
                                    if (current.drawerTab) {
                                        scope.launch { drawerState.open() }
                                    } else {
                                        navController.navigateUp()
                                    }
                                },
                            )
                        },
                        actions = {
                            val chatEntry = backStackEntry
                            if (current == Destination.CHAT && currentSessionId != null && chatEntry != null) {
                                val runtime = hiltViewModel<dev.aiharness.feature.chat.ChatRouteViewModel>(
                                    chatEntry, key = "chat:$currentSessionId",
                                ).runtime
                                val chat by runtime.state.collectAsStateWithLifecycle()
                                dev.aiharness.feature.chat.SessionStatisticsAction(chat.statistics, chat.running, currentSessionId)
                            }
                            AppTopBarMenu(
                                onProviders = {
                                    if (current != Destination.PROVIDERS) navigatePrimary(Destination.PROVIDERS)
                                },
                                onAssistants = {
                                    if (current != Destination.ASSISTANTS) navigatePrimary(Destination.ASSISTANTS)
                                },
                                onSettings = {
                                    if (current != Destination.SETTINGS) navigatePrimary(Destination.SETTINGS)
                                },
                            )
                        },
                    )
                    RunningChatChips(taskActivity, openChat)
                    }
                },
            ) { innerPadding ->
                NavHost(
                    navController = navController,
                    startDestination = Destination.SESSIONS.route,
                    modifier = Modifier.padding(innerPadding).clipToBounds(),
                    enterTransition = { motionSpec(reducedMotion, pop = false, rtl = rtl).enterTransition() },
                    exitTransition = { motionSpec(reducedMotion, pop = false, rtl = rtl).exitTransition() },
                    popEnterTransition = { motionSpec(reducedMotion, pop = true, rtl = rtl).enterTransition() },
                    popExitTransition = { motionSpec(reducedMotion, pop = true, rtl = rtl).exitTransition() },
                ) {
                    appPage(Destination.SESSIONS.route) { entry ->
                        ChatHomeScreen(
                            aboveComposer = petContent.takeIf { backStackEntry === entry },
                            onDownloadModels = { navController.navigate(MODEL_DOWNLOADS_ROUTE) },
                            onStartChat = { text, attachment ->
                                if (navController.currentBackStackEntry?.destination?.route == Destination.SESSIONS.route) {
                                    startNewChat(text, attachment)
                                }
                            },
                            creating = creatingSession,
                            models = sessionsState.models,
                            selectedModelId = sessionsState.selectedModelId,
                            onSelectModel = sessionsViewModel::selectModel,
                            homeTouchGlowEnabled = glowSettings.value.homeTouchGlowEnabled,
                            dictation = ChatDictationBinding(
                                source = dictationSource,
                                onModelDownload = { navController.navigate(dictationDownloadRoute(it)) },
                                fallbackRoute = glowSettings.value.localDictationRoute.route
                                    ?: dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE,
                                defaultRoute = glowSettings.value.defaultDictationRoute.route
                                    ?: dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE,
                                hostLifecycle = hostLifecycle,
                                isCurrentPage = { navController.currentBackStackEntry?.destination?.route == Destination.SESSIONS.route },
                                streamingOnly = glowSettings.value.dictationStreamingOnly,
                                append = { _, _, _, done -> done(dev.aiharness.feature.chat.RecordingDraftResult.FAILED) },
                            ),
                        )
                    }
                    appPage(Destination.PROVIDERS.route) {
                        SettingsRowAppearance("providers") {
                            ProvidersScreen(onOpenModels = { id -> navController.navigate("models/$id") })
                        }
                    }
                    appPage(
                        route = Destination.MODELS.route,
                        arguments = listOf(navArgument("providerId") { type = NavType.StringType }),
                    ) { entry ->
                        SettingsRowAppearance("providers") {
                            ModelsScreen(providerId = entry.arguments?.getString("providerId").orEmpty())
                        }
                    }
                    appPage(
                        route = Destination.CHAT.route,
                        arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
                    ) { entry ->
                        val sessionId = entry.arguments?.getString("sessionId").orEmpty()
                        val context = LocalContext.current
                        val scanDocument = rememberDocumentScanLauncher()
                        val reviewScope = rememberCoroutineScope()
                        val deferredDependencies: ChatMeetingDeferredDependencies = hiltViewModel(entry)
                        val deferredRoute = remember(navController, entry, hostLifecycle, deferredDependencies, reviewScope) {
                            ChatMeetingDeferredRoute(navController, entry, hostLifecycle, reviewScope, deferredDependencies)
                        }
                        DisposableEffect(deferredRoute) {
                            val detach = deferredRoute.attach()
                            onDispose(detach)
                        }
                        MeetingChatHost(sessionId = sessionId, deferred = deferredRoute.page,
                            delivery = deferredDependencies.delivery,
                            title = sessionsState.sessions.firstOrNull { it.id == sessionId }?.title.orEmpty(),
                            onOpenDetails = { navController.navigate("meeting/meeting-$sessionId") },
                            onDownloadModel = { pack -> navController.navigate(modelDownloadsRoute(pack.target)) },
                            onOpenPrivacy = { navController.navigate("settings/privacy") },
                            onConfigureSpeech = { navController.navigate("settings/voice") },
                            meetingCloudEnabled = glowSettings.value.allowsMeetingAudio(),
                            recorderPet = petContent.takeIf { backStackEntry === entry },
                            onRename = { title -> sessionsViewModel.renameSession(sessionId, title) {
                                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                    meetingModels.recorder.files.project(sessionId)
                                }
                            } }) {
                        val initial = pendingPrompts[sessionId]?.first?.forSession(sessionId)
                        ChatScreen(
                            sessionId = sessionId,
                            aboveComposer = petContent.takeIf { backStackEntry === entry },
                            approvalHapticsEnabled = backStackEntry === entry,
                            onScanDocument = scanDocument,
                            onDownloadModels = { navController.navigate(MODEL_DOWNLOADS_ROUTE) },
                            meetingActionHandoff = remember(navController, entry, hostLifecycle, context) {
                                meetingScheduleCalendarHandoff(navController, entry, hostLifecycle, context::startActivity)
                            },
                            draftText = sessionsState.drafts[sessionId]
                                ?: sessionsState.sessions.firstOrNull { it.id == sessionId }?.draftText.orEmpty(),
                            onDraftChanged = { sessionsViewModel.updateDraft(sessionId, it) },
                            onDraftSent = { sentText -> sessionsViewModel.consumeDraft(sessionId, sentText) },
                            draftSnapshot = sessionsState.draftSnapshots[sessionId],
                            draftReady = sessionsState.draftSnapshots.containsKey(sessionId) && sessionId !in sessionsState.pendingDraftIds,
                            onDraftSnapshotSent = { sent -> sessionsViewModel.consumeDraft(sessionId, sent.text, sent.revision) },
                            isDraftCurrent = { displayed ->
                                navController.currentBackStackEntry === entry && sessionsViewModel.isCurrentSendDraft(sessionId, displayed)
                            },
                            dictation = ChatDictationBinding(
                                source = dictationSource,
                                onModelDownload = { navController.navigate(dictationDownloadRoute(it)) },
                                fallbackRoute = glowSettings.value.localDictationRoute.route
                                    ?: dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE,
                                defaultRoute = glowSettings.value.defaultDictationRoute.route
                                    ?: dev.aiharness.core.engine.SpeechInputRoute.SYSTEM_ON_DEVICE,
                                hostLifecycle = hostLifecycle,
                                isCurrentPage = { navController.currentBackStackEntry === entry },
                                autoSend = glowSettings.value.dictationAutoSend,
                                streamingOnly = glowSettings.value.dictationStreamingOnly,
                                appendForSend = { text, revision, isCurrentPage, done ->
                                    sessionsViewModel.appendRecordingDraftSnapshot(sessionId, text, revision, isCurrentPage, done)
                                },
                                append = { text, revision, isCurrentPage, done ->
                                    sessionsViewModel.appendRecordingDraft(sessionId, text, revision, isCurrentPage, done)
                                },
                            ),
                            savingRecordingDraft = sessionId in sessionsState.savingRecordingDraftIds,
                            initialPrompt = initial,
                            onInitialPromptConsumed = {
                                val pending = pendingPrompts[sessionId]
                                if (pending?.first === initial) {
                                    pendingPrompts = pendingPrompts - sessionId
                                    pending?.second?.close()
                                }
                            },
                            viewModel = hiltViewModel<dev.aiharness.feature.chat.ChatRouteViewModel>(entry, key = "chat:$sessionId").runtime,
                            onForkCreated=openChat,
                        )
                        }
                    }
                    appPage(Destination.TODO.route) {
                        dev.aiharness.feature.todo.TodoScreen()
                    }
                    appPage(Destination.INTERPRET.route) { entry ->
                        val model = hiltViewModel<InterpretViewModel>(entry)
                        DisposableEffect(navController, entry, model) {
                            val listener = androidx.navigation.NavController.OnDestinationChangedListener { controller, _, _ ->
                                if (controller.currentBackStackEntry === entry) model.enter() else model.leave()
                            }
                            navController.addOnDestinationChangedListener(listener)
                            onDispose { navController.removeOnDestinationChangedListener(listener) }
                        }
                        InterpretScreen(
                            model = model,
                            isCurrentPage = { navController.currentBackStackEntry === entry },
                            onDownloadSenseVoice = { navController.navigate(modelDownloadsRoute(ModelPack.SENSEVOICE.target)) },
                            onOpenRecord = { id -> navController.navigate("document/${android.net.Uri.encode(id)}") },
                            onSummaryDraft = { draft ->
                                if (navController.currentBackStackEntry === entry && !sessionsViewModel.state.value.creating) {
                                    sessionsViewModel.createSession { id ->
                                        if (navController.currentBackStackEntry === entry) {
                                            // Draft text and RECORDING provenance persist together; no PendingPrompt or send.
                                            sessionsViewModel.updateRecordingDraft(id, draft)
                                            openChat(id)
                                        }
                                    }
                                }
                            },
                            creatingDraft = creatingSession,
                            glowEnabled = glowSettings.value.runGlowEnabled,
                            glowIntensity = when (glowSettings.value.runGlowIntensity) {
                                "low" -> GlowIntensity.LOW
                                "high" -> GlowIntensity.HIGH
                                else -> GlowIntensity.MEDIUM
                            },
                        )
                    }
                    appPage(Destination.AUTOMATION.route) {
                        dev.aiharness.automation.AutomationScreen(null, { navController.navigate("automation/$it") })
                    }
                    appPage(Destination.AUTOMATION_RULE.route, arguments = listOf(navArgument("ruleId") { type = NavType.StringType })) { entry ->
                        dev.aiharness.automation.AutomationScreen(entry.arguments?.getString("ruleId"), {})
                    }
                    appPage(Destination.MAIL.route) {
                        dev.aiharness.ui.mail.MailInboxScreen(
                            settings = { navController.navigate("settings/mail") },
                            read = { account, key ->
                                navController.navigate("mail/read/${android.net.Uri.encode(account.id)}/${android.net.Uri.encode(key.folder)}/${android.net.Uri.encode(key.id)}")
                            },
                            compose = { account -> navController.navigate("mail/compose/${android.net.Uri.encode(account.id)}") },
                        )
                    }
                    appPage(
                        route = Destination.MAIL_READ.route,
                        arguments = listOf("accountId", "folder", "messageId").map { navArgument(it) { type = NavType.StringType } },
                    ) { entry ->
                        val accountId = entry.arguments?.getString("accountId").orEmpty()
                        val folder = entry.arguments?.getString("folder").orEmpty()
                        val messageId = entry.arguments?.getString("messageId").orEmpty()
                        dev.aiharness.ui.mail.MailReaderScreen(accountId, dev.aiharness.engine.mail.MailKey(folder, messageId), reply = {
                            navController.navigate("mail/compose/${android.net.Uri.encode(accountId)}?folder=${android.net.Uri.encode(folder)}&messageId=${android.net.Uri.encode(messageId)}")
                        })
                    }
                    appPage(
                        route = Destination.MAIL_COMPOSE.route,
                        arguments = listOf(navArgument("accountId") { type = NavType.StringType }) +
                            listOf("folder", "messageId").map { navArgument(it) { type = NavType.StringType; nullable = true; defaultValue = null } },
                    ) { entry ->
                        val accountId = entry.arguments?.getString("accountId").orEmpty()
                        val folder = entry.arguments?.getString("folder")
                        val messageId = entry.arguments?.getString("messageId")
                        val reply = if (folder != null && messageId != null) dev.aiharness.engine.mail.MailKey(folder, messageId) else null
                        dev.aiharness.ui.mail.MailDraftScreen(accountId, reply)
                    }
                    appPage(Destination.WORKSPACE.route) {
                        WorkspaceScreen(
                            onOpenDocument = { id -> navController.navigate("document/$id") },
                            onOpenMeeting = { id -> navController.navigate("meeting/$id") },
                            files = { WorkspaceFilesBrowser() },
                            projects = { ProjectWorkspaceScreen(onOpenTrash = { navController.navigate(UNIFIED_TRASH_ROUTE) }) },
                            videos = { VideoStudioScreen(onAskAi={prompt->startNewChat(prompt, null)},onSettings={navController.navigate(Destination.SETTINGS.route)}, onOpenTrash={navController.navigate(UNIFIED_TRASH_ROUTE)}) },
                        )
                    }
                    appPage(Destination.WORKSPACE_FILES.route) {
                        WorkspaceFilesBrowser()
                    }
                    appPage(
                        route = Destination.MEETING.route,
                        arguments = listOf(navArgument("meetingId") { type = NavType.StringType }),
                    ) { entry ->
                        val context = LocalContext.current
                        val calendarHandoff = remember(navController, entry, hostLifecycle, context) {
                            meetingScheduleCalendarHandoff(navController, entry, hostLifecycle, context::startActivity)
                        }
                        val transcriptPage = remember(navController, entry, hostLifecycle, meetingTranscriptSource) {
                            meetingTranscriptSource?.let { MeetingTranscriptPage(navController, entry, hostLifecycle, it) }
                        }
                        DisposableEffect(transcriptPage) {
                            val detach = transcriptPage?.attach()
                            onDispose { detach?.invoke() }
                        }
                        val meetingId = entry.arguments?.getString("meetingId").orEmpty()
                        val duration by androidx.compose.runtime.produceState<Long?>(null, meetingId) {
                            value = meetingModels.recorder.files.workspaceRecordingDuration(meetingId)
                        }
                        val draft = stringResource(dev.aiharness.core.ui.R.string.s7_meeting_ask_draft, meetingId)
                        MeetingDetailScreen(
                            meetingId = meetingId,
                            calendarHandoff = calendarHandoff,
                            transcriptSource = transcriptPage?.source,
                            durationMs = duration,
                            onAsk = {
                                sessionsViewModel.createSession(initialDraft = draft) { id ->
                                    if (navController.currentBackStackEntry === entry) {
                                        navController.navigate("chat/$id")
                                        sessionsViewModel.onSessionOpened(id)
                                    }
                                }
                            },
                            onDeleted = {
                                if (navController.currentBackStackEntry === entry) navController.popBackStack()
                            },
                        )
                    }
                    appPage(
                        route = Destination.DOCUMENT.route,
                        arguments = listOf(navArgument("documentId") { type = NavType.StringType }),
                    ) { entry ->
                        WorkspaceDocumentRoute(documentId = entry.arguments?.getString("documentId").orEmpty())
                    }
                    appPage(Destination.ASSISTANTS.route) {
                        val settingsViewModel: SettingsViewModel = hiltViewModel()
                        Column {
                            Column(Modifier.padding(dev.aiharness.core.ui.theme.Tokens.spaceLg)) {
                                DefaultAssistantHeader(settingsViewModel) { navController.navigate(it) }
                            }
                            AssistantsScreen(
                                onOpenAssistant = { id -> navController.navigate("assistant/$id") },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    appPage(
                        route = Destination.ASSISTANT_EDIT.route,
                        arguments = listOf(navArgument("assistantId") { type = NavType.StringType }),
                    ) { entry ->
                        AssistantEditorScreen(
                            assistantId = entry.arguments?.getString("assistantId").orEmpty(),
                            onSaved = { navController.popBackStack() },
                        )
                    }
                    appPage(Destination.SETTINGS.route) {
                        SettingsScreen(
                            onNavigate = { route -> navController.navigate(route) },
                            capabilities = capabilities,
                            viewModel = hiltViewModel(),
                        )
                    }
                    guardedSettingsPage(
                        navController, Destination.SETTINGS_CATEGORY,
                        arguments = listOf(navArgument("category") { type = NavType.StringType }),
                    ) { entry ->
                        SettingsCategoryScreen(
                            categoryId = entry.arguments?.getString("category"),
                            onNavigate = { route -> navController.navigate(route) },
                            capabilities = capabilities,
                        )
                    }
                    guardedSettingsPage(
                        navController, Destination.SETTINGS_CHOICE,
                        arguments = listOf(
                            navArgument("category") { type = NavType.StringType },
                            navArgument("key") { type = NavType.StringType },
                        ),
                    ) { entry ->
                        val choice = SettingsChoice.resolve(entry.arguments?.getString("category"), entry.arguments?.getString("key"))
                        if (choice != null) {
                            val parent = remember(entry) { navController.previousBackStackEntry }
                            val model: SettingsViewModel = hiltViewModel(parent ?: entry)
                            SettingsRowAppearance(choice.category) {
                                SettingsChoiceScreen(choice, model) { navController.popBackStack() }
                            }
                        }
                    }
                    appPage(Destination.OCR_REVIEW.route) {
                        dev.aiharness.ui.settings.OcrReviewScreen()
                    }
                    appPage(Destination.MODEL_DOWNLOADS.route) {
                        dev.aiharness.ui.settings.ModelDownloadsScreen(null, deviceSettingsViewModel(),
                            onLocalSettings = { navController.navigate("settings/local-models") })
                    }
                    appPage(
                        route = Destination.MODEL_DOWNLOADS.route + "/{target}",
                        arguments = listOf(navArgument("target") { type = NavType.StringType }),
                    ) { entry ->
                        dev.aiharness.ui.settings.ModelDownloadsScreen(entry.arguments?.getString("target"), deviceSettingsViewModel(),
                            onLocalSettings = { navController.navigate("settings/local-models") })
                    }
                    guardedSettingsPage(navController, Destination.DEVICE) {
                        DeviceScreen(
                            viewModel = deviceSettingsViewModel(),
                            onManageModels = { navController.navigate("settings/local-models") },
                        )
                    }
                    appPage(Destination.DEEPSEEK_TOOLS.route) {
                        DeepSeekToolsScreen()
                    }
                    guardedSettingsPage(navController, Destination.LAB) {
                        LabScreen()
                    }
                    guardedSettingsPage(navController, Destination.COMPONENT_GALLERY) {
                        dev.aiharness.core.ui.components.ComponentGallery(
                            windowInsets = WindowInsets(0),
                            contentWindowInsets = WindowInsets(0),
                        )
                    }
                }
            }
        }
        if (currentRoute != null && currentRoute != Destination.SESSIONS.route && currentRoute != Destination.CHAT.route &&
            drawerState.currentValue == DrawerValue.Closed && drawerState.targetValue == DrawerValue.Closed
        ) {
            petContent?.let { content ->
                Box(Modifier.align(Alignment.BottomEnd).safeDrawingPadding().padding(16.dp)) { content() }
            }
        }
        VisibleRunGlow(current, currentSessionId, taskActivity, glowSettings)
    }
}

private data class RunningChatChip(val id: String, val title: String, val awaitingApproval: Boolean)

@Composable
private fun RunningChatChips(activity: State<Map<String, ChatActivity>>, openChat: (String) -> Unit) {
    val chips by remember(activity) {
        derivedStateOf(structuralEqualityPolicy()) {
            activity.value.mapNotNull { (id, task) ->
                if (task.running) RunningChatChip(id, task.title, task.awaitingApproval) else null
            }
        }
    }
    if (chips.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
        chips.forEach { chip ->
            androidx.compose.material3.TextButton(onClick = { openChat(chip.id) }) {
                Text((if (chip.awaitingApproval) "待审批 · " else "运行中 · ") + chip.title.take(16))
            }
        }
    }
}

internal fun visibleChatActivity(
    current: Destination,
    sessionId: String?,
    activity: Map<String, ChatActivity>,
): ChatActivity? = if (current == Destination.CHAT && sessionId != null) activity[sessionId] else null

internal fun selectRunGlow(enabled: Boolean, chat: ChatActivity?, localTtsActive: Boolean): GlowState? {
    if (!enabled) return null
    return chat?.glowState() ?: if (localTtsActive) {
        GlowState(GlowEngine.LOCAL, GlowPhase.PREPARING, thin = true)
    } else null
}

@Composable
private fun VisibleRunGlow(
    current: Destination,
    sessionId: String?,
    activity: State<Map<String, ChatActivity>>,
    settings: State<AppSettings>,
) {
    if (!settings.value.runGlowEnabled) return
    val intensity = when (settings.value.runGlowIntensity) {
        "low" -> GlowIntensity.LOW
        "high" -> GlowIntensity.HIGH
        else -> GlowIntensity.MEDIUM
    }
    val ttsActive = LocalTtsActivity.active.collectAsStateWithLifecycle()
    // Drop the outgoing chat's cached exit animation on navigation. Non-chat pages share the TTS overlay.
    key(sessionId.takeIf { current == Destination.CHAT }) {
        val glow by remember(activity, current, sessionId, ttsActive) {
            derivedStateOf(structuralEqualityPolicy()) {
                selectRunGlow(true, visibleChatActivity(current, sessionId, activity.value), ttsActive.value)
            }
        }
        val errorCount by remember(activity, current, sessionId) {
            derivedStateOf(structuralEqualityPolicy()) {
                visibleChatActivity(current, sessionId, activity.value)?.error ?: 0L
            }
        }
        // On entering a chat or re-enabling glow, treat old failures as already seen.
        var seenError by remember { mutableLongStateOf(errorCount) }
        var flashing by remember { mutableStateOf(false) }
        LaunchedEffect(errorCount) {
            val failed = errorCount > seenError
            seenError = errorCount
            if (failed) {
                flashing = true
                delay(650) // G1 renders 400 ms of red plus 180 ms of fade.
            }
            flashing = false
        }
        // A second failure can restart the flash even if the previous timer hasn't elapsed.
        key(errorCount) {
            RunGlowOverlay(state = glow, error = flashing, intensity = intensity)
        }
    }
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.motionSpec(
    reducedMotion: Boolean,
    pop: Boolean,
    rtl: Boolean,
): NavSpec = destinationNavSpec(
    from = Destination.fromRoute(initialState.destination.route),
    to = Destination.fromRoute(targetState.destination.route) ?: Destination.SESSIONS,
    reducedMotion = reducedMotion,
    pop = pop,
    rtl = rtl,
)

@Composable
private fun WorkspaceFilesBrowser() {
    val context = LocalContext.current
    val scanDocument = rememberDocumentScanLauncher()
    var scanVersion by remember { mutableStateOf(0) }
    dev.aiharness.feature.workspace.FilesTab(
        onScan = { scanDocument { scanVersion++ } },
        scanVersion = scanVersion,
        root = remember(context) { java.io.File(context.filesDir, "agent-files").apply { mkdirs() } },
        fileProviderAuthority = context.packageName + ".files",
    )
}

private fun NavGraphBuilder.appPage(
    route: String,
    arguments: List<NamedNavArgument> = emptyList(),
    content: @Composable (NavBackStackEntry) -> Unit,
) {
    composable(route, arguments) { entry ->
        // 转场中两页会重叠：新页面的留白也要盖住下方的旧页面。
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            content(entry)
        }
    }
}

internal fun NavGraphBuilder.guardedSettingsPage(
    navController: NavHostController,
    destination: Destination,
    arguments: List<NamedNavArgument> = emptyList(),
    debug: Boolean = BuildConfig.DEBUG,
    content: @Composable (NavBackStackEntry) -> Unit,
) {
    appPage(destination.route, arguments) { entry ->
        val category = entry.arguments?.getString("category")
        val choice = entry.arguments?.getString("key")
        if (settingsRouteAvailable(destination, category, choice, debug)) {
            content(entry)
        } else {
            // A release update can restore a back stack saved by an older graph.
            val current by navController.currentBackStackEntryAsState()
            if (current === entry) {
                LaunchedEffect(entry) {
                    if (navController.currentBackStackEntry !== entry) return@LaunchedEffect
                    if (navController.previousBackStackEntry != null) {
                        navController.popBackStack()
                    } else {
                        navController.navigate(Destination.SETTINGS.route) {
                            popUpTo(entry.destination.id) { inclusive = true }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppTopBarMenu(
    onProviders: () -> Unit,
    onAssistants: () -> Unit,
    onSettings: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box {
        CircleIconButton(
            icon = AppIcons.MoreVert,
            contentDescription = stringResource(dev.aiharness.core.ui.R.string.common_more),
            onClick = { menuExpanded = true },
        )
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            PrimaryDestinations.forEach { destination ->
                DropdownMenuItem(
                    text = { Text(stringResource(destination.labelRes)) },
                    leadingIcon = {
                        Icon(
                            destination.icon,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        when (destination) {
                            Destination.PROVIDERS -> onProviders()
                            Destination.ASSISTANTS -> onAssistants()
                            Destination.SETTINGS -> onSettings()
                            else -> Unit
                        }
                    },
                )
                if (destination == Destination.ASSISTANTS) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CircleIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(40.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(21.dp))
        }
    }
}

private fun dictationDownloadRoute(model: DictationModelDownload): String = modelDownloadsRoute(when (model) {
    DictationModelDownload.QWEN_ASR -> ModelPack.ASR
    DictationModelDownload.STREAMING -> ModelPack.STREAMING
    DictationModelDownload.SENSEVOICE -> ModelPack.SENSEVOICE
    DictationModelDownload.VAD -> ModelPack.VAD
}.target)

/** The repository draft has been published before createSession calls the app host. */
internal fun SessionsUiState.pendingPromptForNewChat(
    sessionId: String,
    attachment: ChatAttachment?,
    autoSend: Boolean = true,
): PendingChatPrompt? = draftSnapshots[sessionId]
    ?.let { PendingChatPrompt.forNewChat(sessionId, it, attachment, autoSend) }

internal fun PendingChatPrompt.forSession(sessionId: String): PendingChatPrompt? = takeIf { this.sessionId == sessionId }
