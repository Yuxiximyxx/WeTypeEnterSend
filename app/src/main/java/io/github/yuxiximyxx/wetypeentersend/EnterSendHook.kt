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
 * 微信输入法「回车发送 · 全局版」（v1.0.1）。
 *
 * v1.0.0 的教训（2026-12-02 00:46 真机日志定案）：install 里
 * findAndHookMethod(m1, "q", Context, int) 的 exact 解析抛
 * NoSuchMethodError，异常把整个 install 打断——q 挂不上、后面的
 * K 诊断 hook 也没装上，他真机测到的全是微信输入法原生行为
 * （聊天类能发是宿主自己的、长按没换行、AI 输入框不行）。
 * 静态侧 m1.q(Context, int) 明明存在（jadx 产物 utils/m1.java），
 * 疑 Tinker 热修复换类、或 hld 插件 ClassLoader 与
 * lpparam.classLoader 不一致导致运行时签名对不上。
 *
 * v1.0.1 三件事：
 * 1. install 健壮化：宿主 ClassLoader 改从 WxHldService 反查
 *    （它在运行时必然已加载）；每个 hook 独立 try/catch，一个
 *    失败不拖累其他；q 先 exact、失败则把 m1 全部 q 方法签名
 *    打进日志并改 hookAllMethods 兜底；install 末尾打一行
 *    hooks installed summary 汇总各 hook 成败。
 * 2. AI 输入框发不出去的真卡点：短按派发的 actionType 由
 *    m1.t() 现算，Muse 类编辑器（声明 NONE/UNSPECIFIED）下
 *    返回 1，WxHldService.K 原样 performEditorAction(1) 空转。
 *    修法不动 m1.t()（语音/设置/AI 键盘也在调它）：q 改写命中
 *    时置「本会话已改写」标记；K 的 before 里先打日志记原值，
 *    仅当标记为真且 actionType ∈ {0, 1} 时改参为 4
 *    （IME_ACTION_SEND）再放行。标记在 onStartInputView /
 *    onFinishInput 时复位。
 * 3. 长按换行：自绘键盘长按链 o.k2()（门控 btn.getLongClickable()）
 *    → btn.c() → longClickListener → 键盘 d2(btn)，全链没有
 *    回车→换行分支、与键面模式脱钩（v1.0.0 误以为键面发送态
 *    自带长按换行，不成立）。本版在 d2 入口拦截：按键
 *    id == "enter" 且总开关开时，经宿主提交接口
 *    wa.e.j("\n", CommitTextExtraParams) 提交换行并吞掉原分发。
 *    d2 在 selfdraw.o（基类）与 selfdraw.b（QWERTY 系基类）
 *    各有一份实现，两处都挂 before：b 的实例先进 b.d2、命中
 *    就吞掉不会再进 o.d2；直接继承 o 的键盘走 o.d2。
 *    另外在按键下发路径 o.d1(j)（KeyData → 按键属性，含
 *    longClickable 的 b1 赋值处）首次见到 enter 键时打日志记
 *    它原本的 longClickable 值；为 false 且总开关开时置 true，
 *    保证长按链的门控能通过。只动 id == "enter" 的键，不影响
 *    其他键的长按选字。
 *
 * 其余沿用 v1.0.0：q 改写策略（mode == 2 且两处文案都等于
 * 宿主「换行」资源串才改，放过同为 mode 2 的「完成」「确定」；
 * 文案换宿主「发送」资源串、模式取私有 r() 返回值）；总开关
 * XSharedPreferences（entersend / enabled，默认开）；版本门控
 * 59201，不符只打日志不改动；日志 tag [EnterSend] 全走
 * XposedBridge.log；不拦 commitText 管线；全部异常吞掉。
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

    /** 单个 hook 独立执行：失败只记账，不拖累其他 hook。返回成败描述。 */
    private fun runHook(
        name: String,
        results: MutableList<String>,
        block: () -> String,
    ) {
        try {
            val how = block()
            results += "$name=OK($how)"
            log("hook $name installed ($how)")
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

        installQHook(hostCl, prefs, results)
        installKHook(hostCl, svc, prefs, results)
        installSessionResetHooks(hostCl, svc, results)
        installLongPressHooks(hostCl, prefs, results)
        installEnterBindHook(hostCl, prefs, results)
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
                "exact"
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
                XposedBridge.hookAllMethods(m1Class, "q", qHook)
                "allMethods"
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
                "exact"
            } catch (t: Throwable) {
                log("K exact FAILED (${t.javaClass.simpleName}: ${t.message}); " +
                    "fall back to hookAllMethods")
                XposedBridge.hookAllMethods(service, "K", kHook)
                "allMethods"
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
                "exact"
            } catch (t: Throwable) {
                XposedBridge.hookAllMethods(service, "onStartInputView", resetHook)
                "allMethods"
            }
        }
        runHook("reset:onFinishInput", results) {
            val service = svc ?: XposedHelpers.findClass(SERVICE_CLASS, hostCl)
            try {
                XposedHelpers.findAndHookMethod(service, "onFinishInput", resetHook)
                "exact"
            } catch (t: Throwable) {
                XposedBridge.hookAllMethods(service, "onFinishInput", resetHook)
                "allMethods"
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
                try {
                    val btn = param.args.getOrNull(0) ?: return
                    val id = XposedHelpers.callMethod(btn, "getId") as? String ?: return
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
                    log("d2 hook FAILED: ${t.javaClass.name}: ${t.message}")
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
                        return@runHook "exact"
                    } catch (t: Throwable) {
                        log("d2:$label exact FAILED " +
                            "(${t.javaClass.simpleName}: ${t.message}); " +
                            "fall back to hookAllMethods")
                    }
                }
                XposedBridge.hookAllMethods(cls, "d2", d2Hook)
                "allMethods"
            }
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
                    log("d1 hook FAILED: ${t.javaClass.name}: ${t.message}")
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
                    return@runHook "exact"
                } catch (t: Throwable) {
                    log("d1 exact FAILED (${t.javaClass.simpleName}: ${t.message}); " +
                        "fall back to hookAllMethods")
                }
            }
            XposedBridge.hookAllMethods(oClass, "d1", d1Hook)
            "allMethods"
        }
    }
}
