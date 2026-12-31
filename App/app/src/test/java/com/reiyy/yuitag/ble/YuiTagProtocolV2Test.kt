package com.reiyy.yuitag.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * V2 蓝牙协议帧加解密、HMAC-SHA256 认证、6B UID 广播与统一通知解析单元测试
 */
class YuiTagProtocolV2Test {

    private val testAesKey = ByteArray(16) { (it + 0x10).toByte() }
    private val testConnNonce = byteArrayOf(
        0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte()
    )

    private fun decryptAndVerifyV2Frame(
        frame: ByteArray,
        connNonce: ByteArray = testConnNonce,
        aesKey: ByteArray = testAesKey
    ): ByteArray {
        assertTrue(
            "V2 frame too short: ${frame.size}",
            frame.size >= YuiTagProtocol.V2_OVERHEAD_LEN + YuiTagProtocol.FRAME_PLAIN_MIN_LEN
        )
        val authLen = frame.size - YuiTagProtocol.V2_TAG_LEN
        val expectedTag = CryptoUtils.hmacSha256Tag4WithNonce(aesKey, connNonce, frame, 0, authLen)
        val actualTag = frame.copyOfRange(authLen, frame.size)
        assertArrayEquals("HMAC tag mismatch", expectedTag, actualTag)

        val iv = ByteArray(16)
        System.arraycopy(frame, 0, iv, 0, YuiTagProtocol.V2_HEADER_LEN)
        System.arraycopy(connNonce, 0, iv, YuiTagProtocol.V2_HEADER_LEN, YuiTagProtocol.V2_CONN_NONCE_LEN)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(frame, YuiTagProtocol.V2_HEADER_LEN, authLen - YuiTagProtocol.V2_HEADER_LEN)
    }

    @Test
    fun encryptFrameV2WithSalt_matchesFirmwareCCoreTestVector() {
        val seq = 0x5A.toByte()
        val salt = byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte())
        val payload = byteArrayOf(YuiTagProtocol.CMD_ID_RING, YuiTagProtocol.CMD_ACTION_ON)

        val frame = CryptoUtils.encryptFrameV2WithSalt(payload, testAesKey, seq, salt, testConnNonce)

