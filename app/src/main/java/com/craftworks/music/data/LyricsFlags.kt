package com.craftworks.music.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import com.craftworks.music.R
import com.craftworks.music.data.repository.LyricsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.craftworks.music.BuildConfig
import com.craftworks.music.data.model.Lyrics
import com.craftworks.music.data.model.id
import com.craftworks.music.data.model.providerId
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Lyrics the listener marked as wrong from Now Playing, kept so they can be looked into later.
 *
 * Each flag is a JSON line in `lyrics_flags.jsonl` in the app's private files. Nothing on the
 * device can read that file directly - `run-as` needs a debuggable build, and Fire OS keeps
 * `Android/data` from adb - so [LyricsFlagsProvider] serves it to adb's shell:
 *
 *     adb shell content query --uri content://com.craftworks.music.lyricsflags/flags
 *     adb shell content delete --uri content://com.craftworks.music.lyricsflags/flags --where "id='<id>'"
 *
 * The `json` column is the whole record; delete with no `--where` clears every flag.
 *
 * The file is also what the flag buttons read: a button shows as flagged while a record covers the
 * lyrics on screen, and pressing it again removes that record. So a flag deleted over adb
 * un-flags itself, and a track that later gets different lyrics reads as unflagged.
 */
@Serializable
data class LyricsFlag(
    val id: String,
    val flaggedAt: Long,
    val appVersion: String,
    val device: String,
    val songId: String?,
    val providerId: String?,
    val title: String?,
    val artist: String?,
    /** What the lyrics sources were searched under - see `lyricsArtist` in MediaModel. */
    val lyricsArtist: String?,
    val lyricsAlbumArtist: String?,
    val album: String?,
    val isrc: String?,
    val durationMs: Long?,
    /** Where playback was when the flag was raised - the line that looked wrong is near it. */
    val positionMs: Long,
    val source: String,
    val syncType: String,
    /** The lyrics as shown: `[mm:ss.cc] text` per line, untimed lines without a stamp. */
    val lines: List<String>,
    /**
     * Fingerprint of [lines], so a flag stops counting once the track gets different lyrics from
     * the same source. Flags written before this existed have none and match on source alone.
     */
    val linesHash: Int? = null,
)

object LyricsFlags {
    private const val FILE_NAME = "lyrics_flags.jsonl"
    private val json = Json { ignoreUnknownKeys = true }

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    fun create(
        metadata: MediaMetadata?,
        durationMs: Long?,
        positionMs: Long,
        lyrics: Lyrics,
    ): LyricsFlag {
        val extras = metadata?.extras
        return LyricsFlag(
            id = UUID.randomUUID().toString().substring(0, 8),
            flaggedAt = System.currentTimeMillis(),
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
            songId = metadata?.id,
            providerId = metadata?.providerId,
            title = metadata?.title?.toString(),
            artist = metadata?.artist?.toString(),
            lyricsArtist = extras?.getString("lyricsArtist"),
            lyricsAlbumArtist = extras?.getString("lyricsAlbumArtist"),
            album = metadata?.albumTitle?.toString(),
            isrc = extras?.getString("isrc"),
            durationMs = durationMs?.takeIf { it > 0 },
            positionMs = positionMs,
            source = lyrics.source.name,
            syncType = lyrics.syncType.name,
            lines = lyrics.lines.filter { it.lines.isNotEmpty() }.map { line ->
                val text = line.lines.joinToString(" / ") { it.text }
                if (line.startMs < 0) text else "[${timestamp(line.startMs)}] $text"
            },
            linesHash = linesHash(lyrics),
        )
    }

    // The empty interlude lines the TTML parser adds between sung lines are left out, so a flag
    // made before they existed still matches the same lyrics.
    private fun linesHash(lyrics: Lyrics): Int = lyrics.lines.filter { it.lines.isNotEmpty() }.map { line ->
        line.startMs.toString() + line.lines.joinToString(" / ") { it.text }
    }.hashCode()

