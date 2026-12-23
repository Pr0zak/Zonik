package com.zonik.app.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import retrofit2.http.*

/**
 * Zonik native REST API client for downloads, discovery, and management.
 * Base URL is the same as the Subsonic API — the dynamic base URL interceptor handles it.
 */
interface ZonikApi {

    // --- Download Search ---

    @POST("api/download/search")
    suspend fun searchDownloads(@Body request: DownloadSearchRequest): DownloadSearchResponse

    // --- Catalog Search (tracks owned or not) ---

    @GET("api/search/catalog")
    suspend fun searchCatalog(
        @Query("q") q: String,
        @Query("limit") limit: Int = 25,
        /** Also ask the server's AI which songs [q] describes. */
        @Query("ai") ai: Boolean = false
    ): CatalogResponse

    // --- Download Trigger ---

    @POST("api/download/trigger")
    suspend fun triggerDownload(@Body request: DownloadTriggerRequest): DownloadTriggerResponse

    @POST("api/download/bulk")
    suspend fun bulkDownload(@Body request: BulkDownloadRequest): DownloadTriggerResponse

    @POST("api/download/cancel-transfer")
    suspend fun cancelTransfer(@Body request: CancelTransferRequest)

    // --- Download Status ---

    @GET("api/download/status")
    suspend fun getDownloadStatus(): DownloadStatusResponse

    // --- Logs ---

    @POST("api/logs")
    suspend fun uploadLogs(@Body request: LogUploadRequest): LogUploadResponse

    // --- Jobs ---

    @GET("api/jobs/active")
    suspend fun getActiveJobs(): List<JobInfo>

    @Headers("Accept: application/json")
    @GET("api/jobs")
    suspend fun getJobHistory(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 50,
        @Query("type") type: String = "download,bulk_download"
    ): JobHistoryResponse

    @GET("api/jobs/{id}")
    suspend fun getJob(@Path("id") id: String): JobDetailResponse

    @GET("api/jobs/counts")
    suspend fun getJobCounts(
        @Query("type") type: String = "download"
    ): JobCountsResponse

    // --- Track Management ---

    @POST("api/tracks/bulk-delete")
    suspend fun bulkDeleteTracks(@Body request: BulkDeleteTracksRequest)

    // --- Device Pairing ---

    @POST("api/pair")
    suspend fun createPairingCode(): PairingCodeResponse

    @GET("api/pair/{code}")
    suspend fun checkPairingCode(@Path("code") code: String): PairingConfigResponse

    // --- AI Voice Playlist ---

    @POST("api/assistant/voice-playlist")
    suspend fun voicePlaylist(@Body request: VoicePlaylistRequest): VoicePlaylistResponse

    // --- Neglected Gems (owned-but-never-played, ranked by taste) ---

    @GET("api/map/neglected-gems")
    suspend fun getNeglectedGems(@Query("limit") limit: Int = 100): NeglectedGemsResponse

    @GET("api/analysis/track/{trackId}")
    suspend fun getTrackAnalysis(@retrofit2.http.Path("trackId") trackId: String): TrackAnalysisResponse

    /** The track's beat grid for the TV visualizer; `pending` while the server works it out. */
    @GET("api/analysis/track/{trackId}/beats")
    suspend fun getTrackBeats(@retrofit2.http.Path("trackId") trackId: String): TrackBeatsResponse

    /** The track's lyrics for the TV visualizer's flying words (looked up on demand). */
    @GET("api/tv/visualizer/lyrics/{trackId}")
    suspend fun getTrackLyrics(
        @retrofit2.http.Path("trackId") trackId: String,
        @retrofit2.http.Query("refresh") refresh: Boolean? = null,
    ): TrackLyricsResponse

    // --- TV visualizer: settings shared with the web UI, and per-effect stats ---

    /** With [wait] and [since], a long poll: the server answers when the config changes. */
    @GET("api/tv/visualizer/config")
    suspend fun getTvVisualizerConfig(
        @Query("wait") wait: Int? = null,
        @Query("since") since: String? = null,
    ): TvVisualizerConfigResponse

    @PUT("api/tv/visualizer/config")
    suspend fun putTvVisualizerConfig(@Body body: TvVisualizerConfigUpdate): TvVisualizerConfigResponse

