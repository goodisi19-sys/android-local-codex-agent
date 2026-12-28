package io.localcodex.agent.ui

import io.localcodex.agent.accessibility.LaunchableApplication
import io.localcodex.agent.accessibility.ManualClickTarget

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration

/** Chat item supplied by the host. [fromUser] controls alignment and copy affordance. */
data class AgentChatMessage(
    val id: String,
    val text: String,
    val fromUser: Boolean,
    val timeLabel: String? = null,
    val taskId: String? = null,
)

enum class AgentRuntimeMode { Embedded, External }

enum class AgentPage { Chat, Tasks, TaskDetails, Models, GitHub, Workspace, Device, Logs, Settings }

data class AgentModelOption(val id: String, val label: String, val detail: String, val bytes: Long, val canLoad: Boolean, val source: String = "", val blockedReason: String? = null)
data class AgentModelRow(val name: String, val detail: String, val isSelected: Boolean = false)
data class AgentLogRow(val time: String, val level: String, val text: String)
data class AgentTaskRow(val id: String, val title: String, val detail: String, val state: String)
data class AgentWorkspaceFile(val path: String, val bytes: Long)
data class AgentGitHubRepo(val fullName: String, val detail: String)
data class AgentGitHubArtifact(val id: String, val name: String, val detail: String)
data class AgentGitHubRun(val id: String, val title: String, val status: String, val detail: String)
data class AgentGitHubJob(val id: String, val name: String, val status: String, val detail: String, val failedSteps: List<String>)
data class AgentConfirmation(val id: String, val title: String, val explanation: String, val confirmLabel: String = "Подтвердить") { override fun toString() = "AgentConfirmation([redacted])" }

/**
 * UI-only state. It deliberately presents exactly what the host supplies and makes no claims
 * about a connected model, provider, or device capability.
 */
data class AgentUiState(
    val page: AgentPage = AgentPage.Chat,
    val messages: List<AgentChatMessage> = emptyList(),
    val draft: String = "",
    val copiedMessageId:String? = null,
    val busy: Boolean = false,
    val paused: Boolean = false,
    val pauseAvailable: Boolean = false,
    val activeTaskTitle: String? = null,
    val models: List<AgentModelRow> = emptyList(),
    val logs: List<AgentLogRow> = emptyList(),
    val verifiedReceiptRows: List<AgentLogRow> = emptyList(),
    val tasks: List<AgentTaskRow> = emptyList(),
    val selectedTask: AgentTaskRow? = null,
    val confirmation: AgentConfirmation? = null,
    val darkTheme: Boolean = true,
    val compactBubbles: Boolean = false,
    val endpoint: String = "http://127.0.0.1:8080",
    val modelId: String = "",
    val backendStatus: String = "Локальный сервер не проверен",
    val testingApi: Boolean = false,
    val runtimeMode: AgentRuntimeMode = AgentRuntimeMode.Embedded,
    val embeddedStatus: String = "Встроенная модель не проверена",
    val embeddedInstalled: Boolean = false,
    val embeddedReady: Boolean = false,
    val portableCpuReady: Boolean = false,
    val embeddedLoading: Boolean = false,
    val downloadingModel: Boolean = false,
    val modelDownloadedBytes: Long = 0L,
    val modelTotalBytes: Long = 1117320736L,
    val embeddedModelId: String = "qwen2.5-1.5b-instruct-q4_k_m",
    val modelOptions: List<AgentModelOption> = emptyList(),
    val embeddedBackend: String = "CPU",
    val benchmarking: Boolean = false,
    val hardwareProbing:Boolean=false,
    val autoRouting: Boolean = false,
    val omniProbeStatus: String = "Отдельный runtime Omni не проверен",
    val omniProven: Boolean = false,
    val omni2bVerified: Boolean = false,
    val omniProbing: Boolean = false,
    val routingStatus: String = "Автовыбор использует только установленные профили, прошедшие реальные тесты.",
    val benchmarkSummary: String? = null,
    val githubBusy: Boolean = false,
    val githubSnapshotActive:Boolean=false,
    val githubAgentEnabled: Boolean = false,
    val githubTokenStored: Boolean = false,
    val githubLogin: String? = null,
    val githubStatus: String = "GitHub не проверен",
    val githubOverview: String? = null,
    val githubExactBuild: String? = null,
    val githubRepos: List<AgentGitHubRepo> = emptyList(),
    val githubSelectedRepo: String? = null,
    val githubRuns: List<AgentGitHubRun> = emptyList(),
    val githubFilePath: String = "",
    val githubFileText: String? = null,
    val githubBaseBranch: String = "",
    val githubDevBranch: String = "",
    val githubEditPath: String = "",
    val githubOldContent: String? = null,
    val githubNewContent: String = "",
    val githubCommitMessage: String = "",
    val githubWorkflow: String = "",
    val githubDispatchRef: String = "",
    val githubArtifacts: List<AgentGitHubArtifact> = emptyList(),
    val githubSelectedRunId: String? = null,
    val githubJobs: List<AgentGitHubJob> = emptyList(),
    val githubJobsStatus: String? = null,
    val githubJobLog: String? = null,
    val githubJobLogId: String? = null,
    val githubWriteStatus: String? = null,
    val deviceDetails: List<String> = emptyList(),
    val screenStatus: String = "Предпросмотр не подготовлен",
    val screenPackage: String = "",
    val screenApps: List<LaunchableApplication> = emptyList(),
    val screenAppsBusy: Boolean = false,
    val screenSelectedApp: LaunchableApplication? = null,
    val screenPreview: String? = null,
    val screenReviewId: String? = null,
    val screenClickTargets: List<ManualClickTarget> = emptyList(),
    val workspaceFiles: List<AgentWorkspaceFile> = emptyList(),
    val workspaceSelectedPath: String? = null,
    val workspacePreview: String? = null,
    val workspaceStatus: String = "Рабочая папка не проверена",
)

