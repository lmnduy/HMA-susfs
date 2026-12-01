package org.frknkrc44.hma_oss.zygote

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
 * Nothing else is installed here: no config is read, no PackageManager call is made, and the hook
 * is a plain Java method hook, so a failure in an app process can never affect boot.
 */
object AppSideHook {
    private const val TAG = "HMA-AppSideHook"

    private const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"

    private val STRONGBOX_SERVICES = setOf(
        "android.hardware.security.keymint.IKeyMintDevice/strongbox",
        "android.hardware.security.keymint.IRemotelyProvisionedComponent/strongbox",
        "android.hardware.security.sharedsecret.ISharedSecret/strongbox",
    )

    fun init() {
        try {
            val hooker = BulkHooker()

            hooker.hookAfter(SERVICE_MANAGER_CLASS, "listServices") { methodName, _, returnValue ->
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
}
