package android.content.res

import io.github.cia3ds.desktop.DesktopResources
import java.io.FileNotFoundException
import java.io.InputStream

object Resources {
    fun getString(id: Int): String = DesktopResources.string(id)

    fun getString(id: Int, vararg args: Any?): String = DesktopResources.string(id, *args)

    fun getQuantityString(id: Int, quantity: Int, vararg args: Any?): String =
        DesktopResources.plural(id, quantity, *args)
}

object AssetManager {
    fun open(name: String): InputStream =
        AssetManager::class.java.getResourceAsStream("/assets/$name")
            ?: throw FileNotFoundException(name)
}

class Configuration(@JvmField val screenWidthDp: Int, @JvmField val screenHeightDp: Int)