/** All effects leave through callbacks so the screen can be connected to any real backend. */
data class AgentScreenActions(
    val onPageChange: (AgentPage) -> Unit = {},
    val onDraftChange: (String) -> Unit = {},
    val onVoiceInput: () -> Unit = {},
    val onSend: (String) -> Unit = {},
    val onStop: () -> Unit = {},
    val onPauseResume: () -> Unit = {},
    val onConfirm: (String) -> Unit = {},
    val onReject: (String) -> Unit = {},
    val onThemeChange: (Boolean) -> Unit = {},
    val onCompactChange: (Boolean) -> Unit = {},
    val onCopy: (AgentChatMessage) -> Unit = {},
    val onTaskOpen: (AgentTaskRow) -> Unit = {},
    val onModelSelect: (AgentModelRow) -> Unit = {},
    val onEndpointChange: (String) -> Unit = {},
    val onModelIdChange: (String) -> Unit = {},
    val onTestApi: () -> Unit = {},
    val onRuntimeModeChange: (AgentRuntimeMode) -> Unit = {},
    val onDownloadModel: () -> Unit = {},
    val onRemoveModel: () -> Unit = {},
    val onCancelDownload: () -> Unit = {},
    val onLoadEmbeddedModel: () -> Unit = {},
    val onEmbeddedModelChange: (String) -> Unit = {},
    val onEmbeddedBackendChange: (String) -> Unit = {},
    val onBenchmarkEmbedded: () -> Unit = {},
    val onAutoRoutingChange: (Boolean) -> Unit = {},
    val onProbeOmni: () -> Unit = {},
    val onHardwareProbe: () -> Unit = {},
    val onCancelHardwareProbe: () -> Unit = {},
    val onLoadOmni: () -> Unit = {},
    val onTestOmni: () -> Unit = {},
    val onClearChat: () -> Unit = {},
    val onGitHubAgentEnabled: (Boolean) -> Unit = {},
    val onGitHubConnect: (String) -> Unit = {},
    val onGitHubTest: () -> Unit = {},
    val onGitHubDisconnect: () -> Unit = {},
    val onGitHubSelectRepo: (AgentGitHubRepo) -> Unit = {},
    val onGitHubRefreshRuns: () -> Unit = {},
    val onGitHubOverview: () -> Unit = {},
    val onGitHubExactBuild: () -> Unit = {},
    val onGitHubAbandonObservation: () -> Unit = {},
    val onGitHubFilePathChange: (String) -> Unit = {},
    val onGitHubReadFile: () -> Unit = {},
    val onGitHubBaseBranchChange: (String) -> Unit = {},
    val onGitHubDevBranchChange: (String) -> Unit = {},
    val onGitHubEditPathChange: (String) -> Unit = {},
    val onGitHubNewContentChange: (String) -> Unit = {},
    val onGitHubCommitMessageChange: (String) -> Unit = {},
    val onGitHubWorkflowChange: (String) -> Unit = {},
    val onGitHubDispatchRefChange: (String) -> Unit = {},
    val onGitHubPrepareBranch: () -> Unit = {},
    val onGitHubLoadEditFile: () -> Unit = {},
    val onGitHubPrepareCommit: () -> Unit = {},
    val onGitHubPrepareDispatch: () -> Unit = {},
    val onGitHubPrepareDurableDispatch: () -> Unit = {},
    val onGitHubPrepareSnapshot: (Boolean) -> Unit = {},
    val onGitHubCancelSnapshot: () -> Unit = {},
    val onGitHubSelectRun: (AgentGitHubRun) -> Unit = {},
    val onGitHubDownloadArtifact: (AgentGitHubArtifact) -> Unit = {},
    val onGitHubJobLog: (AgentGitHubJob) -> Unit = {},
    val onGitHubClearJobLog: () -> Unit = {},
    val onOpenAccessibilitySettings: () -> Unit = {},
    val onScreenAppsRefresh: () -> Unit = {},
    val onScreenAppSelect: (LaunchableApplication) -> Unit = {},
    val onOpenSelectedApp: () -> Unit = {},
    val onPrepareScreenPreview: () -> Unit = {},
    val onConsumeScreenPreview: () -> Unit = {},
    val onArmScreenClick: (ManualClickTarget) -> Unit = {},
    val onCheckScreenClick: () -> Unit = {},
    val onClearScreenPreview: () -> Unit = {},
    val onImportWorkspaceFile: () -> Unit = {},
    val onWorkspaceFileSelect: (AgentWorkspaceFile) -> Unit = {},
    val onExportWorkspaceFile: () -> Unit = {},
    val onRefreshWorkspace: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentScreen(state: AgentUiState, actions: AgentScreenActions = AgentScreenActions(), modifier: Modifier = Modifier) {
    var menuOpen by remember { mutableStateOf(false) }
    val chatListState = rememberLazyListState()
    val chatScope = rememberCoroutineScope()
    var followLatest by remember { mutableStateOf(true) }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Local Codex", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(pageTitle(state.page), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = {
                    Box {
                        TextButton(onClick = { menuOpen = true }, modifier = Modifier.padding(start = 4.dp).testTag("main_menu").semantics { contentDescription = "Открыть меню" }) {
                            Text("☰", style = MaterialTheme.typography.titleLarge)
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            AgentPage.entries.filter { it != AgentPage.TaskDetails }.forEach { page ->
                                DropdownMenuItem(
                                    text = { Text(pageTitle(page)) },
                                    leadingIcon = { Text(pageGlyph(page)) },
                                    onClick = { menuOpen = false; actions.onPageChange(page) },
                                )
                            }
                        }
                    }
                },
                actions = {
                    if (state.page == AgentPage.Chat && !followLatest && chatListState.canScrollForward && state.messages.isNotEmpty()) {
                        androidx.compose.material3.IconButton(
                            onClick = {
                                followLatest = true
                                chatScope.launch { chatListState.scrollToItem(state.messages.size) }
                            },
                            modifier = Modifier.semantics { contentDescription = "Перейти к последнему сообщению" }
                        ) { Text("↓", style = MaterialTheme.typography.titleLarge) }
                    }
                    if (state.busy && state.page != AgentPage.Chat) {
                        TextButton(onClick = actions.onPauseResume, enabled = state.pauseAvailable) { Text(if (state.paused) "Продолжить" else "Пауза") }
                        TextButton(onClick = actions.onStop) { Text("Стоп") }
                    }
                },
            )
        },
    ) { scaffoldPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding).consumeWindowInsets(scaffoldPadding).imePadding(),
        ) {
            when (state.page) {
                AgentPage.Chat -> ChatPage(state, actions, chatListState, followLatest) { followLatest = it }
                AgentPage.Tasks -> TasksPage(state.tasks, actions)
                AgentPage.TaskDetails -> TaskDetailsPage(state.tasks.firstOrNull { it.id == state.selectedTask?.id }, actions)
                AgentPage.Models -> ModelsPage(state, actions)
                AgentPage.GitHub -> GitHubPage(state, actions)
                AgentPage.Device -> DevicePage(state, actions)
                AgentPage.Workspace -> WorkspacePage(state, actions)
                AgentPage.Logs -> LogsPage(state.logs,state.verifiedReceiptRows)
                AgentPage.Settings -> SettingsPage(state, actions)
            }
        }
        state.confirmation?.let { confirmation ->
            key(confirmation.id) {
            AlertDialog(
                onDismissRequest = { actions.onReject(confirmation.id) },
                title = { Text(confirmation.title) },
                text = {
                    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
                    Column {
                        Text("Проверьте полный текст действия перед подтверждением. При необходимости прокрутите до конца.", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        val reviewScroll = rememberScrollState()
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(confirmation.explanation, modifier = Modifier.fillMaxWidth().heightIn(max = screenHeight * .42f).verticalScroll(reviewScroll))
                        }
                        if (reviewScroll.canScrollForward) Text("↓ Прокрутите для просмотра оставшегося текста", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                },
                confirmButton = { Button(onClick = { actions.onConfirm(confirmation.id) }, modifier = Modifier.testTag("confirm_action")) { Text(confirmation.confirmLabel) } },
                dismissButton = { TextButton(onClick = { actions.onReject(confirmation.id) }) { Text("Отмена") } },
            )
            }
        }
    }
}

