package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceAppsTest {
    private val id = "dQw4w9WgXcQ"

    private fun match(url: String): ServiceAppMatchResult =
        ServiceAppRegistry.match(parseLink(url))

    @Test
    fun supportedYoutubeFormsMatchWithTypedContentAndFixedPackage() {
        val urls = listOf(
            "https://www.youtube.com/watch?v=$id",
            "https://youtube.com/watch?v=$id&feature=share",
            "https://m.youtube.com/watch?v=$id",
            "https://youtu.be/$id",
            "https://www.youtube.com/shorts/$id",
            "https://www.youtube.com/embed/$id",
            "https://www.youtube.com/live/$id",
            "https://www.youtube.com/v/$id",
            "https://www.youtube-nocookie.com/embed/$id",
            "https://www.youtube.com/watch?v=$id&t=90"
        )
        for (url in urls) {
            val result = match(url) as ServiceAppMatchResult.Matched
            assertEquals("com.google.android.youtube", result.spec.packageName)
            assertEquals("youtube", result.spec.serviceKey)
            val content = result.content as ServiceContent.YouTubeVideo
            assertEquals(id, content.videoId)
        }
    }

    @Test
    fun startTimeIsParsedOnlyFromSupportedForms() {
        assertEquals(
            3723L,
            (match("https://www.youtube.com/watch?v=$id&t=1h2m3s").let {
                (it as ServiceAppMatchResult.Matched).content as ServiceContent.YouTubeVideo
            }).startSeconds
        )
        assertEquals(
            90L,
            (match("https://youtu.be/$id?t=90").let {
                (it as ServiceAppMatchResult.Matched).content as ServiceContent.YouTubeVideo
            }).startSeconds
        )
        assertEquals(
            125L,
            (match("https://www.youtube.com/embed/$id?start=2m5s").let {
                (it as ServiceAppMatchResult.Matched).content as ServiceContent.YouTubeVideo
            }).startSeconds
        )
        assertNull(
            (match("https://www.youtube.com/watch?v=$id&t=not-a-time").let {
                (it as ServiceAppMatchResult.Matched).content as ServiceContent.YouTubeVideo
            }).startSeconds
        )
        assertNull(
            (match("https://www.youtube.com/watch?v=$id&t=1h99m").let {
                (it as ServiceAppMatchResult.Matched).content as ServiceContent.YouTubeVideo
            }).startSeconds
        )
        assertNull(
            (match("https://www.youtube.com/watch?v=$id").let {
                (it as ServiceAppMatchResult.Matched).content as ServiceContent.YouTubeVideo
            }).startSeconds
        )
    }

    @Test
    fun invalidIdsPathsAndSpoofedHostsDoNotMatchService() {
        val bad = listOf(
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/watch?v=$id&v=$id",
            "https://www.youtube.com/watch",
            "https://www.youtube.com/watch?v=${id}%20",
            "https://youtu.be/$id/extra",
            "https://youtu.be/short",
            "https://www.youtube.com/shorts/${id}x",
            "https://www.youtube.com/channel/$id",
            "https://www.youtube.com/watch?v=abc%41defghi",
            "https://youtube.com.evil.org/watch?v=$id",
            "https://evil.youtube.com.attacker.org/watch?v=$id",
            "https://notyoutube.com/watch?v=$id",
            "https://[2606:4700:4700::1111]/watch?v=$id",
            "https://www.example.com/watch?v=$id"
        )
        for (url in bad) {
            assertTrue("expected no service match: $url", match(url) is ServiceAppMatchResult.NotMatched)
        }
    }

    @Test
    fun contentToStringDoesNotLeakRawVideoIdOrUrl() {
        val result = match("https://www.youtube.com/watch?v=$id&t=90") as ServiceAppMatchResult.Matched
        val content = result.content
        assertFalse(content.toString().contains(id))
        assertFalse(result.toString().contains("https://"))
        assertEquals("YouTubeVideo(videoIdLength=11, startSeconds=90)", content.toString())
    }
}
