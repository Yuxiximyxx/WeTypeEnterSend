package io.github.yuxiximyxx.wetypeentersend

import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 微信输入法「回车发送 · 全局版」（v1.0.0）。
 *
 * 背景（2026-12-02 调研定案）：微信输入法自带「回车键发送」开关
 * 只对微信 / QQ / 企业微信生效——宿主判断写死在第三方适配层里，
 * 其他应用（Telegram、短信、笔记等）的回车行为完全由各应用的
 * EditorInfo 决定。本模块把宿主自己的发送决策扩到所有宿主：
 * 短按回车 = 发送，长按 = 换行（长按是键面处于发送态时微信输入法
 * 自带的既有行为，本模块不碰触摸管线、只让键面进入发送态）。
 *
 * 挂点（WeType 4.0.1 / versionCode 59201，混淆名只对这一版有效）：
 * - com.tencent.wetype.plugin.hld.utils.m1.q(Context, int)：
 *   回车键的「文案 + 动作模式」决策点，返回
 *   Pair<Triple<文案1, 文案2, 是否默认图标>, actionMode>，
 *   actionMode == 2 表示换行。原厂逻辑里只有当宿主是腾讯系且
 *   自带开关打开时，s() 才会把模式改成 r() 的动作模式并把文案
 *   换成「发送」；本模块在 q() 返回后做同一件事、对所有宿主：
 *   结果确为换行态（mode == 2 且两处文案都是宿主的「换行」
 *   资源串）时，把三元组文案改成宿主的「发送」资源串、模式
 *   改成反射调用私有 r() 的返回值。键面随即进入发送态，短按
 *   走宿主自己的 performEditorAction 发送通道，长按换行由
 *   键面发送态的既有触摸路径提供。
 *   两处文案都必须是「换行」串才改写——这是为了放过同样以
 *   mode == 2 出现的「完成」「确定」等非换行状态（它们文案
 *   不是换行串），不属于回车换行、不该变发送。
 * - com.tencent.wetype.plugin.hld.WxHldService.K(int, boolean)：
 *   发送执行点，本版只在入口打诊断日志记录 actionType 实参，
 *   用来核对各宿主实际收到的动作，不改参数。
 *
 * 红线：不在 InputConnection 层拦 commitText("\n")——多行粘贴
 * 逐行提交 "\n"，拦了会大面积误伤。
 *
 * 配置：总开关走 XSharedPreferences（entersend / enabled，
 * 默认开），只有微信输入法一个进程读，设置页改完即生效。
 * 版本门控：先核 WeType versionCode == 59201，不符只打一行
 * 日志、全部 hook 惰性化（混淆名随版本变，不能盲改）。
 *
 * 日志统一前缀 [EnterSend]，走 XposedBridge.log（进 LSPosed
 * 导出日志）。全部异常吞掉，绝不崩宿主。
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

        @Volatile
        private var versionState = 0 // 0 未核 / 1 符合 / -1 不符

        @Volatile
        private var versionWarned = false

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

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != WETYPE_PACKAGE) return
        try {
            install(lpparam)
        } catch (t: Throwable) {
            log("install FAILED: ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val prefs = XSharedPreferences(MODULE_PACKAGE, PREFS_NAME)
        val cl = lpparam.classLoader

        // 主挂点：回车键决策 m1.q(Context, int)
        val m1Class = XposedHelpers.findClass(
            "com.tencent.wetype.plugin.hld.utils.m1", cl,
        )
        XposedHelpers.findAndHookMethod(
            m1Class, "q",
            Context::class.java, Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        rewriteEnterKey(param, prefs)
                    } catch (t: Throwable) {
                        log("q rewrite FAILED: ${t.javaClass.name}: ${t.message}")
                    }
                }
            },
        )

        // 诊断挂点：发送执行 WxHldService.K(int, boolean)，只打日志
        val serviceClass = XposedHelpers.findClass(
            "com.tencent.wetype.plugin.hld.WxHldService", cl,
        )
        XposedHelpers.findAndHookMethod(
            serviceClass, "K",
            Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val ctx = param.thisObject as? Context ?: return
                        if (!versionOk(ctx)) return
                        log("K actionType=${param.args[0]} forceRealEdit=${param.args[1]}")
                    } catch (t: Throwable) {
                        // 诊断日志失败不影响宿主
                    }
                }
            },
        )

        log("hooks installed in $WETYPE_PACKAGE (module ${BuildConfig.VERSION_NAME})")
    }

    /**
     * q() 返回值改写：换行态 → 发送态。
     * 返回结构 Pair<Triple<文案1, 文案2, 默认图标>, actionMode>，
     * 混淆运行时里 Pair 取值 f()/g()、Triple 取值 g()/h()/i()
     * （与宿主自己的消费方 N.z3 的读法一致）。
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
        log("enter key: newline -> send (actionMode=$actionMode)")
    }
}
