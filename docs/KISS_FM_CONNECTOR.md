# KISS FM connector — first integration slice

## Purpose

KISS FM Ukraine is the first reference source for a reusable external-audio connector model in KOLIR SOUND Player and Studio. The implementation is source-oriented: KISS-specific parsing stays outside the core media library and normalized audio entries are mapped to the existing `MediaItem`.

## Verified public source map

- Official online guide: https://www.kissfm.ua/online/
- Official live player: https://play.tavr.media/kissfm/
- Official Ukrainian channel player: https://play.tavr.media/kissfm/ukr/
- Official Deep channel player: https://play.tavr.media/kissfm/deep/
- Official Digital channel player: https://play.tavr.media/kissfm/digital/
- Podcast catalogue: https://www.kissfm.ua/podcast/filter
- Mix-show catalogue: https://www.kissfm.ua/mix-shows/
- Schedule: https://www.kissfm.ua/schedule/

The station's official guide confirms the main broadcast and three additional online stations: Ukrainian, Deep and Digital. The direct media stream endpoints are not embedded as guessed constants; the current integration stores official player-page URLs until a stable, permitted stream endpoint is verified.

## First slice in code

- `KissFmConnector` owns source URLs, official channel destinations and RSS parsing.
- RSS episodes are normalized into `KissFmEpisode`.
- Shows are classified into `Ukraine Dancing`, `KISS.CLUB.MIX`, `Doranku Show`, HotMix and generic podcast.
- `toMediaItem` maps an episode into the existing playback model only when a real HTTP(S) enclosure URL exists.
- Items without a direct audio enclosure remain catalogue entries and should open their official page in the UI.
- Duplicate episodes are removed by GUID, page URL, audio URL or title fallback.

## Remaining integration work

1. Verify the RSS endpoint and inspect actual feed structure in Android runtime/CI; it is not yet confirmed by the web fetcher.
2. Add background refresh, bounded caching, retry/backoff and last-updated state.
3. Add a repository/use-case layer and expose filters: source, channel, show, DJ/host, content type and date.
4. Resolve playable stream URLs only from the official player/network contract; do not scrape expiring tokens or redistribute protected media.
5. Build shared catalogue UI in Player and Studio; keep the player transport and equalizer independent of the source connector.
6. Add integration tests with captured, sanitized real feed samples and validate HLS/AAC/MP3 playback on devices.

## Rights and reliability

The connector references official pages and media enclosures. It does not download, rehost, or republish KISS FM content. A missing feed or stream must degrade to official-page navigation rather than breaking the library.
