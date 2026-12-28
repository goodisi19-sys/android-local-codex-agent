package io.localcodex.agent

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import io.localcodex.agent.github.*
import org.junit.Rule
import org.junit.Test

/** Actual MainActivity on an emulator. Synthetic loopback model, no native inference. */
class ActivitySmokeTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Before fun resetSyntheticSession() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        require(c.packageName.endsWith(".smoke")) {"Instrumented tests must use the isolated emulator package"}
        io.localcodex.agent.session.SessionStore(java.io.File(c.noBackupFilesDir,"local-agent-session")).clear()
        java.io.File(c.noBackupFilesDir,"verified-action-receipts.json").delete()
        java.io.File(c.filesDir,"workspace/ui-smoke.txt").delete()
        c.getSharedPreferences("settings",Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun copyResponseFromFreshChat() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val fixture="Синтетический ответ для проверки копирования"
        val store=io.localcodex.agent.session.SessionStore(java.io.File(context.noBackupFilesDir,"local-agent-session"))
        store.appendChat(io.localcodex.agent.session.SessionRole.USER,"Проверка")
        store.appendChat(io.localcodex.agent.session.SessionRole.ASSISTANT,fixture)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val matcher=hasTestTag("copy_answer") and hasAnyAncestor(hasTestTag("chat_bubble") and hasAnyDescendant(hasText(fixture)))
            ui.waitUntil(15000){runCatching{ui.onNode(matcher).assertIsDisplayed();true}.getOrDefault(false)}
            ui.waitUntil(10000) {var focus=false;scenario.onActivity{focus=it.hasWindowFocus()};focus}
            ui.onNode(matcher).performTouchInput{click()}
            ui.waitUntil(5000){ui.onAllNodesWithText("Скопировано").fetchSemanticsNodes().isNotEmpty()}
            val observed=java.util.concurrent.atomic.AtomicReference<String?>()
            ui.waitUntil(10000){
                scenario.onActivity{ activity ->
                    if(activity.hasWindowFocus()) {
                        val clipboard=activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        observed.set(clipboard.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString())
                    }
                }
                observed.get()==fixture
            }
            assertEquals(fixture,observed.get())
            screenshot(context,"chat-copy")
        }
    }

    @Test fun writeConfirmAndRestart() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val calls = AtomicInteger()
        val path = "ui-smoke.txt"
        val file = java.io.File(context.filesDir, "workspace/$path")
        val request = "Создай тестовый файл и заверши задачу."
        val answer = "Тестовый файл создан."
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 10000
                        val input = BufferedInputStream(socket.getInputStream())
                        val headers = mutableMapOf<String,String>()
                        check(readLine(input).startsWith("POST /v1/chat/completions "))
                        while (true) {
                            val line = readLine(input)
                            if (line.isEmpty()) break
                            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        val len = headers.getValue("content-length").toInt()
                        require(len in 1..1000000)
                        val bytes = ByteArray(len)
                        var offset = 0
                        while (offset < len) { val n = input.read(bytes,offset,len-offset); check(n>0); offset += n }
                        val payload = JSONObject(String(bytes, Charsets.UTF_8))
                        val messages = payload.getJSONArray("messages")
                        val all = (0 until messages.length()).map { messages.getJSONObject(it).getString("content") }
                        check(all.any { it.contains(request) })
                        if (index == 1) check(all.last().contains("Write complete: $path"))
                        val reply = if(index == 0) """{"type":"tool","tool":"workspace.write","arguments":{"path":"$path","content":"synthetic smoke"}}""" else """{"type":"final","text":"$answer"}"""
                        val body = JSONObject().put("model","smoke-fake").put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put("content",reply)))).toString().toByteArray(Charsets.UTF_8)
                        socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
                        calls.incrementAndGet()
                    }
                }
            } catch(t: Throwable) { if(!server.isClosed) error.set(t) }
        }.apply { isDaemon = true; start() }
        try {
            assertFalse("Use a fresh dedicated emulator",file.exists())
            context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("endpoint","http://127.0.0.1:${server.localPort}").putString("model","smoke-fake").commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ui.onNodeWithTag("main_menu").performClick()
                ui.onNodeWithText("Модели").performClick()
                ui.onNodeWithTag("external_runtime").performClick()
                ui.onNodeWithTag("main_menu").performClick()
                ui.onNodeWithText("Чат").performClick()
                if (Build.VERSION.SDK_INT >= 30) {
                    scenario.onActivity { activity ->
                        val flags = activity.window.insetsController?.systemBarsAppearance ?: error("No insets controller")
                        assertEquals(0, flags and WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS)
                        assertEquals(0, flags and WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
                    }
                }
                val chat = ui.onNodeWithTag("chat_messages")
                val closed = chat.getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
                screenshot(context, "chat-before")
                assertTrue("Chat must occupy substantial portrait area",closed > 300f)
                ui.onNodeWithTag("chat_input").performTouchInput { click() }
                ui.onNodeWithTag("chat_input").performTextInput(request)
                if(Build.VERSION.SDK_INT >= 30) {
                    scenario.onActivity { activity ->
                        activity.window.insetsController?.show(WindowInsets.Type.ime())
                        activity.currentFocus?.let { target ->
                            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                                .showSoftInput(target,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                    try {
                        ui.waitUntil(15000) { var visible = false; scenario.onActivity { visible = it.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }; visible }
                    } catch(t:Throwable) { screenshot(context,"chat-failure"); throw t }
                }
                ui.onNodeWithTag("chat_input").assertIsDisplayed()
                ui.onNodeWithTag("chat_send").assertIsDisplayed()
                val open = chat.getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
                screenshot(context, "chat-keyboard")
                assertTrue("Keyboard must leave a usable chat area",open > 120f && open < closed)
                ui.onNodeWithTag("chat_send").performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithTag("confirm_action").fetchSemanticsNodes().isNotEmpty() }
                assertFalse("Write must not occur before approval",file.exists())
                ui.onNodeWithTag("confirm_action").performClick()
                if (Build.VERSION.SDK_INT >= 30) {
                    scenario.onActivity { it.window.insetsController?.hide(WindowInsets.Type.ime()) }
                    ui.waitUntil(10000) { var hidden = false; scenario.onActivity { hidden = it.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false }; hidden }
                }
                try {
                    ui.waitUntil(20000) { ui.onAllNodesWithText(answer).fetchSemanticsNodes().isNotEmpty() }
                } catch(t: Throwable) {
                    screenshot(context,"chat-failure")
                    throw AssertionError("Final reply did not appear; mock calls=${calls.get()}, mock error=${error.get()?.javaClass?.simpleName}",t)
                }
                assertEquals("synthetic smoke",file.readText())
                // Compose can expose a newly composed lazy item before it is on screen.
                // Give automatic follow mode time, then perform a normal user scroll if needed.
                val answerNode=ui.onNodeWithText(answer)
                fun awaitVisible(ms:Long) {
                    var visibleFrames=0
                    ui.waitUntil(ms) {
                        if(runCatching { answerNode.assertIsDisplayed();true }.getOrDefault(false)) visibleFrames++ else visibleFrames=0
                        visibleFrames>=3
                    }
                }
                val autoVisible=runCatching { awaitVisible(5000);true }.getOrDefault(false)
                if(!autoVisible) {
                    android.util.Log.i("ActivitySmokeTest","Auto follow not observed; scrolling to reply for visibility check")
                    ui.onNodeWithTag("chat_messages").performScrollToNode(hasText(answer))
                    awaitVisible(10000)
                }
                // Clipboard behavior is verified in a separate real UI test without IME/dialog transitions.
                screenshot(context, "chat-answer")
                assertEquals(2,calls.get())
                assertNull(error.get())
            }
            // Launch a fresh activity instance with the same persisted Android sandbox.
            ActivityScenario.launch(MainActivity::class.java).use {
                // Restart defaults to embedded mode, with no loaded model. A clear local read still works.
                ui.waitUntil(15000) { ui.onAllNodesWithText(answer).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithTag("chat_input").performClick()
                ui.onNodeWithTag("chat_input").performTextInput("прочитай файл ui-smoke.txt")
                ui.onNodeWithTag("chat_send").performClick()
                val directAnswer="Результат локального инструмента (без модели):\nsynthetic smoke"
                ui.waitUntil(15000) { ui.onAllNodesWithText(directAnswer).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(2,calls.get())
                ui.onNodeWithTag("chat_input").performTextInput("sha256sum ui-smoke.txt")
                ui.onNodeWithTag("chat_send").performClick()
                val hash=java.security.MessageDigest.getInstance("SHA-256").digest("synthetic smoke".toByteArray()).joinToString(""){ "%02x".format(it) }
                val digestAnswer="Результат локального инструмента (без модели):\nSHA-256: $hash"
                ui.waitUntil(15000) { ui.onAllNodesWithText(digestAnswer).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(2,calls.get())
                ui.onNodeWithTag("main_menu").performClick()
                ui.onNodeWithText("Журнал").performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("Write complete: $path").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("Сохранённые подтверждённые действия").assertIsDisplayed()
                ui.onNodeWithText("Write complete: $path").assertIsDisplayed()
                assertEquals(2,calls.get())
            }
        } finally { server.close(); worker.join(2000) }
    }

    @Test fun realToyboxProducesDigestAndCounts() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val workspace=java.io.File(context.filesDir,"workspace").apply{mkdirs()}
        val fixture=java.io.File.createTempFile("diagnostic-", ".txt",workspace)
        try {
            val text="alpha\nbeta\n"
            fixture.writeText(text)
            val terminal=io.localcodex.agent.core.SafeTerminal(workspace)
            fun run(op:io.localcodex.agent.core.SafeTerminal.Operation):String {
                val r=terminal.execute(io.localcodex.agent.core.SafeTerminal.Request(op,fixture.name))
                assertTrue(r.error?.name ?: "Toybox diagnostic failed",r.ok)
                return r.output
            }
            val hash=java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString(""){"%02x".format(it)}
            assertEquals("SHA-256: $hash",run(io.localcodex.agent.core.SafeTerminal.Operation.SHA256))
            assertEquals("Lines: 2",run(io.localcodex.agent.core.SafeTerminal.Operation.COUNT_LINES))
            assertEquals("Bytes: 11",run(io.localcodex.agent.core.SafeTerminal.Operation.COUNT_BYTES))
        } finally {fixture.delete()}
    }

    @Test fun realBuildIntentStoreSurvivesProcessObjectRestart() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        val temp=java.nio.file.Files.createTempDirectory(c.noBackupFilesDir.toPath(),"buildstore-smoke-").toFile()
        try {
            val target=temp.resolve("intent.bin")
            val now=java.time.Instant.now()
            val scope=BuildRunScope(RepoRef("owner","repo"),"dev/test","a".repeat(40),".github/workflows/android.yml","workflow_dispatch",now,emptySet())
            val first=BuildCoordinator(FileBuildCoordinatorStore(target)){now}
            val p=first.prepareDispatch(scope,now.plusSeconds(60))
            first.claimDispatch(p.taskId,p.scope)
            val restored=BuildCoordinator(FileBuildCoordinatorStore(target)){now}
            assertEquals(DispatchOutcome.CLAIMED,restored.current()!!.post)
            assertTrue(runCatching{restored.claimDispatch(p.taskId,p.scope)}.isFailure)
        }finally{temp.deleteRecursively()}
    }

    private fun screenshot(context: Context, name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            ?: error("No emulator screenshot")
        try {
            java.io.File(context.filesDir, "$name.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private fun readLine(input: BufferedInputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while(true) { val ch = input.read(); check(ch >= 0); if(ch == 10) return bytes.toString("UTF-8").trimEnd('\r'); bytes.write(ch); check(bytes.size() < 8192) }
    }
}
