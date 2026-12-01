package io.github.yuxiximyxx.wetypeentersend

import android.content.Context
import android.view.inputmethod.EditorInfo
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 微信输入法「回车发送 · 全局版」（v1.0.6）。
 *
 * 前史（真机日志定案）：
 * - v1.0.0：install 里 findAndHookMethod(m1, "q") exact 解析
 *   抛 NoSuchMethodError 且把整个 install 打断，模块从未生效，
 *   他测到的全是原生行为。
 * - v1.0.1：install 健壮化后，q 仍挂空（运行时 m1 没有 q）、
 *   长按 d2 触发 51 次全死在 j#getId() 不存在。
 * - v1.0.2（诊断版）拿回运行时真实形态：按键 id 在 j 的字段
 *   e、真实 getter 是 K()；longClickable 是字段 V；长按分发
 *   经 selfdraw.o 的 d2（通的）；运行时 utils.m1 是另一个类
 *   （协程挂起类），决策类在设备构建里改了名。
 * - v1.0.3：长按改用 K()/字段 e 读 id 后，d2 触发、id 认对，
 *   但提交换行死在取提交接口：运行时 WxHldService 上没有
 *   INSTANCE/Companion 静态字段（NoSuchFieldError），且旧
 *   代码的 InputConnection 兜底写在 wa.e 取到之后、根本没
 *   轮到执行。同版埋的搜寻把决策类定死（见下）。
 *
 * v1.0.4 定案与修法：
 * 1. 决策类 = utils.l1（设备构建）：候选里唯一同时满足
 *    「父类 plugin.hld.h + 实现 utils.Z」的类（与 jadx 里
 *    WxImeUIUtil/m1 的声明逐项对上），且它真有
 *    q(Context, int)->lc.n（lc.n 即设备构建的 kotlin.Pair，
 *    与 jadx 的 mc.n 同类）——签名与 jadx q 完全一致；
 *    l1 里私有 r()->int 也在。本版不再写死类名：install 时
 *    按结构特征（父类 h + 接口 Z + 声明 q(Context,int)）
 *    动态定位决策类（已知构建里 m1/l1 都能命中），挂 q 的
 *    after：结果为换行态（mode==2 且 Triple 两处文案都等于
 *    宿主「换行」资源串）时，反射调私有 r() 取动作模式、
 *    文案换「发送」资源串、置会话标记。Pair/Triple 的读写
 *    全走字段类型/声明序与构造器反射，不依赖混淆访问器名。
 * 2. 长按提交换实现：不再找静态 INSTANCE/Companion。
 *    K / onStartInputView / onFinishInput 的 hook 回调里
 *    捕获 WxHldService 实例（WeakReference）；提交时首选
 *    宿主自己的提交接口——服务类实现的 wa.e 接口方法
 *    j(CharSequence, wa.a)（按方法形状反射定位，wa.a 用其
 *    Kotlin 默认参数合成构造器 (boolean, X, int, marker)
 *    + mask=2 构造，即宿主源码里 new 的等价物）；兜底走
 *    service.getCurrentInputConnection().commitText。
 * 3. 真实版本号改在捕获服务实例时打（onStartInputView
 *    每个会话必经，不再指望 K 先触发）；只记录不设门控——
 *    决策类靠结构定位，形状对不上自然挂不上，比写死
 *    versionCode 更稳。
 *
 * v1.0.5（法医版；v1.0.4 真机定案：设备宿主实为
 * 4.0.2/60201，静态 jadx 是 4.0.1/59201）：
 * - 长按：v1.0.4 的宿主 j 反射调用无异常、日志打了
 *   committed，文本却没落地——invoke 返回值当时被丢弃、
 *   命中的方法签名也没打，无从分辨是调错重载还是宿主
 *   内部吞了；而纯 InputConnection.commitText 这条路四版
 *   从未真正跑到过。本版提交换序：先走 IC 并记下布尔
 *   返回值，true 即成功；false/异常再走 j，且 j 调用前
 *   先打命中方法的完整签名、调用后如实打返回值/异常。
 * - 短按：q hook 装对了（l1、与 d2 同一 ClassLoader），
 *   改写却零发生，且旧代码只在成功/异常时打日志——
 *   mode≠2、文案不符、结构认不出全是静默 return，分不清
 *   卡点。本版 q 入口无条件诊断（节流 3 秒一行）：result
 *   类名、mode 原值（读不到写明哪一步失败）、Triple 两
 *   文案实值、宿主换行串实值、比对结论与出口原因一行
 *   打全；改写逻辑本身一字未动。
 *
 * v1.0.6（v1.0.5 真机定案）：q 被调用 8 次、hook 与决策类
 * 全对，但改写 8/8 死在第一道结构门 exit=structure-unknown
 * ——旧识别按字段「声明类型」找 mode（Integer）与文案
 * （String）/图标旗（Boolean），而 lc.n 是混淆后的
 * kotlin.Pair、其 Triple 同理，泛型擦除后实例字段的声明
 * 类型全是 Object，注定一个都找不到，mode 与文案一次都
 * 没被读到。本版只改这一处识别：字段改按「运行时值的
 * 类型」分类（Number=mode、String=文案、Boolean=图标旗），
 * 槽位下标随之记下；重建时按字段声明序回填（新 Triple 回
 * 它原来的槽、actionMode 回 mode 原槽、Triple 内两文案回
 * 各自的 String 槽）。mode==2 门、文案比对、r() 取动作
 * 模式、会话标记、K 改参等后续逻辑一字未动；v1.0.5 的
 * q diag 行保留，这次应能打出真实 mode 与文案值。
 *
 * v1.0.7（v1.0.6 真机 + 4.0.2 真源码双印证定案）：键面已
 * 能变「发送」，点下去还是换行。日志侧：改写 12+ 次
 * exit=rewritten、K 在整个测试窗口零触发。源码侧（官方
 * 60201 包反编译）：点按经 key/d.u() → wa.e.c() 进
 * WxHldService.c()（宿主自带日志名 handleActionKey）——
 * 它不读 q 的返回值，而是拿当前 EditorInfo（字段
 * mAttribute）用 F.j（IME_FLAG_NO_ENTER_ACTION）/
 * F.g（宿主发送门控）/F.d（imeOptions & 0xFF）重算：
 * zJ && !zG 时直接走 d() 提交 "\n"，这正是 q 改写命中
 * 的同一批编辑器（s() 里 mode=2+换行文案只产生于
 * zJ && !zG）；K 只在 zJ && zG 或 iD∈2..7 时被 c()
 * 调用，所以改键面、改 K 参数都到不了点按。本版在
 * c() 入口按宿主判定镜像拦截（zJ && !zG && iD∈{0,1}，
 * 排除 model.t 自定义短语模式、customemoji.b 自定义
 * 表情模式与 F.m 例外名单）：命中时跳过原方法、按宿主
 * 自家发送分支的同款参数调 K(4, false)（iD∈{0,1} 时
 * 宿主 z 恒为 false）；任一反射环节失败一律放行原
 * 方法（fail-open = 宿主原行为）。q 改写（键面）与
 * 长按、K 改参均保留不动。
 *
 * 其余保留：K 改参（会话标记为真且 actionType 属于 {0, 1}
 * 时改 4）、会话标记与 onStartInputView/onFinishInput
 * 复位、总开关 XSharedPreferences（entersend / enabled，
 * 默认开）；summary 诚实计数；日志 tag [EnterSend] 全走
 * XposedBridge.log；不拦 commitText 管线；全部异常吞掉。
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
        private const val MODE_NEWLINE = 2

        private const val SERVICE_CLASS = "com.tencent.wetype.plugin.hld.WxHldService"
        private const val SELF_DRAW_O = "com.tencent.wetype.plugin.hld.keyboard.selfdraw.o"
        private const val SELF_DRAW_J = "com.tencent.wetype.plugin.hld.keyboard.selfdraw.j"
        private const val UTILS_PREFIX = "com.tencent.wetype.plugin.hld.utils."
        private const val H_CLASS = "com.tencent.wetype.plugin.hld.h"
        private const val Z_INTERFACE = "com.tencent.wetype.plugin.hld.utils.Z"
        private const val F_CLASS = "com.tencent.wetype.plugin.hld.F"
        private const val MODEL_T_CLASS = "com.tencent.wetype.plugin.hld.model.t"
        private const val CUSTOMEMOJI_B_CLASS =
            "com.tencent.wetype.plugin.hld.sticker.customemoji.b"

        /** 本会话决策改写是否命中过（K 改参的唯一依据）。 */
        @Volatile
        private var sessionRewritten = false

        /** 捕获到的 WxHldService 实例（提交换行与取版本号用）。 */
        @Volatile
        private var serviceRef: WeakReference<Any>? = null

        /** 真实版本号每进程只打一次。 */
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

        /** 服务实例还没捕获到就要求提交的提示只打一次。 */
        @Volatile
        private var noServiceLogged = false

        /** q 改写日志节流（同一进程最多 3 秒一行）。 */
        @Volatile
        private var lastRewriteLogAt = 0L

        /** q 入口诊断日志节流（同一进程最多 3 秒一行）。 */
        @Volatile
        private var lastQDiagLogAt = 0L

        /** c() 点按拦截侧错误只打一次。 */
        @Volatile
        private var cErrorLogged = false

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

        /** 从宿主资源里取字符串（按资源名解析，不硬编码文案）。 */
        private fun hostString(context: Context, name: String, fallback: String): String {
            return try {
                val id = context.resources.getIdentifier(name, "string", WETYPE_PACKAGE)
                if (id != 0) context.resources.getString(id) else fallback
            } catch (t: Throwable) {
                fallback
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

        /**
         * 捕获 WxHldService 实例：K / onStartInputView /
         * onFinishInput 的 thisObject 就是它。顺带把真实版本号
         * 打一次（这条路径每个输入会话必经，比等 K 靠谱）。
         */
        private fun captureService(obj: Any?) {
            if (obj == null) return
            if (serviceRef?.get() !== obj) {
                serviceRef = WeakReference(obj)
            }
            if (!versionLogged) {
                versionLogged = true
                try {
                    val ctx = obj as? Context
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
        }
    }

    /** 宿主 ClassLoader（从 WxHldService 反查）。 */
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

        installDecisionHook(hostCl, prefs, results)
        installKHook(hostCl, svc, prefs, results)
        installActionKeyHook(hostCl, svc, prefs, results)
        installSessionResetHooks(hostCl, svc, results)
        installLongPressHook(hostCl, prefs, results)
        installEnterBindHook(hostCl, prefs, results)
    }

    // ---------------------------------------------------------------- 决策类定位 + q 改写

    /**
     * 决策类结构判据（v1.0.3 搜寻定案）：父类是 plugin.hld.h、
     * 实现 utils.Z、且声明 q(Context, int) 返回 Pair 类
     * （kotlin.Pair 或混淆后的 *.n）。jadx 构建里是 utils.m1，
     * 设备构建里是 utils.l1，两边都靠这个判据命中，不写死类名。
     */
    private fun isDecisionClass(c: Class<*>): Boolean {
        return try {
            if (c.superclass?.name != H_CLASS) return false
            if (!collectInterfaceNames(c).contains(Z_INTERFACE)) return false
            val m = c.getDeclaredMethod(
                "q", Context::class.java, Int::class.javaPrimitiveType,
            )
            val rt = m.returnType.name
            rt == "kotlin.Pair" || rt.endsWith(".n")
        } catch (t: Throwable) {
            false
        }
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

    /**
     * 定位决策类：先试已知构建的两个名字（m1 / l1），都不中再
     * 经 ClassLoader 的 pathList → dexElements → DexFile.entries()
     * 枚举 utils 包顶层类逐个验判据。
     */
    private fun findDecisionClasses(hostCl: ClassLoader): List<Class<*>> {
        val found = LinkedHashSet<Class<*>>()
        for (name in listOf("${UTILS_PREFIX}l1", "${UTILS_PREFIX}m1")) {
            try {
                val c = Class.forName(name, false, hostCl)
                if (isDecisionClass(c)) {
                    found += c
                    log("diag decision class identified (known name): $name")
                }
            } catch (t: Throwable) {
                // 这个构建里没有这个名字，继续
            }
        }
        if (found.isNotEmpty()) return found.toList()
        val names = LinkedHashSet<String>()
        try {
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
        } catch (t: Throwable) {
            log("diag decision scan FAILED: ${t.javaClass.name}: ${t.message}")
            return emptyList()
        }
        log("diag decision scan: ${names.size} top-level utils classes enumerated")
        for (name in names) {
            val c = try {
                Class.forName(name, false, hostCl)
            } catch (t: Throwable) {
                continue
            }
            if (isDecisionClass(c)) {
                found += c
                log("diag decision class identified (scan): $name")
            }
        }
        return found.toList()
    }

    private fun installDecisionHook(
        hostCl: ClassLoader,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val qHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    rewriteEnterKey(param, prefs)
                } catch (t: Throwable) {
                    log("q rewrite FAILED: ${t.javaClass.name}: ${t.message}")
                }
            }
        }
        runHook("q", results) {
            val classes = findDecisionClasses(hostCl)
            if (classes.isEmpty()) {
                return@runHook "decision class not found" to 0
            }
            var hooked = 0
            var where = ""
            for (c in classes) {
                try {
                    XposedHelpers.findAndHookMethod(
                        c, "q",
                        Context::class.java, Int::class.javaPrimitiveType, qHook,
                    )
                    hooked++
                    where = c.name
                } catch (t: Throwable) {
                    log("q hook on ${c.name} FAILED: " +
                        "${t.javaClass.name}: ${t.message}")
                }
            }
            "exact on $where" to hooked
        }
    }

    /**
     * q() 返回值改写：换行态 → 发送态。v1.0.5 起每个出口前
     * 并入一行入口诊断。返回结构 Pair<Triple<文案1, 文案2,
     * 默认图标>, actionMode>。读写全走反射且不依赖混淆访问
     * 器名：v1.0.6 起字段按「运行时值的类型」认（lc.n 与其
     * Triple 泛型擦除后字段声明类型全是 Object，按声明类型
     * 认在 v1.0.5 真机 8/8 落空）——Pair 里 Number 值是
     * mode、另一个非空对象是 Triple；Triple 里两个 String
     * 值按声明序是文案 1/2、Boolean 值是图标旗。重建走各自
     * 的声明构造器、按字段声明序回填到原槽位。
     */
    private fun rewriteEnterKey(
        param: XC_MethodHook.MethodHookParam,
        prefs: XSharedPreferences,
    ) {
        // v1.0.5 入口诊断：先把现场攒齐（result 运行时类名、
        // mode 原值——读不到就写明卡在哪一步、Triple 两个
        // String 字段实值、宿主「换行」资源串实值、两者比对
        // 结论），每个 return 前把出口原因并进同一行打出，
        // 节流为同进程最多 3 秒一行。出口原因：rewritten /
        // label-mismatch / mode-not-2 / structure-unknown /
        // disabled（总开关关时）。
        var diagResult = "<unread: result null>"
        var diagMode = "<unread: no result>"
        var diagLabels = "<unread>"
        var diagNewline = "<unread>"
        var diagMatch = "n/a"
        fun diag(exit: String) {
            val now = System.currentTimeMillis()
            if (now - lastQDiagLogAt > 3000) {
                lastQDiagLogAt = now
                log("q diag called: result=$diagResult mode=$diagMode " +
                    "labels=$diagLabels newline=$diagNewline " +
                    "match=$diagMatch exit=$exit")
            }
        }

        val result = param.result
        if (result == null) {
            diag("structure-unknown")
            return
        }
        diagResult = result.javaClass.name
        val context = param.args.getOrNull(0) as? Context
        if (context == null) {
            diagMode = "<unread: no Context arg>"
            diag("structure-unknown")
            return
        }
        if (!enabled(prefs)) {
            diag("disabled")
            return
        }

        // v1.0.6：字段识别按运行时值的类型，不再按声明类型。
        // lc.n（混淆 kotlin.Pair）两字段声明类型都是 Object，
        // 旧写法在这里注定落空（v1.0.5 真机 8/8）。
        val pairFields = result.javaClass.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) }
        if (pairFields.size < 2) {
            diagMode = "<unread: pair has ${pairFields.size} instance fields>"
            diag("structure-unknown")
            return
        }
        pairFields.forEach { it.isAccessible = true }
        val pairValues = pairFields.map { it.get(result) }
        var modeIndex = -1
        var tripleIndex = -1
        for (i in pairValues.indices) {
            val v = pairValues[i]
            if (v is Number) {
                if (modeIndex < 0) modeIndex = i
            } else if (v != null) {
                if (tripleIndex < 0) tripleIndex = i
            }
        }
        if (modeIndex < 0) {
            diagMode = "<unread: no Number-valued field in pair>"
            diag("structure-unknown")
            return
        }
        if (tripleIndex < 0) {
            diagLabels = "<unread: no non-null object field in pair>"
            diag("structure-unknown")
            return
        }
        val mode = (pairValues[modeIndex] as Number).toInt()
        diagMode = mode.toString()
        if (mode != MODE_NEWLINE) {
            diag("mode-not-2")
            return
        }
        val triple = pairValues[tripleIndex]!!

        // Triple 同理按运行时值分类：两个 String 是文案（按
        // 字段声明序定 1/2）、一个 Boolean 是图标旗。
        val tripleFields = triple.javaClass.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) }
        if (tripleFields.size < 3) {
            diagLabels = "<unread: triple has ${tripleFields.size} instance fields>"
            diag("structure-unknown")
            return
        }
        tripleFields.forEach { it.isAccessible = true }
        val tripleValues = tripleFields.map { it.get(triple) }
        val stringIndices = tripleValues.indices
            .filter { tripleValues[it] is String }
        var iconIndex = -1
        for (i in tripleValues.indices) {
            if (tripleValues[i] is Boolean && iconIndex < 0) iconIndex = i
        }
        if (iconIndex < 0) {
            diagLabels = "<unread: no Boolean-valued field in triple>"
            diag("structure-unknown")
            return
        }
        if (stringIndices.size < 2) {
            diagLabels = "<unread: triple has ${stringIndices.size} String-valued fields>"
            diag("structure-unknown")
            return
        }
        val text1 = tripleValues[stringIndices[0]] as String
        val text2 = tripleValues[stringIndices[1]] as String
        diagLabels = "[$text1 | $text2]"

        // 只改真正的换行态：「完成」「确定」等同样 mode==2 的状态
        // 文案不是换行串，放过（宿主 B1 的确认态文案是「确认」）。
        val newlineStr = hostString(context, "newline", "换行")
        diagNewline = newlineStr
        diagMatch = if (text1 == newlineStr && text2 == newlineStr) {
            "match"
        } else {
            "mismatch"
        }
        if (diagMatch != "match") {
            diag("label-mismatch")
            return
        }

        // 动作模式照宿主自带发送分支的取法：私有 r()（1 或 3）。
        val actionMode = (XposedHelpers.callMethod(param.thisObject, "r")
            as? Number)?.toInt()
        if (actionMode == null) {
            diagMode = "$mode (r() did not return a Number)"
            diag("structure-unknown")
            return
        }
        if (actionMode == MODE_NEWLINE) {
            diagMode = "$mode (r() returned $MODE_NEWLINE)"
            diag("structure-unknown")
            return
        }

        val sendStr = hostString(context, "key_action_send", "发送")
        // 重建按字段声明序回填：Triple 的两个 String 槽换发送
        // 串、其余槽（含图标旗）回原值；Pair 的 Triple 槽放新
        // Triple、mode 槽放 actionMode、其余槽回原值。
        val newTripleValues = Array<Any?>(tripleValues.size) { i ->
            if (i == stringIndices[0] || i == stringIndices[1]) {
                sendStr
            } else {
                tripleValues[i]
            }
        }
        val tripleCtor = triple.javaClass.declaredConstructors
            .firstOrNull { it.parameterTypes.size == tripleValues.size }
        if (tripleCtor == null) {
            diag("structure-unknown")
            return
        }
        tripleCtor.isAccessible = true
        val newTriple = tripleCtor.newInstance(*newTripleValues)
        val newPairValues = Array<Any?>(pairValues.size) { i ->
            when (i) {
                modeIndex -> actionMode
                tripleIndex -> newTriple
                else -> pairValues[i]
            }
        }
        val pairCtor = result.javaClass.declaredConstructors
            .firstOrNull { it.parameterTypes.size == pairValues.size }
        if (pairCtor == null) {
            diag("structure-unknown")
            return
        }
        pairCtor.isAccessible = true
        param.result = pairCtor.newInstance(*newPairValues)
        sessionRewritten = true
        diag("rewritten")
        val now = System.currentTimeMillis()
        if (now - lastRewriteLogAt > 3000) {
            lastRewriteLogAt = now
            log("enter key: newline -> send " +
                "(decision=${param.thisObject.javaClass.name}, " +
                "mode $MODE_NEWLINE -> $actionMode)")
        }
    }

    // ---------------------------------------------------------------- K 改参 + 服务捕获

    private fun installKHook(
        hostCl: ClassLoader,
        svc: Class<*>?,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val kHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                captureService(param.thisObject)
                try {
                    if (param.args.size != 2) return
                    val original = (param.args[0] as? Number)?.toInt() ?: return
                    log("K actionType=$original forceRealEdit=${param.args[1]}")
                    // AI 输入框卡点：声明 NONE/UNSPECIFIED 的编辑器 t() 给 1，
                    // K 原样 performEditorAction 会空转。仅本会话决策改写命中过
                    // 才改参，避免影响宿主自己的正常派发。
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

    // ---------------------------------------------------------------- 点按分发拦截（v1.0.7）

    /**
     * 回车键点按的真正分发在 WxHldService.c()（宿主自带日志名
     * handleActionKey，4.0.2 真源码定案）：它不读 q 的返回值，
     * 而是拿当前 EditorInfo 用 F.j/F.g/F.d 重算——多行编辑器
     * （IME_FLAG_NO_ENTER_ACTION）且宿主发送门控不过时直接走
     * d() 提交 "\n"，这正是 q 改写命中的同一批编辑器（s() 里
     * mode=2+换行文案只产生于 zJ && !zG）；K 只在 zJ && zG 或
     * 编辑器自带 action（2..7）时才被 c() 调用，所以改键面、
     * 改 K 参数都到不了点按。这里在 c() 入口按宿主自己的判定
     * 镜像拦截：命中时跳过原方法、按宿主自家发送分支的同款
     * 参数调 K(4, false)（iD∈{0,1} 时宿主 z 恒为 false）。
     * 任一反射环节失败一律放行原方法（fail-open = 宿主原行为）。
     */
    private fun installActionKeyHook(
        hostCl: ClassLoader,
        svc: Class<*>?,
        prefs: XSharedPreferences,
        results: MutableList<String>,
    ) {
        val cHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    if (!enabled(prefs)) return
                    val service = param.thisObject ?: return
                    val ei = XposedHelpers.getObjectField(service, "mAttribute")
                        as? EditorInfo ?: return
                    val fClass = XposedHelpers.findClass(F_CLASS, hostCl)
                    val noEnterAction = XposedHelpers.callStaticMethod(
                        fClass, "j", ei) as? Boolean ?: return
                    if (!noEnterAction) return
                    val hostSend = XposedHelpers.callStaticMethod(
                        fClass, "g", ei) as? Boolean ?: return
                    if (hostSend) return
                    val action = (XposedHelpers.callStaticMethod(
                        fClass, "d", ei) as? Number)?.toInt() ?: return
                    if (action != 0 && action != 1) return
                    // 宿主在这条分支里对 F.m 例外名单（百度翻译）是
                    // 直接 return、什么都不做，镜像之。
                    val pkg = ei.packageName?.toString()
                    if (pkg != null) {
                        val excluded = XposedHelpers.callStaticMethod(
                            fClass, "m", pkg) as? Boolean ?: return
                        if (excluded) return
                    }
                    // 自定义短语 / 自定义表情模式下动作键是「完成 /
                    // 保存」，不是回车，宿主在换行分支之前就已
                    // return，排除。
                    if (hostSpecialMode(hostCl)) return
                    // 命中：跳过原 c()，走宿主自己的发送执行。
                    param.setResult(null)
                    log("action key c(): newline -> send " +
                        "(pkg=$pkg, imeAction=$action)")
                    XposedHelpers.callMethod(service, "K", IME_ACTION_SEND, false)
                } catch (t: Throwable) {
                    if (!cErrorLogged) {
                        cErrorLogged = true
                        log("c hook FAILED (muted after this): " +
                            "${t.javaClass.name}: ${t.message}")
                    }
                }
            }
        }
        runHook("c:actionKey", results) {
            val service = svc ?: XposedHelpers.findClass(SERVICE_CLASS, hostCl)
            try {
                XposedHelpers.findAndHookMethod(service, "c", cHook)
                "exact" to 1
            } catch (t: Throwable) {
                log("c exact FAILED (${t.javaClass.simpleName}: ${t.message}); " +
                    "fall back to hookAllMethods")
                val hooked = XposedBridge.hookAllMethods(service, "c", cHook)
                "allMethods" to hooked.size
            }
        }
    }

    /**
     * 宿主特殊模式判定（自定义短语 model.t#o、自定义表情
     * customemoji.b#y）：任一为真时动作键不是回车。单个模式
     * 解析失败按「不在该模式」处理——外层还有 zJ / !zG /
     * iD∈{0,1} 三道门，且拦截本体失败时外层 try/catch 会
     * fail-open 放行原方法。
     */
    private fun hostSpecialMode(hostCl: ClassLoader): Boolean {
        try {
            val tClass = XposedHelpers.findClass(MODEL_T_CLASS, hostCl)
            val tInst = XposedHelpers.getStaticObjectField(tClass, "a")
            if (tInst != null &&
                (XposedHelpers.callMethod(tInst, "o") as? Boolean) == true
            ) {
                return true
            }
        } catch (t: Throwable) {
            // 解析不到就当不在该模式
        }
        try {
            val bClass = XposedHelpers.findClass(CUSTOMEMOJI_B_CLASS, hostCl)
            val bInst = XposedHelpers.getStaticObjectField(bClass, "a")
            if (bInst != null &&
                (XposedHelpers.callMethod(bInst, "y") as? Boolean) == true
            ) {
                return true
            }
        } catch (t: Throwable) {
            // 同上
        }
        return false
    }

    // ---------------------------------------------------------------- 会话复位 + 服务捕获

    private fun installSessionResetHooks(
        hostCl: ClassLoader,
        svc: Class<*>?,
        results: MutableList<String>,
    ) {
        val resetHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                captureService(param.thisObject)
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
     * 提交一个换行。提交对象是捕获到的 WxHldService 实例
     * （K / onStartInputView / onFinishInput 回调里捕获），
     * 不再找静态 INSTANCE/Companion（运行时不存在，v1.0.3
     * 就死在这里）。
     *
     * v1.0.5 换序 + 全程留痕：v1.0.4 首选的宿主 j 接口反射
     * 调用无异常、日志打了 committed，文本却没落地——invoke
     * 返回值当时被丢弃、命中的方法签名也没打，无从分辨是
     * 调错了重载还是宿主内部吞了；而纯 InputConnection
     * .commitText 这条路四版从未真正跑到过（v1.0.3 结构
     * 不可达、v1.0.4 只在 j 抛异常时才兜底、j 没抛）。本版
     * 先走 service.getCurrentInputConnection().commitText
     * ("\n", 1)，打日志记其布尔返回值，true 即成功返回；
     * false/异常再走宿主 j 路径，且 j 路径先把命中方法的
     * 完整签名（declaringClass 名 + 两参数类型名）打一行
     * 再 invoke，invoke 后按返回值与异常情况如实打结果行。
     * wa.a 仍用其 Kotlin 默认参数合成构造器
     * (boolean, X, int, marker) + mask=2 构造。
     */
    private fun commitNewLine(): Boolean {
        val service = serviceRef?.get()
        if (service == null) {
            if (!noServiceLogged) {
                noServiceLogged = true
                log("commitNewLine: no WxHldService instance captured yet")
            }
            return false
        }
        // 首选：公开 InputConnection（四版里从未真正跑到过这条路）
        try {
            val ic = XposedHelpers.callMethod(service, "getCurrentInputConnection")
            if (ic == null) {
                log("commitNewLine via InputConnection: " +
                    "getCurrentInputConnection() returned null")
            } else {
                val ok = XposedHelpers.callMethod(ic, "commitText", "\n", 1)
                    as? Boolean
                log("commitNewLine via InputConnection: commitText -> $ok")
                if (ok == true) return true
            }
        } catch (t: Throwable) {
            log("commitNewLine via InputConnection FAILED: " +
                "${t.javaClass.name}: ${t.message}")
        }
        // 兜底：宿主提交接口 j(CharSequence, wa.a)，全程留痕
        return try {
            val candidates = findCommitMethods(service.javaClass)
            if (candidates.isEmpty()) {
                log("commitNewLine: no j(CharSequence, *) method on service")
            }
            var invoked = false
            for (jm in candidates) {
                val params = buildCommitParams(jm.parameterTypes[1])
                if (params == null) continue
                log("commitNewLine via host j: invoking " +
                    "${jm.declaringClass.name}#${jm.name}" +
                    "(${jm.parameterTypes[0].name}, " +
                    "${jm.parameterTypes[1].name})")
                jm.isAccessible = true
                val ret = jm.invoke(service, "\n", params)
                invoked = true
                log("commitNewLine via host j: returned $ret")
                break
            }
            invoked
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)
                ?.targetException
            log("commitNewLine via host j FAILED: " +
                "${t.javaClass.name}: ${t.message}" +
                if (cause != null) {
                    " (cause: ${cause.javaClass.name}: ${cause.message})"
                } else {
                    ""
                })
            false
        }
    }

    /** 在服务类及其父类、接口上找全部 j(CharSequence, X) 形状的方法。 */
    private fun findCommitMethods(cls: Class<*>): List<Method> {
        val out = mutableListOf<Method>()
        var c: Class<*>? = cls
        while (c != null) {
            for (m in c.declaredMethods) {
                if (isCommitShape(m)) out += m
            }
            for (i in c.interfaces) {
                for (m in i.declaredMethods) {
                    if (isCommitShape(m)) out += m
                }
                for (j in i.interfaces) {
                    for (m in j.declaredMethods) {
                        if (isCommitShape(m)) out += m
                    }
                }
            }
            c = c.superclass
        }
        return out
    }

    private fun isCommitShape(m: Method): Boolean {
        return m.name == "j" && m.parameterTypes.size == 2 &&
            m.parameterTypes[0] == CharSequence::class.java
    }

    /**
     * 构造 wa.a（CommitTextExtraParams）：先试 Kotlin 默认参数
     * 合成构造器 (boolean, X, int, DefaultConstructorMarker)，
     * mask=2 表示第二个参数取默认值；再试普通 (boolean, X)
     * 构造器（X 是枚举就给第一个常量，否则给 null——宿主对
     * from 有非空检查，给 null 会抛，调用方会落到兜底）。
     */
    private fun buildCommitParams(paramClass: Class<*>): Any? {
        for (ctor in paramClass.declaredConstructors) {
            val pt = ctor.parameterTypes
            if (pt.size == 4 &&
                pt[0] == Boolean::class.javaPrimitiveType &&
                pt[2] == Int::class.javaPrimitiveType
            ) {
                ctor.isAccessible = true
                return ctor.newInstance(true, null, 2, null)
            }
        }
        for (ctor in paramClass.declaredConstructors) {
            val pt = ctor.parameterTypes
            if (pt.size == 2 && pt[0] == Boolean::class.javaPrimitiveType) {
                val second: Any? = if (pt[1].isEnum) {
                    pt[1].enumConstants?.firstOrNull()
                } else {
                    null
                }
                ctor.isAccessible = true
                return ctor.newInstance(true, second)
            }
        }
        return null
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
