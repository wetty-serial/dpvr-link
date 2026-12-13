package dev.dpvr.g5.ai

import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HermesBatchSendTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `buildPromptBody joins instruction and ref texts with newlines`() {
        val body = HermesBatchSend.buildPromptBody(
            instruction = "  1 本の動画に結合  ",
            refTexts = listOf(
                "@file:~/dpvr-link/inbox/20261213-121005/a.mp4",
                " ",
                " @file:~/dpvr-link/inbox/20261213-121005/b.mp4 ",
            ),
        )
        assertEquals(
            "1 本の動画に結合\n@file:~/dpvr-link/inbox/20261213-121005/a.mp4\n@file:~/dpvr-link/inbox/20261213-121005/b.mp4",
            body,
        )
        assertEquals("要約", HermesBatchSend.buildPromptBody("要約", emptyList()))
        assertEquals("@file:a", HermesBatchSend.buildPromptBody(" ", listOf("@file:a")))
    }

    @Test
    fun `buildInboxPath formats timestamp and sanitizes file name`() {
        val stamp = HermesBatchSend.formatInboxStamp(
            Instant.parse("2026-12-13T03:10:05Z"),
            ZoneId.of("Asia/Tokyo"),
        )
        assertEquals("20261213-121005", stamp)
        assertEquals(
            "~/dpvr-link/inbox/20261213-121005/VID_0001.mp4",
            HermesBatchSend.buildInboxPath(stamp, "VID_0001.mp4"),
        )
        assertEquals(
            "~/dpvr-link/inbox/20261213-121005/a_b_c.jpg",
            HermesBatchSend.buildInboxPath(stamp, "a/b\\c.jpg"),
        )
    }

    @Test
    fun `partitionBySizeLimit excludes files strictly larger than 100MB`() {
        val limit = HermesBatchSend.MAX_UPLOAD_BYTES
        val items = listOf(
            "small.jpg" to 1024L,
            "exact.mp4" to limit,
            "over.mp4" to limit + 1L,
        )

        val result = HermesBatchSend.partitionBySizeLimit(items, sizeOf = { it.second })

        assertEquals(listOf("small.jpg", "exact.mp4"), result.sendable.map { it.first })
        assertEquals(listOf("over.mp4"), result.oversized.map { it.first })
    }

    @Test
    fun `uploadFileStream sends multipart form data with auth header and profile query`() = runBlocking {
        val temp = File.createTempFile("hermes-upload-", ".mp4")
        try {
            temp.writeBytes("video-bytes-123".toByteArray())
            val remotePath = "~/dpvr-link/inbox/20261213-121005/${temp.name}"
            server.enqueue(
                MockResponse().setBody("""{"ok":true,"path":"$remotePath"}"""),
            )

            val client = HermesClient(
                HermesConfig(server.url("/").toString(), "tok-xyz", HermesAuthMode.SESSION_TOKEN, profile = "default"),
            )
            val uploaded = client.uploadFileStream(
                file = temp,
                remotePath = remotePath,
                mimeType = "video/mp4",
                overwrite = true,
                profile = "video-editor",
            ).getOrThrow()

            assertTrue(uploaded.ok)
            assertEquals(remotePath, uploaded.path)

            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/files/upload-stream", request.requestUrl?.encodedPath)
            assertEquals("video-editor", request.requestUrl?.queryParameter("profile"))
            assertEquals("tok-xyz", request.getHeader("X-Hermes-Session-Token"))
            assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("multipart/form-data"))

            val body = request.body.readUtf8()
            assertTrue(body.contains("""name="file"; filename="${temp.name}""""))
            assertTrue(body.contains("video-bytes-123"))
            assertTrue(body.contains("""name="path""""))
            assertTrue(body.contains(remotePath))
            assertTrue(body.contains("""name="overwrite""""))
            assertTrue(body.contains("true"))
        } finally {
            temp.delete()
        }
    }

    @Test
    fun `uploadFileStream surfaces 413 payload too large as HTTP error`() = runBlocking {
        val temp = File.createTempFile("hermes-413-", ".mp4")
        try {
            temp.writeBytes(byteArrayOf(1, 2, 3))
            server.enqueue(MockResponse().setResponseCode(413).setBody("""{"detail":"File too large"}"""))

            val client = HermesClient(HermesConfig(server.url("/").toString(), "tok-xyz"))
            val result = client.uploadFileStream(temp, "~/dpvr-link/inbox/20261213-121005/a.mp4")

            val error = result.errorOrNull()!!
            assertEquals(HermesErrorKind.HTTP, error.kind)
            assertEquals(413, error.httpStatus)
            assertTrue(error.message.contains("File too large"))
        } finally {
            temp.delete()
        }
    }
}
