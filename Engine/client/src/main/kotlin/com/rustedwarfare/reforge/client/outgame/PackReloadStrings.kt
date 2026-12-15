package com.rustedwarfare.reforge.client.outgame

import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings

internal object PackReloadStrings {
    val zh = mapOf(
        "reload" to "完整重载",
        "cancel" to "取消重载",
        "cancelled" to "重载已取消，保留原内容",
        "reserved" to "外部包不能使用内置包标识 reforge:core",
        "saveFailed" to "无法保存包设置，请检查写入权限和启动参数",
        "sandbox" to "重载并重建包场景",
        "next" to "下一页",
        "busy" to "正在重新读取全部内容包",
        "kept" to "重载失败，保留原内容",
        "order" to "生效顺序",
        "chosen" to "选择顺序",
        "source" to "单位来源",
        "hint" to "请检查声明并完整重载",
        "conflict" to "冲突",
        "resolve" to "检查依赖和显式覆盖目标",
        "empty" to "先启用一个内容包",
        "skipped" to "已跳过关联检查",
        "warn" to "显式覆盖",
        "unsupported" to "不支持",
        "error" to "错误",
        "base" to "内置基础玩法包",
        "topology" to "依赖优先，显式覆盖",
        "invalid" to "请检查路径和沙盒地图",
        "missing" to "请启用所需依赖并排除循环",
        "sandboxFail" to "重载失败，请在包管理查看详情",
        "fingerprint" to "内容指纹",
    )
    val en = mapOf(
        "reload" to "Reload all",
        "cancel" to "Cancel",
        "cancelled" to "Cancelled. Kept active content",
        "reserved" to "External packs cannot use the built-in ID reforge:core",
        "saveFailed" to "Cannot save pack settings. Check write access and launch options",
        "sandbox" to "Reload pack scene",
        "next" to "Next",
        "busy" to "Reading all content packs",
        "kept" to "Reload failed. Kept active content",
        "order" to "Effective order",
        "chosen" to "Selected order",
        "source" to "Unit source",
        "hint" to "Check the declaration and reload",
        "conflict" to "Conflict",
        "resolve" to "Check dependencies and replacement targets",
        "empty" to "Enable a content pack first",
        "skipped" to "Skipped checks",
        "warn" to "Explicit override",
        "unsupported" to "Unsupported",
        "error" to "Error",
        "base" to "Built-in gameplay content",
        "topology" to "Dependencies first",
        "invalid" to "Check the path and sandbox map",
        "missing" to "Enable dependencies and remove cycles",
        "sandboxFail" to "Reload failed. Check content packs",
        "fingerprint" to "Fingerprint",
    )
    val preload = zh.values + en.values

    operator fun get(key: String): String = (if (UiStrings.currentLanguage == UiLanguage.ZH) zh else en).getValue(key)
}
