package io.localcodex.agent

import android.os.Bundle
import android.os.Build
import android.app.ActivityManager
import io.localcodex.agent.accessibility.VisibleScreenPreviewService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.localcodex.agent.core.*
import io.localcodex.agent.ui.*
import io.localcodex.agent.runtime.*
import io.localcodex.agent.github.*
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var state by mutableStateOf(AgentUiState())
    private var job: Job? = null
    private var stopTask: Job? = null
    private var stopped: AtomicBoolean? = null
    private var pending: Pending? = null
    private lateinit var workspace: WorkspaceTools
    private lateinit var modelStore: ModelStore
    private lateinit var githubTokens: AndroidKeystoreTokenStore
    @Volatile private var embedded: EmbeddedGenieX? = null
    private var downloadStop = AtomicBoolean(false)
    private data class Pending(val token: String, val loop: BoundedAgentLoop)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val path = File(filesDir, "workspace").apply { mkdirs() }
        workspace = WorkspaceTools(path)
        modelStore = ModelStore(File(filesDir, "models"))
        githubTokens = AndroidKeystoreTokenStore(applicationContext)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        state = state.copy(deviceDetails = deviceInfo(), githubTokenStored = runCatching { githubTokens.token()!=null }.getOrDefault(false), endpoint = prefs.getString("endpoint", "http://127.0.0.1:8080") ?: "", modelId = prefs.getString("model", "") ?: "", darkTheme = prefs.getBoolean("dark", true))
        uiScope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { modelStore.verifiedModel(ModelCatalog.qwen15b) }.getOrNull() }
            state = state.copy(embeddedInstalled=file != null,embeddedStatus=if(file != null) "SHA-256 проверен; модель не загружена в память" else "Модель не установлена")
        }
        setContent {
            MaterialTheme(colorScheme = if(state.darkTheme) darkColorScheme() else lightColorScheme()) {
                AgentScreen(state, AgentScreenActions(
                    onPageChange = { state = state.copy(page = it) },
                    onDraftChange = { state = state.copy(draft = it) },
                    onSend = { send(it) },
                    onStop = { stop() },
                    onConfirm = { confirm() },
                    onReject = { pending?.let { it.loop.reject(it.token) }; pending = null; state = state.copy(confirmation = null); append("Действие отменено.", false) },
                    onThemeChange = { state = state.copy(darkTheme = it); prefs.edit().putBoolean("dark",it).apply() },
                    onCompactChange = { state = state.copy(compactBubbles = it) },
                    onTaskOpen = { state = state.copy(page = AgentPage.TaskDetails, selectedTask = it) },
                    onEndpointChange = { state = state.copy(endpoint = it, backendStatus = "Локальный сервер не проверен"); prefs.edit().putString("endpoint",it).apply() },
                    onModelIdChange = { state = state.copy(modelId = it, backendStatus = "Локальный сервер не проверен"); prefs.edit().putString("model",it).apply() },
                    onTestApi = { testApi() },
                    onRuntimeModeChange = { state = state.copy(runtimeMode = it) },
                    onDownloadModel = { downloadModel() },
                    onCancelDownload = { downloadStop.set(true); state = state.copy(embeddedStatus = "Остановка загрузки…") },
                    onLoadEmbeddedModel = { loadEmbedded() },
                    onGitHubConnect = { credential -> connectGithub(credential) },
                    onGitHubTest = { connectGithub(null) },
                    onGitHubDisconnect = { githubTokens.clear(); state = state.copy(githubTokenStored=false, githubLogin=null,githubStatus="GitHub отключён",githubRepos=emptyList(),githubSelectedRepo=null,githubRuns=emptyList(),githubFileText=null) },
                    onGitHubSelectRepo = { repo -> state = state.copy(githubSelectedRepo=repo.fullName, githubRuns=emptyList(),githubFileText=null); githubRuns() },
                    onGitHubRefreshRuns = { githubRuns() },
                    onGitHubFilePathChange = { state = state.copy(githubFilePath=it,githubFileText=null) },
                    onGitHubReadFile = { githubFile() },
                    onOpenAccessibilitySettings = { VisibleScreenPreviewService.openAccessibilitySettings(this@MainActivity) },
                    onScreenPackageChange = { VisibleScreenPreviewService.clearSelection(); state = state.copy(screenPackage=it,screenPreview=null,screenStatus="Предпросмотр не подготовлен") },
                    onPrepareScreenPreview = { val ok = VisibleScreenPreviewService.prepareManualPreview(state.screenPackage.trim()); state = state.copy(screenStatus=if(ok) "Откройте выбранное приложение и нажмите системную кнопку специальных возможностей в течение 60 сек." else "Сервис недоступен либо выбранное приложение не разрешено.",screenPreview=null) },
                    onConsumeScreenPreview = { val p = VisibleScreenPreviewService.consumePreview(); state = state.copy(screenPreview=p?.lines?.joinToString("\n"), screenStatus=if(p==null) "Нет доступного снимка. Повторите ручную подготовку." else "Получен локальный предпросмотр ${p.packageName}; не отправляется модели.") },
                    onClearScreenPreview = { VisibleScreenPreviewService.clearSelection(); state=state.copy(screenPreview=null,screenStatus="Предпросмотр очищен") }
                ))
            }
        }
    }

    private fun connectGithub(credential: String?) {
        if(state.githubBusy) return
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
    private fun selectedRepo(): RepoRef? {
        val split = state.githubSelectedRepo?.split("/") ?: return null
        return if(split.size==2) RepoRef(split[0],split[1]) else null
    }
    private fun githubRuns() {
        val repo = selectedRepo() ?: return
        if(state.githubBusy) return
        state=state.copy(githubBusy=true)
        uiScope.launch {
            val result=withContext(Dispatchers.IO) { runCatching { GitHubClient(githubTokens).workflowRuns(repo) } }
            state=state.copy(githubBusy=false,githubRuns=result.getOrNull()?.map { AgentGitHubRun(it.id.toString(), it.name,it.status,it.conclusion.orEmpty()) }.orEmpty(),githubStatus=if(result.isSuccess) "GitHub Actions: данные получены" else "Ошибка чтения Actions")
        }
    }
    private fun githubFile() {
        val repo=selectedRepo() ?: return
        val path=state.githubFilePath.trim()
        if(state.githubBusy || path.isBlank()) return
        state=state.copy(githubBusy=true,githubFileText=null)
        uiScope.launch {
            val result=withContext(Dispatchers.IO) { runCatching { GitHubClient(githubTokens).file(repo,path).bytes.toString(Charsets.UTF_8).take(20000) } }
            state=state.copy(githubBusy=false,githubFileText=result.getOrNull(),githubStatus=if(result.isSuccess) "Файл прочитан" else "Ошибка чтения файла")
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
    private fun client(): ChatClient {
        if (state.runtimeMode == AgentRuntimeMode.Embedded) return embedded ?: error("Model not loaded")
        val raw = state.endpoint.trim().trimEnd('/')
        val url = when {
            raw.endsWith("/v1/chat/completions") -> raw
            raw.endsWith("/v1") -> "$raw/chat/completions"
            else -> "$raw/v1/chat/completions"
        }
        return LocalChatClient(url,state.modelId.trim())
    }
    private fun append(text: String, user: Boolean) {
        state = state.copy(messages=(state.messages + AgentChatMessage(UUID.randomUUID().toString(),text,user)).takeLast(100))
    }
    private fun send(text: String) {
        if (state.busy || state.testingApi || state.confirmation != null || text.isBlank()) return
        append(text, true)
        state = state.copy(draft = "")
        val c = try { client() } catch (_:Exception) {
            append(if (state.runtimeMode == AgentRuntimeMode.Embedded) "Откройте «Модели», скачайте и загрузите модель." else "Выберите идентификатор модели и адрес локального API в Настройках. Подключение не подтверждено.", false); return
        }
        run(text, c)
    }
    private fun run(text: String, c: ChatClient) {
        val loop = BoundedAgentLoop(c, workspace)
        perform(loop) { cancel -> loop.run(text, cancelled=cancel::get) }
    }
    private fun perform(loop: BoundedAgentLoop, action: (AtomicBoolean) -> AgentTurn) {
        val cancel = AtomicBoolean(false)
        stopped = cancel
        stopTask = null
        state = state.copy(busy=true,activeTaskTitle="Локальный запрос",confirmation=null)
        job = uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { action(cancel) } catch (_:Exception) { AgentTurn(AgentTurn.Kind.ERROR,"Операция завершилась ошибкой") }
            }
            stopTask?.join()
            if (cancel.get()) {
                result.confirmation?.let { loop.reject(it.token) }
                state=state.copy(busy=false,activeTaskTitle=null)
                append("Задача остановлена. Если запись уже завершилась до остановки, она сохранена.",false)
                return@launch
            }
            state = state.copy(busy=false,activeTaskTitle=null)
            when(result.kind) {
                AgentTurn.Kind.NEEDS_CONFIRMATION -> {
                    val req = result.confirmation ?: return@launch
                    pending = Pending(req.token,loop)
                    state = state.copy(confirmation = AgentConfirmation("Подтверждение записи",req.summary))
                }
                else -> { append(result.text,false) }
            }
        }
    }
    private fun confirm() {
        val p = pending ?: return
        pending=null
        perform(p.loop) { cancel -> p.loop.confirm(p.token, cancel::get) }
    }
    private fun stop() {
        if(!state.busy) return
        val cancel = stopped ?: return
        if(!cancel.compareAndSet(false,true)) return
        state = state.copy(activeTaskTitle="Остановка…")
        stopTask = uiScope.launch(Dispatchers.IO) { embedded?.let { active -> runCatching { active.stopGeneration() } } }
    }
    private fun downloadModel() {
        if(state.downloadingModel || state.embeddedLoading || state.busy) return
        downloadStop = AtomicBoolean(false)
        state = state.copy(downloadingModel=true,modelDownloadedBytes=0L,embeddedStatus="Загрузка…")
        val cancel = downloadStop
        uiScope.launch {
            var latest = 0L
            val success = withContext(Dispatchers.IO) { runCatching {
                modelStore.download(ModelCatalog.qwen15b, cancel::get) { done,total ->
                    if (cancel.get()) throw java.io.IOException("Cancelled")
                    if (done-latest >= 8_000_000L || done==total) { latest = done; uiScope.launch { state = state.copy(modelDownloadedBytes=done, modelTotalBytes=total) } }
                }
            }.isSuccess }
            state = state.copy(downloadingModel=false,embeddedInstalled=success,embeddedStatus=if (success) "Модель скачана, размер и SHA-256 подтверждены" else if(cancel.get()) "Загрузка отменена" else "Загрузка не удалась или контрольная сумма не совпала")
        }
    }
    private fun loadEmbedded() {
        if (!state.embeddedInstalled || state.embeddedLoading || state.downloadingModel || state.busy) return
        state = state.copy(embeddedLoading=true,embeddedStatus="Загрузка в память…")
        uiScope.launch {
            val resolved = withContext(Dispatchers.IO) { runCatching { embedded?.close(); EmbeddedGenieX.open(applicationContext,modelStore) }.getOrNull() }
            embedded = resolved
            state = state.copy(embeddedLoading=false,embeddedReady=resolved != null,embeddedStatus=if(resolved != null) "CPU-бэкенд загружен, генерация ещё не проверена" else "Не удалось загрузить модель. Проверьте память и совместимость")
        }
    }
    private fun testApi() {
        if(state.busy || state.testingApi) return
        val c = try { client() } catch (_:Exception) {state = state.copy(backendStatus="Проверьте адрес и ID модели");return}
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
    override fun onDestroy() { stopped?.set(true); downloadStop.set(true); pending?.let { it.loop.reject(it.token) }; uiScope.cancel(); val old = embedded; embedded = null; if(old != null) Thread { runCatching { old.close() } }.start(); super.onDestroy() }
}
