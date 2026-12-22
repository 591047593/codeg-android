package app.codeg.android.shell.display

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import java.util.Locale

/** Per-app language options synced with Android's system LocaleManager. */
internal enum class AppLanguage(val tag: String?) {
    SYSTEM(null),
    ZH_CN("zh-CN"),
    EN("en"),
}

internal fun currentAppLanguage(context: Context): AppLanguage {
    val locales = runCatching {
        context.getSystemService(LocaleManager::class.java)?.applicationLocales
    }.getOrNull()
    if (locales == null || locales.isEmpty) return AppLanguage.SYSTEM
    val primary = locales[0] ?: return AppLanguage.SYSTEM
    return when (primary.language.lowercase(Locale.ROOT)) {
        "zh" -> AppLanguage.ZH_CN
        else -> AppLanguage.EN
    }
}

internal fun setAppLanguage(context: Context, language: AppLanguage) {
    val manager = context.getSystemService(LocaleManager::class.java) ?: return
    manager.applicationLocales = if (language.tag == null) {
        LocaleList.getEmptyLocaleList()
    } else {
        LocaleList.forLanguageTags(language.tag)
    }
}
