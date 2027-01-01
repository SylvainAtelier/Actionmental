package com.actionmental.platform.shizuku

import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import java.lang.reflect.Proxy

/**
 * 运行在特权进程（shell 身份）里的剪贴板读取闸门：按应用改 READ_CLIPBOARD 的 appops 模式，并监听被拒的读取。
 *
 * shell 持有 MANAGE_APP_OPS_MODES 与 WATCH_APPOPS。ClipboardService 先查焦点、最后才查 appops，
 * 所以被拒的每一次都是前台应用（或输入法）真的在读，不会有后台噪音。
 * 设成 ignore 而不是 errored：应用读到的是空剪贴板，不会抛异常崩掉。
 *
 * IAppOpsService 与 IAppOpsNotedCallback 都是隐藏接口；回调按原始 Parcel 解：
 * op、uid、包名、attributionTag 之后只剩 int，不同版本个数不同（Android 14 起多了 virtualDeviceId），mode 总在最后。
 */
internal class ShellAppOps {

    private val service: Any by lazy {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "appops") as IBinder
        Class.forName("com.android.internal.app.IAppOpsService\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)!!
    }

    private val setModeMethod by lazy {
        service.javaClass.getMethod(
            "setMode",
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
        )
    }

    private val checkMethod by lazy {
        service.javaClass.getMethod("checkOperation", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
    }

    /** 明确改模式时撤掉这个应用还没到点的「改回 ignore」：否则刚放行的应用 1.5 秒后又被拒掉，且不再归屏障管。 */
    fun setMode(uid: Int, pkg: String, mode: Int) {
        timer.removeCallbacksAndMessages(pkg.intern())
        write(uid, pkg, mode)
    }

    private fun write(uid: Int, pkg: String, mode: Int) {
        setModeMethod.invoke(service, OP_READ_CLIPBOARD, uid, pkg, mode)
    }

    fun mode(uid: Int, pkg: String): Int = checkMethod.invoke(service, OP_READ_CLIPBOARD, uid, pkg) as Int

    // --- 临时放行 -----------------------------------------------------------

    private val timer by lazy { Handler(HandlerThread("clip-guard").apply { start() }.looper) }

    /** 同一个应用再按一次只延长窗口，不叠出两次改回。 */
    fun allowFor(uid: Int, pkg: String, windowMs: Long) {
        // MessageQueue 按引用比对 token，binder 每次送来的都是新字符串
        val token = pkg.intern()
        timer.removeCallbacksAndMessages(token)
        write(uid, pkg, MODE_ALLOWED)
        timer.postAtTime({ runCatching { write(uid, pkg, MODE_IGNORED) } }, token, android.os.SystemClock.uptimeMillis() + windowMs)
    }

    // --- 监听被拒 -----------------------------------------------------------

    private var callback: Any? = null

    @Synchronized
    fun watch(onBlocked: (String) -> Unit) {
        unwatch()
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(CALLBACK_DESCRIPTOR)
                    return true
                }
                if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                runCatching {
                    data.enforceInterface(CALLBACK_DESCRIPTOR)
                    val op = data.readInt()
                    data.readInt() // uid
                    val pkg = data.readString()
                    data.readString() // attributionTag
                    var mode = MODE_ALLOWED
                    while (data.dataAvail() >= 4) mode = data.readInt()
                    if (op == OP_READ_CLIPBOARD && mode != MODE_ALLOWED && pkg != null) onBlocked(pkg)
                }
                return true
            }
        }
        val type = Class.forName(CALLBACK_DESCRIPTOR)
        val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, m, a ->
            when (m.name) {
                "asBinder" -> binder
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === a?.getOrNull(0)
                "toString" -> "ActionmentalClipReadCallback"
                else -> null
            }
        }
        service.javaClass.getMethod("startWatchingNoted", IntArray::class.java, type)
            .invoke(service, intArrayOf(OP_READ_CLIPBOARD), proxy)
        callback = proxy
    }

    @Synchronized
    fun unwatch() {
        val current = callback ?: return
        callback = null
        runCatching {
            service.javaClass.getMethod("stopWatchingNoted", Class.forName(CALLBACK_DESCRIPTOR)).invoke(service, current)
        }
    }

    companion object {
        /** AppOpsManager.OP_READ_CLIPBOARD。op 编号会落盘，各版本不变。 */
        const val OP_READ_CLIPBOARD = 29
        const val MODE_ALLOWED = 0
        const val MODE_IGNORED = 1
        private const val CALLBACK_DESCRIPTOR = "com.android.internal.app.IAppOpsNotedCallback"
    }
}
