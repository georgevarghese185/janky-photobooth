package app.grapheneos.camera

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grapheneos.camera.photobooth.Auth
import app.grapheneos.camera.photobooth.PickupSettings
import app.grapheneos.camera.photobooth.TlsCert
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore

/**
 * Opt-in first-run setup for an isolated virtual camera. The host can then exercise the
 * regular tablet HTTPS API, checking the booth's certificate without disabling TLS checks.
 * Never bundle a password, an OAuth client or a developer's endpoint in this test.
 */
@RunWith(AndroidJUnit4::class)
class BoothEmulatorSetupTest {
    @Test
    fun prepareController() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("boothRehearsal") == "setup")
        assumeTrue(Build.HARDWARE == "ranchu" && context.packageName.endsWith(".pickup"))
        check(PickupSettings.read(context).origin.isNotBlank()) { "Set a private pickup origin" }

        Auth.init(context)
        val input = File(context.noBackupFilesDir, "rehearsal-password")
        val password = try {
            input.readText().trim()
        } finally {
            input.delete()
        }
        check(password.length >= 24)
        if (!Auth.hasPassword()) Auth.setPassword(password)
        check(Auth.checkPassword(password)) { "An existing password was left unchanged" }

        // Create the normal per-install key pair and export only the public certificate.
        TlsCert.fingerprint()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        File(context.cacheDir, "booth.cer").writeBytes(store.getCertificate("photobooth_tls").encoded)
    }
}
