package app.babymon.tv.core

/** Журнал без привязки к платформе: Android направляет его в logcat, Mac — в файл и консоль. */
object Logger {
    enum class Level { I, W, E }
    @Volatile var sink: (Level, String, String, Throwable?) -> Unit = { l, tag, msg, t ->
        println("$l/$tag: $msg"); t?.printStackTrace()
    }
    fun i(tag: String, msg: String) = sink(Level.I, tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = sink(Level.W, tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = sink(Level.E, tag, msg, t)
}

/** Монотонное время, мс (для пауз и интервалов; не зависит от перевода часов). */
fun monoMs(): Long = System.nanoTime() / 1_000_000
