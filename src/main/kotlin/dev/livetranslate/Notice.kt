package dev.livetranslate

/**
 * A player-facing status line. [key] is a translation key from
 * the files in `assets/pv-addon-livetranslate/lang`, so no UI text is hardcoded in the engines.
 * PROGRESS notices replace each other in the action bar; the others go to chat.
 */
data class Notice(val key: String, val args: List<Any> = emptyList(), val kind: Kind = Kind.INFO) {
    enum class Kind { PROGRESS, INFO, WARNING }

    companion object {
        fun progress(key: String, vararg args: Any) = Notice(key, args.toList(), Kind.PROGRESS)
        fun info(key: String, vararg args: Any) = Notice(key, args.toList(), Kind.INFO)
        fun warning(key: String, vararg args: Any) = Notice(key, args.toList(), Kind.WARNING)
    }
}

/** Callback used by everything that reports status to the player. */
fun interface NoticeSink {
    fun notice(notice: Notice)

    companion object {
        val NONE = NoticeSink { }
    }
}
