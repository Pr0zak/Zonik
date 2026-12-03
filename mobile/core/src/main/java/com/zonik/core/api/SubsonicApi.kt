package com.zonik.core.api

import com.zonik.core.model.*
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

interface SubsonicApi {

    @GET("rest/ping.view")
    suspend fun ping(): PingResponse

    @GET("rest/getArtists.view")
    suspend fun getArtists(): ArtistsResponse

    @GET("rest/getArtist.view")
    suspend fun getArtist(@Query("id") id: String): ArtistDetailResponse

    @GET("rest/getAlbum.view")
    suspend fun getAlbum(@Query("id") id: String): AlbumDetailResponse

    @GET("rest/getAlbumList2.view")
    suspend fun getAlbumList2(
        @Query("type") type: String = "newest",
        @Query("size") size: Int = 50,
        @Query("offset") offset: Int = 0
    ): AlbumListResponse

    @GET("rest/search3.view")
    suspend fun search3(
        @Query("query") query: String,
        @Query("artistCount") artistCount: Int = 20,
        @Query("artistOffset") artistOffset: Int = 0,
        @Query("albumCount") albumCount: Int = 20,
        @Query("albumOffset") albumOffset: Int = 0,
        @Query("songCount") songCount: Int = 50,
        @Query("songOffset") songOffset: Int = 0
    ): SearchResponse

    @GET("rest/getSong.view")
    suspend fun getSong(@Query("id") id: String): SongResponse

    @GET("rest/getArtistInfo2.view")
    suspend fun getArtistInfo2(
        @Query("id") id: String,
        @Query("count") count: Int = 12
    ): ArtistInfo2Response

    @GET("rest/getTopSongs.view")
    suspend fun getTopSongs(
        @Query("artist") artist: String,
        @Query("count") count: Int = 10
    ): TopSongsResponse

    @GET("rest/getRandomSongs.view")
    suspend fun getRandomSongs(
        @Query("size") size: Int = 50,
        @Query("genre") genre: String? = null
    ): RandomSongsResponse

    @GET("rest/getGenres.view")
    suspend fun getGenres(): GenresResponse

    @GET("rest/getPlaylists.view")
    suspend fun getPlaylists(): PlaylistsResponse

    @GET("rest/getPlaylist.view")
    suspend fun getPlaylist(@Query("id") id: String): PlaylistDetailResponse

    @GET("rest/getStarred2.view")
    suspend fun getStarred2(): Starred2Response

    @GET("rest/star.view")
    suspend fun star(
        @Query("id") id: String? = null,
        @Query("albumId") albumId: String? = null,
        @Query("artistId") artistId: String? = null
    ): StarResponse

    @GET("rest/unstar.view")
    suspend fun unstar(
        @Query("id") id: String? = null,
        @Query("albumId") albumId: String? = null,
        @Query("artistId") artistId: String? = null
    ): StarResponse

    @FormUrlEncoded
    @POST("rest/scrobble.view")
    suspend fun scrobble(
        @Field("id") id: String,
        @Field("submission") submission: Boolean = true,
        @Field("time") time: Long? = null
    ): ScrobbleResponse

    // Saves what's queued so the server can show "up next" (Music Map trail).
    @GET("rest/savePlayQueue.view")
    suspend fun savePlayQueue(
        @Query("id") ids: List<String>,
        @Query("current") current: String? = null,
        @Query("position") positionMs: Long? = null
    ): StarResponse

    @GET("rest/setRating.view")
    suspend fun setRating(
        @Query("id") id: String,
        @Query("rating") rating: Int
    ): StarResponse

    @GET("rest/getSimilarSongs2.view")
    suspend fun getSimilarSongs2(
        @Query("id") id: String,
        @Query("count") count: Int = 50
    ): RandomSongsResponse

    @GET("rest/getSongsByGenre.view")
    suspend fun getSongsByGenre(
        @Query("genre") genre: String,
        @Query("count") count: Int = 50,
        @Query("offset") offset: Int = 0
    ): SongsByGenreResponse

    @GET("rest/getNowPlaying.view")
    suspend fun getNowPlaying(): NowPlayingResponse

    /** Zonik extension: a fingerprint of everything a full sync fetches. */
    @GET("rest/getLibraryVersion.view")
    suspend fun getLibraryVersion(): LibraryVersionResponse
}
