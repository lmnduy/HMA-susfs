package icu.nullptr.hidemyapplist.util

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import icu.nullptr.hidemyapplist.MyApp
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.common.StrongBoxSetting
import icu.nullptr.hidemyapplist.service.ConfigManager
import icu.nullptr.hidemyapplist.service.ServiceClient
import java.io.File

/**
 * Synchronizes the SUSFS sus_path (kernel/disk level) hiding with the
 * HMA-OSS application hiding config.
 *
 * The manager app cannot touch the kernel directly, so this object:
 *
 * 1. writes the selected package list and extra paths to the app cache,
 * 2. pushes them to [SUSFS_DIR] as root (readable by the module boot script),
 * 3. copies the bundled `susfs_sync.sh` script next to them,
 * 4. runs the script as root, which calls the ksu_susfs CLI.
 *
 * Every step is idempotent: sus_path entries live in the kernel memory and
 * they are dropped on reboot, so re-adding them is always safe.
 */
object SusfsSyncer {
    /** Root owned directory those files are kept in */
    const val SUSFS_DIR = "/data/adb/hma_susfs"

    /** Package list applied by both the app and the module boot script */
    const val PKGS_FILE = "$SUSFS_DIR/pkgs.txt"

    /**
     * ABK: per-target hide list, one "targetPkg<TAB>hiddenPkg" pair per line.
     *
     * Applied with the kernel command that hides a path from ONE uid only, so
     * the disk layer mirrors the per-target hiding of the API layer.
     */
    const val TARGETS_FILE = "$SUSFS_DIR/targets.txt"

    /**
     * ABK PROC_VISIBLE_ABK: app UID/flag list for the kernel /proc process filter.
     * Line format: "<flags>\t<uid>\t<package>"; flags 1 = visible to ordinary apps,
     * 3 = visible + full view (system/preinstalled software). Root apps are NOT
     * listed here: the root manager authorization (KernelSU manager identity /
     * allowlist) is the only source of root full-view access.
     */
    const val PROC_VISIBLE_FILE = "$SUSFS_DIR/proc_visible.txt"

    /** ABK STRONGBOX_CONFIG_ABK: packages that keep the real StrongBox capability. */
    const val STRONGBOX_EXEMPT_FILE = "$SUSFS_DIR/strongbox_exempt.txt"

    /** Extra path list (may contain the [PKG_PLACEHOLDER]) */
    const val EXTRA_PATHS_FILE = "$SUSFS_DIR/extra_paths.txt"

    /** Root owned copy of the bundled script */
    const val SCRIPT_FILE = "$SUSFS_DIR/sync.sh"

    /**
     * Root owned flag file (1/0)
     *
     * The module boot script only applies the lists when it contains 1
     */
    const val ENABLED_FILE = "$SUSFS_DIR/enabled"

    /** Placeholder those gets replaced with a package name */
    const val PKG_PLACEHOLDER = "<PKG>"

    private const val ASSET_NAME = "susfs_sync.sh"
    private const val CACHE_DIR_NAME = "hma_susfs"
    private const val TAG = "SusfsSyncer"
    private const val SUCCESS_MARKER = "SUSFS_SYNC_OK"

    data class SyncResult(val success: Boolean, val message: String)

    /**
     * ABK: the legacy flat "global hide" list is DEPRECATED.
     *
     * It used to hold "the packages whose paths are hidden from everyone", which
     * cannot express per-target hiding and used to be auto filled with the wrong
     * set. Per-target hiding ([buildTargetsList]) replaces it, so nothing is
     * written here any more.
     */
    /**
     * ABK: GLOBAL hiding is disabled by design.
     *
     * Hiding a package's /data/app from every process breaks that app (launcher
     * icon degrades, the app cannot read its own APK). Only per-target hiding
     * ([buildTargetsList]) is used: a configured target app must answer "not
     * exist" for the hidden packages, while everything else keeps the truth.
     */
    fun buildPkgsList(): List<String> = emptyList()

