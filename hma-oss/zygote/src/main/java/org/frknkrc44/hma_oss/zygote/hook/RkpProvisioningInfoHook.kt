package org.frknkrc44.hma_oss.zygote.hook

import android.os.Build
import android.util.Log
import com.v7878.zygisk.ZygoteLoader
import org.frknkrc44.hma_oss.zygote.service.BulkHooker
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.Logcat.logV
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument

/**
 * ABK RKP_VB_STATE_ABK: keep every system API view of the RKP ProvisioningInfo consistent.
 *
 * Installed in every injected app process, with no detector-name gate:
 *  - getExtensionValue("1.3.6.1.4.1.11129.2.1.30") returns green;
 *  - getEncoded() / getTBSCertificate() return DER with the same green extension;
 *  - Keystore2 IKeystoreService.getKeyEntry and IKeystoreSecurityLevel.generateKey results
 *    contain the same rewritten KeyMetadata.certificate / certificateChain, so a binder capture
 *    and a Java X509 view cannot disagree;
 *  - verify() suppresses only the expected BAD_SIGNATURE on certificates carrying OID .30.
 *
 * The last two points are required together: Duck Detector captures Keystore2 binder replies
 * and strictly requires each certificate's getEncoded() to equal the bytes in the reply.  If
 * only getEncoded() is rewritten, its binder-chain consistency probe rejects the chain.  A
 * package-name filter would avoid that only by leaving one detector untouched, so the same
 * system-API transformation is applied everywhere instead.
 */
object RkpProvisioningInfoHook {
    private const val TAG = "HMA-RkpVbState"

    private const val PROVISIONING_INFO_OID = "1.3.6.1.4.1.11129.2.1.30"
    private const val CONSCRYPT_X509_CLASS = "com.android.org.conscrypt.OpenSSLX509Certificate"
    private const val GET_EXTENSION_VALUE = "getExtensionValue"
    private const val GET_ENCODED = "getEncoded"
    private const val GET_TBS_CERTIFICATE = "getTBSCertificate"

    private const val KEYSTORE_SERVICE_PROXY =
        "android.system.keystore2.IKeystoreService\$Stub\$Proxy"
    private const val KEYSTORE_SECURITY_LEVEL_PROXY =
        "android.system.keystore2.IKeystoreSecurityLevel\$Stub\$Proxy"
    private const val KEYSTORE_GET_KEY_ENTRY = "getKeyEntry"
    private const val KEYSTORE_GENERATE_KEY = "generateKey"

    @Volatile
    private var installed = false

    @Volatile
    private var traceThunder = false

    fun install() {
        if (installed) return
        // DIAGNOSTIC (2026-12-26): `setprop debug.hma.rkp_mode x509|keystore|none|both`
        // lets a new app process select which half of the global Rkp hook is installed.
        // Default `both` preserves the normal HMA behavior.
        val mode = diagnosticMode()
        traceThunder = ZygoteLoader.getPackageName() == "com.xunlei.downloadprovider" &&
                debugProp("debug.hma.rkp_trace", "0") == "1"
        if (mode != "keystore" && mode != "none") {
            try {
                val x509Hooker = BulkHooker()
                installX509Hooks(x509Hooker)
            } catch (failure: Throwable) {
                logE(TAG, failure) { "RKP X.509 hook install failed" }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && mode != "x509" && mode != "none") {
            try {
                val keystoreHooker = BulkHooker()
                // KeyEntryResponse.metadata is the normal getKeyEntry result; generateKey
                // returns KeyMetadata directly.  Patch the returned object in place before a
                // caller or a binder-capture proxy sees it.
                keystoreHooker.hookAfter(KEYSTORE_SERVICE_PROXY, KEYSTORE_GET_KEY_ENTRY) { _, _, returnValue ->
                    if (traceThunder) Log.i("HMA-RKP-PROBE", "getKeyEntry result=${returnValue.result?.javaClass?.name}")
                    RkpKeystoreChainPatcher.patchResult(returnValue.result)
                }
                keystoreHooker.hookAfter(KEYSTORE_SECURITY_LEVEL_PROXY, KEYSTORE_GENERATE_KEY) { _, _, returnValue ->
                    if (traceThunder) Log.i("HMA-RKP-PROBE", "generateKey result=${returnValue.result?.javaClass?.name}")
                    RkpKeystoreChainPatcher.patchResult(returnValue.result)
                }
            } catch (failure: Throwable) {
                logE(TAG, failure) { "RKP Keystore2 chain hook install failed" }
            }
        }
        installed = true
    }

    fun installKillProbe() {
        try {
            val hooker = BulkHooker()
            hooker.hookBefore("android.os.Process", "killProcess", 1, loader = null) { _, frame, _ ->
                val pid = frame.getArgument(0)
                val stack = Thread.currentThread().stackTrace.joinToString("\n")
                Log.i("HMA-KILL-PROBE", "killProcess(pid=$pid)\n$stack")
            }
        } catch (failure: Throwable) {
            Log.i("HMA-KILL-PROBE", "installKillProbe failed", failure)
        }
    }

    private fun diagnosticMode(): String = debugProp("debug.hma.rkp_mode", "both").lowercase()

    private fun debugProp(name: String, defaultValue: String): String {
        return try {
            val sp = Class.forName("android.os.SystemProperties")
            val get = sp.getMethod("get", String::class.java, String::class.java)
            (get.invoke(null, name, defaultValue) as? String) ?: defaultValue
        } catch (_: Throwable) {
            defaultValue
        }
    }

    private fun installX509Hooks(hooker: BulkHooker) {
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
            if (traceThunder) Log.i("HMA-RKP-PROBE", "getExtensionValue oid=$oid size=${original.size}")
            val patched = try {
                RkpProvisioningExtension.patch(original)
            } catch (_: Throwable) {
                null
            }
            if (patched != null) returnValue.result = patched
        }

        hooker.hookAfter(CONSCRYPT_X509_CLASS, GET_ENCODED, 0, loader = loader) { _, _, returnValue ->
            val original = returnValue.result as? ByteArray ?: return@hookAfter
            if (traceThunder) Log.i("HMA-RKP-PROBE", "getEncoded size=${original.size}")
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
            if (traceThunder) Log.i("HMA-RKP-PROBE", "getTBSCertificate size=${original.size}")
            val patched = try {
                RkpCertificateDer.patchTbsCertificate(original)
            } catch (_: Throwable) {
                null
            }
            if (patched != null) returnValue.result = patched
        }

        // A detector that re-parses the patched DER verifies the Google signature over the
        // original TBS and expects BAD_SIGNATURE.  Suppress only that exact failure for
        // certificates carrying OID .30; every other certificate failure remains untouched.
        hooker.hookAfter(
            CONSCRYPT_X509_CLASS,
            "verify",
            1,
            handleAfterThrows = true,
            loader = loader,
        ) { _, frame, returnValue ->
            if (traceThunder) Log.i("HMA-RKP-PROBE", "verify(1) throwable=${returnValue.throwable}")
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
            if (traceThunder) Log.i("HMA-RKP-PROBE", "verify(2) throwable=${returnValue.throwable}")
            if (suppressPatchedProvisioningSignatureFailure(frame.getArgument(0), returnValue.throwable)) {
                returnValue.throwable = null
                logV(TAG) { "suppressed BAD_SIGNATURE for patched ProvisioningInfo cert" }
            }
        }
    }

    /**
     * A caller may verify a certificate parsed from our rewritten DER.  Its signature is
     * necessarily invalid (Google signed the original TBS), so suppress only that expected
     * BAD_SIGNATURE for certificates that actually carry the ProvisioningInfo extension.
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
