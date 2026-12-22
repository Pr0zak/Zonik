package com.zonik.app.data.repository

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.zonik.app.ui.util.isTvDevice
import com.zonik.core.model.ServerConfig
import com.zonik.core.security.CredentialCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore by preferencesDataStore(name = "settings")

@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.dataStore

    // hasSystemFeature is a binder round-trip — resolve it once, not on every flow emission.
    private val isTv: Boolean by lazy { context.isTvDevice() }

    // The API key and the device token are stored encrypted (see
    // CredentialCipher). DataStore re-emits on every settings change, and a Keystore decrypt is
    // not free, so the plain text of each stored value is kept and reused while the stored
    // value is unchanged. Two credentials alternate on every emission, hence a tiny map rather
    // than a single slot.
    private val revealed = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun reveal(stored: String?): String? {
        if (stored == null) return null
        revealed[stored]?.let { return it }
        val plain = CredentialCipher.decrypt(stored) ?: return null
        if (revealed.size > 8) revealed.clear()
        revealed[stored] = plain
        return plain
    }

    /**
     * The saved config, or null when signed out. A credential that can no longer be decrypted
     * (a backup restored onto another device) counts as signed out, so the user is sent to
     * sign in again instead of failing every request. A device-token login stores an empty
     * API key; a legacy login has no token.
     */
    private fun configFrom(prefs: Preferences): ServerConfig? {
        val url = prefs[SERVER_URL] ?: return null
        val username = prefs[USERNAME] ?: return null
        val apiKey = reveal(prefs[API_KEY]) ?: return null
        val token = prefs[DEVICE_TOKEN]?.let { reveal(it) ?: return null }?.takeIf { it.isNotBlank() }
        val config = ServerConfig(url, username, apiKey, token)
        return config.takeIf { it.hasCredentials }
    }

    val serverConfig: Flow<ServerConfig?> = dataStore.data.map { prefs -> configFrom(prefs) }

    val isLoggedIn: Flow<Boolean> = dataStore.data.map { prefs -> configFrom(prefs) != null }

    val wifiBitrate: Flow<Int> = dataStore.data.map { prefs ->
        prefs[WIFI_BITRATE] ?: 0
    }

    val cellularBitrate: Flow<Int> = dataStore.data.map { prefs ->
        prefs[CELLULAR_BITRATE] ?: 192
    }

    val lastSyncTime: Flow<Long> = dataStore.data.map { prefs ->
        prefs[LAST_SYNC] ?: 0L
    }

    val syncIntervalMinutes: Flow<Int> = dataStore.data.map { prefs ->
        prefs[SYNC_INTERVAL] ?: 60
    }

    val wifiOnly: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[WIFI_ONLY] ?: true
    }

    val scrobblingEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[SCROBBLING_ENABLED] ?: false
    }


    suspend fun saveServerConfig(config: ServerConfig) {
        dataStore.edit { prefs ->
            prefs[SERVER_URL] = config.url
            prefs[USERNAME] = config.username
            prefs[API_KEY] = CredentialCipher.encrypt(config.apiKey)
            val token = config.deviceToken?.takeIf { it.isNotBlank() }
            if (token != null) prefs[DEVICE_TOKEN] = CredentialCipher.encrypt(token)
            else prefs.remove(DEVICE_TOKEN)
        }
    }

    /**
     * Re-saves credentials stored in plain text by releases before they were encrypted. Runs
     * once per start; a no-op when they already are.
     */
    suspend fun encryptStoredCredentials() {
        dataStore.edit { prefs ->
            prefs[API_KEY]?.takeIf { !CredentialCipher.isEncrypted(it) }?.let {
                prefs[API_KEY] = CredentialCipher.encrypt(it)
            }
            prefs[DEVICE_TOKEN]?.takeIf { !CredentialCipher.isEncrypted(it) }?.let {
                prefs[DEVICE_TOKEN] = CredentialCipher.encrypt(it)
            }
            // Last.fm was removed from Zonik (server 0.63.0); drop a session key older builds stored.
            prefs.remove(LASTFM_SESSION_KEY)
        }
    }

    /**
     * The library fingerprint from the last completed sync, tagged with the server it came
     * from so pointing the app at another server never reads as "nothing changed".
     */
    val lastSyncedLibraryVersion: Flow<String?> = dataStore.data.map { prefs ->
        prefs[LAST_SYNC_LIBRARY_VERSION]
    }

    suspend fun setLastSyncedLibraryVersion(version: String?) {
        dataStore.edit { prefs ->
            if (version == null) prefs.remove(LAST_SYNC_LIBRARY_VERSION)
            else prefs[LAST_SYNC_LIBRARY_VERSION] = version
        }
    }

    suspend fun updateLastSyncTime(time: Long) {
        dataStore.edit { prefs -> prefs[LAST_SYNC] = time }
    }

    suspend fun setSyncInterval(minutes: Int) {
        dataStore.edit { prefs -> prefs[SYNC_INTERVAL] = minutes }
    }

    suspend fun setWifiBitrate(bitrate: Int) {
        dataStore.edit { prefs -> prefs[WIFI_BITRATE] = bitrate }
    }

    suspend fun setCellularBitrate(bitrate: Int) {
        dataStore.edit { prefs -> prefs[CELLULAR_BITRATE] = bitrate }
    }

    suspend fun setWifiOnly(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[WIFI_ONLY] = enabled }
    }

    suspend fun setScrobblingEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[SCROBBLING_ENABLED] = enabled }
    }


    val audioCacheSizeMb: Flow<Int> = dataStore.data.map { prefs ->
        prefs[AUDIO_CACHE_SIZE_MB] ?: 500
    }

    suspend fun setAudioCacheSizeMb(sizeMb: Int) {
        dataStore.edit { prefs -> prefs[AUDIO_CACHE_SIZE_MB] = sizeMb }
    }

    val coverArtCacheSizeMb: Flow<Int> = dataStore.data.map { prefs ->
        prefs[COVER_ART_CACHE_SIZE_MB] ?: 250
    }

    suspend fun setCoverArtCacheSizeMb(sizeMb: Int) {
        dataStore.edit { prefs -> prefs[COVER_ART_CACHE_SIZE_MB] = sizeMb }
    }

    val keepScreenOn: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[KEEP_SCREEN_ON] ?: false
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[KEEP_SCREEN_ON] = enabled }
    }

    val adaptiveBitrate: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[ADAPTIVE_BITRATE] ?: true
    }

    suspend fun setAdaptiveBitrate(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[ADAPTIVE_BITRATE] = enabled }
    }

    val cacheReadAhead: Flow<Int> = dataStore.data.map { prefs ->
        // TV has no offline story, and a deep read-ahead floods the pipe with whole-file
        // downloads that compete with the track the user just picked.
        prefs[CACHE_READ_AHEAD] ?: if (isTv) 1 else 5
    }

    suspend fun setCacheReadAhead(count: Int) {
        dataStore.edit { prefs -> prefs[CACHE_READ_AHEAD] = count }
    }

    /** Whether the TV shows its ambient visualizer at all. */
    val tvAmbientEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_ENABLED] ?: true
    }

    suspend fun setTvAmbientEnabled(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_ENABLED] = enabled }
    }

    /** Seconds of no remote input before the visualizer takes over, or 0 for on-demand only. */
    val tvAmbientDelaySec: Flow<Int> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_DELAY_SEC] ?: 10
    }

    suspend fun setTvAmbientDelaySec(seconds: Int) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_DELAY_SEC] = seconds }
    }

    /** Beat reactivity needs RECORD_AUDIO; without it the visuals still drift. */
    val tvAmbientBeatReactive: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_BEAT] ?: true
    }

    suspend fun setTvAmbientBeatReactive(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_BEAT] = enabled }
    }

    /**
     * `DemoEffect` names taken OUT of the visualizer's rotation. Stored this way round so an
     * effect added in a later release joins the rotation without anyone having to switch it on.
     */
    val tvAmbientEffectsOff: Flow<Set<String>> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_EFFECTS_OFF]?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    }

    suspend fun setTvAmbientEffectsOff(effects: Set<String>) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_EFFECTS_OFF] = effects.joinToString(",") }
    }

    /** Seconds between effect changes within a track; 0 changes only when the track does. */
    val tvAmbientRotateSec: Flow<Int> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_ROTATE_SEC] ?: 45
    }

    suspend fun setTvAmbientRotateSec(seconds: Int) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_ROTATE_SEC] = seconds }
    }

    /** Cover and title over the visuals: `ALWAYS`, `FADE` (show on track change, then hide) or `NEVER`. */
    val tvAmbientInfo: Flow<String> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_INFO] ?: "FADE"
    }

    suspend fun setTvAmbientInfo(mode: String) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_INFO] = mode }
    }

    /** Transition between effects: -1 to vary them, or a fixed wipe (see `DemoTransition`). */
    val tvAmbientTransition: Flow<Int> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_TRANSITION] ?: -1
    }

    suspend fun setTvAmbientTransition(kind: Int) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_TRANSITION] = kind }
    }

    /** How long a switch between visualizer effects takes, in milliseconds. */
    val tvAmbientTransitionMs: Flow<Int> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_TRANSITION_MS] ?: 1600
    }

    suspend fun setTvAmbientTransitionMs(ms: Int) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_TRANSITION_MS] = ms }
    }

    /** Where visualizer colours come from: "ALBUM", "RANDOM" or "CYCLE". */
    val tvAmbientColors: Flow<String> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_COLORS] ?: "ALBUM"
    }

    suspend fun setTvAmbientColors(mode: String) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_COLORS] = mode }
    }

    /** The Journey's options (JourneyOptions.encode), null until first changed. */
    val tvJourneyOptions: Flow<String?> = dataStore.data.map { prefs -> prefs[TV_JOURNEY_OPTIONS] }

    suspend fun setTvJourneyOptions(encoded: String) {
        dataStore.edit { prefs -> prefs[TV_JOURNEY_OPTIONS] = encoded }
    }

    /** More and less of an effect, from the remote: "NAME:2" each (EffectVotes). */
    val tvEffectVotes: Flow<List<String>> = dataStore.data.map { prefs ->
        prefs[TV_EFFECT_VOTES]?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
    }

    suspend fun setTvEffectVotes(votes: List<String>) {
        dataStore.edit { prefs -> prefs[TV_EFFECT_VOTES] = votes.joinToString(",") }
    }

    /** Motion trails on every visualizer effect. */
    val tvAmbientTrails: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[TV_AMBIENT_TRAILS] ?: false
    }

    suspend fun setTvAmbientTrails(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[TV_AMBIENT_TRAILS] = enabled }
    }

    val autoTabOrder: Flow<List<String>> = dataStore.data.map { prefs ->
        val raw = prefs[AUTO_TAB_ORDER]
        if (raw != null) raw.split(",") else listOf("mix", "recent", "library", "playlists")
    }

    suspend fun setAutoTabOrder(order: List<String>) {
        dataStore.edit { prefs -> prefs[AUTO_TAB_ORDER] = order.joinToString(",") }
    }

    suspend fun clearAll() {
        dataStore.edit { prefs ->
            // Remember where we were connected so the next sign-in can offer it again.
            val last = prefs[SERVER_URL]
            prefs.clear()
            if (last != null) prefs[LAST_SERVER_URL] = last
        }
    }

    /** The server of the last session, kept across sign-out (a discovery candidate). */
    val lastServerUrl: Flow<String?> = dataStore.data.map { prefs -> prefs[SERVER_URL] ?: prefs[LAST_SERVER_URL] }

    companion object {
        private val SERVER_URL = stringPreferencesKey("server_url")
        private val USERNAME = stringPreferencesKey("username")
        private val API_KEY = stringPreferencesKey("api_key")
        private val DEVICE_TOKEN = stringPreferencesKey("device_token")
        private val LAST_SERVER_URL = stringPreferencesKey("last_server_url")
        private val WIFI_BITRATE = intPreferencesKey("wifi_bitrate")
        private val CELLULAR_BITRATE = intPreferencesKey("cellular_bitrate")
        private val LAST_SYNC = longPreferencesKey("last_sync")
        private val LAST_SYNC_LIBRARY_VERSION = stringPreferencesKey("last_sync_library_version")
        private val SYNC_INTERVAL = intPreferencesKey("sync_interval")
        private val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        private val SCROBBLING_ENABLED = booleanPreferencesKey("scrobbling_enabled")
        // Only kept so the migration above can delete what older builds stored.
        private val LASTFM_SESSION_KEY = stringPreferencesKey("lastfm_session_key")
        private val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        private val ADAPTIVE_BITRATE = booleanPreferencesKey("adaptive_bitrate")
        private val AUDIO_CACHE_SIZE_MB = intPreferencesKey("audio_cache_size_mb")
        private val COVER_ART_CACHE_SIZE_MB = intPreferencesKey("cover_art_cache_size_mb")
        private val CACHE_READ_AHEAD = intPreferencesKey("cache_read_ahead")
        private val AUTO_TAB_ORDER = stringPreferencesKey("auto_tab_order")
        private val VISUALIZER_ENABLED = booleanPreferencesKey("visualizer_enabled")
        private val TV_AMBIENT_ENABLED = booleanPreferencesKey("tv_ambient_enabled")
        private val TV_AMBIENT_DELAY_SEC = intPreferencesKey("tv_ambient_delay_sec")
        private val TV_AMBIENT_BEAT = booleanPreferencesKey("tv_ambient_beat_reactive")
        private val TV_AMBIENT_EFFECTS_OFF = stringPreferencesKey("tv_ambient_effects_off")
        private val TV_AMBIENT_ROTATE_SEC = intPreferencesKey("tv_ambient_rotate_sec")
        private val TV_AMBIENT_INFO = stringPreferencesKey("tv_ambient_info")
        private val TV_AMBIENT_TRANSITION = intPreferencesKey("tv_ambient_transition")
        private val TV_AMBIENT_TRANSITION_MS = intPreferencesKey("tv_ambient_transition_ms")
        private val TV_AMBIENT_COLORS = stringPreferencesKey("tv_ambient_colors")
        private val TV_AMBIENT_TRAILS = booleanPreferencesKey("tv_ambient_trails")
        private val TV_JOURNEY_OPTIONS = stringPreferencesKey("tv_journey_options")
        private val TV_EFFECT_VOTES = stringPreferencesKey("tv_effect_votes")
        private val PHONE_AI_MIXES = booleanPreferencesKey("phone_ai_mixes")
        private val EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        private val EQ_PRESET = intPreferencesKey("eq_preset")
        private val EQ_BAND_LEVELS = stringPreferencesKey("eq_band_levels")
        private val OFFLINE_CACHE_ENABLED = booleanPreferencesKey("offline_cache_enabled")
        private val AUTO_CACHE_QUEUE = booleanPreferencesKey("auto_cache_queue")
        private val AUTO_CACHE_FAVORITES = booleanPreferencesKey("auto_cache_favorites")
        private val OFFLINE_STORAGE_LIMIT_MB = intPreferencesKey("offline_storage_limit_mb")
        private val LAST_QUEUE_TRACK_IDS = stringPreferencesKey("last_queue_track_ids")
        private val LAST_QUEUE_INDEX = intPreferencesKey("last_queue_index")
        private val LAST_QUEUE_POSITION_MS = longPreferencesKey("last_queue_position_ms")
        private val LAST_QUEUE_ENDLESS_MIX = booleanPreferencesKey("last_queue_endless_mix")
    }

    // -- Playback resume state --

    val lastQueueTrackIds: Flow<List<String>> = dataStore.data.map { prefs ->
        val raw = prefs[LAST_QUEUE_TRACK_IDS]
        if (raw.isNullOrEmpty()) emptyList() else raw.split(",")
    }

    val lastQueueIndex: Flow<Int> = dataStore.data.map { prefs ->
        prefs[LAST_QUEUE_INDEX] ?: 0
    }

    val lastQueuePositionMs: Flow<Long> = dataStore.data.map { prefs ->
        prefs[LAST_QUEUE_POSITION_MS] ?: 0L
    }

    /** True when the saved queue was Shuffle mix, so a resumed queue keeps topping itself up. */
    val lastQueueEndlessMix: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[LAST_QUEUE_ENDLESS_MIX] ?: false
    }

    suspend fun savePlaybackState(trackIds: List<String>, index: Int, positionMs: Long, endlessMix: Boolean) {
        dataStore.edit { prefs ->
            prefs[LAST_QUEUE_TRACK_IDS] = trackIds.joinToString(",")
            prefs[LAST_QUEUE_INDEX] = index
            prefs[LAST_QUEUE_POSITION_MS] = positionMs
            prefs[LAST_QUEUE_ENDLESS_MIX] = endlessMix
        }
    }

    val visualizerEnabled: Flow<Boolean> = dataStore.data.map { prefs -> prefs[VISUALIZER_ENABLED] ?: false }
    suspend fun setVisualizerEnabled(enabled: Boolean) { dataStore.edit { it[VISUALIZER_ENABLED] = enabled } }

    /** Make voice mixes with the phone's own AI where it has one. */
    val phoneAiMixes: Flow<Boolean> = dataStore.data.map { prefs -> prefs[PHONE_AI_MIXES] ?: true }
    suspend fun setPhoneAiMixes(enabled: Boolean) { dataStore.edit { it[PHONE_AI_MIXES] = enabled } }

    // Offline cache settings
    val offlineCacheEnabled: Flow<Boolean> = dataStore.data.map { prefs -> prefs[OFFLINE_CACHE_ENABLED] ?: false }
    suspend fun setOfflineCacheEnabled(enabled: Boolean) { dataStore.edit { it[OFFLINE_CACHE_ENABLED] = enabled } }

    val autoCacheQueue: Flow<Boolean> = dataStore.data.map { prefs -> prefs[AUTO_CACHE_QUEUE] ?: true }
    suspend fun setAutoCacheQueue(enabled: Boolean) { dataStore.edit { it[AUTO_CACHE_QUEUE] = enabled } }

    val autoCacheFavorites: Flow<Boolean> = dataStore.data.map { prefs -> prefs[AUTO_CACHE_FAVORITES] ?: true }
    suspend fun setAutoCacheFavorites(enabled: Boolean) { dataStore.edit { it[AUTO_CACHE_FAVORITES] = enabled } }

    val offlineStorageLimitMb: Flow<Int> = dataStore.data.map { prefs -> prefs[OFFLINE_STORAGE_LIMIT_MB] ?: 2048 }
    suspend fun setOfflineStorageLimitMb(sizeMb: Int) { dataStore.edit { it[OFFLINE_STORAGE_LIMIT_MB] = sizeMb } }

    val eqEnabled: Flow<Boolean> = dataStore.data.map { prefs -> prefs[EQ_ENABLED] ?: false }
    suspend fun setEqEnabled(enabled: Boolean) { dataStore.edit { it[EQ_ENABLED] = enabled } }

    val eqPreset: Flow<Int> = dataStore.data.map { prefs -> prefs[EQ_PRESET] ?: 0 }
    suspend fun setEqPreset(preset: Int) { dataStore.edit { it[EQ_PRESET] = preset } }

    val eqBandLevels: Flow<String?> = dataStore.data.map { prefs -> prefs[EQ_BAND_LEVELS] }
    suspend fun setEqBandLevels(levels: String?) {
        dataStore.edit { prefs ->
            if (levels != null) prefs[EQ_BAND_LEVELS] = levels
            else prefs.remove(EQ_BAND_LEVELS)
        }
    }
}
