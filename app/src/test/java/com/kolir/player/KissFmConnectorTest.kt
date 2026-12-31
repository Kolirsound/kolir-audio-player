package com.kolir.player

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class KissFmConnectorTest {

    @Test
    fun parsesEpisodesAndClassifiesKissShows() {
        val xml = """
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
              <channel>
                <item>
                  <title>Ukraine Dancing #486 (Lipich &amp; Mytko HotMix)</title>
                  <link>https://www.kissfm.ua/podcast/episode-486/</link>
                  <guid>episode-486</guid>
                  <pubDate>Fri, 25 Dec 2026 10:00:00 +0000</pubDate>
                  <enclosure url="https://cdn.example.test/episode.mp3" type="audio/mpeg"/>
                  <itunes:duration>01:00:00</itunes:duration>
                  <itunes:image href="https://cdn.example.test/cover.jpg"/>
                </item>
                <item>
                  <title>ARTIST - KISS.CLUB.MIX</title>
                  <guid>episode-2</guid>
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val episodes = KissFmConnector.parsePodcastFeed(
            ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))
        )

        assertEquals(2, episodes.size)
        assertEquals(KissFmContentType.HOT_MIX, episodes[0].contentType)
        assertEquals("Ukraine Dancing", episodes[0].show)
        assertEquals("episode-486", episodes[0].id)
        assertEquals(KissFmContentType.DJ_MIX, episodes[1].contentType)
        assertNotNull(KissFmConnector.toMediaItem(episodes[0]))
        assertNull(KissFmConnector.toMediaItem(episodes[1]))
    }

    @Test
    fun removesDuplicateEpisodesByStableId() {
        val xml = """
            <rss><channel>
              <item><title>First copy</title><guid>same-id</guid></item>
              <item><title>Second copy</title><guid>same-id</guid></item>
            </channel></rss>
        """.trimIndent()

        val episodes = KissFmConnector.parsePodcastFeed(
            ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))
        )

        assertEquals(1, episodes.size)
        assertEquals("First copy", episodes.single().title)
    }
}