        // 与固件 YuiTagCore 一致的跨端标准测试向量 (绑定 8B ConnNonce)
        val expectedWire = byteArrayOf(
            0x5A.toByte(), 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(),
            0xE9.toByte(), 0x1F.toByte(),
            0x99.toByte(), 0xBF.toByte(), 0x97.toByte(), 0x31.toByte()
        )
        assertArrayEquals(expectedWire, frame)
        assertArrayEquals(payload, decryptAndVerifyV2Frame(frame))
    }

    @Test
    fun encryptFrameV2_rejectsTamperedCiphertext() {
        val frame = CryptoUtils.buildOtaAuthFrame(testAesKey, 0x10.toByte(), testConnNonce)
        val tampered = frame.copyOf()
        tampered[4] = (tampered[4].toInt() xor 0x01).toByte()

        val authLen = tampered.size - YuiTagProtocol.V2_TAG_LEN
        val calcTag = CryptoUtils.hmacSha256Tag4WithNonce(testAesKey, testConnNonce, tampered, 0, authLen)
        val actualTag = tampered.copyOfRange(authLen, tampered.size)
        assertFalse(calcTag.contentEquals(actualTag))
    }

    @Test
    fun encryptFrameV2_crossConnectionReplayFailsWithDifferentConnNonce() {
        val frame = CryptoUtils.buildUnbindFrame(testAesKey, 0x01.toByte(), testConnNonce)
        val nextConnNonce = byteArrayOf(
            0x99.toByte(), 0x88.toByte(), 0x77, 0x66, 0x55, 0x44, 0x33, 0x22
        )

        val authLen = frame.size - YuiTagProtocol.V2_TAG_LEN
        val calcTag = CryptoUtils.hmacSha256Tag4WithNonce(testAesKey, nextConnNonce, frame, 0, authLen)
        val actualTag = frame.copyOfRange(authLen, frame.size)
        assertFalse(calcTag.contentEquals(actualTag))
    }

    @Test
    fun buildGetNonceAndParseResponse_validatesHandshakeEnvelope() {
        val req = CryptoUtils.buildGetNonceFrame()
        assertArrayEquals(byteArrayOf(0x00, YuiTagProtocol.CMD_GET_NONCE), req)

        val validResp = byteArrayOf(0x00, YuiTagProtocol.STATUS_SUCCESS.toByte()) + testConnNonce
        assertArrayEquals(testConnNonce, CryptoUtils.parseGetNonceResponse(validResp))

        assertNull(CryptoUtils.parseGetNonceResponse(null))
        assertNull(CryptoUtils.parseGetNonceResponse(byteArrayOf(0x00, YuiTagProtocol.STATUS_FAILED.toByte())))
        assertNull(CryptoUtils.parseGetNonceResponse(byteArrayOf(0x01, YuiTagProtocol.STATUS_SUCCESS.toByte()) + testConnNonce))
        assertNull(CryptoUtils.parseGetNonceResponse(byteArrayOf(0x00, YuiTagProtocol.STATUS_SUCCESS.toByte()) + testConnNonce.copyOf(7)))
    }

    @Test
    fun buildBindVerifyAndOtaAndBatteryFrames_useV2Overhead() {
        val verify = CryptoUtils.buildBindVerifyFrame(testAesKey, 0x01, testConnNonce)
        assertEquals(10, verify.size)
        assertArrayEquals(
            byteArrayOf(YuiTagProtocol.CMD_BIND_VERIFY, YuiTagProtocol.CMD_ACTION_EXEC),
            decryptAndVerifyV2Frame(verify)
        )

        val ota = CryptoUtils.buildOtaAuthFrame(testAesKey, 0x7E, testConnNonce)
        assertEquals(10, ota.size)
        assertArrayEquals(
            byteArrayOf(YuiTagProtocol.CMD_OTA_AUTH, YuiTagProtocol.CMD_ACTION_EXEC),
            decryptAndVerifyV2Frame(ota)
        )

        val batt = CryptoUtils.buildBatteryRequestFrame(testAesKey, 0x12, testConnNonce)
        assertEquals(10, batt.size)
        assertArrayEquals(
            byteArrayOf(YuiTagProtocol.CMD_BATTERY, YuiTagProtocol.CMD_ACTION_ON),
            decryptAndVerifyV2Frame(batt)
        )
    }

    @Test
    fun buildFindMyTimeSyncFrame_encodesFiveBytePlaintext() {
        val ts = 1767229200L
        val frame = CryptoUtils.buildFindMyTimeSyncFrame(ts, testAesKey, 0x20, testConnNonce)
        assertEquals(13, frame.size)
        val dec = decryptAndVerifyV2Frame(frame)
        assertEquals(5, dec.size)
        assertEquals(YuiTagProtocol.CMD_FINDMY_TIME_SYNC, dec[0])
        val decodedTs = ((dec[1].toLong() and 0xFF) or
            ((dec[2].toLong() and 0xFF) shl 8) or
            ((dec[3].toLong() and 0xFF) shl 16) or
            ((dec[4].toLong() and 0xFF) shl 24))
        assertEquals(ts, decodedTs)
    }

    @Test
    fun buildKeysSyncBatchDataFrame_singleKeyUses40ByteFormat() {
        val seq = 0x03.toByte()
        val key0 = ByteArray(28) { (it + 1).toByte() }
        val frame = CryptoUtils.buildKeysSyncBatchDataFrame(
            startIndex = 5,
            pubKeysX = listOf(key0),
            aesKey = testAesKey,
            seq = seq,
            connNonce = testConnNonce
        )

        // 4B 帧头 + 4B 子指令 + 28B 密钥 + 4B HMAC = 40B
        assertEquals(40, frame.size)
        assertEquals(seq, frame[0])

        val decrypted = decryptAndVerifyV2Frame(frame)
        assertEquals(32, decrypted.size)
        assertEquals(YuiTagProtocol.CMD_FINDMY_KEYS_SYNC, decrypted[0])
        assertEquals(YuiTagProtocol.SUB_OP_KEYS_DATA, decrypted[1])
        assertEquals(5.toByte(), decrypted[2])
        assertEquals(1.toByte(), decrypted[3])
        assertArrayEquals(key0, decrypted.copyOfRange(4, 32))
    }

    @Test
    fun buildKeysSyncBatchDataFrame_fourKeysFits128ByteMtuBudget() {
        val seq = 0x11.toByte()
        val keys = (0 until 4).map { idx ->
            ByteArray(28) { b -> ((idx shl 5) + b).toByte() }
        }
        val frame = CryptoUtils.buildKeysSyncBatchDataFrame(
            startIndex = 8,
            pubKeysX = keys,
            aesKey = testAesKey,
            seq = seq,
            connNonce = testConnNonce
        )

        // 4B 帧头 + (4 + 4*28) + 4B HMAC = 124B <= 128B (MTU 131 - 3)
        assertEquals(124, frame.size)
        assertTrue(frame.size <= 128)

        val decrypted = decryptAndVerifyV2Frame(frame)
        assertEquals(116, decrypted.size)
        assertEquals(YuiTagProtocol.CMD_FINDMY_KEYS_SYNC, decrypted[0])
        assertEquals(YuiTagProtocol.SUB_OP_KEYS_DATA, decrypted[1])
        assertEquals(8.toByte(), decrypted[2])
        assertEquals(4.toByte(), decrypted[3])
        for (i in 0 until 4) {
            val start = 4 + i * 28
            assertArrayEquals(keys[i], decrypted.copyOfRange(start, start + 28))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildKeysSyncBatchDataFrame_rejectsEmptyList() {
        CryptoUtils.buildKeysSyncBatchDataFrame(0, emptyList(), testAesKey, 0x01, testConnNonce)
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildKeysSyncBatchDataFrame_rejectsInvalidKeyLength() {
        CryptoUtils.buildKeysSyncBatchDataFrame(0, listOf(ByteArray(27)), testAesKey, 0x01, testConnNonce)
    }

    @Test
    fun buildBatchParamWriteFrame_encodesTlvItemsWithoutCrc() {
        val seq = 0x42.toByte()
        val items = listOf(
            YuiTagProtocol.CMD_INTERVAL_CONFIG to byteArrayOf(0xDC.toByte(), 0x05),
            YuiTagProtocol.CMD_TX_POWER_CONFIG to byteArrayOf(0x04)
        )
        val frame = CryptoUtils.buildBatchParamWriteFrame(items, testAesKey, seq, testConnNonce)

        val decrypted = decryptAndVerifyV2Frame(frame)
        // [0x70][0x54, 0x02, 0xDC, 0x05][0x58, 0x01, 0x04]
        assertEquals(8, decrypted.size)
        assertEquals(YuiTagProtocol.CMD_PARAM_BATCH_WRITE, decrypted[0])
        assertEquals(YuiTagProtocol.CMD_INTERVAL_CONFIG, decrypted[1])
        assertEquals(2.toByte(), decrypted[2])
        assertEquals(0xDC.toByte(), decrypted[3])
        assertEquals(0x05.toByte(), decrypted[4])
        assertEquals(YuiTagProtocol.CMD_TX_POWER_CONFIG, decrypted[5])
        assertEquals(1.toByte(), decrypted[6])
        assertEquals(0x04.toByte(), decrypted[7])
    }

    @Test
    fun parseManufacturerDataBytes_parsesFullUidFlagsAndInlineBattery() {
        val boundBytes = byteArrayOf(
            0x02,
            0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte(), 0xE5.toByte(), 0xF6.toByte(),
            0x07, // BOUND | HAS_ECDH | TIME_SYNCED
            87
        )
        val bound = YuiTagProtocol.parseManufacturerDataBytes(boundBytes)
        assertNotNull(bound)
        assertEquals(2, bound!!.version)
        assertEquals("A1B2C3D4E5F6", bound.uid)
        assertEquals("A1B2", bound.shortUid)
        assertTrue(bound.isBound)
        assertEquals(true, bound.hasEcdh)
        assertEquals(true, bound.timeSynced)
        assertEquals(87, bound.battery)

        val unboundBytes = byteArrayOf(
            0x02,
            0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte(),
            0x02,
            0xFF.toByte()
        )
        val unbound = YuiTagProtocol.parseManufacturerDataBytes(unboundBytes)
        assertNotNull(unbound)
        assertFalse(unbound!!.isBound)
        assertNull(unbound.battery)

        assertNull(YuiTagProtocol.parseManufacturerDataBytes(byteArrayOf(0x02, 0x11, 0x22, 0x00)))
        assertTrue(YuiTagProtocol.uidMatches("A1B2C3D4E5F6", "a1b2c3d4e5f6"))
        assertTrue(YuiTagProtocol.uidMatches("A1B2", "A1B2C3D4E5F6"))
        assertFalse(YuiTagProtocol.uidMatches("A1B2C3D4E5F6", "A1B2C3D4E5F7"))
    }

    @Test
    fun notificationParsers_handleUnifiedEnvelopeAndFindMyStatus() {
        assertTrue(YuiTagProtocol.isNotificationSuccess(byteArrayOf(0x12, 0x0A)))
        assertTrue(YuiTagProtocol.isNotificationSuccess(byteArrayOf(0x12, 0x0A, 87)))
        assertFalse(YuiTagProtocol.isNotificationSuccess(byteArrayOf(0x0A)))
        assertFalse(YuiTagProtocol.isNotificationSuccess(byteArrayOf(0x12, 0x0B)))

        assertEquals(0xAB, YuiTagProtocol.extractSeq(byteArrayOf(0xAB.toByte(), 0x0A)))
        assertEquals(-1, YuiTagProtocol.extractSeq(byteArrayOf(0x0A)))

        assertEquals(
            YuiTagProtocol.STATUS_AUTH_ERROR,
            YuiTagProtocol.extractStatus(byteArrayOf(0x05, 0x0D))
        )
        assertEquals(
            YuiTagProtocol.STATUS_UNKNOWN,
            YuiTagProtocol.extractStatus(byteArrayOf(0x0A))
        )
        assertArrayEquals(
            byteArrayOf(87),
            YuiTagProtocol.extractPayload(byteArrayOf(0x12, 0x0A, 87))
        )

        val ts = 1767229200L
        val period = 490897L
        val statusPacket = byteArrayOf(
            0x21,
            YuiTagProtocol.STATUS_SUCCESS.toByte(),
            0x01,
            (ts and 0xFF).toByte(),
            ((ts shr 8) and 0xFF).toByte(),
            ((ts shr 16) and 0xFF).toByte(),
            ((ts shr 24) and 0xFF).toByte(),
            (period and 0xFF).toByte(),
            ((period shr 8) and 0xFF).toByte(),
            ((period shr 16) and 0xFF).toByte(),
            ((period shr 24) and 0xFF).toByte()
        )
        val parsed = CryptoUtils.parseFindMyStatusResponse(statusPacket)
        assertNotNull(parsed)
        assertTrue(parsed!!.timeSynced)
        assertEquals(ts, parsed.currentTime)
        assertEquals(period, parsed.currentPeriod)

        assertNull(CryptoUtils.parseFindMyStatusResponse(byteArrayOf(0x21, YuiTagProtocol.STATUS_FAILED.toByte())))
    }
}
