package com.reiyy.yuitag.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.BluetoothSearching
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Upgrade
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.reiyy.yuitag.ble.BleScanner
import com.reiyy.yuitag.ble.FileLog
import com.reiyy.yuitag.ble.YuiTagProtocol
import com.reiyy.yuitag.data.DeviceRepository
import com.reiyy.yuitag.data.LegacyUidMigrationTool
import com.reiyy.yuitag.data.local.DeviceType
import com.reiyy.yuitag.ui.components.DeviceTypeIcon
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * [临时迁移工具 - 后续版本可整体移除]
 * 旧版 4 位短 UID 数据升级为 V2 12 位完整 UID 的独立工具界面。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LegacyUidMigrationScreen(
    repository: DeviceRepository,
    isStartupIntercept: Boolean,
    onFinish: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var isLoading by remember { mutableStateOf(true) }
    var items by remember { mutableStateOf<List<LegacyUidMigrationTool.LegacyDeviceItem>>(emptyList()) }
    var resolvedMap by remember { mutableStateOf<Map<String, LegacyUidMigrationTool.ResolvedTarget>>(emptyMap()) }
    var isScanning by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var isMigrating by remember { mutableStateOf(false) }
    var migrationError by remember { mutableStateOf<String?>(null) }
    var lastSummary by remember { mutableStateOf<LegacyUidMigrationTool.MigrationSummary?>(null) }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        isScanning = false
    }

    suspend fun reloadItems() {
        val loaded = LegacyUidMigrationTool.inspectLegacyDevices(context)
        items = loaded
        val updatedMap = mutableMapOf<String, LegacyUidMigrationTool.ResolvedTarget>()
        for (item in loaded) {
            val uid = item.entity.uid
            val offlineUid = item.fullUid
            if (offlineUid != null) {
                updatedMap[uid] = LegacyUidMigrationTool.ResolvedTarget(
                    fullUid = offlineUid,
                    source = item.source,
                    resolvedMac = item.resolvedMac
                )
            } else {
                val prev = resolvedMap[uid]
                if (prev != null) {
                    updatedMap[uid] = prev
                }
            }
        }
        resolvedMap = updatedMap
    }

    LaunchedEffect(Unit) {
        try {
            reloadItems()
        } catch (e: Exception) {
            FileLog.e("LegacyUidMigration", "加载旧版 UID 设备列表失败: ${e.message}", e)
            migrationError = "加载设备列表失败: ${e.message}"
        } finally {
            isLoading = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            scanJob?.cancel()
        }
    }

    fun startScanFallback() {
        if (isScanning || isMigrating) return
        scanError = null
        isScanning = true
        scanJob = scope.launch {
            try {
                val scanner = BleScanner(context)
                scanner.scanResults(filters = YuiTagProtocol.createAnyYuiTagScanFilters())
                    .catch { e ->
                        scanError = e.message ?: "蓝牙扫描失败"
                        isScanning = false
                    }
                    .collect { result ->
                        val extracted = LegacyUidMigrationTool.extractFullUidFromScan(result) ?: return@collect
                        val (candidateUid, candidateMac) = extracted
                        if (resolvedMap.values.any { it.fullUid.equals(candidateUid, ignoreCase = true) }) {
                            return@collect
                        }
                        val unresolved = items.filter { resolvedMap[it.entity.uid] == null }
                        val match = unresolved.firstOrNull {
                            LegacyUidMigrationTool.prefixMatches(it.entity.uid, candidateUid)
                        } ?: return@collect

                        resolvedMap = resolvedMap + (
                            match.entity.uid to LegacyUidMigrationTool.ResolvedTarget(
                                fullUid = candidateUid,
                                source = LegacyUidMigrationTool.ResolveSource.BLE_SCAN,
                                resolvedMac = candidateMac
                            )
                        )
                        repository.saveBluetoothDevice(candidateUid, result.device)

                        val remainingUnresolved = items.any { resolvedMap[it.entity.uid] == null }
                        if (!remainingUnresolved) {
                            stopScan()
                        }
                    }
            } catch (e: Exception) {
                scanError = e.message ?: "无法启动蓝牙扫描"
                isScanning = false
            }
        }
    }

    val unresolvedItems = items.filter { resolvedMap[it.entity.uid] == null }
    val resolvableCount = items.count { resolvedMap[it.entity.uid] != null }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("旧版短 UID 数据升级") },
                navigationIcon = {
                    if (!isStartupIntercept) {
                        IconButton(
                            onClick = {
                                if (!isMigrating) {
                                    stopScan()
                                    onFinish()
                                }
                            },
                            enabled = !isMigrating
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                )
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "V2 通信协议已将设备标识从 4 位短 UID 升级为 12 位完整 UID。一键升级将同步迁移设备密钥、历史位置轨迹、通知记录与自定义主题，不会丢失任何历史数据。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            lastSummary?.let { summary ->
                if (summary.migratedItems.isNotEmpty()) {
                    val totalLoc = summary.migratedItems.sumOf { it.locationsMigrated }
                    val totalNotif = summary.migratedItems.sumOf { it.notificationsMigrated }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "已成功升级 ${summary.migratedItems.size} 台设备",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "同步迁移历史位置 $totalLoc 条、通知记录 $totalNotif 条" +
                                        if (summary.skippedUnresolvedCount > 0) "；另有 ${summary.skippedUnresolvedCount} 台待扫描补全" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }
                }
            }

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else if (items.isEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(44.dp)
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = if (lastSummary != null) "全部旧版 UID 已升级完成" else "未检测到旧版短 UID 记录",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "当前数据库中的所有设备均已使用 V2 12 位完整 UID。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items.forEach { item ->
                    val entity = item.entity
                    val resolved = resolvedMap[entity.uid]
                    val sourceText = when (resolved?.source) {
                        LegacyUidMigrationTool.ResolveSource.SERIAL_NUMBER -> "已就绪（由本地序列号提取）"
                        LegacyUidMigrationTool.ResolveSource.MAC_DERIVED -> "已就绪（由本地 MAC 离线推算）"
                        LegacyUidMigrationTool.ResolveSource.BLE_SCAN -> "已就绪（由蓝牙广播扫描补全）"
                        else -> "缺少序列号与 MAC，请将设备置于附近并扫描补全"
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                modifier = Modifier.size(40.dp),
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    DeviceTypeIcon(
                                        deviceType = DeviceType.fromLabel(entity.deviceType),
                                        customIcon = entity.customIcon,
                                        size = 22.dp,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entity.customName.ifBlank {
                                        entity.deviceName.ifBlank { "YuiTag_${entity.uid}" }
                                    },
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "${entity.uid.uppercase()}  →  ${resolved?.fullUid ?: "待扫描补全"}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (resolved != null) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    }
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = sourceText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (resolved != null) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    }
                                )
                            }
                        }
                    }
                }

                if (unresolvedItems.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            if (isScanning) stopScan() else startScanFallback()
                        },
                        enabled = !isMigrating,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isScanning) {
                            Icon(
                                imageVector = Icons.Outlined.Stop,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("正在扫描附近设备 (${unresolvedItems.size} 台待补全) · 点击停止")
                        } else {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.BluetoothSearching,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("扫描附近设备补全剩余 ${unresolvedItems.size} 台")
                        }
                    }
                }
            }

            if (scanError != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = scanError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            if (migrationError != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = migrationError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            if (!isLoading) {
                if (items.isEmpty()) {
                    Button(
                        onClick = {
                            stopScan()
                            onFinish()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isStartupIntercept) "进入应用" else "完成并返回")
                    }
                } else {
                    Button(
                        onClick = {
                            stopScan()
                            migrationError = null
                            isMigrating = true
                            scope.launch {
                                try {
                                    val summary = LegacyUidMigrationTool.migrateDevices(
                                        context = context,
                                        repository = repository,
                                        targets = resolvedMap
                                    )
                                    lastSummary = summary
                                    reloadItems()
                                    if (summary.migratedItems.isNotEmpty()) {
                                        Toast.makeText(
                                            context,
                                            "成功升级 ${summary.migratedItems.size} 台设备的完整 UID",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                } catch (e: Exception) {
                                    FileLog.e("LegacyUidMigration", "迁移失败: ${e.message}", e)
                                    migrationError = "升级失败: ${e.message}"
                                } finally {
                                    isMigrating = false
                                }
                            }
                        },
                        enabled = !isMigrating && resolvableCount > 0,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isMigrating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("正在升级数据...")
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.Upgrade,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("一键升级为完整 UID ($resolvableCount/${items.size} 台)")
                        }
                    }

                    if (isStartupIntercept && !isMigrating) {
                        TextButton(
                            onClick = {
                                stopScan()
                                onFinish()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("暂不转换，先进入应用")
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}
