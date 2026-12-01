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
 * ABK MASK_DEFERRED_INIT_ABK: the hooks are installed from a background thread once the process has
 * an Application context, and only for packages that are actually masked.  Installing during the
 * first boot used to race systemui/launcher startup and freeze the lock screen; a detector calls
 * these APIs when the user runs a scan, long after the app is up, so the delay costs nothing.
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
    private var hooksInstalled: Boolean = false

    @Volatile
    private var lastCheck: Long = 0L

    @Volatile
    private var lastMasked: Boolean = false

    @JvmStatic
    fun premain() {
    }

    @JvmStatic
    fun main() {
        // Never do the hook installation on the main thread during startup: it loads classes and
        // touches ART entry points, which is exactly the work that froze the first boot.
        Thread({
            try {
                val context = awaitContext(2500L)
                // Nothing to mask for this package: skip the hook installation entirely.
                if (context != null && !isMaskedPackage(context)) return@Thread
                install()
            } catch (failure: Throwable) {
                Log.e(TAG, "mask init failed", failure)
            }
        }, "hma-mask-init").apply { isDaemon = true }.start()
    }

    private fun install() {
        if (hooksInstalled) return
        synchronized(this) {
            if (hooksInstalled) return

            hookAfter(SERVICE_MANAGER_CLASS, "listServices", 0) { frame ->
                if (!isMaskedNow()) return@hookAfter
                val names = frame.accessor().getValue(RETURN_VALUE_IDX) as? Array<*> ?: return@hookAfter
                val kept = names.filterIsInstance<String>()
                    .filterNot { it in STRONGBOX_SERVICES }
                if (kept.size == names.size) return@hookAfter
                frame.accessor().setValue(RETURN_VALUE_IDX, kept.toTypedArray())
                Log.i(TAG, "listServices hid ${names.size - kept.size} StrongBox service(s)")
            }

            hookAfter(KEYSTORE_PROXY_CLASS, "getSecurityLevel", 1) { frame ->
                if (!isMaskedNow()) return@hookAfter
                val accessor = frame.accessor()
                if (accessor.getArgumentShorty(1) != 'I') return@hookAfter
                if (accessor.getInt(1) != SECURITY_LEVEL_STRONGBOX) return@hookAfter
                Log.i(TAG, "masked StrongBox security level for uid ${android.os.Process.myUid()}")
                throw serviceSpecificException(HARDWARE_TYPE_UNAVAILABLE, "StrongBox is not available")
            }

            hooksInstalled = true
            Log.i(TAG, "mask hooks installed in uid ${android.os.Process.myUid()}")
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

    /** Waits until the process has an Application (or the timeout expires, e.g. isolated service). */
    private fun awaitContext(timeoutMs: Long): Context? {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            currentApplication()?.let { return it }
            try {
                Thread.sleep(100L)
            } catch (ignored: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    /** Mask decision at call time; cached for a couple of seconds, fails open. */
    private fun isMaskedNow(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastCheck in 0..2000L) return lastMasked
        lastCheck = now
        try {
            val context = currentApplication() ?: systemContext() ?: return lastMasked
            lastMasked = isMaskedPackage(context)
        } catch (ignored: Throwable) {
            // Keep the previous value.
        }
        return lastMasked
    }

    private fun isMaskedPackage(context: Context): Boolean {
        try {
            val cr = context.contentResolver
            if (Settings.Global.getInt(cr, KEY_ENABLED, 0) != 1) return false
            val scope = csv(cr, KEY_SCOPE)
            // The manager has not published a scope yet: fail open.
            if (scope.isEmpty()) return false
            val exempt = csv(cr, KEY_EXEMPT)
            val packages = selfPackages(context)
            return packages.any { it in scope } && packages.none { it in exempt }
        } catch (ignored: Throwable) {
            return false
        }
    }

    /** The package names of this very process; isolated processes have to ask PackageManager. */
    private fun selfPackages(context: Context): List<String> {
        try {
            val pm = Class.forName("android.app.AppGlobals").getMethod("getPackageManager").invoke(null)
            val packages = pm?.javaClass
                ?.getMethod("getPackagesForUid", Int::class.javaPrimitiveType)
                ?.invoke(pm, android.os.Process.myUid()) as? Array<*>
            val names = packages?.filterIsInstance<String>().orEmpty()
            if (names.isNotEmpty()) return names
        } catch (ignored: Throwable) {
        }
        return listOfNotNull(context.packageName)
    }

    private fun currentApplication(): Context? = try {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    } catch (ignored: Throwable) {
        null
    }

    /** System context, available even in an isolated process without an Application. */
    private fun systemContext(): Context? = try {
        val at = Class.forName("android.app.ActivityThread")
            .getMethod("currentActivityThread")
            .invoke(null) ?: return null
        at.javaClass.getMethod("getSystemContext").invoke(at) as? Context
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
