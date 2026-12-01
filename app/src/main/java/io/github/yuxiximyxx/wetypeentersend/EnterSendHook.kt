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
 * 微信输入法「回车发送 · 全局版」（v1.0.2 诊断版）。
 *
 * v1.0.0 的教训（2026-12-02 00:46 真机日志定案）：install 里
 * findAndHookMethod(m1, "q", Context, int) 的 exact 解析抛
 * NoSuchMethodError，异常把整个 install 打断——q 挂不上、后面的
 * K 诊断 hook 也没装上，他真机测到的全是微信输入法原生行为
 * （聊天类能发是宿主自己的、长按没换行、AI 输入框不行）。
 *
 * v1.0.1 三件事（install 健壮化、K 改参修 AI 输入框空转、
 * d2 长按换行 + d1 补 enter 长按门控）已随 1.0.1 发布。
 *
 * v1.0.1 真机定案（2026-12-02 01:13 日志）：他手机上 WeType 的
 * 运行时类与提取反编译的 APK 对不上——运行时 m1 根本没有 q
 * 方法（hookAllMethods 实际挂到 0 个却报了假 OK）、j 没有
 * getId()（d2 触发 51 次全死在这）、b#d2[j] 与 o#d1[j] 的
 * 签名不存在；但 WxHldService 的 K / onStartInputView /
 * onFinishInput 与 o.d2 的 exact 都对得上。系统性结论：这台
 * 机器上的运行时类形态（疑装机版本已变或 Tinker 换类）不能
 * 再信静态 jadx，必须先拿到运行时真实方法表再定挂点。
 *
 * v1.0.2 是纯诊断版，不追求功能修好，目的只有一个：把运行时
 * 真实形态一次打全——
 * 1. install 期类形态诊断（diag 前缀）：WeType 真实
 *    versionCode/versionName、m1 与 WxHldService 的
 *    codeSource 与 classloader、m1 全部 declaredMethods 与
 *    父类链方法/字段名单、selfdraw.j 的全部方法与字段名
 *    （找 id 的真实存法）；m1 里疑似决策方法（返回
 *    Pair/Triple 或参数含 Context/EditorInfo）只打 suspect
 *    点名、不挂，留给下一版。
 * 2. summary 诚实化：hookAllMethods 的返回集合大小必须
 *    校验，0 个记 FAIL，不再报假 OK；summary 带各 hook
 *    实际挂到的方法数。
 * 3. d2 运行时取样：每进程只取样一次入参 btn 的运行时类名
 *    与其类/父类链全部字段值（String 与基本类型打值、对象
 *    打类名）；原 enter 拦截保留但取不到 id 就安静放行，
 *    同一错误只打一次，不再刷 FAILED。
 *
 * 其余 v1.0.1 的东西原样保留：q 改写尝试（mode == 2 且两处
 * 文案都等于宿主「换行」资源串才改，放过同为 mode 2 的
 * 「完成」「确定」；文案换宿主「发送」资源串、模式取私有
 * r() 返回值）、K 改参（会话标记为真且 actionType 属于
 * {0, 1} 时改 4）、会话标记与 onStartInputView/onFinishInput
 * 复位、总开关 XSharedPreferences（entersend / enabled，
 * 默认开）；版本门控 59201，不符只打日志不改动；日志 tag
 * [EnterSend] 全走 XposedBridge.log；不拦 commitText 管线；
 * 全部异常吞掉。
 */
class EnterSendHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[EnterSend]"
        private const val WETYPE_PACKAGE = "com.tencent.wetype"
        private const val MODULE_PACKAGE = "io.github.yuxiximyxx.wetypeentersend"
        private const val TARGET_VERSION_CODE = 59201L
        private const val PREFS_NAME = "entersend"
        private const val KEY_ENABLED = "enabled"
        private const val MODE_NEWLINE = 2
        private const val IME_ACTION_SEND = 4

        private const val M1_CLASS = "com.tencent.wetype.plugin.hld.utils.m1"
        private const val SERVICE_CLASS = "com.tencent.wetype.plugin.hld.WxHldService"
        private const val SELF_DRAW_O = "com.tencent.wetype.plugin.hld.keyboard.selfdraw.o"
        private const val SELF_DRAW_B = "com.tencent.wetype.plugin.hld.keyboard.selfdraw.b"
        private const val SELF_DRAW_J = "com.tencent.wetype.plugin.hld.keyboard.selfdraw.j"
        private const val COMMIT_PARAMS_CLASS = "p344wa.CommitTextExtraParams"

        @Volatile
        private var versionState = 0 // 0 未核 / 1 符合 / -1 不符

        @Volatile
        private var versionWarned = false

        /** 本会话 q 改写是否命中过（K 改参的唯一依据）。 */
        @Volatile
        private var sessionRewritten = false

        @Volatile
        private var enterKeySeenLogged = false

        /** d2 入参取样每进程只做一次（v1.0.2 诊断）。 */
        @Volatile
        private var d2Sampled = false

        /** d2 侧错误只打一次，避免像 1.0.1 那样刷 51 条 FAILED。 */
        @Volatile
        private var d2ErrorLogged = false

        /** d1 侧错误只打一次。 */
        @Volatile
        private var d1ErrorLogged = false

        private fun log(message: String) {
            try {
                XposedBridge.log("$TAG $message")
            } catch (t: Throwable) {
                // ignore
            }
        }

        /** 版本门控：只认 4.0.1（59201）。不符只警告一次、返回 false。 */
        private fun versionOk(context: Context?): Boolean {
            if (versionState != 0) return versionState == 1
            val vc = try {
                context?.packageManager
                    ?.getPackageInfo(WETYPE_PACKAGE, 0)?.longVersionCode
            } catch (t: Throwable) {
                null
            } ?: return false // 拿不到版本先不改，下次调用再核
            versionState = if (vc == TARGET_VERSION_CODE) 1 else -1
            if (versionState == -1 && !versionWarned) {
                versionWarned = true
                log("WeType versionCode=$vc != $TARGET_VERSION_CODE, hook disabled")
            }
            return versionState == 1
        }

        private fun enabled(prefs: XSharedPreferences): Boolean {
            return try {
                prefs.reload()
                prefs.getBoolean(KEY_ENABLED, true)
            } catch (t: Throwable) {
                true
            }
        }

        /** 从宿主资源里取字符串（按资源名解析，不硬编码文案）。 */
        private fun hostString(context: Context, name: String, fallback: String): String {
            return try {
                val id = context.resources.getIdentifier(name, "string", WETYPE_PACKAGE)
                if (id != 0) context.resources.getString(id) else fallback
            } catch (t: Throwable) {
                fallback
            }
        }
    }

    /** 宿主 ClassLoader（从 WxHldService 反查），供提交换行时找类用。 */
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
     * 杜绝 1.0.1 里 hookAllMethods 挂空还报 OK 的假账。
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

        runDiagnostics(hostCl, svc, results)
        installQHook(hostCl, prefs, results)
        installKHook(hostCl, svc, prefs, results)
        installSessionResetHooks(hostCl, svc, results)
        installLongPressHooks(hostCl, prefs, results)
        installEnterBindHook(hostCl, prefs, results)
    }

    // ---------------------------------------------------------------- 运行时类形态诊断（v1.0.2）

    /**
     * 把运行时真实形态一次打全（每项一行、diag 前缀）。
     * 整个诊断在 runHook 的隔离里跑，失败不影响其他 hook。
     */
    private fun runDiagnostics(
        hostCl: ClassLoader,
        svc: Class<*>?,
        results: MutableList<String>,
    ) {
        runHook("diag", results) {
            // 真实版本号（versionOk 的门控值也来自同一处，一并核对）
            val ctx = hostContext()
            if (ctx != null) {
                try {
                    val pi = ctx.packageManager.getPackageInfo(WETYPE_PACKAGE, 0)
                    log("diag version: versionCode=${pi.longVersionCode} " +
                        "versionName=${pi.versionName} " +
                        "(gate expects $TARGET_VERSION_CODE)")
                } catch (t: Throwable) {
                    log("diag version FAILED: ${t.javaClass.name}: ${t.message}")
                }
            } else {
                log("diag version: host context unavailable")
            }

            // WxHldService 的代码来源（与 m1 对比，看是否不同 dex/补丁来源）
            val service = svc ?: try {
                XposedHelpers.findClass(SERVICE_CLASS, hostCl)
            } catch (t: Throwable) {
                null
            }
            if (service != null) {
                log("diag WxHldService codeSource: " +
                    "${service.protectionDomain?.codeSource?.location}")
                log("diag WxHldService classloader: ${service.classLoader}")
            } else {
                log("diag WxHldService: class not found")
            }

            // m1：类形态全量 + 疑似决策方法点名（只点名、不挂）
            try {
                val m1 = XposedHelpers.findClass(M1_CLASS, hostCl)
                log("diag m1 codeSource: " +
                    "${m1.protectionDomain?.codeSource?.location}")
                log("diag m1 classloader: ${m1.classLoader}")
                dumpClassShape("m1", m1)
                dumpSuspects("m1", m1)
            } catch (t: Throwable) {
                log("diag m1 FAILED: ${t.javaClass.name}: ${t.message}")
            }

            // selfdraw.j：全部方法与字段（找 id 在运行时的真实存法）
            try {
                val j = XposedHelpers.findClass(SELF_DRAW_J, hostCl)
                log("diag j codeSource: " +
                    "${j.protectionDomain?.codeSource?.location}")
                log("diag j classloader: ${j.classLoader}")
                dumpClassShape("j", j)
            } catch (t: Throwable) {
                log("diag j FAILED: ${t.javaClass.name}: ${t.message}")
            }
            "done" to 1
        }
    }

    /**
     * 打一个类及父类链的形态：本类（depth 0）每个 declaredMethod
     * 一行带签名；父类逐层打类名 + 方法名名单；每层都打字段名单
     * （名:类型）。停在 8 层内。
     */
    private fun dumpClassShape(tag: String, clazz: Class<*>) {
        var cls: Class<*>? = clazz
        var depth = 0
        while (cls != null && depth < 8) {
            val c = cls
            log("diag $tag class[$depth]: ${c.name} (super=${c.superclass?.name})")
            try {
                if (depth == 0) {
                    for (m in c.declaredMethods) {
                        log("diag $tag method: ${m.name}" +
                            "(${m.parameterTypes.joinToString { it.simpleName }})" +
                            "->${m.returnType.simpleName}")
                    }
                } else {
                    val names = c.declaredMethods.joinToString(" | ") { it.name }
                        .ifEmpty { "<none>" }
                    log("diag $tag methods[$depth]: $names")
                }
            } catch (t: Throwable) {
                log("diag $tag methods[$depth] enumerate FAILED: ${t.message}")
            }
            try {
                val fields = c.declaredFields.joinToString(" | ") { f ->
                    "${f.name}:${f.type.simpleName}"
                }.ifEmpty { "<none>" }
                log("diag $tag fields[$depth]: $fields")
            } catch (t: Throwable) {
                log("diag $tag fields[$depth] enumerate FAILED: ${t.message}")
            }
            cls = c.superclass
            depth++
        }
    }

    /**
     * 在 m1 及其父类链里找疑似回车决策方法：返回类型是
     * Pair/Triple，或参数含 Context/EditorInfo 的非 void 方法。
     * 只打 suspect 点名，不挂——下一版据此定挂点。
     */
    private fun dumpSuspects(tag: String, clazz: Class<*>) {
        var cls: Class<*>? = clazz
        var depth = 0
        while (cls != null && depth < 8) {
            val c = cls
            try {
                for (m in c.declaredMethods) {
                    val ret = m.returnType.name
                    val params = m.parameterTypes
                    val retHit = ret.contains("Pair") || ret.contains("Triple")
                    val paramHit = params.any {
                        it.name.contains("Context") || it.name.contains("EditorInfo")
                    }
                    if ((retHit || paramHit) && m.returnType != Void.TYPE) {
                        log("diag suspect ($tag ${c.simpleName} depth=$depth): " +
                            "${m.name}(${params.joinToString { it.name }})->$ret")
                    }
                }
            } catch (t: Throwable) {
                log("diag suspect enumerate FAILED at ${c.name}: ${t.message}")
            }
            cls = c.superclass
            depth++
        }
    }

    /** 宿主 Application Context（ActivityThread 反射），仅诊断取版本号用。 */
    private fun hostContext(): Context? {
        return try {
            val at = Class.forName("android.app.ActivityThread")
            XposedHelpers.callStaticMethod(at, "currentApplication") as? Context
        } catch (t: Throwable) {
            null
        }
    }

    // ---------------------------------------------------------------- q 改写

    private fun installQHook(
        hostCl: ClassLoader,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val qHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    // hookAllMethods 兜底时可能命中其他重载，先验签名
                    if (param.args.size != 2) return
                    if (param.args[0] !is Context) return
                    if (param.args[1] !is Int) return
                    rewriteEnterKey(param, prefs)
                } catch (t: Throwable) {
                    log("q rewrite FAILED: ${t.javaClass.name}: ${t.message}")
                }
            }
        }
        runHook("q", results) {
            val m1Class = XposedHelpers.findClass(M1_CLASS, hostCl)
            try {
                XposedHelpers.findAndHookMethod(
                    m1Class, "q",
                    Context::class.java, Int::class.javaPrimitiveType, qHook,
                )
                "exact" to 1
            } catch (t: Throwable) {
                // exact 对不上：把运行时 m1 的全部 q 签名打出来定案，再全量兜底
                val sigs = try {
                    m1Class.declaredMethods
                        .filter { it.name == "q" }
                        .joinToString(" | ") { m ->
                            "q(${m.parameterTypes.joinToString { it.name }})" +
                                "->${m.returnType.name}"
                        }
                        .ifEmpty { "<no q declared>" }
                } catch (e: Throwable) {
                    "<enumerate failed: ${e.message}>"
                }
                log("q exact FAILED (${t.javaClass.simpleName}: ${t.message}); " +
                    "declared q methods: $sigs")
                val hooked = XposedBridge.hookAllMethods(m1Class, "q", qHook)
                "allMethods" to hooked.size
            }
        }
    }

    /**
     * q() 返回值改写：换行态 → 发送态（沿用 v1.0.0 策略）。
     * 返回结构 Pair<Triple<文案1, 文案2, 默认图标>, actionMode>，
     * 混淆运行时里 Pair 取值 f()/g()、Triple 取值 g()/h()/i()
     * （与宿主自己的消费方 N.z3 的读法一致）。
     * 命中改写时置 sessionRewritten，供 K 改参判断。
     */
    private fun rewriteEnterKey(param: XC_MethodHook.MethodHookParam, prefs: XSharedPreferences) {
        val result = param.result ?: return
        val context = param.args[0] as? Context ?: return
        if (!versionOk(context)) return
        if (!enabled(prefs)) return

        val triple = XposedHelpers.callMethod(result, "f") ?: return
        val mode = (XposedHelpers.callMethod(result, "g") as? Number)?.toInt() ?: return
        if (mode != MODE_NEWLINE) return

        val text1 = XposedHelpers.callMethod(triple, "g") as? String ?: return
        val text2 = XposedHelpers.callMethod(triple, "h") as? String ?: return
        val useDefaultIcon = XposedHelpers.callMethod(triple, "i")

        // 只改真正的换行态：「完成」「确定」等同样 mode==2 的状态文案不是换行串，放过。
        val newlineStr = hostString(context, "newline", "换行")
        if (text1 != newlineStr || text2 != newlineStr) return

        // 动作模式照宿主自带发送分支的取法：私有 r()（1 或 3，随键盘状态）。
        val actionMode = (XposedHelpers.callMethod(param.thisObject, "r") as? Number)
            ?.toInt() ?: return
        if (actionMode == MODE_NEWLINE) return // r() 给的仍是换行就别改文案，免得文案行为不一致

        val sendStr = hostString(context, "key_action_send", "发送")
        val newTriple = XposedHelpers.newInstance(
            triple.javaClass, sendStr, sendStr, useDefaultIcon,
        )
        param.result = XposedHelpers.newInstance(result.javaClass, newTriple, actionMode)
        sessionRewritten = true
        log("enter key: newline -> send (actionMode=$actionMode)")
    }

    // ---------------------------------------------------------------- K 改参

    private fun installKHook(
        hostCl: ClassLoader,
        svc: Class<*>?,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val kHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    if (param.args.size != 2) return
                    val original = (param.args[0] as? Number)?.toInt() ?: return
                    log("K actionType=$original forceRealEdit=${param.args[1]}")
                    // AI 输入框卡点：声明 NONE/UNSPECIFIED 的编辑器 t() 给 1，
                    // K 原样 performEditorAction 会空转。仅本会话 q 改写命中过
                    // （说明当前编辑器正是被我们切到发送态的回车键）才改参。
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

    // ---------------------------------------------------------------- 长按换行

    private fun installLongPressHooks(
        hostCl: ClassLoader,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val d2Hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val btn = param.args.getOrNull(0) ?: return
                // v1.0.2 取样：每进程只打一次 btn 的运行时类与字段值，
                // 用来找 id 在运行时到底存在哪个字段里（运行时 j 无 getId）。
                if (!d2Sampled) {
                    d2Sampled = true
                    sampleBtnFields(btn)
                }
                try {
                    val id = try {
                        XposedHelpers.callMethod(btn, "getId") as? String
                    } catch (t: Throwable) {
                        if (!d2ErrorLogged) {
                            d2ErrorLogged = true
                            log("d2: getId() unavailable " +
                                "(${t.javaClass.simpleName}: ${t.message}); " +
                                "enter intercept idle, further d2 errors muted")
                        }
                        null
                    } ?: return
                    if (id != "enter") return
                    if (!enabled(prefs)) return
                    val ctx = XposedHelpers.callMethod(param.thisObject, "getContext")
                        as? Context
                    if (ctx != null && !versionOk(ctx)) return
                    if (commitNewLine()) {
                        param.result = true // 吞掉原 d2 分发
                        log("long-press enter -> newline committed (d2 skipped)")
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
        val jClass = try {
            XposedHelpers.findClass(SELF_DRAW_J, hostCl)
        } catch (t: Throwable) {
            null
        }
        for ((label, className) in listOf("o" to SELF_DRAW_O, "b" to SELF_DRAW_B)) {
            runHook("d2:$label", results) {
                val cls = XposedHelpers.findClass(className, hostCl)
                if (jClass != null) {
                    try {
                        XposedHelpers.findAndHookMethod(cls, "d2", jClass, d2Hook)
                        return@runHook "exact" to 1
                    } catch (t: Throwable) {
                        log("d2:$label exact FAILED " +
                            "(${t.javaClass.simpleName}: ${t.message}); " +
                            "fall back to hookAllMethods")
                    }
                }
                val hooked = XposedBridge.hookAllMethods(cls, "d2", d2Hook)
                "allMethods" to hooked.size
            }
        }
    }

    /**
     * d2 入参 btn 的运行时取样（每进程一次）：运行时类名 + 类与
     * 父类链的全部字段值。基本类型与 String 直接打值，对象只打
     * 类名。停在 android./java. 系统类之前，避免把 View 的字段
     * 海量打爆日志。
     */
    private fun sampleBtnFields(btn: Any) {
        try {
            log("d2 sample: btn runtime class=${btn.javaClass.name}")
            var cls: Class<*>? = btn.javaClass
            var depth = 0
            while (cls != null && depth < 8 &&
                !cls.name.startsWith("android.") &&
                !cls.name.startsWith("java.")
            ) {
                val c = cls
                for (f in c.declaredFields) {
                    val desc = try {
                        f.isAccessible = true
                        when (val v = f.get(btn)) {
                            null -> "null"
                            is String -> "\"$v\""
                            is Number, is Boolean, is Char -> v.toString()
                            else -> "<${v.javaClass.name}>"
                        }
                    } catch (t: Throwable) {
                        "<read failed: ${t.javaClass.simpleName}>"
                    }
                    log("d2 sample: ${c.simpleName}.${f.name}:${f.type.simpleName} = $desc")
                }
                cls = c.superclass
                depth++
            }
        } catch (t: Throwable) {
            log("d2 sample FAILED: ${t.javaClass.name}: ${t.message}")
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

    // ---------------------------------------------------------------- enter 键下发

    private fun installEnterBindHook(
        hostCl: ClassLoader,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val d1Hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val btn = param.args.getOrNull(0) ?: return
                    val id = XposedHelpers.callMethod(btn, "getId") as? String ?: return
                    if (id != "enter") return
                    val lc = XposedHelpers.callMethod(btn, "getLongClickable")
                        as? Boolean ?: return
                    if (!enterKeySeenLogged) {
                        enterKeySeenLogged = true
                        log("enter key bound in d1: original longClickable=$lc")
                    }
                    // 长按链的门控（o.k2 → U1）先看 longClickable，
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
