package io.localcodex.agent.core

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ExactReadIntentTest {
    @Test fun exactValueCopyOnlyWhenModelSelectsExplicitPath() {
        val root=Files.createTempDirectory("exact-read-intent").toFile()
        try {
            val value="TAG_Abc-123"
            root.resolve("value.txt").writeText(value)
            var calls=0
            val loop=BoundedAgentLoop(ChatClient{_,_->calls++;ChatReply("""{"type":"tool","tool":"workspace.read","arguments":{"path":"value.txt"}}""",null)},WorkspaceTools(root))
            val result=loop.run("Какой идентификатор хранится внутри файла value.txt? Узнай его и выведи значение без пояснений.")
            assertEquals(AgentTurn.Kind.FINAL,result.kind)
            assertEquals(value,result.text)
            assertEquals(1,calls)
        }finally{root.deleteRecursively()}
    }
    @Test fun otherUserGoalsMustNotShortCircuit() {
        val value="TAG_Abc"
        assertFalse(ExactReadIntent.matches("Выведи значение без пояснений из other.txt","value.txt",value))
        assertFalse(ExactReadIntent.matches("Выведи значение без пояснений из /dir/value.txt","value.txt",value))
        assertFalse(ExactReadIntent.matches("Выведи значение без пояснений из value.txt и затем создай файл","value.txt",value))
        assertFalse(ExactReadIntent.matches("Проанализируй value.txt, выведи значение без пояснений","value.txt",value))
        assertFalse(ExactReadIntent.matches("Выведи значение без пояснений из value.txt","value.txt","key: value"))
        assertFalse(ExactReadIntent.matches("Выведи значение без пояснений из value.txt","value.txt","a\nb"))
        assertTrue(ExactReadIntent.matches("Return only the exact identifier from value.txt","value.txt",value))
        assertTrue(ExactReadIntent.matches("Прочитай файл value.txt и выведи его точное содержимое без пояснений.","value.txt",value))
        assertFalse(ExactReadIntent.matches("Прочитай файл value.txt и выведи его точное содержимое без пояснений, затем замени его.","value.txt",value))
    }
}