@Composable
private fun ColumnScope.ChatPage(
    state: AgentUiState, actions: AgentScreenActions, listState: LazyListState,
    followLatest: Boolean, onFollowLatestChange: (Boolean) -> Unit
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val canSend = state.draft.isNotBlank() && !state.busy && !state.embeddedLoading && !state.testingApi && !state.githubBusy && !state.benchmarking && state.confirmation == null
    val sendDraft = {
        if (canSend) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
            onFollowLatestChange(true)
            actions.onSend(state.draft)
        }
    }
    if (state.busy) {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(if (state.paused) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(state.activeTaskTitle ?: if (state.paused) "Задача приостановлена" else "Задача выполняется", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = actions.onPauseResume, enabled = state.pauseAvailable) { Text(if (state.paused) "Продолжить" else "Пауза") }
                TextButton(onClick = actions.onStop) { Text("Остановить") }
            }
        }
    }
    val viewportHeight by remember(listState) { derivedStateOf { listState.layoutInfo.viewportSize.height } }
    // Only user scrolling changes follow mode. New replies do not interrupt reading old messages.
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { event ->
            if (event is DragInteraction.Start) onFollowLatestChange(false)
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }.collect { (scrolling, canForward) ->
            if (!scrolling && !canForward) onFollowLatestChange(true)
        }
    }
    // Re-anchor on every actual message change AND viewport change, including the IME,
    // busy row and confirmation return; no jump overlay modifies the viewport.
    LaunchedEffect(state.messages.lastOrNull()?.id, state.messages.lastOrNull()?.text, viewportHeight, state.busy, state.confirmation?.id, followLatest) {
        if (state.messages.isNotEmpty() && followLatest) {
            listState.requestScrollToItem(state.messages.size)
        }
    }
    Box(Modifier.weight(1f).fillMaxWidth()) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().testTag("chat_messages"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (state.compactBubbles) 7.dp else 12.dp),
    ) {
        if (state.messages.isEmpty()) {
            item {
                Column(Modifier.fillMaxWidth().padding(top = 42.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(58.dp)) {
                        Box(contentAlignment = Alignment.Center) { Text("L", color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) }
                    }
                    Spacer(Modifier.height(16.dp))
                    Text("Чем займёмся?", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text("Напишите задачу или вопрос", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        items(state.messages, key = { it.id }) { message ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.fromUser) Arrangement.End else Arrangement.Start) {
                Card(
                    modifier = Modifier.fillMaxWidth(if (message.fromUser) .88f else .97f).testTag("chat_bubble"),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = if (message.fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                        Text(message.text, style = MaterialTheme.typography.bodyLarge, color = if (message.fromUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!message.fromUser || message.timeLabel != null) {
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                message.timeLabel?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                Spacer(Modifier.weight(1f))
                                if (!message.fromUser) TextButton(onClick = { actions.onCopy(message) }, modifier=Modifier.testTag("copy_answer").semantics{contentDescription="Копировать ответ"}) { Text(if(state.copiedMessageId==message.id) "Скопировано" else "Копировать") }
                            }
                        }
                    }
                }
            }
        }
        if(state.messages.isNotEmpty()) item(key = "chat-tail") { Spacer(Modifier.height(2.dp)) }
    }
    }
    Divider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp).testTag("chat_composer"),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = state.draft,
            onValueChange = actions.onDraftChange,
            modifier = Modifier.weight(1f).testTag("chat_input"),
            placeholder = { Text("Сообщение…") },
            shape = RoundedCornerShape(22.dp),
            maxLines = 4,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { sendDraft() }),
        )
        androidx.compose.material3.IconButton(
            onClick = actions.onVoiceInput,
            enabled = !state.busy && !state.embeddedLoading && !state.omniProbing,
            modifier = Modifier.padding(bottom = 5.dp).size(48.dp).semantics { contentDescription = "Голосовой ввод" }
        ) { Text("🎙", style = MaterialTheme.typography.titleLarge) }
        Button(
            onClick = sendDraft,
            enabled = canSend,
            modifier = Modifier.padding(bottom = 4.dp).height(52.dp).testTag("chat_send").semantics { contentDescription = "Отправить сообщение" },
            shape = CircleShape,
        ) { Text("➤", style = MaterialTheme.typography.titleMedium) }
    }
}