    /**
     * ABK STRONGBOX_DECL_ABK: every on-disk artifact on this device that declares the StrongBox
     * HAL / its Android feature.
     *
     * Hiding only the VINTF fragments was not enough: Chunqiu Native Check 4.6.9 reads the init
     * service rc, the permissions XML and the service binary to prove StrongBox exists, and then
     * reports "StrongBox 特性被遮蔽" when PackageManager/ServiceManager/Keystore2 have been masked.
     * The init rc was the file that still opened successfully after the VINTF fragments were
     * hidden.  Keep the whole declaration set behind the same switch so the disk view agrees with
     * the API view.
     *
     * These are only the files present on zorn (Redmi K80 Pro / Android 16); the names are
     * generic StrongBox NXP artifacts, so the same list also covers other NXP StrongBox devices.
     * Only targets lose the files; every other app keeps them.
     */
    private val STRONGBOX_DECLARATION_PATHS = listOf(
        // VINTF fragments that register the KeyMint / SharedSecret StrongBox instances.
        "/odm/etc/vintf/manifest/android.hardware.security.keymint3-service.strongbox.nxp.xml",
        "/odm/etc/vintf/manifest/android.hardware.security.sharedsecret3-service.strongbox.nxp.xml",
        // SystemConfig feature declaration (read by the Lineage-permissions probe).
        "/odm/etc/permissions/android.hardware.hardware_keystore.jc-strongbox-keymint3.nxp.xml",
        // init service definition (read by the Lineage-init-service probe; this was the leak).
        "/odm/etc/init/android.hardware.security.keymint3-service.strongbox.nxp.rc",
        // The StrongBox KeyMint service executable itself.
        "/odm/bin/hw/android.hardware.security.keymint-service.strongbox-nxp",
    )

    /**
     * ABK STRONGBOX_CONFIG_ABK: the user switch in Settings decides whether the whole StrongBox
     * disguise is active.  When it is off, no declaration file is hidden and the hooks keep their
     * normal answers.
     */
    fun buildExtraPathsList(): List<String> =
        (ConfigManager.susfsExtraPaths + if (ConfigManager.hideStrongBox) STRONGBOX_DECLARATION_PATHS else emptyList())
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /**
     * ABK LIVE_PKGS_ABK: enumerate the installed packages from PackageManager.
     *
     * The replay cache used below is only filled when the manager refreshes it (app
     * start, or a PACKAGE_ADDED broadcast while the manager happens to be alive).  A
     * sync started from a cold process therefore used to see an EMPTY list and
     * buildTargetsList() returned empty - which wrote an empty targets.txt and silently
     * dropped the whole disk layer.  PackageManager is the source of truth; a full
     * enumeration is a few milliseconds on the sync worker thread.
     */
    private fun livePackages(
        context: Context,
    ): Triple<MutableSet<String>, MutableSet<String>, MutableSet<String>>? {
        val pm = context.packageManager
        val userPackages = mutableSetOf<String>()
        val systemPackages = mutableSetOf<String>()
        val preinstalledPackages = mutableSetOf<String>()
        // ABK PREINSTALLED_VISIBLE_ABK: read-only system partitions; product/apex
        // builds (the MIUI IME) carry no SYSTEM flag, so they must be collected
        // separately and never hidden.
        val preinstalledPrefixes = listOf(
            "/system/", "/system_ext/", "/product/", "/vendor/", "/odm/", "/cust/", "/apex/"
        )
        val installed = try {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        } catch (throwable: Throwable) {
            ServiceClient.log(Log.WARN, TAG, "Cannot enumerate packages: ${throwable.message}")
            return null
        }
        if (installed.isEmpty()) return null
        installed.forEach { packageInfo ->
            val appInfo = packageInfo.applicationInfo ?: return@forEach
            val pkg = packageInfo.packageName
            if (pkg in Constants.packagesShouldNotHide) return@forEach
            if (appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) systemPackages.add(pkg)
            else userPackages.add(pkg)
            val sourceDir = appInfo.sourceDir
            if (sourceDir != null && preinstalledPrefixes.any { sourceDir.startsWith(it) }) {
                preinstalledPackages.add(pkg)
            }
        }
        if (userPackages.isEmpty() && systemPackages.isEmpty()) return null
        return Triple(userPackages, systemPackages, preinstalledPackages)
    }