    /** Whether [flag] was raised against these very lyrics of this very track. */
    private fun covers(flag: LyricsFlag, metadata: MediaMetadata?, lyrics: Lyrics): Boolean =
        flag.songId == metadata?.id &&
                flag.providerId == metadata?.providerId &&
                flag.source == lyrics.source.name &&
                (flag.linesHash == null || flag.linesHash == linesHash(lyrics))

    fun isFlagged(context: Context, metadata: MediaMetadata?, lyrics: Lyrics): Boolean =
        metadata?.id != null && all(context).any { covers(it, metadata, lyrics) }

    /** Bumped whenever a flag is added or removed, so screens showing the state re-read it. */
    private val changes = MutableStateFlow(0)

    /** Whether the lyrics showing for [metadata] have been flagged, kept up to date. */
    @Composable
    fun rememberFlagged(metadata: MediaMetadata?, lyrics: Lyrics?): State<Boolean> {
        val appContext = LocalContext.current.applicationContext
        val version by changes.collectAsState()
        return produceState(false, metadata?.id, metadata?.providerId, lyrics, version) {
            value = lyrics != null &&
                    withContext(Dispatchers.IO) { isFlagged(appContext, metadata, lyrics) }
        }
    }

    /**
     * Flags the lyrics showing for the controller's current item, or - when they are flagged
     * already - takes the flag off again. Says which it did.
     */
    fun toggleCurrent(context: Context, mediaController: MediaController?, scope: CoroutineScope) {
        val lyrics = LyricsState.lyrics.value ?: return
        val metadata = mediaController?.mediaMetadata
        val flag = create(
            metadata,
            mediaController?.duration,
            mediaController?.currentPosition ?: 0L,
            lyrics
        )
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            val message = runCatching {
                if (isFlagged(appContext, metadata, lyrics)) {
                    remove(appContext) { covers(it, metadata, lyrics) }
                    R.string.now_playing_lyrics_unflagged
                } else {
                    add(appContext, flag)
                    R.string.now_playing_lyrics_flagged
                }
            }.onFailure { Log.e("Lyrics", "Could not update a lyrics flag", it) }
                .getOrDefault(R.string.now_playing_lyrics_flag_failed)
            changes.update { it + 1 }
            withContext(Dispatchers.Main) {
                Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Synchronized
    fun add(context: Context, flag: LyricsFlag) {
        file(context).appendText(json.encodeToString(flag) + "\n")
        Log.i("Lyrics", "Flagged lyrics ${flag.id}: ${flag.title} - ${flag.artist} from ${flag.source}")
    }

    @Synchronized
    fun all(context: Context): List<LyricsFlag> {
        val file = file(context)
        if (!file.exists()) return emptyList()
        return file.readLines().filter { it.isNotBlank() }.mapNotNull {
            runCatching { json.decodeFromString<LyricsFlag>(it) }.getOrNull()
        }
    }

    /** Removes the flags [matching] picks, or all of them; returns how many went. */
    @Synchronized
    fun remove(context: Context, matching: (LyricsFlag) -> Boolean = { true }): Int {
        val flags = all(context)
        val kept = flags.filterNot(matching)
        file(context).writeText(kept.joinToString("") { json.encodeToString(it) + "\n" })
        return flags.size - kept.size
    }

    private fun timestamp(ms: Int): String =
        String.format(Locale.ROOT, "%02d:%02d.%02d", ms / 60000, ms / 1000 % 60, ms % 1000 / 10)
}

/**
 * Hands the lyrics flags to adb (see [LyricsFlags]). Exported, but readable and writable only
 * with `android.permission.DUMP`, which the shell holds and no ordinary app can be granted.
 */
class LyricsFlagsProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cursor = MatrixCursor(arrayOf("id", "flagged_at", "title", "artist", "source", "json"))
        LyricsFlags.all(context!!).forEach {
            cursor.addRow(arrayOf<Any?>(it.id, it.flaggedAt, it.title, it.artist, it.source, Json.encodeToString(it)))
        }
        return cursor
    }

    /** `--where "id='abc123'"` removes one flag; no selection removes them all. */
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = selection?.let { Regex("""id\s*=\s*'([^']*)'""").find(it)?.groupValues?.get(1) }
        if (selection != null && id == null) return 0
        return LyricsFlags.remove(context!!) { id == null || it.id == id }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
