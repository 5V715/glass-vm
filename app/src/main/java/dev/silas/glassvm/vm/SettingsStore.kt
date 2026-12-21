package dev.silas.glassvm.vm

import android.content.Context
import android.os.Build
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
    /** The folder Linux sees at ~/Android, as Android's folder picker gave it. */
    val sharedFolder: String? = null,
    /** Keys from [dev.silas.glassvm.audio.AudioDevices]: automatic, phone, or one device. */
    val audioOutput: String = "auto",
    /** The same, and also off. */
    val audioInput: String = "auto",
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
            preferences.getString("shared folder", null),
            preferences.getString("audio output", "auto")!!,
            preferences.getString("audio input", "auto")!!,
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
            putString("shared folder", new.sharedFolder)
            putString("audio output", new.audioOutput)
            putString("audio input", new.audioInput)
        }
    }

    /**
     * GPU modes that failed. Forgotten when Android changes, since an update may fix them; app updates
     * keep them, so a new build starts without trying them again. The settings can forget them too.
     */
    private val brokenKey = "broken ${Build.FINGERPRINT}"
    private val mutableBroken = MutableStateFlow(preferences.getStringSet(brokenKey, null)?.toSet() ?: emptySet())
    val brokenGpuModes: StateFlow<Set<String>> = mutableBroken

    fun markBroken(name: String) = saveBroken(mutableBroken.value + name)

    fun forgetBroken() = saveBroken(emptySet())

    private fun saveBroken(names: Set<String>) {
        mutableBroken.value = names
        preferences.edit {
            preferences.all.keys.filter { it.startsWith("broken ") }.forEach(::remove)
            putStringSet(brokenKey, names)
        }
    }

    companion object {
        val MEMORY_CHOICES = listOf(2048, 3072, 4096, 6144)
    }
}
