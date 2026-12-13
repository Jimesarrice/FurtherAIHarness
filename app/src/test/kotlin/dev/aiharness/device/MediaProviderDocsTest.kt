package dev.aiharness.device

import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class MediaProviderDocsTest {
    @Test fun bindsTheFullDocumentLinkToTheCurrentUserTurn() {
        val document = "https://media.example/docs/api/h3#request"
        assertEquals(document, MediaProviderDocs.authorizedLink(document, "请按链接（$document）修正。"))
        assertFailsWith<IllegalArgumentException> { MediaProviderDocs.authorizedLink(document, "请修正") }
        assertFailsWith<IllegalArgumentException> { MediaProviderDocs.authorizedLink("https://media.example/docs/api/h3", document) }
        assertFailsWith<IllegalArgumentException> { MediaProviderDocs.authorizedLink("https://media.example/sample?token=secret", "https://media.example/sample?token=secret") }
        assertTrue(MediaProviderDocs.sameOrigin(document, "https://media.example:443/docs/sign-in"))
        assertFalse(MediaProviderDocs.sameOrigin(document, "https://media.example.invalid/docs"))
        assertFalse(MediaProviderDocs.sameOrigin(document, "https://media.example:8443/docs"))
    }

    @Test fun retainsExampleFieldsWhileRedactingSecretsAndSignedQueries() {
        val text = MediaProviderDocs.cleanText("""
            POST /v1/video_generation
            Authorization: Bearer sk-example-secret
            {"duration":5,"ratio":"16:9"}
            {"task":{"content":{"url":"https://cdn.example/result.mp4?Expires=100&sig=secret"}}}
        """.trimIndent())
        assertContains(text, "POST /v1/video_generation")
        assertContains(text, "\"ratio\":\"16:9\"")
        assertContains(text, "/result.mp4")
        assertFalse(text.contains("secret"))
    }
}
