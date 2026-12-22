package com.reiyy.yuitag.data

import com.reiyy.yuitag.data.LegacyUidMigrationTool.ResolveSource
import com.reiyy.yuitag.data.local.DeviceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Locale

/**
 * [临时迁移工具 - 后续版本可整体移除]
 * 旧版 4 位短 UID 解析、离线密码学推导、校验与通知路由重写单元测试。
 */
class LegacyUidMigrationToolTest {

    @Test
    fun deriveFullUidFromMac_matchesFirmwareLittleEndianSha256SaltFormula() {
        val mac = "AA:BB:CC:DD:EE:FF"
        // 固件 platform_get_mac 返回小端 MAC 字节序 [FF, EE, DD, CC, BB, AA]，拼接 "0d000721" 后 SHA-256 取前 6 字节
        val expectedInput = byteArrayOf(
            0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte(), 0xCC.toByte(), 0xBB.toByte(), 0xAA.toByte(),
            '0'.code.toByte(), 'd'.code.toByte(), '0'.code.toByte(), '0'.code.toByte(),
            '0'.code.toByte(), '7'.code.toByte(), '2'.code.toByte(), '1'.code.toByte()
        )
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(expectedInput)
        val expectedUid = (0 until 6).joinToString("") { "%02X".format(Locale.US, expectedHash[it].toInt() and 0xFF) }

        val actualUid = LegacyUidMigrationTool.deriveFullUidFromMac(" aa:bb:cc:dd:ee:ff ")
        assertEquals(expectedUid, actualUid)
        assertEquals(expectedUid, LegacyUidMigrationTool.deriveFullUidFromMac(mac))

        assertNull(LegacyUidMigrationTool.deriveFullUidFromMac(""))
        assertNull(LegacyUidMigrationTool.deriveFullUidFromMac("AA:BB:CC"))
        assertNull(LegacyUidMigrationTool.deriveFullUidFromMac("GG:BB:CC:DD:EE:FF"))
        assertNull(LegacyUidMigrationTool.deriveFullUidFromMac("AABBCCDDEEFF"))
    }

    @Test
    fun resolveOfflineFullUid_prefersSerialNumber_fallsBackToMac_andRejectsMismatchedPrefix() {
        val mac = "AA:BB:CC:DD:EE:FF"
        val derivedFromMac = LegacyUidMigrationTool.deriveFullUidFromMac(mac)!!
        val shortUid = derivedFromMac.take(4)

        // 1. 优先采用符合前缀校验的 12 位 serialNumber
        val withSerial = DeviceEntity(
            uid = shortUid,
            serialNumber = "${shortUid.lowercase(Locale.US)}11223344",
            customName = "钥匙扣",
            macAddress = mac
        )
        val res1 = LegacyUidMigrationTool.resolveOfflineFullUid(withSerial)
        assertEquals("${shortUid}11223344", res1.fullUid)
        assertEquals(ResolveSource.SERIAL_NUMBER, res1.source)

        // 2. 无 serialNumber 时回退由 MAC 离线推导
        val withMacOnly = DeviceEntity(
            uid = shortUid,
            serialNumber = "",
            customName = "钥匙扣",
            macAddress = mac
        )
        val res2 = LegacyUidMigrationTool.resolveOfflineFullUid(withMacOnly)
        assertEquals(derivedFromMac, res2.fullUid)
        assertEquals(ResolveSource.MAC_DERIVED, res2.source)

        // 3. 若前缀不匹配（即使 serial/mac 非空），拒绝错误匹配并返回 UNRESOLVED
        val nonMatchingPrefix = if (shortUid == "0000") "FFFF" else "0000"
        val mismatched = DeviceEntity(
            uid = nonMatchingPrefix,
            serialNumber = "${shortUid}11223344",
            customName = "冲突设备",
            macAddress = mac
        )
        val res3 = LegacyUidMigrationTool.resolveOfflineFullUid(mismatched)
        assertNull(res3.fullUid)
        assertEquals(ResolveSource.UNRESOLVED, res3.source)

        // 4. serialNumber 与 macAddress 均缺失
        val emptyMetadata = DeviceEntity(
            uid = "A1B2",
            serialNumber = "",
            customName = "孤立设备",
            macAddress = ""
        )
        val res4 = LegacyUidMigrationTool.resolveOfflineFullUid(emptyMetadata)
        assertNull(res4.fullUid)
        assertEquals(ResolveSource.UNRESOLVED, res4.source)
    }

    @Test
    fun isLegacyUid_and_isValidFullUid() {
        assertTrue(LegacyUidMigrationTool.isLegacyUid("A1B2"))
        assertFalse(LegacyUidMigrationTool.isValidFullUid("A1B2"))

        assertFalse(LegacyUidMigrationTool.isLegacyUid("A1B2C3D4E5F6"))
        assertTrue(LegacyUidMigrationTool.isValidFullUid("A1B2C3D4E5F6"))
        assertTrue(LegacyUidMigrationTool.isValidFullUid("a1b2c3d4e5f6"))

        assertFalse(LegacyUidMigrationTool.isLegacyUid(""))
        assertFalse(LegacyUidMigrationTool.isValidFullUid("A1B2C3D4E5FZ"))
    }

    @Test
    fun rewriteNotificationRoute_and_rewriteNotificationSender_onlyRewritesExactUidMatch() {
        val oldUid = "A1B2"
        val newUid = "A1B2C3D4E5F6"

        assertEquals("detail/$newUid", LegacyUidMigrationTool.rewriteNotificationRoute("detail/A1B2", oldUid, newUid))
        assertEquals("find/$newUid", LegacyUidMigrationTool.rewriteNotificationRoute("find/a1b2", oldUid, newUid))
        assertEquals(
            "otaFirmwareUpdate/$newUid",
            LegacyUidMigrationTool.rewriteNotificationRoute("otaFirmwareUpdate/A1B2", oldUid, newUid)
        )
        // 不破坏已为 12 位完整 UID 的路由
        assertEquals(
            "detail/A1B299998888",
            LegacyUidMigrationTool.rewriteNotificationRoute("detail/A1B299998888", oldUid, newUid)
        )
        assertEquals("about", LegacyUidMigrationTool.rewriteNotificationRoute("about", oldUid, newUid))
        assertNull(LegacyUidMigrationTool.rewriteNotificationRoute(null, oldUid, newUid))

        assertEquals("Tag ($newUid)", LegacyUidMigrationTool.rewriteNotificationSender("Tag (A1B2)", oldUid, newUid))
        assertEquals("钥匙扣 ($newUid)", LegacyUidMigrationTool.rewriteNotificationSender("钥匙扣 (a1b2)", oldUid, newUid))
        assertEquals("我的钥匙扣", LegacyUidMigrationTool.rewriteNotificationSender("我的钥匙扣", oldUid, newUid))
        assertEquals(
            "Tag (A1B299998888)",
            LegacyUidMigrationTool.rewriteNotificationSender("Tag (A1B299998888)", oldUid, newUid)
        )
    }
}