    @POST("api/tv/visualizer/stats")
    suspend fun postTvVisualizerStats(@Body body: TvVisualizerStatsReport)

    // --- Shuffle Mix: how the server picks random songs, shared with the web UI ---

    @GET("api/config/shuffle")
    suspend fun getShuffleSettings(): ShuffleSettings

    /** Partial update: null fields are left out of the JSON and keep their value. */
    @PUT("api/config/shuffle")
    suspend fun putShuffleSettings(@Body body: ShuffleSettings): ShuffleSettings
}

/**
 * The server's Shuffle Mix settings (they apply to every getRandomSongs call, so to every
 * app). Every field is nullable so the same class serves a partial update.
 */
@Serializable
data class ShuffleSettings(
    @SerialName("shuffle_new_arrival_percent") val newArrivalPercent: Int? = null,
    @SerialName("shuffle_new_arrival_days") val newArrivalDays: Int? = null,
    @SerialName("shuffle_unplayed_percent") val unplayedPercent: Int? = null,
    @SerialName("shuffle_cooldown_days") val cooldownDays: Int? = null,
    @SerialName("shuffle_max_per_artist") val maxPerArtist: Int? = null,
    @SerialName("shuffle_one_per_album") val onePerAlbum: Boolean? = null,
    @SerialName("shuffle_artist_gap") val artistGap: Int? = null,
    /** Only in responses: library counts shown beside the settings. */
    val library: ShuffleLibraryCounts? = null,
)

@Serializable
data class ShuffleLibraryCounts(
    val tracks: Int = 0,
    @SerialName("never_played") val neverPlayed: Int = 0,
    val new: Int = 0,
    @SerialName("in_cooldown") val inCooldown: Int = 0,
)

/**
 * The TV visualizer's settings as the server stores them. Every field is nullable so the same
 * class serves a partial update: a null field is left out of the JSON (encodeDefaults is off)
 * and the server leaves that setting alone.
 */
