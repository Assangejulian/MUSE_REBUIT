package com.muse.app

import com.muse.llm.ChatMessage
import com.muse.llm.ChatRequest
import com.muse.llm.DeepSeekClient
import com.muse.llm.LlmEvent
import com.muse.llm.MODEL_FLASH
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelNetworkTest {
    @Test fun sharedClientStreamsRepliesAcrossNewConnections() = runBlocking {
        MockWebServer().use { server ->
            val client = DeepSeekClient(http = AndroidHttp.client(), allowLoopback = true)
            val base = server.url("/").toString()
            for (text in listOf("hello", "open the camera")) {
                server.enqueue(MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setHeader("Connection", "close")
                    .setBody("""data: {"choices":[{"delta":{"content":"ok"}}]}""" + "\n\ndata: [DONE]\n\n"))
                val request = ChatRequest(MODEL_FLASH, listOf(ChatMessage(role = "user", content = text)))
                val events = client.stream(request, "test", base).toList()
                assertTrue(events.toString(), events.last() is LlmEvent.Finished)
                assertEquals("ok", (events.last() as LlmEvent.Finished).message.content)
            }
            assertEquals(2, server.requestCount)
        }
    }
}
