package ru.rin.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Журнал событий приложения: его можно скопировать или отправить для разбора проблем. */
object AppLog {
    private val lines = ArrayDeque<String>()
    private val lock = Any()
    val version = MutableStateFlow(0)

    fun log(tag: String, msg: String) {
        val t = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        synchronized(lock) {
            lines.addLast("$t [$tag] $msg")
            while (lines.size > 2000) lines.removeFirst()
        }
        version.update { it + 1 }
    }

    fun text(lastLines: Int = Int.MAX_VALUE): String = synchronized(lock) {
        val all = lines.toList()
        (if (all.size > lastLines) all.takeLast(lastLines) else all).joinToString("\n")
    }

    fun size(): Int = synchronized(lock) { lines.size }

    fun clear() {
        synchronized(lock) { lines.clear() }
        version.update { it + 1 }
    }

    fun networkInfo(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (caps == null) {
                "нет активной сети"
            } else {
                val t = ArrayList<String>()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) t.add("Wi-Fi")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) t.add("мобильная")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) t.add("Ethernet")
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) t.add("системный VPN")
                t.joinToString("+") + if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) ", интернет есть" else ", интернет не подтверждён"
            }
        } catch (e: Exception) {
            "неизвестно (${e.javaClass.simpleName})"
        }
    }

    fun header(ctx: Context): String {
        val ver = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (e: Exception) {
            "?"
        }
        return "Rin-TV $ver\n" +
            "Устройство: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
            "ABI: ${Build.SUPPORTED_ABIS.joinToString(",")}\n" +
            "Сеть: ${networkInfo(ctx)}\n" +
            "Обход блокировок: режим ${ProxyManager.mode.title}, ${ProxyManager.status.value}\n" +
            "----------------------------------------"
    }
}
