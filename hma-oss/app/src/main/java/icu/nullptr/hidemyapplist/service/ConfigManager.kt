package icu.nullptr.hidemyapplist.service

import android.os.Build
import android.util.Log
import icu.nullptr.hidemyapplist.common.CollectionUtils.removeIfWithCount
import icu.nullptr.hidemyapplist.common.CollectionUtils.sync
import icu.nullptr.hidemyapplist.common.JsonConfig
import icu.nullptr.hidemyapplist.common.PropertyUtils
import icu.nullptr.hidemyapplist.common.settings_presets.ReplacementItem
import icu.nullptr.hidemyapplist.service.ServiceClient.log
import icu.nullptr.hidemyapplist.util.PackageHelper
import org.frknkrc44.hma_oss.common.BuildConfig

object ConfigManager {
    /**
     * Indicates the type of preset/template.
     *
     * @see APP
     * @see SETTINGS
     */
    enum class PTType {
        /**
         * This preset/template type is used for app filtering.
         */
        APP,

        /**
         * This preset/template type is used for settings filtering.
         */
        SETTINGS,

        /**
         * Ignored apps from presets, not really a preset
         */
        IGNORED_APPS,
    }

    data class TemplateInfo(val name: String?, val type: PTType, val isWhiteList: Boolean)
    data class PresetInfo(val name: String, val type: PTType?, val translation: String)

    private const val TAG = "ConfigManager"
    private var config = JsonConfig()

    fun init() {
        try {
            val rawConfig = ServiceClient.config
            config = JsonConfig.parse(rawConfig)
        } catch (_: Throwable) {
            // ignore the issues
        }

        config.configVersion = BuildConfig.CONFIG_VERSION
    }

    fun saveConfig() {
        ServiceClient.config = config.toString()
    }

    var detailLog: Boolean
        get() = config.detailLog
        set(value) {
            config.detailLog = value
            saveConfig()
        }

    var errorOnlyLog: Boolean
        get() = config.errorOnlyLog
        set(value) {
            config.errorOnlyLog = value
            saveConfig()
        }

    var maxLogSize: Int
        get() = config.maxLogSize
        set(value) {
            config.maxLogSize = value
            saveConfig()
        }

