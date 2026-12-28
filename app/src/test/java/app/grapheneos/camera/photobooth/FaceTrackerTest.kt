package app.grapheneos.camera.photobooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceTrackerTest {
    private val w = 1280
    private val h = 960

    private fun face(x: Float, y: Float, seen: Long, s: Float = 150f) = Face(
        listOf(
            Pt(x, y - s * 0.6f), Pt(x, y + s * 0.6f), Pt(x - s / 2, y), Pt(x + s / 2, y), Pt(x, y + s * 0.1f),
            Pt(x - s / 4, y - s * 0.1f), Pt(x + s / 4, y - s * 0.1f), Pt(x, y + s * 0.35f),
        ),
        seen,
    )

    @Test
    fun newFacesGrowIn() {
        val t = FaceTracker()
        assertTrue(t.at(1000).isEmpty())
        t.update(listOf(face(400f, 400f, 1000)), 1000)
        assertTrue(t.at(1000).single().grown < 0.5f)
        assertEquals(1f, t.at(1300).single().grown, 0.001f)
    }

    @Test
    fun movingFacesAreMetWhereTheyWillBe() {
        val t = FaceTracker()
        // half a pixel per ms to the right, found every 100 ms
        for (ms in 1000L..1500L step 100) t.update(listOf(face(300f + (ms - 1000) * 0.5f, 400f, ms)), ms)
        val now = t.at(1600).single().center.x
        assertTrue("$now", now > 580f && now <= 602f) // it's really at 600, and was last seen at 550
    }

    @Test
    fun stillFacesDoNotDrift() {
        val t = FaceTracker()
        for (i in 0L..10L) t.update(listOf(face(400f + i % 2, 400f, 1000 + i * 100)), 1000 + i * 100)
        assertEquals(400f, t.at(2100).single().center.x, 1.5f)
    }

    @Test
    fun missedFacesStayForAMomentAndAreLookedForUpClose() {
        val t = FaceTracker()
        t.update(listOf(face(300f, 400f, 1000), face(900f, 400f, 1000)), 1000)
        t.update(listOf(face(300f, 400f, 1100)), 1100)
        assertEquals(2, t.at(1200).size)
        val close = t.regions(w, h)[1]
        assertTrue(close.w < w / 2 && 900 in close.x until close.x + close.w)
        t.update(listOf(face(300f, 400f, 1700)), 1700)
        assertEquals(1, t.at(1700).size)
    }

    @Test
    fun everyPartOfThePictureGetsSearched() {
        for (known in listOf(false, true)) {
            val t = FaceTracker()
            val looked = mutableListOf<Region>()
            var ms = 1000L
            repeat(30) {
                if (known) t.update(listOf(face(300f, 400f, ms)), ms)
                looked += t.regions(w, h)
                ms += 100
            }
            for (tile in FaceGeometry.searchRegions(w, h).dropLast(1)) {
                assertTrue(looked.any { it.x == tile.x && it.y == tile.y && it.w == tile.w && it.h == tile.h })
            }
            assertTrue(t.sawEverything)
            t.reset()
            assertFalse(t.sawEverything)
        }
    }
}
