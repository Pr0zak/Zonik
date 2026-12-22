package com.zonik.app.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.zonik.app.data.DebugLog
import com.zonik.app.data.repository.LibraryRepository
import com.zonik.app.data.repository.SettingsRepository
import com.zonik.core.model.Track
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Makes a mix from a spoken request without the server: [PhoneAi] reads it, [MixPicker] picks the songs. */
@Singleton
class PhoneMixer @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val library: LibraryRepository,
    private val settings: SettingsRepository,
    private val phoneAi: PhoneAi,
) {
    data class Mix(val name: String, val tracks: List<Track>)

    suspend fun available(): Boolean = settings.phoneAiMixes.first() && phoneAi.refresh() == PhoneAi.State.Ready

    suspend fun warmUp() {
        if (settings.phoneAiMixes.first()) phoneAi.warmUp()
    }

    /**
     * Null when the phone can't make one (no Gemini Nano, switched off, blocked because the
     * app isn't on screen, no answer, the named artist isn't in the library, or nothing fits): ask the server then.
     */
    suspend fun mix(query: String, size: Int, timeoutMs: Long = 20_000L): Mix? {
        if (!available()) return null
        return withContext(Dispatchers.Default) {
            val all = library.getAllTracksOnce()
            // With no connection only the downloaded tracks can play.
            val playable = if (isOnline()) all else all.filter { it.offlineCached }
            val request = phoneAi.ask(MixRequest.prompt(query, MixPicker.commonGenres(all)), timeoutMs)
                ?.let(MixRequest::parse) ?: return@withContext null
            val picked = MixPicker.pick(playable, request, size, query = query)
            DebugLog.d("PhoneMixer", "$request -> ${picked.size} of ${playable.size} tracks")
            if (picked.isEmpty()) null else Mix(request.name.ifBlank { "Your mix" }, picked.map { it.toDomain() })
        }
    }

    private fun isOnline(): Boolean {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return true
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}
