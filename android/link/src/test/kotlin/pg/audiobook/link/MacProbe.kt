package pg.audiobook.link

import org.junit.Assume.assumeTrue
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** The real Mac code in `SyncProbe`. `PG_SYNC_PROBE` is the path of the built program. */
class MacProbe {
    /** Below the range from which macOS takes ports for outgoing connections, which could take this one before the Mac. */
    val port = generateSequence { (20_000..45_000).random() }.first { isFree(it) }
    val addresses = listOf(MacAddress("127.0.0.1", port))
    private val folder = Files.createTempDirectory("mac").toFile()
    private var process: Process? = null
    private lateinit var output: BufferedReader

    fun launch(vararg options: String) {
        val path = System.getenv("PG_SYNC_PROBE")
        assumeTrue("Set PG_SYNC_PROBE", path != null)
        val started = ProcessBuilder(path, "$port", folder.path, File("../../architektura/migracje").canonicalPath, *options).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        process = started
        output = started.inputStream.bufferedReader()
        assertEquals("READY $port", output.readLine())
    }

    fun tell(command: String): String {
        process!!.outputStream.apply { write("$command\n".toByteArray()) }.flush()
        return output.readLine()
    }

    private fun isFree(port: Int) = try {
        ServerSocket(port).close()
        true
    } catch (_: IOException) {
        false
    }

    fun stop() {
        process?.destroyForcibly()?.waitFor()
    }

    fun close() {
        stop()
        folder.deleteRecursively()
    }
}

object TestKeys {
    val PASSWORD = "test-only".toCharArray()

    fun identity(store: KeyStore) =
        PhoneIdentity(store.getKey("key", PASSWORD) as PrivateKey, store.getCertificate("key") as X509Certificate)

    fun store(curve: String = "secp256r1"): KeyStore {
        val file = File.createTempFile("key", ".p12").apply { delete() }
        val made = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", "key", "-keyalg", "EC",
            "-groupname", curve, "-dname", "CN=PG Audiobook", "-storetype", "PKCS12", "-keystore", file.path,
            "-storepass", String(PASSWORD),
        ).inheritIO().start()
        check(made.waitFor(20, TimeUnit.SECONDS) && made.exitValue() == 0)
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD) } }.also { file.delete() }
    }
}
