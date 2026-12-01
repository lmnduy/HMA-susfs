package org.frknkrc44.hma_oss.mask

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.v7878.unsafe.invoke.EmulatedStackFrame
import com.v7878.unsafe.invoke.EmulatedStackFrame.RETURN_VALUE_IDX
import com.v7878.unsafe.invoke.Transformers
import com.v7878.vmtools.HookTransformer
import com.v7878.vmtools.Hooks

/**
 * ABK STRONGBOX_MASK_MODULE_ABK: the whole point of this module.
 *
 * Two calls cannot be answered by system_server and are local to the calling process:
 *
 *  * `ServiceManager.listServices()` - answered by servicemanager without a per-caller filter.
 *  * `IKeystoreService$Stub$Proxy.getSecurityLevel(STRONGBOX)` - asked directly from keystore2.
 *
 * For a masked package the first drops the vendor StrongBox registrations and the second answers
 * HARDWARE_TYPE_UNAVAILABLE (-68), so the app sees no StrongBox at all instead of a half-hidden
 * state.  Everything else is untouched: TEE keeps working, `getService()` keeps returning the real
 * binders, and an exempt package keeps the genuine StrongBox.
 *
 * The manager mirrors its settings into Settings.Global (an app process cannot read /data/adb):
 * the switch, the hiding scope and the exemption list.  Missing values fail open.
 */
object MaskEntry {
    private const val TAG = "HMA-Mask"

    private const val KEY_ENABLED = "hma_oss_hide_strongbox"
    private const val KEY_SCOPE = "hma_oss_strongbox_scope"
    private const val KEY_EXEMPT = "hma_oss_strongbox_exempt"

    private const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"
    private const val KEYSTORE_PROXY_CLASS = "android.system.keystore2.IKeystoreService\$Stub\$Proxy"
    private const val SECURITY_LEVEL_STRONGBOX = 2
    private const val HARDWARE_TYPE_UNAVAILABLE = -68

    private val STRONGBOX_SERVICES = setOf(
        "android.hardware.security.keymint.IKeyMintDevice/strongbox",
        "android.hardware.security.keymint.IRemotelyProvisionedComponent/strongbox",
        "android.hardware.security.sharedsecret.ISharedSecret/strongbox",
    )

    @Volatile
    private var lastCheck: Long = 0L

    @Volatile
    private var lastMasked: Boolean = false

    @JvmStatic
    fun premain() {
    }

    @JvmStatic
    fun main() {
        try {
            hookAfter(SERVICE_MANAGER_CLASS, "listServices", 0) { frame ->
                if (!isMaskedPackage()) return@hookAfter
                val names = frame.accessor().getValue(RETURN_VALUE_IDX) as? Array<*> ?: return@hookAfter
                val kept = names.filterIsInstance<String>()
                    .filterNot { it in STRONGBOX_SERVICES }
                if (kept.size == names.size) return@hookAfter
                frame.accessor().setValue(RETURN_VALUE_IDX, kept.toTypedArray())
                Log.i(TAG, "listServices hid ${names.size - kept.size} StrongBox service(s)")
            }

            hookAfter(KEYSTORE_PROXY_CLASS, "getSecurityLevel", 1) { frame ->
                if (!isMaskedPackage()) return@hookAfter
                val accessor = frame.accessor()
                if (accessor.getArgumentShorty(1) != 'I') return@hookAfter
                if (accessor.getInt(1) != SECURITY_LEVEL_STRONGBOX) return@hookAfter
                Log.i(TAG, "masked StrongBox security level for uid ${android.os.Process.myUid()}")
                throw serviceSpecificException(HARDWARE_TYPE_UNAVAILABLE, "StrongBox is not available")
            }

            Log.i(TAG, "mask hooks installed in uid ${android.os.Process.myUid()}")
        } catch (failure: Throwable) {
            Log.e(TAG, "mask hook installation failed", failure)
        }
    }

    /** Runs [after] once the original method finished, so only the answer has to be adjusted. */
    private fun hookAfter(
        className: String,
        methodName: String,
        argumentCount: Int,
        after: (EmulatedStackFrame) -> Unit,
    ) {
        val executable = try {
            Class.forName(className).declaredMethods.firstOrNull {
                it.name == methodName && it.parameterCount == argumentCount
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "class $className is not available", failure)
            null
        } ?: run {
            Log.w(TAG, "$className#$methodName($argumentCount) not found")
            return
        }

        Hooks.hook(
            executable,
            Hooks.EntryPointType.DIRECT,
            HookTransformer { original, frame ->
                Transformers.invokeExactNoChecks(original, frame)
                after(frame)
            },
            Hooks.EntryPointType.DIRECT,
        )
    }

    /**
     * True when this package is in the hiding scope, the switch is on and it is not exempt.
     * Cached for a couple of seconds; a failed read keeps the previous answer (fail open).
     */
    private fun isMaskedPackage(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastCheck in 0..2000L) return lastMasked
        lastCheck = now
        try {
            val context = currentApplication() ?: return lastMasked
            val cr = context.contentResolver
            if (Settings.Global.getInt(cr, KEY_ENABLED, 0) != 1) {
                lastMasked = false
                return false
            }
            val scope = csv(cr, KEY_SCOPE)
            // The manager has not published a scope yet: fail open.
            if (scope.isEmpty()) {
                lastMasked = false
                return false
            }
            val pkg = context.packageName
            lastMasked = pkg in scope && pkg !in csv(cr, KEY_EXEMPT)
        } catch (ignored: Throwable) {
            // Keep the previous value.
        }
        return lastMasked
    }

    private fun currentApplication(): Context? = try {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    } catch (ignored: Throwable) {
        null
    }

    private fun csv(cr: android.content.ContentResolver, key: String): Set<String> =
        Settings.Global.getString(cr, key)
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun serviceSpecificException(code: Int, message: String): Throwable = try {
        Class.forName("android.os.ServiceSpecificException")
            .getConstructor(Int::class.javaPrimitiveType, String::class.java)
            .newInstance(code, message) as Throwable
    } catch (failure: Throwable) {
        Log.e(TAG, "cannot build ServiceSpecificException($code)", failure)
        SecurityException(message)
    }
}