    fun buildTargetsList(context: Context): List<String> {
        val userPackages: Set<String>
        val systemPackages: Set<String>
        val preinstalledPackages: Set<String>

        val live = livePackages(context)
        if (live != null) {
            userPackages = live.first
            systemPackages = live.second
            preinstalledPackages = live.third
        } else {
            // Fallback: the replay cache (a device where PackageManager throws still
            // deserves a list rather than an empty one).
            val cache = PackageHelper.packageCache.replayCache.lastOrNull().orEmpty()
            if (cache.isEmpty()) return emptyList()

            val user = mutableSetOf<String>()
            val system = mutableSetOf<String>()
            val preinstalled = mutableSetOf<String>()
            val prefixes = listOf(
                "/system/", "/system_ext/", "/product/", "/vendor/", "/odm/", "/cust/", "/apex/"
            )
            cache.forEach { (pkg, entry) ->
                val appInfo = entry.info.applicationInfo
                val flags = appInfo?.flags ?: 0
                if (flags and ApplicationInfo.FLAG_SYSTEM != 0) system.add(pkg) else user.add(pkg)
                val sourceDir = appInfo?.sourceDir
                if (sourceDir != null && prefixes.any { sourceDir.startsWith(it) }) {
                    preinstalled.add(pkg)
                }
            }
            userPackages = user
            systemPackages = system
            preinstalledPackages = preinstalled
        }

        val installed = userPackages + systemPackages
        val lines = mutableListOf<String>()
        ConfigManager.getSusfsTargetHides(
            userPackages, systemPackages, preinstalledPackages, alwaysVisible(),
        )
            .forEach { (target, hidden) ->
            // Only installed apps can be targeted; the config may reference apps
            // that are not on this device, and the root script would waste a
            // stat() per line on them (and used to time out).
            if (target !in installed) return@forEach

            fun emit(pkg: String, dataOnly: Boolean) {
                if (pkg !in installed) return
                lines.add(if (dataOnly) target + "\t" + pkg + "\tdata" else target + "\t" + pkg)
            }

            hidden.forEach { pkg -> emit(pkg, false) }
        }

        return lines.sorted()
    }

