package io.github.yuxiximyxx.wetypeentersend

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 设置页（MIUIX）：一个总开关 + 状态说明。
 *
 * 总开关写本地 SharedPreferences（entersend / enabled，默认开），
 * 微信输入法进程里的 hook 用 XSharedPreferences 读同一份配置，
 * 改完即生效、不用重启输入法。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        run { window.statusBarColor = 0x00000000 }
        setContent {
            val dark = isSystemInDarkTheme()
            val view = LocalView.current
            SideEffect {
                runCatching {
                    val act = view.context as? Activity
                    val w = act?.window ?: return@runCatching
                    val ctl = WindowCompat.getInsetsController(w, view)
                    ctl.isAppearanceLightStatusBars = !dark
                    ctl.isAppearanceLightNavigationBars = !dark
                }
            }
            val controller = remember(dark) {
                ThemeController(if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light)
            }
            MiuixTheme(controller = controller) { SettingsScreen() }
        }
    }
}

private const val PREFS_NAME = "entersend"
private const val KEY_ENABLED = "enabled"
private const val WETYPE_PACKAGE = "com.tencent.wetype"

private fun installedVersion(context: Context, pkg: String): String? {
    return try {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(pkg, 0)
        info.versionName
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    val prefs = remember {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    var enabled by remember { mutableStateOf(prefs.getBoolean(KEY_ENABLED, true)) }
    val wetypeVersion = remember { installedVersion(context, WETYPE_PACKAGE) }

    Scaffold(
        containerColor = MiuixTheme.colorScheme.background,
        topBar = {
            SmallTopAppBar(title = "微信输入法回车发送")
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            SmallTitle(text = "开关")
            Card(modifier = Modifier.fillMaxWidth()) {
                SuperSwitch(
                    title = "回车键发送（全局）",
                    summary = "开：所有应用里短按回车直接发送、长按回车换行；关：恢复微信输入法原行为",
                    checked = enabled,
                    onCheckedChange = { newValue ->
                        enabled = newValue
                        prefs.edit().putBoolean(KEY_ENABLED, newValue).apply()
                    },
                )
            }

            Spacer(Modifier.height(16.dp))
            SmallTitle(text = "状态")
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "微信输入法：" + (wetypeVersion?.let { "$it（适配 4.0.2 · 运行时结构定位）" }
                            ?: "未安装"),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(text = "本模块：${BuildConfig.VERSION_NAME}")
                }
            }

            Spacer(Modifier.height(16.dp))
            SmallTitle(text = "使用前")
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "1. 在 LSPosed 里给本模块勾选作用域「微信输入法」；\n" +
                            "2. 强停一次微信输入法（或软重启），让 hook 进进程；\n" +
                            "3. 之后在任意应用里点开输入框：回车键应显示「发送」，短按发送、长按换行。",
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            SmallTitle(text = "说明")
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "微信输入法自带的「回车键发送」开关只对微信、QQ、企业微信生效，" +
                            "本模块把同一套发送决策扩到所有应用：回车键进入发送态，发送走输入法" +
                            "自己的通道，长按仍是换行。笔记、文档这类多行编辑器里回车同样会变" +
                            "发送、换行用长按，这是「全局生效」的代价。\n\n" +
                            "适配微信输入法 4.0.2：决策点按运行时结构定位、不写死类名，" +
                            "结构对不上时模块只打日志、不做改动。" +
                            "排查日志：LSPosed 日志里搜 [EnterSend]。",
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
