package com.reiyy.yuitag.data

import android.bluetooth.le.ScanResult
import android.content.Context
import androidx.room.withTransaction
import com.reiyy.yuitag.ble.FileLog
import com.reiyy.yuitag.ble.YuiTagProtocol
import com.reiyy.yuitag.data.local.DeviceEntity
import com.reiyy.yuitag.data.local.YuiTagDatabase
import com.reiyy.yuitag.service.SeparationAlertService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * [临时迁移工具 - 后续版本可整体移除]
 * 将旧版 4 位短 UID 设备记录及关联数据（历史轨迹、通知、主题目录、配置状态）无损升级为 V2 12 位完整 UID。
 */
object LegacyUidMigrationTool {

    private const val TAG = "LegacyUidMigration"
    private const val UID_SALT = "0d000721"

    private val HEX_12_REGEX = Regex("^[0-9A-Fa-f]{12}$")
    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    enum class ResolveSource {
        SERIAL_NUMBER,
        MAC_DERIVED,
        BLE_SCAN,
        UNRESOLVED
    }

    data class OfflineResolution(
        val fullUid: String?,
        val source: ResolveSource,
        val resolvedMac: String = ""
    )

    data class LegacyDeviceItem(
        val entity: DeviceEntity,
        val fullUid: String?,
        val source: ResolveSource,
        val resolvedMac: String = ""
    )

    data class ResolvedTarget(
        val fullUid: String,
        val source: ResolveSource,
        val resolvedMac: String = ""
    )

    data class MigrationItemResult(
        val oldUid: String,
        val newUid: String,
        val customName: String,
        val locationsMigrated: Int,
        val notificationsMigrated: Int,
        val mergedWithExisting: Boolean
    )

    data class MigrationSummary(
        val migratedItems: List<MigrationItemResult>,
        val skippedUnresolvedCount: Int
    )

    fun isValidFullUid(uid: String): Boolean = HEX_12_REGEX.matches(uid.trim())

    fun isLegacyUid(uid: String): Boolean = uid.isNotBlank() && !isValidFullUid(uid)

    fun prefixMatches(legacyUid: String, candidateFullUid: String): Boolean {
        val cleanLegacy = legacyUid.trim()
        if (cleanLegacy.isEmpty() || !isValidFullUid(candidateFullUid)) return false
        return candidateFullUid.startsWith(cleanLegacy, ignoreCase = true)
    }

    /**
     * 按固件 yuitag_crypto_compute_uid 算法离线推导 12 位完整 UID：
     * UID = SHA256(mac_le[0..5] || "0d000721")[0..5]
     */
    fun deriveFullUidFromMac(macAddress: String): String? {
        val trimmed = macAddress.trim()
        if (!MAC_REGEX.matches(trimmed)) return null
        val msbBytes = try {
            trimmed.split(":").map { it.toInt(16).toByte() }.toByteArray()
        } catch (_: Exception) {
            return null
        }
        if (msbBytes.size != 6) return null

        // Zephyr bt_addr_t.val / Silicon Labs bd_addr.addr 均为小端字节序（LSB 在前）
        val macLe = ByteArray(6) { i -> msbBytes[5 - i] }
        val salt = UID_SALT.toByteArray(Charsets.US_ASCII)
        val input = ByteArray(macLe.size + salt.size)
        System.arraycopy(macLe, 0, input, 0, macLe.size)
        System.arraycopy(salt, 0, input, macLe.size, salt.size)

        val hash = MessageDigest.getInstance("SHA-256").digest(input)
        return buildString(12) {
            for (i in 0 until 6) {
                append("%02X".format(Locale.US, hash[i].toInt() and 0xFF))
            }
        }
    }

    fun resolveOfflineFullUid(entity: DeviceEntity): OfflineResolution {
        val cleanMac = entity.macAddress.trim().uppercase(Locale.US)
        val serial = entity.serialNumber.trim().uppercase(Locale.US)
        if (isValidFullUid(serial) && prefixMatches(entity.uid, serial)) {
            return OfflineResolution(
                fullUid = serial,
                source = ResolveSource.SERIAL_NUMBER,
                resolvedMac = cleanMac
            )
        }

        val derived = deriveFullUidFromMac(entity.macAddress)
        if (derived != null && prefixMatches(entity.uid, derived)) {
            return OfflineResolution(
                fullUid = derived,
                source = ResolveSource.MAC_DERIVED,
                resolvedMac = cleanMac
            )
        }

        return OfflineResolution(fullUid = null, source = ResolveSource.UNRESOLVED)
    }

    fun rewriteNotificationRoute(route: String?, oldUid: String, newUid: String): String? {
        if (route.isNullOrBlank()) return route
        val slashIdx = route.lastIndexOf('/')
        if (slashIdx >= 0) {
            val tail = route.substring(slashIdx + 1)
            if (tail.equals(oldUid, ignoreCase = true)) {
                return route.substring(0, slashIdx + 1) + newUid
            }
        }
        return route
    }