@Serializable
data class TvVisualizerConfig(
    val enabled: Boolean? = null,
    @SerialName("delay_sec") val delaySec: Int? = null,
    @SerialName("beat_reactive") val beatReactive: Boolean? = null,
    @SerialName("effects_off") val effectsOff: List<String>? = null,
    @SerialName("rotate_sec") val rotateSec: Int? = null,
    val info: String? = null,
    val transition: Int? = null,
    @SerialName("transition_ms") val transitionMs: Int? = null,
    val colors: String? = null,
    val trails: Boolean? = null,
    // The Journey effect's options (JourneyOptions).
    @SerialName("journey_length") val journeyLength: Int? = null,
    @SerialName("journey_speed") val journeySpeed: Int? = null,
    @SerialName("journey_ring_pattern") val journeyRingPattern: Int? = null,
    @SerialName("journey_rings") val journeyRings: Boolean? = null,
    @SerialName("journey_fish") val journeyFish: Boolean? = null,
    @SerialName("journey_shuffle") val journeyShuffle: Boolean? = null,
    @SerialName("journey_style") val journeyStyle: Int? = null,
    @SerialName("journey_camera") val journeyCamera: Boolean? = null,
    @SerialName("journey_drops") val journeyDrops: Boolean? = null,
    @SerialName("journey_weather") val journeyWeather: Boolean? = null,
    @SerialName("journey_boards") val journeyBoards: Boolean? = null,
    @SerialName("journey_mirror") val journeyMirror: Boolean? = null,
    @SerialName("journey_kick_fx") val journeyKickFx: Boolean? = null,
    @SerialName("journey_interludes") val journeyInterludes: Boolean? = null,
    @SerialName("journey_skies") val journeySkies: Boolean? = null,
    @SerialName("journey_skins") val journeySkins: Boolean? = null,
    @SerialName("journey_bends") val journeyBends: Boolean? = null,
    @SerialName("journey_drums") val journeyDrums: Boolean? = null,
    @SerialName("journey_song") val journeySong: Boolean? = null,
    @SerialName("journey_scene_length") val journeySceneLength: Int? = null,
    val moments: Int? = null,
    @SerialName("moments_rate") val momentsRate: Int? = null,
    @SerialName("moments_glimpses") val momentsGlimpses: Boolean? = null,
    @SerialName("journey_only") val journeyOnly: Boolean? = null,
    @SerialName("moments_length") val momentsLength: Int? = null,
    val lyrics: Int? = null,
    @SerialName("lyrics_rate") val lyricsRate: Int? = null,
    @SerialName("lyrics_style") val lyricsStyle: Int? = null,
    @SerialName("lyrics_clean") val lyricsClean: Boolean? = null,
    // The whole picture, on every effect.
    val glow: Int? = null,
    val intensity: Int? = null,
    @SerialName("no_flash") val noFlash: Boolean? = null,
    @SerialName("light_trails") val lightTrails: Boolean? = null,
    @SerialName("lens_flares") val lensFlares: Boolean? = null,
    @SerialName("drop_shatter") val dropShatter: Boolean? = null,
    @SerialName("journey_portal") val journeyPortal: Int? = null,
    /** More and less of an effect, as "NAME:2" (EffectVotes). */
    @SerialName("effect_votes") val effectVotes: List<String>? = null,
) {
    companion object {
        /** A config carrying just the Journey's options. */
        fun journey(o: com.zonik.app.ui.tv.JourneyOptions) = TvVisualizerConfig(
            journeyLength = o.length, journeySpeed = o.speed, journeyRingPattern = o.ringPattern,
            journeyRings = o.rings, journeyFish = o.fish, journeyShuffle = o.shuffle, journeyStyle = o.style,
            journeyCamera = o.camera, journeyDrops = o.drops, journeyWeather = o.weather, journeyBoards = o.boards, journeyMirror = o.mirror, journeyKickFx = o.kickFx, journeyInterludes = o.interludes, journeySkies = o.skies, journeySkins = o.skins, journeyBends = o.bends, journeyDrums = o.drums, journeySong = o.song, journeySceneLength = o.sceneLength,
            moments = o.moments, momentsRate = o.momentRate, momentsGlimpses = o.glimpses, journeyOnly = o.only, momentsLength = o.momentLength,
            lyrics = o.lyrics, lyricsRate = o.lyricRate, lyricsStyle = o.lyricStyle, lyricsClean = o.lyricClean,
            glow = o.glow, intensity = o.intensity, noFlash = o.noFlash, lightTrails = o.lightTrails, lensFlares = o.flares, dropShatter = o.shatter, journeyPortal = o.portal,
        )
    }
}

@Serializable
data class TvVisualizerConfigResponse(
    val config: TvVisualizerConfig,
    /** Null until anyone has saved settings on the server. */
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("updated_by") val updatedBy: String? = null,
)

@Serializable
data class TvVisualizerConfigUpdate(
    val config: TvVisualizerConfig,
    @SerialName("updated_by") val updatedBy: String,
)

@Serializable
data class TvEffectReport(
    val effect: String,
    val seconds: Float,
    val frames: Int,
    val kicks: Int,
    val shows: Int,
)

@Serializable
data class TvVisualizerStatsReport(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val effects: List<TvEffectReport>,
)

/** Server-side audio analysis. Every field is optional — the endpoint answers with an `error`
 *  key instead when a track was never analysed. */
@Serializable
data class TrackAnalysisResponse(
    val bpm: Float? = null,
    val energy: Float? = null,
    val danceability: Float? = null,
    val loudness: Float? = null,
)

/** A track's lyrics: `status` found, none or failed; ms is -1 on every line when untimed. */
@Serializable
data class TrackLyricsResponse(
    val status: String = "none",
    val synced: Boolean = false,
    val lines: List<TrackLyricLine> = emptyList(),
)

@Serializable
data class TrackLyricLine(val ms: Long = -1, val text: String = "")

/** `status` is ready, pending, none or failed; the grid fields are set only when ready. */
@Serializable
data class TrackBeatsResponse(
    val status: String = "failed",
    val bpm: Float? = null,
    @SerialName("downbeat_s") val downbeatS: Float? = null,
    @SerialName("beats_per_bar") val beatsPerBar: Int? = null,
    val confidence: Float? = null,
    val drops: List<Int> = emptyList(),
    /** [start bar, end bar) of each chorus. */
    val choruses: List<List<Int>> = emptyList(),
    @SerialName("bar_energy") val barEnergy: List<Float> = emptyList(),
    val key: String? = null,
    val scale: String? = null,
    val energy: Float? = null,
)

