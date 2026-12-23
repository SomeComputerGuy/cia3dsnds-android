package android.widget

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class Toast private constructor(private val text: String) {
    fun show() {
        current = this to text
    }

    companion object {
        const val LENGTH_SHORT = 0
        const val LENGTH_LONG = 1

        internal var current: Pair<Any, String>? by mutableStateOf(null)

        fun makeText(ctx: Context, text: CharSequence, duration: Int) = Toast(text.toString())

        fun makeText(ctx: Context, id: Int, duration: Int) = Toast(ctx.getString(id))
    }
}
