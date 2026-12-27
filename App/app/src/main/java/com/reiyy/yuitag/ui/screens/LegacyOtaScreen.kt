package com.reiyy.yuitag.ui.screens

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Radar
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.reiyy.yuitag.ble.LegacyOtaTool
import com.reiyy.yuitag.ble.LegacyOtaTool.DetectedAdvProtocol
import com.reiyy.yuitag.ble.LegacyOtaTool.LegacyOtaProgress
import com.reiyy.yuitag.ble.LegacyOtaTool.LegacyOtaProtocol
import com.reiyy.yuitag.ble.YuiTagProtocol
import com.reiyy.yuitag.data.DeviceRepository
import com.reiyy.yuitag.data.local.DeviceEntity
import com.reiyy.yuitag.data.local.DeviceType
import com.reiyy.yuitag.ui.components.DeviceTypeIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * [临时迁移工具 - 后续版本可整体移除]
 * 旧版固件（V1 / 初版 V2 / 无 ConnNonce 的 V2 正式版）独立兼容 OTA 升级页面：
 * 支持手动选择目标 Tag 与认证协议，并支持蓝牙扫描自动识别当前固件协议版本。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LegacyOtaScreen(
    repository: DeviceRepository,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val boundDevices by repository.boundDevicesFlow.collectAsState(initial = emptyList())

    var selectedUid by remember { mutableStateOf<String?>(null) }
    var selectedProtocol by remember { mutableStateOf(LegacyOtaProtocol.V2_HMAC) }
    var userManuallyPickedProtocol by remember { mutableStateOf(false) }
    var manualPlatform by remember { mutableStateOf(YuiTagProtocol.OtaPlatform.SSV5) }

    var detectedByUid by remember { mutableStateOf<Map<String, DetectedAdvProtocol>>(emptyMap()) }
    var scannedBtByUid by remember { mutableStateOf<Map<String, BluetoothDevice>>(emptyMap()) }
    var isScanning by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var scanJob by remember { mutableStateOf<Job?>(null) }

    var selectedFileUri by remember { mutableStateOf<Uri?>(null) }
    var selectedFileName by remember { mutableStateOf<String?>(null) }

    var isTransferring by remember { mutableStateOf(false) }
    var otaJob by remember { mutableStateOf<Job?>(null) }
    var otaProgress by remember { mutableStateOf(LegacyOtaProgress(status = "")) }
    var otaCompletedMessage by remember { mutableStateOf<String?>(null) }
    var otaError by remember { mutableStateOf<String?>(null) }
    var showAbortConfirm by remember { mutableStateOf(false) }

    fun isDeviceOtaCapable(entity: DeviceEntity): Boolean {
        val isSparks = YuiTagProtocol.isSparks(
            name = entity.deviceName.ifBlank { entity.broadcastName },
            platform = entity.firmwarePlatform,
            model = entity.productModel,
            hasFixedKeys = entity.fixedKeysJson.isNotEmpty()
        )
        return YuiTagProtocol.supportsOta(entity.productModel) && !isSparks
    }

    fun selectTargetDevice(entity: DeviceEntity) {
        selectedUid = entity.uid
        userManuallyPickedProtocol = false
        otaError = null
        otaCompletedMessage = null
        selectedProtocol = when (detectedByUid[entity.uid]) {
            DetectedAdvProtocol.V1 -> LegacyOtaProtocol.V1
            DetectedAdvProtocol.V2_INITIAL -> LegacyOtaProtocol.V2_INITIAL
            DetectedAdvProtocol.V2_LATEST -> LegacyOtaProtocol.V2_HMAC
            else -> if (entity.protocolVersion == 1) LegacyOtaProtocol.V1 else LegacyOtaProtocol.V2_HMAC
        }
    }

    // 首次进入自动选中第一台支持 OTA 的已绑定设备
    LaunchedEffect(boundDevices) {
        if (selectedUid == null && boundDevices.isNotEmpty()) {
            val defaultTarget = boundDevices.firstOrNull { isDeviceOtaCapable(it) } ?: boundDevices.first()
            selectTargetDevice(defaultTarget)
        } else if (selectedUid != null && boundDevices.none { it.uid == selectedUid }) {
            selectedUid = null
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        isScanning = false
    }

    DisposableEffect(Unit) {
        onDispose {
            scanJob?.cancel()
            otaJob?.cancel()
        }
    }

    fun startAutoDetectScan() {
        if (isScanning || isTransferring) return
        scanError = null
        isScanning = true
        scanJob = scope.launch {
            try {
                LegacyOtaTool.scanLegacyDevices(context)
                    .catch { e ->
                        scanError = e.message ?: "蓝牙扫描失败"
                        isScanning = false
                    }
                    .collect { hit ->
                        val macMatched = boundDevices.filter {
                            it.macAddress.isNotBlank() &&
                                it.macAddress.equals(hit.macAddress, ignoreCase = true)
                        }
                        val matchedEntities = if (macMatched.isNotEmpty()) {
                            macMatched
                        } else if (hit.detection.uidPrefix.isNotEmpty()) {
                            val uidMatched = boundDevices.filter {
                                YuiTagProtocol.uidMatches(hit.detection.uidPrefix, it.uid)
                            }
                            if (uidMatched.size == 1) uidMatched else emptyList()
                        } else {
                            emptyList()
                        }

                        if (matchedEntities.isEmpty()) return@collect

                        val nextDetected = detectedByUid.toMutableMap()
                        val nextBt = scannedBtByUid.toMutableMap()
                        for (entity in matchedEntities) {
                            nextDetected[entity.uid] = hit.detection.protocol
                            nextBt[entity.uid] = hit.device
                            repository.saveBluetoothDevice(entity.uid, hit.device)
                            if (matchedEntities.size == 1 && hit.macAddress.isNotBlank()) {
                                repository.saveMacAddress(entity.uid, hit.macAddress)
                            }
                            if (entity.uid == selectedUid && !userManuallyPickedProtocol) {
                                when (hit.detection.protocol) {
                                    DetectedAdvProtocol.V1 -> selectedProtocol = LegacyOtaProtocol.V1
                                    DetectedAdvProtocol.V2_INITIAL -> selectedProtocol = LegacyOtaProtocol.V2_INITIAL
                                    DetectedAdvProtocol.V2_LATEST -> selectedProtocol = LegacyOtaProtocol.V2_HMAC
                                    else -> {}
                                }
                            }
                        }
                        detectedByUid = nextDetected
                        scannedBtByUid = nextBt
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                scanError = e.message ?: "无法启动蓝牙扫描"
                isScanning = false
            }
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            selectedFileUri = uri
            selectedFileName = resolveDisplayFileName(context, uri)
            otaError = null
        }
    }

    val requestExit = {
        if (isTransferring) {
            showAbortConfirm = true
        } else {
            stopScan()
            onBack()
        }
    }
    BackHandler(enabled = isTransferring) { showAbortConfirm = true }

    if (showAbortConfirm) {
        AlertDialog(
            onDismissRequest = { showAbortConfirm = false },
            title = { Text("中断固件更新？") },
            text = { Text("固件正在传输中，退出将中断更新，可能导致设备停留在升级模式。确定退出吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAbortConfirm = false
                        otaJob?.cancel()
                        stopScan()
                        onBack()
                    }
                ) {
                    Text("退出", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAbortConfirm = false }) {
                    Text("继续更新")
                }
            }
        )
    }

    val selectedDevice = boundDevices.firstOrNull { it.uid == selectedUid }
    val selectedOtaSupported = selectedDevice?.let { isDeviceOtaCapable(it) } ?: false
    val dbPlatform = selectedDevice?.let { YuiTagProtocol.otaPlatformOf(it.firmwarePlatform) }
        ?: YuiTagProtocol.OtaPlatform.UNKNOWN
    val effectivePlatform = if (dbPlatform != YuiTagProtocol.OtaPlatform.UNKNOWN) dbPlatform else manualPlatform
    val selectedDetectedProto = selectedDevice?.let { detectedByUid[it.uid] }
    val resolvedBtDevice = selectedDevice?.let {
        scannedBtByUid[it.uid] ?: repository.getBluetoothDevice(it.uid)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("旧版固件兼容 OTA 升级") },
                navigationIcon = {
                    IconButton(onClick = requestExit) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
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
                        text = "本工具用于将运行 V1、初版 V2 或未加入连接防重放的 V2 正式版固件的 Starlight 设备直接升级到最新固件，保留原有绑定关系与密钥。支持扫描自动识别协议版本，也可在下方手动指定设备与协议。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            OutlinedButton(
                onClick = { if (isScanning) stopScan() else startAutoDetectScan() },
                enabled = !isTransferring && boundDevices.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = if (isScanning) Icons.Outlined.Stop else Icons.Outlined.Radar,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (isScanning) {
                        "正在扫描识别旧版固件（已匹配 ${detectedByUid.size} 台）· 点击停止"
                    } else {
                        "扫描附近设备并自动识别协议版本"
                    }
                )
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

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                    Text(
                        text = "1. 选择目标 Tag",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(8.dp))

                    if (boundDevices.isEmpty()) {
                        Text(
                            text = "当前没有已绑定的设备记录，请先绑定设备或导入备份。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        boundDevices.forEachIndexed { index, entity ->
                            val isSelected = entity.uid == selectedUid
                            val otaCapable = isDeviceOtaCapable(entity)
                            val detected = detectedByUid[entity.uid]
                            val platformLabel = when (YuiTagProtocol.otaPlatformOf(entity.firmwarePlatform)) {
                                YuiTagProtocol.OtaPlatform.SSV5 -> "BG22 (SSv5)"
                                YuiTagProtocol.OtaPlatform.NCS -> "nRF52832 (NCS)"
                                YuiTagProtocol.OtaPlatform.UNKNOWN -> "未知平台"
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = !isTransferring) {
                                        selectTargetDevice(entity)
                                    }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = if (!isTransferring) {
                                        { selectTargetDevice(entity) }
                                    } else null
                                )
                                Surface(
                                    modifier = Modifier.size(36.dp),
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.secondaryContainer
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        DeviceTypeIcon(
                                            deviceType = DeviceType.fromLabel(entity.deviceType),
                                            customIcon = entity.customIcon,
                                            size = 20.dp,
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entity.customName.ifBlank {
                                            entity.deviceName.ifBlank { "YuiTag_${entity.uid.take(4)}" }
                                        },
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "UID: ${entity.uid}  ·  $platformLabel" +
                                            if (entity.firmwareVersion.isNotBlank()) "  ·  ${entity.firmwareVersion}" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (!otaCapable) {
                                        Text(
                                            text = "Sparks 设备不支持无线 OTA，请使用烧录器线刷",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    } else if (detected != null) {
                                        Text(
                                            text = "自动识别：${detected.label}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (detected == DetectedAdvProtocol.BOOTLOADER_OTA) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.primary
                                            },
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            }
                            if (index < boundDevices.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 2.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                )
                            }
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "2. 选择兼容 OTA 协议",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (selectedDetectedProto == DetectedAdvProtocol.V1 ||
                            selectedDetectedProto == DetectedAdvProtocol.V2_INITIAL
                        ) {
                            Text(
                                text = "已自动识别",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))

                    if (selectedDetectedProto == DetectedAdvProtocol.V2_LATEST) {
                        Text(
                            text = "提示：V2 正式版与最新固件的广播格式相同，无法通过扫描区分，已默认选择「V2 正式版协议」。若设备已是最新固件（授权会报认证失败），请前往设备详情页正常更新。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }

                    LegacyOtaProtocol.entries.forEach { proto ->
                        val isProtoSelected = selectedProtocol == proto
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(
                                    selected = isProtoSelected,
                                    enabled = !isTransferring,
                                    onClick = {
                                        selectedProtocol = proto
                                        userManuallyPickedProtocol = true
                                    },
                                    role = Role.RadioButton
                                )
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isProtoSelected,
                                onClick = null,
                                enabled = !isTransferring
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = proto.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = proto.desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // 仅当数据库缺失 firmwarePlatform 时允许手动指定硬件平台
                    if (selectedDevice != null && dbPlatform == YuiTagProtocol.OtaPlatform.UNKNOWN) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                        Text(
                            text = "未记录设备硬件平台，请手动指定：",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(
                                YuiTagProtocol.OtaPlatform.SSV5 to "BG22 (.gbl)",
                                YuiTagProtocol.OtaPlatform.NCS to "nRF52832 (.bin/.zip)"
                            ).forEach { (plat, label) ->
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .selectable(
                                            selected = manualPlatform == plat,
                                            enabled = !isTransferring,
                                            onClick = { manualPlatform = plat },
                                            role = Role.RadioButton
                                        )
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = manualPlatform == plat,
                                        onClick = null,
                                        enabled = !isTransferring
                                    )
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = if (effectivePlatform == YuiTagProtocol.OtaPlatform.NCS) {
                            "3. 选择最新固件文件 (.bin / .zip)"
                        } else {
                            "3. 选择最新固件文件 (.gbl)"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))

                    Text(
                        text = selectedFileName ?: "未选择文件",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (selectedFileUri != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Spacer(Modifier.height(10.dp))

                    OutlinedButton(
                        onClick = {
                            filePickerLauncher.launch(
                                arrayOf("application/octet-stream", "application/zip", "*/*")
                            )
                        },
                        enabled = !isTransferring
                    ) {
                        Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("选择固件文件")
                    }
                }
            }

            if (selectedDevice != null && selectedOtaSupported && resolvedBtDevice == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "本地未缓存该设备 MAC 地址，请先点击上方扫描按钮发现设备。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            if (isTransferring || otaProgress.progress > 0f) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(
                            text = "升级进度",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { otaProgress.progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = otaProgress.status.ifEmpty { "准备中..." },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "${(otaProgress.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }

            otaCompletedMessage?.let { msg ->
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
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            otaError?.let { err ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            Button(
                onClick = {
                    val target = selectedDevice ?: return@Button
                    val fileUri = selectedFileUri ?: return@Button
                    val btDevice = resolvedBtDevice ?: run {
                        otaError = "缺少设备蓝牙连接地址，请先点击扫描自动识别附近设备"
                        return@Button
                    }

                    stopScan()
                    otaError = null
                    otaCompletedMessage = null
                    otaProgress = LegacyOtaProgress(status = "正在启动兼容 OTA...")
                    isTransferring = true

                    otaJob = scope.launch {
                        try {
                            val result = if (effectivePlatform == YuiTagProtocol.OtaPlatform.NCS) {
                                LegacyOtaTool.runNcsLegacyOta(
                                    context = context,
                                    repository = repository,
                                    uid = target.uid,
                                    bleDevice = btDevice,
                                    aesKey = target.aesKey,
                                    protocol = selectedProtocol,
                                    uri = fileUri,
                                    onProgress = { otaProgress = it }
                                )
                            } else {
                                LegacyOtaTool.runBg22LegacyOta(
                                    context = context,
                                    repository = repository,
                                    uid = target.uid,
                                    bleDevice = btDevice,
                                    aesKey = target.aesKey,
                                    protocol = selectedProtocol,
                                    uri = fileUri,
                                    onProgress = { otaProgress = it }
                                )
                            }
                            result.onSuccess { msg ->
                                if (btDevice.address.isNotBlank()) {
                                    repository.saveMacAddress(target.uid, btDevice.address)
                                }
                                otaCompletedMessage = msg
                            }.onFailure { e ->
                                otaError = e.message ?: "兼容 OTA 升级失败"
                            }
                        } finally {
                            isTransferring = false
                        }
                    }
                },
                enabled = !isTransferring &&
                    selectedDevice != null &&
                    selectedOtaSupported &&
                    resolvedBtDevice != null &&
                    selectedFileUri != null,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isTransferring) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("兼容升级进行中...")
                } else {
                    Icon(
                        imageVector = Icons.Outlined.SystemUpdate,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("开始兼容 OTA 升级 (${selectedProtocol.label})")
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun resolveDisplayFileName(context: Context, uri: Uri): String {
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = c.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
    } catch (_: Exception) {
    }
    return uri.lastPathSegment ?: uri.path ?: "已选择文件"
}
