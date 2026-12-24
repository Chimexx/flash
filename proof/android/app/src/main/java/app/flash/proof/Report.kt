package app.flash.proof

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One plain text log, kept across restarts so wake-ups while closed are recorded too. */
object Report {
    @Volatile var onChange: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private fun file(c: Context) = File(c.filesDir, "report.txt")

    @Synchronized fun add(c: Context, line: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        file(c).appendText("$t  $line\n")
        main.post { onChange?.invoke() }
    }
    @Synchronized fun read(c: Context): String = file(c).takeIf { it.exists() }?.readText() ?: ""
    @Synchronized fun clear(c: Context) { file(c).delete(); main.post { onChange?.invoke() } }
}
