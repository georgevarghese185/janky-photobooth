package app.grapheneos.camera.photobooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceGeometryTest {
    private fun face(x: Float, y: Float, s: Float = 100f, seen: Long = 0) = Face(
        listOf(
            Pt(x, y - s * 0.6f), Pt(x, y + s * 0.6f), Pt(x - s / 2, y), Pt(x + s / 2, y), Pt(x, y + s * 0.1f),
            Pt(x - s / 4, y - s * 0.1f), Pt(x + s / 4, y - s * 0.1f), Pt(x, y + s * 0.35f),
        ),
        seen,
    )

    @Test
    fun regionsCoverTheImage() {
        for ((w, h) in listOf(1280 to 960, 960 to 1280, 1280 to 720, 2048 to 1536)) {
            val tiles = FaceGeometry.searchRegions(w, h)
            assertTrue(tiles.all { it.x >= 0 && it.y >= 0 && it.x + it.w <= w && it.y + it.h <= h })
            for (x in 0 until w step 40) for (y in 0 until h step 40) {
                assertTrue(tiles.dropLast(1).any { x in it.x until it.x + it.w && y in it.y until it.y + it.h })
            }
        }
    }

    @Test
    fun hatSitsOnTopOfAnUprightHead() {
        val f = face(500f, 500f)
        assertEquals(0f, f.tilt, 0.01f)
        val hat = FaceGeometry.hat(f)
        assertEquals(500f, hat.anchor.x, 0.01f)
        assertTrue(hat.anchor.y < f.top.y)
    }

    @Test
    fun crownsSitAboveTheEyes() {
        val f = face(500f, 500f)
        for (p in listOf(FaceGeometry.flowers(f), FaceGeometry.tiara(f), FaceGeometry.rings(f), FaceGeometry.veil(f))) {
            assertEquals(500f, p.anchor.x, 0.01f)
            assertTrue(p.anchor.y < f.top.y)
            assertTrue(p.width > f.size)
        }
    }

    @Test
    fun tiltIsClockwise() {
        val f = Face(listOf(Pt(110f, 0f), Pt(0f, 110f)) + List(6) { Pt(55f, 55f) })
        assertEquals(45f, f.tilt, 0.5f)
    }

    @Test
    fun warpsNeverFold() {
        val f = face(500f, 500f)
        for (prop in Prop.entries) for (b in FaceGeometry.bulges(f, prop)) {
            val along = List(101) { i ->
                val p = b.center + Pt(b.radius * i / 100f, 0f)
                (p + b.shift(p)).x
            }
            assertTrue("$prop", along.zipWithNext().all { (a, c) -> c > a })
            assertEquals(b.center.x + b.radius, along.last(), 0.01f)
        }
    }

    @Test
    fun duplicatesAreDroppedAndNeighboursKept() {
        val faces = listOf(face(100f, 100f), face(104f, 101f), face(210f, 100f))
        assertEquals(2, FaceGeometry.withoutDuplicates(faces).size)
    }
}