    var forceMountData: Boolean
        get() =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) config.forceMountData
            else false
        set(value) {
            config.forceMountData = value
            saveConfig()
        }

    var disableActivityLaunchProtection: Boolean
        get() = config.disableActivityLaunchProtection
        set(value) {
            config.disableActivityLaunchProtection = value
            saveConfig()
        }

    var altAppDataIsolation: Boolean
        get() = !PropertyUtils.isAppDataIsolationEnabled && config.altAppDataIsolation
        set(value) {
            config.altAppDataIsolation = value
            saveConfig()
        }

    var altVoldAppDataIsolation: Boolean
        get() = !PropertyUtils.isVoldAppDataIsolationEnabled && config.altVoldAppDataIsolation
        set(value) {
            config.altVoldAppDataIsolation = value
            saveConfig()
        }

    var skipSystemAppDataIsolation: Boolean
        get() = config.skipSystemAppDataIsolation
        set(value) {
            config.skipSystemAppDataIsolation = value
            saveConfig()
        }

    var webViewProtection: Boolean
        get() = config.webViewProtection
        set(value) {
            config.webViewProtection = value
            saveConfig()
        }

    /**
     * ABK STRONGBOX_CONFIG_ABK: user-controlled replacement for the hardcoded StrongBox hiding.
     *
     * The system_server hook reads the flag from the pushed JsonConfig, the app-side
     * listServices() filter reads the mirrored global setting (an app process cannot read
     * /data/adb), and the SUSFS sync only emits the VINTF fragments while this is on.
     */
    var hideStrongBox: Boolean
        get() = config.hideStrongBox
        set(value) {
            config.hideStrongBox = value
            saveConfig()
            publishStrongBoxSetting(value)
        }

    /**
     * ABK STRONGBOX_CONFIG_ABK: apps that keep the real StrongBox capability.
     *
     * They are still hidden packages in every other respect; only the StrongBox disguise skips
     * them, because some apps cannot work without a real key attestation.
     */
    var strongBoxExempt: Set<String>
        get() = config.strongBoxExempt
        set(elements) {
            config.strongBoxExempt = elements
            saveConfig()
            publishStrongBoxExemptSetting(elements)
        }

    /** ABK STRONGBOX_CONFIG_ABK: packages that currently sit in the hiding scope. */
    fun scopePackages(): List<String> = config.scope.keys.toList()

    var susfsSyncEnabled: Boolean
        get() = config.susfsSyncEnabled
        set(value) {
            config.susfsSyncEnabled = value
            saveConfig()
        }

    var susfsHidePkgs: Set<String>
        get() = config.susfsHidePkgs
        set(elements) {
            config.susfsHidePkgs.sync(elements)
            saveConfig()
        }

    var susfsExtraPaths: List<String>
        get() = config.susfsExtraPaths
        set(elements) {
            config.susfsExtraPaths.sync(elements)
            saveConfig()
        }

    /**
     * Package names those have a config, in other words the apps HMA-OSS
     * hides something from
     *
     * Used by the SUSFS sync to auto fill its own package list
     */
    fun getHiddenPackages(): Set<String> {
        val packages = mutableSetOf<String>()

        // apps HMA-OSS has a config for
        packages.addAll(config.scope.keys)

        config.scope.values.forEach { appConfig ->
            // apps hidden/unhidden in addition to the config
            packages.addAll(appConfig.extraAppList)
            packages.addAll(appConfig.extraOppositeAppList)

            // apps coming from the applied application templates
            appConfig.applyTemplates.forEach { name ->
                config.templates[name]?.appList?.let { packages.addAll(it) }
            }
        }

        return packages
    }

    /**
     * ABK: per-target hidden package map for the SUSFS path (disk) layer.
     *
     * HMA-OSS hides apps FROM a target app, so the disk layer must hide, for each
     * target, exactly the packages that the API layer hides from it. The mapping
     * depends on the black/white list mode of the target and of every template it
     * applies:
     *
     * - blacklist target ([JsonConfig.AppConfig.useWhitelist] == false):
     *     extraAppList and every BLACKLIST template appList are hidden; a WHITELIST
     *     template appList is VISIBLE, so everything else is hidden;
     *     extraOppositeAppList is unhidden again.
     * - whitelist target (useWhitelist == true):
     *     extraAppList and every WHITELIST template appList are VISIBLE; everything
     *     else is hidden (system apps only when excludeSystemApps is false), plus
     *     extraOppositeAppList and every BLACKLIST template appList.
     *
     * In both modes the target itself and the visible packages are never hidden.
     *
     * @return target package name -> packages that must be invisible to it
     */
    /** ABK WEBVIEW_EXEMPT_ABK: read-only view of [JsonConfig.webViewProtection]. */
    val webViewProtectionEnabled: Boolean
        get() = config.webViewProtection

    /** ABK PROC_VISIBLE_ABK: global whitelist-template app set W. */
    val whitelistPackages: Set<String>
        get() = config.templates.values
            .filter { it.isWhitelist }
            .flatMapTo(mutableSetOf()) { it.appList }

    fun getSusfsTargetHides(
        userPackages: Set<String>,
        systemPackages: Set<String>,
        preinstalledPackages: Set<String> = emptySet(),
        alwaysVisible: Set<String> = emptySet(),
    ): Map<String, Set<String>> {
        val result = LinkedHashMap<String, Set<String>>()

        config.scope.forEach { (target, cfg) ->            
            // ABK GLOBAL_WHITELIST_ABK: every package listed by a whitelist
            // template is visible for every target, even when the target applies
            // no template at all (a whitelist-mode detector such as 春秋 must see
            // the normal apps, otherwise "passing" the check means nothing).
            //
            // ABK WEBVIEW_EXEMPT_ABK: plus the packages the API layer never hides
            // (WebView provider / default browser while webViewProtection is on).
            val visible = mutableSetOf<String>().apply {
                addAll(alwaysVisible)
                config.templates.values
                    .filter { it.isWhitelist }
                    .forEach { addAll(it.appList) }
            }
            val hidden = mutableSetOf<String>()

            cfg.applyTemplates.forEach { name ->
                val template = config.templates[name] ?: return@forEach
                if (template.isWhitelist) visible.addAll(template.appList)
                else hidden.addAll(template.appList)
            }

            val hidingPool = mutableSetOf<String>().apply {
                addAll(userPackages)
                if (!cfg.excludeSystemApps) addAll(systemPackages)
                // ABK PREINSTALLED_VISIBLE_ABK: product/apex builds carry no
                // SYSTEM flag and used to be hidden here while the API layer
                // (HMAService.shouldHide, same exemption) showed them - the
                // detectors cross-check both views and flag the difference.
                removeAll(preinstalledPackages)
            }

            if (cfg.useWhitelist) {
                visible.addAll(cfg.extraAppList)
                hidden.addAll(cfg.extraOppositeAppList)

                hidingPool.removeAll(visible)
                hidden.addAll(hidingPool)
            } else {
                hidden.addAll(cfg.extraAppList)

                val hasWhitelistTemplate = cfg.applyTemplates.any {
                    config.templates[it]?.isWhitelist == true
                }
                if (hasWhitelistTemplate) {
                    hidingPool.removeAll(visible)
                    hidden.addAll(hidingPool)
                }

                hidden.removeAll(cfg.extraOppositeAppList)
            }

            hidden.remove(target)
            hidden.removeAll(visible)

            if (hidden.isNotEmpty()) result[target] = hidden
        }

        return result
    }


    /**
     * ABK: packages whose mere PRESENCE on disk reveals that this phone is
     * rooted / running an app-list hider. Chunqiu (com.chunqiunativecheck)
     * enumerates /data/app, /data/user/0 and Android/data natively, so a
     * PackageManager-level hook is not enough: their paths must be hidden by
     * the kernel (SUSFS) as well.
     *
     * Taken from the detector's own <queries> list plus the managers seen on
     * this device.
     */
    val SUSFS_SENSITIVE_PACKAGES: Set<String> = linkedSetOf(
        "org.frknkrc44.hma_oss",
        "icu.nullptr.hidemyapplist",
        "com.tsng.hidemyapplist",
        "com.tsng.pzyhrx.hma",
        "com.topjohnwu.magisk",
        "me.weishu.kernelsu",
        "com.rifsxd.ksunext",
        "com.sukisu.ultra",
        "me.bmax.apatch",
        "org.lsposed.manager",
        "com.omarea.vtools",
        "com.fox2code.mmm",
        "me.yuki.folk",
        "com.resukisu.resukisu",
    )

    /** ABK: fill the global hide list with the sensitive packages above. */
    fun fillSusfsHidePkgsWithSensitive() {
        susfsHidePkgs = susfsHidePkgs + SUSFS_SENSITIVE_PACKAGES
    }

    var defaultConfig: JsonConfig.AppConfig?
        get() = config.defaultConfig
        set(value) {
            config.defaultConfig = value
            saveConfig()
        }

    var disabledHooks: List<JsonConfig.HookItem>
        get() = config.disabledHooks
        set(elements) {
            config.disabledHooks.sync(elements)
            saveConfig()
        }

    var ignoredPackagesForPresets: Set<String>
        get() = config.ignoredPackagesForPresets
        set(elements) {
            config.ignoredPackagesForPresets.sync(elements)
            saveConfig()
        }

    fun importConfig(json: String) {
        config = JsonConfig.parse(json)
        config.configVersion = BuildConfig.CONFIG_VERSION
        saveConfig()
    }

    fun hasTemplate(name: String?): Boolean {
        return config.templates.containsKey(name)
    }

    fun getTemplateList(): MutableList<TemplateInfo> {
        return config.templates.mapTo(mutableListOf()) { TemplateInfo(it.key, PTType.APP, it.value.isWhitelist) }
    }

    fun getTemplateAppliedAppList(name: String): ArrayList<String> {
        return config.scope.mapNotNullTo(ArrayList()) {
            if (it.value.applyTemplates.contains(name)) it.key else null
        }
    }

    fun getTemplateTargetAppList(name: String): ArrayList<String> {
        return ArrayList(config.templates[name]?.appList ?: emptyList())
    }

    fun deleteTemplate(name: String) {
        config.scope.forEach { (_, appInfo) ->
            appInfo.applyTemplates.remove(name)
        }
        config.templates.remove(name)
        saveConfig()
    }

    fun renameTemplate(oldName: String, newName: String) {
        if (oldName == newName) return
        config.scope.forEach { (_, appInfo) ->
            if (appInfo.applyTemplates.contains(oldName)) {
                appInfo.applyTemplates.remove(oldName)
                appInfo.applyTemplates.add(newName)
            }
        }
        config.templates[newName] = config.templates[oldName]!!
        config.templates.remove(oldName)
        saveConfig()
    }

    fun updateTemplate(name: String, template: JsonConfig.Template) {
        log(Log.DEBUG, TAG, "updateTemplate: $name list = ${template.appList}")
        config.templates[name] = template
        saveConfig()
    }

    fun updateTemplateAppliedApps(name: String, appliedList: List<String>) {
        log(Log.DEBUG, TAG, "updateTemplateAppliedApps: $name list = $appliedList")
        config.scope.forEach { (app, appInfo) ->
            if (appliedList.contains(app)) appInfo.applyTemplates.add(name)
            else appInfo.applyTemplates.remove(name)
        }
        saveConfig()
    }

    fun getSettingTemplateList(): MutableList<TemplateInfo> {
        return config.settingsTemplates.mapTo(mutableListOf()) { TemplateInfo(it.key, PTType.SETTINGS, false) }
    }

    fun getSettingTemplateAppliedAppList(name: String): ArrayList<String> {
        return config.scope.mapNotNullTo(ArrayList()) {
            if (it.value.applySettingTemplates.contains(name)) it.key else null
        }
    }

    fun getSettingTemplateTargetSettingList(name: String): ArrayList<ReplacementItem> {
        return ArrayList(config.settingsTemplates[name]?.settingsList ?: emptyList())
    }

    fun deleteSettingTemplate(name: String) {
        config.scope.forEach { (_, appInfo) ->
            appInfo.applySettingTemplates.remove(name)
        }
        config.settingsTemplates.remove(name)
        saveConfig()
    }

    fun renameSettingTemplate(oldName: String, newName: String) {
        if (oldName == newName) return
        config.scope.forEach { (_, appInfo) ->
            if (appInfo.applySettingTemplates.contains(oldName)) {
                appInfo.applySettingTemplates.remove(oldName)
                appInfo.applySettingTemplates.add(newName)
            }
        }
        config.settingsTemplates[newName] = config.settingsTemplates[oldName]!!
        config.settingsTemplates.remove(oldName)
        saveConfig()
    }

    fun updateSettingTemplate(name: String, template: JsonConfig.SettingsTemplate) {
        log(Log.DEBUG, TAG, "updateSettingTemplate: $name list = ${template.settingsList}")
        config.settingsTemplates[name] = template
        saveConfig()
    }

    fun updateSettingTemplateAppliedApps(name: String, appliedList: List<String>) {
        log(Log.DEBUG, TAG, "updateSettingTemplateAppliedApps: $name list = $appliedList")
        config.scope.forEach { (app, appInfo) ->
            if (appliedList.contains(app)) appInfo.applySettingTemplates.add(name)
            else appInfo.applySettingTemplates.remove(name)
        }
        saveConfig()
    }

    fun isHideEnabled(packageName: String): Boolean {
        return config.scope.containsKey(packageName)
    }

    fun getAppConfig(packageName: String): JsonConfig.AppConfig? {
        return config.scope[packageName]
    }

    fun setAppConfig(packageName: String, appConfig: JsonConfig.AppConfig?) {
        if (appConfig == null) config.scope.remove(packageName)
        else config.scope[packageName] = appConfig
        saveConfig()
    }

    fun clearUninstalledAppConfigs(inConfig: JsonConfig = config, onFinish: (success: Boolean) -> Unit) {
        PackageHelper.invalidateCache { throwable ->
            if (throwable == null) {
                // --- STEP 1: Clear uninstalled app configs ---
                val scopeRemoveCount = inConfig.scope.removeIfWithCount { packageName, _ ->
                    !PackageHelper.exists(packageName)
                }

                // --- STEP 2: Clear uninstalled apps from extra app lists ---
                var cleanedAppCount = 0
                inConfig.scope.values.forEach { config ->
                    cleanedAppCount += config.extraAppList.removeIfWithCount { packageName ->
                        !PackageHelper.exists(packageName)
                    }

                    cleanedAppCount += config.extraOppositeAppList.removeIfWithCount { packageName ->
                        !PackageHelper.exists(packageName)
                    }
                }

                // --- STEP 3: Clear uninstalled apps from templates ---
                inConfig.templates.forEach { (key, value) ->
                    val newList = value.appList.filter { PackageHelper.exists(it) }
                    val count = value.appList.size - newList.size

                    if (count > 0) {
                        cleanedAppCount += count
                        inConfig.templates[key] = JsonConfig.Template(
                            isWhitelist = value.isWhitelist,
                            appList = newList.toSet(),
                        )
                    }
                }

                if ((scopeRemoveCount > 0 || cleanedAppCount > 0) && inConfig == config) {
                    log(Log.INFO, TAG, "Pruned $scopeRemoveCount app configs and $cleanedAppCount app entries")
                    saveConfig()
                }

                onFinish(true)
            } else {
                onFinish(false)
            }
        }
    }

    fun getRawConfig(deepCopy: Boolean): JsonConfig {
        if (deepCopy) {
            val scopeCopy = config.scope.toMutableMap()
            val templateCopy = config.templates.toMutableMap()
            val settingsTemplateCopy = config.settingsTemplates.toMutableMap()

            return config.copy(
                scope = scopeCopy,
                templates = templateCopy,
                settingsTemplates = settingsTemplateCopy,
            )
        }

        return config
    }

    fun resetConfig() {
        config = JsonConfig()
        saveConfig()
    }

    /**
     * ABK STRONGBOX_CONFIG_ABK: mirror the switch into Settings.Global.
     *
     * The app-side `listServices()` filter runs inside the target's own process (uid >= 10000), so
     * it cannot read /data/adb; a global setting is the cheapest value both sides can see.  Writing
     * needs root, so it goes through the same su channel the SUSFS sync already uses.
     */
    fun publishStrongBoxSetting(enabled: Boolean) {
        val value = if (enabled) "1" else "0"
        runCatching {
            icu.nullptr.hidemyapplist.util.SuUtils.execPrivileged(
                "settings put global ${icu.nullptr.hidemyapplist.common.StrongBoxSetting.GLOBAL_KEY} " + value,
            )
        }
    }

    /**
     * ABK STRONGBOX_CONFIG_ABK: mirror the per-app exemption list.
     *
     * The app-side filter runs inside the target process and cannot read the config, so the list
     * travels through Settings.Global as a comma separated string.
     */
    fun publishStrongBoxExemptSetting(packages: Set<String>) {
        val value = packages.joinToString(",")
        runCatching {
            icu.nullptr.hidemyapplist.util.SuUtils.execPrivileged(
                "settings put global " +
                    icu.nullptr.hidemyapplist.common.StrongBoxSetting.EXEMPT_GLOBAL_KEY +
                    " '" + value + "'",
            )
        }
    }
}
