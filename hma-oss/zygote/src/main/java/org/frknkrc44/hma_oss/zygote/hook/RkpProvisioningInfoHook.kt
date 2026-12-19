package org.frknkrc44.hma_oss.zygote.hook

import org.frknkrc44.hma_oss.zygote.service.BulkHooker
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument

/**
 * ABK RKP_VB_STATE_ABK: system API hook for the RKP ProvisioningInfo extension.
 *
 * This is deliberately *not* a detector-process-specific hook and does not touch any
 * certificate bytes or signature checks. It only changes the return value of the system
 * Conscrypt X.509 implementation when an app reads the RKP provisioning extension
 * (OID 1.3.6.1.4.1.11129.2.1.30). The certificate DER and its Google signature remain
 * untouched, so ordinary certificate-chain validation in every app still succeeds.
 *
 * Scope: all app processes except the build-time exclusions in
 * zygote/rkp-hook-exclusions.txt. Apps that never inspect this OID are unaffected.
 */
object RkpProvisioningInfoHook {
    private const val TAG = "HMA-RkpVbState"

    private const val PROVISIONING_INFO_OID = "1.3.6.1.4.1.11129.2.1.30"
    private const val CONSCRYPT_X509_CLASS = "com.android.org.conscrypt.OpenSSLX509Certificate"
    private const val GET_EXTENSION_VALUE = "getExtensionValue"

    @Volatile
    private var installed = false

    fun install() {
        if (installed) return
        try {
            val hooker = BulkHooker()
            hooker.hookAfter(
                CONSCRYPT_X509_CLASS,
                GET_EXTENSION_VALUE,
                1,
                loader = resolveClassLoader(),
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
            installed = true
        } catch (failure: Throwable) {
            logE(TAG, failure) { "RKP provisioning info hook install failed" }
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
