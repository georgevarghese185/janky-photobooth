package app.grapheneos.camera.photobooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceGeometryTest {
    private fun face(x: Float, y: Float, s: Float = 100f, nose: Float = 0.5f, seen: Long = 0) = Face(
        Pt(x, y - s * 0.6f), Pt(x, y + s * 0.6f), Pt(x - s / 2, y), Pt(x + s / 2, y),
        Pt(x - s / 2 + s * nose, y), Pt(x - s / 4, y), Pt(x + s / 4, y), seen,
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
    fun tiltIsClockwise() {
        val f = Face(Pt(110f, 0f), Pt(0f, 110f), Pt(0f, 0f), Pt(110f, 110f), Pt(55f, 55f), Pt(30f, 30f), Pt(80f, 80f))
        assertEquals(45f, f.tilt, 0.5f)
    }

    @Test
    fun farEarDisappearsOnATurnedHead() {
        assertEquals(2, FaceGeometry.ears(face(500f, 500f)).size)
        val left = FaceGeometry.ears(face(500f, 500f, nose = 0.95f))
        assertTrue(left.single().flip)
    }

    @Test
    fun duplicatesAreDroppedAndNeighboursKept() {
        val faces = listOf(face(100f, 100f), face(104f, 101f), face(210f, 100f))
        assertEquals(2, FaceGeometry.withoutDuplicates(faces).size)
    }

    @Test
    fun missedFacesStayForAMoment() {
        val old = listOf(face(100f, 100f, seen = 1000))
        assertEquals(1, FaceGeometry.follow(old, emptyList(), 1300, 400).size)
        assertEquals(0, FaceGeometry.follow(old, emptyList(), 1500, 400).size)
    }
}
