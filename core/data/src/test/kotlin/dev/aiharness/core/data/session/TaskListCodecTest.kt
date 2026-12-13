package dev.aiharness.core.data.session

import dev.aiharness.core.session.SessionEvent
import dev.aiharness.core.session.TaskListItem
import dev.aiharness.core.session.TaskListSnapshot
import org.junit.Assert.*
import org.junit.Test

class TaskListCodecTest {
    @Test fun optionalMetadataRoundTripsWithoutChangingReceipt() {
        val receipt = SessionEvent.ToolResult("fixture", "version=0", taskList =
            TaskListSnapshot("turn-fixture", 0, listOf(TaskListItem("item-1", "Synthetic step"))))
        val encoded = SessionEventCodec.encode(receipt)
        assertEquals(SessionEventTypes.TOOL_RESULT, encoded.type)
        assertEquals(receipt, SessionEventCodec.decode(encoded.type, encoded.payloadJson))
        val legacy = """{"callId":"fixture","content":"version=0","isError":false}"""
        assertEquals(receipt.copy(taskList = null), SessionEventCodec.decode(encoded.type, legacy))
        for (broken in listOf("[]", "{}", """{"turnId":"t","version":"0","items":[{"id":"i","text":"x","status":"PENDING"}]}""",
            """{"turnId":"t","version":0,"items":[{"id":"i","text":4,"status":"PENDING"}]}""",
            """{"turnId":"t","version":0,"items":[{"id":"i","text":"x","status":"unknown"}]}""")) {
            assertEquals(receipt.copy(taskList = null), SessionEventCodec.decode(encoded.type,
                legacy.dropLast(1) + ",\"taskList\":$broken}"))
        }
    }
}
