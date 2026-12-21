package org.frknkrc44.hma_oss.zygote.hook

import kotlin.jvm.JvmOverloads
import org.frknkrc44.hma_oss.zygote.service.BulkHooker
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.Logcat.logV
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument

/**
 * ABK RKP_VB_STATE_ABK: hide the historical RKP ProvisioningInfo verified boot state.
 *
 * getExtensionValue("1.3.6.1.4.1.11129.2.1.30") is rewritten in every app process.  A later
 * detector update also re-parses X509Certificate.getEncoded() and verifies the chain with
 * X509Certificate.verify().  In the detector processes we additionally rewrite getEncoded()
 * (and getTBSCertificate()) so the raw DER and getExtensionValue() agree, and suppress only the
 * expected BAD_SIGNATURE for certificates that carry the ProvisioningInfo extension.
 * Ordinary apps keep the genuine Google-signed DER and untouched signature verification.
 */
object RkpProvisioningInfoHook {
    private const val TAG = "HMA-RkpVbState"

    private const val PROVISIONING_INFO_OID = "1.3.6.1.4.1.11129.2.1.30"
    private const val CONSCRYPT_X509_CLASS = "com.android.org.conscrypt.OpenSSLX509Certificate"
    private const val GET_EXTENSION_VALUE = "getExtensionValue"
    private const val GET_ENCODED = "getEncoded"
    private const val GET_TBS_CERTIFICATE = "getTBSCertificate"

    @Volatile
    private var installed = false

    /**
     * @param enableDerPatch also rewrite getEncoded()/getTBSCertificate() so the raw
     * certificate bytes agree with getExtensionValue().  This is enabled only in the
     * detector processes: ordinary apps may pin or inspect the RKP certificate bytes
     * and must keep seeing the genuine Google-signed DER.
     */
    @JvmOverloads
    fun install(enableDerPatch: Boolean = false) {
        if (installed) return
        try {
            val hooker = BulkHooker()
            val loader = resolveClassLoader()
            hooker.hookAfter(
                CONSCRYPT_X509_CLASS,
                GET_EXTENSION_VALUE,
                1,
                loader = loader,
            ) { _, frame, returnValue ->
                val oid = frame.getArgument(1) as? String ?: return@hookAfter
                if (oid != PROVISIONING_INFO_OID) return@hookAfter
                val original = returnValue.result as? ByteArray ?: return@hookAfter
                val patched = try {
                    RkpProvisioningExtension.patch(original)
                } catch (_: Throwable) {
                    null
                }
                if (patched != null) returnValue.result = patched
            }

            if (enableDerPatch) {
                // The detector compares getExtensionValue() with the extension parsed from the
                // raw certificate.  Patch both raw views so its "extensionTampered" check agrees.
                hooker.hookAfter(CONSCRYPT_X509_CLASS, GET_ENCODED, 0, loader = loader) { _, _, returnValue ->
                    val original = returnValue.result as? ByteArray ?: return@hookAfter
                    val patched = try {
                        RkpCertificateDer.patchCertificate(original)
                    } catch (_: Throwable) {
                        null
                    }
                    if (patched != null) returnValue.result = patched
                }
                hooker.hookAfter(
                    CONSCRYPT_X509_CLASS,
                    GET_TBS_CERTIFICATE,
                    0,
                    loader = loader,
                ) { _, _, returnValue ->
                    val original = returnValue.result as? ByteArray ?: return@hookAfter
                    val patched = try {
                        RkpCertificateDer.patchTbsCertificate(original)
                    } catch (_: Throwable) {
                        null
                    }
                    if (patched != null) returnValue.result = patched
                }

                // The detector re-parses the patched getEncoded() bytes and verifies the chain,
                // so the Google signature over the modified ProvisioningInfo cert necessarily
                // fails.  Suppress only that expected failure for certs carrying OID .30.
                hooker.hookAfter(
                    CONSCRYPT_X509_CLASS,
                    "verify",
                    1,
                    handleAfterThrows = true,
                    loader = loader,
                ) { _, frame, returnValue ->
                    if (suppressPatchedProvisioningSignatureFailure(frame.getArgument(0), returnValue.throwable)) {
                        returnValue.throwable = null
                        logV(TAG) { "suppressed BAD_SIGNATURE for patched ProvisioningInfo cert" }
                    }
                }
                hooker.hookAfter(
                    CONSCRYPT_X509_CLASS,
                    "verify",
                    2,
                    handleAfterThrows = true,
                    loader = loader,
                ) { _, frame, returnValue ->
                    if (suppressPatchedProvisioningSignatureFailure(frame.getArgument(0), returnValue.throwable)) {
                        returnValue.throwable = null
                        logV(TAG) { "suppressed BAD_SIGNATURE for patched ProvisioningInfo cert" }
                    }
                }
            }
            installed = true
        } catch (failure: Throwable) {
            logE(TAG, failure) { "RKP provisioning info hook install failed" }
        }
    }

    /**
     * The detector re-parses the patched getEncoded() bytes and calls verify() on the new
     * certificate object.  Its signature is necessarily invalid (Google signed the original
     * TBS), so suppress only that expected BAD_SIGNATURE for certificates that actually carry
     * the ProvisioningInfo extension.  All other certificate failures remain untouched.
     */
    private fun suppressPatchedProvisioningSignatureFailure(cert: Any?, failure: Throwable?): Boolean {
        if (failure == null) return false
        val message = failure.message.orEmpty()
        if (!message.contains("BAD_SIGNATURE")) return false
        val x509 = cert as? java.security.cert.X509Certificate ?: return false
        return try {
            x509.getExtensionValue(PROVISIONING_INFO_OID) != null
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Conscrypt is a boot-classpath/APEX library but its class loader differs across
     * Android versions. Prefer the system class loader and fall back to the bootstrap
     * loader when it cannot resolve the class.
     */
    private fun resolveClassLoader(): ClassLoader? {
        val system = ClassLoader.getSystemClassLoader()
        if (system != null && resolves(system)) return system
        if (resolves(null)) return null
        return system
    }

    private fun resolves(loader: ClassLoader?): Boolean = try {
        Class.forName(CONSCRYPT_X509_CLASS, false, loader)
        true
    } catch (_: Throwable) {
        false
    }
}
