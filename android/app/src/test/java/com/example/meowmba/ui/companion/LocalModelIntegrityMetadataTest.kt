package com.example.meowmba.ui.companion

import com.example.meowmba.core.agent.ModelTransferConstraints
import com.example.meowmba.core.agent.LocalModelOption
import org.junit.Assert.*
import org.junit.Test

class LocalModelIntegrityMetadataTest {
    @Test fun publisherExpectationsRoundTripWithoutAnyUrlOrCredential() {
        val expected = ModelTransferConstraints(938_379_279, "a".repeat(64))
        val encoded = LocalModelIntegrityMetadata.encode(expected)
        assertFalse(encoded.contains("http"))
        assertEquals(expected.expectedBytes, LocalModelIntegrityMetadata.decode(encoded).expectedBytes)
        assertEquals(expected.expectedSha256, LocalModelIntegrityMetadata.decode(encoded).expectedSha256)
    }
    @Test fun absentOrUnpinnedReceiptNeverClaimsDigestVerification() {
        for (value in listOf(null, "", "v1||", "v1|123|")) {
            val decoded = LocalModelIntegrityMetadata.decode(value)
            assertNull(decoded.expectedSha256)
            assertTrue(LocalModelIntegrityMetadata.description(decoded).contains("unverified"))
        }
    }
    @Test fun malformedReceiptFailsClosedInsteadOfDroppingAnExpectedDigest() {
        for (value in listOf("v2|123|" + "a".repeat(64), "v1|0|", "v1|-1|", "v1|123|bad", "v1|999999999999999999999999999999|")) {
            try { LocalModelIntegrityMetadata.decode(value); fail("Expected malformed receipt refusal: $value") }
            catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun sizeOnlyCatalogMetadataRetainsThePreviouslyExpectedPublisherHash() {
        val option = LocalModelOption("fixture", "Fixture", "Synthetic", "4 bytes",
            "https://example.com/model.litertlm", "model.litertlm", 1, false, expectedBytes = 4)
        val saved = LocalModelIntegrityMetadata.encode(ModelTransferConstraints(4, "a".repeat(64)))
        val combined = LocalModelIntegrityMetadata.forModel(option, saved)
        assertEquals(4L, combined.expectedBytes)
        assertEquals("a".repeat(64), combined.expectedSha256)
    }
    @Test fun currentPublisherHashSupersedesInvalidOldReceiptWithoutWeakeningValidation() {
        val option = LocalModelOption("fixture", "Fixture", "Synthetic", "8 bytes",
            "https://example.com/model.litertlm", "model.litertlm", 1, false,
            expectedBytes = 8, expectedSha256 = "b".repeat(64))
        val current = LocalModelIntegrityMetadata.forModel(option, "invalid old receipt")
        assertEquals(8L, current.expectedBytes)
        assertEquals("b".repeat(64), current.expectedSha256)
    }
    @Test fun unpinnedReplacementClearsThePreviousExpectation() {
        val original = LocalModelIntegrityMetadata.encode(ModelTransferConstraints(4, "a".repeat(64)))
        assertNotNull(LocalModelIntegrityMetadata.decode(original).expectedSha256)
        val replacement = LocalModelIntegrityMetadata.encode(ModelTransferConstraints())
        assertNull(LocalModelIntegrityMetadata.decode(replacement).expectedSha256)
        assertNull(LocalModelIntegrityMetadata.decode(replacement).expectedBytes)
    }
}
