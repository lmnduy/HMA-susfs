package org.frknkrc44.hma_oss.zygote.hook

import org.frknkrc44.hma_oss.common.BuildConfig
import org.frknkrc44.hma_oss.zygote.service.BulkHooker
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import java.io.File

/**
 * ABK STRONGBOX_DECLARATION_ABK: stop system_server from declaring StrongBox at all.
 *
 * Ported from OhMyKeymint's `omk.strongbox.StrongBoxFeatureMask`. Android publishes
 * `android.hardware.strongbox_keystore` through
 * `com.android.server.SystemConfig#getAvailableFeatures()`, the feature map PackageManagerService
 * copies while it boots.  Removing the entry there is what makes the system stop declaring
 * StrongBox: `hasSystemFeature()` answers false for every caller (not only for HMA's targets),
 * `getSystemAvailableFeatures()` no longer lists it, and `pm list features` stops showing it.
 *
 * The hook has to be installed before PackageManagerService starts, so [install] is called from
 * [org.frknkrc44.hma_oss.zygote.service.SystemServerHook.onSystemServer] and not from the background
 * waiter that registers the service.  Once the `package` service is up the map has already been
 * copied and a later hook would change nothing.
 *
 * ABK STRONGBOX_CONFIG_ABK: the switch is HMA's own `hideStrongBox`, read from the config.json
 * system_server owns (`/data/misc/hide_my_applist_<random>/config.json`).  The manager's provider is
 * not reachable this early, so the file is the only source of truth at that point.  The JSON is
 * parsed with narrow patterns (the document is produced by HMA itself) and the version guard keeps
 * a stale config from being honoured.  Every failure fails open (StrongBox stays declared).
 */
object StrongBoxDeclarationHook {
    private const val TAG = "StrongBoxDeclaration"

    private const val SYSTEM_CONFIG_CLASS = "com.android.server.SystemConfig"
    private const val AVAILABLE_FEATURES_METHOD = "getAvailableFeatures"
    private const val STRONGBOX_FEATURE = "android.hardware.strongbox_keystore"

    private const val DATA_DIR_ROOT = "/data/misc"
    private const val DATA_DIR_PREFIX = "hide_my_applist"
    private const val CONFIG_FILE = "config.json"
    private const val MAX_CONFIG_BYTES = 4L * 1024 * 1024

    private val SWITCH_ON = Regex("\"hideStrongBox\"\\s*:\\s*true")
    private val VERSION_FIELD = Regex("\"configVersion\"\\s*:\\s*(\\d+)")

    /** Resolved once: the switch cannot change without a restart, the feature map is a boot copy. */
    @Volatile
    private var switchKnown = false

    @Volatile
    private var switchOn = false

    @Volatile
    private var removed = false

    /** True once [STRONGBOX_FEATURE] was actually removed from the system feature map. */
    fun wasRemovedFromSystemMap(): Boolean = removed

    fun install() {
        // Nothing to do while the switch is off: do not even touch SystemConfig, so a device that
        // never enabled the disguise keeps the stock boot path.
        if (!isSwitchOn()) {
            logI(TAG) { "hideStrongBox is off (or unreadable); StrongBox stays declared" }
            return
        }

        try {
            BulkHooker().hookAfter(
                SYSTEM_CONFIG_CLASS,
                AVAILABLE_FEATURES_METHOD,
                0,
            ) { methodName, _, returnValue ->
                mask(methodName, returnValue.result)
            }
            logI(TAG) {
                "SystemConfig.$AVAILABLE_FEATURES_METHOD hook installed before PackageManagerService"
            }
        } catch (failure: Throwable) {
            logE(TAG, failure) { "SystemConfig.$AVAILABLE_FEATURES_METHOD hook crashed" }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun mask(methodName: String, result: Any?) {
        val features = result as? MutableMap<Any?, Any?>
        if (features == null) {
            logE(TAG) { "@$methodName returned ${result?.javaClass?.name}, not a feature map" }
            return
        }

        val hidden = try {
            features.remove(STRONGBOX_FEATURE)
        } catch (failure: Throwable) {
            logE(TAG, failure) { "@$methodName cannot remove $STRONGBOX_FEATURE" }
            null
        }

        if (hidden != null) {
            removed = true
            logI(TAG) { "@$methodName removed $STRONGBOX_FEATURE from the system feature map" }
        }
    }

    private fun isSwitchOn(): Boolean {
        if (switchKnown) return switchOn

        val enabled = readSwitchFromDisk()
        switchOn = enabled
        switchKnown = true
        logI(TAG) { "hideStrongBox at boot: $enabled" }
        return enabled
    }

    private fun readSwitchFromDisk(): Boolean {
        val roots = try {
            File(DATA_DIR_ROOT).listFiles { file ->
                file.isDirectory && file.name.startsWith(DATA_DIR_PREFIX)
            }
        } catch (failure: Throwable) {
            logE(TAG, failure) { "cannot inspect $DATA_DIR_ROOT" }
            null
        } ?: return false

        for (root in roots) {
            val config = File(root, CONFIG_FILE)
            try {
                if (!config.isFile) continue
                if (config.length() !in 1L..MAX_CONFIG_BYTES) continue

                val json = config.readText()
                if (!hasCurrentVersion(json)) continue
                if (SWITCH_ON.containsMatchIn(json)) return true
            } catch (failure: Throwable) {
                logE(TAG, failure) { "cannot read ${config.absolutePath}" }
            }
        }

        return false
    }

    private fun hasCurrentVersion(json: String): Boolean {
        val version = VERSION_FIELD.find(json)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return version == BuildConfig.CONFIG_VERSION
    }
}
