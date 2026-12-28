package io.localcodex.agent

import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.localcodex.agent.session.SessionStore
import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Actual app UI + real, separately memory-limited host LLM over adb reverse; not Android JNI inference. */
class RealInferenceActivityTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val workspace get() = File(context.filesDir,"workspace")
    private val model = "qwen3-4b-instruct-2507-q3_k_s"
    private val path = "real-inference-test.txt"
    private val hiddenPath = "real-inference-hidden.txt"
    private val stopPath = "real-inference-stopped.txt"
    private val content = "Привет от Local Codex"

    @Before fun reset() {
        require(context.packageName.endsWith(".smoke"))
        require(InstrumentationRegistry.getArguments().getString("realInference") == "true")
        SessionStore(File(context.noBackupFilesDir,"local-agent-session")).clear()
        File(context.noBackupFilesDir,"verified-action-receipts.json").delete()
        File(workspace,path).delete()
        File(workspace,hiddenPath).delete()
        File(workspace,stopPath).delete()
        check(context.getSharedPreferences("settings",Context.MODE_PRIVATE).edit().clear()
            .putString("endpoint","http://127.0.0.1:18080").putString("model",model).commit())
    }

    private fun useExternalRuntime() {
        ui.onNodeWithTag("main_menu").performClick()
        ui.onNodeWithText("Модели").performClick()
        ui.onNodeWithTag("external_runtime").performClick()
        ui.onNodeWithTag("main_menu").performClick()
        ui.onNodeWithText("Чат").performClick()
    }
    private fun send(request:String) {
        ui.onNodeWithTag("chat_input").performTextInput(request)
        ui.onNodeWithTag("chat_send").performClick()
    }
    private fun hasTag(tag:String) = ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun hasText(value:String,substring:Boolean=false) = ui.onAllNodesWithText(value,substring=substring).fetchSemanticsNodes().isNotEmpty()
    private fun noBusy() = !hasText("Остановить")
    private fun metric(key:String,value:Long) = android.util.Log.i("RealInferenceTest","$key=$value")

    @Test fun realModelWriteConfirmRestart() {
        val file=File(workspace,path)
        val hidden="CHECK_${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}"
        workspace.mkdirs()
        File(workspace,hiddenPath).writeText(hidden)
        ActivityScenario.launch(MainActivity::class.java).use {
            useExternalRuntime()
            val start=SystemClock.elapsedRealtime()
            send("Создай файл $path с точным текстом «$content» без кавычек и без новой строки. После создания прочитай файл и сообщи результат.")
            ui.waitUntil(95_000){ hasTag("confirm_action") || (noBusy() && hasText("Не удалось получить ответ от локальной модели.")) }
            assertTrue("Actual model did not propose a write",hasTag("confirm_action"))
            metric("proposal_ms",SystemClock.elapsedRealtime()-start)
            assertFalse("No write before user confirmation",file.exists())
            assertTrue("Wrong proposed path",hasText("Записать $path",true))
            assertTrue("Wrong proposed content",hasText(content,true))
            val confirm=SystemClock.elapsedRealtime()
            ui.onNodeWithTag("confirm_action").performClick()
            ui.waitUntil(270_000){ noBusy() }
            assertFalse("Unrequested second confirmation",hasTag("confirm_action"))
            assertEquals("Actual confirmed file content",content,file.readText())
            metric("confirmed_completion_ms",SystemClock.elapsedRealtime()-confirm)
            val readStart=SystemClock.elapsedRealtime()
            send("Какой идентификатор хранится внутри файла $hiddenPath? Узнай его и выведи значение без пояснений.")
            ui.waitUntil(95_000){ noBusy() }
            assertFalse("Read must not propose mutation",hasTag("confirm_action"))
            try {
                // A reply in a long chat may be below the current lazy viewport. Test
                // normal user scrolling without accepting a fabricated/incorrect value.
                ui.onNodeWithTag("chat_messages").performScrollToNode(androidx.compose.ui.test.hasText(hidden,substring=true))
                ui.waitUntil(15_000){hasText(hidden,true)}
                ui.onNodeWithText(hidden,substring=true).assertIsDisplayed()
            } catch(t:Throwable) {
                ui.onRoot().printToLog("RealInferenceTest")
                // Dedicated .smoke data only: capture read-only journal after task, before reset.
                val last=runCatching{SessionStore(File(context.noBackupFilesDir,"local-agent-session")).context(6000,12).lastOrNull()?.content.orEmpty()}.getOrDefault("")
                android.util.Log.i("RealInferenceTest","Actual unknown-value response did not display; expected=$hidden; last=${last.take(1000)}")
                throw t
            }
            metric("unseen_value_read_ms",SystemClock.elapsedRealtime()-readStart)
            // No simulation and no post-hoc correction: user must receive real verified receipt.
            ui.onNodeWithTag("main_menu").performClick()
            ui.onNodeWithText("Журнал").performClick()
            ui.waitUntil(15_000){ hasText("Write complete: $path") }
        }
        // Activity relaunch, not process death. Dedicated test process stays alive.
        ActivityScenario.launch(MainActivity::class.java).use {
            send("прочитай файл $path")
            ui.waitUntil(15_000){ hasText("Результат локального инструмента (без модели):\n$content") }
            assertEquals(content,file.readText())
        }
    }

    @Test fun stopRealModelBeforeWrite() {
        val file=File(workspace,stopPath)
        ActivityScenario.launch(MainActivity::class.java).use {
            useExternalRuntime()
            send("Создай файл $stopPath с 20 строками подробного плана изучения Kotlin. Напиши содержимое полностью.")
            ui.waitUntil(10_000){hasText("Остановить")}
            assertFalse(file.exists())
            val started=SystemClock.elapsedRealtime()
            ui.onNodeWithText("Остановить").performClick()
            ui.waitUntil(15_000){hasText("Задача остановлена. Если запись уже завершилась до остановки, она сохранена.")}
            metric("stop_ack_ms",SystemClock.elapsedRealtime()-started)
            assertTrue("Stop must not wait for the full model timeout",SystemClock.elapsedRealtime()-started<15_000)
            assertFalse(hasTag("confirm_action"))
            assertFalse("Cancelled model must not write",file.exists())
        }
    }
}
