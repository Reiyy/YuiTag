package com.reiyy.yuitag.ble

import com.reiyy.yuitag.ble.LegacyOtaTool.DetectedAdvProtocol
import com.reiyy.yuitag.ble.LegacyOtaTool.LegacyOtaProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * [临时迁移工具 - 后续版本可整体移除]
 * 旧版固件（V1 与初版 V2）兼容 OTA 授权帧构造、响应解析与广播识别单元测试。
 */
class LegacyOtaToolTest {

    private val testAesKey = ByteArray(16) { (it + 0x20).toByte() }

    private fun aesCtrDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(ciphertext)
    }

    @Test
    fun crc8_matchesFirmwarePolynomial0x07() {
        // [0x6F, 0xFF] 的 CRC-8 (poly=0x07, init=0x00)
        val cmdAction = byteArrayOf(YuiTagProtocol.CMD_OTA_AUTH, YuiTagProtocol.CMD_ACTION_EXEC)
        val crc = LegacyOtaTool.crc8(cmdAction)
        // 手算验证：0x6F -> poly 0x07 -> 再异或 0xFF -> 0x4E
        var expected = 0x00
        for (b in cmdAction) {
            expected = expected xor (b.toInt() and 0xFF)
            repeat(8) {
                expected = if ((expected and 0x80) != 0) ((expected shl 1) xor 0x07) and 0xFF else (expected shl 1) and 0xFF
            }
        }
        assertEquals(expected.toByte(), crc)
    }

    @Test
    fun buildV1OtaAuthFrame_encrypts3ByteCmdActionCrcWithZeroIv() {
        val frame = LegacyOtaTool.buildV1OtaAuthFrame(testAesKey)
        assertEquals(3, frame.size)

        val plain = aesCtrDecrypt(testAesKey, ByteArray(16), frame)
        assertEquals(YuiTagProtocol.CMD_OTA_AUTH, plain[0])
        assertEquals(YuiTagProtocol.CMD_ACTION_EXEC, plain[1])
        assertEquals(LegacyOtaTool.crc8(plain, 0, 2), plain[2])
    }

    @Test
    fun buildInitialV2OtaAuthFrame_encrypts7ByteHeaderAndCrcWithSeqSaltIv() {
        val seq = 0x17.toByte()
        val salt = byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte())
        val frame = LegacyOtaTool.buildInitialV2OtaAuthFrame(testAesKey, seq, salt)
        assertEquals(7, frame.size)
        assertEquals(seq, frame[0])
        assertArrayEquals(salt, frame.copyOfRange(1, 4))

        val iv = ByteArray(16)
        iv[0] = seq
        System.arraycopy(salt, 0, iv, 1, 3)
        val plain = aesCtrDecrypt(testAesKey, iv, frame.copyOfRange(4, 7))
        assertEquals(YuiTagProtocol.CMD_OTA_AUTH, plain[0])
        assertEquals(YuiTagProtocol.CMD_ACTION_EXEC, plain[1])
        assertEquals(LegacyOtaTool.crc8(plain, 0, 2), plain[2])
    }

    @Test
    fun buildV2HmacOtaAuthFrame_matchesPreConnNonceFirmwareLayout() {
        val seq = 0x01.toByte()
        val salt = byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte())
        val frame = LegacyOtaTool.buildV2HmacOtaAuthFrame(testAesKey, seq, salt)
        // [Seq(1)][Salt(3)][Cipher(2)][Tag(4)]
        assertEquals(10, frame.size)
        assertEquals(seq, frame[0])
        assertArrayEquals(salt, frame.copyOfRange(1, 4))

        // HMAC-SHA256(AESKey, Header||Cipher)[0..3]，不绑定 ConnNonce
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(testAesKey, "HmacSHA256"))
        mac.update(frame, 0, 6)
        assertArrayEquals(mac.doFinal().copyOf(4), frame.copyOfRange(6, 10))

        val iv = ByteArray(16)
        iv[0] = seq
        System.arraycopy(salt, 0, iv, 1, 3)
        val plain = aesCtrDecrypt(testAesKey, iv, frame.copyOfRange(4, 6))
        assertArrayEquals(byteArrayOf(YuiTagProtocol.CMD_OTA_AUTH, YuiTagProtocol.CMD_ACTION_EXEC), plain)

        assertEquals(
            YuiTagProtocol.STATUS_SUCCESS,
            LegacyOtaTool.parseLegacyAuthResponse(LegacyOtaProtocol.V2_HMAC, 1, byteArrayOf(0x01, 0x0A))
        )
        assertNull(LegacyOtaTool.parseLegacyAuthResponse(LegacyOtaProtocol.V2_HMAC, 1, byteArrayOf(0x02, 0x0A)))
    }

    @Test
    fun parseLegacyAuthResponse_distinguishesV1ZeroPrefixAndInitialV2SeqMatch() {
        // V1: 固定返回 [0x00, status]
        assertEquals(
            YuiTagProtocol.STATUS_SUCCESS,
            LegacyOtaTool.parseLegacyAuthResponse(LegacyOtaProtocol.V1, 1, byteArrayOf(0x00, 0x0A))
        )
        assertEquals(
            YuiTagProtocol.STATUS_AUTH_ERROR,
            LegacyOtaTool.parseLegacyAuthResponse(LegacyOtaProtocol.V1, 1, byteArrayOf(0x00, 0x0D))
        )
        assertNull(LegacyOtaTool.parseLegacyAuthResponse(LegacyOtaProtocol.V1, 1, byteArrayOf(0x0A)))

        // 初版 V2: 必须精确匹配 [expectedSeq, status]
        assertEquals(
            YuiTagProtocol.STATUS_SUCCESS,
            LegacyOtaTool.parseLegacyAuthResponse(LegacyOtaProtocol.V2_INITIAL, 5, byteArrayOf(0x05, 0x0A))
        )
        assertNull(
            LegacyOtaTool.parseLegacyAuthResponse(LegacyOtaProtocol.V2_INITIAL, 5, byteArrayOf(0x04, 0x0A))
        )
    }

    @Test
    fun detectProtocolFromManufacturerData_distinguishesV1_V2Initial_and_V2Latest() {
        // V1 已绑定 (3B): [0x01][ShortUID(2B)]
        val v1Bound = LegacyOtaTool.detectProtocolFromManufacturerData(
            byteArrayOf(0x01, 0xAB.toByte(), 0xCD.toByte())
        )
        assertNotNull(v1Bound)
        assertEquals(DetectedAdvProtocol.V1, v1Bound!!.protocol)
        assertEquals("ABCD", v1Bound.uidPrefix)
        assertEquals(true, v1Bound.isBound)

        // V1 未绑定 (4B): [0x01][ShortUID(2B)][0x00]
        val v1Unbound = LegacyOtaTool.detectProtocolFromManufacturerData(
            byteArrayOf(0x01, 0x12, 0x34, 0x00)
        )
        assertNotNull(v1Unbound)
        assertEquals(DetectedAdvProtocol.V1, v1Unbound!!.protocol)
        assertEquals("1234", v1Unbound.uidPrefix)
        assertEquals(false, v1Unbound.isBound)

        // 初版 V2 (4B): [0x02][ShortUID(2B)][Flags]
        val v2Initial = LegacyOtaTool.detectProtocolFromManufacturerData(
            byteArrayOf(0x02, 0xEF.toByte(), 0x01, 0x03)
        )
        assertNotNull(v2Initial)
        assertEquals(DetectedAdvProtocol.V2_INITIAL, v2Initial!!.protocol)
        assertEquals("EF01", v2Initial.uidPrefix)
        assertEquals(true, v2Initial.isBound)

        // 最新 V2 (9B): [0x02][FullUID(6B)][Flags][Batt]
        val v2Latest = LegacyOtaTool.detectProtocolFromManufacturerData(
            byteArrayOf(0x02, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte(), 0x01, 95)
        )
        assertNotNull(v2Latest)
        assertEquals(DetectedAdvProtocol.V2_LATEST, v2Latest!!.protocol)
        assertEquals("AABBCCDDEEFF", v2Latest.uidPrefix)
        assertEquals(true, v2Latest.isBound)
    }
}
