package io.github.yuxiximyxx.wetypeentersend

import android.content.Context
import android.view.inputmethod.EditorInfo
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 微信输入法「回车发送 · 全局版」（v1.0.3）。
 *
 * 前史（真机日志定案）：
 * - v1.0.0：install 里 findAndHookMethod(m1, "q") exact 解析
 *   抛 NoSuchMethodError 且把整个 install 打断，模块从未生效，
 *   他测到的全是原生行为。
 * - v1.0.1：install 健壮化后，q 仍挂空（运行时 m1 没有 q）、
 *   长按 d2 触发 51 次全死在 j#getId() 不存在。
 * - v1.0.2（诊断版）拿回运行时真实形态，定案三件套：
 *   ①按键身份：j 的字段 e（String）就是 id、真实 getter 是
 *   K()；longClickable 是字段 V（setter b1(boolean)）。
 *   长按分发经 selfdraw.o 的 d2（exact 命中、触发频繁）；
 *   b.d2 运行时匹配 0 个（b 键盘走继承的 o.d2）。
 *   ②运行时 utils.m1 是另一个类：协程挂起类（父类
 *   kotlin.coroutines.jvm.internal.l），字段 this$0 指向
 *   utils.l0——jadx 里叫 WxImeUIUtil/m1 的决策类（父类
 *   plugin.hld.h、实现 utils.Z）在设备构建里改了名，未定位。
 *   ③设备真实 versionCode 仍未知：v1.0.2 的 host context
 *   路径（ActivityThread.currentApplication）失败。
 *
 * v1.0.3 两件事：
 * 1. 长按换行真修：只挂 o.d2（去掉 b.d2 无效尝试）。before
 *    里用 K() 读 id（失败回退字段 e），id == "enter" 且总
 *    开关开 → 经宿主提交接口 commitText("\n")，成功置
 *    result = true 吞掉原分发，打 long-press enter 行。
 *    d1 保留（按键下发点），改用同一套 id 读法 + 字段 V 读
 *    longClickable，为 false 时 b1(true) 补门控。
 * 2. 决策类定向搜寻（install 期一次、只打日志不挂钩）：
 *    dump utils.l0 全量签名/字段/父类链；再经宿主
 *    ClassLoader 的 pathList/DexFile 枚举 utils 包顶层类，
 *    父类是 plugin.hld.h 或接口含 utils.Z 的打成
 *    diag decision-class candidate 行（带全部方法签名）。
 *    真实 versionCode 改从 WxHldService 的 K hook 回调里拿
 *    thisObject（Service 即 Context）查，每进程只打一次。
 *
 * 其余保留：K 改参（会话标记为真且 actionType 属于 {0, 1}
 * 时改 4；标记目前无从置位、属无害保留）、会话标记与
 * onStartInputView/onFinishInput 复位、总开关
 * XSharedPreferences（entersend / enabled，默认开）；
 * summary 诚实计数；死的 q hook 本版去掉，summary 记
 * q=SKIP(decision class unidentified)；日志 tag [EnterSend]
 * 全走 XposedBridge.log；不拦 commitText 管线；全部异常吞掉。
 */
class EnterSendHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[EnterSend]"
        private const val WETYPE_PACKAGE = "com.tencent.wetype"
        private const val MODULE_PACKAGE = "io.github.yuxiximyxx.wetypeentersend"
        private const val EXTRACTED_VERSION_CODE = 59201L
        private const val PREFS_NAME = "entersend"
        private const val KEY_ENABLED = "enabled"
        private const val IME_ACTION_SEND = 4

        private const val SERVICE_CLASS = "com.tencent.wetype.plugin.hld.WxHldService"
        private const val SELF_DRAW_O = "com.tencent.wetype.plugin.hld.keyboard.selfdraw.o"
        private const val SELF_DRAW_J = "com.tencent.wetype.plugin.hld.keyboard.selfdraw.j"
        private const val L0_CLASS = "com.tencent.wetype.plugin.hld.utils.l0"
        private const val UTILS_PREFIX = "com.tencent.wetype.plugin.hld.utils."
        private const val H_CLASS = "com.tencent.wetype.plugin.hld.h"
        private const val Z_INTERFACE = "com.tencent.wetype.plugin.hld.utils.Z"
        private const val COMMIT_PARAMS_CLASS = "p344wa.CommitTextExtraParams"

        /** 本会话决策改写是否命中过（K 改参的唯一依据；决策类未定位前无从置位）。 */
        @Volatile
        private var sessionRewritten = false

        /** 真实版本号每进程只打一次（从 WxHldService 回调取）。 */
        @Volatile
        private var versionLogged = false

        /** 取按键 id 的异常只打一次。 */
        @Volatile
        private var idErrorLogged = false

        /** d2 侧错误只打一次。 */
        @Volatile
        private var d2ErrorLogged = false

        /** d1 侧错误只打一次。 */
        @Volatile
        private var d1ErrorLogged = false

        @Volatile
        private var enterKeySeenLogged = false

        private fun log(message: String) {
            try {
                XposedBridge.log("$TAG $message")
            } catch (t: Throwable) {
                // ignore
            }
        }

        private fun enabled(prefs: XSharedPreferences): Boolean {
            return try {
                prefs.reload()
                prefs.getBoolean(KEY_ENABLED, true)
            } catch (t: Throwable) {
                true
            }
        }

        /**
         * 读按键 id：真实 getter 是 K()（jadx 的 getId 在运行时
         * 不存在），失败回退字段 e。两条都断才记一次错。
         */
        private fun readKeyId(btn: Any): String? {
            try {
                return XposedHelpers.callMethod(btn, "K") as? String
            } catch (t: Throwable) {
                // 落到字段回退
            }
            return try {
                XposedHelpers.getObjectField(btn, "e") as? String
            } catch (t: Throwable) {
                if (!idErrorLogged) {
                    idErrorLogged = true
                    log("key id read FAILED (K() and field e): " +
                        "${t.javaClass.name}: ${t.message}; further muted")
                }
                null
            }
        }
    }

    /** 宿主 ClassLoader（从 WxHldService 反查），供找类与提交换行用。 */
    private var hostClassLoader: ClassLoader? = null

    private var serviceClass: Class<*>? = null

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != WETYPE_PACKAGE) return
        val results = mutableListOf<String>()
        try {
            install(lpparam, results)
        } catch (t: Throwable) {
            log("install FAILED: ${t.javaClass.name}: ${t.message}")
            results += "install=FAIL"
        }
        log("hooks installed summary: ${results.joinToString("; ")} " +
            "(module ${BuildConfig.VERSION_NAME})")
    }

    /**
     * 单个 hook 独立执行：失败只记账，不拖累其他 hook。
     * block 返回 (挂法, 实际挂到的方法数)；数为 0 直接记 FAIL，
     * 杜绝挂空还报 OK 的假账。
     */
    private fun runHook(
        name: String,
        results: MutableList<String>,
        block: () -> Pair<String, Int>,
    ) {
        try {
            val (how, count) = block()
            if (count <= 0) {
                results += "$name=FAIL($how matched 0 methods)"
                log("hook $name FAILED: $how matched 0 methods")
            } else {
                results += "$name=OK($how x$count)"
                log("hook $name installed ($how, $count method(s))")
            }
        } catch (t: Throwable) {
            results += "$name=FAIL(${t.javaClass.simpleName})"
            log("hook $name FAILED: ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun install(
        lpparam: XC_LoadPackage.LoadPackageParam,
        results: MutableList<String>,
    ) {
        val prefs = XSharedPreferences(MODULE_PACKAGE, PREFS_NAME)

        // ClassLoader 从宿主已加载类 WxHldService 反查：lpparam.classLoader
        // 在 v1.0.0 里解析 m1.q exact 失败，疑与 hld 插件的实际加载器不一致。
        var svc: Class<*>? = null
        var hostCl: ClassLoader = lpparam.classLoader
        try {
            svc = XposedHelpers.findClass(SERVICE_CLASS, lpparam.classLoader)
            val svcCl = svc.classLoader
            if (svcCl != null) {
                hostCl = svcCl
                log("host classloader from WxHldService: $hostCl")
            }
        } catch (t: Throwable) {
            log("find WxHldService via lpparam.classLoader FAILED: " +
                "${t.javaClass.name}: ${t.message} (fall back to lpparam.classLoader)")
        }
        serviceClass = svc
        hostClassLoader = hostCl

        runDecisionSearch(hostCl, results)
        // 决策类未定位：q 改写本版不挂（v1.0.1/1.0.2 已证 m1.q 在运行时不存在）。
        results += "q=SKIP(decision class unidentified)"
        installKHook(hostCl, svc, prefs, results)
        installSessionResetHooks(hostCl, svc, results)
        installLongPressHook(hostCl, prefs, results)
        installEnterBindHook(hostCl, prefs, results)
    }

    // ---------------------------------------------------------------- 决策类定向搜寻（v1.0.3，只打日志不挂钩）

    private fun runDecisionSearch(
        hostCl: ClassLoader,
        results: MutableList<String>,
    ) {
        // utils.l0 全量 dump：运行时 m1（协程挂起类）的 this$0 就指向它，
        // jadx 构建里决策类 m1 恰有一个内嵌类也叫 l0，名字对位值得先看全。
        runHook("diag:l0", results) {
            val l0 = XposedHelpers.findClass(L0_CLASS, hostCl)
            dumpClassFull("l0", l0)
            "done" to 1
        }
        // 扫 utils 包顶层类：父类是 plugin.hld.h 或接口含 utils.Z 的即决策类候选。
        runHook("diag:scan", results) {
            val scanned = scanUtilsForDecisionClass(hostCl)
            "dexscan" to scanned
        }
    }

    /** 一个类的全量形态：方法签名逐行、字段一行、父类链逐层类名。 */
    private fun dumpClassFull(tag: String, clazz: Class<*>) {
        log("diag $tag class: ${clazz.name} (super=${clazz.superclass?.name}, " +
            "interfaces=${clazz.interfaces.joinToString { it.name }})")
        try {
            for (m in clazz.declaredMethods) {
                log("diag $tag method: ${m.name}" +
                    "(${m.parameterTypes.joinToString { it.name }})" +
                    "->${m.returnType.name}")
            }
        } catch (t: Throwable) {
            log("diag $tag methods enumerate FAILED: ${t.message}")
        }
        try {
            val fields = clazz.declaredFields.joinToString(" | ") { f ->
                "${f.name}:${f.type.name}"
            }.ifEmpty { "<none>" }
            log("diag $tag fields: $fields")
        } catch (t: Throwable) {
            log("diag $tag fields enumerate FAILED: ${t.message}")
        }
        var s = clazz.superclass
        var depth = 1
        while (s != null && depth < 8) {
            log("diag $tag superclass[$depth]: ${s.name}")
            s = s.superclass
            depth++
        }
    }

    /**
     * 经宿主 ClassLoader 的 pathList → dexElements → DexFile.entries()
     * 枚举 utils 包顶层类名（不含内嵌类），逐个（initialize=false）
     * 加载查父类/接口。单类失败跳过；枚举本身失败抛给 runHook 记账。
     * 返回成功枚举到的类名数。
     */
    private fun scanUtilsForDecisionClass(hostCl: ClassLoader): Int {
        val names = LinkedHashSet<String>()
        val pathList = XposedHelpers.getObjectField(hostCl, "pathList")
            ?: throw IllegalStateException("pathList is null")
        val elements = XposedHelpers.getObjectField(pathList, "dexElements")
            as? Array<*> ?: throw IllegalStateException("dexElements not an array")
        for (el in elements) {
            if (el == null) continue
            val dexFile = try {
                XposedHelpers.getObjectField(el, "dexFile")
            } catch (t: Throwable) {
                null
            } ?: continue
            val entries = try {
                @Suppress("UNCHECKED_CAST")
                XposedHelpers.callMethod(dexFile, "entries")
                    as? java.util.Enumeration<String>
            } catch (t: Throwable) {
                null
            } ?: continue
            while (entries.hasMoreElements()) {
                val n = entries.nextElement() ?: continue
                if (n.startsWith(UTILS_PREFIX) && !n.contains('$')) {
                    names += n
                }
            }
        }
        if (names.isEmpty()) {
            throw IllegalStateException("0 utils classes enumerated")
        }
        log("diag scan: ${names.size} top-level utils classes enumerated")
        var candidates = 0
        for (name in names) {
            val c = try {
                Class.forName(name, false, hostCl)
            } catch (t: Throwable) {
                continue // 加载不动的类跳过，不让单个坏类拖垮整轮扫描
            }
            try {
                val superName = c.superclass?.name
                val ifaces = collectInterfaceNames(c)
                if (superName == H_CLASS || ifaces.contains(Z_INTERFACE)) {
                    candidates++
                    log("diag decision-class candidate: $name " +
                        "(super=$superName, interfaces=${ifaces.joinToString()})")
                    for (m in c.declaredMethods) {
                        log("diag decision-class candidate method: ${m.name}" +
                            "(${m.parameterTypes.joinToString { it.name }})" +
                            "->${m.returnType.name}")
                    }
                }
            } catch (t: Throwable) {
                // 父类解析失败的类跳过
            }
        }
        log("diag scan: $candidates decision-class candidate(s) found")
        return names.size
    }

    /** 类及其父类链的全部接口名（含接口的父接口一层）。 */
    private fun collectInterfaceNames(clazz: Class<*>): Set<String> {
        val out = LinkedHashSet<String>()
        var c: Class<*>? = clazz
        while (c != null) {
            for (i in c.interfaces) {
                out += i.name
                for (j in i.interfaces) out += j.name
            }
            c = c.superclass
        }
        return out
    }

    // ---------------------------------------------------------------- K 改参 + 真实版本

    private fun installKHook(
        hostCl: ClassLoader,
        svc: Class<*>?,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val kHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                // 真实版本号：thisObject 是 WxHldService 本身（Service 即
                // Context），v1.0.2 的 ActivityThread 路径拿不到，这里补上。
                if (!versionLogged) {
                    versionLogged = true
                    try {
                        val ctx = param.thisObject as? Context
                        val pi = ctx?.packageManager
                            ?.getPackageInfo(WETYPE_PACKAGE, 0)
                        log("diag version: code=${pi?.longVersionCode} " +
                            "name=${pi?.versionName} " +
                            "(extracted APK was $EXTRACTED_VERSION_CODE)")
                    } catch (t: Throwable) {
                        log("diag version FAILED: " +
                            "${t.javaClass.name}: ${t.message}")
                    }
                }
                try {
                    if (param.args.size != 2) return
                    val original = (param.args[0] as? Number)?.toInt() ?: return
                    log("K actionType=$original forceRealEdit=${param.args[1]}")
                    // AI 输入框卡点：声明 NONE/UNSPECIFIED 的编辑器 t() 给 1，
                    // K 原样 performEditorAction 会空转。仅本会话决策改写命中过
                    // 才改参（决策类未定位前标记无从置位，本逻辑无害保留）。
                    if (sessionRewritten && (original == 0 || original == 1) &&
                        enabled(prefs)
                    ) {
                        param.args[0] = IME_ACTION_SEND
                        log("K actionType coerced $original -> $IME_ACTION_SEND " +
                            "(IME_ACTION_SEND, session rewritten)")
                    }
                } catch (t: Throwable) {
                    log("K hook FAILED: ${t.javaClass.name}: ${t.message}")
                }
            }
        }
        runHook("K", results) {
            val service = svc ?: XposedHelpers.findClass(SERVICE_CLASS, hostCl)
            serviceClass = service
            try {
                XposedHelpers.findAndHookMethod(
                    service, "K",
                    Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, kHook,
                )
                "exact" to 1
            } catch (t: Throwable) {
                log("K exact FAILED (${t.javaClass.simpleName}: ${t.message}); " +
                    "fall back to hookAllMethods")
                val hooked = XposedBridge.hookAllMethods(service, "K", kHook)
                "allMethods" to hooked.size
            }
        }
    }

    // ---------------------------------------------------------------- 会话复位

    private fun installSessionResetHooks(
        hostCl: ClassLoader,
        svc: Class<*>?,
        results: MutableList<String>,
    ) {
        val resetHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (sessionRewritten) {
                    sessionRewritten = false
                    log("session rewritten flag reset at ${param.method.name}")
                }
            }
        }
        runHook("reset:onStartInputView", results) {
            val service = svc ?: XposedHelpers.findClass(SERVICE_CLASS, hostCl)
            try {
                XposedHelpers.findAndHookMethod(
                    service, "onStartInputView",
                    EditorInfo::class.java, Boolean::class.javaPrimitiveType, resetHook,
                )
                "exact" to 1
            } catch (t: Throwable) {
                val hooked = XposedBridge.hookAllMethods(
                    service, "onStartInputView", resetHook,
                )
                "allMethods" to hooked.size
            }
        }
        runHook("reset:onFinishInput", results) {
            val service = svc ?: XposedHelpers.findClass(SERVICE_CLASS, hostCl)
            try {
                XposedHelpers.findAndHookMethod(service, "onFinishInput", resetHook)
                "exact" to 1
            } catch (t: Throwable) {
                val hooked = XposedBridge.hookAllMethods(
                    service, "onFinishInput", resetHook,
                )
                "allMethods" to hooked.size
            }
        }
    }

    // ---------------------------------------------------------------- 长按换行（真修）

    private fun installLongPressHook(
        hostCl: ClassLoader,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val d2Hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    val btn = param.args.getOrNull(0) ?: return
                    val id = readKeyId(btn) ?: return
                    if (id != "enter") return
                    if (!enabled(prefs)) return
                    if (commitNewLine()) {
                        param.result = true // 吞掉原 d2 分发
                        log("long-press enter -> newline committed")
                    } else {
                        log("long-press enter -> newline commit FAILED, " +
                            "fall through to original d2")
                    }
                } catch (t: Throwable) {
                    if (!d2ErrorLogged) {
                        d2ErrorLogged = true
                        log("d2 hook FAILED (muted after this): " +
                            "${t.javaClass.name}: ${t.message}")
                    }
                }
            }
        }
        // 只挂 o.d2：v1.0.2 定案 b 键盘走继承的 o.d2、b 自身 d2 匹配 0 个，
        // 再挂 b 只是往 summary 里添一条注定的 FAIL。
        runHook("d2:o", results) {
            val oClass = XposedHelpers.findClass(SELF_DRAW_O, hostCl)
            val jClass = try {
                XposedHelpers.findClass(SELF_DRAW_J, hostCl)
            } catch (t: Throwable) {
                null
            }
            if (jClass != null) {
                try {
                    XposedHelpers.findAndHookMethod(oClass, "d2", jClass, d2Hook)
                    return@runHook "exact" to 1
                } catch (t: Throwable) {
                    log("d2:o exact FAILED " +
                        "(${t.javaClass.simpleName}: ${t.message}); " +
                        "fall back to hookAllMethods")
                }
            }
            val hooked = XposedBridge.hookAllMethods(oClass, "d2", d2Hook)
            "allMethods" to hooked.size
        }
    }

    /**
     * 经宿主自己的提交接口提交一个换行：
     * 首选 wa.e.j("\n", CommitTextExtraParams(true, null))
     * （WxHldService 实现 wa.e 接口，实例经其 companion 的 e() 取；
     * 与宿主内部提交普通文本的调用方式一致）。
     * 兜底：service.getCurrentInputConnection().commitText("\n", 1)。
     */
    private fun commitNewLine(): Boolean {
        val service = serviceClass ?: return false
        val e = try {
            val companion = try {
                XposedHelpers.getStaticObjectField(service, "INSTANCE")
            } catch (t: Throwable) {
                XposedHelpers.getStaticObjectField(service, "Companion")
            }
            XposedHelpers.callMethod(companion, "e")
        } catch (t: Throwable) {
            log("commitNewLine: get wa.e FAILED: ${t.javaClass.name}: ${t.message}")
            null
        } ?: return false
        try {
            val cl = e.javaClass.classLoader ?: hostClassLoader ?: return false
            val paramsClass = XposedHelpers.findClass(COMMIT_PARAMS_CLASS, cl)
            val params = XposedHelpers.newInstance(
                paramsClass, *arrayOf<Any?>(true, null),
            )
            XposedHelpers.callMethod(e, "j", "\n", params)
            return true
        } catch (t: Throwable) {
            log("commitNewLine via wa.e.j FAILED: ${t.javaClass.name}: ${t.message}")
        }
        return try {
            val ic = XposedHelpers.callMethod(e, "getCurrentInputConnection")
                ?: return false
            (XposedHelpers.callMethod(ic, "commitText", "\n", 1) as? Boolean) ?: false
        } catch (t: Throwable) {
            log("commitNewLine via InputConnection FAILED: " +
                "${t.javaClass.name}: ${t.message}")
            false
        }
    }

    // ---------------------------------------------------------------- enter 键下发（补 longClickable 门控）

    private fun installEnterBindHook(
        hostCl: ClassLoader,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val d1Hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val btn = param.args.getOrNull(0) ?: return
                    val id = readKeyId(btn) ?: return
                    if (id != "enter") return
                    // longClickable 在运行时是字段 V（jadx 的
                    // getLongClickable() 不存在），直接读字段。
                    val lc = XposedHelpers.getBooleanField(btn, "V")
                    if (!enterKeySeenLogged) {
                        enterKeySeenLogged = true
                        log("enter key bound in d1: original longClickable=$lc")
                    }
                    // 长按链的门控（o.k2）先看 longClickable，
                    // 布局没给 true 的键盘在这里补上，只动 enter 键。
                    if (!lc && enabled(prefs)) {
                        XposedHelpers.callMethod(btn, "b1", true)
                        log("enter key longClickable forced true in d1")
                    }
                } catch (t: Throwable) {
                    if (!d1ErrorLogged) {
                        d1ErrorLogged = true
                        log("d1 hook FAILED (muted after this): " +
                            "${t.javaClass.name}: ${t.message}")
                    }
                }
            }
        }
        runHook("d1:enterBind", results) {
            val oClass = XposedHelpers.findClass(SELF_DRAW_O, hostCl)
            val jClass = try {
                XposedHelpers.findClass(SELF_DRAW_J, hostCl)
            } catch (t: Throwable) {
                null
            }
            if (jClass != null) {
                try {
                    XposedHelpers.findAndHookMethod(oClass, "d1", jClass, d1Hook)
                    return@runHook "exact" to 1
                } catch (t: Throwable) {
                    log("d1 exact FAILED (${t.javaClass.simpleName}: ${t.message}); " +
                        "fall back to hookAllMethods")
                }
            }
            val hooked = XposedBridge.hookAllMethods(oClass, "d1", d1Hook)
            "allMethods" to hooked.size
        }
    }
}
