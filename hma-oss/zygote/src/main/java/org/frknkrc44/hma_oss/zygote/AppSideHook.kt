package org.frknkrc44.hma_oss.zygote

import android.provider.Settings
import icu.nullptr.hidemyapplist.common.StrongBoxSetting
import org.frknkrc44.hma_oss.zygote.service.BulkHooker
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument

/**
 * ABK STRONGBOX_APPSIDE_ABK: the hooks HMA installs in ordinary app processes.
 *
 * Two calls cannot be answered by system_server and are local to the calling process:
 *
 *  * `ServiceManager.listServices()` is answered by servicemanager, which has no per-caller
 *    filter, so the vendor StrongBox registrations are removed from the returned array.
 *  * `IKeystoreService$Stub$Proxy.getSecurityLevel(STRONGBOX)` asks keystore2 itself.  For a masked
 *    app it now answers the same `HARDWARE_TYPE_UNAVAILABLE` (-68) a device without a StrongBox
 *    KeyMint would produce, instead of handing out the real StrongBox interface.  This is the
 *    declaration Duck Detector reads as "Keystore2=true"; the other three sources (VINTF,
 *    PackageManager, ServiceManager) are hidden elsewhere, so masking this one keeps them agreeing.
 *
 * `getService()`, the TEE security level and every other keystore transaction stay untouched, so an
 * app that really uses StrongBox by name (and is exempt) keeps working.
 *
 * ABK STRONGBOX_CONFIG_ABK: both the global switch and the per-app exemption list are mirrored into
 * Settings.Global by the manager (an app process cannot read /data/adb).  The filter is off when the
 * switch is off, or when this very package is in the exemption list.  Missing values fail open: an
 * app must never lose a capability the user did not ask to hide.
 */
object AppSideHook {
    private const val TAG = "HMA-AppSideHook"

    private const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"

    private const val KEYSTORE_SERVICE_CLASS = "android.system.keystore2.IKeystoreService"
    private const val KEYSTORE_PROXY_CLASS = "$KEYSTORE_SERVICE_CLASS\$Stub\$Proxy"
    private const val GET_SECURITY_LEVEL = "getSecurityLevel"

    private const val SECURITY_LEVEL_STRONGBOX = 2

    /** KeyMint's KM_ERROR_HARDWARE_TYPE_UNAVAILABLE, surfaced as a ServiceSpecificException. */
    private const val HARDWARE_TYPE_UNAVAILABLE = -68

    private val STRONGBOX_SERVICES = setOf(
        "android.hardware.security.keymint.IKeyMintDevice/strongbox",
        "android.hardware.security.keymint.IRemotelyProvisionedComponent/strongbox",
        "android.hardware.security.sharedsecret.ISharedSecret/strongbox",
    )

    @Volatile
    private var lastCheck: Long = 0L

    @Volatile
    private var lastValue: Boolean = false

    fun init() {
        try {
            val hooker = BulkHooker()

            hooker.hookAfter(SERVICE_MANAGER_CLASS, "listServices") { methodName, _, returnValue ->
                if (!strongBoxHidingEnabled()) return@hookAfter
                val names = returnValue.result as? Array<*> ?: return@hookAfter
                val kept = names.filterIsInstance<String>().filterNot { it in STRONGBOX_SERVICES }
                if (kept.size == names.size) return@hookAfter
                returnValue.result = kept.toTypedArray()
                logI(TAG) {
                    "@$methodName hid ${names.size - kept.size} StrongBox service(s) from uid " +
                        android.os.Process.myUid()
                }
            }

            // Only the StrongBox security level is masked; the TEE level keeps answering normally,
            // so ordinary keystore use in a masked app is unaffected.
            hooker.hookAfter(KEYSTORE_PROXY_CLASS, GET_SECURITY_LEVEL, 1) {
                    methodName, frame, returnValue ->
                if (returnValue.throwable != null) return@hookAfter
                if (!strongBoxHidingEnabled()) return@hookAfter
                if (frame.getArgument(1) as? Int != SECURITY_LEVEL_STRONGBOX) return@hookAfter
                val unavailable = serviceSpecificException(
                    HARDWARE_TYPE_UNAVAILABLE,
                    "StrongBox is not available",
                ) ?: return@hookAfter
                returnValue.result = null
                returnValue.throwable = unavailable
                logI(TAG) {
                    "@$methodName reported StrongBox as unavailable to uid " +
                        android.os.Process.myUid()
                }
            }

            logI(TAG) { "app-side hooks installed in uid ${android.os.Process.myUid()}" }
        } catch (failure: Throwable) {
            logE(TAG, failure) { "app-side hook failed to install" }
        }
    }

    /**
     * Builds `android.os.ServiceSpecificException` reflectively: it is hidden API and the module
     * compiles against the trimmed stub project, which does not carry it.
     */
    private fun serviceSpecificException(code: Int, message: String): Throwable? = try {
        Class.forName("android.os.ServiceSpecificException")
            .getConstructor(Int::class.javaPrimitiveType, String::class.java)
            .newInstance(code, message) as Throwable
    } catch (failure: Throwable) {
        logE(TAG, failure) { "cannot build ServiceSpecificException($code)" }
        null
    }

    /**
     * Reads the mirrored switch and exemption list, cached for a couple of seconds so a burst of
     * calls does not hit the settings provider every time.  A failed read keeps the previous
     * answer.
     */
    private fun strongBoxHidingEnabled(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastCheck in 0..2000L) return lastValue
        lastCheck = now
        try {
            val app = android.app.ActivityThread.currentApplication() ?: return lastValue
            val enabled = Settings.Global.getInt(app.contentResolver, StrongBoxSetting.GLOBAL_KEY, 0) == 1
            if (!enabled) {
                lastValue = false
                return false
            }
            val exempt = Settings.Global.getString(app.contentResolver, StrongBoxSetting.EXEMPT_GLOBAL_KEY)
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            lastValue = app.packageName !in exempt
        } catch (ignored: Throwable) {
            // Keep the previous value: a settings provider hiccup must not flip the filter.
        }
        return lastValue
    }
}