    /**
     * ABK PROC_VISIBLE_ABK: build the UID table for the kernel /proc filter.
     *
     *  * system/preinstalled software -> flags 3 (visible + full view).  It must
     *    keep a complete view even when it is also in a whitelist template.
     *  * whitelist templates W + WebView/browser exceptions -> flags 1 (visible
     *    to ordinary apps, but still filtered themselves).
     *  * everything else is absent and therefore hidden from ordinary apps.
     *
     * Root tools are deliberately not classified from a package list here.
     * Their full view comes from the root manager's own authorization (on this
     * KernelSU build: manager UID + allow_su entries via
     * __ksu_is_allow_uid_for_current()).
     */
    private fun buildProcVisibleList(context: Context): List<String> {
        val pm = context.packageManager
        val installed = try {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        } catch (throwable: Throwable) {
            ServiceClient.log(Log.WARN, TAG, "Cannot enumerate packages for proc filter: ${throwable.message}")
            return emptyList()
        }
        if (installed.isEmpty()) return emptyList()

        val prefixes = listOf(
            "/system/", "/system_ext/", "/product/", "/vendor/", "/odm/", "/cust/", "/apex/"
        )
        val uidByPackage = mutableMapOf<String, Int>()
        val systemFull = mutableSetOf<String>()
        installed.forEach { packageInfo ->
            val appInfo = packageInfo.applicationInfo ?: return@forEach
            val pkg = packageInfo.packageName
            uidByPackage[pkg] = appInfo.uid
            val sourceDir = appInfo.sourceDir
            if (pkg in Constants.packagesShouldNotHide ||
                (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
                (sourceDir != null && prefixes.any { sourceDir.startsWith(it) })
            ) {
                systemFull.add(pkg)
            }
        }

        // Root tools are not added here.  Full-view access for root apps is
        // decided only by the root manager's authorization (KSU manager UID /
        // allow_su list), which the kernel checks independently.
        val visibleOnly = (ConfigManager.whitelistPackages + alwaysVisible()) - systemFull
        val lines = mutableListOf<String>()
        systemFull.forEach { pkg ->
            val uid = uidByPackage[pkg] ?: return@forEach
            if (uid >= 10000) lines.add("3\t$uid\t$pkg")
        }
        visibleOnly.forEach { pkg ->
            val uid = uidByPackage[pkg] ?: return@forEach
            if (uid >= 10000) lines.add("1\t$uid\t$pkg")
        }
        return lines.sorted()
    }

    /**
     * Writes the current config to [SUSFS_DIR] and applies it.
     *
     * The caller is responsible for running it on a background thread.
     */
    /**
     * ABK WEBVIEW_EXEMPT_ABK: HMAService.shouldHide() returns false for the current
     * WebView provider and for the default browser while [JsonConfig.webViewProtection]
     * is on.  The disk layer used to ignore that, so those two packages were hidden
     * from every target on disk while PackageManager still showed them - exactly the
     * mismatch the detectors cross-check.  Compute the same set here and treat it as
     * visible for every target.
     */
    private fun alwaysVisible(): Set<String> {
        if (!ConfigManager.webViewProtectionEnabled) return emptySet()

        val result = mutableSetOf<String>()

        runCatching {
            android.webkit.WebView.getCurrentWebViewPackage()?.packageName
        }.getOrNull()?.let(result::add)

        runCatching {
            val app = MyApp.hmaApp
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                .apply { data = android.net.Uri.parse("http://example.com") }
            app.packageManager
                .resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()?.let(result::add)

        return result
    }
    fun sync(context: Context): SyncResult {
        val script = try {
            context.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }
        } catch (throwable: Throwable) {
            return SyncResult(false, "Cannot read $ASSET_NAME: ${throwable.message}")
        }

        val workDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val pkgsFile = File(workDir, "pkgs.txt")
        val extraPathsFile = File(workDir, "extra_paths.txt")
        val targetsFile = File(workDir, "targets.txt")
        val procVisibleFile = File(workDir, "proc_visible.txt")
        val scriptFile = File(workDir, "sync.sh")
        val enabledFile = File(workDir, "enabled")
        // ABK STRONGBOX_CONFIG_ABK: packages that keep the real StrongBox; the script skips the
        // two VINTF fragments for them, so the exemption also holds at the disk layer.
        val strongBoxExemptFile = File(workDir, "strongbox_exempt.txt")

        pkgsFile.writeText(toFileContent(buildPkgsList()))
        extraPathsFile.writeText(toFileContent(buildExtraPathsList()))
        strongBoxExemptFile.writeText(toFileContent(ConfigManager.strongBoxExempt.sorted()))

        // ABK NO_EMPTY_TARGETS_ABK: never publish an empty per-target list while the
        // feature is on.  An empty file would make the kernel drop the whole disk
        // layer, and the API layer keeps hiding - the exact mismatch detectors look
        // for.  Failing loudly here leaves the previous (working) file in place.
        val targets = buildTargetsList(context)
        if (targets.isEmpty() && ConfigManager.susfsSyncEnabled) {
            return SyncResult(
                false,
                "Refusing to sync: the target list is empty " +
                    "(package enumeration failed). The previous list is kept.",
            )
        }
        targetsFile.writeText(toFileContent(targets))

        // ABK PROC_VISIBLE_ABK: the kernel /proc filter must never be loaded with an
        // empty table - that would hide every whitelist/system app process.  Keep the
        // previous table and fail loudly instead.
        val procVisible = buildProcVisibleList(context)
        if (procVisible.isEmpty() && ConfigManager.susfsSyncEnabled) {
            return SyncResult(
                false,
                "Refusing to sync: the /proc visibility list is empty " +
                    "(package enumeration failed). The previous list is kept.",
            )
        }
        procVisibleFile.writeText(toFileContent(procVisible))
        scriptFile.writeText(script)
        enabledFile.writeText(if (ConfigManager.susfsSyncEnabled) "1\n" else "0\n")

        val cmd = buildString {
            append("mkdir -p '$SUSFS_DIR' && ")
            append("cp '${pkgsFile.absolutePath}' '$PKGS_FILE' && ")
            append("cp '${extraPathsFile.absolutePath}' '$EXTRA_PATHS_FILE' && ")
            append("cp '${targetsFile.absolutePath}' '$TARGETS_FILE' && ")
            append("cp '${procVisibleFile.absolutePath}' '$PROC_VISIBLE_FILE' && ")
            append("cp '${strongBoxExemptFile.absolutePath}' '$STRONGBOX_EXEMPT_FILE' && ")
            append("cp '${scriptFile.absolutePath}' '$SCRIPT_FILE' && ")
            append("cp '${enabledFile.absolutePath}' '$ENABLED_FILE' && ")
            append("chmod 755 '$SUSFS_DIR' && ")
            append("chmod 644 '$PKGS_FILE' '$EXTRA_PATHS_FILE' '$TARGETS_FILE' '$PROC_VISIBLE_FILE' '$ENABLED_FILE' && ")
            append("chmod 644 '$STRONGBOX_EXEMPT_FILE' && ")
            append("chmod 755 '$SCRIPT_FILE' && ")
            // ABK STRONGBOX_CONFIG_ABK: keep the app-side filter in sync with the switch.
            append("settings put global ${StrongBoxSetting.GLOBAL_KEY} ")
            append(if (ConfigManager.hideStrongBox) "1 && " else "0 && ")
            append("settings put global ${StrongBoxSetting.EXEMPT_GLOBAL_KEY} ")
            append("'" + ConfigManager.strongBoxExempt.joinToString(",") + "' && ")
            append("sh '$SCRIPT_FILE'")
        }

        val output = SuUtils.execPrivilegedWithOutput(cmd)
            ?: return SyncResult(false, "Cannot start the root shell (su)")

        return SyncResult(output.contains(SUCCESS_MARKER), output.trim())
    }

    private fun toFileContent(items: List<String>): String =
        if (items.isEmpty()) "" else items.joinToString("") { "$it\n" }
}
