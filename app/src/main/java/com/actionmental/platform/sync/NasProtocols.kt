package com.actionmental.platform.sync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 列共享用的 DCE/RPC：在 IPC$ 的 srvsvc 管道上调 NetrShareEnum（MS-SRVS 3.1.4.8，level 1）。
 * SMB 库本身不带 RPC，这里只实现这一个调用需要的最小子集：无认证层、单一上下文、NDR 小端。
 */
internal object Srvsvc {
    private const val PTYPE_REQUEST = 0
    private const val PTYPE_RESPONSE = 2
    private const val PTYPE_FAULT = 3
    private const val PTYPE_BIND = 11
    private const val PTYPE_BIND_ACK = 12
    private const val PFC_FIRST_LAST = 0x03
    private const val PFC_LAST_FRAG = 0x02
    private const val OPNUM_SHARE_ENUM = 15
    private const val MAX_FRAG = 4280

    private val SRVSVC = uuid("4b324fc8-1670-01d3-1278-5a47bf6ee188")
    private val NDR = uuid("8a885d04-1ceb-11c9-9fe8-08002b104860")

    /** 共享类型低位：0 = 磁盘；高位 0x80000000 = 管理共享（C$、ADMIN$）。 */
    private const val STYPE_MASK = 0xFF
    private const val STYPE_SPECIAL = 0x80000000.toInt()

    fun bind(): ByteArray {
        val body = le(56).apply {
            putShort(MAX_FRAG.toShort()); putShort(MAX_FRAG.toShort()); putInt(0)
            put(1); put(0); putShort(0)
            putShort(0); put(1); put(0)
            put(SRVSVC); putShort(3); putShort(0)
            put(NDR); putInt(2)
        }.array()
        return pdu(PTYPE_BIND, body, callId = 1)
    }

    fun checkBindAck(pdu: ByteArray) {
        val b = le(pdu)
        if (b.get(2).toInt() != PTYPE_BIND_ACK) throw IOException("NAS 拒绝了共享列表请求")
        val secLen = b.getShort(24).toInt() and 0xFFFF
        val results = align4(26 + secLen)
        if (pdu.size >= results + 6 && b.getShort(results + 4).toInt() != 0) {
            throw IOException("NAS 不支持列出共享")
        }
    }

    fun shareEnumRequest(server: String): ByteArray {
        val stub = Ndr().apply {
            int(0x20000); string("\\\\" + server)
            int(1); int(1); int(0x20004); int(0); int(0)
            int(-1)
            int(0x20008); int(0)
        }.bytes()
        val body = le(8 + stub.size).apply {
            putInt(stub.size); putShort(0); putShort(OPNUM_SHARE_ENUM.toShort()); put(stub)
        }.array()
        return pdu(PTYPE_REQUEST, body, callId = 2)
    }

    /** 一份完整的 PDU 有多长；不够 16 字节头时返回 null。 */
    fun fragLength(buf: ByteArray, offset: Int): Int? =
        if (buf.size - offset < 16) null else le(buf).getShort(offset + 8).toInt() and 0xFFFF

    fun isLastFrag(buf: ByteArray, offset: Int): Boolean = buf[offset + 3].toInt() and PFC_LAST_FRAG != 0

    /** 一个响应片段里的 NDR 载荷。 */
    fun responseStub(buf: ByteArray, offset: Int): ByteArray {
        val b = le(buf)
        val len = b.getShort(offset + 8).toInt() and 0xFFFF
        val authLen = b.getShort(offset + 10).toInt() and 0xFFFF
        when (buf[offset + 2].toInt()) {
            PTYPE_RESPONSE -> Unit
            PTYPE_FAULT -> throw IOException("NAS 返回错误 0x" + Integer.toHexString(b.getInt(offset + 24)))
            else -> throw IOException("NAS 的应答无法识别")
        }
        val end = offset + len - if (authLen > 0) authLen + 8 else 0
        return buf.copyOfRange(offset + 24, end)
    }

