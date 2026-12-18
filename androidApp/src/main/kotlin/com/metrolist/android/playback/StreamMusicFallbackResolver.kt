/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import android.os.SystemClock
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.PlaybackFailureCategory
import com.metrolist.shared.youtube.playback.PlaybackResource
import com.metrolist.shared.youtube.playback.StreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException

internal const val STREAM_MUSIC_PROFILE_ID = "streammusic-server"

private const val PRIMARY_TIMEOUT_MS = 20_000L
private const val PRIMARY_FAILURE_LIMIT = 2
private const val FAILURE_MEMORY_MS = 10 * 60_000L
private val YOUTUBE_VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")

/**
 * Builds the `/api/stream` address from what the user typed. A query in that address (the pairing link's
 * `?sk=` or an access `?token=`) is kept, since that is how the server authenticates this player.
 */
internal fun streamMusicStreamUrl(
    serverAddress: String,
    videoId: String,
): String? {
    val address = serverAddress.trim()
    if (!address.startsWith("http://", ignoreCase = true) && !address.startsWith("https://", ignoreCase = true)) return null
    val base = address.substringBefore('?').substringBefore('#').trimEnd('/')
    val query = address.substringAfter('?', "").substringBefore('#')
    return "$base/api/stream/$videoId" + if (query.isEmpty()) "" else "?$query"
}

/** Plays from the user's own StreamMusic server when YouTube extraction or its media URLs keep failing. */
internal class StreamMusicFallbackResolver(
    private val primary: StreamResolver,
    private val serverAddress: () -> String,
) : StreamResolver by primary {
    private class Failures(
        val count: Int,
        val atMs: Long,
    )

    private val primaryFailures = ConcurrentHashMap<String, Failures>()
    private val serverFailures = ConcurrentHashMap<String, Failures>()

    override suspend fun resolve(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
    ): PlaybackResource =
        withFallback(videoId, hints, emptySet()) {
            primary.resolve(videoId, hints, audioQuality, sourceSong)
        }

    override suspend fun refresh(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
    ): PlaybackResource =
        withFallback(videoId, hints, emptySet()) {
            primary.refresh(videoId, hints, audioQuality, sourceSong)
        }

    override suspend fun resolveRemote(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
        refresh: Boolean,
        excludedProfiles: Set<String>,
    ): PlaybackResource =
        withFallback(videoId, hints, excludedProfiles) {
            primary.resolveRemote(videoId, hints, audioQuality, sourceSong, refresh, excludedProfiles)
        }

    override suspend fun reportPlaybackFailure(
        videoId: String,
        clientName: String?,
        responseCode: Int?,
        profileId: String?,
        hints: ContentHints,
        category: PlaybackFailureCategory,
    ) {
        if (profileId == STREAM_MUSIC_PROFILE_ID) {
            serverFailures.record(videoId)
            return
        }
        primaryFailures.record(videoId)
        primary.reportPlaybackFailure(videoId, clientName, responseCode, profileId, hints, category)
    }

    override suspend fun clearPlaybackFailures(videoId: String) {
        primaryFailures.remove(videoId)
        serverFailures.remove(videoId)
        primary.clearPlaybackFailures(videoId)
    }

    private suspend fun withFallback(
        videoId: String,
        hints: ContentHints,
        excludedProfiles: Set<String>,
        resolvePrimary: suspend () -> PlaybackResource,
    ): PlaybackResource {
        // The server only sends audio; a failed video request reaches it through the player's audio retry.
        val server =
            streamMusicStreamUrl(serverAddress(), videoId)?.takeIf {
                hints.wantVideo != true &&
                    YOUTUBE_VIDEO_ID.matches(videoId) &&
                    STREAM_MUSIC_PROFILE_ID !in excludedProfiles &&
                    serverFailures.recentCount(videoId) == 0
            } ?: return resolvePrimary()

        if (primaryFailures.recentCount(videoId) >= PRIMARY_FAILURE_LIMIT) return serverResource(videoId, server)
        return try {
            withTimeoutOrNull(PRIMARY_TIMEOUT_MS) { resolvePrimary() }
                ?: run {
                    Timber.w(TimeoutException(), "YouTube resolve timed out, using StreamMusic videoId=%s", videoId)
                    serverResource(videoId, server)
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "YouTube resolve failed, using StreamMusic videoId=%s", videoId)
            serverResource(videoId, server)
        }
    }

    private fun serverResource(
        videoId: String,
        url: String,
    ) = PlaybackResource(
        videoId = videoId,
        url = url,
        headers = emptyMap(),
        loudnessDb = null,
        expiresAt = null,
        clientName = STREAM_MUSIC_PROFILE_ID,
        profileId = STREAM_MUSIC_PROFILE_ID,
        requireBoundedRange = false,
    )

    private fun ConcurrentHashMap<String, Failures>.record(videoId: String) {
        val now = SystemClock.elapsedRealtime()
        put(videoId, Failures(recentCount(videoId) + 1, now))
    }

    private fun ConcurrentHashMap<String, Failures>.recentCount(videoId: String): Int =
        get(videoId)?.takeIf { SystemClock.elapsedRealtime() - it.atMs < FAILURE_MEMORY_MS }?.count ?: 0
}
