package me.avinas.tempo.data.aimp

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.avinas.tempo.data.local.dao.ListeningEventDao
import me.avinas.tempo.data.local.entities.EnrichedMetadata
import me.avinas.tempo.data.local.entities.EnrichmentStatus
import me.avinas.tempo.data.local.entities.GenreSource
import me.avinas.tempo.data.local.entities.ListeningEvent
import me.avinas.tempo.data.repository.ArtistLinkingService
import me.avinas.tempo.data.repository.StatsRepository
import me.avinas.tempo.data.repository.TrackResolver

/**
 * Imports a user-selected AIMP Android MusicLibrary.db.
 *
 * The source DB is opened read-only. AIMP's playcount is authoritative for the number
 * of qualifying plays (AIMP increments it after its completion threshold), while the
 * history table supplies timestamps. AIMP does not store actual listened milliseconds,
 * so this importer deliberately uses the full track runtime per counted play: a maximum
 * listening-time estimate, not a measured duration. Undated count/history differences
 * are reconstructed near the beginning of the known history so lifetime totals match
 * playcount without inventing precise timestamps.
 */
@Singleton
class AimpImportService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackResolver: TrackResolver,
    private val listeningEventDao: ListeningEventDao,
    private val artistLinkingService: ArtistLinkingService,
    private val enrichedMetadataDao: me.avinas.tempo.data.local.dao.EnrichedMetadataDao,
    private val statsRepository: StatsRepository,
) {
    companion object {
        private const val TAG = "AimpImport"
        const val IMPORT_SOURCE = "com.aimp.player.import"
        private const val RECONSTRUCTED_IMPORT_SOURCE = "com.aimp.player.import.reconstructed"
        private const val MAX_FILE_SIZE_BYTES = 512L * 1024L * 1024L
        private const val MAX_TRACKS = 200_000
        private const val INSERT_BATCH_SIZE = 500
        private const val MAX_TOTAL_PLAY_EVENTS = 500_000L
        private const val MAX_TRACK_DURATION_MS = 6L * 60L * 60L * 1000L
        private const val SYNTHETIC_EVENT_SPACING_MS = 60_001L
        private const val WORK_DIR_PREFIX = "aimp_import_"
    }

    private val _importState = MutableStateFlow<ImportState>(ImportState.Idle)
    val importState: StateFlow<ImportState> = _importState.asStateFlow()

    sealed class ImportState {
        data object Idle : ImportState()
        data class Reading(val fileName: String) : ImportState()
        data class Importing(
            val current: Int,
            val total: Int,
            val tracksCreated: Int,
            val eventsCreated: Int,
        ) : ImportState()
        data class Completed(val result: ImportResult) : ImportState()
        data class Error(val message: String) : ImportState()
    }

    data class ImportResult(
        val tracksFound: Int,
        val newTracks: Int,
        val historyRowsFound: Int,
        val eventsCreated: Int,
        val duplicatesSkipped: Int,
        val unmatchedHistoryRows: Int,
        val invalidTimestampRows: Int,
        /** AIMP plays counted without a corresponding usable history timestamp. */
        val undatedPlayCount: Long,
        /** History rows that exceed AIMP's own playcount and are not counted as plays. */
        val historyRowsNotCountedAsPlays: Long,
        /** Sum of (track duration × AIMP playcount), in milliseconds. */
        val estimatedMaxListeningTimeMs: Long,
    )

    private data class AimpTrack(
        val trackId: Long,
        val durationMs: Long?,
        val playCount: Long,
        val dateAddedMs: Long?,
        val datePlayedMs: Long?,
    )

    suspend fun importFromUri(uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "$WORK_DIR_PREFIX${System.currentTimeMillis()}")
        val stagedDb = File(workDir, "MusicLibrary.db")
        var sourceDb: SQLiteDatabase? = null

        try {
            workDir.mkdirs()
            _importState.value = ImportState.Reading(displayName(uri) ?: "MusicLibrary.db")
            copyUriWithLimit(uri, stagedDb)

            val db = SQLiteDatabase.openDatabase(
                stagedDb.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
            sourceDb = db

            val trackColumns = tableColumns(db, "tracks")
            val historyColumns = tableColumns(db, "history")
            if (!trackColumns.containsAll(setOf("uri", "partId"))) {
                throw IllegalArgumentException("The selected database does not have a supported AIMP tracks table.")
            }
            if (!historyColumns.containsAll(setOf("uri", "partId", "date"))) {
                throw IllegalArgumentException("The selected database does not contain AIMP listening history.")
            }

            val trackCount = scalarCount(db, "tracks")
            if (trackCount > MAX_TRACKS) {
                throw IllegalArgumentException("The AIMP library is larger than the safe import limit of $MAX_TRACKS tracks.")
            }
            val historyCount = scalarCount(db, "history")
            val trackQuery = buildTrackQuery(db, trackColumns)
            val resolvedTracks = HashMap<String, AimpTrack>(trackCount.coerceAtLeast(16))
            val metadataWritten = HashSet<Long>()
            var newTracks = 0

            db.rawQuery(trackQuery, null).use { cursor ->
                var index = 0
                while (cursor.moveToNext()) {
                    coroutineContext.ensureActive()
                    if (index % 32 == 0) {
                        _importState.value = ImportState.Importing(index, trackCount, newTracks, 0)
                    }

                    val uriValue = cursor.stringOrNull("aimp_uri")
                    if (uriValue == null) {
                        index++
                        continue
                    }
                    val partId = cursor.longOrNull("aimp_part_id") ?: 0L
                    val rawTitle = cursor.stringOrNull("track_title")
                    val title = rawTitle?.takeIf { it.isNotBlank() } ?: titleFromUri(uriValue)
                    if (title.isBlank()) {
                        index++
                        continue
                    }
                    val artist = cursor.stringOrNull("artist_name")?.takeIf { it.isNotBlank() } ?: "Unknown artist"
                    val album = cursor.stringOrNull("album_name")?.takeIf { it.isNotBlank() }
                    val durationMs = secondsToMillis(cursor.doubleOrNull("track_duration"))
                    val year = cursor.stringOrNull("release_year")?.let(::extractYear)
                    val genre = cursor.stringOrNull("genre_name")?.takeIf { it.isNotBlank() }
                    val playCount = cursor.longOrNull("play_count")?.coerceAtLeast(0L) ?: 0L
                    val dateAddedMs = normalizeTimestamp(cursor.longOrNull("date_added"))
                    val datePlayedMs = normalizeTimestamp(cursor.longOrNull("date_played"))

                    val resolution = trackResolver.resolve(
                        TrackResolver.Query(
                            title = title,
                            artist = artist,
                            album = album,
                            duration = durationMs,
                        ),
                    )
                    if (resolution.isNewTrack) {
                        newTracks++
                        try {
                            artistLinkingService.linkArtistsForTrack(resolution.track)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not link imported AIMP artist for track ${resolution.trackId}", e)
                        }
                    }

                    if (metadataWritten.add(resolution.trackId)) {
                        try {
                            enrichedMetadataDao.insertIfAbsent(
                                EnrichedMetadata(
                                    trackId = resolution.trackId,
                                    albumTitle = album,
                                    releaseYear = year,
                                    artistName = artist,
                                    trackDurationMs = durationMs,
                                    genres = genre?.let(::listOf) ?: emptyList(),
                                    genreSource = if (genre != null) GenreSource.AIMP else GenreSource.NONE,
                                    enrichmentStatus = EnrichmentStatus.PENDING,
                                    cacheTimestamp = System.currentTimeMillis(),
                                ),
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not store imported AIMP metadata for track ${resolution.trackId}", e)
                        }
                    }

                    resolvedTracks[key(uriValue, partId)] = AimpTrack(
                        trackId = resolution.trackId,
                        durationMs = durationMs,
                        playCount = playCount,
                        dateAddedMs = dateAddedMs,
                        datePlayedMs = datePlayedMs,
                    )
                    index++
                }
            }

            val historyByTrack = HashMap<String, MutableList<Long>>()
            val eventBatch = ArrayList<ListeningEvent>(INSERT_BATCH_SIZE)
            var eventsCreated = 0
            var duplicatesSkipped = 0
            var unmatchedHistoryRows = 0
            var invalidTimestampRows = 0
            var historyRowsSeen = 0

            val expectedPlayEvents = resolvedTracks.values.sumOf { it.playCount }
            if (expectedPlayEvents > MAX_TOTAL_PLAY_EVENTS) {
                throw IllegalArgumentException(
                    "The AIMP database contains more than $MAX_TOTAL_PLAY_EVENTS counted plays; " +
                        "the safe import limit was reached.",
                )
            }

            suspend fun flush() {
                if (eventBatch.isEmpty()) return
                val insertResult = listeningEventDao.insertAllBatchedWithDedup(eventBatch.toList())
                eventsCreated += insertResult.inserted
                duplicatesSkipped += insertResult.skipped
                eventBatch.clear()
            }

            // Read the dated history first. The lifetime playcount remains the source of
            // truth for how many plays AIMP counted; history is used only to date them.
            db.rawQuery(
                "SELECT uri, partId, date FROM history ORDER BY date ASC",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    coroutineContext.ensureActive()
                    historyRowsSeen++
                    if (historyRowsSeen % 64 == 0) {
                        _importState.value = ImportState.Importing(
                            current = historyRowsSeen,
                            total = historyCount,
                            tracksCreated = newTracks,
                            eventsCreated = eventsCreated,
                        )
                    }

                    val uriValue = cursor.stringOrNull("uri")
                    val partId = cursor.longOrNull("partId")
                    if (uriValue == null || partId == null) {
                        unmatchedHistoryRows++
                        continue
                    }
                    val trackKey = key(uriValue, partId)
                    if (resolvedTracks[trackKey] == null) {
                        unmatchedHistoryRows++
                        continue
                    }
                    val timestamp = normalizeTimestamp(cursor.longOrNull("date"))
                    if (timestamp == null) {
                        invalidTimestampRows++
                        continue
                    }
                    historyByTrack.getOrPut(trackKey) { ArrayList() }.add(timestamp)
                }
            }

            var undatedPlays = 0L
            var historyRowsNotCountedAsPlays = 0L
            var estimatedMaxListeningTimeMs = 0L
            var processedTracks = 0

            for ((trackKey, track) in resolvedTracks) {
                coroutineContext.ensureActive()
                processedTracks++
                if (processedTracks % 32 == 0) {
                    _importState.value = ImportState.Importing(
                        current = processedTracks,
                        total = resolvedTracks.size,
                        tracksCreated = newTracks,
                        eventsCreated = eventsCreated,
                    )
                }

                val fullTrackDurationMs = track.durationMs ?: 0L
                estimatedMaxListeningTimeMs += fullTrackDurationMs * track.playCount

                val datedHistory = historyByTrack[trackKey].orEmpty().sorted()
                // AIMP's playcount already applies its own completion threshold. If its
                // raw history has extra starts beyond that counter, only the newest N
                // rows are qualifying plays; the older excess is not counted.
                val keptDated = datedHistory.takeLast(track.playCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                historyRowsNotCountedAsPlays += (datedHistory.size - keptDated.size).coerceAtLeast(0).toLong()

                // The counter may exceed the number of timestamped history rows (or some
                // history dates may be invalid). Reconstruct that remainder before the
                // earliest dated play. This preserves lifetime totals without pretending
                // those extra plays have exact timestamps.
                val undatedCount = (track.playCount - keptDated.size.toLong()).coerceAtLeast(0L)
                val syntheticTimestamps = buildUndatedTimestamps(
                    count = undatedCount.toInt(),
                    dateAddedMs = track.dateAddedMs,
                    firstKnownHistoryMs = keptDated.firstOrNull(),
                    lastPlayedMs = track.datePlayedMs,
                )
                undatedPlays += syntheticTimestamps.size.toLong()

                val eventTimestamps =
                    (syntheticTimestamps.map { it to true } + keptDated.map { it to false })
                        .sortedBy { it.first }
                for ((timestamp, isReconstructed) in eventTimestamps) {
                    // AIMP increments playcount only after its own ~60% threshold.
                    // The precise listened duration is unavailable, so playDuration
                    // intentionally uses the full runtime (100%) as the maximum estimate.
                    // Reconstructed, undated plays carry a lower source-authority rank.
                    eventBatch += ListeningEvent(
                        track_id = track.trackId,
                        timestamp = timestamp,
                        playDuration = fullTrackDurationMs,
                        completionPercentage = 60,
                        source = if (isReconstructed) RECONSTRUCTED_IMPORT_SOURCE else IMPORT_SOURCE,
                        wasSkipped = false,
                        isReplay = false,
                        estimatedDurationMs = track.durationMs,
                        pauseCount = 0,
                        sessionId = null,
                        endTimestamp = if (fullTrackDurationMs > 0L) timestamp + fullTrackDurationMs else null,
                    )
                    if (eventBatch.size >= INSERT_BATCH_SIZE) flush()
                }
            }
            flush()

            if (eventsCreated > 0) {
                try {
                    statsRepository.invalidateCache()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Could not invalidate Tempo statistics after AIMP import", e)
                }
            }

            val result = ImportResult(
                tracksFound = trackCount,
                newTracks = newTracks,
                historyRowsFound = historyRowsSeen,
                eventsCreated = eventsCreated,
                duplicatesSkipped = duplicatesSkipped,
                unmatchedHistoryRows = unmatchedHistoryRows,
                invalidTimestampRows = invalidTimestampRows,
                undatedPlayCount = undatedPlays,
                historyRowsNotCountedAsPlays = historyRowsNotCountedAsPlays,
                estimatedMaxListeningTimeMs = estimatedMaxListeningTimeMs,
            )
            _importState.value = ImportState.Completed(result)
            Log.i(
                TAG,
                "AIMP import finished: ${result.tracksFound} tracks, ${result.eventsCreated} events, " +
                    "${result.duplicatesSkipped} duplicates skipped",
            )
            result
        } catch (e: CancellationException) {
            _importState.value = ImportState.Idle
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "AIMP import failed", e)
            _importState.value = ImportState.Error(e.message ?: "AIMP import failed.")
            throw e
        } finally {
            sourceDb?.close()
            workDir.deleteRecursively()
        }
    }

    private fun buildTrackQuery(db: SQLiteDatabase, tracks: Set<String>): String {
        val artists = tableColumns(db, "artists")
        val albums = tableColumns(db, "albums")
        val genres = tableColumns(db, "genres")
        val joins = mutableListOf<String>()

        var artistExpression = "''"
        if (artists.containsAll(setOf("id", "name")) && "artist_id" in tracks) {
            joins += "LEFT JOIN artists a ON a.id = t.artist_id"
            artistExpression = "COALESCE(NULLIF(a.name, ''), '')"
        }
        if (artists.containsAll(setOf("id", "name")) && "album_artist_id" in tracks) {
            joins += "LEFT JOIN artists aa ON aa.id = t.album_artist_id"
            artistExpression =
                if ("artist_id" in tracks) {
                    "COALESCE(NULLIF(a.name, ''), NULLIF(aa.name, ''), '')"
                } else {
                    "COALESCE(NULLIF(aa.name, ''), '')"
                }
        }

        val albumExpression =
            if (albums.containsAll(setOf("id", "name")) && "album_id" in tracks) {
                joins += "LEFT JOIN albums al ON al.id = t.album_id"
                "NULLIF(al.name, '')"
            } else {
                "NULL"
            }

        val genreExpression =
            if (genres.containsAll(setOf("id", "name")) && "genre_id" in tracks) {
                joins += "LEFT JOIN genres g ON g.id = t.genre_id"
                "NULLIF(g.name, '')"
            } else {
                "NULL"
            }

        val titleParts = mutableListOf<String>()
        if ("title" in tracks) titleParts += "NULLIF(t.title, '')"
        if ("file_name" in tracks) titleParts += "NULLIF(t.file_name, '')"
        if (titleParts.isEmpty()) titleParts += "''"
        val titleExpression = "COALESCE(${titleParts.joinToString(", ")}, '')"
        val durationExpression = when {
            "duration" in tracks -> "t.duration"
            "file_duration" in tracks -> "t.file_duration"
            else -> "NULL"
        }
        val yearExpression = if ("year" in tracks) "NULLIF(t.year, '')" else "NULL"
        val playCountExpression = if ("playcount" in tracks) "t.playcount" else "0"
        val dateAddedExpression = if ("date_added" in tracks) "t.date_added" else "NULL"
        val datePlayedExpression = if ("date_played" in tracks) "t.date_played" else "NULL"

        return """
            SELECT
                t.uri AS aimp_uri,
                t.partId AS aimp_part_id,
                $titleExpression AS track_title,
                $artistExpression AS artist_name,
                $albumExpression AS album_name,
                $genreExpression AS genre_name,
                $durationExpression AS track_duration,
                $yearExpression AS release_year,
                $playCountExpression AS play_count,
                $dateAddedExpression AS date_added,
                $datePlayedExpression AS date_played
            FROM tracks t
            ${joins.joinToString("\n")}
            ORDER BY track_title COLLATE NOCASE
        """.trimIndent()
    }

    private fun tableColumns(db: SQLiteDatabase, table: String): Set<String> {
        val columns = LinkedHashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) columns += cursor.getString(nameIndex)
            }
        }
        return columns
    }

    private fun scalarCount(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    /**
     * Places undated AIMP play-count remainder before the oldest known history entry.
     * If AIMP has a usable date-added value, the missing plays are spread evenly from
     * that date to the first known history timestamp. Otherwise they are spaced just
     * before the first history entry. With no history at all, datePlayed is the best
     * available anchor and is used as the last reconstructed play.
     */
    private fun buildUndatedTimestamps(
        count: Int,
        dateAddedMs: Long?,
        firstKnownHistoryMs: Long?,
        lastPlayedMs: Long?,
    ): List<Long> {
        if (count <= 0) return emptyList()

        val firstHistory = firstKnownHistoryMs?.takeIf { it > 0L }
        val dateAdded = dateAddedMs?.takeIf { it > 0L }
        if (firstHistory != null) {
            if (dateAdded != null && dateAdded < firstHistory) {
                val span = firstHistory - dateAdded
                val minimumSpan = SYNTHETIC_EVENT_SPACING_MS * (count + 1L)
                if (span >= minimumSpan) {
                    return (1..count).map { index ->
                        dateAdded + (span / (count + 1L)) * index
                    }
                }
            }
            return (count downTo 1).map { offset ->
                (firstHistory - SYNTHETIC_EVENT_SPACING_MS * offset).coerceAtLeast(1L)
            }
        }

        val anchor = lastPlayedMs?.takeIf { it > 0L } ?: dateAdded ?: return emptyList()
        return (count downTo 1).map { offset ->
            (anchor - SYNTHETIC_EVENT_SPACING_MS * (offset - 1L)).coerceAtLeast(1L)
        }
    }

    private fun key(uri: String, partId: Long): String = "$uri\u0000$partId"

    private fun normalizeTimestamp(raw: Long?): Long? {
        val value = raw ?: return null
        return when {
            value in 1_000_000_000L..99_999_999_999L -> value * 1000L
            value in 100_000_000_000L..9_999_999_999_999L -> value
            else -> null
        }
    }

    private fun secondsToMillis(seconds: Double?): Long? {
        if (seconds == null || !seconds.isFinite() || seconds <= 0.0 || seconds > 21_600.0) return null
        return (seconds * 1000.0).roundToLong().coerceIn(1L, MAX_TRACK_DURATION_MS)
    }

    private fun extractYear(value: String): Int? =
        Regex("(?:19|20)\\d{2}").find(value)?.value?.toIntOrNull()

    private fun titleFromUri(uri: String): String {
        val fileName = uri.substringAfterLast('/').substringAfterLast(':')
        return fileName.substringBeforeLast('.', fileName).trim().trim('.')
    }

    private fun displayName(uri: Uri): String? =
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the selected AIMP database name", e)
            null
        }

    private suspend fun copyUriWithLimit(uri: Uri, destination: File) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Tempo could not open the selected file.")
        input.use { source ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_FILE_SIZE_BYTES) {
                        throw IllegalArgumentException("The selected AIMP database is larger than 512 MB.")
                    }
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    private fun Cursor.stringOrNull(column: String): String? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getString(index)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun Cursor.longOrNull(column: String): Long? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getLong(index)
    }

    private fun Cursor.doubleOrNull(column: String): Double? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getDouble(index)
    }

    fun resetState() {
        _importState.value = ImportState.Idle
    }
}
