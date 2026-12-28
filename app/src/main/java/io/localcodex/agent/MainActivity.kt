package io.localcodex.agent

import android.os.Bundle
import android.os.Build
import android.app.ActivityManager
import io.localcodex.agent.accessibility.VisibleScreenPreviewService
import io.localcodex.agent.accessibility.LaunchableApplications
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.localcodex.agent.core.*
import io.localcodex.agent.ui.*
import io.localcodex.agent.runtime.*
import io.localcodex.agent.github.*
import io.localcodex.agent.session.*
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    private val launchableApps by lazy { LaunchableApplications(this) }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var state by mutableStateOf(AgentUiState())
    private var job: Job? = null
    private var stopTask: Job? = null
    private var activeTaskId: String? = null
    private var activeUsesRuntime = false
    private var activeLoop: BoundedAgentLoop? = null
    private val DIRECT_RESULT_PREFIX = "Результат локального инструмента (без модели):\n"
    private var stopped: AtomicBoolean? = null
    private var pauseFlag=AtomicBoolean(false)
    private var pending: Pending? = null
    private var confirmationExpiryJob: Job? = null
    private lateinit var workspace: WorkspaceTools
    private lateinit var safeTerminal: SafeTerminal
    private lateinit var workspaceDir: File
    private var exportSource: File? = null
    private var exportLabel: String = ""
    private var importInFlight = false
    private var clearingChat = false
    private var exportTemp = false
    private lateinit var sessions: SessionStore
    private lateinit var receiptJournal: VerifiedActionJournal
    private val sessionIO = Dispatchers.IO.limitedParallelism(1)
    private lateinit var modelStore: ModelStore
    private lateinit var routeStore: MeasuredRouteStore
    private val verifiedSpecs = mutableSetOf<String>()
    private lateinit var githubTokens: AndroidKeystoreTokenStore
    private lateinit var githubMutations: GitHubClient
    private lateinit var buildCoordinator: BuildCoordinator
    private var githubPending: GitHubMutationPreview? = null
    private var githubBuildPending: BuildIntent? = null
    private lateinit var snapshotImporter: SnapshotImporter
    private var snapshotPending: SnapshotPreview? = null
    private var snapshotCancel=AtomicBoolean(false)
    private fun snapshotKey(repo:RepoRef,branch:String)="${repo.owner}/${repo.name}@$branch"
    private fun buildDispatcher()=DurableBuildDispatcher(buildCoordinator,githubMutations)
    @Volatile private var embedded: EmbeddedGenieX? = null
    @Volatile private var omni: OmniWorkerClient? = null
    private var omniEvidence: OmniSmokeEvidence? = null
    private val destroying = AtomicBoolean(false)
    private val runtimeLock = Any()
    private fun detachOmni(): OmniWorkerClient? = synchronized(runtimeLock) { omni.also { omni=null } }
    private fun detachGenieX(): EmbeddedGenieX? = synchronized(runtimeLock) { embedded.also { embedded=null } }
    private fun adoptGenieX(value: EmbeddedGenieX): Boolean {
        val accepted=synchronized(runtimeLock) { if(destroying.get() || embedded!=null || omni!=null) false else { embedded=value; true } }
        if(!accepted) value.close()
        return accepted
    }
    private fun adoptOmni(value: OmniWorkerClient): Boolean {
        val accepted=synchronized(runtimeLock) { if(destroying.get() || embedded!=null || omni!=null) false else { omni=value; true } }
        if(!accepted) value.close()
        return accepted
    }
    private var downloadStop = AtomicBoolean(false)
    private var hardwareProbeCancel = AtomicBoolean(false)
    private val hardwareProbeRuntime=java.util.concurrent.atomic.AtomicReference<EmbeddedGenieX?>()

    private data class Pending(val token: String, val loop: BoundedAgentLoop, val taskId: String)

    private val voicePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if(result.resultCode==RESULT_OK && !state.busy) {
            val text=result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if(!text.isNullOrBlank()) state=state.copy(draft=if(state.draft.isBlank())text else state.draft+" "+text)
        }
    }
    private fun startVoiceInput() {
        if(state.busy || state.confirmation!=null || state.embeddedLoading)return
        val intent=Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply{
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE,"ru-RU")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,true)
            putExtra(RecognizerIntent.EXTRA_PROMPT,"Продиктуйте сообщение")
        }
        runCatching{voicePicker.launch(intent)}.onFailure{append("Системный голосовой ввод недоступен.",false,persist=false)}
    }
    private val importPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri==null) { importInFlight=false; return@registerForActivityResult }
        uiScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val raw=contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use{ if(it.moveToFirst())it.getString(0) else null } ?: "import.txt"
                val name=raw.replace(Regex("[^A-Za-z0-9._-]"),"_").take(100).trimStart('.').ifBlank{"import.txt"}
                require(name !in setOf(".",".."))
                var destination=File(workspaceDir,name)
                if(destination.exists()) destination=File(workspaceDir,"import-${UUID.randomUUID().toString().take(8)}-$name")
                require(destination.canonicalFile.parentFile == workspaceDir.canonicalFile)
                val temp=File.createTempFile("import-", ".part", workspaceDir)
                try {
                    contentResolver.openInputStream(uri)?.use { input -> temp.outputStream().use{ output ->
                        val buffer=ByteArray(8192); var size=0L
                        while(true) { val n=input.read(buffer); if(n<0)break; size+=n; require(size<=1_000_000L); output.write(buffer,0,n) }
                    } } ?: error("No input stream")
                    java.nio.file.Files.move(temp.toPath(),destination.toPath())
                } finally { temp.delete() }
                destination.name
            } }
            importInFlight=false
            state=state.copy(workspaceStatus=result.getOrNull()?.let{"Импортирован $it"} ?: "Не удалось импортировать. Максимум 1 МБ.")
            refreshWorkspace()
        }
    }
    private val exportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val source=exportSource; val label=exportLabel; val temporary=exportTemp
        if(uri==null||source==null) { if(temporary) source?.delete(); exportSource=null; exportTemp=false; return@registerForActivityResult }
        uiScope.launch {
            val ok=withContext(Dispatchers.IO){runCatching{contentResolver.openOutputStream(uri)?.use { out -> source.inputStream().use{ it.copyTo(out) } } ?: error("No output");true}.getOrDefault(false)}
            if(temporary) source.delete(); exportSource=null; exportTemp=false
            state=state.copy(workspaceStatus=if(ok)"Экспортирован $label" else "Ошибка экспорта",githubWriteStatus=if(ok)"Файл сохранён через системный диалог" else "Ошибка экспорта")
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        workspaceDir = File(filesDir, "workspace").apply { mkdirs() }
        workspace = WorkspaceTools(workspaceDir)
        safeTerminal = SafeTerminal(workspaceDir)
        sessions = SessionStore(File(noBackupFilesDir, "local-agent-session"))
        receiptJournal = VerifiedActionJournal(File(noBackupFilesDir,"verified-action-receipts.json"))
        modelStore = ModelStore(File(filesDir, "models"))
        routeStore=MeasuredRouteStore(applicationContext)
        githubTokens = AndroidKeystoreTokenStore(applicationContext)
        githubMutations = GitHubClient(githubTokens)
        snapshotImporter=SnapshotImporter(githubMutations,workspaceDir)
        buildCoordinator=BuildCoordinator(FileBuildCoordinatorStore(File(noBackupFilesDir,"build-intent-v1.bin")))
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        state = state.copy(autoRouting=prefs.getBoolean("autoRouting",true), modelOptions=ModelCatalog.models.map { m -> AgentModelOption(m.id,m.label,"${m.compatibility} · ${m.license}",m.totalBytes,m.canLoad,m.assets.joinToString("\n"){ it.source },if(m.canLoad)null else m.reason) }, embeddedModelId=prefs.getString("embeddedModel",ModelCatalog.qwen4b.id) ?: ModelCatalog.qwen4b.id, embeddedBackend=prefs.getString("embeddedBackend","CPU") ?: "CPU", deviceDetails = deviceInfo(), githubTokenStored = runCatching { githubTokens.token()!=null }.getOrDefault(false), endpoint = prefs.getString("endpoint", "http://127.0.0.1:8080") ?: "", modelId = prefs.getString("model", "") ?: "", darkTheme = prefs.getBoolean("dark", true))
        uiScope.launch {
            val prior=withContext(sessionIO) { runCatching { sessions.restore() }.getOrNull() }
            if (state.messages.isEmpty() && prior != null) {
                state=state.copy(messages=prior.messages.map { AgentChatMessage(it.id,it.text,it.role==SessionRole.USER) })
                if(prior.recovered) append("Предыдущая задача была прервана. Никакие действия не возобновлены автоматически.",false)
            }
        }
        refreshVerifiedReceipts()
        verifySelected()
        uiScope.launch {
            val other=ModelCatalog.models.filter{it.canLoad && it.id!=state.embeddedModelId}
            for(spec in other) {
                val valid=withContext(Dispatchers.IO){runCatching{ modelStore.verifiedModel(spec,destroying::get)!=null }.getOrDefault(false)}
                if(valid) verifiedSpecs.add(spec.id)
            }
        }
        refreshWorkspace()
        setContent {
            val dark = state.darkTheme
            SideEffect {
                // App theme can differ from the system theme; keep transparent system-bar icons legible.
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            MaterialTheme(colorScheme = if(state.darkTheme) darkColorScheme() else lightColorScheme()) {
                AgentScreen(state, AgentScreenActions(
                    onPageChange = {
                        if(state.page==AgentPage.Device && it!=AgentPage.Device){
                            VisibleScreenPreviewService.clearSelection()
                            state=state.copy(screenPreview=null,screenReviewId=null,screenClickTargets=emptyList(),screenStatus="Предпросмотр очищен")
                        }
                        state=state.copy(page=it)
                        if(it==AgentPage.Logs)refreshVerifiedReceipts()
                    },
                    onDraftChange = { state = state.copy(draft = it) },
                    onCopy = { message ->
                        val copied=runCatching {
                            val clipboard=getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Ответ",message.text))
                        }.isSuccess
                        state=state.copy(copiedMessageId=if(copied) message.id else null)
                        if(!copied) android.widget.Toast.makeText(this@MainActivity,"Не удалось скопировать ответ",android.widget.Toast.LENGTH_SHORT).show()
                    },
                    onVoiceInput = { startVoiceInput() },
                    onSend = { send(it) },
                    onStop = { stop() },
                    onPauseResume = { if(state.busy && state.pauseAvailable) { val pause=!pauseFlag.get(); pauseFlag.set(pause); state=state.copy(paused=pause,activeTaskTitle=if(pause)"Пауза после текущего шага" else "Локальный запрос") } },
                    onConfirm = { id -> confirm(id) },
                    onReject = { id -> rejectConfirmation(id) },
                    onThemeChange = { state = state.copy(darkTheme = it); prefs.edit().putBoolean("dark",it).apply() },
                    onCompactChange = { state = state.copy(compactBubbles = it) },
                    onTaskOpen = { state = state.copy(page = AgentPage.TaskDetails, selectedTask = it) },
                    onEndpointChange = { state = state.copy(endpoint = it, backendStatus = "Локальный сервер не проверен"); prefs.edit().putString("endpoint",it).apply() },
                    onModelIdChange = { state = state.copy(modelId = it, backendStatus = "Локальный сервер не проверен"); prefs.edit().putString("model",it).apply() },
                    onTestApi = { testApi() },
                    onRuntimeModeChange = { if(!state.busy && !state.embeddedLoading && !state.benchmarking && !state.testingApi && state.confirmation==null) state = state.copy(runtimeMode = it) },
                    onDownloadModel = { downloadModel() },
                    onAutoRoutingChange = { enabled -> if(!state.busy && !state.embeddedLoading && !state.benchmarking && !state.downloadingModel) { state=state.copy(autoRouting=enabled,routingStatus=if(enabled) "Автовыбор только по подтверждённым тестам" else "Ручной выбор");prefs.edit().putBoolean("autoRouting",enabled).apply() } },
                    onRemoveModel = { removeModel() },
                    onCancelDownload = { downloadStop.set(true); state = state.copy(embeddedStatus = "Остановка загрузки…") },
                    onLoadEmbeddedModel = { loadEmbedded() },
                    onEmbeddedModelChange = { id -> if(ModelCatalog.models.any { it.id==id }) changeEmbedded(id,state.embeddedBackend) },
                    onEmbeddedBackendChange = { name -> if(name in setOf("CPU","GPU")) changeEmbedded(state.embeddedModelId,name) },
                    onBenchmarkEmbedded = { benchmarkEmbedded() },
                    onProbeOmni = { probeOmni() },
                    onHardwareProbe = { runHardwareProbe() },
                    onCancelHardwareProbe = { cancelHardwareProbe() },
                    onLoadOmni = { loadOmni() },
                    onTestOmni = { testOmni() },
                    onGitHubAgentEnabled = { enabled -> if(!state.busy && !state.embeddedLoading && state.githubLogin!=null && selectedRepo()!=null && state.githubDevBranch.isNotBlank() && state.githubDevBranch!=state.githubBaseBranch && state.githubDevBranch.lowercase() !in setOf("main","master")) state=state.copy(githubAgentEnabled=enabled) },
                    onGitHubConnect = { credential -> connectGithub(credential) },
                    onGitHubTest = { connectGithub(null) },
                    onGitHubDisconnect = { if(!state.busy && !state.githubBusy && !state.embeddedLoading && state.confirmation==null) { githubPending?.let { githubMutations.rejectPreview(it.token) }; githubPending=null; githubTokens.clear(); state = state.copy(githubAgentEnabled=false,githubTokenStored=false, githubLogin=null,githubStatus="GitHub отключён",githubOverview=null,githubExactBuild=null,githubRepos=emptyList(),githubSelectedRepo=null,githubRuns=emptyList(),githubFileText=null,githubOldContent=null,githubNewContent="",githubEditPath="",githubArtifacts=emptyList(),githubSelectedRunId=null,githubJobs=emptyList(),githubJobsStatus=null,githubJobLog=null,githubJobLogId=null,githubWorkflow="",githubDispatchRef="",githubWriteStatus=null) } },
                    onGitHubSelectRepo = { repo -> if(!state.busy && !state.githubBusy && !state.embeddedLoading && state.confirmation==null) { state = state.copy(githubAgentEnabled=false,githubSelectedRepo=repo.fullName,githubOverview=null,githubExactBuild=null,githubBaseBranch=repo.detail.removePrefix("Ветка: "), githubDevBranch="dev/local-codex", githubRuns=emptyList(),githubFileText=null,githubOldContent=null,githubNewContent="",githubArtifacts=emptyList(),githubSelectedRunId=null,githubJobs=emptyList(),githubJobsStatus=null,githubJobLog=null,githubJobLogId=null); githubRuns() } },
                    onGitHubRefreshRuns = { githubRuns() },
                    onGitHubOverview = { githubOverview() },
                    onGitHubExactBuild = { githubExactBuild() },
                    onGitHubAbandonObservation = { abandonBuildObservation() },
                    onGitHubFilePathChange = { state = state.copy(githubFilePath=it,githubFileText=null) },
                    onGitHubReadFile = { githubFile() },
                    onGitHubBaseBranchChange = { if(!state.busy && !state.githubBusy && !state.embeddedLoading) state = state.copy(githubAgentEnabled=false,githubOverview=null,githubExactBuild=null,githubBaseBranch=it) },
                    onGitHubDevBranchChange = { if(!state.busy && !state.githubBusy && !state.embeddedLoading) state = state.copy(githubAgentEnabled=false,githubOverview=null,githubExactBuild=null,githubDevBranch=it,githubOldContent=null,githubNewContent="") },
                    onGitHubEditPathChange = { state = state.copy(githubEditPath=it,githubOldContent=null,githubNewContent="") },
                    onGitHubNewContentChange = { state = state.copy(githubNewContent=it) },
                    onGitHubCommitMessageChange = { state = state.copy(githubCommitMessage=it) },
                    onGitHubWorkflowChange = { state = state.copy(githubWorkflow=it,githubExactBuild=null) },
                    onGitHubDispatchRefChange = { state = state.copy(githubDispatchRef=it) },
                    onGitHubPrepareBranch = { prepareGithubBranch() },
                    onGitHubLoadEditFile = { loadEditFile() },
                    onGitHubPrepareCommit = { prepareGithubCommit() },
                    onGitHubPrepareDispatch = { prepareGithubDispatch() },
                    onGitHubPrepareDurableDispatch = { prepareDurableDispatch() },
                    onGitHubPrepareSnapshot = { update -> prepareSnapshot(update) },
                    onGitHubCancelSnapshot = { snapshotCancel.set(true); state=state.copy(githubWriteStatus="Остановка импорта…") },
                    onGitHubSelectRun = { row -> githubArtifacts(row.id) },
                    onGitHubDownloadArtifact = { row -> downloadGithubArtifact(row.id) },
                    onGitHubJobLog = { row -> githubJobLog(row.id) },
                    onGitHubClearJobLog = { state=state.copy(githubJobLog=null,githubJobLogId=null) },
                    onOpenAccessibilitySettings = { VisibleScreenPreviewService.openAccessibilitySettings(this@MainActivity) },
                    onScreenAppsRefresh = { refreshScreenApps() },
                    onScreenAppSelect = { app ->
                        if(!state.busy && !state.githubBusy && state.screenApps.contains(app)) {
                            VisibleScreenPreviewService.clearSelection()
                            state=state.copy(screenSelectedApp=app,screenPackage=app.packageName,screenPreview=null,screenReviewId=null,screenClickTargets=emptyList(),screenStatus="Приложение выбрано. Открывайте его только явной кнопкой.")
                        }
                    },
                    onOpenSelectedApp = {
                        if(!state.busy && !state.githubBusy && state.confirmation==null) {
                            val selected=state.screenSelectedApp
                            val ok=selected!=null && state.screenApps.contains(selected) && launchableApps.launch(selected)
                            if(!ok) VisibleScreenPreviewService.clearSelection()
                            state=state.copy(screenStatus=if(ok) "Открыто выбранное приложение." else "Не удалось открыть выбранное приложение; обновите список.")
                        }
                    },
                    onPrepareScreenPreview = {
                        val selected=state.screenSelectedApp
                        val ok=selected!=null && state.screenApps.contains(selected) && VisibleScreenPreviewService.prepareManualPreview(selected.packageName)
                        state=state.copy(screenStatus=if(ok) "Откройте выбранное приложение и нажмите системную кнопку специальных возможностей в течение 60 сек." else "Сервис или системная кнопка недоступны; проверьте настройки Android и выбранное приложение.",screenPreview=null,screenReviewId=null,screenClickTargets=emptyList())
                    },
                    onConsumeScreenPreview = {
                        if(!state.busy && !state.githubBusy && state.confirmation==null) {
                            val p=VisibleScreenPreviewService.consumePreview()
                            val reviewed=p?.takeIf{it.packageName==state.screenSelectedApp?.packageName}
                            if(reviewed==null)VisibleScreenPreviewService.clearSelection()
                            state=state.copy(screenPreview=reviewed?.lines?.joinToString("\n"),screenReviewId=reviewed?.reviewId,screenClickTargets=reviewed?.clickTargets.orEmpty(),
                                screenStatus=if(reviewed==null)"Нет доступного снимка. Повторите ручную подготовку." else "Получен локальный предпросмотр ${reviewed.packageName}; не отправляется модели.")
                        }
                    },
                    onArmScreenClick = { target ->
                        val pkg=state.screenSelectedApp?.packageName
                        val review=state.screenReviewId
                        val ok=!state.busy && !state.githubBusy && state.confirmation==null && pkg!=null && review!=null &&
                            state.screenClickTargets.contains(target) && VisibleScreenPreviewService.armManualClick(pkg,review,target.id)
                        if(!ok)VisibleScreenPreviewService.clearSelection()
                        state=state.copy(screenReviewId=null,screenClickTargets=emptyList(),screenStatus=if(ok)
                            "Разрешено одно нажатие «${target.label}». Вернитесь к тому же окну через недавние приложения и нажмите системную кнопку в течение 30 сек." else "Снимок устарел или действие недоступно. Повторите предпросмотр.")
                    },
                    onCheckScreenClick = {
                        val result=VisibleScreenPreviewService.consumeClickResult()
                        state=state.copy(screenStatus=when(result){true->"Android принял одно нажатие. Проверьте результат в выбранном приложении.";false->"Нажатие отклонено: окно или элемент изменились.";null->"Нет нового подтверждённого результата. Разрешение одноразовое."})
                    },
                    onClearScreenPreview = { VisibleScreenPreviewService.clearSelection(); state=state.copy(screenPreview=null,screenReviewId=null,screenClickTargets=emptyList(),screenStatus="Предпросмотр очищен") },
                    onClearChat = { clearChat() },
                    onImportWorkspaceFile = { if(!state.busy && !state.githubBusy && state.confirmation==null && !importInFlight && exportSource==null) { importInFlight=true; importPicker.launch(arrayOf("*/*")) } },
                    onWorkspaceFileSelect = { row -> selectWorkspaceFile(row.path) },
                    onExportWorkspaceFile = { exportWorkspace() },
                    onRefreshWorkspace = { refreshWorkspace() }
                ))
            }
        }
    }

    private fun connectGithub(credential: String?) {
        if(state.githubBusy || state.busy || state.confirmation!=null) return
        state = state.copy(githubBusy=true,githubStatus="Проверка GitHub…")
        uiScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                if(credential != null) githubTokens.save(credential)
                val api = GitHubClient(githubTokens)
                api.identity() to api.repositories()
            } }
            result.getOrNull()?.let { (me,repos) ->
                state = state.copy(githubBusy=false,githubTokenStored=true,githubLogin=me.login, githubStatus="GitHub: личность подтверждена",githubRepos=repos.map { AgentGitHubRepo(it.fullName, "Ветка: ${it.defaultBranch}") })
            } ?: run { state = state.copy(githubBusy=false,githubTokenStored=runCatching { githubTokens.token()!=null }.getOrDefault(false),githubLogin=null,githubStatus="Не удалось подключиться. Проверьте токен и его права.") }
        }
    }
    private fun prepareGithubBranch() {
        val repo=selectedRepo() ?: return; val branch=state.githubDevBranch.trim(); val base=state.githubBaseBranch.trim()
        prepareGithub { githubMutations.prepareBranch(repo,branch,base) }
    }
    private fun loadEditFile() {
        val repo=selectedRepo() ?: return; val branch=state.githubDevBranch.trim(); val path=state.githubEditPath.trim()
        if(state.githubBusy || state.busy || state.confirmation!=null) return
        state=state.copy(githubBusy=true,githubOldContent=null,githubNewContent="")
        uiScope.launch {
            val result=withContext(Dispatchers.IO) { runCatching { githubMutations.file(repo,path,branch).bytes.toString(Charsets.UTF_8) } }
            val old=result.getOrNull()?.takeIf{it.length<=8000}
            if(state.githubEditPath.trim()==path && state.githubDevBranch.trim()==branch && selectedRepo()==repo)
                state=state.copy(githubBusy=false,githubOldContent=old,githubNewContent=old.orEmpty(),githubWriteStatus=if(old==null) "Не удалось получить полностью проверяемый файл" else "Файл получен из выбранной ветки")
            else state=state.copy(githubBusy=false)
        }
    }
    private fun prepareGithubCommit() {
        val repo=selectedRepo() ?: return; val branch=state.githubDevBranch.trim(); val path=state.githubEditPath.trim()
        val content=state.githubNewContent; val message=state.githubCommitMessage.trim()
        if (SecretRedactor.redact(content)!=content || SecretRedactor.redact(message)!=message) {state=state.copy(githubWriteStatus="Обнаружено значение, похожее на секрет. Коммит заблокирован."); return}
        prepareGithub { githubMutations.prepareCommit(repo,branch,path,content,message) }
    }
    private fun prepareGithubDispatch() {
        val repo=selectedRepo() ?: return; val branch=state.githubDispatchRef.trim().ifBlank { state.githubDevBranch.trim() }; val workflow=state.githubWorkflow.trim()
        if(branch != state.githubDevBranch.trim()) {state=state.copy(githubWriteStatus="Выберите точно ту же рабочую ветку.");return}
        prepareGithub {
            // A manual launch is a different mode, not a bypass for an unresolved durable POST.
            val tracked=buildCoordinator.current()
            require(tracked==null || tracked.scope.event!="workflow_dispatch" ||
                tracked.state in setOf(BuildIntentState.SUCCEEDED,BuildIntentState.FAILED,BuildIntentState.ABANDONED)) {
                "Resolve saved dispatch before another launch"
            }
            githubMutations.prepareDispatch(repo,workflow,branch)
        }
    }
    private fun prepareSnapshot(update:Boolean) {
        val repo=selectedRepo() ?: return
        val branch=state.githubDevBranch.trim()
        if(state.githubBusy || state.busy || state.confirmation!=null || pending!=null || githubPending!=null ||
            githubBuildPending!=null || snapshotPending!=null || importInFlight || exportSource!=null || branch.isBlank()) return
        val prefs=getSharedPreferences("snapshot-references",MODE_PRIVATE)
        val baseline=if(update)prefs.getString(snapshotKey(repo,branch),null) else null
        if(update && baseline==null){
            state=state.copy(githubWriteStatus="Для этой ветки ещё нет предыдущего импортированного снимка.")
            return
        }
        val cancel=AtomicBoolean(false)
        snapshotCancel=cancel
        state=state.copy(githubBusy=true,githubSnapshotActive=true,githubWriteStatus="Проверка дерева репозитория и размера снимка…")
        uiScope.launch {
            val value=withContext(Dispatchers.IO){runCatching{snapshotImporter.prepare(repo,branch,baseline){cancel.get() || destroying.get()}}.getOrNull()}
            state=state.copy(githubBusy=false,githubSnapshotActive=false)
            if(value==null || cancel.get() || selectedRepo()!=repo || state.githubDevBranch.trim()!=branch){
                value?.let{snapshotImporter.reject(it.token)}
                state=state.copy(githubWriteStatus=if(cancel.get()) "Импорт отменён." else "Не удалось подготовить безопасный снимок. Проверьте ветку, права и ограничения размера.")
                return@launch
            }
            snapshotPending=value
            val comparison=value.comparison?.let{"\nПредварительное сравнение: +${it.added}, изменено ${it.changed}, отсутствует ${it.removed}, без изменений ${it.unchanged}"} ?: ""
            showConfirmation(AgentConfirmation(value.token,"Подтверждение локального снимка",
                "Репозиторий: ${repo.owner}/${repo.name}\nВетка: $branch\nSHA: ${value.headSha}\nЦелевая папка: ${value.relativeDirectory}\nФайлов до проверки содержимого: ${value.plannedFiles}; байт: ${value.plannedBytes}\nПропущено: пути ${value.omittedPaths}, типы ${value.omittedModes}, размер ${value.omittedSizes}$comparison\nКопируются только безопасные текстовые файлы, без истории Git и бинарных ресурсов; прежние снимки и файлы не изменяются."))
        }
    }
    private fun rejectSnapshotPreview() {
        snapshotPending?.let{snapshotImporter.reject(it.token)}
        snapshotPending=null
    }
    private fun confirmSnapshot(preview:SnapshotPreview) {
        snapshotPending=null
        val cancel=AtomicBoolean(false)
        snapshotCancel=cancel
        state=state.copy(confirmation=null,githubBusy=true,githubSnapshotActive=true,githubWriteStatus="Импорт подтверждённого снимка…")
        checkpoint(TaskPhase.RUNNING)
        uiScope.launch {
            val receipt=withContext(Dispatchers.IO){runCatching{snapshotImporter.confirm(preview.token){cancel.get() || destroying.get()}}.getOrNull()}
            if(receipt!=null){
                // If cancellation arrives after atomic publication, report the verified completed result, not a misleading cancellation.
                getSharedPreferences("snapshot-references",MODE_PRIVATE).edit().putString(snapshotKey(receipt.repo,receipt.branch),receipt.relativeDirectory).apply()
                val comparison=receipt.comparison?.let{"\nСравнение: +${it.added}, изменено ${it.changed}, отсутствует ${it.removed}, без изменений ${it.unchanged}"} ?: ""
                state=state.copy(githubBusy=false,githubSnapshotActive=false,githubWriteStatus=
                    "Снимок сохранён: ${receipt.relativeDirectory}\nSHA: ${receipt.headSha}\nФайлов: ${receipt.files}, байт: ${receipt.bytes}; содержимое пропущено: ${receipt.omittedContent}$comparison")
                checkpoint(TaskPhase.COMPLETED)
                refreshWorkspace()
            }else{
                state=state.copy(githubBusy=false,githubSnapshotActive=false,githubWriteStatus=if(cancel.get())"Импорт отменён; неполный снимок не опубликован." else "Не удалось завершить снимок; неполная копия не опубликована.")
                checkpoint(TaskPhase.INTERRUPTED)
            }
        }
    }
    private fun prepareDurableDispatch() {
        val repo=selectedRepo() ?: return
        val branch=state.githubDevBranch.trim()
        val workflow=state.githubWorkflow.trim()
        if(state.githubDispatchRef.trim().ifBlank{branch}!=branch){state=state.copy(githubWriteStatus="Выберите точно ту же рабочую ветку.");return}
        if(state.githubBusy || state.busy || state.confirmation!=null || pending!=null || githubPending!=null || githubBuildPending!=null || snapshotPending!=null || importInFlight || exportSource!=null) return
        state=state.copy(githubBusy=true,githubWriteStatus="Проверка точного workflow и SHA…")
        uiScope.launch {
            val intent=withContext(Dispatchers.IO){runCatching{buildDispatcher().prepare(repo,workflow,branch)}.getOrNull()}
            state=state.copy(githubBusy=false)
            if(intent==null){state=state.copy(githubWriteStatus="Точный запуск недоступен: проверьте opt-in codex_request_id, ветку, права и сохранённое наблюдение. Не повторяйте неизвестный запуск.");return@launch}
            if(selectedRepo()!=repo || state.githubDevBranch.trim()!=branch || state.githubWorkflow.trim()!=workflow){
                withContext(Dispatchers.IO){runCatching{buildDispatcher().cancel(intent)}}
                return@launch
            }
            githubBuildPending=intent
            showConfirmation(AgentConfirmation(intent.taskId.toString(),"Подтверждение точного запуска",
                "Репозиторий: ${repo.owner}/${repo.name}\nВетка: $branch\nSHA: ${intent.scope.headSha}\nWorkflow: $workflow\nИдентификатор: ${intent.taskId}\nРезультат сборки будет проверен отдельно; неизвестный запрос не повторяется."))
        }
    }
    private fun cancelDurablePreview() {
        val frozen=githubBuildPending ?: return
        githubBuildPending=null
        uiScope.launch(Dispatchers.IO){runCatching{buildDispatcher().cancel(frozen)}}
    }
    private fun confirmDurableDispatch(intent:BuildIntent) {
        githubBuildPending=null
        state=state.copy(confirmation=null,githubBusy=true,githubWriteStatus="Отправка подтверждённого запуска…")
        checkpoint(TaskPhase.RUNNING)
        uiScope.launch {
            val result=withContext(Dispatchers.IO){runCatching{buildDispatcher().submit(intent,destroying::get)}.getOrNull()}
            val status=when(result?.post){
                DispatchOutcome.ACCEPTED -> "GitHub принял запрос. Сборка ещё не подтверждена."
                DispatchOutcome.REJECTED -> "GitHub отклонил запрос. Проверьте статус."
                else -> "Статус отправки не подтверждён; повтор запрещён. Проверьте сохранённое наблюдение."
            }
            state=state.copy(githubBusy=false,githubWriteStatus=status)
            checkpoint(if(result?.post==DispatchOutcome.ACCEPTED)TaskPhase.COMPLETED else TaskPhase.INTERRUPTED)
            githubExactBuild()
        }
    }
    private fun prepareGithub(block: () -> GitHubMutationPreview) {
        if(state.githubBusy || state.busy || state.confirmation!=null || pending!=null || githubPending!=null || githubBuildPending!=null || snapshotPending!=null || exportSource!=null || importInFlight) return
        state=state.copy(githubBusy=true,githubWriteStatus="Получение точных данных для подтверждения…")
        uiScope.launch {
            val p=withContext(Dispatchers.IO) { runCatching { block() }.getOrNull() }
            state=state.copy(githubBusy=false)
            if(p==null) {state=state.copy(githubWriteStatus="Не удалось подготовить действие. Проверьте ветку, файл и права токена.");return@launch}
            githubPending=p
            val detail=when(p) {
                is GitHubMutationPreview.Branch -> "Создать ветку ${p.branch} от ${p.fromBranch}\nБазовый SHA: ${p.baseSha}"
                is GitHubMutationPreview.Commit -> "Ветка: ${p.branch}\nФайл: ${p.path}\nSHA ветки: ${p.branchHeadSha}\nBase SHA: ${p.baseSha ?: "новый файл"}\nСообщение: ${p.message}\nБыло:\n${p.oldContent ?: "(нет файла)"}\nСтанет:\n${p.content}"
                is GitHubMutationPreview.Dispatch -> "Обычный запуск ${p.workflow} без точной корреляции результата\nВетка: ${p.branch}\nSHA: ${p.baseSha}\nПосле отправки проверяйте Actions вручную; неизвестный запрос не повторяйте."
            }
            showConfirmation(AgentConfirmation(p.token,"Подтверждение действия GitHub","Репозиторий: ${p.repo.owner}/${p.repo.name}\n$detail"))
        }
    }
    private fun confirmGithub(p:GitHubMutationPreview) {
        githubPending=null
        state=state.copy(confirmation=null,githubBusy=true,githubWriteStatus="Выполнение подтверждённого действия…")
        checkpoint(TaskPhase.RUNNING)
        uiScope.launch {
            val (r,receiptFailed)=withContext(Dispatchers.IO) {
                val verified=runCatching { githubMutations.executeApproved(p.token) }.getOrNull()
                val receiptFailed=verified?.let {
                    !runCatching {
                        val scope=when(p) {
                            is GitHubMutationPreview.Branch -> "ветка ${p.branch}"
                            is GitHubMutationPreview.Commit -> "ветка ${p.branch}, файл ${p.path}"
                            is GitHubMutationPreview.Dispatch -> "ветка ${p.branch}, workflow ${p.workflow}"
                        }
                        val result="GitHub API подтвердил ${it.operation}: ${p.repo.owner}/${p.repo.name}, $scope" + (it.commitSha?.let{sha -> ", SHA: $sha"} ?: "")
                        receiptJournal.record(VerifiedActionReceipt("manual-github-${ReceiptPayload.opaqueActionId(p.token).take(16)}",ReceiptPayload.opaqueActionId(p.token),ReceiptPayload.safeResult(result),System.currentTimeMillis()))
                    }.isSuccess
                } ?: false
                verified to receiptFailed
            }
            state=state.copy(githubBusy=false,githubWriteStatus=r?.let {"Успешно: ${it.operation} ${it.commitSha.orEmpty()}" + if(receiptFailed) " · результат не сохранился в журнале" else ""} ?: "GitHub отклонил действие или статус не подтверждён. Проверьте удалённое состояние перед повтором.")
            checkpoint(if(r!=null)TaskPhase.COMPLETED else TaskPhase.INTERRUPTED)
            if(r!=null) { refreshVerifiedReceipts(); githubRuns() }
        }
    }
    private fun githubArtifacts(runId:String) {
        val repo=selectedRepo() ?: return; val id=runId.toLongOrNull() ?: return
        if(state.githubBusy || state.busy || state.confirmation!=null || exportSource!=null || importInFlight) return
        if(state.githubRuns.none{it.id==runId}) return
        state=state.copy(githubBusy=true,githubSelectedRunId=runId,githubArtifacts=emptyList(),githubJobs=emptyList(),githubJobsStatus="Получение статуса этапов…",githubJobLog=null,githubJobLogId=null)
        uiScope.launch {
            val (result,jobs)=withContext(Dispatchers.IO) {
                runCatching { githubMutations.artifacts(repo,id) } to runCatching { githubMutations.workflowJobs(repo,id) }
            }
            if(selectedRepo()!=repo || state.githubSelectedRunId!=runId) { state=state.copy(githubBusy=false); return@launch }
            val page=jobs.getOrNull()
            state=state.copy(githubBusy=false,githubArtifacts=result.getOrNull()?.filter{!it.expired}?.map{AgentGitHubArtifact(it.id.toString(),it.name,"${it.sizeBytes / 1024 / 1024} МБ")}.orEmpty(),
                githubJobs=page?.jobs?.map { job -> AgentGitHubJob(job.id.toString(),job.name,job.status,job.conclusion.orEmpty(),job.failedSteps.map{step -> "${step.number}. ${step.name}: ${step.conclusion.orEmpty()}"}) }.orEmpty(),
                githubJobsStatus=if(page==null) "Не удалось получить этапы" else "Показано ${page.jobs.size} из ${page.totalCount} задач запуска",
                githubWriteStatus=if(result.isSuccess) "Артефакты получены" else "Не удалось получить артефакты")
        }
    }
    private fun githubJobLog(jobId:String) {
        val repo=selectedRepo() ?: return
        val runId=state.githubSelectedRunId?.toLongOrNull() ?: return
        val id=jobId.toLongOrNull() ?: return
        if(state.githubBusy || state.busy || state.confirmation!=null || state.githubJobs.none{it.id==jobId}) return
        state=state.copy(githubBusy=true,githubJobLog=null,githubJobLogId=jobId)
        uiScope.launch {
            val result=withContext(Dispatchers.IO){runCatching{githubMutations.jobLog(repo,runId,id)}}
            if(selectedRepo()!=repo || state.githubSelectedRunId!=runId.toString() || state.githubJobLogId!=jobId) { state=state.copy(githubBusy=false); return@launch }
            val log=result.getOrNull()
            state=state.copy(githubBusy=false,githubJobLog=log?.let{ if(it.truncated) "[Ограниченный хвост лога]\n"+it.text else it.text } ?: "Лог недоступен или превышает ограничение загрузки.",githubJobLogId=jobId)
        }
    }
    private fun downloadGithubArtifact(artifactId:String) {
        val repo=selectedRepo() ?: return; val runId=state.githubSelectedRunId?.toLongOrNull() ?: return; val id=artifactId.toLongOrNull() ?: return
        if(state.githubBusy || state.busy || state.confirmation!=null || exportSource!=null || importInFlight) return
        state=state.copy(githubBusy=true,githubWriteStatus="Скачивание артефакта…")
        uiScope.launch {
            val result=withContext(Dispatchers.IO) { runCatching {
                val dir=File(filesDir,"artifacts").apply{mkdirs()}
                githubMutations.downloadRunArtifactToFile(repo,runId,id,dir,File(dir,"artifact-$id-${UUID.randomUUID()}.zip"))
            } }
            state=state.copy(githubBusy=false,githubWriteStatus=result.getOrNull()?.let{"ZIP скачан: ${it.name}. Выберите папку для сохранения."} ?: "Ошибка скачивания артефакта")
            result.getOrNull()?.let{ file-> if(exportSource==null && !importInFlight) { exportSource=file;exportLabel=file.name;exportTemp=false;exportPicker.launch(file.name) } }
        }
    }
    private fun selectedRepo(): RepoRef? {
        val split = state.githubSelectedRepo?.split("/") ?: return null
        return if(split.size==2) RepoRef(split[0],split[1]) else null
    }
    private fun githubRuns() {
        val repo = selectedRepo() ?: return
        if(state.githubBusy || state.busy || state.confirmation!=null || importInFlight || exportSource!=null) return
        state=state.copy(githubBusy=true)
        uiScope.launch {
            val result=withContext(Dispatchers.IO) { runCatching { GitHubClient(githubTokens).workflowRuns(repo) } }
            val runs=result.getOrNull()?.map { AgentGitHubRun(it.id.toString(), it.name,it.status,it.conclusion.orEmpty()) }.orEmpty()
            if(selectedRepo()!=repo) { state=state.copy(githubBusy=false); return@launch }
            state=state.copy(githubBusy=false,githubRuns=runs,githubStatus=if(result.isSuccess) "GitHub Actions: данные получены" else "Ошибка чтения Actions",
                githubSelectedRunId=null,githubJobs=emptyList(),githubJobsStatus=null,githubJobLog=null,githubJobLogId=null,githubArtifacts=emptyList())
        }
    }
    private fun githubOverview() {
        val repo = selectedRepo() ?: return
        val base = state.githubBaseBranch.trim(); val dev = state.githubDevBranch.trim()
        if(state.githubBusy || state.busy || state.confirmation!=null || dev.isBlank() || dev.lowercase() in setOf("main","master")) return
        state=state.copy(githubBusy=true,githubOverview=null)
        uiScope.launch {
            val result=withContext(Dispatchers.IO) {
                val adapter=GitHubScopedTools(GitHubClient(githubTokens),repo,dev,base)
                listOf("Issues" to {adapter.issues()}, "Pull requests" to {adapter.pullRequests()}, "Изменения ветки" to {adapter.changes()})
                    .joinToString("\n\n"){ (label,fetch) -> label+":\n"+runCatching{fetch()}.getOrDefault("Не удалось получить данные.") }
            }
            if(selectedRepo()!=repo || state.githubBaseBranch.trim()!=base || state.githubDevBranch.trim()!=dev) {
                state=state.copy(githubBusy=false); return@launch
            }
            state=state.copy(githubBusy=false,githubOverview=result)
        }
    }
    private fun githubExactBuild() {
        val repo = selectedRepo() ?: return
        val branch=state.githubDevBranch.trim(); val workflow=state.githubWorkflow.trim()
        if(state.githubBusy || state.busy || state.confirmation!=null || branch.isBlank() || branch.lowercase() in setOf("main","master") ||
            !workflow.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.ya?ml"))) return
        state=state.copy(githubBusy=true,githubExactBuild=null)
        uiScope.launch {
            val result=withContext(Dispatchers.IO){runCatching{
                val client=GitHubClient(githubTokens)
                val head=client.branchHeadSha(repo,branch)
                val path=".github/workflows/$workflow"
                val previous=buildCoordinator.current()
                if(previous!=null && previous.scope.event=="workflow_dispatch" && previous.scope.repo==repo &&
                    previous.scope.branch==branch && previous.scope.workflow==path && previous.state!=BuildIntentState.ABANDONED){
                    val correlated=buildDispatcher().reconcile(previous.taskId)
                    return@runCatching "Workflow: $workflow\nSHA: ${previous.scope.headSha}\nСостояние: ${correlated.state}" +
                        (correlated.bound?.let{"\nRun #${it.id}, попытка ${it.attempt}"} ?: "") +
                        (if(head.sha!=previous.scope.headSha)"\nВетка изменилась: результат для прежнего SHA." else "") +
                        "\nПроверка сохранённого запуска; POST не повторяется."
                }
                val scope=BuildRunScope(repo,branch,head.sha,path,"push",java.time.Instant.EPOCH)
                val same=previous?.scope?.let{it.repo==repo && it.branch==branch && it.headSha==head.sha && it.workflow==path && it.event=="push"}==true &&
                    previous?.state!=BuildIntentState.ABANDONED
                val intent=if(same) previous!! else {
                    if(previous!=null && previous.state !in setOf(BuildIntentState.SUCCEEDED,BuildIntentState.FAILED,BuildIntentState.ABANDONED))
                        return@runCatching "Уже отслеживается другой запуск. Завершите наблюдение явно, если нужно выбрать новый. Удалённая сборка не будет отменена."
                    buildCoordinator.beginPush(scope,java.time.Instant.now().plusSeconds(600))
                }
                val correlated=buildCoordinator.reconcile(intent.taskId,client.exactWorkflowRuns(intent.scope))
                val current=client.branchHeadSha(repo,branch)
                "Workflow: $workflow\nSHA: ${intent.scope.headSha}\nСостояние: ${correlated.state}" +
                    (correlated.bound?.let{"\nRun #${it.id}, попытка ${it.attempt}"} ?: "") +
                    (if(current.sha!=intent.scope.headSha) "\nВетка изменилась: результат относится к ранее выбранному SHA." else "") +
                    "\nЭто наблюдение; GitHub workflow не запускается повторно."
            }}
            if(selectedRepo()!=repo || state.githubDevBranch.trim()!=branch || state.githubWorkflow.trim()!=workflow) {
                state=state.copy(githubBusy=false);return@launch
            }
            state=state.copy(githubBusy=false,githubExactBuild=result.getOrDefault("Не удалось сохранить или проверить точное наблюдение."))
        }
    }
    private fun abandonBuildObservation() {
        if(state.githubBusy || state.busy || state.confirmation!=null)return
        state=state.copy(githubBusy=true)
        uiScope.launch {
            val result=withContext(Dispatchers.IO){runCatching{
                val existing=buildCoordinator.current() ?: return@runCatching "Нет сохранённого наблюдения."
                if(existing.scope.event!="push")return@runCatching "Нельзя удалить состояние возможного отправленного запуска."
                buildCoordinator.abandonPush(existing.taskId)
                "Наблюдение прекращено; GitHub workflow не отменён."
            }.getOrDefault("Не удалось завершить наблюдение.")}
            state=state.copy(githubBusy=false,githubExactBuild=result)
        }
    }
    private fun githubFile() {
        val repo=selectedRepo() ?: return
        val path=state.githubFilePath.trim()
        if(state.githubBusy || state.busy || state.confirmation!=null || path.isBlank()) return
        state=state.copy(githubBusy=true,githubFileText=null)
        uiScope.launch {
            val result=withContext(Dispatchers.IO) { runCatching { GitHubClient(githubTokens).file(repo,path).bytes.toString(Charsets.UTF_8).take(20000) } }
            state=state.copy(githubBusy=false,githubFileText=result.getOrNull(),githubStatus=if(result.isSuccess) "Файл прочитан" else "Ошибка чтения файла")
        }
    }
    private fun refreshScreenApps() {
        if(state.busy || state.githubBusy || state.screenAppsBusy || state.confirmation!=null) return
        state=state.copy(screenAppsBusy=true)
        uiScope.launch {
            val result=withContext(Dispatchers.IO){runCatching{launchableApps.list()}}
            val rows=result.getOrDefault(emptyList())
            val selected=state.screenSelectedApp?.takeIf{it in rows}
            if(selected==null) VisibleScreenPreviewService.clearSelection()
            state=state.copy(screenAppsBusy=false,screenApps=rows,screenSelectedApp=selected,screenPackage=selected?.packageName.orEmpty(),screenReviewId=if(selected==null)null else state.screenReviewId,screenClickTargets=if(selected==null)emptyList() else state.screenClickTargets,
                screenStatus=if(result.isSuccess) "Выберите приложение из доступных в Android." else "Не удалось прочитать список приложений.")
        }
    }
    private fun refreshWorkspace() {
        uiScope.launch {
            val files=withContext(Dispatchers.IO){ workspaceDir.walkTopDown().maxDepth(8).filter{ it.isFile && !it.name.startsWith(".") && !it.name.endsWith(".part") && it.canonicalPath.startsWith(workspaceDir.canonicalPath+File.separator) }.take(200).map{ AgentWorkspaceFile(it.relativeTo(workspaceDir).invariantSeparatorsPath,it.length()) }.toList() }
            state=state.copy(workspaceFiles=files)
        }
    }
    private fun selectWorkspaceFile(path:String) {
        if(state.workspaceFiles.none{it.path==path}) return
        uiScope.launch {
            val text=withContext(Dispatchers.IO){runCatching{(workspace.execute(WorkspaceAction.Read(path)) as ToolResult.Text).text.take(16000)}.getOrNull()}
            state=state.copy(workspaceSelectedPath=path,workspacePreview=text,workspaceStatus=if(text==null)"Не удалось прочитать файл" else "Предпросмотр маскирует типовые секреты; экспорт копирует оригинальный файл.")
        }
    }
    private fun exportWorkspace() {
        val path=state.workspaceSelectedPath ?: return
        if(state.busy || state.githubBusy || state.confirmation!=null || exportSource!=null || importInFlight || state.workspaceFiles.none{it.path==path})return
        val file=File(workspaceDir,path).canonicalFile
        if(!file.isFile || !file.path.startsWith(workspaceDir.canonicalPath+File.separator))return
        val frozen=runCatching { File.createTempFile("export-", ".tmp", cacheDir).also { tmp -> file.inputStream().use{ inp->tmp.outputStream().use{out->inp.copyTo(out)} } } }.getOrNull() ?: return
        exportSource=frozen;exportLabel=file.name;exportTemp=true;exportPicker.launch(file.name)
    }
    private fun clearChat() {
        if(state.busy || state.githubBusy || state.confirmation!=null || clearingChat) return
        clearingChat=true
        uiScope.launch {
            val ok=withContext(sessionIO) { runCatching { sessions.clear() }.isSuccess }
            clearingChat=false
            if(ok) state=state.copy(messages=emptyList(),draft="")
            else append("Не удалось очистить сохранённую историю.",false,persist=false)
        }
    }
    private fun deviceInfo(): List<String> {
        val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        return listOf(
            "Устройство: ${Build.MANUFACTURER} ${Build.MODEL}",
            "Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}",
            if (Build.VERSION.SDK_INT >= 31) "SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else "SoC: нет данных API",
            "Архитектура: ${Build.SUPPORTED_ABIS.joinToString()}",
            "ОЗУ: ${memory.totalMem / 1024 / 1024} МБ, свободно ${memory.availMem / 1024 / 1024} МБ",
            "Свободно в хранилище: ${filesDir.usableSpace / 1024 / 1024} МБ",
            "GPU/NPU: выполнение на этом устройстве не проверено. Shizuku: не проверен."
        )
    }
    private fun selectedSpec(): ModelSpec = ModelCatalog.models.firstOrNull { it.id==state.embeddedModelId } ?: ModelCatalog.qwen4b
    private fun selectedBackend(): ComputeBackend = if(state.embeddedBackend=="GPU") ComputeBackend.GPU else ComputeBackend.CPU
    private fun verifySelected() {
        val spec=selectedSpec()
        state=state.copy(embeddedInstalled=false,modelTotalBytes=spec.totalBytes,modelDownloadedBytes=0,embeddedStatus="Проверка модели…")
        uiScope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { modelStore.verifiedModel(spec,destroying::get) }.getOrNull() }
            if(file!=null) verifiedSpecs.add(spec.id) else verifiedSpecs.remove(spec.id)
            if(spec.id==state.embeddedModelId) state=state.copy(embeddedInstalled=file!=null,modelDownloadedBytes=if(file!=null) spec.totalBytes else 0,embeddedStatus=if(file!=null) (if(spec==ModelCatalog.npuProbe) "Диагностические веса и SHA-256 подтверждены; можно запустить сравнение" else "Вес и SHA-256 подтверждены; загрузите в память") else "Модель не установлена")
        }
    }
    private fun changeEmbedded(modelId: String, backend: String) {
        if(state.busy || state.embeddedLoading || state.downloadingModel || state.benchmarking || state.testingApi || state.confirmation!=null) return
        getSharedPreferences("settings",MODE_PRIVATE).edit().putString("embeddedModel",modelId).putString("embeddedBackend",backend).apply()
        val old=detachGenieX(); val oldOmni=detachOmni()
        state=state.copy(embeddedModelId=modelId,embeddedBackend=backend,embeddedReady=false,portableCpuReady=false,embeddedLoading=old!=null || oldOmni!=null,benchmarkSummary=null)
        uiScope.launch {
            withContext(Dispatchers.IO) { runCatching { old?.close() }; runCatching { oldOmni?.close() } }
            state=state.copy(embeddedLoading=false)
            verifySelected()
        }
    }
    private fun runHardwareProbe() {
        if(!omniIdle() || selectedSpec()!=ModelCatalog.npuProbe || !state.embeddedInstalled || state.embeddedReady || state.runtimeMode!=AgentRuntimeMode.Embedded) return
        val cancel=AtomicBoolean(false);hardwareProbeCancel=cancel
        val old=detachGenieX();val oldOmni=detachOmni()
        state=state.copy(benchmarking=true,hardwareProbing=true,embeddedReady=false,portableCpuReady=false,benchmarkSummary=null,embeddedStatus="Последовательно проверяем CPU и запрошенный NPU…")
        uiScope.launch {
            val result=withContext(Dispatchers.IO){
                runCatching {
                    old?.close();oldOmni?.close()
                    HardwareProbe.run(applicationContext,modelStore,{cancel.get()||destroying.get()}){hardwareProbeRuntime.set(it)}
                }.getOrNull()
            }
            state=state.copy(benchmarking=false,hardwareProbing=false,embeddedReady=false,portableCpuReady=false,
                benchmarkSummary=result?.let(HardwareProbe::report) ?: "Диагностика не завершена.",
                embeddedStatus=if(cancel.get()) "Диагностика остановлена." else "Проба завершена; аппаратное исполнение NPU не доказано. Выберите основную модель.")
        }
    }
    private fun cancelHardwareProbe() {
        if(!state.hardwareProbing)return
        hardwareProbeCancel.set(true)
        state=state.copy(embeddedStatus="Остановка аппаратной пробы…")
        uiScope.launch(Dispatchers.IO){hardwareProbeRuntime.get()?.let{runCatching{it.stopGeneration()}}}
    }
    private fun benchmarkEmbedded() {
        val model=embedded ?: return
        if(state.busy || state.benchmarking || state.embeddedLoading || state.testingApi || state.confirmation!=null) return
        state=state.copy(benchmarking=true,benchmarkSummary=null)
        uiScope.launch {
            val r=withContext(Dispatchers.IO) { runCatching { model.benchmark(applicationContext) }.getOrNull() }
            val evidence=withContext(Dispatchers.IO){ r?.let{ result -> ModelCatalog.models.firstOrNull{ it.id==result.modelId }?.let{ spec->runCatching{routeStore.record(spec,result)}.getOrNull()} } }
            if(!model.isUsable()) {
                if(embedded===model) detachGenieX()
                state=state.copy(embeddedReady=false,portableCpuReady=false,embeddedStatus=if(RuntimeLease.isOccupied()) "Нативная модель не освободилась; принудительно остановите приложение перед новой загрузкой." else "Загрузите модель снова.")
            }
            state=state.copy(benchmarking=false,benchmarkSummary=r?.copyReport() ?: "Тест завершился ошибкой",routingStatus=if(evidence?.validated==true) "Профиль прошёл тесты и доступен автовыбору." else "Профиль не прошёл все тесты; автовыбор не будет его использовать.")
        }
    }
    private fun client(): ChatClient {
        if (state.runtimeMode == AgentRuntimeMode.Embedded) return omni?.takeIf{it.isAlive()} ?: embedded?.takeIf{it.isUsable()} ?: error("Model not loaded")
        return apiClient()
    }
    private fun apiClient(): ChatClient {
        val raw = state.endpoint.trim().trimEnd('/')
        val url = when {
            raw.endsWith("/v1/chat/completions") -> raw
            raw.endsWith("/v1") -> "$raw/chat/completions"
            else -> "$raw/v1/chat/completions"
        }
        return LocalChatClient(url,state.modelId.trim())
    }
    private fun refreshVerifiedReceipts() {
        uiScope.launch {
            val result=withContext(Dispatchers.IO){runCatching{receiptJournal.readAll()}}
            if(result.isSuccess) {
                val format=java.text.SimpleDateFormat("dd.MM HH:mm:ss",java.util.Locale.getDefault())
                state=state.copy(verifiedReceiptRows=result.getOrThrow().map{ r -> AgentLogRow(format.format(java.util.Date(r.atEpochMs)),"ПОДТВЕРЖДЕНО",r.result) })
            } else {
                logEvent("ERROR","Не удалось прочитать сохранённый журнал подтверждённых действий. Не повторяйте операции без проверки.")
            }
        }
    }
    private fun logEvent(level:String,text:String) {
        val time=java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.getDefault()).format(java.util.Date())
        state=state.copy(logs=(state.logs + AgentLogRow(time,level,SecretRedactor.redact(text))).takeLast(100))
    }
    private fun append(text: String, user: Boolean, persist: Boolean = true) {
        val safe = SecretRedactor.redact(text)
        state = state.copy(messages=(state.messages + AgentChatMessage(UUID.randomUUID().toString(),safe,user)).takeLast(100))
        if(persist) uiScope.launch(sessionIO) { runCatching { sessions.appendChat(if(user) SessionRole.USER else SessionRole.ASSISTANT,safe) } }
    }
    private fun checkpoint(phase: TaskPhase) { uiScope.launch(sessionIO) { runCatching { sessions.checkpoint(phase) } } }
    private fun send(text: String) {
        if (state.busy || state.githubBusy || state.testingApi || state.benchmarking || state.omniProbing || state.embeddedLoading || state.confirmation != null || pending!=null || githubPending!=null || githubBuildPending!=null || snapshotPending!=null || exportSource!=null || importInFlight || clearingChat || text.isBlank()) return
        val history=state.messages.takeLast(12).map {
            val value=if(!it.fromUser && it.text.startsWith(DIRECT_RESULT_PREFIX)) "Локальный инструмент чтения завершён; данные не добавлены в историю модели." else it.text
            ChatMessage(if(it.fromUser) "user" else "assistant",value)
        }
        append(text, true)
        state = state.copy(draft = "")
        val direct = DirectReadTools.recognize(text)
        if (direct != null) {
            perform(null, allowPause=false, operationTitle="Локальный инструмент чтения") { cancel ->
                val result = DirectReadTools.run(text, workspace, safeTerminal, cancel::get)
                    ?: return@perform AgentTurn(AgentTurn.Kind.ERROR, "Запрос не распознан.")
                AgentTurn(if(result.success) AgentTurn.Kind.FINAL else AgentTurn.Kind.ERROR,
                    DIRECT_RESULT_PREFIX + result.text)
            }
            return
        }
        if(state.runtimeMode==AgentRuntimeMode.Embedded && state.autoRouting && omni==null) {
            val choices=MeasuredModelSelector.ranked(text,ModelCatalog.models.filter{it.id in verifiedSpecs},routeStore.records())
            val decision=choices.firstOrNull()
            if(decision!=null) {
                val current=embedded
                state=state.copy(routingStatus=decision.reason)
                if(current==null || current.modelId!=decision.spec.id || current.requestedBackend!=decision.backend) {
                    routeLoadThenRun(choices,text,history)
                    return
                }
            } else state=state.copy(routingStatus="Нет проверенных установленных профилей для автовыбора; используется ручной.")
        }
        val c = try { client() } catch (_:Exception) {
            if(omni?.isAlive()==false) { val dead=detachOmni(); state=state.copy(embeddedReady=false,portableCpuReady=false,embeddedStatus="Процесс Omni остановлен"); uiScope.launch(Dispatchers.IO){runCatching{dead?.close()}} }
            append(if (state.runtimeMode == AgentRuntimeMode.Embedded) "Откройте «Модели», скачайте и загрузите модель." else "Выберите идентификатор модели и адрес локального API в Настройках. Подключение не подтверждено.", false); return
        }
        run(text, c, history)
    }
    private fun routeLoadThenRun(choices: List<RouteDecision>,text:String,history:List<ChatMessage>) {
        val first=choices.firstOrNull() ?: return
        state=state.copy(embeddedLoading=true,embeddedReady=false,portableCpuReady=false,embeddedStatus="Автовыбор: загрузка ${first.spec.label}…",embeddedModelId=first.spec.id,embeddedBackend=first.backend.name,modelTotalBytes=first.spec.totalBytes)
        val old=detachGenieX()
        uiScope.launch {
            val result=withContext(Dispatchers.IO){
                runCatching { old?.close() }
                var matched: Pair<RouteDecision,EmbeddedGenieX>?=null
                for(decision in choices.take(2)) {
                    val candidate=runCatching{EmbeddedGenieX.open(applicationContext,modelStore,decision.spec,decision.backend,cancelled=destroying::get)}.getOrNull()
                    if(candidate!=null && adoptGenieX(candidate)){matched=decision to candidate;break}
                }
                matched
            }
            val chosen=result?.first ?: first
            val loaded=result?.second
            state=state.copy(embeddedLoading=false,embeddedReady=loaded!=null,embeddedInstalled=true,embeddedModelId=chosen.spec.id,embeddedBackend=chosen.backend.name,modelTotalBytes=chosen.spec.totalBytes,routingStatus=if(loaded!=null) chosen.reason else "Все проверенные варианты загрузки недоступны сейчас",embeddedStatus=if(loaded!=null)"Выбран профиль ${chosen.spec.label} / ${chosen.backend.name}" else if(RuntimeLease.isOccupied()) "Нативная загрузка не завершена или освобождение не подтверждено. Принудительно остановите приложение перед новой загрузкой." else "Не удалось загрузить проверенный профиль при текущем состоянии памяти")
            if(loaded==null) append("Автовыбор не смог загрузить профиль. Попробуй освободить память или выбрать модель вручную.",false)
            else run(text,loaded,history)
        }
    }
    private fun run(text: String, c: ChatClient, history: List<ChatMessage>) {
        val repo=selectedRepo()
        val adapter = if(state.githubAgentEnabled && state.githubLogin!=null && repo!=null) {
            runCatching { GitHubScopedTools(GitHubClient(githubTokens),repo,state.githubDevBranch.trim(),state.githubBaseBranch.trim(),state.githubWorkflow.trim(),buildDispatcher()) }.getOrNull()
        } else null
        val taskId=UUID.randomUUID().toString()
        val loop = BoundedAgentLoop(c, workspace, maxTokensPerStep=(c as? OmniWorkerClient)?.maxOutputTokens ?: 700, scopedTools=adapter,receiptTaskId=taskId,receiptSink={receiptJournal.record(it)},terminal=safeTerminal)
        perform(loop,resumeTaskId=taskId) { cancel -> loop.run(text, cancelled=cancel::get,history=history,paused=pauseFlag::get) }
    }
    private fun perform(loop: BoundedAgentLoop?, allowPause:Boolean=true, resumeTaskId:String?=null, operationTitle:String="Локальный запрос", action: (AtomicBoolean) -> AgentTurn) {
        val cancel = AtomicBoolean(false)
        stopped = cancel
        stopTask = null
        pauseFlag=AtomicBoolean(false)
        val tid=resumeTaskId ?: UUID.randomUUID().toString()
        activeTaskId=tid
        activeUsesRuntime=loop!=null
        activeLoop=loop
        state = state.copy(busy=true,paused=false,pauseAvailable=allowPause,activeTaskTitle=operationTitle,confirmation=null,
            tasks=(if(resumeTaskId!=null && state.tasks.any{it.id==tid}) state.tasks.map{if(it.id==tid)it.copy(state="Выполняется") else it} else (listOf(AgentTaskRow(tid,operationTitle,if(loop==null) "Чтение без модели" else "Модель и инструменты","Выполняется"))+state.tasks).take(30)))
        logEvent("INFO","Задача запущена: ${if(loop==null) "локальный инструмент чтения" else if(state.runtimeMode==AgentRuntimeMode.Embedded) state.embeddedModelId else "localhost"}")
        checkpoint(TaskPhase.RUNNING)
        job = uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { action(cancel) } catch (_:Exception) { AgentTurn(AgentTurn.Kind.ERROR,"Операция завершилась ошибкой") }
            }
            val stopFinished = withTimeoutOrNull(6_000L) { stopTask?.join(); true } ?: false
            if (destroying.get() || activeTaskId != tid) {
                result.confirmation?.let { loop?.reject(it.token) }
                return@launch
            }
            if (!stopFinished || embedded?.isUsable()==false) {
                detachGenieX()?.requestShutdown()
                state=state.copy(embeddedReady=false,portableCpuReady=false,embeddedStatus=if(RuntimeLease.isOccupied())
                    "Освобождение нативной модели не подтверждено. Если загрузка недоступна, принудительно остановите приложение в настройках Android и откройте снова."
                    else "Нативная модель остановлена; загрузите её снова.")
                if(RuntimeLease.isOccupied()) append("Нативная операция больше не ожидается, но освобождение памяти не подтверждено. При необходимости принудительно остановите приложение в настройках Android.",false)
            }
            activeLoop=null
            for(verified in result.verifiedActionResults) { append("Подтверждённый результат: $verified",false); logEvent("INFO","Подтверждённое действие завершено") }
            if(result.verifiedActionResults.isNotEmpty()) refreshVerifiedReceipts()
            if(result.receiptPersistenceFailed) append("Действие выполнено, но постоянный журнал не сохранился. Проверьте результат перед повтором.", false)
            if(omni?.isAlive()==false) { val dead=detachOmni(); withContext(Dispatchers.IO){runCatching{dead?.close()}}; state=state.copy(embeddedReady=false,portableCpuReady=false,embeddedStatus="Процесс Omni остановлен; загрузите модель снова") }
            if (cancel.get()) {
                result.confirmation?.let { loop?.reject(it.token) }
                state=state.copy(busy=false,paused=false,pauseAvailable=false,activeTaskTitle=null,tasks=state.tasks.map{if(it.id==tid)it.copy(state="Остановлена") else it})
                logEvent("INFO","Задача остановлена")
                checkpoint(TaskPhase.INTERRUPTED)
                append("Задача остановлена. Если запись уже завершилась до остановки, она сохранена.",false)
                return@launch
            }
            state = state.copy(busy=false,paused=false,pauseAvailable=false,activeTaskTitle=null,tasks=state.tasks.map{if(it.id==tid)it.copy(state=when(result.kind){AgentTurn.Kind.NEEDS_CONFIRMATION->"Ожидание";AgentTurn.Kind.ERROR->"Ошибка";AgentTurn.Kind.PARTIAL->"Лимит шагов";else->"Завершена"}) else it})
            logEvent(if(result.kind==AgentTurn.Kind.ERROR)"ERROR" else "INFO","Результат задачи: ${result.kind}")
            refreshWorkspace()
            when(result.kind) {
                AgentTurn.Kind.NEEDS_CONFIRMATION -> {
                    val req = result.confirmation ?: return@launch
                    val activeLoop=loop ?: error("Read-only operation cannot propose a mutation")
                    pending = Pending(req.token,activeLoop,tid)
                    checkpoint(TaskPhase.AWAITING_CONFIRMATION)
                    showConfirmation(AgentConfirmation(req.token,"Подтверждение действия",req.summary))
                }
                else -> { checkpoint(when(result.kind){AgentTurn.Kind.ERROR->TaskPhase.FAILED;AgentTurn.Kind.PARTIAL->TaskPhase.INTERRUPTED;else->TaskPhase.COMPLETED}); if(result.text !in result.verifiedActionResults) append(result.text,false) }
            }
        }
    }
    // A queued click from an older dialog cannot approve/reject a newer pending operation.
    // The opaque request token is not displayed, persisted, or included in model messages.
    private fun matchesConfirmation(id: String): Boolean =
        matchesConfirmationIdentity(id,state.confirmation?.id,pending?.token,githubPending?.token ?: githubBuildPending?.taskId?.toString() ?: snapshotPending?.token)

    private fun showConfirmation(confirmation: AgentConfirmation) {
        confirmationExpiryJob?.cancel()
        state = state.copy(confirmation = confirmation)
        val id = confirmation.id
        confirmationExpiryJob = uiScope.launch {
            delay(120_000L)
            expireConfirmation(id)
        }
    }

    private fun expireConfirmation(id: String) {
        if (!matchesConfirmation(id)) return
        confirmationExpiryJob = null
        val expiredTask = pending?.takeIf { it.token == id }
        val expiredGithub = githubPending?.takeIf { it.token == id }
        val expiredBuild=githubBuildPending?.takeIf{it.taskId.toString()==id}
        val expiredSnapshot=snapshotPending?.takeIf{it.token==id}
        if(expiredBuild!=null)cancelDurablePreview()
        if(expiredSnapshot!=null)rejectSnapshotPreview()
        expiredTask?.let { it.loop.reject(it.token); pending = null }
        expiredGithub?.let { githubMutations.rejectPreview(it.token); githubPending = null }
        state = state.copy(
            confirmation = null,
            tasks = state.tasks.map { if (it.id == expiredTask?.taskId) it.copy(state = "Истекло") else it },
            githubWriteStatus = if (expiredGithub != null || expiredBuild!=null || expiredSnapshot!=null) "Срок подтверждения истёк. Подготовьте действие заново." else state.githubWriteStatus
        )
        checkpoint(TaskPhase.INTERRUPTED)
        append("Срок подтверждения истёк. Действие не выполнено; подготовьте его заново.", false)
    }

    private fun rejectConfirmation(id: String) {
        if (!matchesConfirmation(id)) return
        confirmationExpiryJob?.cancel()
        confirmationExpiryJob = null
        val rejected = pending
        rejected?.let { it.loop.reject(it.token) }
        githubPending?.let { githubMutations.rejectPreview(it.token) }
        cancelDurablePreview()
        rejectSnapshotPreview()
        pending = null
        githubPending = null
        state = state.copy(confirmation = null, tasks = state.tasks.map {
            if (it.id == rejected?.taskId) it.copy(state = "Отменена") else it
        })
        checkpoint(TaskPhase.INTERRUPTED)
        append("Действие отменено.", false)
    }

    private fun confirm(id: String) {
        if (!matchesConfirmation(id)) return
        confirmationExpiryJob?.cancel()
        confirmationExpiryJob = null
        if(listOf(pending!=null,githubPending!=null,githubBuildPending!=null,snapshotPending!=null).count{it}>1) {
            pending?.let{it.loop.reject(it.token)}; githubPending?.let{githubMutations.rejectPreview(it.token)}
            pending=null;githubPending=null;cancelDurablePreview();rejectSnapshotPreview();state=state.copy(confirmation=null)
            append("Конфликт подтверждений. Оба действия отменены.",false);return
        }
        snapshotPending?.takeIf{it.token==id}?.let{confirmSnapshot(it);return}
        githubBuildPending?.takeIf{it.taskId.toString()==id}?.let{confirmDurableDispatch(it);return}
        githubPending?.takeIf { it.token == id }?.let { confirmGithub(it); return }
        val p = pending?.takeIf { it.token == id } ?: return
        pending=null
        state=state.copy(confirmation=null)
        perform(p.loop,resumeTaskId=p.taskId) { cancel -> p.loop.confirmAndContinue(p.token, cancel::get, pauseFlag::get) }
    }
    private fun stop() {
        if(!state.busy) return
        val cancel = stopped ?: return
        if(!cancel.compareAndSet(false,true)) return
        pauseFlag.set(false)
        state = state.copy(activeTaskTitle="Остановка…")
        val loop=activeLoop
        if(activeUsesRuntime) {
            // Request terminal native shutdown immediately, independent of transport cancellation.
            val native=embedded.takeIf{state.runtimeMode==AgentRuntimeMode.Embedded}
            native?.requestShutdown()
            stopTask = uiScope.launch(Dispatchers.IO) { loop?.cancelTransport(); native?.let { active -> runCatching { active.stopGeneration() } }; omni?.let { active -> runCatching { active.stop() } } }
        }
    }
    private fun removeModel() {
        if(state.busy || state.downloadingModel || state.embeddedLoading || state.benchmarking || state.testingApi || state.confirmation!=null) return
        val spec=selectedSpec()
        val old=detachGenieX(); val oldOmni=detachOmni()
        state=state.copy(embeddedLoading=true,embeddedReady=false,portableCpuReady=false)
        uiScope.launch {
            val ok=withContext(Dispatchers.IO){ runCatching { old?.close(); oldOmni?.close(); modelStore.remove(spec) }.getOrDefault(false) }
            verifiedSpecs.remove(spec.id)
            state=state.copy(embeddedLoading=false,embeddedInstalled=false,modelDownloadedBytes=0,embeddedStatus=if(ok)"Модель удалена" else "Не удалось удалить все файлы")
            logEvent(if(ok)"INFO" else "ERROR","Удаление модели: ${spec.label}")
        }
    }
    private fun downloadModel() {
        if(state.downloadingModel || state.embeddedLoading || state.busy) return
        val spec=selectedSpec()
        downloadStop = AtomicBoolean(false)
        state = state.copy(downloadingModel=true,modelTotalBytes=spec.totalBytes,modelDownloadedBytes=0L,embeddedStatus="Загрузка…")
        val cancel = downloadStop
        uiScope.launch {
            var latest = 0L
            val success = withContext(Dispatchers.IO) { runCatching {
                modelStore.download(spec, { cancel.get() || destroying.get() }) { done,total ->
                    if (cancel.get()) throw java.io.IOException("Cancelled")
                    if (done<latest || done-latest >= 8_000_000L || done==total) { latest = done; uiScope.launch { state = state.copy(modelDownloadedBytes=done, modelTotalBytes=total) } }
                }
            }.isSuccess }
            if(success) verifiedSpecs.add(spec.id)
            logEvent(if(success)"INFO" else "ERROR","Загрузка ${spec.label}: ${if(success)"SHA-256 проверен" else "не завершена"}")
            state = state.copy(downloadingModel=false,embeddedInstalled=success,embeddedStatus=if (success) "Все файлы скачаны, размер и SHA-256 подтверждены" else if(cancel.get()) "Загрузка остановлена. Нажмите «Скачать» для продолжения." else "Загрузка не завершена. Повторите попытку; пригодная часть будет использована.")
        }
    }
    private fun loadEmbedded() {
        if (!state.embeddedInstalled || state.embeddedLoading || state.downloadingModel || state.busy || state.benchmarking || state.testingApi || state.confirmation!=null) return
        if(!selectedSpec().canLoad) {state=state.copy(embeddedStatus=selectedSpec().reason);return}
        val spec=selectedSpec(); val backend=selectedBackend()
        val oldOmni=detachOmni(); val old=detachGenieX()
        state = state.copy(embeddedLoading=true,embeddedReady=false,portableCpuReady=false,embeddedStatus="Загрузка в память…")
        uiScope.launch {
            val resolved = withContext(Dispatchers.IO) { runCatching { old?.close(); oldOmni?.close(); EmbeddedGenieX.open(applicationContext,modelStore,spec,backend,cancelled=destroying::get).takeIf { adoptGenieX(it) } }.getOrNull() }
            if(resolved!=null) verifiedSpecs.add(spec.id)
            state = state.copy(embeddedLoading=false,embeddedReady=resolved != null,embeddedStatus=if(resolved != null) "Модель загружена; запрошен ${backend.name}, фактическое ускорение не доказано" else if(RuntimeLease.isOccupied()) "Нативная загрузка не завершена или освобождение не подтверждено. Принудительно остановите приложение перед новой загрузкой." else "Не удалось загрузить модель. Проверьте память и совместимость")
        }
    }
    private fun omniIdle() = !state.busy && !state.githubBusy && !state.embeddedLoading && !state.downloadingModel && !state.benchmarking && !state.omniProbing && !state.testingApi && state.confirmation==null
    private fun probeOmni() {
        if(!omniIdle() || state.runtimeMode!=AgentRuntimeMode.Embedded || state.embeddedReady) return
        val old=detachGenieX(); val oldOmni=detachOmni()
        state=state.copy(omniProbing=true,embeddedLoading=true,embeddedReady=false,portableCpuReady=false,omniProven=false,omniProbeStatus="Проверка установленного runtime…")
        uiScope.launch {
            val result=withContext(Dispatchers.IO) {
                runCatching { old?.close(); oldOmni?.close(); OmniWorkerClient.probe(applicationContext,destroying::get) }.getOrNull()
            }
            state=state.copy(omniProbing=false,embeddedLoading=false,omniProven=result?.available==true,omniProbeStatus=if(result?.available==true) "Нативный CPU-процесс запустился; инференс ещё не проверен" else "Не удалось запустить нативный процесс: ${result?.status ?: "ошибка"}")
        }
    }
    private fun loadOmni() {
        if(!omniIdle() || state.runtimeMode!=AgentRuntimeMode.Embedded || state.embeddedReady || !state.embeddedInstalled) return
        val spec=selectedSpec()
        val portable=spec==ModelCatalog.qwen4b
        if(!portable && spec!=ModelCatalog.minicpm2b && spec!=ModelCatalog.minicpmLco) return
        if(spec==ModelCatalog.minicpmLco) { state=state.copy(embeddedStatus="LES CPU пока несовместим; запуск отключён."); return }
        if(!portable && !state.omniProven) return
        // Explicit choice only; never attempt a second runtime while ownership is uncertain.
        if(RuntimeLease.isOccupied() && embedded==null && omni==null) {
            state=state.copy(embeddedStatus="Освобождение нативного runtime не подтверждено. Принудительно остановите приложение перед новой загрузкой.")
            return
        }
        val old=detachGenieX(); val oldOmni=detachOmni()
        var probeOk=state.omniProven
        state=state.copy(embeddedLoading=true,embeddedReady=false,portableCpuReady=false,embeddedBackend="CPU",
            embeddedStatus=if(portable) "Проверка весов и запуск совместимого CPU…" else "Проверка весов и запуск Omni…",benchmarkSummary=null)
        uiScope.launch {
            val result=withContext(Dispatchers.IO) {
                runCatching {
                    old?.close(); oldOmni?.close()
                    check(!RuntimeLease.isOccupied()) { "Native runtime already active" }
                    if(portable && !probeOk) {
                        probeOk=OmniWorkerClient.probe(applicationContext,destroying::get).available
                        check(probeOk) { "Portable CPU runtime probe failed" }
                    }
                    OmniWorkerClient.open(applicationContext,modelStore,spec,allowHeavyTrial=false,smokeEvidence=null,cancelled=destroying::get).also {
                        adoptOmni(it)
                    }
                }
            }
            val ready=result.isSuccess && omni?.isAlive()==true
            state=state.copy(embeddedLoading=false,embeddedReady=ready,portableCpuReady=portable && ready,omniProven=probeOk,
                omniProbeStatus=if(portable && ready) "Совместимый CPU-runtime запущен. Инференс на этом устройстве ещё не проверен." else if(portable && !probeOk) "Не удалось проверить совместимый CPU-runtime." else state.omniProbeStatus,
                routingStatus=if(portable && ready) "Ручной выбор: совместимый CPU, без GenieX GPU/NPU" else state.routingStatus,
                embeddedStatus=if(ready && portable) "Совместимый CPU: Qwen3 4B загружена; качество и скорость на устройстве ещё не измерены"
                    else if(ready) "Omni CPU: модель загружена; качество и скорость ещё не измерены"
                    else if(RuntimeLease.isOccupied()) "Освобождение нативного runtime не подтверждено. Принудительно остановите приложение перед новой загрузкой."
                    else if(portable) "Не удалось загрузить совместимый CPU. Проверьте свободную ОЗУ и повторите попытку."
                    else "Не удалось загрузить Omni. Проверьте свободную ОЗУ, выполните пробу и тест 2B повторно.")
        }
    }
    private fun testOmni() {
        val active=omni ?: return
        if(!omniIdle() || state.runtimeMode!=AgentRuntimeMode.Embedded || !active.isAlive()) return
        state=state.copy(benchmarking=true,benchmarkSummary=null)
        uiScope.launch {
            val evidence=withContext(Dispatchers.IO) { runCatching { active.runSmokeTest() }.getOrNull() }
            val is2b=active.modelId==ModelCatalog.minicpm2b.id
            if(is2b) omniEvidence=evidence?.takeIf{it.passed && it.modelId==ModelCatalog.minicpm2b.id && it.modelSha256==ModelCatalog.minicpm2b.sha256}
            val alive=active.isAlive()
            if(!alive) { val dead=detachOmni(); withContext(Dispatchers.IO){runCatching{dead?.close()}} }
            state=state.copy(benchmarking=false,embeddedReady=alive,portableCpuReady=alive && active.modelId==ModelCatalog.qwen4b.id,omni2bVerified=omniEvidence!=null,
                benchmarkSummary=evidence?.copyReport() ?: "Тест завершился ошибкой",
                omniProbeStatus=if(evidence?.passed==true) "Фактический CPU-инференс подтверждён: ${active.modelId}" else "Контрольный ответ не прошёл проверку")
        }
    }
    private fun testApi() {
        if(state.busy || state.githubBusy || state.testingApi || state.embeddedLoading || state.benchmarking || state.confirmation!=null || exportSource!=null || importInFlight) return
        val c = try { apiClient() } catch (_:Exception) {state = state.copy(backendStatus="Проверьте адрес и ID модели");return}
        val snapshot = state.endpoint to state.modelId
        state = state.copy(testingApi=true,backendStatus="Проверка…")
        job = uiScope.launch {
            val status = withContext(Dispatchers.IO) {
                val started = System.nanoTime()
                try {
                    val reply = c.complete(listOf(ChatMessage("user","Ответь одним словом OK.")),32)
                    if (reply.content.isBlank()) "Сервер ответил пустым текстом"
                    else "Локальное API ответило за ${(System.nanoTime()-started)/1_000_000} мс. CPU/GPU/NPU не определён."
                } catch (_:Exception) {"Локальное API не ответило. Проверьте запуск модели и адрес."}
            }
            if(snapshot == (state.endpoint to state.modelId)) state = state.copy(testingApi=false,backendStatus=status)
            else state = state.copy(testingApi=false)
        }
    }
    override fun onDestroy() {
        VisibleScreenPreviewService.clearSelection()
        destroying.set(true)
        val oldOmni=detachOmni(); val old=detachGenieX()
        stopped?.set(true); downloadStop.set(true);hardwareProbeCancel.set(true);snapshotCancel.set(true)
        val activeProbe=hardwareProbeRuntime.get()
        old?.requestShutdown()
        activeProbe?.requestShutdown()
        val loop=activeLoop
        val unclaimedBuild=githubBuildPending
        val unclaimedSnapshot=snapshotPending
        githubBuildPending=null
        snapshotPending=null
        pending?.let { it.loop.reject(it.token) }; githubPending?.let { githubMutations.rejectPreview(it.token) }
        uiScope.cancel()
        Thread { runCatching{unclaimedSnapshot?.let{snapshotImporter.reject(it.token)}};runCatching{unclaimedBuild?.let{buildDispatcher().cancel(it)}};runCatching{loop?.cancelTransport()}; runCatching { oldOmni?.close() } }.start()
        super.onDestroy()
    }
}
