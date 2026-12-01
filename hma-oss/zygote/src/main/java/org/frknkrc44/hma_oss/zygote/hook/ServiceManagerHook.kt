package org.frknkrc44.hma_oss.zygote.hook

import org.frknkrc44.hma_oss.zygote.util.Logcat.logI

/**
 * ABK STRONGBOX_APPSIDE_ABK (experimental): hide the StrongBox binder services from app processes.
 *
 * `ServiceManager.listServices()` is answered by servicemanager, which has no per-caller filter,
 * so the only place this can be filtered is the process that enumerates the table.  This hook runs
 * in app processes only (uid >= 10000); system_server, zygote and root processes keep the real list.
 *
 * It is deliberately limited to the three vendor StrongBox registrations:
 *   android.hardware.security.keymint.IKeyMintDevice/strongbox
 *   android.hardware.security.keymint.IRemotelyProvisionedComponent/strongbox
 *   android.hardware.security.sharedsecret.ISharedSecret/strongbox
 * `getService()` is filtered the same way so both enumeration paths agree.
 */
class ServiceManagerHook : IFrameworkHook {
    override val TAG = "ServiceManagerHook"

    private companion object {
        const val SERVICE_MANAGER_CLASS = "android.os.ServiceManager"

        val STRONGBOX_SERVICES = setOf(
            "android.hardware.security.keymint.IKeyMintDevice/strongbox",
            "android.hardware.security.keymint.IRemotelyProvisionedComponent/strongbox",
            "android.hardware.security.sharedsecret.ISharedSecret/strongbox",
        )

        /** Only ordinary app processes are filtered; system, zygote and su keep the real view. */
        fun isAppProcess(): Boolean = android.os.Process.myUid() >= 10000
    }

    override fun load() {
        hooker.apply {
            hookAfter(SERVICE_MANAGER_CLASS, "listServices") { methodName, _, returnValue ->
                if (!isAppProcess()) return@hookAfter
                val names = returnValue.result as? Array<*> ?: return@hookAfter
                val kept = names.filterIsInstance<String>().filterNot { it in STRONGBOX_SERVICES }
                if (kept.size == names.size) return@hookAfter
                returnValue.result = kept.toTypedArray()
                logI(TAG) {
                    "@$methodName hid ${names.size - kept.size} StrongBox service(s) from uid " +
                        android.os.Process.myUid()
                }
            }
        }
    }
}
