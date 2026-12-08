package dev.dpvr.g5.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 共通 Snackbar の置き場（§3 U4-①）。AppScaffold が 1 つだけ提供し、各画面は独自 SnackbarHost / Toast を廃止してこれを使う。
 * Preview など未提供時は捨て先の SnackbarHostState を返す（クラッシュさせない）。
 */
val LocalSnackbarHostState = staticCompositionLocalOf { SnackbarHostState() }

/** 画面遷移の受け口（§3 U4-①）。AppScaffold が NavController を注入し、画面はルート文字列だけを渡す。 */
val LocalAppNavigate = staticCompositionLocalOf<(String) -> Unit> { {} }

/** 静的ショートカット（res/xml/shortcuts.xml）の Intent action。MainActivity が分岐する。 */
object AppShortcut {
    const val PHOTO = "dev.dpvr.g5.action.PHOTO"
    const val AI = "dev.dpvr.g5.action.AI"
}

/** Compose から Activity を取り出す（CDM の関連付け画面は Activity が要る）。§3 U13: ここが唯一の定義。 */
tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
