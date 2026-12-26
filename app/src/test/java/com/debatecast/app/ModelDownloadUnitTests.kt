package com.debatecast.app

import com.debatecast.app.data.DownloadCompletionDecision
import com.debatecast.app.data.ModelDownloadManager
import com.debatecast.app.model.LlmModelTier
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class ModelDownloadUnitTests {

    private companion object {
        const val ACTUAL_E2B_BYTES = 2_481_831_936L
        const val ACTUAL_E4B_BYTES = 3_486_040_064L
        const val OLD_WRONG_E2B_MIN = 2_536_384_757L
        val OCTET_STREAM = "application/octet-stream".toMediaType()
    }

    private fun makeTempDir(): File =
        Files.createTempDirectory("debatecast_dl_test_").toFile()

    private fun mockClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun responseOf(
        request: Request,
        code: Int,
        bodyBytes: ByteArray? = ByteArray(0),
        headers: Map<String, String> = emptyMap(),
        priorResponse: Response? = null
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
        if (bodyBytes != null) {
            builder.body(bodyBytes.toResponseBody(OCTET_STREAM))
        }
        if (priorResponse != null) {
            builder.priorResponse(priorResponse)
        }
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    @Test
    fun `llm model tiers have verified upstream byte sizes and recomputed labels`() {
        assertEquals(ACTUAL_E2B_BYTES, LlmModelTier.GEMMA_4_E2B.expectedSizeBytes)
        assertEquals("2.31 GB", LlmModelTier.GEMMA_4_E2B.sizeLabel)

        assertEquals(ACTUAL_E4B_BYTES, LlmModelTier.GEMMA_4_E4B.expectedSizeBytes)
        assertEquals("3.25 GB", LlmModelTier.GEMMA_4_E4B.sizeLabel)
    }

    @Test
    fun `decision accepts exact server total even when below old hard-coded minimum`() {
        val decision200 = ModelDownloadManager.evaluateDownloadCompletion(
            written = ACTUAL_E2B_BYTES,
            serverTotal = ACTUAL_E2B_BYTES,
            expectedMin = OLD_WRONG_E2B_MIN,
            httpCode = 200
        )
        assertEquals(
            DownloadCompletionDecision.Complete(belowExpectedMinWarning = true),
            decision200
        )

        val decision206 = ModelDownloadManager.evaluateDownloadCompletion(
            written = ACTUAL_E2B_BYTES,
            serverTotal = ACTUAL_E2B_BYTES,
            expectedMin = OLD_WRONG_E2B_MIN,
            httpCode = 206
        )
        assertEquals(
            DownloadCompletionDecision.Complete(belowExpectedMinWarning = true),
            decision206
        )
    }

    @Test
    fun `decision accepts exact server total without warning when at or above corrected minimum`() {
        val correctedMin = ModelDownloadManager.llmMinReadyBytes(ACTUAL_E2B_BYTES)
        val decision = ModelDownloadManager.evaluateDownloadCompletion(
            written = ACTUAL_E2B_BYTES,
            serverTotal = ACTUAL_E2B_BYTES,
            expectedMin = correctedMin,
            httpCode = 200
        )
        assertEquals(
            DownloadCompletionDecision.Complete(belowExpectedMinWarning = false),
            decision
        )
    }

    @Test
    fun `decision returns Resume on early EOF vs server total`() {
        val decision200 = ModelDownloadManager.evaluateDownloadCompletion(
            written = 1_200_000_000L,
            serverTotal = ACTUAL_E2B_BYTES,
            expectedMin = ModelDownloadManager.llmMinReadyBytes(ACTUAL_E2B_BYTES),
            httpCode = 200
        )
        assertTrue(decision200 is DownloadCompletionDecision.Resume)

        val decision206 = ModelDownloadManager.evaluateDownloadCompletion(
            written = ACTUAL_E2B_BYTES - 1L,
            serverTotal = ACTUAL_E2B_BYTES,
            expectedMin = ModelDownloadManager.llmMinReadyBytes(ACTUAL_E2B_BYTES),
            httpCode = 206
        )
        assertTrue(decision206 is DownloadCompletionDecision.Resume)
    }

    @Test
    fun `decision returns Restart when written overshoots server total`() {
        val decision = ModelDownloadManager.evaluateDownloadCompletion(
            written = ACTUAL_E2B_BYTES + 1024L,
            serverTotal = ACTUAL_E2B_BYTES,
            expectedMin = ModelDownloadManager.llmMinReadyBytes(ACTUAL_E2B_BYTES),
            httpCode = 206
        )
        assertTrue(decision is DownloadCompletionDecision.Restart)
    }

    @Test
    fun `decision handles HTTP 416 cases accurately`() {
        val correctedMin = ModelDownloadManager.llmMinReadyBytes(ACTUAL_E2B_BYTES)

        // Existing matches server total even when below old wrong minimum -> Complete (with warning)
        assertEquals(
            DownloadCompletionDecision.Complete(belowExpectedMinWarning = true),
            ModelDownloadManager.evaluateDownloadCompletion(
                written = ACTUAL_E2B_BYTES,
                serverTotal = ACTUAL_E2B_BYTES,
                expectedMin = OLD_WRONG_E2B_MIN,
                httpCode = 416
            )
        )

        // Existing matches server total and meets expectedMin -> Complete (no warning)
        assertEquals(
            DownloadCompletionDecision.Complete(belowExpectedMinWarning = false),
            ModelDownloadManager.evaluateDownloadCompletion(
                written = ACTUAL_E2B_BYTES,
                serverTotal = ACTUAL_E2B_BYTES,
                expectedMin = correctedMin,
                httpCode = 416
            )
        )

        // Existing exceeds server total -> Restart (truncate and re-download)
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(
                written = ACTUAL_E2B_BYTES + 4096L,
                serverTotal = ACTUAL_E2B_BYTES,
                expectedMin = correctedMin,
                httpCode = 416
            ) is DownloadCompletionDecision.Restart
        )

        // Existing smaller than server total on 416 -> Restart
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(
                written = 1_000_000L,
                serverTotal = ACTUAL_E2B_BYTES,
                expectedMin = correctedMin,
                httpCode = 416
            ) is DownloadCompletionDecision.Restart
        )

        // Server total unknown, existing >= expectedMin -> Complete
        assertEquals(
            DownloadCompletionDecision.Complete(belowExpectedMinWarning = false),
            ModelDownloadManager.evaluateDownloadCompletion(
                written = ACTUAL_E2B_BYTES,
                serverTotal = null,
                expectedMin = correctedMin,
                httpCode = 416
            )
        )

        // Server total unknown, existing < expectedMin -> Restart
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(
                written = correctedMin - 1L,
                serverTotal = null,
                expectedMin = correctedMin,
                httpCode = 416
            ) is DownloadCompletionDecision.Restart
        )
    }

    @Test
    fun `decision handles unknown server total and HTTP error codes`() {
        val min = 10_000L

        assertEquals(
            DownloadCompletionDecision.Complete(belowExpectedMinWarning = false),
            ModelDownloadManager.evaluateDownloadCompletion(10_000L, null, min, 200)
        )
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(5_000L, null, min, 200)
                is DownloadCompletionDecision.Resume
        )
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(0L, null, min, 200)
                is DownloadCompletionDecision.Fail
        )

        // Transient errors resume; permanent 4xx fail
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(5_000L, null, min, 503)
                is DownloadCompletionDecision.Resume
        )
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(5_000L, null, min, 429)
                is DownloadCompletionDecision.Resume
        )
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(5_000L, null, min, 404)
                is DownloadCompletionDecision.Fail
        )
        assertTrue(
            ModelDownloadManager.evaluateDownloadCompletion(5_000L, null, min, 403)
                is DownloadCompletionDecision.Fail
        )
    }

    @Test
    fun `header parsers and resolveServerTotal handle Content-Range Content-Length and X-Linked-Size`() {
        assertEquals(
            ACTUAL_E2B_BYTES,
            ModelDownloadManager.parseContentRangeTotal("bytes 100-2481831935/2481831936")
        )
        assertEquals(
            ACTUAL_E2B_BYTES,
            ModelDownloadManager.parseContentRangeTotal("bytes */2481831936")
        )
        assertNull(ModelDownloadManager.parseContentRangeTotal("bytes 0-99/*"))
        assertNull(ModelDownloadManager.parseContentRangeTotal("bytes */0"))
        assertNull(ModelDownloadManager.parseContentRangeTotal(null))

        assertEquals(100L, ModelDownloadManager.parseContentRangeStart("bytes 100-199/200"))
        assertNull(ModelDownloadManager.parseContentRangeStart("bytes */200"))

        // 416 ignores error-body contentLength and prefers Content-Range / X-Linked-Size
        assertEquals(
            ACTUAL_E2B_BYTES,
            ModelDownloadManager.resolveServerTotal(
                httpCode = 416,
                existingBytes = ACTUAL_E2B_BYTES,
                contentLength = 48L,
                contentRangeHeader = "bytes */2481831936",
                xLinkedSizeHeader = null
            )
        )
        assertEquals(
            ACTUAL_E2B_BYTES,
            ModelDownloadManager.resolveServerTotal(
                httpCode = 416,
                existingBytes = ACTUAL_E2B_BYTES,
                contentLength = 48L,
                contentRangeHeader = null,
                xLinkedSizeHeader = ACTUAL_E2B_BYTES.toString()
            )
        )
        assertNull(
            ModelDownloadManager.resolveServerTotal(
                httpCode = 416,
                existingBytes = ACTUAL_E2B_BYTES,
                contentLength = 48L,
                contentRangeHeader = null,
                xLinkedSizeHeader = null
            )
        )

        // 206 falls back to existingBytes + contentLength when Content-Range is absent
        assertEquals(
            1_000L,
            ModelDownloadManager.resolveServerTotal(
                httpCode = 206,
                existingBytes = 400L,
                contentLength = 600L,
                contentRangeHeader = null,
                xLinkedSizeHeader = null
            )
        )

        // 200 falls back to X-Linked-Size when Content-Length is unknown (-1)
        assertEquals(
            ACTUAL_E2B_BYTES,
            ModelDownloadManager.resolveServerTotal(
                httpCode = 200,
                existingBytes = 0L,
                contentLength = -1L,
                contentRangeHeader = null,
                xLinkedSizeHeader = ACTUAL_E2B_BYTES.toString()
            )
        )

        // X-Linked-Size is discovered across OkHttp redirect priorResponse chain
        val req = Request.Builder().url("https://example.test/model.litertlm").build()
        val redirectResp = responseOf(
            request = req,
            code = 302,
            bodyBytes = null,
            headers = mapOf("X-Linked-Size" to ACTUAL_E2B_BYTES.toString())
        )
        val finalResp = responseOf(
            request = req,
            code = 200,
            priorResponse = redirectResp
        )
        assertEquals(
            ACTUAL_E2B_BYTES.toString(),
            ModelDownloadManager.extractXLinkedSizeHeader(finalResp)
        )
    }

    @Test
    fun `progress fraction uses server total when known and falls back cleanly`() {
        // Server total takes precedence over stale fallback
        assertEquals(
            0.5f,
            ModelDownloadManager.computeProgressFraction(
                written = ACTUAL_E2B_BYTES / 2L,
                serverTotal = ACTUAL_E2B_BYTES,
                fallbackTotal = OLD_WRONG_E2B_MIN
            ),
            0.0001f
        )
        // Exact completion against server total reaches 1.0 even if fallback was larger
        assertEquals(
            1.0f,
            ModelDownloadManager.computeProgressFraction(
                written = ACTUAL_E2B_BYTES,
                serverTotal = ACTUAL_E2B_BYTES,
                fallbackTotal = OLD_WRONG_E2B_MIN
            ),
            0.0001f
        )
        // Falls back when serverTotal is null
        assertEquals(
            0.25f,
            ModelDownloadManager.computeProgressFraction(
                written = 250L,
                serverTotal = null,
                fallbackTotal = 1_000L
            ),
            0.0001f
        )
    }

    @Test
    fun `llm readiness validates 99 percent or exact and promotes complete part file without redownload`() {
        val e2b = LlmModelTier.GEMMA_4_E2B.expectedSizeBytes
        val e2bMin99 = ModelDownloadManager.llmMinReadyBytes(e2b)

        assertTrue(ModelDownloadManager.isLlmFileSizeValid(e2b, e2b))
        assertTrue(ModelDownloadManager.isLlmFileSizeValid(e2bMin99, e2b))
        assertFalse(ModelDownloadManager.isLlmFileSizeValid(e2bMin99 - 1L, e2b))
        assertFalse(ModelDownloadManager.isLlmFileSizeValid(0L, e2b))

        val dir = makeTempDir()
        try {
            val partFile = File(dir, "gemma-4-E2B-it.litertlm.part")
            val finalFile = File(dir, "gemma-4-E2B-it.litertlm")

            // Incomplete .part is NOT promoted
            partFile.writeBytes(ByteArray(500) { 1 })
            assertFalse(ModelDownloadManager.tryPromoteCompletePartFile(partFile, finalFile, 1024L))
            assertTrue(partFile.exists())
            assertFalse(finalFile.exists())

            // Exact-size .part from previous version IS promoted atomically to final
            val exactPayload = ByteArray(1024) { (it % 251).toByte() }
            partFile.writeBytes(exactPayload)
            assertTrue(ModelDownloadManager.tryPromoteCompletePartFile(partFile, finalFile, 1024L))
            assertFalse(partFile.exists())
            assertTrue(finalFile.exists())
            assertArrayEquals(exactPayload, finalFile.readBytes())

            // Already-valid final is not overwritten if a stray .part appears
            partFile.writeBytes(ByteArray(1024) { 9 })
            assertFalse(ModelDownloadManager.tryPromoteCompletePartFile(partFile, finalFile, 1024L))
            assertArrayEquals(exactPayload, finalFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `exponential backoff follows 2s 4s 8s 16s schedule`() {
        assertEquals(2_000L, ModelDownloadManager.defaultBackoffMs(1))
        assertEquals(4_000L, ModelDownloadManager.defaultBackoffMs(2))
        assertEquals(8_000L, ModelDownloadManager.defaultBackoffMs(3))
        assertEquals(16_000L, ModelDownloadManager.defaultBackoffMs(4))
        assertEquals(30_000L, ModelDownloadManager.defaultBackoffMs(5))
    }

    @Test
    fun `downloadFileResumable succeeds when exact server total is below old expectedMin`() = runBlocking {
        val dir = makeTempDir()
        try {
            val payload = ByteArray(1000) { (it * 7).toByte() }
            val partFile = File(dir, "model.litertlm.part")
            val progressTotals = mutableListOf<Long>()

            val client = mockClient { req ->
                responseOf(
                    request = req,
                    code = 200,
                    bodyBytes = payload,
                    headers = mapOf("Content-Length" to payload.size.toString())
                )
            }

            ModelDownloadManager.downloadFileResumable(
                httpClient = client,
                url = "https://example.test/model.litertlm",
                partFile = partFile,
                expectedMinBytes = 1200L, // Deliberately higher (simulating old wrong minimum)
                delayFn = {}
            ) { _, total, _ ->
                progressTotals.add(total)
            }

            assertArrayEquals(payload, partFile.readBytes())
            assertTrue("Progress total should use server total 1000", progressTotals.contains(1000L))

            // Also verify X-Linked-Size from redirect priorResponse determines completion
            val partFromRedirect = File(dir, "model_redirect.litertlm.part")
            val redirectClient = mockClient { req ->
                val redirect = responseOf(
                    request = req,
                    code = 302,
                    bodyBytes = null,
                    headers = mapOf("X-Linked-Size" to payload.size.toString())
                )
                responseOf(
                    request = req,
                    code = 200,
                    bodyBytes = payload,
                    priorResponse = redirect
                )
            }
            ModelDownloadManager.downloadFileResumable(
                httpClient = redirectClient,
                url = "https://example.test/model_redirect.litertlm",
                partFile = partFromRedirect,
                expectedMinBytes = 1200L,
                delayFn = {}
            ) { _, _, _ -> }
            assertArrayEquals(payload, partFromRedirect.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `downloadFileResumable resumes from partial on early EOF and IOException with backoff`() = runBlocking {
        val dir = makeTempDir()
        try {
            val fullPayload = ByteArray(1000) { (it % 127).toByte() }
            val partFile = File(dir, "model.litertlm.part")
            val rangeHeadersSeen = mutableListOf<String?>()
            val delaysRecorded = mutableListOf<Long>()
            var callCount = 0

            val client = mockClient { req ->
                callCount++
                rangeHeadersSeen.add(req.header("Range"))
                when (callCount) {
                    1 -> {
                        // Early EOF: server promises 1000 bytes, stream ends after 400
                        responseOf(
                            request = req,
                            code = 200,
                            bodyBytes = fullPayload.copyOfRange(0, 400),
                            headers = mapOf("Content-Length" to "1000")
                        )
                    }
                    2 -> {
                        // Transient network error on first resume attempt
                        throw IOException("Simulated connection reset")
                    }
                    3 -> {
                        // Successful resume for remaining 600 bytes
                        responseOf(
                            request = req,
                            code = 206,
                            bodyBytes = fullPayload.copyOfRange(400, 1000),
                            headers = mapOf(
                                "Content-Range" to "bytes 400-999/1000",
                                "Content-Length" to "600"
                            )
                        )
                    }
                    else -> error("Unexpected request #$callCount")
                }
            }

            ModelDownloadManager.downloadFileResumable(
                httpClient = client,
                url = "https://example.test/model.litertlm",
                partFile = partFile,
                expectedMinBytes = 990L,
                delayFn = { ms -> delaysRecorded.add(ms) }
            ) { _, _, _ -> }

            assertEquals(3, callCount)
            assertEquals(listOf(null, "bytes=400-", "bytes=400-"), rangeHeadersSeen)
            assertEquals(listOf(2_000L, 4_000L), delaysRecorded)
            assertArrayEquals(fullPayload, partFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `downloadFileResumable handles HTTP 416 complete without truncating and restarts oversized partial`() = runBlocking {
        val dir = makeTempDir()
        try {
            val payload = ByteArray(1000) { (it % 89).toByte() }

            // Case 1: Complete .part gets HTTP 416 with Content-Range: bytes */1000 -> succeeds, untouched
            val completePart = File(dir, "complete.part")
            completePart.writeBytes(payload)
            var callsComplete = 0
            val completeClient = mockClient { req ->
                callsComplete++
                assertEquals("bytes=1000-", req.header("Range"))
                responseOf(
                    request = req,
                    code = 416,
                    bodyBytes = "Range Not Satisfiable".toByteArray(),
                    headers = mapOf("Content-Range" to "bytes */1000")
                )
            }
            ModelDownloadManager.downloadFileResumable(
                httpClient = completeClient,
                url = "https://example.test/complete",
                partFile = completePart,
                expectedMinBytes = 1200L, // Below old min, but matches server total!
                delayFn = {}
            ) { _, _, _ -> }

            assertEquals(1, callsComplete)
            assertArrayEquals(payload, completePart.readBytes())

            // Case 2: Oversized .part gets HTTP 416 -> truncates and restarts cleanly from 0
            val oversizedPart = File(dir, "oversized.part")
            oversizedPart.writeBytes(ByteArray(1500) { 42 })
            var callsOversized = 0
            val rangesOversized = mutableListOf<String?>()
            val oversizedClient = mockClient { req ->
                callsOversized++
                rangesOversized.add(req.header("Range"))
                if (callsOversized == 1) {
                    responseOf(
                        request = req,
                        code = 416,
                        headers = mapOf("Content-Range" to "bytes */1000")
                    )
                } else {
                    responseOf(
                        request = req,
                        code = 200,
                        bodyBytes = payload,
                        headers = mapOf("Content-Length" to "1000")
                    )
                }
            }
            ModelDownloadManager.downloadFileResumable(
                httpClient = oversizedClient,
                url = "https://example.test/oversized",
                partFile = oversizedPart,
                expectedMinBytes = 990L,
                delayFn = {}
            ) { _, _, _ -> }

            assertEquals(2, callsOversized)
            assertEquals(listOf("bytes=1500-", null), rangesOversized)
            assertArrayEquals(payload, oversizedPart.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `downloadFileResumable never truncates a complete part when server returns 200 or exact size already on disk`() = runBlocking {
        val dir = makeTempDir()
        try {
            val payload = ByteArray(1000) { (it % 73).toByte() }

            // Case 1: Server ignores Range and returns 200 with Content-Length == existingBytes
            val part200 = File(dir, "already_full_200.part")
            part200.writeBytes(payload)
            val client200 = mockClient { req ->
                responseOf(
                    request = req,
                    code = 200,
                    bodyBytes = ByteArray(0), // Would corrupt file if truncated!
                    headers = mapOf("Content-Length" to "1000")
                )
            }
            ModelDownloadManager.downloadFileResumable(
                httpClient = client200,
                url = "https://example.test/already_full",
                partFile = part200,
                expectedMinBytes = 1200L,
                delayFn = {}
            ) { _, _, _ -> }
            assertArrayEquals(payload, part200.readBytes())

            // Case 2: expectedExactBytes matches .part on disk -> zero HTTP requests
            val partExact = File(dir, "already_exact.part")
            partExact.writeBytes(payload)
            var httpCalls = 0
            val neverCalledClient = mockClient {
                httpCalls++
                error("Should not issue network request when .part matches exact expected size")
            }
            ModelDownloadManager.downloadFileResumable(
                httpClient = neverCalledClient,
                url = "https://example.test/already_exact",
                partFile = partExact,
                expectedMinBytes = 990L,
                expectedExactBytes = 1000L,
                delayFn = {}
            ) { _, _, _ -> }
            assertEquals(0, httpCalls)
            assertArrayEquals(payload, partExact.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `downloadFileResumable fails fast on 404 and preserves partial when retries exhausted`() = runBlocking {
        val dir = makeTempDir()
        try {
            // Hard 404 fails on attempt 1 with zero retries
            val part404 = File(dir, "missing.part")
            var calls404 = 0
            val client404 = mockClient { req ->
                calls404++
                responseOf(request = req, code = 404)
            }
            try {
                ModelDownloadManager.downloadFileResumable(
                    httpClient = client404,
                    url = "https://example.test/missing",
                    partFile = part404,
                    expectedMinBytes = 1000L,
                    maxAttempts = 5,
                    delayFn = {}
                ) { _, _, _ -> }
                fail("Expected IllegalStateException for HTTP 404")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("404"))
            }
            assertEquals(1, calls404)

            // Repeated early EOF exhausts maxAttempts but keeps partial bytes on disk
            val partPartial = File(dir, "partial.part")
            var callsPartial = 0
            val clientPartial = mockClient { req ->
                callsPartial++
                if (callsPartial == 1) {
                    responseOf(
                        request = req,
                        code = 200,
                        bodyBytes = ByteArray(300) { 5 },
                        headers = mapOf("Content-Length" to "1000")
                    )
                } else {
                    responseOf(
                        request = req,
                        code = 206,
                        bodyBytes = ByteArray(0),
                        headers = mapOf("Content-Range" to "bytes 300-999/1000")
                    )
                }
            }
            try {
                ModelDownloadManager.downloadFileResumable(
                    httpClient = clientPartial,
                    url = "https://example.test/partial",
                    partFile = partPartial,
                    expectedMinBytes = 990L,
                    maxAttempts = 3,
                    delayFn = {}
                ) { _, _, _ -> }
                fail("Expected IllegalStateException after exhausting retries")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("3 attempts"))
            }
            assertEquals(3, callsPartial)
            assertEquals(300L, partPartial.length())
        } finally {
            dir.deleteRecursively()
        }
    }
}
