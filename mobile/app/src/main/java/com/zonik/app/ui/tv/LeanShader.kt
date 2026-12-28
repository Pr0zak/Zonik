package com.zonik.app.ui.tv

/**
 * Smaller versions of a world's shader, with the parts it is not using left out.
 *
 * Every world can carry weather, a colour style, a live picture as its sky or skin, billboards,
 * the gate ring, fog between worlds, a bend and a wipe. Each is skipped when it is off, but on a
 * small GPU the code still costs: it takes up registers and the instruction cache. On the
 * Chromecast (Mali-G31) leaving out what is off made the worlds 14 to 40% faster.
 *
 * What lasts a whole visit is kept or left out by a bit each ([WEATHER], [STYLE], [LIVE]). What
 * comes and goes within one (billboard, gate, fog, bend, wipe) is always left out; while any of
 * it shows, the full shader draws. Both draw the same picture.
 */
internal object LeanShader {
    const val WEATHER = 1
    const val STYLE = 2
    const val LIVE = 4
    private const val KINDS = 8

    /** The world [e]'s shader with only the parts in [keep]. */
    fun source(e: DemoEffect, keep: Int): String = buildString {
        append("#define NO_EXTRAS\n")
        if (keep and WEATHER == 0) append("#define NO_WEATHER\n")
        if (keep and STYLE == 0) append("#define NO_STYLE\n")
        if (keep and LIVE == 0) append("#define NO_LIVE\n")
        append(e.fragmentShader)
    }

    /** The pass that puts the picture on the screen, without the moments' looks and the wipes. */
    val blit: String get() = "#define NO_EXTRAS\n$BLIT_FRAGMENT"

    fun keep(weather: Boolean, style: Boolean, live: Boolean): Int =
        (if (weather) WEATHER else 0) or (if (style) STYLE else 0) or (if (live) LIVE else 0)

    /** One number for a world and what it keeps, and back. */
    fun key(e: DemoEffect, keep: Int): Int = e.ordinal * KINDS + keep
    fun effectOf(key: Int): DemoEffect = DemoEffect.entries[key / KINDS]
    fun keepOf(key: Int): Int = key % KINDS
}
