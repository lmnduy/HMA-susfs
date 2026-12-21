package org.frknkrc44.hma_oss.zygote.hook

import com.v7878.unsafe.Reflection.getDeclaredField
import java.lang.reflect.Field

/**
 * ABK RKP_VB_STATE_ABK: keep the Keystore2 binder view of the RKP certificate chain
 * byte-identical to X509Certificate#getEncoded().
 *
 * A detector such as Duck Detector captures IKeystoreService/ IKeystoreSecurityLevel results
 * and strictly parses KeyMetadata.certificate / certificateChain, requiring every certificate's
 * getEncoded() byte array to equal the corresponding bytes in the binder blob.  Rewriting only
 * the X509 view makes that consistency check fail (and rejects the whole blob), so the same
 * ProvisioningInfo rewrite is applied to these Keystore2 system-API results before any caller
 * or binder-capture hook sees them.
 */
internal object RkpKeystoreChainPatcher {
    fun patchResult(result: Any?) {
        if (result == null) return
        patchOwnFields(result)
        val metadata = readField(result, "metadata")
        if (metadata != null && metadata !== result) {
            patchOwnFields(metadata)
        }
    }

    private fun patchOwnFields(target: Any) {
        patchByteArrayField(target, "certificate")
        patchByteArrayField(target, "certificateChain")
    }

    private fun patchByteArrayField(target: Any, name: String) {
        try {
            val field = findField(target.javaClass, name) ?: return
            field.isAccessible = true
            val original = field.get(target) as? ByteArray ?: return
            val patched = RkpCertificateDer.patchCertificateChain(original) ?: return
            field.set(target, patched)
        } catch (_: Throwable) {
            // Fail open: a reflection or hierarchy change must not break keystore calls.
        }
    }

    private fun readField(target: Any, name: String): Any? {
        return try {
            val field = findField(target.javaClass, name) ?: return null
            field.isAccessible = true
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun findField(type: Class<*>, name: String): Field? {
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            val field = try {
                getDeclaredField(current, name)
            } catch (_: Throwable) {
                null
            }
            if (field != null) return field
            current = current.superclass
        }
        return null
    }
}
