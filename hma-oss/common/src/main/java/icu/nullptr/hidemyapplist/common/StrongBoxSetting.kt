package icu.nullptr.hidemyapplist.common

/**
 * ABK STRONGBOX_CONFIG_ABK: shared name of the "hide StrongBox" switch.
 *
 * The system_server hook reads the value from the pushed [JsonConfig]; the app-side
 * `ServiceManager.listServices()` filter runs inside a target's own process, which cannot read
 * /data/adb, so the manager mirrors the flag into Settings.Global under this key.  Both sides agree
 * on the name through this object.
 */
object StrongBoxSetting {
    const val GLOBAL_KEY = "hma_oss_hide_strongbox"

    /** ABK STRONGBOX_CONFIG_ABK: comma separated packages that keep the real capability. */
    const val EXEMPT_GLOBAL_KEY = "hma_oss_strongbox_exempt"

    /** ABK STRONGBOX_CONFIG_ABK: comma separated packages that currently sit in the hiding scope. */
    const val SCOPE_GLOBAL_KEY = "hma_oss_strongbox_scope"

    /** Shared preference key used by the settings screen. */
    const val PREF_KEY = "hideStrongBox"

    /** Shared preference key of the per-app exemption list. */
    const val EXEMPT_PREF_KEY = "strongBoxExempt"
}
