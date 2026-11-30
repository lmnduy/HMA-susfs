package org.frknkrc44.hma_oss.zygote.service

import icu.nullptr.hidemyapplist.common.FilterHolder
import icu.nullptr.hidemyapplist.common.PresetCache
import icu.nullptr.hidemyapplist.common.RiskyPackageUtils
import java.util.concurrent.ConcurrentHashMap

class HMAServiceDataHolder {
    private val filterCountLock = Any()

    private val uidHideCache = mutableListOf<Triple<Int, String, MutableList<String>>>()

    // ABK UID_PERMISSION_HOOK_ABK: per-caller decision for "does this target uid belong to a
    // package hidden from the caller". IPackageManager.checkUidPermission/checkPermission only
    // receive a uid, so the uid -> packages -> shouldHide() chain is resolved once and cached;
    // clearUidCache() drops it together with the package cache on every config reload.
    private val uidPermissionHideCache = ConcurrentHashMap<Long, Boolean>()

    private fun uidPairKey(callerUid: Int, targetUid: Int): Long =
        (callerUid.toLong() shl 32) or (targetUid.toLong() and 0xffffffffL)

    fun shouldHideUidPermission(callerUid: Int, targetUid: Int): Boolean? =
        uidPermissionHideCache[uidPairKey(callerUid, targetUid)]

    fun putHideUidPermission(callerUid: Int, targetUid: Int, hide: Boolean) {
        uidPermissionHideCache[uidPairKey(callerUid, targetUid)] = hide
    }

    var presetCache = PresetCache()
        internal set

    var filterHolder = FilterHolder()
        internal set

    fun addIntoPresetCache(preset: String, packageName: String): Boolean {
        var returnedValue = false

        returnedValue = returnedValue or (presetCache.cache[preset]?.add(packageName) ?: false)
        if (RiskyPackageUtils.instance.appHasGMSConnection(packageName, true)) {
            returnedValue = returnedValue or presetCache.riskyPackageCache.add(packageName)
        }

        return returnedValue
    }

    fun removeFromPresetCache(preset: String, packageName: String): Boolean {
        var returnedValue = false

        returnedValue = returnedValue or (presetCache.cache[preset]?.remove(packageName) ?: false)
        returnedValue = returnedValue or presetCache.riskyPackageCache.remove(packageName)

        return returnedValue
    }

    fun findCallerByUid(uid: Int) = uidHideCache.firstOrNull { it.first == uid }?.second

    fun shouldHideFromUid(uid: Int, query: String?): Boolean? {
        if (query == null) return null

        return uidHideCache.firstOrNull { it.first == uid && it.third.contains(query) } != null
    }

    fun putShouldHideUidCache(uid: Int, caller: String, query: String) {
        val findList = uidHideCache.firstOrNull { it.first == uid }
        if (findList != null) {
            findList.third.add(query)
        } else {
            uidHideCache.add(Triple(uid, caller, mutableListOf(query)))
        }
    }

    fun clearUidCache() {
        uidHideCache.clear()
        // ABK UID_PERMISSION_HOOK_ABK: the uid decision is derived from the same config.
        uidPermissionHideCache.clear()
    }

    fun increaseFilterCount(
        uid: Int?,
        amount: Int = 1,
        filterType: FilterHolder.FilterType,
        writeFilterCount: () -> Unit,
    ) {
        if (uid == null || amount < 1) return

        val caller = findCallerByUid(uid) ?: return

        return increaseFilterCount(caller, amount, filterType, writeFilterCount)
    }

    fun increaseFilterCount(
        caller: String?,
        amount: Int = 1,
        filterType: FilterHolder.FilterType,
        writeFilterCount: () -> Unit,
    ) {
        if (caller == null || amount < 1) return

        synchronized(filterCountLock) {
            if (!filterHolder.filterCounts.containsKey(caller)) {
                filterHolder.filterCounts[caller] = FilterHolder.FilterCount()
            }

            val filterCount = filterHolder.filterCounts[caller]!!
            when (filterType) {
                FilterHolder.FilterType.PACKAGE_MANAGER -> filterCount.packageManagerCount += amount
                FilterHolder.FilterType.ACTIVITY_LAUNCH -> filterCount.activityLaunchCount += amount
                FilterHolder.FilterType.INSTALLER -> filterCount.installerCount += amount
                FilterHolder.FilterType.SETTINGS -> filterCount.settingsCount += amount
                FilterHolder.FilterType.OTHERS -> filterCount.othersCount += amount
            }
        }

        writeFilterCount()
    }
}
