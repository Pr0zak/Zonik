package com.zonik.app.data.repository

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import com.zonik.app.data.DebugLog
import com.zonik.app.data.api.TvVisualizerConfig
import com.zonik.app.data.api.TvVisualizerConfigUpdate
import com.zonik.app.data.api.TvVisualizerStatsReport
import com.zonik.app.data.api.ZonikApi
import com.zonik.app.ui.tv.JourneyOptions
import com.zonik.app.ui.tv.TvEffectStats
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the TV visualizer's settings in step with the server, which holds the one shared copy
 * (edited from the web UI's TV Visualizer page), and uploads per-effect stats.
 *
 * - [pull] fetches the server's settings and writes them into [SettingsRepository]. It writes
 *   straight to the repository, never through [push], so a pull is never echoed back.
 * - [push] sends a setting changed on the TV. If the server cannot be reached the change is
 *   kept and retried before the next pull, so a pull never quietly undoes it.
 * - A server nobody has saved settings on yet is seeded from this TV's current settings, so
 *   upgrading the app does not reset a TV that was already set up.
 */
@Singleton
class TvVisualizerSync @Inject constructor(
    private val api: ZonikApi,
    private val settings: SettingsRepository,
    @ApplicationContext private val context: Context,
) {
    // Stats are flushed when the TV screen closes, after its view model's scope is gone.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var pending: TvVisualizerConfig? = null
    /** The server's `updated_at` for the config this TV last saw, for the long poll. */
    @Volatile private var seenUpdatedAt: String? = null

    val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    /** A stable, anonymous id for this TV: a hash of ANDROID_ID, never the id itself. */
    @SuppressLint("HardwareIds")
    val deviceId: String = run {
        val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: deviceName
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
    }

    suspend fun pull() = lock.withLock {
        try {
            pending?.let { sendLocked(it) }
            val remote = api.getTvVisualizerConfig()
            seenUpdatedAt = remote.updatedAt
            if (remote.updatedAt == null) {
                DebugLog.d("TvSync", "Server has no visualizer settings yet; seeding from this TV")
                sendLocked(current())
                return@withLock
            }
            apply(remote.config)
        } catch (e: Exception) {
            DebugLog.d("TvSync", "Visualizer settings pull failed: ${e.message}")
        }
    }

    /**
     * Applies changes made on the server as they happen, for as long as the caller's scope
     * lives: a long poll that the server answers the moment the config is saved (or after
     * ~25 s with nothing new), so a change on the web page reaches the TV in about a second.
     * Call after [pull], which records where the server's config stood.
     */
    suspend fun watch() {
        while (true) {
            val since = seenUpdatedAt
            if (since == null) {
                // Nothing saved on the server yet, so nothing to wait on; check back now and then.
                kotlinx.coroutines.delay(IDLE_RECHECK_MS)
                pull()
                continue
            }
            val started = System.currentTimeMillis()
            try {
                val remote = api.getTvVisualizerConfig(wait = LONG_POLL_SEC, since = since)
                if (remote.updatedAt != since) {
                    lock.withLock {
                        seenUpdatedAt = remote.updatedAt
                        // A change of our own that has not reached the server yet wins; it is
                        // sent before the next pull.
                        if (pending == null) apply(remote.config)
                    }
                } else if (System.currentTimeMillis() - started < 1_000) {
                    // Answered at once with nothing new: a server too old to hold the request.
                    // Fall back to polling rather than spinning.
                    kotlinx.coroutines.delay(IDLE_RECHECK_MS)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.d("TvSync", "Settings watch failed, retrying: ${e.message}")
                kotlinx.coroutines.delay(RETRY_MS)
                pull()
            }
        }
    }

    fun push(change: TvVisualizerConfig) {
        scope.launch {
            lock.withLock {
                pending = merge(pending, change)
                try {
                    sendLocked(pending!!)
                } catch (e: Exception) {
                    DebugLog.d("TvSync", "Visualizer settings push failed, will retry: ${e.message}")
                }
            }
        }
    }

    /** Sends [change] and clears what was pending. Caller holds [lock]. */
    private suspend fun sendLocked(change: TvVisualizerConfig) {
        val saved = api.putTvVisualizerConfig(TvVisualizerConfigUpdate(change, updatedBy = deviceName))
        // Our own save: note it as seen so the long poll does not wake for it.
        seenUpdatedAt = saved.updatedAt
        pending = null
    }

    /** Uploads the effect stats gathered since the last upload; puts them back on failure. */
    fun uploadStats() {
        scope.launch {
            val reports = TvEffectStats.drain().filter { it.seconds > 0f || it.shows > 0 }
            if (reports.isEmpty()) return@launch
            try {
                api.postTvVisualizerStats(TvVisualizerStatsReport(deviceId, deviceName, reports))
                DebugLog.d("TvSync", "Uploaded stats for ${reports.size} effects")
            } catch (e: Exception) {
                TvEffectStats.restore(reports)
                DebugLog.d("TvSync", "Stats upload failed, kept for next time: ${e.message}")
            }
        }
    }

    private suspend fun current() = TvVisualizerConfig(
        enabled = settings.tvAmbientEnabled.first(),
        delaySec = settings.tvAmbientDelaySec.first(),
        beatReactive = settings.tvAmbientBeatReactive.first(),
        effectsOff = settings.tvAmbientEffectsOff.first().sorted(),
        rotateSec = settings.tvAmbientRotateSec.first(),
        info = settings.tvAmbientInfo.first(),
        transition = settings.tvAmbientTransition.first(),
        transitionMs = settings.tvAmbientTransitionMs.first(),
        colors = settings.tvAmbientColors.first(),
        trails = settings.tvAmbientTrails.first(),
        journeyLength = journeyNow().length,
        journeySpeed = journeyNow().speed,
        journeyRingPattern = journeyNow().ringPattern,
        journeyRings = journeyNow().rings,
        journeyFish = journeyNow().fish,
        journeyShuffle = journeyNow().shuffle,
        journeyStyle = journeyNow().style,
        journeyCamera = journeyNow().camera,
        journeyDrops = journeyNow().drops,
        journeyWeather = journeyNow().weather,
        journeyBoards = journeyNow().boards,
        journeyMirror = journeyNow().mirror,
        journeyKickFx = journeyNow().kickFx,
        journeyInterludes = journeyNow().interludes,
        journeySkies = journeyNow().skies,
        journeySkins = journeyNow().skins,
        journeyBends = journeyNow().bends,
        journeyDrums = journeyNow().drums,
        journeySong = journeyNow().song,
        journeySceneLength = journeyNow().sceneLength,
        moments = journeyNow().moments,
        momentsRate = journeyNow().momentRate,
        momentsGlimpses = journeyNow().glimpses,
        journeyOnly = journeyNow().only,
        momentsLength = journeyNow().momentLength,
        lyrics = journeyNow().lyrics,
        lyricsRate = journeyNow().lyricRate,
        lyricsStyle = journeyNow().lyricStyle,
        lyricsClean = journeyNow().lyricClean,
        glow = journeyNow().glow,
        intensity = journeyNow().intensity,
        noFlash = journeyNow().noFlash,
        lightTrails = journeyNow().lightTrails,
        lensFlares = journeyNow().flares,
        dropShatter = journeyNow().shatter,
        journeyPortal = journeyNow().portal,
        effectVotes = settings.tvEffectVotes.first().sorted(),
    )

    private suspend fun journeyNow() = JourneyOptions.decode(settings.tvJourneyOptions.first())

    /** Writes the server's values, skipping any that already match so DataStore is not churned. */
    private suspend fun apply(c: TvVisualizerConfig) {
        val now = current()
        var changed = 0
        suspend fun <T> set(remote: T?, local: T?, write: suspend (T) -> Unit) {
            if (remote != null && remote != local) {
                write(remote)
                changed++
            }
        }
        set(c.enabled, now.enabled) { settings.setTvAmbientEnabled(it) }
        set(c.delaySec, now.delaySec) { settings.setTvAmbientDelaySec(it) }
        set(c.beatReactive, now.beatReactive) { settings.setTvAmbientBeatReactive(it) }
        set(c.effectsOff?.sorted(), now.effectsOff) { settings.setTvAmbientEffectsOff(it.toSet()) }
        set(c.rotateSec, now.rotateSec) { settings.setTvAmbientRotateSec(it) }
        set(c.info, now.info) { settings.setTvAmbientInfo(it) }
        set(c.transition, now.transition) { settings.setTvAmbientTransition(it) }
        set(c.transitionMs, now.transitionMs) { settings.setTvAmbientTransitionMs(it) }
        set(c.colors, now.colors) { settings.setTvAmbientColors(it) }
        set(c.trails, now.trails) { settings.setTvAmbientTrails(it) }
        set(c.effectVotes?.sorted(), now.effectVotes) { settings.setTvEffectVotes(it) }
        // The Journey's options are stored as one value: merge the server's into it.
        val j = journeyNow()
        val remote = j.copy(
            length = c.journeyLength ?: j.length,
            speed = c.journeySpeed ?: j.speed,
            ringPattern = c.journeyRingPattern ?: j.ringPattern,
            rings = c.journeyRings ?: j.rings,
            fish = c.journeyFish ?: j.fish,
            shuffle = c.journeyShuffle ?: j.shuffle,
            style = c.journeyStyle ?: j.style,
            camera = c.journeyCamera ?: j.camera,
            drops = c.journeyDrops ?: j.drops,
            weather = c.journeyWeather ?: j.weather,
            boards = c.journeyBoards ?: j.boards,
            mirror = c.journeyMirror ?: j.mirror,
            kickFx = c.journeyKickFx ?: j.kickFx,
            interludes = c.journeyInterludes ?: j.interludes,
            skies = c.journeySkies ?: j.skies,
            skins = c.journeySkins ?: j.skins,
            bends = c.journeyBends ?: j.bends,
            drums = c.journeyDrums ?: j.drums,
            song = c.journeySong ?: j.song,
            sceneLength = c.journeySceneLength ?: j.sceneLength,
            moments = c.moments ?: j.moments,
            momentRate = c.momentsRate ?: j.momentRate,
            glimpses = c.momentsGlimpses ?: j.glimpses,
            only = c.journeyOnly ?: j.only,
            momentLength = c.momentsLength ?: j.momentLength,
            lyrics = c.lyrics ?: j.lyrics,
            lyricRate = c.lyricsRate ?: j.lyricRate,
            lyricStyle = c.lyricsStyle ?: j.lyricStyle,
            lyricClean = c.lyricsClean ?: j.lyricClean,
            glow = c.glow ?: j.glow,
            intensity = c.intensity ?: j.intensity,
            noFlash = c.noFlash ?: j.noFlash,
            lightTrails = c.lightTrails ?: j.lightTrails,
            flares = c.lensFlares ?: j.flares,
            shatter = c.dropShatter ?: j.shatter,
            portal = c.journeyPortal?.takeIf { it in com.zonik.app.ui.tv.JourneyOptions.PORTAL_LABELS.indices } ?: j.portal,
        )
        set(remote, j) { settings.setTvJourneyOptions(it.encode()) }
        if (changed > 0) DebugLog.d("TvSync", "Applied $changed visualizer settings from the server")
    }

    private companion object {
        const val LONG_POLL_SEC = 25
        const val IDLE_RECHECK_MS = 30_000L
        const val RETRY_MS = 15_000L
    }

    private fun merge(a: TvVisualizerConfig?, b: TvVisualizerConfig) = if (a == null) b else TvVisualizerConfig(
        enabled = b.enabled ?: a.enabled,
        delaySec = b.delaySec ?: a.delaySec,
        beatReactive = b.beatReactive ?: a.beatReactive,
        effectsOff = b.effectsOff ?: a.effectsOff,
        rotateSec = b.rotateSec ?: a.rotateSec,
        info = b.info ?: a.info,
        transition = b.transition ?: a.transition,
        transitionMs = b.transitionMs ?: a.transitionMs,
        colors = b.colors ?: a.colors,
        trails = b.trails ?: a.trails,
        journeyLength = b.journeyLength ?: a.journeyLength,
        journeySpeed = b.journeySpeed ?: a.journeySpeed,
        journeyRingPattern = b.journeyRingPattern ?: a.journeyRingPattern,
        journeyRings = b.journeyRings ?: a.journeyRings,
        journeyFish = b.journeyFish ?: a.journeyFish,
        journeyShuffle = b.journeyShuffle ?: a.journeyShuffle,
        journeyStyle = b.journeyStyle ?: a.journeyStyle,
        journeyCamera = b.journeyCamera ?: a.journeyCamera,
        journeyDrops = b.journeyDrops ?: a.journeyDrops,
        journeyWeather = b.journeyWeather ?: a.journeyWeather,
        journeyBoards = b.journeyBoards ?: a.journeyBoards,
        journeyMirror = b.journeyMirror ?: a.journeyMirror,
        journeyKickFx = b.journeyKickFx ?: a.journeyKickFx,
        journeyInterludes = b.journeyInterludes ?: a.journeyInterludes,
        journeySkies = b.journeySkies ?: a.journeySkies,
        journeySkins = b.journeySkins ?: a.journeySkins,
        journeyBends = b.journeyBends ?: a.journeyBends,
        journeyDrums = b.journeyDrums ?: a.journeyDrums,
        journeySong = b.journeySong ?: a.journeySong,
        journeySceneLength = b.journeySceneLength ?: a.journeySceneLength,
        moments = b.moments ?: a.moments,
        momentsRate = b.momentsRate ?: a.momentsRate,
        momentsGlimpses = b.momentsGlimpses ?: a.momentsGlimpses,
        journeyOnly = b.journeyOnly ?: a.journeyOnly,
        momentsLength = b.momentsLength ?: a.momentsLength,
        lyrics = b.lyrics ?: a.lyrics,
        lyricsRate = b.lyricsRate ?: a.lyricsRate,
        lyricsStyle = b.lyricsStyle ?: a.lyricsStyle,
        lyricsClean = b.lyricsClean ?: a.lyricsClean,
        glow = b.glow ?: a.glow,
        intensity = b.intensity ?: a.intensity,
        noFlash = b.noFlash ?: a.noFlash,
        lightTrails = b.lightTrails ?: a.lightTrails,
        lensFlares = b.lensFlares ?: a.lensFlares,
        dropShatter = b.dropShatter ?: a.dropShatter,
        journeyPortal = b.journeyPortal ?: a.journeyPortal,
        effectVotes = b.effectVotes ?: a.effectVotes,
    )
}
