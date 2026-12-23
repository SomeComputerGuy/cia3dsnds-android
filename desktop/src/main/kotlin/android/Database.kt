package android.database

import java.io.Closeable

class Cursor internal constructor(
    private val columns: List<String>,
    private val rows: List<Map<String, Any?>>,
) : Closeable {
    private var position = -1

    val count: Int get() = rows.size

    fun moveToFirst(): Boolean {
        position = 0
        return rows.isNotEmpty()
    }

    fun moveToNext(): Boolean {
        position++
        return position < rows.size
    }

    fun getColumnIndex(name: String): Int = columns.indexOf(name)

    fun getColumnIndexOrThrow(name: String): Int =
        getColumnIndex(name).also { require(it >= 0) { "no column $name" } }

    fun isNull(column: Int): Boolean = value(column) == null
    fun getString(column: Int): String? = value(column)?.toString()
    fun getLong(column: Int): Long = (value(column) as? Number)?.toLong() ?: 0L
    fun getInt(column: Int): Int = (value(column) as? Number)?.toInt() ?: 0

    private fun value(column: Int): Any? = rows[position][columns[column]]

    override fun close() = Unit
}
