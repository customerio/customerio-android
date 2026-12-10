package io.customer.scenariotests

import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider as SecurityProvider
import java.security.Security
import java.security.cert.Certificate
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.CountDownLatch

/**
 * A Keystore that has stopped answering, as it does on some devices: every call into the
 * `AndroidKeyStore` provider blocks until the process ends. Robolectric has no Keystore of its own
 * (the SDK falls back to plaintext there), so this stands in only once a scenario says it hangs
 * (`os.keystore_hung`), and it stays for the rest of the run's JVM: the OS's state outlives a
 * relaunch.
 */
internal object HungKeystore {
    private const val NAME = "AndroidKeyStore"
    private val never = CountDownLatch(1)

    fun install() {
        // Last in line: only callers that name the Keystore reach it
        if (Security.getProvider(NAME) == null) Security.addProvider(Provider())
    }

    private class Provider : SecurityProvider(NAME, 1.0, "a Keystore that never answers") {
        init {
            put("KeyStore.$NAME", Spi::class.java.name)
        }
    }

    /** Built by the provider through reflection. */
    class Spi : KeyStoreSpi() {
        private fun hang(): Nothing {
            never.await()
            throw IllegalStateException("unreachable")
        }

        override fun engineLoad(stream: InputStream?, password: CharArray?) = hang()
        override fun engineLoad(param: KeyStore.LoadStoreParameter?) = hang()
        override fun engineGetKey(alias: String?, password: CharArray?): Key = hang()
        override fun engineGetCertificateChain(alias: String?): Array<Certificate> = hang()
        override fun engineGetCertificate(alias: String?): Certificate = hang()
        override fun engineGetCreationDate(alias: String?): Date = hang()
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = hang()
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = hang()
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = hang()
        override fun engineDeleteEntry(alias: String?) = hang()
        override fun engineAliases(): Enumeration<String> = hang()
        override fun engineContainsAlias(alias: String?): Boolean = hang()
        override fun engineSize(): Int = hang()
        override fun engineIsKeyEntry(alias: String?): Boolean = hang()
        override fun engineIsCertificateEntry(alias: String?): Boolean = hang()
        override fun engineGetCertificateAlias(cert: Certificate?): String = hang()
        override fun engineStore(stream: OutputStream?, password: CharArray?) = hang()
    }
}
