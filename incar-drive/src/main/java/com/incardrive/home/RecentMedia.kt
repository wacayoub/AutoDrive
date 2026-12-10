package com.incardrive.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * The last twelve things played (six radios for the Cabine), with their artwork, for the media card's covers: a tap opens the app that
 * played it. Kept in the app's own files, nothing leaves the head unit.
 */
internal class RecentMedia(context: Context) {
    /** One thing played; [look] is a fingerprint of its cover, so a radio's songs under one logo count once. */
    data class Item(val source: String, val title: String, val file: String, val look: String = "", val mediaId: String = "")

    private val folder = File(context.filesDir, "recent_media").apply { mkdirs() }
    private val prefs = context.getSharedPreferences(HomeActivity.PREFS, Context.MODE_PRIVATE)
    var items: List<Item> = decode(prefs.getString(KEY, null))
        private set
    private val covers = HashMap<String, Bitmap?>()

    init {
        // Lists kept before 1.0.30 have no fingerprints: worked out from the covers on the head unit, then the copies
        // of one cover (a radio's songs under its logo) folded into one.
        if (items.any { it.look.isEmpty() }) {
            val looked = items.map { item -> if (item.look.isNotEmpty()) item else item.copy(look = cover(item)?.let(::fingerprint).orEmpty()) }
            val kept = ArrayList<Item>()
            looked.forEach { item -> if (kept.none { same(it, item) }) kept += item else File(folder, item.file).delete() }
            items = kept
            prefs.edit().putString(KEY, encode(kept)).apply()
        }
    }

    /**
     * Remembers [title] from [source] with its [artwork] and the app's own id for it ([mediaId], a radio's station),
     * so a tap can play that very station again; true when the list changed.
     */
    fun add(source: String, title: String, artwork: Bitmap, mediaId: String? = null): Boolean {
        val look = fingerprint(artwork)
        val wanted = Item(source, title, "", look, mediaId.orEmpty())
        val existing = items.firstOrNull { same(it, wanted) }
        // Its cover file lost (cleared storage, an older version): saved again even when it is already first.
        val lost = existing != null && !File(folder, existing.file).exists()
        if (existing != null && items.first() == existing && !lost) return false
        // A new cover for the same thing (another programme's picture, another track under one id): saved again.
        val fresh = existing == null || existing.look != look || lost
        val file = existing?.file?.takeIf { !fresh } ?: "cover_${System.currentTimeMillis()}.png"
        if (fresh) runCatching {
            val small = Bitmap.createScaledBitmap(artwork, SIZE, SIZE, true)
            File(folder, file).outputStream().use { small.compress(Bitmap.CompressFormat.PNG, 90, it) }
            covers[file] = small
        }.onFailure { return false }
        val (kept, dropped) = merge(items, Item(source, title, file, look, mediaId.orEmpty()))
        dropped.forEach { File(folder, it.file).delete(); covers.remove(it.file) }
        if (existing != null && existing.file != file) { File(folder, existing.file).delete(); covers.remove(existing.file) }
        items = kept
        prefs.edit().putString(KEY, encode(kept)).apply()
        return true
    }

    fun cover(item: Item): Bitmap? = covers.getOrPut(item.file) { BitmapFactory.decodeFile(File(folder, item.file).path) }

    companion object {
        const val KEY = "recent_media"
        const val MAX = 12
        private const val SIZE = 160

        /** [item] first, without its older copy, at most [MAX]; and the ones that fell off the end. */
        fun merge(list: List<Item>, item: Item): Pair<List<Item>, List<Item>> {
            val all = listOf(item) + list.filterNot { same(it, item) }
            return all.take(MAX) to all.drop(MAX)
        }

        /** The same thing played: one app, and the same title or the same cover (a station's logo for every song). */
        fun same(a: Item, b: Item) = a.source == b.source && when {
            // One radio station, whatever plays on it.
            a.mediaId.isNotEmpty() && b.mediaId.isNotEmpty() -> a.mediaId == b.mediaId
            else -> a.title == b.title || (a.look.isNotEmpty() && a.look == b.look)
        }

        fun encode(list: List<Item>) = list.joinToString("\n") {
            listOf(it.source, it.file, "#" + it.look, "@" + it.mediaId.replace('\n', ' ').replace('\t', ' '),
                it.title.replace('\n', ' ').replace('\t', ' ')).joinToString("\t")
        }

        fun decode(text: String?): List<Item> = text.orEmpty().split('\n').mapNotNull { line ->
            val parts = line.split('\t', limit = 5)
            when {
                // Since 1.0.32: with the app's id for what played (« @ »).
                parts.size == 5 && parts[2].startsWith("#") && parts[3].startsWith("@") && listOf(parts[0], parts[1], parts[4]).all { it.isNotBlank() } ->
                    Item(parts[0], parts[4], parts[1], parts[2].removePrefix("#"), parts[3].removePrefix("@"))
                // Since 1.0.30: with the cover's fingerprint, marked by « # ».
                parts.size == 4 && parts[2].startsWith("#") && listOf(parts[0], parts[1], parts[3]).all { it.isNotBlank() } ->
                    Item(parts[0], parts[3], parts[1], parts[2].removePrefix("#"))
                parts.size == 3 && parts.all { it.isNotBlank() } -> Item(parts[0], parts[2], parts[1])
                else -> null
            }
        }

        /** A coarse fingerprint of a cover: 8 × 8 pixels, each colour in 8 steps; the same logo gives the same one. */
        fun fingerprint(artwork: Bitmap): String = runCatching {
            val tiny = Bitmap.createScaledBitmap(artwork, 8, 8, true)
            buildString {
                for (y in 0 until 8) for (x in 0 until 8) {
                    val c = tiny.getPixel(x, y)
                    append((c shr 21) and 7).append((c shr 13) and 7).append((c shr 5) and 7)
                }
            }
        }.getOrDefault("")
    }
}
