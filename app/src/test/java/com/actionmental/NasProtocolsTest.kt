package com.actionmental

import com.actionmental.platform.sync.NetBios
import com.actionmental.platform.sync.Srvsvc
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NasProtocolsTest {

    @Test
    fun shareEnumKeepsOnlyVisibleDiskShares() {
        val shares = listOf("Public" to 0, "ADMIN$" to 0x80000000.toInt(), "IPC$" to 3, "backup$" to 0, "Multimedia" to 0)
        val out = Ndr()
        out.int(1); out.int(1); out.int(0x20000); out.int(shares.size); out.int(0x20004); out.int(shares.size)
        shares.forEach { (_, type) -> out.int(0x20008); out.int(type); out.int(0x2000c) }
        shares.forEach { (name, _) -> out.string(name); out.string("remark") }
        out.int(shares.size); out.int(0); out.int(0)

        assertEquals(listOf("Multimedia", "Public"), Srvsvc.parseShares(out.bytes()))
    }

    @Test
    fun responseFragmentsYieldStubs() {
        val stub = byteArrayOf(1, 2, 3, 4)
        val pdu = ByteBuffer.allocate(24 + stub.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(5); put(0); put(2); put(0x03)
            putInt(0x10); putShort((24 + stub.size).toShort()); putShort(0); putInt(2)
            putInt(stub.size); putShort(0); put(0); put(0)
            put(stub)
        }.array()

        assertEquals(pdu.size, Srvsvc.fragLength(pdu, 0))
        assertEquals(true, Srvsvc.isLastFrag(pdu, 0))
        assertEquals(stub.toList(), Srvsvc.responseStub(pdu, 0).toList())
    }

    @Test
    fun netbiosReplyGivesUniqueServerName() {
        val reply = ByteBuffer.allocate(12 + 34 + 10 + 1 + 3 * 18).apply {
            putShort(1); putShort(0x8400.toShort()); putShort(0); putShort(1); putShort(0); putShort(0)
            put(0x20); repeat(32) { put('A'.code.toByte()) }; put(0)
            putShort(0x21); putShort(1); putInt(0); putShort((1 + 3 * 18).toShort())
            put(3)
            entry("WORKGROUP", 0x00, group = true)
            entry("QNAP-HOME", 0x20, group = false)
            entry("QNAP-HOME", 0x00, group = false)
        }.array()

        assertEquals("QNAP-HOME", NetBios.parseName(reply))
        assertEquals(50, NetBios.nodeStatusQuery(7).size)
    }

    private fun ByteBuffer.entry(name: String, suffix: Int, group: Boolean) {
        put(name.padEnd(15).toByteArray(Charsets.US_ASCII)); put(suffix.toByte())
        putShort(if (group) 0x8400.toShort() else 0x0400)
    }

    private class Ndr {
        private val out = ByteArrayOutputStream()
        fun int(v: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun string(s: String) {
            int(s.length + 1); int(0); int(s.length + 1)
            out.write((s + '\u0000').toByteArray(Charsets.UTF_16LE))
            while (out.size() % 4 != 0) out.write(0)
        }
        fun bytes(): ByteArray = out.toByteArray()
    }
}
