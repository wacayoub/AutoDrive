package com.incardrive.home

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class VectorTileTest {
    private fun varint(value: Int) = ByteArrayOutputStream().apply {
        var v = value
        while (v and 0x7F.inv() != 0) { write(v and 0x7F or 0x80); v = v ushr 7 }
        write(v)
    }.toByteArray()

    private fun block(field: Int, data: ByteArray) = varint(field shl 3 or 2) + varint(data.size) + data
    private fun number(field: Int, value: Int) = varint(field shl 3) + varint(value)
    private fun zigzag(value: Int) = varint((value shl 1) xor (value shr 31))
    private fun packed(vararg values: ByteArray) = values.fold(ByteArray(0)) { all, v -> all + v }

    /** One street, 100,200 → 1100,200, called « Rue Barathon » (with another name in Arabic). */
    private val street = run {
        val shape = packed(varint(1 shl 3 or 1), zigzag(100), zigzag(200), varint(1 shl 3 or 2), zigzag(1000), zigzag(0))
        val tags = packed(varint(0), varint(0), varint(1), varint(1), varint(2), varint(2))
        val feature = block(2, tags) + number(3, 2) + block(4, shape)
        val layer = block(1, "transportation_name".toByteArray()) + block(2, feature) +
            block(3, "class".toByteArray()) + block(3, "name".toByteArray()) + block(3, "name:latin".toByteArray()) +
            block(4, block(1, "minor".toByteArray())) + block(4, block(1, "شارع".toByteArray())) +
            block(4, block(1, "Rue Barathon".toByteArray())) + number(5, 4096) + number(15, 2)
        block(3, layer)
    }

    @Test fun readsALine() {
        val feature = VectorTile.parse(street)["transportation_name"].single()
        assertEquals(MapFeature.LINE, feature.type)
        assertArrayEquals(intArrayOf(100, 200, 1100, 200), feature.points)
        assertEquals("minor", feature.tags["class"])
    }

    @Test fun namesAStreetInLatinLettersAlongItsDirection() {
        // 1000 units long: the name may be written at three places, the second in the middle.
        val labels = VectorTile.parse(street).labels(14, 8000, 6000)
        assertEquals(3, labels.size)
        val label = labels[1]
        assertEquals("Rue Barathon", label.text)
        assertEquals(MapLabel.STREET, label.kind)
        assertEquals(0f, label.angle, .01f)
        assertEquals((8000 + 600 / 4096.0) / (1 shl 14), label.x, 1e-12)
    }

    @Test fun refusesATileCutShort() {
        assertThrows(IllegalArgumentException::class.java) { VectorTile.parse(street.copyOf(street.size - 5)) }
    }

    @Test fun anEmptyTileIsTheOpenSea() = assertTrue(VectorTile.parse(ByteArray(0)).layers.isEmpty())

    @Test fun roadsWidenWithTheirImportanceAndTheZoom() {
        for (z in 12..18) for (rank in 1..5) assertTrue(MapPainter.roadWidth(rank, z) <= MapPainter.roadWidth(rank - 1, z))
        for (z in 13..18) assertTrue(MapPainter.roadWidth(5, z) > MapPainter.roadWidth(5, z - 1))
    }
}