    fun rewriteNotificationSender(sender: String, oldUid: String, newUid: String): String {
        if (sender.isEmpty() || oldUid.isEmpty()) return sender
        val replacement = Regex.escapeReplacement("($newUid)")
        return Regex("\\(${Regex.escape(oldUid)}\\)", RegexOption.IGNORE_CASE)
            .replace(sender, replacement)
    }

    fun extractFullUidFromScan(result: ScanResult): Pair<String, String>? {
        val mac = result.device?.address?.trim()?.uppercase(Locale.US).orEmpty()
        val adUid = result.scanRecord
            ?.let { YuiTagProtocol.parseManufacturerData(it) }
            ?.uid
            ?.uppercase(Locale.US)
            ?.takeIf { isValidFullUid(it) }
        val fullUid = adUid ?: deriveFullUidFromMac(mac) ?: return null
        return fullUid to mac
    }

    suspend fun hasLegacyDevices(context: Context): Boolean = withContext(Dispatchers.IO) {
        YuiTagDatabase.getInstance(context.applicationContext)
            .deviceDao()
            .getAll()
            .any { isLegacyUid(it.uid) }
    }

    suspend fun inspectLegacyDevices(context: Context): List<LegacyDeviceItem> = withContext(Dispatchers.IO) {
        YuiTagDatabase.getInstance(context.applicationContext)
            .deviceDao()
            .getAll()
            .filter { isLegacyUid(it.uid) }
            .map { entity ->
                val res = resolveOfflineFullUid(entity)
                LegacyDeviceItem(
                    entity = entity,
                    fullUid = res.fullUid,
                    source = res.source,
                    resolvedMac = res.resolvedMac
                )
            }
    }

    suspend fun migrateDevices(
        context: Context,
        repository: DeviceRepository,
        targets: Map<String, ResolvedTarget>
    ): MigrationSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val db = YuiTagDatabase.getInstance(appContext)
        val deviceDao = db.deviceDao()
        val locationDao = db.locationDao()
        val notificationDao = db.notificationDao()

        val legacyEntities = deviceDao.getAll().filter { isLegacyUid(it.uid) }
        val migratedResults = mutableListOf<MigrationItemResult>()
        var skippedCount = 0

        for (oldEntity in legacyEntities) {
            val oldUid = oldEntity.uid
            val target = targets[oldUid]
            if (target == null ||
                !isValidFullUid(target.fullUid) ||
                !prefixMatches(oldUid, target.fullUid) ||
                oldUid.equals(target.fullUid, ignoreCase = true)
            ) {
                skippedCount++
                continue
            }

            val newUid = target.fullUid.uppercase(Locale.US)
            repository.bleConnectionManager.disconnectAndAwait(oldUid)

            val dstThemeDir = File(appContext.filesDir, "theme/tag/$newUid")
            val (newThemePath, stdOldThemeDir) = copyThemeDirectoryIfPresent(
                appContext = appContext,
                oldEntity = oldEntity,
                oldUid = oldUid,
                dstThemeDir = dstThemeDir
            )

            // 事务内严格保持“先插入/更新新主键 → 迁移子表 → 最后删旧行”，避免 location_history 的 ON DELETE CASCADE 误删历史轨迹
            val itemResult = db.withTransaction {
                val currentOld = deviceDao.getByUid(oldUid) ?: return@withTransaction null
                val existingNew = deviceDao.getByUid(newUid)
                val mergedWithExisting = existingNew != null

                if (existingNew == null) {
                    val newEntity = currentOld.copy(
                        uid = newUid,
                        serialNumber = newUid,
                        macAddress = currentOld.macAddress.ifBlank { target.resolvedMac },
                        themePath = newThemePath
                    )
                    deviceDao.insert(newEntity)
                } else {
                    val merged = existingNew.copy(
                        serialNumber = newUid,
                        aesKey = existingNew.aesKey ?: currentOld.aesKey,
                        findmySeed = existingNew.findmySeed ?: currentOld.findmySeed,
                        macAddress = existingNew.macAddress.ifBlank {
                            currentOld.macAddress.ifBlank { target.resolvedMac }
                        },
                        themePath = existingNew.themePath.ifBlank { newThemePath },
                        fixedKeysJson = existingNew.fixedKeysJson.ifBlank { currentOld.fixedKeysJson },
                        fixedKeyCount = existingNew.fixedKeyCount ?: currentOld.fixedKeyCount,
                        firmwareVersion = existingNew.firmwareVersion.ifBlank { currentOld.firmwareVersion },
                        firmwarePlatform = existingNew.firmwarePlatform.ifBlank { currentOld.firmwarePlatform },
                        hardwareVersion = existingNew.hardwareVersion.ifBlank { currentOld.hardwareVersion },
                        manufacturer = existingNew.manufacturer.ifBlank { currentOld.manufacturer },
                        productName = existingNew.productName.ifBlank { currentOld.productName },
                        productModel = existingNew.productModel.ifBlank { currentOld.productModel },
                        coreVersion = existingNew.coreVersion.ifBlank { currentOld.coreVersion }
                    )
                    deviceDao.update(merged)
                }

                checkNotNull(deviceDao.getByUid(newUid)) {
                    "Failed to persist new 12-char DeviceEntity for $newUid"
                }

                val locMoved = locationDao.migrateDeviceUid(oldUid, newUid)
                locationDao.deleteByDeviceUid(oldUid)

                val oldNotifs = notificationDao.getByDeviceUid(oldUid)
                for (n in oldNotifs) {
                    notificationDao.updateMigratedDeviceUid(
                        id = n.id,
                        newUid = newUid,
                        newActionRoute = rewriteNotificationRoute(n.actionRoute, oldUid, newUid),
                        newSender = rewriteNotificationSender(n.sender, oldUid, newUid)
                    )
                }

                deviceDao.deleteByUid(oldUid)

                MigrationItemResult(
                    oldUid = oldUid,
                    newUid = newUid,
                    customName = currentOld.customName.ifBlank { "YuiTag_$oldUid" },
                    locationsMigrated = locMoved,
                    notificationsMigrated = oldNotifs.size,
                    mergedWithExisting = mergedWithExisting
                )
            }

            if (itemResult != null) {
                if (stdOldThemeDir.exists() &&
                    runCatching { stdOldThemeDir.canonicalPath != dstThemeDir.canonicalPath }.getOrDefault(false)
                ) {
                    runCatching { stdOldThemeDir.deleteRecursively() }
                }
                migrateNotificationPrefs(appContext, oldUid, newUid)
                cleanupIgnoredUid(appContext, oldUid)
                repository.onLegacyUidMigrated(oldUid, newUid)
                migratedResults.add(itemResult)
                FileLog.i(
                    TAG,
                    "设备 UID 升级完成: $oldUid -> $newUid (位置=${itemResult.locationsMigrated}, 通知=${itemResult.notificationsMigrated}, 合并=${itemResult.mergedWithExisting})"
                )
            }
        }

