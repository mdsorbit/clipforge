package io.github.rustys90.clipforge.ingest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YoutubeIngestUrlTest {
    private val id = "dQw4w9WgXcQ"

    @Test fun parsesWatchUrlWithExtraParameters() {
        assertEquals(id, YoutubeIngest.extractVideoId("https://www.youtube.com/watch?feature=share&v=$id&list=abc"))
    }

    @Test fun parsesShortLink() {
        assertEquals(id, YoutubeIngest.extractVideoId("https://youtu.be/$id?t=42"))
    }

    @Test fun parsesShortsAndEmbed() {
        assertEquals(id, YoutubeIngest.extractVideoId("https://m.youtube.com/shorts/$id?si=abc"))
        assertEquals(id, YoutubeIngest.extractVideoId("https://www.youtube-nocookie.com/embed/$id"))
    }

    @Test fun acceptsBareYoutubeHostWithSchemeNormalization() {
        assertEquals(id, YoutubeIngest.extractVideoId("youtube.com/watch?v=$id"))
    }

    @Test fun rejectsLookalikeHostsAndUnsupportedRoutes() {
        assertNull(YoutubeIngest.extractVideoId("https://youtube.com.evil.example/watch?v=$id"))
        assertNull(YoutubeIngest.extractVideoId("https://evil.example/youtube.com/watch?v=$id"))
        assertNull(YoutubeIngest.extractVideoId("https://www.youtube.com/channel/$id"))
        assertNull(YoutubeIngest.extractVideoId("https://vimeo.com/$id"))
    }

    @Test fun rejectsMalformedIdsAndWhitespace() {
        assertNull(YoutubeIngest.extractVideoId("https://youtu.be/short"))
        assertNull(YoutubeIngest.extractVideoId("https://youtu.be/${id}extra"))
        assertNull(YoutubeIngest.extractVideoId("https://youtu.be/$id extra"))
        assertNull(YoutubeIngest.extractVideoId("not a url"))
    }
}
