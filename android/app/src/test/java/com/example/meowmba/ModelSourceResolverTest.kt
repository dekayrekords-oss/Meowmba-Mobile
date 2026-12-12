package com.example.meowmba

import com.example.meowmba.core.agent.ModelSourceResolver
import com.example.meowmba.core.agent.PhoneModelHttpResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ModelSourceResolverTest {
    @Test fun explicitSaveNameStillNormalizesGithubAndHubBlobPages() = runTest {
        val github = ModelSourceResolver.resolveUsing("https://www.github.com/owner/repo/blob/main/model.task", "saved.task") {
            error("Direct files must not request repository metadata")
        }.getOrThrow()
        assertEquals("https://raw.githubusercontent.com/owner/repo/main/model.task", github.url)
        assertEquals("saved.task", github.fileName)
        val hub = ModelSourceResolver.resolveUsing("https://huggingface.co/owner/model/blob/main/chat.litertlm", "saved.litertlm") {
            error("Direct files must not request repository metadata")
        }.getOrThrow()
        assertEquals("https://huggingface.co/owner/model/resolve/main/chat.litertlm", hub.url)
    }

    @Test fun hubResolutionCarriesLfsIntegrityAndPinsTheReturnedRevision() = runTest {
        val revision = "a".repeat(40)
        val hash = "B".repeat(64)
        val resolved = ModelSourceResolver.resolveUsing("https://huggingface.co/owner/model") {
            assertEquals("https://huggingface.co/api/models/owner/model?blobs=true", it)
            PhoneModelHttpResponse(200, """{"id":"owner/model","sha":"$revision","siblings":[{"rfilename":"folder/chat.litertlm","lfs":{"size":123,"sha256":"$hash"}}]}""")
        }.getOrThrow()
        assertEquals("https://huggingface.co/owner/model/resolve/$revision/folder/chat.litertlm", resolved.url)
        assertEquals(123L, resolved.sizeBytes)
        assertEquals(hash.lowercase(), resolved.sha256)
    }

    @Test fun githubTreeUsesCommitRevisionRatherThanMutableBranchOrTreeSha() = runTest {
        val revision = "a".repeat(40)
        val treeSha = "b".repeat(40)
        val resolved = ModelSourceResolver.resolveUsing("https://github.com/owner/repo") { url ->
            when {
                url.endsWith("/releases/latest") -> PhoneModelHttpResponse(404, "{}")
                url.endsWith("/commits/main") -> PhoneModelHttpResponse(200, """{"sha":"$revision"}""")
                url.endsWith("/git/trees/$revision?recursive=1") -> PhoneModelHttpResponse(200,
                    """{"sha":"$treeSha","tree":[{"type":"blob","path":"models/chat.task","size":4}]}""")
                else -> error("Unexpected metadata request: $url")
            }
        }.getOrThrow()
        assertEquals("https://raw.githubusercontent.com/owner/repo/$revision/models/chat.task", resolved.url)
        assertEquals(4L, resolved.sizeBytes)
        assertNull("Git blob SHA-1 is not a SHA-256 integrity pin", resolved.sha256)
    }

    @Test fun callerCancellationIsNotConvertedToAnOrdinaryLookupFailure() = runTest {
        val error = runCatching {
            ModelSourceResolver.resolveUsing("https://huggingface.co/owner/model") { throw CancellationException("cancel") }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }

    @Test fun oversizedOrMismatchedMetadataCannotProduceAModelRequest() = runTest {
        assertTrue(ModelSourceResolver.resolveUsing("https://huggingface.co/owner/model") {
            PhoneModelHttpResponse(200, "x".repeat(ModelSourceResolver.MAX_METADATA_BYTES + 1))
        }.isFailure)
        assertTrue(ModelSourceResolver.resolveUsing("https://huggingface.co/owner/model") {
            PhoneModelHttpResponse(200, """{"id":"other/model","siblings":[{"rfilename":"chat.task"}]}""")
        }.isFailure)
    }

    @Test fun streamingMetadataReaderEnforcesTheBoundWithoutContentLength() = runTest {
        val client = HttpClient(MockEngine { respond("x".repeat(ModelSourceResolver.MAX_METADATA_BYTES + 1), HttpStatusCode.OK,
            headersOf(HttpHeaders.ContentType, "application/json")) }) { followRedirects = false }
        try {
            assertTrue(runCatching { ModelSourceResolver.fetchMetadataWithClient(client,
                "https://huggingface.co/api/models/owner/model") }.isFailure)
        } finally { client.close() }
    }

    @Test fun untrustedMetadataPathsAreNotTurnedIntoDownloadUrls() = runTest {
        val result = ModelSourceResolver.resolveUsing("https://huggingface.co/owner/model") {
            PhoneModelHttpResponse(200, """{"id":"owner/model","siblings":[{"rfilename":"../chat.task"},{"rfilename":"folder/../../chat.task"}]}""")
        }
        assertTrue(result.isFailure)
    }
}
