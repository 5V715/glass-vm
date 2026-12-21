package dev.silas.glassvm.avf

import android.content.Context
import android.content.pm.PackageManager

data class SetupCheck(val title: String, val ok: Boolean, val help: String? = null, val commands: List<String> = emptyList())

object Setup {
    private val PERMISSIONS = listOf(
        "android.permission.MANAGE_VIRTUAL_MACHINE",
        "android.permission.USE_CUSTOM_VIRTUAL_MACHINE",
    )

    /**
     * Unlocks only the class families this app needs. Android applies the setting to every app.
     * Written without `;` and `$`, so that it needs no quoting in any shell.
     */
    const val HIDDEN_API_COMMAND = "adb shell settings put global hidden_api_blacklist_exemptions " +
        "Landroid/system/virtualmachine/VirtualMachineCustomImageConfig," +
        "Landroid/system/virtualmachine/VirtualMachineConfig," +
        "Landroid/system/virtualmachine/VirtualizationService," +
        "Landroid/system/virtualizationservice/"

    fun check(context: Context, avf: Avf): List<SetupCheck> {
        val missing = PERMISSIONS.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val present = context.packageManager.hasSystemFeature(Avf.FEATURE) && avf.isPresent
        return listOf(
            SetupCheck(
                "Phone supports virtual machines", present,
                "This phone has no Android Virtualization Framework, so Glass VM can't run on it.",
            ),
            SetupCheck(
                "VM permissions", missing.isEmpty(),
                "Run once from a computer with USB debugging on:",
                missing.map { "adb shell pm grant ${context.packageName} $it" },
            ),
            SetupCheck(
                "Custom VMs allowed", present && missing.isEmpty() && avf.supportsCustomVms(),
                if (missing.isEmpty()) "This phone only runs Google's protected VMs." else "Checked after the permissions are granted.",
            ),
            SetupCheck(
                "VM interfaces unlocked", present && avf.hiddenApiAllowed(),
                "Run once, then force-stop and reopen Glass VM. It replaces an exemption list set by another app:",
                listOf(HIDDEN_API_COMMAND),
            ),
        )
    }
}
