package com.muse.llm

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertNotNull
import org.junit.Test

class StreamCancellationTest {
    @Test fun stopInterruptsAnUnresponsiveConnection() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val base = server.url("/").toString()
            val client = DeepSeekClient(allowLoopback = true)
            val running = launch(Dispatchers.Default) {
                client.stream(ChatRequest(MODEL_FLASH, emptyList()), "test", base).collect()
            }
            try {
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                withTimeout(3000) { running.cancelAndJoin() }
            } finally {
                running.cancel()
            }
        }
    }
}
