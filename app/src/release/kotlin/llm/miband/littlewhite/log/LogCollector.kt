package llm.miband.littlewhite.log

import android.content.Context
import java.io.File

/** R8 removes these calls. No log buffers, file operations or logcat output in release. */
@Suppress("UNUSED_PARAMETER")
object LogCollector {
    fun init(context: Context) = Unit
    fun i(tag: String, msg: String) = Unit
    fun w(tag: String, msg: String) = Unit
    fun e(tag: String, msg: String) = Unit
    fun e(tag: String, msg: String, tr: Throwable) = Unit
    fun exportLogFile(): File? = null
}