@Composable
private fun TasksPage(tasks: List<AgentTaskRow>, actions: AgentScreenActions) {
    if (tasks.isEmpty()) EmptyPage("Задач пока нет", "Запущенные задачи и их состояние появятся здесь.")
    else LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(tasks, key = { it.id }) { task ->
            Card(onClick = { actions.onTaskOpen(task) }, modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) { Text(task.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f)); StatePill(task.state) }
                    Spacer(Modifier.height(6.dp)); Text(task.detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun TaskDetailsPage(task: AgentTaskRow?, actions: AgentScreenActions) {
    if (task == null) {
        EmptyPage("Задача не выбрана", "Откройте задачу из списка, чтобы увидеть подробности.")
        return
    }
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = { actions.onPageChange(AgentPage.Tasks) }) { Text("← Все задачи") }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(task.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    StatePill(task.state)
                }
                Text("ID: ${task.id}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Divider()
                Text(task.detail, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun ModelsPage(state: AgentUiState, actions: AgentScreenActions) {
    val clipboard = LocalClipboardManager.current
    val selectedOption = state.modelOptions.firstOrNull { it.id == state.embeddedModelId }
    val portableQwen = selectedOption?.id == "qwen3-4b-instruct-2507-q3_k_s"
    val omni2b = selectedOption?.id == "minicpm5-2b-q4_k_m"
    val omniLco = selectedOption?.id == "minicpm5-15b-a2.5b-q3-gud-lco"
    val canExperiment = state.runtimeMode == AgentRuntimeMode.Embedded && !state.busy && !state.downloadingModel && !state.embeddedLoading && !state.benchmarking && !state.omniProbing && !state.testingApi && !state.githubBusy && state.confirmation==null
    var omniReview by remember { mutableStateOf<AgentModelOption?>(null) }
    omniReview?.let { option ->
        AlertDialog(
            onDismissRequest = { omniReview = null },
            title = { Text("Экспериментальная загрузка LCO") },
            text = { Text("Модель ${option.label} использует около %.2f ГБ только для файла весов. Запуск на CPU может потребовать значительный объём памяти и вызвать завершение приложения Android. Результат проверки 2B не доказывает совместимость LCO. Продолжить только после проверки доступной памяти вычислительным ядром?".format(option.bytes / 1e9)) },
            confirmButton = { Button(onClick = { omniReview = null; if (selectedOption == option && canExperiment && state.omniProven && state.omni2bVerified && state.embeddedInstalled) actions.onLoadOmni() }, enabled = selectedOption == option && canExperiment && state.omniProven && state.omni2bVerified && state.embeddedInstalled) { Text("Начать эксперимент") } },
            dismissButton = { TextButton(onClick = { omniReview = null }) { Text("Отмена") } }
        )
    }
    var downloadReview by remember { mutableStateOf<AgentModelOption?>(null) }
    var removeReview by remember { mutableStateOf<AgentModelOption?>(null) }
    removeReview?.let { option -> AlertDialog(onDismissRequest={removeReview=null},title={Text("Удалить скачанные веса?")},text={Text("Будут удалены только файлы ${option.label}, их можно скачать повторно.")},confirmButton={TextButton(onClick={ removeReview=null; if(selectedOption==option && !state.busy && !state.downloadingModel && !state.embeddedLoading && !state.benchmarking && !state.omniProbing) actions.onRemoveModel() }){Text("Удалить")}},dismissButton={TextButton(onClick={removeReview=null}){Text("Отмена")}}) }
    downloadReview?.let { option ->
        AlertDialog(
            onDismissRequest = { downloadReview = null },
            title = { Text("Скачать экспериментальные веса?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(option.label, fontWeight = FontWeight.SemiBold)
                    Text("Размер файла: %.2f ГБ (%s байт). Потребуется соответствующее свободное место и интернет-трафик.".format(option.bytes / 1_000_000_000.0, option.bytes))
                    Text(if(option.id=="qwen3-0.6b-q4_0-npu-probe") "Только аппаратная диагностика CPU/NPU; не используется для работы агента." else "Обычный запуск этой модели в текущем приложении недоступен.")
                    option.blockedReason?.let { Text(it) }
                    if (option.source.isNotBlank()) Text(option.source, modifier = Modifier.heightIn(max = 100.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.labelSmall)
                }
            },
            confirmButton = {
                Button(onClick = {
                    downloadReview = null
                    if (selectedOption == option && !state.busy && !state.downloadingModel && !state.embeddedLoading && !state.benchmarking && !state.omniProbing) actions.onDownloadModel()
                }, enabled = selectedOption == option && !state.busy && !state.downloadingModel && !state.embeddedLoading && !state.benchmarking && !state.omniProbing) { Text("Скачать") }
            },
            dismissButton = { TextButton(onClick = { downloadReview = null }) { Text("Отмена") } }
        )
    }
    LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Способ запуска", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            val canChange = !state.busy && !state.embeddedLoading && !state.downloadingModel && !state.benchmarking && !state.omniProbing
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = state.runtimeMode == AgentRuntimeMode.Embedded, enabled = canChange, onClick = { actions.onRuntimeModeChange(AgentRuntimeMode.Embedded) })
                Column { Text("Встроенная модель", style = MaterialTheme.typography.titleMedium); Text("Запуск на устройстве", style = MaterialTheme.typography.bodySmall) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = state.runtimeMode == AgentRuntimeMode.External, modifier = Modifier.testTag("external_runtime"), enabled = canChange, onClick = { actions.onRuntimeModeChange(AgentRuntimeMode.External) })
                Column { Text("Внешний локальный API", style = MaterialTheme.typography.titleMedium); Text("localhost · параметры в настройках", style = MaterialTheme.typography.bodySmall) }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Автовыбор по измерениям", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("Только установленные профили с пройденными реальными тестами", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = state.autoRouting, onCheckedChange = actions.onAutoRoutingChange, enabled = !state.busy && !state.embeddedLoading && !state.downloadingModel && !state.benchmarking && !state.omniProbing)
                    }
                    Text(state.routingStatus, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Локальная модель", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    val selectable = !state.busy && !state.downloadingModel && !state.embeddedLoading && !state.benchmarking && !state.omniProbing && !state.testingApi && !state.githubBusy && state.confirmation==null
                    Text("Веса не входят в APK и скачиваются отдельно по выбранной ссылке.", style = MaterialTheme.typography.bodySmall)
                    if (state.modelOptions.isEmpty()) Text("Каталог моделей не получен.")
                    state.modelOptions.forEach { option ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = state.embeddedModelId == option.id, enabled = selectable, onClick = { actions.onEmbeddedModelChange(option.id) })
                            Column(Modifier.weight(1f)) {
                                Text(option.label, fontWeight = FontWeight.SemiBold)
                                Text("%.2f ГБ · %s".format(option.bytes / 1_000_000_000.0, option.detail), style = MaterialTheme.typography.bodySmall)
                                if (!option.canLoad) {
                                    StatePill(if(option.id=="qwen3-0.6b-q4_0-npu-probe") "Диагностическая · не для чата" else "Экспериментальная · только скачивание")
                                    option.blockedReason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                        }
                    }
                    selectedOption?.takeIf { it.source.isNotBlank() }?.let { option ->
                        Text("Открытый источник", style = MaterialTheme.typography.labelMedium)
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(option.source, style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(onClick = { clipboard.setText(AnnotatedString(option.source)) }) { Text("Копировать ссылку") }
                    }
                    if (selectedOption?.canLoad == true) {
                        Text("Запрошенный backend", style = MaterialTheme.typography.titleSmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            listOf("CPU", "GPU").forEach { engine ->
                                RadioButton(selected = state.embeddedBackend.equals(engine, ignoreCase = true), enabled = selectable, onClick = { actions.onEmbeddedBackendChange(engine) })
                                Text(engine)
                            }
                        }
                        Text("Выбор GPU — запрос, а не подтверждение аппаратного ускорения.", style = MaterialTheme.typography.bodySmall)
                    } else if (omni2b) {
                        Text("Эксперимент Omni работает только на CPU.", style = MaterialTheme.typography.bodySmall)
                    } else if (selectedOption?.id == "qwen3-0.6b-q4_0-npu-probe") {
                        Text("CPU и NPU сравниваются отдельным диагностическим тестом.", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(state.embeddedStatus, style = MaterialTheme.typography.bodyMedium)
                    if (state.downloadingModel) {
                        val total = state.modelTotalBytes
                        val done = state.modelDownloadedBytes.coerceAtLeast(0L)
                        if (total > 0) {
                            LinearProgressIndicator(progress = { (done.toDouble() / total).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                            Text("%.1f / %.1f МБ".format(done / 1_000_000.0, total / 1_000_000.0), style = MaterialTheme.typography.labelMedium)
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        OutlinedButton(onClick = actions.onCancelDownload) { Text("Отменить загрузку") }
                    } else if (state.embeddedLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else if (!state.embeddedInstalled) {
                        Button(
                            onClick = { selectedOption?.let { option -> if (option.canLoad) actions.onDownloadModel() else downloadReview = option } },
                            enabled = selectable && selectedOption != null && selectedOption.bytes > 0L && selectedOption.source.isNotBlank()
                        ) { Text(if(state.modelDownloadedBytes>0) "Продолжить загрузку" else "Скачать модель (%.2f ГБ)".format((selectedOption?.bytes ?: 0L) / 1_000_000_000.0)) }
                        Text("Открытый источник · докачка · проверка SHA-256.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick={ removeReview=selectedOption },enabled=selectable && selectedOption!=null) { Text("Очистить файлы модели") }
                    } else {
                        if (selectedOption?.canLoad == true) {
                            if (state.embeddedReady) StatePill(if (state.portableCpuReady) "Совместимый CPU · модель загружена" else "Выбранная модель готова к работе")
                            else {
                                Button(onClick = actions.onLoadEmbeddedModel, enabled = selectable && state.runtimeMode == AgentRuntimeMode.Embedded) { Text("Загрузить в память") }
                                if (portableQwen) {
                                    OutlinedButton(onClick = actions.onLoadOmni, enabled = canExperiment) { Text("Загрузить совместимый CPU") }
                                    Text("Отдельный совместимый CPU-runtime использует те же веса, без GenieX GPU/NPU.", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        } else if(selectedOption?.id=="qwen3-0.6b-q4_0-npu-probe") {
                            StatePill("Модель только для аппаратной проверки")
                            Button(onClick=actions.onHardwareProbe, enabled=selectable && state.runtimeMode==AgentRuntimeMode.Embedded) {Text("Сравнить CPU и NPU")}
                            Text("Тест не меняет основную модель и не используется автовыбором. Запуск NPU — эксперимент, а не доказанное ускорение.",style=MaterialTheme.typography.bodySmall)
                        } else {
                            StatePill(if ((omni2b || omniLco) && state.embeddedReady) "Omni · модель загружена" else if (omni2b) "Файл подтверждён · эксперимент ниже" else "Файл загружен · запуск недоступен")
                        }
                        OutlinedButton(onClick={ removeReview=selectedOption },enabled=selectable && selectedOption!=null) { Text("Удалить скачанную модель") }
                    }
                    if(state.hardwareProbing) {
                        LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                        OutlinedButton(onClick=actions.onCancelHardwareProbe){Text("Остановить аппаратную пробу")}
                    }
                    if (omni2b) {
                        Divider()
                        Text("Отдельный эксперимент llama.cpp-omni · CPU", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("Проверка runtime без весов не подтверждает инференс. Штатный GenieX для этой модели остаётся недоступным.", style = MaterialTheme.typography.bodySmall)
                        Text(state.omniProbeStatus, style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = actions.onProbeOmni, enabled = canExperiment && !state.embeddedReady) { Text(if (state.omniProbing) "Проверка…" else "Проверить runtime без модели") }
                        if (state.omniProbing) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Button(
                            onClick = { if (omniLco) omniReview = selectedOption else actions.onLoadOmni() },
                            enabled = canExperiment && !state.embeddedReady && state.omniProven && state.embeddedInstalled && (!omniLco || state.omni2bVerified)
                        ) { Text("Экспериментальная загрузка в память") }
                        if (omniLco && !state.omni2bVerified && !state.embeddedReady) Text("Сначала требуется подтверждённый физический тест инференса MiniCPM5 2B.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = actions.onTestOmni, enabled = canExperiment && state.omniProven && state.embeddedInstalled && state.embeddedReady) { Text("Проверить фактический инференс") }
                    }
                    if (portableQwen && state.portableCpuReady && state.embeddedReady) {
                        Text(state.omniProbeStatus, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = actions.onTestOmni, enabled = canExperiment) { Text("Проверить фактический CPU-инференс") }
                    }
                    OutlinedButton(onClick = actions.onBenchmarkEmbedded, enabled = selectedOption?.canLoad == true && state.embeddedReady && !state.portableCpuReady && selectable && state.runtimeMode == AgentRuntimeMode.Embedded) {
                        Text(if (state.benchmarking) "Измерение…" else "Проверить скорость и качество")
                    }
                    if (state.benchmarking) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    state.benchmarkSummary?.let { result -> Text(result, style = MaterialTheme.typography.bodySmall); TextButton(onClick={ clipboard.setText(AnnotatedString(result)) }) { Text("Копировать результаты") } }
                }
            }
        }
        item {
            Text("Внешний локальный API", style = MaterialTheme.typography.titleMedium)
            Text(state.backendStatus, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { actions.onPageChange(AgentPage.Settings) }) { Text("Настройки сервера") }
        }
        items(state.models, key = { it.name }) { model ->
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(model.name, style = MaterialTheme.typography.titleMedium); Spacer(Modifier.height(3.dp)); Text(model.detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                    if (model.isSelected) StatePill("Выбрана") else TextButton(onClick = { actions.onModelSelect(model) }) { Text("Выбрать") }
                }
            }
        }
    }
}

@Composable
private fun LogsPage(logs: List<AgentLogRow>, receipts: List<AgentLogRow>) {
    if (logs.isEmpty() && receipts.isEmpty()) EmptyPage("Журнал пуст", "Здесь будут отображаться реальные события приложения.")
    else LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if(receipts.isNotEmpty()) {
            item { Text("Сохранённые подтверждённые действия", style=MaterialTheme.typography.titleMedium) }
            items(receipts.asReversed()) { row ->
                Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) { Text(row.time,style=MaterialTheme.typography.labelSmall); Text(row.text,style=MaterialTheme.typography.bodyMedium) } }
            }
        }
        if(logs.isNotEmpty()) item { Text("События текущего запуска",style=MaterialTheme.typography.titleMedium) }
        items(logs) { row ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row { Text(row.time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.width(8.dp)); Text(row.level, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.height(4.dp)); Text(row.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}


@Composable
private fun GitHubPage(state: AgentUiState, actions: AgentScreenActions) {
    // Deliberately non-saveable and local to this screen; never part of state, logs, or messages.
    var tokenDraft by remember { mutableStateOf("") }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Подключение GitHub", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(state.githubStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
            state.githubLogin?.let { login -> Text("Пользователь: $login", style = MaterialTheme.typography.titleMedium) }
            if (!state.githubTokenStored) {
                Spacer(Modifier.height(12.dp))
                Text("Для чтения репозиториев и Actions используйте токен с минимальными правами: только чтение.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = tokenDraft, onValueChange = { tokenDraft = it },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Персональный токен доступа") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    enabled = !state.githubBusy,
                )
                Button(
                    onClick = {
                        // Clear before handing the credential to the host, even if connection fails.
                        val credential = tokenDraft
                        tokenDraft = ""
                        actions.onGitHubConnect(credential)
                    },
                    enabled = tokenDraft.isNotBlank() && !state.githubBusy
                ) { Text("Подключить") }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = actions.onGitHubTest, enabled = !state.githubBusy) { Text("Проверить") }
                    OutlinedButton(onClick = { tokenDraft = ""; actions.onGitHubDisconnect() }, enabled = !state.githubBusy) { Text("Отключить") }
                }
            }
            if (state.githubBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        item {
            Text("Репозитории", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (state.githubRepos.isEmpty()) Text("Нет полученных данных о репозиториях")
        }
        items(state.githubRepos, key = { it.fullName }) { repo ->
            Card(onClick = { actions.onGitHubSelectRepo(repo) }, enabled = !state.githubBusy, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(repo.fullName, style = MaterialTheme.typography.titleSmall)
                        if (repo.detail.isNotBlank()) Text(repo.detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.githubSelectedRepo == repo.fullName) StatePill("Выбран")
                }
            }
        }
        if (state.githubSelectedRepo != null) {
            item {
                Divider()
                Text("Actions · ${state.githubSelectedRepo}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = actions.onGitHubRefreshRuns, enabled = !state.githubBusy) { Text("Обновить запуски") }
                TextButton(onClick=actions.onGitHubOverview, enabled=!state.githubBusy && !state.busy && state.confirmation==null && state.githubDevBranch.isNotBlank() && state.githubDevBranch.lowercase() !in setOf("main","master")) { Text("Задачи, PR и изменения ветки") }
                state.githubOverview?.let { overview ->
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(overview, style=MaterialTheme.typography.bodySmall)
                    }
                }
                if (state.githubRuns.isEmpty()) Text("Нет полученных данных о запусках")
            }
            items(state.githubRuns, key = { it.id }) { run ->
                Card(onClick = { actions.onGitHubSelectRun(run) }, enabled = !state.githubBusy, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (state.githubSelectedRunId == run.id) StatePill("Выбран")
                        Text(run.title, fontWeight = FontWeight.SemiBold)
                        Text(run.status, style = MaterialTheme.typography.labelMedium)
                        Text(run.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if(state.githubSelectedRunId != null) {
                item {
                    Text("Диагностика выбранного запуска", fontWeight = FontWeight.SemiBold)
                    state.githubJobsStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                items(state.githubJobs, key = { "job-${it.id}" }) { job ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(job.name, fontWeight = FontWeight.SemiBold)
                            Text("${job.status} · ${job.detail}", style = MaterialTheme.typography.labelMedium)
                            job.failedSteps.forEach { step -> Text("Ошибка: $step", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                            TextButton(onClick = { actions.onGitHubJobLog(job) }, enabled = !state.githubBusy && !state.busy && state.confirmation == null) { Text("Показать хвост лога") }
                        }
                    }
                }
                state.githubJobLog?.let { log ->
                    item {
                        Text("Локальный предпросмотр лога №${state.githubJobLogId.orEmpty()}", fontWeight = FontWeight.SemiBold)
                        Text("В логе могут остаться секреты нестандартного формата. Он не передаётся модели и не сохраняется в истории.", style = MaterialTheme.typography.bodySmall)
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Text(log, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall) }
                        }
                        TextButton(onClick = actions.onGitHubClearJobLog) { Text("Скрыть и очистить") }
                    }
                }
            }
            item {
                Text("Артефакты выбранного запуска", fontWeight = FontWeight.SemiBold)
                if (state.githubArtifacts.isEmpty()) Text("Нет полученных артефактов")
            }
            items(state.githubArtifacts, key = { it.id }) { artifact ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(artifact.name); Text(artifact.detail, style = MaterialTheme.typography.bodySmall) }
                    TextButton(onClick = { actions.onGitHubDownloadArtifact(artifact) }, enabled = !state.githubBusy) { Text("Скачать") }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Доступ агента к выбранной ветке")
                        Text("${state.githubSelectedRepo} · ${state.githubDevBranch.ifBlank { "не выбрана" }}", style=MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = state.githubAgentEnabled, onCheckedChange=actions.onGitHubAgentEnabled, enabled=!state.githubBusy && !state.busy && state.githubLogin != null && state.githubDevBranch.isNotBlank() && state.githubDevBranch != state.githubBaseBranch && state.githubDevBranch.lowercase() !in setOf("main","master"))
                }
                Text("Модель может читать указанный репозиторий и предложить коммит. Любой сетевой запрос записи требует отдельного подтверждения.", style=MaterialTheme.typography.bodySmall)
                GitHubManualEditor(state, actions)
                OutlinedButton(onClick=actions.onGitHubExactBuild,enabled=!state.githubBusy && !state.busy && state.confirmation==null &&
                    state.githubDevBranch.isNotBlank() && state.githubDevBranch.lowercase() !in setOf("main","master") &&
                    state.githubWorkflow.trim().matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.ya?ml"))) { Text("Проверить push-сборку текущего SHA") }
                TextButton(onClick=actions.onGitHubAbandonObservation,enabled=!state.githubBusy && !state.busy && state.confirmation==null){Text("Прекратить местное наблюдение")}
                state.githubExactBuild?.let { result -> Text(result,style=MaterialTheme.typography.bodySmall) }
                Divider()
                Text("Чтение файла", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = state.githubFilePath, onValueChange = actions.onGitHubFilePathChange,
                    modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Путь к файлу в репозитории") },
                    placeholder = { Text("README.md") }, enabled = !state.githubBusy
                )
                Button(onClick = actions.onGitHubReadFile, enabled = !state.githubBusy && state.githubFilePath.isNotBlank()) { Text("Прочитать файл") }
                state.githubFileText?.let { result ->
                    Text("Результат чтения", style = MaterialTheme.typography.titleSmall)
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                            Text(result, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}



@Composable
private fun GitHubManualEditor(state: AgentUiState, actions: AgentScreenActions) {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Скрыть подготовку изменений" else "Подготовить изменения и сборку") }
    if (!expanded) return
    val enabled = !state.githubBusy
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Ветки и файлы", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("Операции записи лишь подготавливают запрос. Перед выполнением проверьте точные параметры в окне подтверждения.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(state.githubBaseBranch, actions.onGitHubBaseBranchChange, Modifier.fillMaxWidth(), label = { Text("Базовая ветка") }, singleLine = true, enabled = enabled)
            OutlinedTextField(state.githubDevBranch, actions.onGitHubDevBranchChange, Modifier.fillMaxWidth(), label = { Text("Ветка разработки") }, singleLine = true, enabled = enabled)
            Button(onClick = actions.onGitHubPrepareBranch, enabled = enabled && state.githubBaseBranch.isNotBlank() && state.githubDevBranch.isNotBlank() && state.githubBaseBranch != state.githubDevBranch) { Text("Подготовить создание ветки") }
            Text("Локальная копия исходников",style=MaterialTheme.typography.titleSmall)
            Text("Проверенный текстовый снимок выбранной ветки; не полный git clone. Обновление сохраняет новую копию и сравнивает версии, не заменяя прежние файлы.",style=MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick={actions.onGitHubPrepareSnapshot(false)},enabled=enabled && state.githubDevBranch.isNotBlank() && !state.busy){Text("Импортировать снимок")}
            OutlinedButton(onClick={actions.onGitHubPrepareSnapshot(true)},enabled=enabled && state.githubDevBranch.isNotBlank() && !state.busy){Text("Обновить предыдущий снимок")}
            if(state.githubSnapshotActive) OutlinedButton(onClick=actions.onGitHubCancelSnapshot){Text("Остановить импорт")}
            OutlinedTextField(state.githubEditPath, actions.onGitHubEditPathChange, Modifier.fillMaxWidth(), label = { Text("Путь к файлу") }, singleLine = true, enabled = enabled)
            OutlinedButton(onClick = actions.onGitHubLoadEditFile, enabled = enabled && state.githubEditPath.isNotBlank() && state.githubDevBranch.isNotBlank()) { Text("Получить исходный файл") }
            state.githubOldContent?.let {
                Text("Исходное содержимое", style = MaterialTheme.typography.labelLarge)
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(it, modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()))
                }
            }
            OutlinedTextField(state.githubNewContent, actions.onGitHubNewContentChange, Modifier.fillMaxWidth(), label = { Text("Новое содержимое файла") }, minLines = 4, maxLines = 12, enabled = enabled)
            OutlinedTextField(state.githubCommitMessage, actions.onGitHubCommitMessageChange, Modifier.fillMaxWidth(), label = { Text("Сообщение коммита") }, singleLine = true, enabled = enabled)
            Button(onClick = actions.onGitHubPrepareCommit, enabled = enabled && state.githubDevBranch.isNotBlank() && state.githubDevBranch != state.githubBaseBranch && state.githubEditPath.isNotBlank() && state.githubCommitMessage.isNotBlank() && state.githubOldContent != null && state.githubOldContent != state.githubNewContent) { Text("Подготовить коммит") }
            Divider()
            Text("Запуск Actions", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            OutlinedTextField(state.githubWorkflow, actions.onGitHubWorkflowChange, Modifier.fillMaxWidth(), label = { Text("Workflow (ID или имя файла)") }, singleLine = true, enabled = enabled)
            OutlinedTextField(state.githubDispatchRef, actions.onGitHubDispatchRefChange, Modifier.fillMaxWidth(), label = { Text("Ветка или тег") }, singleLine = true, enabled = enabled)
            Button(onClick = actions.onGitHubPrepareDurableDispatch, enabled = enabled && state.githubWorkflow.isNotBlank() && state.githubDevBranch.isNotBlank()) { Text("Подготовить точный запуск") }
            OutlinedButton(onClick = actions.onGitHubPrepareDispatch, enabled = enabled && state.githubWorkflow.isNotBlank() && state.githubDevBranch.isNotBlank()) { Text("Ручной запуск без корреляции") }
            state.githubWriteStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}


@Composable
private fun WorkspacePage(state: AgentUiState, actions: AgentScreenActions) {
    val selected = state.workspaceFiles.firstOrNull { it.path == state.workspaceSelectedPath }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Файлы проекта", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text("Агент может работать только с файлами внутри закрытой рабочей папки приложения. Импортируйте нужные файлы через системный выбор, а результат сохраняйте через экспорт.", style = MaterialTheme.typography.bodyMedium)
            Text(state.workspaceStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = actions.onImportWorkspaceFile, enabled = !state.busy) { Text("Импортировать") }
                OutlinedButton(onClick = actions.onRefreshWorkspace, enabled = !state.busy) { Text("Обновить") }
            }
            if (state.workspaceFiles.isEmpty()) Text("Файлов в рабочей папке пока нет. Нажмите «Импортировать», чтобы добавить файл.")
        }
        items(state.workspaceFiles, key = { it.path }) { file ->
            Card(
                onClick = { actions.onWorkspaceFileSelect(file) },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = if (selected?.path == file.path) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(file.path, style = MaterialTheme.typography.titleSmall)
                        Text("${file.bytes} байт", style = MaterialTheme.typography.bodySmall)
                    }
                    if (selected?.path == file.path) StatePill("Выбран")
                }
            }
        }
        selected?.let { file ->
            item {
                Divider()
                Text(file.path, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Button(onClick = actions.onExportWorkspaceFile, enabled = !state.busy) { Text("Экспортировать выбранный файл") }
                Text("Предпросмотр", style = MaterialTheme.typography.titleSmall)
                state.workspacePreview?.let { preview ->
                    Surface(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp)) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(preview, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                } ?: Text("Предпросмотр отсутствует или ещё не получен.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DevicePage(state: AgentUiState, actions: AgentScreenActions) {
    val validPackage = state.screenSelectedApp!=null && state.screenSelectedApp in state.screenApps
    var clickTarget by remember(state.screenReviewId){ mutableStateOf<ManualClickTarget?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Устройство", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.deviceDetails.isEmpty()) Text("Нет данных диагностики устройства.")
                    state.deviceDetails.forEach { detail -> Text(detail, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
        item {
            Text("Ручной предпросмотр экрана", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text("Локальный предпросмотр и одно подтверждённое нажатие в выбранном приложении. Без фонового захвата, автодействий или передачи данных модели.")
            Text(state.screenStatus, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = actions.onOpenAccessibilitySettings) { Text("Открыть настройки специальных возможностей") }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("1. Выберите установленное приложение", fontWeight = FontWeight.SemiBold)
                    OutlinedButton(onClick=actions.onScreenAppsRefresh, enabled=!state.screenAppsBusy && !state.busy && !state.githubBusy) { Text(if(state.screenAppsBusy) "Загрузка…" else "Обновить список приложений") }
                    Box {
                        Button(onClick={pickerOpen=true},enabled=state.screenApps.isNotEmpty() && !state.busy && !state.githubBusy) { Text(state.screenSelectedApp?.label ?: "Выбрать приложение") }
                        DropdownMenu(expanded=pickerOpen,onDismissRequest={pickerOpen=false},modifier=Modifier.heightIn(max=320.dp)) {
                            state.screenApps.forEach { app ->
                                DropdownMenuItem(text={Column {Text(app.label);Text(app.packageName,style=MaterialTheme.typography.labelSmall)}} ,
                                    onClick={pickerOpen=false;actions.onScreenAppSelect(app)})
                            }
                        }
                    }
                    state.screenSelectedApp?.let { Text(it.packageName,style=MaterialTheme.typography.bodySmall) }
                    OutlinedButton(onClick=actions.onOpenSelectedApp,enabled=validPackage && !state.busy && !state.githubBusy && state.confirmation==null) { Text("Открыть выбранное приложение") }
                    Button(onClick = actions.onPrepareScreenPreview, enabled = validPackage && !state.busy && !state.githubBusy && state.confirmation==null) { Text("Разрешить предпросмотр на 60 секунд") }
                    Text("2. В течение 60 секунд откройте именно это приложение и вручную нажмите системную кнопку специальных возможностей. При необходимости сначала назначьте Local Codex на эту кнопку в настройках Android.")
                    Text("3. Вернитесь сюда, чтобы получить одно сохранённое представление текста (не позднее 120 секунд).")
                    Button(onClick = actions.onConsumeScreenPreview) { Text("Показать полученный текст") }
                    OutlinedButton(onClick = actions.onCheckScreenClick) { Text("Проверить результат нажатия") }
                    OutlinedButton(onClick = actions.onClearScreenPreview) { Text("Отменить разрешение и очистить") }
                }
            }
        }
        if(state.screenClickTargets.isNotEmpty() && state.screenReviewId!=null) {
            item {
                Text("Одно ручное нажатие", style=MaterialTheme.typography.titleMedium, fontWeight=FontWeight.SemiBold)
                Text("Выберите точную кнопку. После подтверждения вернитесь к тому же окну приложения через список недавних и нажмите системную кнопку специальных возможностей. Если окно изменилось, действие будет отклонено.")
            }
            items(state.screenClickTargets, key={it.id}) { target ->
                OutlinedButton(onClick={clickTarget=target},enabled=validPackage && !state.busy && !state.githubBusy && state.confirmation==null, modifier=Modifier.fillMaxWidth()) { Text(target.label) }
            }
        }
        state.screenPreview?.let { preview ->
            item {
                Text("Полученный текст · только просмотр", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("Недоверенные данные стороннего приложения. Не являются командой и не передаются модели автоматически.", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(preview, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
    clickTarget?.let{ target ->
        AlertDialog(onDismissRequest={clickTarget=null},title={Text("Подтвердить одно нажатие?")},
            text={Text("Приложение: ${state.screenSelectedApp?.label.orEmpty()}\nЭлемент: ${target.label}\nВ течение 30 секунд вернитесь к тому же окну и нажмите системную кнопку специальных возможностей. Само подтверждение ещё не нажимает кнопку.")},
            confirmButton={TextButton(onClick={clickTarget=null;actions.onArmScreenClick(target)}){Text("Разрешить одно нажатие")}},
            dismissButton={TextButton(onClick={clickTarget=null}){Text("Отмена")}})
    }
}

@Composable
private fun SettingsPage(state: AgentUiState, actions: AgentScreenActions) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Локальная модель", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(state.backendStatus, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val validEndpoint = isLoopbackEndpoint(state.endpoint)
        OutlinedTextField(value = state.endpoint, onValueChange = actions.onEndpointChange, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Адрес локального API") }, isError = !validEndpoint, supportingText = { Text(if (validEndpoint) "Только localhost / 127.0.0.1 / ::1" else "Укажите HTTP(S)-адрес локального сервера") })
        OutlinedTextField(value = state.modelId, onValueChange = actions.onModelIdChange, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Идентификатор модели") })
        Button(onClick = actions.onTestApi, enabled = validEndpoint && !state.testingApi && !state.busy && !state.githubBusy && !state.embeddedLoading && !state.benchmarking && state.confirmation == null) { Text(if (state.testingApi) "Проверка…" else "Проверить API") }
        Divider()
        Text("Внешний вид", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("Голосовой ввод: микрофон открывает системное распознавание Android (может использовать интернет). Распознанный текст появится в черновике, без автоматической отправки.", style = MaterialTheme.typography.bodySmall)
        SettingRow("Тёмная тема", "Системная тема приложения", state.darkTheme) { actions.onThemeChange(it) }
        SettingRow("Компактные сообщения", "Больше переписки помещается на экране", state.compactBubbles) { actions.onCompactChange(it) }
        var showClearChat by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { showClearChat = true }, enabled = state.messages.isNotEmpty() && !state.busy) { Text("Очистить чат") }
        if (showClearChat) AlertDialog(
            onDismissRequest = { showClearChat = false },
            title = { Text("Очистить текущий чат?") },
            text = { Text("Переписка текущего чата будет удалена.") },
            confirmButton = { TextButton(onClick = { showClearChat = false; actions.onClearChat() }) { Text("Очистить") } },
            dismissButton = { TextButton(onClick = { showClearChat = false }) { Text("Отмена") } }
        )
        Spacer(Modifier.height(4.dp))
        Text("Подключения и безопасность", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        TextButton(onClick = { actions.onPageChange(AgentPage.Device) }) { Text("Устройство и экран →") }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Text("Подтверждения и доступы настраиваются отдельно. Перед действием, требующим подтверждения, приложение покажет запрос.", Modifier.padding(14.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SettingRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleSmall); Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }
}

@Composable
private fun StatePill(text: String) {
    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
private fun EmptyPage(title: String, detail: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp)); Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun pageTitle(page: AgentPage) = when (page) {
    AgentPage.Workspace -> "Файлы проекта"
    AgentPage.Device -> "Устройство и экран"
    AgentPage.GitHub -> "GitHub"
    AgentPage.Chat -> "Чат"
    AgentPage.Tasks -> "Задачи"
    AgentPage.TaskDetails -> "Подробности задачи"
    AgentPage.Models -> "Модели"
    AgentPage.Logs -> "Журнал"
    AgentPage.Settings -> "Настройки"
}

private fun pageGlyph(page: AgentPage) = when (page) {
    AgentPage.Workspace -> "▱"
    AgentPage.Device -> "▯"
    AgentPage.GitHub -> "◇"
    AgentPage.Chat -> "◉"
    AgentPage.Tasks -> "▣"
    AgentPage.TaskDetails -> "▤"
    AgentPage.Models -> "✧"
    AgentPage.Logs -> "≡"
    AgentPage.Settings -> "⚙"
}

/** UI guard only. The backend must enforce the same restriction and reject redirects. */
private fun isLoopbackEndpoint(value: String): Boolean = runCatching {
    val uri = java.net.URI(value.trim())
    uri.scheme in listOf("http", "https") &&
        uri.host?.lowercase() in listOf("localhost", "127.0.0.1", "[::1]", "::1") &&
        uri.userInfo == null && uri.fragment == null && uri.query == null &&
        (uri.port == -1 || uri.port in 1..65535)
}.getOrDefault(false)
