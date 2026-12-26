package app.grapheneos.camera.photobooth

import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.decoder.Decoder
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.Base64

class PickupTest {
    private val origin = "https://photos.example"
    private val secret = "AgMEBQYHCAkKCwwNDg8QERITFBUWFxgZ"
    private val now = Instant.parse("2099-01-01T18:00:00Z")
    private val expiry = Instant.parse("2099-01-08T18:00:00Z")
    private val listId = "list_for_session_a"
    private val selection = listOf("a", "c", "d", "e")
    private val pickup = Pickup(origin, expiry, secret, selection)
    private val uploaded = mapOf(
        "e" to "jpeg_kept_0005", "a" to "jpeg_kept_0001", "b" to "jpeg_deleted_2",
        "d" to "jpeg_kept_0004", "c" to "jpeg_kept_0003",
    )

    @Test fun fiveCapturedOneDeletedMatchesServerFixture() {
        val manifest = pickup.manifest(uploaded, now)
        val fixture = JSONObject(File("../guest/test/pickup.json").readText())
        assertTrue(Pickup.matches(fixture, manifest))
        assertFalse(manifest.toString().contains(secret))
        assertFalse(manifest.toString().contains("jpeg_deleted"))
    }

    @Test fun partialAndEmptyUploads() {
        val photos = pickup.manifest(uploaded - "d", now).getJSONArray("files")
        assertEquals(3, photos.length())
        assertEquals(uploaded["e"], photos.getString(2))
        assertThrows(DriveException::class.java) { pickup.manifest(mapOf("b" to "jpeg_deleted_2"), now) }
        assertThrows(DriveException::class.java) { pickup.manifest(uploaded, expiry) }
    }

    @Test fun frozenSelectionAndSeparateSecrets() {
        val config = PickupSettings(origin, 7)
        val local = selection.toMutableList()
        val frozen = config.freeze(local, now)!!
        local.clear()
        assertEquals(4, frozen.manifest(uploaded, now).getJSONArray("files").length())
        assertEquals(expiry, frozen.expiresAt)
        assertNotEquals(frozen.url(listId), config.freeze(selection, now)!!.url(listId))
        assertEquals(24, Base64.getUrlDecoder().decode(frozen.url(listId).substringAfterLast('.')).size)
    }

    @Test fun retryRequiresSameListKeyExpiryAndOrder() {
        val restored = Pickup.read(JSONObject(pickup.json().toString()))
        assertEquals(pickup.url(listId), restored.url(listId))
        val expected = pickup.manifest(uploaded, now)
        assertTrue(Pickup.matches(expected, restored.manifest(uploaded, now)))
        for (variant in listOf(
            Pickup(origin, expiry, secret, selection.reversed()),
            Pickup(origin, expiry.plusSeconds(1), secret, selection),
            Pickup(origin, expiry, "different", selection),
        )) assertFalse(Pickup.matches(expected, variant.manifest(uploaded, now)))
        assertFalse(Pickup.matches(expected, JSONObject()))
    }

    @Test fun qrRoundTripUsesFragment() {
        val svg = QrSvg.of(pickup.url(listId))
        val size = Regex("viewBox=\"0 0 (\\d+)").find(svg)!!.groupValues[1].toInt()
        val matrix = BitMatrix(size - 4) // QrSvg adds a two-module border
        for (match in Regex("M(\\d+) (\\d+)h1").findAll(svg)) {
            matrix.set(match.groupValues[1].toInt() - 2, match.groupValues[2].toInt() - 2)
        }
        assertEquals("$origin/p#$listId.$secret", Decoder().decode(matrix).text)
    }

    @Test fun legacyAndOriginValidation() {
        assertNull(PickupSettings("", 7).freeze(selection))
        for (bad in listOf("http://host", "https://user@host", "$origin/p", "$origin?x", "$origin#y", "https://")) {
            assertThrows(IllegalArgumentException::class.java) { PickupSettings(bad, 7) }
        }
        assertThrows(IllegalArgumentException::class.java) { PickupSettings(origin, 0) }
        assertThrows(IllegalArgumentException::class.java) { PickupSettings(origin, 31) }
    }
}