        if (migratedResults.isNotEmpty()) {
            SeparationAlertService.syncServiceState(appContext)
        }

        MigrationSummary(
            migratedItems = migratedResults,
            skippedUnresolvedCount = skippedCount
        )
    }

    private fun copyThemeDirectoryIfPresent(
        appContext: Context,
        oldEntity: DeviceEntity,
        oldUid: String,
        dstThemeDir: File
    ): Pair<String, File> {
        val stdOldThemeDir = File(appContext.filesDir, "theme/tag/$oldUid")
        val customOldDir = oldEntity.themePath.takeIf { it.isNotBlank() }?.let { File(it) }
        val srcThemeDir = when {
            stdOldThemeDir.exists() && stdOldThemeDir.isDirectory -> stdOldThemeDir
            customOldDir != null && customOldDir.exists() && customOldDir.isDirectory -> customOldDir
            else -> null
        }

        var copiedTheme = false
        if (srcThemeDir != null &&
            runCatching { srcThemeDir.canonicalPath != dstThemeDir.canonicalPath }.getOrDefault(false)
        ) {
            if (!dstThemeDir.exists()) dstThemeDir.mkdirs()
            srcThemeDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val destFile = File(dstThemeDir, file.name)
                    if (!destFile.exists()) {
                        try {
                            file.copyTo(destFile, overwrite = false)
                        } catch (e: Exception) {
                            FileLog.w(TAG, "复制主题文件 ${file.name} 失败: ${e.message}")
                        }
                    }
                }
            }
            copiedTheme = dstThemeDir.listFiles()?.isNotEmpty() == true
        }

        val newThemePath = when {
            oldEntity.themePath.isNotBlank() && dstThemeDir.exists() -> dstThemeDir.absolutePath
            copiedTheme -> dstThemeDir.absolutePath
            else -> ""
        }
        return newThemePath to stdOldThemeDir
    }

    private fun migrateNotificationPrefs(appContext: Context, oldUid: String, newUid: String) {
        val notifPrefs = appContext.getSharedPreferences("yuitag_notifications", Context.MODE_PRIVATE)
        val editor = notifPrefs.edit()
        var changed = false
        for (prefix in listOf("health_state_record_", "battery_alert_state_")) {
            val oldKey = "$prefix$oldUid"
            val newKey = "$prefix$newUid"
            val oldVal = notifPrefs.getString(oldKey, null)
            if (oldVal != null) {
                if (!notifPrefs.contains(newKey)) {
                    editor.putString(newKey, oldVal)
                }
                editor.remove(oldKey)
                changed = true
            }
        }
        if (changed) editor.apply()
    }

    private fun cleanupIgnoredUid(appContext: Context, oldUid: String) {
        val settingsPrefs = appContext.getSharedPreferences("yuitag_settings", Context.MODE_PRIVATE)
        val ignored = settingsPrefs.getStringSet("ignored_unbound_uids", null)
        if (ignored != null && ignored.contains(oldUid)) {
            val updated = ignored.toMutableSet().apply { remove(oldUid) }
            settingsPrefs.edit().putStringSet("ignored_unbound_uids", updated).apply()
        }
    }
}
