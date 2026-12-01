package org.frknkrc44.hma_oss.zygote

import android.provider.Settings
import icu.nullptr.hidemyapplist.common.StrongBoxSetting
import org.frknkrc44.hma_oss.zygote.service.BulkHooker
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument

/**
 * ABK STRONGBOX_APPSIDE_ABK: the hooks HMA installs in ordinary app processes.
 *
 * Two calls cannot be answered by system_server and have to be filtered where they happen:
 *
 *  * `ServiceManager.listServices()` is answered by servicemanager, which has no per-caller
 *    filter, so the vendor StrongBox registrations are removed from the returned array.
 *  * `IKeystoreService$Stub$Proxy.getSecurityLevel(STRONGBOX)` asks keystore2 directly; for a
 *    masked app it now answers "hardware type unavailable" instead of handing out the real
 *    StrongBox interface.  This is what keeps the app from seeing a half-hidden state once the
 *    vendor module's global StrongBox mask is off: a masked app gets no StrongBox at all, while an
 *    exempt app keeps the real one.
 *
 * `getService()` and every other keystore transaction stay untouched, so an app that really uses
 * StrongBox by name (and is exempt) keeps working.
 *
 * ABK STRONGBOX_CONFIG_ABK: the manager mirrors the switch, the exemption list and the scope into
 * Settings.Global, because an app process cannot read /data/adb.  Everything fails open: with no
 * value, or with a package outside the scope, nothing is filtered.
 */
object AppSideHook {
    private const val TAG = "HMA-AppSideHook"

    private const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"

    private const val KEYSTORE_PROXY_CLASS = "android.system.keystore2.IKeystoreService\$Stub\$Proxy"

    private const val SECURITY_LEVEL_STRONGBOX = 2

    /** android.os.ServiceSpecificException.HARDWARE_TYPE_UNAVAILABLE */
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

    fun init() {
        try {
            val hooker = BulkHooker()

            hooker.hookAfter(SERVICE_MANAGER_CLASS, "listServices") { methodName, _, returnValue ->
                if (!isMaskedPackage()) return@hookAfter
                val names = returnValue.result as? Array<*> ?: return@hookAfter
                val kept = names.filterIsInstance<String>().filterNot { it in STRONGBOX_SERVICES }
                if (kept.size == names.size) return@hookAfter
                returnValue.result = kept.toTypedArray()
                logI(TAG) {
                    "@$methodName hid ${names.size - kept.size} StrongBox service(s) from uid " +
                        android.os.Process.myUid()
                }
            }

            // ABK KEYSTORE2_MASK_ABK: only the StrongBox security level is masked; TEE keeps
            // answering normally so ordinary keystore use is unaffected.
            hooker.hookAfter(KEYSTORE_PROXY_CLASS, "getSecurityLevel", 1) { methodName, frame, returnValue ->
                if (returnValue.throwable != null) return@hookAfter
                if (!isMaskedPackage()) return@hookAfter
                val level = frame.getArgument(1) as? Int ?: return@hookAfter
                if (level != SECURITY_LEVEL_STRONGBOX) return@hookAfter
                returnValue.result = null
                // Built reflectively: the module compiles against the trimmed stub project, which
                // does not carry android.os.ServiceSpecificException.
                returnValue.throwable = serviceSpecificException(
                    HARDWARE_TYPE_UNAVAILABLE,
                    "StrongBox is not available",
                )
                logI(TAG) { "@$methodName masked StrongBox for uid ${android.os.Process.myUid()}" }
            }

            logD(TAG) { "app-side hooks installed in uid ${android.os.Process.myUid()}" }
        } catch (failure: Throwable) {
            logE(TAG, failure) { "app-side hook failed to install" }
        }
    }

    /**
     * True when this very package sits in the hiding scope, the global switch is on and the
     * package is not exempt.  Cached for a couple of seconds so bursts of calls do not hammer the
     * settings provider; a failed read keeps the previous answer.
     */
    private fun isMaskedPackage(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastCheck in 0..2000L) return lastMasked
        lastCheck = now
        try {
            val app = android.app.ActivityThread.currentApplication() ?: return lastMasked
            val cr = app.contentResolver
            if (Settings.Global.getInt(cr, StrongBoxSetting.GLOBAL_KEY, 0) != 1) {
                lastMasked = false
                return false
            }
            val scope = csv(cr, StrongBoxSetting.SCOPE_GLOBAL_KEY)
            // No published scope means the manager has not synced yet: fail open.
            if (scope.isEmpty()) {
                lastMasked = false
                return false
            }
            val pkg = app.packageName
            lastMasked = pkg in scope && pkg !in csv(cr, StrongBoxSetting.EXEMPT_GLOBAL_KEY)
        } catch (ignored: Throwable) {
            // Keep the previous value: a settings provider hiccup must not flip the filter.
        }
        return lastMasked
    }

    private fun serviceSpecificException(code: Int, message: String): Throwable? = try {
        val clazz = Class.forName("android.os.ServiceSpecificException")
        clazz.getConstructor(Int::class.javaPrimitiveType, String::class.java)
            .newInstance(code, message) as Throwable
    } catch (failure: Throwable) {
        logE(TAG, failure) { "cannot build ServiceSpecificException($code)" }
        null
    }

    private fun csv(cr: android.content.ContentResolver, key: String): Set<String> =
        Settings.Global.getString(cr, key)
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
}
