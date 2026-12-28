package com.kolir.player

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.net.URL
import java.net.URLConnection
import java.util.Locale

/**
 * First-party KISS FM catalogue connector.
 *
 * Network calls must be made off the main thread. The connector parses the public RSS
 * format and keeps source URLs intact; it does not download or mirror protected audio.
 */
object KissFmConnector {

    const val SOURCE_NAME = "KISS FM Ukraine"
    const val ONLINE_PAGE_URL = "https://www.kissfm.ua/online/"
    const val LIVE_PLAYER_URL = "https://play.tavr.media/kissfm/"
    const val PODCAST_CATALOG_URL = "https://www.kissfm.ua/podcast/filter"
    const val MIX_SHOWS_URL = "https://www.kissfm.ua/mix-shows/"
    const val SCHEDULE_URL = "https://www.kissfm.ua/schedule/"

    /**
     * Official web-player destinations confirmed on KISS FM's own online page.
     * These are web-player pages, not guessed direct stream endpoints.
     */
    val liveChannels = listOf(
        KissFmLiveChannel("kissfm", "KISS FM", LIVE_PLAYER_URL),
        KissFmLiveChannel("ukrainian", "KISS FM Ukrainian", "https://play.tavr.media/kissfm/ukr/"),
        KissFmLiveChannel("deep", "KISS FM Deep", "https://play.tavr.media/kissfm/deep/"),
        KissFmLiveChannel("digital", "KISS FM Digital", "https://play.tavr.media/kissfm/digital/")
    )

    /**
     * RSS feed endpoint historically referenced for the KISS FM podcast.
     * Availability and enclosure URLs must be verified at runtime before being relied on.
     */
    const val PODCAST_FEED_URL = "https://www.kissfm.ua/podcast/podcast.xml"

    fun fetchPodcastFeed(
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 15_000
    ): List<KissFmEpisode> {
        val connection: URLConnection = URL(PODCAST_FEED_URL).openConnection().apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", "KOLIR-SOUND-Player/1.0")
            setRequestProperty("Accept", "application/rss+xml, application/xml, text/xml")
        }
        return connection.getInputStream().use(::parsePodcastFeed)
    }

    fun parsePodcastFeed(input: InputStream): List<KissFmEpisode> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(input, null)

        val episodes = mutableListOf<KissFmEpisode>()
        var event = parser.eventType
        var insideItem = false
        var title = ""
        var description = ""
        var link = ""
        var guid = ""
        var audioUrl: String? = null
        var imageUrl: String? = null
        var publishedAt = ""
        var duration = ""
        var author = ""
        val categories = mutableListOf<String>()

        fun resetItem() {
            title = ""
            description = ""
            link = ""
            guid = ""
            audioUrl = null
            imageUrl = null
            publishedAt = ""
            duration = ""
            author = ""
            categories.clear()
        }

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = (parser.name ?: "").substringAfter(':').lowercase(Locale.ROOT)
                    when {
                        tag == "item" -> {
                            insideItem = true
                            resetItem()
                        }
                        insideItem && tag == "enclosure" -> {
                            audioUrl = parser.getAttributeValue(null, "url")
                                ?: parser.getAttributeValue("", "url")
                        }
                        insideItem && (tag == "image" || tag == "thumbnail") -> {
                            imageUrl = parser.getAttributeValue(null, "href")
                                ?: parser.getAttributeValue(null, "url")
                        }
                        insideItem && tag in setOf("title", "description", "link", "guid", "pubdate", "date", "duration", "author", "creator", "category") -> {
                            val value = parser.nextText().trim()
                            when (tag) {
                                "title" -> title = value
                                "description" -> description = value
                                "link" -> link = value
                                "guid" -> guid = value
                                "pubdate", "date" -> if (publishedAt.isBlank()) publishedAt = value
                                "duration" -> duration = value
                                "author", "creator" -> author = value
                                "category" -> if (value.isNotBlank()) categories += value
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.substringAfter(':').equals("item", ignoreCase = true) && insideItem) {
                        if (title.isNotBlank()) {
                            val classification = classify(title, categories)
                            episodes += KissFmEpisode(
                                id = guid.ifBlank { link.ifBlank { audioUrl ?: title } },
                                title = title,
                                show = classification.show,
                                contentType = classification.contentType,
                                description = description,
                                pageUrl = link,
                                audioUrl = audioUrl,
                                imageUrl = imageUrl,
                                publishedAt = publishedAt,
                                duration = duration,
                                djOrHost = author.ifBlank { extractDj(title) },
                                categories = categories.toList()
                            )
                        }
                        insideItem = false
                    }
                }
            }
            event = parser.next()
        }
        return episodes.distinctBy { it.id }
    }

    fun toMediaItem(episode: KissFmEpisode): MediaItem? {
        val audio = episode.audioUrl?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: return null
        return MediaItem(
            id = episode.id.hashCode().toLong(),
            title = episode.title,
            artist = episode.djOrHost.ifBlank { episode.show },
            uriString = audio,
            durationMs = 0,
            isStream = true,
            artUriString = episode.imageUrl
        )
    }

    private fun classify(title: String, categories: List<String>): KissFmClassification {
        val text = (title + " " + categories.joinToString(" ")).lowercase(Locale.ROOT)
        return when {
            "ukraine dancing" in text -> KissFmClassification("Ukraine Dancing", KissFmContentType.HOT_MIX)
            "doranku" in text -> KissFmClassification("Doranku Show", KissFmContentType.MIX_SHOW)
            "kiss.club.mix" in text -> KissFmClassification("KISS.CLUB.MIX", KissFmContentType.DJ_MIX)
            "hotmix" in text || "hot mix" in text -> KissFmClassification("HotMix", KissFmContentType.HOT_MIX)
            else -> KissFmClassification(categories.firstOrNull().orEmpty().ifBlank { "KISS FM Podcast" }, KissFmContentType.PODCAST)
        }
    }

    private fun extractDj(title: String): String {
        return title.substringBefore(" - ").substringBefore(" — ").trim()
            .takeIf { it.isNotBlank() && !it.equals("Ukraine Dancing", true) }
            .orEmpty()
    }
}

data class KissFmLiveChannel(
    val id: String,
    val title: String,
    val officialPlayerUrl: String
)

data class KissFmEpisode(
    val id: String,
    val title: String,
    val show: String,
    val contentType: KissFmContentType,
    val description: String,
    val pageUrl: String,
    val audioUrl: String?,
    val imageUrl: String?,
    val publishedAt: String,
    val duration: String,
    val djOrHost: String,
    val categories: List<String>
)

enum class KissFmContentType {
    DJ_MIX,
    HOT_MIX,
    MIX_SHOW,
    PODCAST
}

private data class KissFmClassification(
    val show: String,
    val contentType: KissFmContentType
)
