package app.babymon.tv.android

import app.babymon.tv.BuildConfig

/** На чём запущено приложение: приставка с пультом или телефон с сенсорным экраном (выбирается сборкой). */
object Platform {
    val tv: Boolean = BuildConfig.IS_TV
    val phone: Boolean = !tv

    /** «пультом» / «пальцем» и т.п. — подписи под устройство. */
    fun pick(tvText: String, phoneText: String) = if (tv) tvText else phoneText

}
