package org.frknkrc44.hma_oss.zygote

import android.provider.Settings
import icu.nullptr.hidemyapplist.common.StrongBoxSetting
import org.frknkrc44.hma_oss.zygote.service.BulkHooker
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI

/**
 * ABK STRONGBOX_APPSIDE_ABK: the only hook HMA installs in ordinary app processes.
 *
 * `ServiceManager.listServices()` is answered by servicemanager, which has no per-caller filter,
 * and the call itself is local to the app process, so a system_server-side hook can never see it.
 * This entry installs a single app-side hook that removes the vendor StrongBox registrations from
 * the returned array.  `ServiceManager.getService()` is left alone, so applications that use
 * StrongBox by name keep working; only enumeration ("does this device have StrongBox?") stops
 * seeing it.
 *
 * ABK STRONGBOX_CONFIG_ABK: the filter is controlled by the "Hide StrongBox" switch.  An app
 * process cannot read /data/adb, so the manager mirrors the switch into Settings.Global, which
 * apps can read without a permission.  When the value is missing or the context is not ready yet,
 * the filter stays off: failing open keeps normal apps working and never hides anything the user
 * did not ask for.
 */
object AppSideHook {
    private const val TAG = "HMA-AppSideHook"

    private const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"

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

            logI(TAG) { "listServices hook installed in uid ${android.os.Process.myUid()}" }
        } catch (failure: Throwable) {
            logE(TAG, failure) { "app-side hook failed to install" }
        }
    }

    /**
     * Reads the mirrored switch, cached for a couple of seconds so a burst of listServices() calls
     * does not hit the settings provider every time.  A failed read keeps the previous answer.
     */
    private fun strongBoxHidingEnabled(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastCheck in 0..2000L) return lastValue
        lastCheck = now
        try {
            val app = android.app.ActivityThread.currentApplication() ?: return lastValue
            val value = Settings.Global.getInt(app.contentResolver, StrongBoxSetting.GLOBAL_KEY, 0) == 1
            lastValue = value
        } catch (ignored: Throwable) {
            // Keep the previous value: a settings provider hiccup must not flip the filter on/off.
        }
        return lastValue
    }
}
