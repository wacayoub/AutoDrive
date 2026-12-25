package com.incardrive.home

import android.util.LruCache
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * The map's shapes from OpenFreeMap: OpenStreetMap's data, free, without a key or an account, open to applications that
 * identify themselves. Fetched only around the car, kept on the head unit for a month. Called from the map's own threads.
 */
internal class MapData(private val folder: File) {
    class Piece(val tile: VectorTile, val z: Int)

    /** Shapes are heavy, a town's names are not: names last as long as the pictures drawn from the same tile. */
    private val shapes = object : LruCache<String, VectorTile>(5) {}
    private val names = object : LruCache<String, List<MapLabel>>(64) {}
    private val locks = Array(8) { Any() }

    fun labels(z: Int, x: Int, y: Int): List<MapLabel>? = names.get("$z/$x/$y")

    /** The shapes for tile [z]/[x]/[y]: its own up to level 14, the deepest there is, else the level 14 tile around it. */
    fun shapes(z: Int, x: Int, y: Int): Piece? {
        val dataZ = minOf(z, DEEPEST)
        val dx = x shr (z - dataZ)
        val dy = y shr (z - dataZ)
        val key = "$dataZ/$dx/$dy"
        // Two pictures of the same tile wait for one download.
        synchronized(locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]) {
            shapes.get(key)?.let { return Piece(it, dataZ) }
            val file = File(folder, "$key.gz")
            val known = if (file.length() > 0) runCatching { VectorTile.parse(unzip(file.readBytes())) }.getOrNull() else null
            val tile = known ?: run {
                val data = download(dataZ, dx, dy) ?: return null
                val fresh = VectorTile.parse(unzip(data))
                file.parentFile?.mkdirs()
                // Written aside first: a power cut must not leave half a tile.
                val part = File(folder, "$key.part")
                part.writeBytes(data)
                part.renameTo(file)
                fresh
            }
            names.put(key, tile.labels(dataZ, dx, dy))
            shapes.put(key, tile)
            return Piece(tile, dataZ)
        }
    }

    private fun download(z: Int, x: Int, y: Int): ByteArray? {
        val now = System.currentTimeMillis()
        if (now < blockedUntil) return null
        val data = runCatching {
            address(false)?.let { fetch(fill(it, z, x, y)) }
                // The weekly map replaced the one known here: ask for its address again, once.
                ?: address(true)?.let { fetch(fill(it, z, x, y)) }
        }.getOrNull()
        if (data == null) blockedUntil = now + 60_000
        return data
    }

    private fun fill(address: String, z: Int, x: Int, y: Int) =
        address.replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y")

    /** Where this week's tiles are, kept a day. */
    @Synchronized
    private fun address(renew: Boolean): String? {
        val file = File(folder, "address.txt")
        val now = System.currentTimeMillis()
        if (!renew && file.isFile && now - file.lastModified() in 0..DAY_MS) file.readText().takeIf(::trusted)?.let { return it }
        val fresh = fetch("$HOST/planet")?.let { JSONObject(String(unzip(it))).getJSONArray("tiles").getString(0) }?.takeIf(::trusted)
            ?: return null
        folder.mkdirs()
        file.writeText(fresh)
        return fresh
    }

    private fun trusted(address: String) = address.startsWith("$HOST/") && "{z}" in address

    /** The answer as sent, zipped or not; null when there is none. */
    private fun fetch(address: String): ByteArray? {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 12_000
            connection.setRequestProperty("User-Agent", "IncarDrive (+https://github.com/wacayoub/AutoDrive)")
            connection.setRequestProperty("Accept-Encoding", "gzip")
            return when (connection.responseCode) {
                200 -> connection.inputStream.use { read(it, MAX_ZIPPED) }
                // Nothing there, the open sea.
                204 -> ByteArray(0)
                else -> null
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun unzip(data: ByteArray): ByteArray {
        if (data.size < 2 || data[0] != 0x1F.toByte() || data[1] != 0x8B.toByte()) return data
        return GZIPInputStream(ByteArrayInputStream(data)).use { read(it, MAX_PLAIN) } ?: throw IllegalArgumentException("tile too large")
    }

    private fun read(input: InputStream, most: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            out.write(buffer, 0, count)
            if (out.size() > most) return null
        }
    }

    /** Tiles older than a month go, and the oldest ones beyond [MOST_BYTES]. */
    fun tidy() {
        val limit = System.currentTimeMillis() - 30 * DAY_MS
        var total = 0L
        folder.walkTopDown().filter { it.isFile && it.name != "address.txt" }.toList().sortedByDescending { it.lastModified() }.forEach {
            total += it.length()
            if (it.lastModified() < limit || total > MOST_BYTES) it.delete()
        }
    }

    @Volatile private var blockedUntil = 0L

    companion object {
        const val DEEPEST = 14
        private const val HOST = "https://tiles.openfreemap.org"
        private const val DAY_MS = 24L * 3600 * 1000
        private const val MAX_ZIPPED = 3 * 1024 * 1024
        private const val MAX_PLAIN = 12 * 1024 * 1024
        private const val MOST_BYTES = 80L * 1024 * 1024
        @Volatile private var shared: MapData? = null

        /** One for the process: a rebuilt screen finds the names and shapes again. */
        fun of(folder: File) = shared ?: synchronized(this) { shared ?: MapData(folder).also { shared = it } }
    }
}