    /** 解出可见的磁盘共享名（隐藏的 `$` 共享、打印机与 IPC 都不要）。 */
    fun parseShares(stub: ByteArray): List<String> {
        val r = NdrReader(stub)
        r.int(); r.int()
        if (r.int() == 0) return emptyList()
        val count = r.int()
        if (r.int() == 0) return emptyList()
        if (r.int() != count) throw IOException("共享列表格式不对")
        val entries = List(count) { Triple(r.int(), r.int(), r.int()) }
        val shares = ArrayList<String>()
        for ((namePtr, type, remarkPtr) in entries) {
            val name = if (namePtr != 0) r.string() else ""
            if (remarkPtr != 0) r.string()
            val disk = type and STYPE_MASK == 0 && type and STYPE_SPECIAL == 0
            if (disk && name.isNotEmpty() && !name.endsWith('$')) shares.add(name)
        }
        val status = le(stub).getInt(stub.size - 4)
        if (status != 0 && status != ERROR_MORE_DATA) throw IOException("列出共享失败 · 错误 " + status)
        return shares.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    private const val ERROR_MORE_DATA = 234

    private fun pdu(type: Int, body: ByteArray, callId: Int): ByteArray =
        le(16 + body.size).apply {
            put(5); put(0); put(type.toByte()); put(PFC_FIRST_LAST.toByte())
            putInt(0x10)
            putShort((16 + body.size).toShort()); putShort(0)
            putInt(callId)
            put(body)
        }.array()

    private fun uuid(text: String): ByteArray {
        val hex = text.replace("-", "")
        val raw = ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // 前三段按小端存
        return byteArrayOf(raw[3], raw[2], raw[1], raw[0], raw[5], raw[4], raw[7], raw[6]) + raw.copyOfRange(8, 16)
    }

    private class Ndr {
        private val out = ByteArrayOutputStream()
        fun int(v: Int) = out.write(le(4).putInt(v).array())
        fun string(s: String) {
            val chars = s.length + 1
            int(chars); int(0); int(chars)
            out.write((s + '\u0000').toByteArray(Charsets.UTF_16LE))
            while (out.size() % 4 != 0) out.write(0)
        }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private class NdrReader(bytes: ByteArray) {
        private val b = le(bytes)
        fun int(): Int {
            b.position(align4(b.position()))
            return b.int
        }
        fun string(): String {
            int(); int()
            val chars = int()
            val raw = ByteArray(chars * 2).also { b.get(it) }
            return String(raw, Charsets.UTF_16LE).trimEnd('\u0000')
        }
    }
}

/** NetBIOS 节点状态查询（RFC 1002 4.2.17）：问一台主机「你叫什么」。 */
internal object NetBios {
    const val PORT = 137

    fun nodeStatusQuery(id: Int): ByteArray = ByteBuffer.allocate(50).apply {
        putShort(id.toShort()); putShort(0); putShort(1); putShort(0); putShort(0); putShort(0)
        put(0x20)
        // 名字「*」补齐 16 字节后做半字节编码
        put('C'.code.toByte()); put('K'.code.toByte())
        repeat(30) { put('A'.code.toByte()) }
        put(0)
        putShort(0x21); putShort(1)
    }.array()

    /** 取第一个唯一的工作站或文件服务名；解析不了返回 null。 */
    fun parseName(packet: ByteArray): String? = runCatching {
        val b = ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN)
        if (b.getShort(6).toInt() == 0) return null
        var pos = 12
        while (packet[pos].toInt() != 0) pos += (packet[pos].toInt() and 0xFF) + 1
        pos += 1 + 2 + 2 + 4 + 2
        val count = packet[pos].toInt() and 0xFF
        pos += 1
        repeat(count) {
            val name = String(packet, pos, 15, Charsets.US_ASCII).trimEnd(' ', '\u0000')
            val suffix = packet[pos + 15].toInt() and 0xFF
            val group = b.getShort(pos + 16).toInt() and 0x8000 != 0
            if (!group && (suffix == 0x00 || suffix == 0x20) && name.isNotEmpty()) return name
            pos += 18
        }
        null
    }.getOrNull()
}

private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
private fun le(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
private fun align4(n: Int) = (n + 3) and 3.inv()
