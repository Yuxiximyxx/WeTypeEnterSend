# WeTypeEnterSend 微信输入法回车发送（全局）

LSPosed 模块：让微信输入法（WeType）在**所有应用**里短按回车直接发送、长按回车换行。

微信输入法自带的「回车键发送」开关只对微信 / QQ / 企业微信生效（宿主判断写死），
其他应用里回车还是换行。本模块 hook 回车键的文案/动作决策点，把宿主自己的
发送决策扩到全局：键面进入发送态，短按走输入法自带的 performEditorAction
发送通道，长按换行是键面发送态的既有行为。

- 适配：微信输入法 4.0.1（versionCode 59201），版本不符只打日志不改动
- 作用域：仅 `com.tencent.wetype`
- 设置页：总开关（默认开，XSharedPreferences 直供、改完即生效）
- 日志：LSPosed 日志搜 `[EnterSend]`

使用：LSPosed 勾选作用域后强停一次微信输入法（或软重启）即可。