@Serializable
data class NeglectedGemsResponse(
    val gems: List<NeglectedGem> = emptyList()
)

@Serializable
data class NeglectedGem(
    val track_id: String = ""
)

@Serializable
data class VoicePlaylistRequest(
    val prompt: String,
    val size: Int = 50,
    val save: Boolean = false
)

@Serializable
data class VoicePlaylistResponse(
    val id: String? = null,
    val name: String = "",
    val description: String = "",
    @SerialName("track_count") val trackCount: Int = 0,
    @SerialName("track_ids") val trackIds: List<String> = emptyList(),
    val error: String? = null,
    /** Songs that fit the request but aren't in the library. */
    val missing: List<CatalogTrack> = emptyList()
)

@Serializable
data class BulkDeleteTracksRequest(
    val track_ids: List<String>
)

// --- Log Models ---

@Serializable
data class LogUploadRequest(
    val device: String,
    val app_version: String,
    val timestamp: String,
    val logs: String
)

@Serializable
data class LogUploadResponse(
    val id: String = "",
    val message: String = ""
)

// --- Request Models ---

@Serializable
data class DownloadSearchRequest(
    val artist: String? = null,
    val track: String? = null,
    val query: String? = null
)

@Serializable
data class DownloadTriggerRequest(
    val artist: String,
    val track: String,
    val username: String? = null,
    val filename: String? = null,
    /** Peers to skip — "try another source" after these failed. */
    @SerialName("exclude_users") val excludeUsers: List<String> = emptyList()
)

@Serializable
data class BulkDownloadRequest(
    val tracks: List<BulkDownloadTrack>
)

@Serializable
data class BulkDownloadTrack(
    val artist: String,
    val track: String,
    val username: String? = null,
    val filename: String? = null
)

@Serializable
data class CancelTransferRequest(
    val username: String,
    val filename: String
)

// --- Response Models ---

@Serializable
data class CatalogResponse(
    val tracks: List<CatalogTrack> = emptyList(),
    /** "deezer", or "itunes" when Deezer failed or found nothing. */
    val source: String? = null,
    /** Set only when every catalog was unavailable. */
    val error: String? = null,
    /** Songs the AI thinks the query describes (asked for, or catalog found nothing). */
    @SerialName("ai_tracks") val aiTracks: List<CatalogTrack>? = null,
    /** The server can answer ai=true (AI configured and enabled). */
    @SerialName("ai_available") val aiAvailable: Boolean = false
)

@Serializable
data class CatalogTrack(
    val title: String = "",
    val artist: String = "",
    val album: String? = null,
    val duration: Int? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("preview_url") val previewUrl: String? = null,
    val explicit: Boolean = false,
    val source: String? = null,
    @SerialName("in_library") val inLibrary: Boolean = false,
    @SerialName("track_id") val trackId: String? = null,
    /** A download of this song already queued or running. */
    @SerialName("job_id") val jobId: String? = null,
    /** "ai" when an AI suggestion rather than a catalog match. */
    @SerialName("suggested_by") val suggestedBy: String? = null,
    /** Why the AI suggested it. */
    val reason: String? = null
) {
    val key: String get() = "cat|${artist.lowercase()}|${title.lowercase()}"
}

@Serializable
data class DownloadSearchResponse(
    val results: List<DownloadResult> = emptyList(),
    /** Set when the library already has the song searched for (artist + track). */
    @SerialName("library_track_id") val libraryTrackId: String? = null,
    val blacklisted: Boolean = false,
    val reason: String? = null
)

