package dev.silas.glassvm.vm

import android.content.Context
import androidx.core.content.edit
import dev.silas.glassvm.input.KeyCodes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

data class Settings(
    val graphics: GraphicsChoice,
    val memoryMib: Int,
    val layout: String,
    val touchSensitivity: Float,
    val mouseSensitivity: Float,
) {
    val vm get() = VmSettings(graphics, memoryMib, layout)
}

class SettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(
        Settings(
            GraphicsChoice.entries.find { it.name == preferences.getString("graphics", null) } ?: GraphicsChoice.AUTO,
            preferences.getInt("memory", 3072),
            preferences.getString("layout", null) ?: KeyCodes.defaultLayout(Locale.getDefault().country),
            preferences.getFloat("touch", 2f),
            preferences.getFloat("mouse", 1f),
        ),
    )
    val current: StateFlow<Settings> = mutable

    fun update(change: Settings.() -> Settings) {
        val new = mutable.value.change()
        mutable.value = new
        preferences.edit {
            putString("graphics", new.graphics.name)
            putInt("memory", new.memoryMib)
            putString("layout", new.layout)
            putFloat("touch", new.touchSensitivity)
            putFloat("mouse", new.mouseSensitivity)
        }
    }

    companion object {
        val MEMORY_CHOICES = listOf(2048, 3072, 4096, 6144)
    }
}
