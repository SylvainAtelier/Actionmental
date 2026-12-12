package com.actionmental.platform.sync

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.PipeShare
import java.io.Closeable
import java.io.IOException
import java.util.EnumSet

/**
 * 配置表单里浏览 NAS 用的一条认证连接：列共享、逐级列子目录、新建目录。
 * 一次认证供整个表单使用，避免每点一层目录都重新握手。方法都是阻塞的，调用方放在 IO 线程。
 */
class NasBrowser private constructor(
    private val host: String,
    private val client: SMBClient,
    private val session: Session,
) : Closeable {

    private val shares = HashMap<String, DiskShare>()

    /** 可见的磁盘共享名。NAS 不开放列表时抛出，调用方退回手动输入。 */
    @Synchronized
    fun shares(): List<String> {
        val ipc = session.connectShare("IPC$") as? PipeShare ?: throw IOException("NAS 不支持列出共享")
        ipc.use { pipeShare ->
            pipeShare.open(
                "srvsvc",
                SMB2ImpersonationLevel.Impersonation,
                EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_WRITE_DATA),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                SMB2CreateDisposition.FILE_OPEN,
                null,
            ).use { pipe ->
                Srvsvc.checkBindAck(pipe.transact(Srvsvc.bind()))
                var buf = pipe.transact(Srvsvc.shareEnumRequest(host))
                val stub = java.io.ByteArrayOutputStream()
                var offset = 0
                val chunk = ByteArray(8192)
                while (true) {
                    val len = Srvsvc.fragLength(buf, offset)
                    if (len == null || buf.size - offset < len) {
                        // 一个片段被拆在两次读里：接着读，拼到尾巴上
                        val n = pipe.read(chunk)
                        if (n <= 0) throw IOException("共享列表没有读完")
                        buf += chunk.copyOf(n)
                        continue
                    }
                    stub.write(Srvsvc.responseStub(buf, offset))
                    if (Srvsvc.isLastFrag(buf, offset)) break
                    offset += len
                }
                return Srvsvc.parseShares(stub.toByteArray())
            }
        }
    }

    /** [path] 用 `/` 分隔、不带首尾斜杠；返回按名称排序的子目录。 */
    @Synchronized
    fun folders(share: String, path: String): List<String> =
        SmbSide(disk(share), path).list("")
            .filter { it.isDir && !it.name.startsWith('.') && !it.name.startsWith('@') && !it.name.startsWith("#recycle") }
            .map { it.name }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)

    @Synchronized
    fun mkdir(share: String, path: String) = SmbSide(disk(share), "").mkdirs(path)

    private fun disk(name: String): DiskShare = shares.getOrPut(name) {
        session.connectShare(name) as? DiskShare ?: throw IOException("「$name」不是文件共享")
    }

    override fun close() {
        shares.values.forEach { runCatching { it.close() } }
        runCatching { session.close() }
        runCatching { client.close() }
    }

    companion object {
        fun open(host: String, port: Int, username: String, password: CharArray): NasBrowser {
            val (client, session) = SmbConnection.connect(host, port, username, password)
            return NasBrowser(host, client, session)
        }
    }
}
