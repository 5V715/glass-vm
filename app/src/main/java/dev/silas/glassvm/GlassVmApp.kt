package dev.silas.glassvm

import android.app.Application
import android.content.Context
import dev.silas.glassvm.avf.Avf
import dev.silas.glassvm.vm.GuestImage
import dev.silas.glassvm.vm.ImageImport
import dev.silas.glassvm.vm.SettingsStore
import dev.silas.glassvm.vm.VmController
import java.io.File

/** Holds what outlives the activity: the VM keeps running when the app is closed. */
class GlassVmApp : Application() {
    val avf by lazy { Avf(this) }
    val image by lazy { GuestImage(File(filesDir, "vm").apply { mkdirs() }) }
    val imports by lazy { ImageImport(image, contentResolver, settings::forgetBroken) }
    val settings by lazy { SettingsStore(this) }
    val vm by lazy { VmController(this, avf, image, settings) }
}

val Context.glassVm: GlassVmApp get() = applicationContext as GlassVmApp
