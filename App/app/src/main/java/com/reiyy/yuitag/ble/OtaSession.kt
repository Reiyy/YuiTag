package com.reiyy.yuitag.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

class OtaSession(
    val gatt: BluetoothGatt,
    private val otaControlChar: BluetoothGattCharacteristic?,
    private val otaDataChar: BluetoothGattCharacteristic?,
    val mtu: Int,
    val needAuth: Boolean = true
) {
    var onDisconnected: (() -> Unit)? = null
    private var writeDeferred: CompletableDeferred<Boolean>? = null

    suspend fun writeFirmware(data: ByteArray, useWriteNoResponse: Boolean = true): Boolean {
        val c = otaDataChar ?: return false
        val deferred = CompletableDeferred<Boolean>()
        writeDeferred = deferred
        val writeType = if (useWriteNoResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        try {
            val ok = gatt.writeCharacteristicCompat(c, data, writeType)
            if (!ok) {
                if (writeDeferred === deferred) writeDeferred = null
                return false
            }
        } catch (e: Exception) {
            if (writeDeferred === deferred) writeDeferred = null
            return false
        }
        return try {
            withTimeout(if (useWriteNoResponse) 5000L else 15000L) { deferred.await() }
        } catch (_: Exception) {
            false
        } finally {
            if (writeDeferred === deferred) writeDeferred = null
        }
    }

    suspend fun writeControl(opcode: Byte, timeoutMs: Long = 15000L): Boolean {
        val c = otaControlChar ?: return false
        val deferred = CompletableDeferred<Boolean>()
        writeDeferred = deferred
        try {
            val ok = gatt.writeCharacteristicCompat(
                c,
                byteArrayOf(opcode),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            if (!ok) {
                if (writeDeferred === deferred) writeDeferred = null
                return false
            }
        } catch (e: Exception) {
            if (writeDeferred === deferred) writeDeferred = null
            return false
        }
        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (_: Exception) {
            false
        } finally {
            if (writeDeferred === deferred) writeDeferred = null
        }
    }

    fun handleWriteComplete(status: Int) {
        val d = writeDeferred
        writeDeferred = null
        d?.complete(status == BluetoothGatt.GATT_SUCCESS)
    }

    fun disconnect() {
        try { gatt.disconnect() } catch (_: Exception) {}
        try { gatt.close() } catch (_: Exception) {}
        writeDeferred?.complete(false)
    }
}
