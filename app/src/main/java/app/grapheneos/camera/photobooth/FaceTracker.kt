package app.grapheneos.camera.photobooth

/**
 * Remembers the faces in the live picture between searches. Finding faces takes longer than a frame
 * lasts, so it happens on the side: [regions] says where to look next, [update] takes what was found,
 * and [at] says where the faces should be by now. No Android in here, and [at] works from any thread.
 *
 * Times are in ms, when the picture was taken and not when the search was done.
 */
class FaceTracker {
    /** [velocity] is in pixels per ms. */
    private class Track(val face: Face, val velocity: Pt, val bornMs: Long) {
        fun at(ms: Long): Face {
            val ahead = (ms - face.seenMs).coerceIn(0, LEAD_MS).toFloat()
            // standing still is never quite still
            if (velocity.length * 100f < face.size * STILL) return face
            return face.movedBy(velocity * ahead)
        }
    }

    @Volatile
    private var tracks = emptyList<Track>()

    // only used by the thread that searches
    private var lost = emptyList<Face>()
    private var tile = 0
    private var turn = 0

    /** True once every part of the picture has been searched. */
    @Volatile
    var sawEverything = false
        private set

    fun reset() {
        tracks = emptyList()
        lost = emptyList()
        tile = 0
        turn = 0
        sawEverything = false
    }

    /**
     * Where to look in the next picture. Known faces come first and take one look. Then whoever was
     * just missed, up close, or one more part of the picture in case somebody new is there.
     */
    fun regions(w: Int, h: Int): List<Region> {
        val everywhere = FaceGeometry.searchRegions(w, h)
        val whole = everywhere.last()
        val tiles = everywhere.dropLast(1)
        fun nextTile(): Region {
            if (tile == tiles.size) tile = 0
            return tiles[tile++].also { if (tile == tiles.size) sawEverything = true }
        }
        val known = tracks.map { it.face }
        if (known.isEmpty()) return listOf(whole, nextTile())
        val around = FaceGeometry.regionAround(known, w, h)
        turn++
        return when {
            lost.isNotEmpty() -> listOf(around) + lost.take(2).map { FaceGeometry.regionAround(listOf(it), w, h) }
            turn % 2 == 0 -> listOf(around, nextTile())
            else -> listOf(around)
        }
    }

    /** [found] in the picture taken at [atMs]. */
    fun update(found: List<Face>, atMs: Long) {
        val left = tracks.toMutableList()
        val seen = found.map { f ->
            val old = left.filter { it.at(atMs).isSameAs(f) }.minByOrNull { (it.at(atMs).center - f.center).length }
            if (old == null) return@map Track(f, Pt(0f, 0f), atMs)
            left -= old
            val passed = atMs - old.face.seenMs
            val velocity = if (passed <= 0) old.velocity else {
                old.velocity * 0.2f + (f.center - old.face.center) * (0.8f / passed)
            }
            Track(f, velocity, old.bornMs)
        }
        val missed = left.filter { atMs - it.face.seenMs < HOLD_MS }
        lost = missed.map { it.face }
        tracks = seen + missed
    }

    /** The faces as they should be at [ms]. New ones grow in. */
    fun at(ms: Long): List<Face> = tracks.filter { ms - it.face.seenMs < HOLD_MS }.map { t ->
        val age = ((ms - t.bornMs) / GROW_MS.toFloat()).coerceIn(0f, 1f)
        val rest = 1f - age
        t.at(ms).grownTo(1f - 0.7f * rest * rest * rest)
    }

    companion object {
        /** A face that isn't found any more stays this long. */
        const val HOLD_MS = 600L
        private const val GROW_MS = 200L
        private const val LEAD_MS = 220L // people don't move the same way for long
        private const val STILL = 0.03f // of its size in a tenth of a second
    }
}
