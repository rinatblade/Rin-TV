package ru.rin.tv

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** texture: 0 точки, 1 диагональ, 2 сетка, 3 карбон, 4 строки, 5 сетка-ромб */
class RinTheme(
    val name: String,
    val bg1: Long,
    val bg2: Long,
    val surface: Long,
    val accent: Long,
    val text: Long,
    val texture: Int
) {
    val cBg1 get() = Color(bg1 or 0xFF000000)
    val cBg2 get() = Color(bg2 or 0xFF000000)
    val cSurface get() = Color(surface or 0xFF000000)
    val cAccent get() = Color(accent or 0xFF000000)
    val cText get() = Color(text or 0xFF000000)
}

val RinThemes: List<RinTheme> = listOf(
    RinTheme("Графит", 0x15171A, 0x0B0C0E, 0x23262B, 0xFF9F1C, 0xECECEC, 3),
    RinTheme("Карбон", 0x101112, 0x050505, 0x1E2022, 0x35C4F0, 0xEDEDED, 3),
    RinTheme("Чёрный бархат", 0x120E14, 0x050306, 0x241B28, 0xC77DFF, 0xF1E9F5, 0),
    RinTheme("Сталь", 0x1B2026, 0x0D1014, 0x2A323B, 0x7FB2E5, 0xE6EBF0, 1),
    RinTheme("Ночной лес", 0x0F1A14, 0x050A07, 0x1B2B22, 0x4ADE80, 0xE4F0E8, 4),
    RinTheme("Бордо", 0x1E0F14, 0x0A0508, 0x321A22, 0xF25C78, 0xF5E6EA, 5),
    RinTheme("Глубокий океан", 0x0A1722, 0x040A10, 0x15283A, 0x38BDF8, 0xE3EEF7, 4),
    RinTheme("Бронза", 0x1C150D, 0x0A0704, 0x2F2418, 0xE0A458, 0xF3EADF, 1),
    RinTheme("Обсидиан", 0x0D0D10, 0x000000, 0x1A1A20, 0xA3A3FF, 0xEAEAF2, 2),
    RinTheme("Пурпурная ночь", 0x170F26, 0x07040E, 0x2A1B45, 0xFF6EC7, 0xF2E8FA, 0),
    RinTheme("Асфальт", 0x191A1C, 0x0A0A0B, 0x2B2D30, 0xFFD43B, 0xEFEFEF, 5),
    RinTheme("Хвоя", 0x0C1B1B, 0x040B0B, 0x173030, 0x2DD4BF, 0xE2F2F0, 1),
    RinTheme("Кофе", 0x1D1612, 0x0B0806, 0x32261E, 0xD9A066, 0xF2E9E2, 0),
    RinTheme("Индиго", 0x10132B, 0x04050F, 0x1D2250, 0x818CF8, 0xE8EAFB, 2),
    RinTheme("Дым", 0x1A1A1A, 0x080808, 0x2C2C2C, 0xFB7185, 0xEDEDED, 4)
)

/** Тонкая фактура поверх фона темы. */
fun Modifier.texture(kind: Int, color: Color): Modifier = drawBehind {
    val line = 1.dp.toPx()
    when (kind) {
        0 -> {
            val step = 14.dp.toPx()
            val r = 1.1.dp.toPx()
            var y = step / 2
            while (y < size.height) {
                var x = step / 2
                while (x < size.width) {
                    drawCircle(color, r, Offset(x, y))
                    x += step
                }
                y += step
            }
        }
        1 -> {
            val step = 12.dp.toPx()
            var x = -size.height
            while (x < size.width) {
                drawLine(color, Offset(x, size.height), Offset(x + size.height, 0f), line)
                x += step
            }
        }
        2 -> {
            val step = 24.dp.toPx()
            var x = 0f
            while (x < size.width) {
                drawLine(color, Offset(x, 0f), Offset(x, size.height), line)
                x += step
            }
            var y = 0f
            while (y < size.height) {
                drawLine(color, Offset(0f, y), Offset(size.width, y), line)
                y += step
            }
        }
        3 -> {
            val step = 10.dp.toPx()
            var j = 0
            var y = 0f
            while (y < size.height) {
                var i = 0
                var x = 0f
                while (x < size.width) {
                    if ((i + j) % 2 == 0) drawRect(color, Offset(x, y), Size(step, step))
                    x += step
                    i++
                }
                y += step
                j++
            }
        }
        4 -> {
            val step = 5.dp.toPx()
            var y = 0f
            while (y < size.height) {
                drawLine(color, Offset(0f, y), Offset(size.width, y), line * 0.7f)
                y += step
            }
        }
        else -> {
            val step = 18.dp.toPx()
            var x = -size.height
            while (x < size.width) {
                drawLine(color, Offset(x, size.height), Offset(x + size.height, 0f), line * 0.7f)
                drawLine(color, Offset(x, 0f), Offset(x + size.height, size.height), line * 0.7f)
                x += step
            }
        }
    }
}