@Serializable
data class DownloadResult(
    val username: String = "",
    val filename: String = "",
    val size: Long = 0,
    @SerialName("bitrate") val bitRate: Int? = null,
    val extension: String? = null,
    @SerialName("sample_rate") val sampleRate: Int? = null,
    @SerialName("bit_depth") val bitDepth: Int? = null,
    val speed: Long? = null,
    @SerialName("queue_length") val queueLength: Int? = null,
    @SerialName("slots_free") val slotsFree: Boolean? = null,
    @SerialName("free_upload_slots") val freeUploadSlots: Int? = null,
    @SerialName("upload_speed") val uploadSpeed: Long? = null,
    @SerialName("score") val score: Double? = null
) {
    val displayName: String
        get() {
            val parts = filename.replace("\\", "/").split("/")
            return parts.lastOrNull()?.substringBeforeLast(".") ?: filename
        }

    val format: String
        get() = (extension?.takeIf { it.isNotBlank() } ?: filename.substringAfterLast(".")).uppercase()

    val sizeMb: String
        get() = "%.1f MB".format(size / 1_048_576.0)
}

@Serializable
data class DownloadTriggerResponse(
    @SerialName("job_id") val jobId: String? = null,
    val message: String? = null,
    /** "already_downloading" (jobId is the existing job) or "in_library" (see trackId). */
    val status: String? = null,
    @SerialName("track_id") val trackId: String? = null,
    /** "blacklisted" with [reason], returned with HTTP 200. */
    val error: String? = null,
    val reason: String? = null
)

@Serializable
data class DownloadStatusResponse(
    // The server calls the list "downloads"; it was read as "transfers" and so
    // always came back empty.
    @SerialName("downloads") val transfers: List<TransferInfo> = emptyList(),
    @SerialName("logged_in") val loggedIn: Boolean = true
)

@Serializable
data class TransferInfo(
    val username: String = "",
    val filename: String = "",
    val state: String = "",
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("received_bytes") val receivedBytes: Long = 0,
    val progress: Float = 0f,
    val speed: Long = 0,
    @SerialName("eta_seconds") val etaSeconds: Int? = null,
    @SerialName("save_path") val savePath: String? = null,
    val error: String? = null,
    @SerialName("job_id") val jobId: String? = null
) {
    val displayName: String
        get() {
            val parts = filename.replace("\\", "/").split("/")
            return parts.lastOrNull()?.substringBeforeLast(".") ?: filename
        }

    val speedMbps: String
        get() = if (speed > 0) "%.1f MB/s".format(speed / 1_048_576.0) else ""
}

@Serializable
data class JobInfo(
    val id: String = "",
    val type: String = "",
    val card: String? = null,
    val status: String = "",
    val progress: Int? = null,
    val total: Int? = null,
    val description: String? = null,
    val result: String? = null,
    val tracks: String? = null,
    @SerialName("started_at") val startedAt: String? = null,
    @SerialName("finished_at") val finishedAt: String? = null,
    @SerialName("track_id") val trackId: String? = null,
    @SerialName("already_in_library") val alreadyInLibrary: Boolean = false,
    val error: String? = null,
    @SerialName("failed_sources") val failedSources: List<String> = emptyList()
)

@Serializable
data class JobHistoryResponse(
    val items: List<JobInfo> = emptyList(),
    val total: Int = 0
)

@Serializable
data class JobCountsResponse(
    val pending: Int = 0,
    val running: Int = 0,
    val completed: Int = 0,
    val failed: Int = 0,
    val total: Int = 0
)

@Serializable
data class JobDetailResponse(
    val id: String = "",
    val type: String = "",
    val status: String = "",
    val progress: Int? = null,
    val total: Int? = null,
    val result: String? = null,
    val log: String? = null,
    val tracks: String? = null,
    @SerialName("started_at") val startedAt: String? = null,
    @SerialName("finished_at") val finishedAt: String? = null,
    @SerialName("track_id") val trackId: String? = null,
    @SerialName("already_in_library") val alreadyInLibrary: Boolean = false,
    val error: String? = null,
    @SerialName("failed_sources") val failedSources: List<String> = emptyList()
)

// --- Pairing Models ---

@Serializable
data class PairingCodeResponse(
    val code: String,
    val expires: String? = null
)

@Serializable
data class PairingConfigResponse(
    val status: String, // "pending", "ready", "expired"
    val url: String? = null,
    val username: String? = null,
    @SerialName("api_key") val apiKey: String? = null
)
