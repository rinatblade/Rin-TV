package ru.rin.tv

import android.content.Context
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Typeface
import android.graphics.Typeface as AndroidTypeface

class RinFont(val title: String, val file: String)

/** 20 шрифтов с поддержкой кириллицы. Файлы кладутся в assets/fonts при сборке. */
val RinFonts: List<RinFont> = listOf(
    RinFont("Roboto", "roboto"),
    RinFont("PT Sans", "pt_sans"),
    RinFont("PT Serif", "pt_serif"),
    RinFont("Open Sans", "open_sans"),
    RinFont("Noto Serif", "noto_serif"),
    RinFont("Montserrat", "montserrat"),
    RinFont("Oswald", "oswald"),
    RinFont("Ubuntu", "ubuntu"),
    RinFont("Lora", "lora"),
    RinFont("Playfair Display", "playfair"),
    RinFont("Merriweather", "merriweather"),
    RinFont("Exo 2", "exo2"),
    RinFont("Comfortaa", "comfortaa"),
    RinFont("Jura", "jura"),
    RinFont("Russo One", "russo_one"),
    RinFont("Marck Script", "marck_script"),
    RinFont("Philosopher", "philosopher"),
    RinFont("Neucha", "neucha"),
    RinFont("Pacifico", "pacifico"),
    RinFont("Rubik", "rubik")
)

object FontCache {
    private val map = HashMap<String, FontFamily>()

    fun get(ctx: Context, f: RinFont): FontFamily = map.getOrPut(f.file) {
        try {
            FontFamily(Typeface(AndroidTypeface.createFromAsset(ctx.assets, "fonts/${f.file}.ttf")))
        } catch (e: Exception) {
            FontFamily.Default
        }
    }
}
