package dev.silas.glassvm.avf

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class AvfException(message: String, cause: Throwable? = null) : Exception(message, cause)

private const val COHERENT = "VulkanDisableCoherentMemoryAndEmulate:enabled"
private const val UDMABUF = "VulkanAllocateHostVisibleAsUdmabuf:enabled;ExternalBlob:enabled"
private const val SYSTEM_BLOB = "SystemBlob:enabled;ExternalBlob:enabled"

/**
 * A crosvm GPU option without a setter in Android's API. virtmgr joins all GPU settings with commas,
 * so it can follow the renderer features.
 *
 * By default crosvm adds and removes a KVM memory slot for each piece of GPU memory. On Pixels the
 * removal fails, the next mapping collides with the stale one (EEXIST), and crosvm aborts. With this
 * option there is one slot for all GPU memory, and pieces are only replaced inside it.
 */
private const val FIXED_MAPPING = ",fixed-blob-mapping=true"

/**
 * What the VM gets for graphics. [param] is the guest's `glassvm.gpu` boot parameter.
 *
 * gfxstream has several ways to share GPU memory with the VM. Which one works depends on the phone's
 * GPU driver, kernel and gfxstream version, so they are separate entries that can be tried in turn.
 *
 * Android 17 on a Pixel 9a starts a reduced crosvm when the config has no GPU device. It knows
 * neither `--net` nor `--gpu`. So [SOFTWARE] still asks for a plain 2D device, to get the full
 * crosvm, and only [MINIMAL] goes without a GPU device and therefore without a network.
 */
enum class GpuBackend(
    val param: String,
    val label: String,
    internal val crosvmName: String?,
    internal val contexts: List<String> = emptyList(),
    internal val features: String? = null,
) {
    VIRGL("virgl", "VirGL", "virglrenderer", listOf("virgl2")),
    GFXSTREAM_UDMABUF_FIXED("gfxstream", "gfxstream 1 (udmabuf, fixed)", "$COHERENT;$UDMABUF$FIXED_MAPPING"),
    GFXSTREAM_SYSTEM_FIXED("gfxstream", "gfxstream 2 (system memory, fixed)", "$COHERENT;$SYSTEM_BLOB$FIXED_MAPPING"),
    GFXSTREAM_HOST_MEMORY("gfxstream", "gfxstream 3 (host memory)", "VulkanAllocateHostMemory:enabled"),
    GFXSTREAM_UDMABUF_FIXED_PLAIN("gfxstream", "gfxstream 4 (udmabuf, fixed, no emulation)", "$UDMABUF$FIXED_MAPPING"),
    GFXSTREAM_SYSTEM("gfxstream", "gfxstream 5 (system memory)", "$COHERENT;$SYSTEM_BLOB"),
    GFXSTREAM_DIRECT("gfxstream", "gfxstream 6 (direct)", COHERENT),

    /** The same settings as Google's Terminal app. */
    GFXSTREAM_TERMINAL("gfxstream", "gfxstream 7 (as in Terminal)", "$COHERENT;$UDMABUF"),
    SOFTWARE("software", "software", "2d", emptyList()),
    MINIMAL("software", "software without network", null, emptyList()),
    ;

    constructor(param: String, label: String, features: String) :
        this(param, label, "gfxstream", listOf("gfxstream-vulkan", "gfxstream-composer"), features)

    val isGpu get() = param != "software"
    val hasGpuDevice get() = crosvmName != null
    val hasNetwork get() = hasGpuDevice
}

data class VmSpec(
    val kernel: File,
    val initrd: File,
    val disk: File,
    val memoryMib: Int,
    val gpu: GpuBackend,
    val keyboardLayout: String,
    /** Memory shared with the VM for its picture, and its size in bytes. */
    val display: ParcelFileDescriptor,
    val displaySize: Long,
) {
    private val displayOffsetMib = memoryMib - TOP_GAP_MIB - (displaySize shr 20).toInt()

    val displayAddress: Long get() = RAM_BASE + displayOffsetMib * MIB

    val bootParams: List<String>
        get() = listOf(
            "root=/dev/vda", "rw", "console=ttyS0",
            // The serial console is slow, and several starts have to fit into the log.
            "quiet", "loglevel=4", "systemd.show_status=false",
            // Keeps Linux away from the display memory and everything above it.
            "mem=${displayOffsetMib}M",
            "glassvm.fb=0x${displayAddress.toString(16)}", "glassvm.fbsize=0x${displaySize.toString(16)}",
            // The picture goes through the shared memory. A text console on the GPU device would only
            // give the host's renderer a screen to show, which some of them crash on.
            "drm_kms_helper.fbdev_emulation=0",
            "glassvm.gpu=${gpu.param}", "glassvm.xkb=$keyboardLayout",
        )

    companion object {
        const val MIB = 1024L * 1024L

        /** Where crosvm puts guest RAM on ARM64. */
        const val RAM_BASE = 0x8000_0000L

        /** crosvm keeps the device tree in the last 2 MiB of RAM. */
        const val TOP_GAP_MIB = 4
    }
}

/**
 * Access to the Android Virtualization Framework. Its classes are not in the public SDK, so they
 * are reached by reflection. The custom image classes are also blocked as hidden API until the
 * user allows them over ADB; a blocked member simply looks missing here.
 */
class Avf(private val context: Context) {
    private val manager: Any? by lazy {
        runCatching { context.getSystemService(Class.forName("$PACKAGE.VirtualMachineManager")) }.getOrNull()
    }

    val isPresent: Boolean get() = manager != null

    fun supportsCustomVms(): Boolean {
        val capabilities = manager?.let { runCatching { call(it, "getCapabilities") as Int }.getOrNull() } ?: return false
        return capabilities and CAPABILITY_NON_PROTECTED_VM != 0
    }

    fun hiddenApiAllowed(): Boolean = runCatching {
        find(Class.forName("$PACKAGE.VirtualMachineConfig\$Builder"), "setCustomImageConfig", 1)
        newBuilder("VirtualMachineCustomImageConfig\$Builder")
        MemoryHook.checkAccess()
    }.isSuccess

    /** Creates and boots the VM. Blocks, so call it off the main thread. */
    fun start(spec: VmSpec, onEvent: (String) -> Unit): RunningVm {
        val manager = manager ?: throw AvfException("This phone has no Android Virtualization Framework")
        val config = buildConfig(spec)
        val hook = MemoryHook.install()
        hook.region = spec
        // AVF stores the config under the VM's name. The disk is our own file and is not affected.
        runCatching { call(manager, "delete", VM_NAME) }
        val vm = call(manager, "create", VM_NAME, config) ?: throw AvfException("AVF returned no VM")
        val stopReason = CompletableFuture<Int>()
        call(vm, "setCallback", Executor { it.run() }, callback(onEvent, stopReason))
        try {
            call(vm, "run")
        } catch (e: AvfException) {
            runCatching { call(vm, "close") }
            throw e
        } finally {
            hook.region = null
        }
        if (!hook.applied) {
            runCatching { call(vm, "close") }
            throw AvfException("AVF ignored the display memory, so there would be no picture")
        }
        return RunningVm(vm, stopReason)
    }

    private fun buildConfig(spec: VmSpec): Any {
        val image = newBuilder("VirtualMachineCustomImageConfig\$Builder")
        call(image, "setName", VM_NAME)
        call(image, "setKernelPath", spec.kernel.path)
        call(image, "setInitrdPath", spec.initrd.path)
        val diskClass = Class.forName("$PACKAGE.VirtualMachineCustomImageConfig\$Disk")
        call(image, "addDisk", invoke(find(diskClass, "RWDisk", 1), null, spec.disk.path))
        spec.bootParams.forEach { call(image, "addParam", it) }
        call(image, "useNetwork", spec.gpu.hasNetwork)
        if (spec.gpu.hasGpuDevice) call(image, "setGpuConfig", gpuConfig(spec.gpu))

        val configClass = Class.forName("$PACKAGE.VirtualMachineConfig")
        val config = Class.forName("$PACKAGE.VirtualMachineConfig\$Builder")
            .getConstructor(Context::class.java).newInstance(context)
        call(config, "setProtectedVm", false)
        call(config, "setMemoryBytes", spec.memoryMib * 1024L * 1024L)
        call(config, "setCpuTopology", configClass.getField("CPU_TOPOLOGY_MATCH_HOST").getInt(null))
        // Reading the boot log requires full debug level.
        call(config, "setDebugLevel", configClass.getField("DEBUG_LEVEL_FULL").getInt(null))
        call(config, "setVmOutputCaptured", true)
        call(config, "setCustomImageConfig", call(image, "build"))
        return call(config, "build")!!
    }

    private fun gpuConfig(backend: GpuBackend): Any? {
        val gpu = newBuilder("VirtualMachineCustomImageConfig\$GpuConfig\$Builder")
        val gles = backend == GpuBackend.VIRGL
        call(gpu, "setRendererUseEgl", gles)
        call(gpu, "setRendererUseGles", gles)
        call(gpu, "setRendererUseGlx", false)
        call(gpu, "setRendererUseSurfaceless", backend.isGpu)
        call(gpu, "setRendererUseVulkan", backend.isGpu && !gles)
        call(gpu, "setBackend", checkNotNull(backend.crosvmName))
        if (backend.contexts.isNotEmpty()) call(gpu, "setContextTypes", backend.contexts.toTypedArray())
        backend.features?.let { call(gpu, "setRendererFeatures", it) }
        return call(gpu, "build")
    }

    private fun callback(onEvent: (String) -> Unit, stopReason: CompletableFuture<Int>): Any {
        val type = Class.forName("$PACKAGE.VirtualMachineCallback")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "GlassVmCallback"
                "onError" -> onEvent("AVF error ${args?.get(1)}: ${args?.get(2)}")
                "onStopped" -> {
                    val reason = args?.get(1) as? Int
                    onEvent("VM stopped: ${describe(reason)}")
                    stopReason.complete(reason ?: -1)
                }
                else -> Unit
            }.takeUnless { it == Unit }
        }
    }

    companion object {
        const val FEATURE = "android.software.virtualization_framework"
        const val VM_NAME = "glassvm"
        internal const val PACKAGE = "android.system.virtualmachine"
        private const val CAPABILITY_NON_PROTECTED_VM = 2

        private fun describe(reason: Int?): String = when (reason) {
            -1 -> "the virtualization service died"
            0 -> "infrastructure error"
            1 -> "killed"
            2 -> "the VM monitor exited with an error"
            3 -> "shut down"
            4 -> "failed to start"
            5 -> "rebooted"
            6 -> "crashed"
            16 -> "hung"
            else -> "reason $reason"
        }

        internal fun newBuilder(name: String): Any = try {
            Class.forName("$PACKAGE.$name").getConstructor().newInstance()
        } catch (e: ReflectiveOperationException) {
            throw AvfException("$name is not accessible", e)
        }

        // Names are unique per argument count in these classes, so exact types are not needed.
        private fun find(type: Class<*>, name: String, argumentCount: Int): Method =
            type.methods.firstOrNull { it.name == name && it.parameterCount == argumentCount }
                ?: throw AvfException("${type.simpleName}.$name is not accessible")

        private fun invoke(method: Method, target: Any?, vararg arguments: Any?): Any? = try {
            method.invoke(target, *arguments)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            throw AvfException("${method.name} failed: ${cause.message ?: cause.javaClass.simpleName}", cause)
        } catch (e: ReflectiveOperationException) {
            throw AvfException("${method.name} is not accessible", e)
        }

        internal fun call(target: Any, name: String, vararg arguments: Any?): Any? =
            invoke(find(target.javaClass, name, arguments.size), target, *arguments)
    }
}

/**
 * Adds the display memory to the VM. AVF supports this ([CustomMemoryBackingFile] in its internal
 * config, passed to crosvm as `--file-backed-mapping`), but its Java API has no setter. So the binder
 * that AVF creates VMs with is wrapped, and the region is added to the config on its way through.
 * The technique is from dylanneve1/scion-avf.
 */
private class MemoryHook private constructor(private val service: Any) {
    @Volatile
    var region: VmSpec? = null

    @Volatile
    var applied = false
        private set

    private fun wrap(original: Any): Any {
        val type = Class.forName("$INTERNAL.IVirtualizationService")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            if (method.name == "createVm" && args != null) addRegion(args[0])
            try {
                method.invoke(original, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    private fun addRegion(config: Any) {
        val spec = checkNotNull(region) { "no display memory was set" }
        val raw = checkNotNull(Avf.call(config, "getRawConfig"))
        val type = Class.forName("$INTERNAL.CustomMemoryBackingFile")
        val file = type.getConstructor().newInstance()
        type.getField("file").set(file, spec.display)
        type.getField("rangeStart").setLong(file, spec.displayAddress)
        type.getField("size").setLong(file, spec.displaySize)
        val files = ReflectArray.newInstance(type, 1)
        ReflectArray.set(files, 0, file)
        raw.javaClass.getField("customMemoryBackingFiles").set(raw, files)
        applied = true
    }

    companion object {
        private const val INTERNAL = "android.system.virtualizationservice"
        private val serviceClass get() = Class.forName("${Avf.PACKAGE}.VirtualizationService")

        // AVF holds its service weakly. Keeping it here makes sure VMs use the wrapped one.
        private var installed: MemoryHook? = null

        private fun binderField() = serviceClass.getDeclaredField("mBinder").apply { isAccessible = true }
        private fun instanceMethod() = serviceClass.getDeclaredMethod("getInstance").apply { isAccessible = true }

        fun checkAccess() {
            binderField()
            instanceMethod()
            Class.forName("$INTERNAL.CustomMemoryBackingFile").getField("rangeStart")
            Class.forName("$INTERNAL.VirtualMachineRawConfig").getField("customMemoryBackingFiles")
        }

        @Synchronized
        fun install(): MemoryHook = try {
            val service = checkNotNull(instanceMethod().invoke(null))
            val current = installed?.takeIf { it.service === service }
            (current ?: MemoryHook(service).also { hook ->
                val field = binderField()
                field.set(service, hook.wrap(checkNotNull(field.get(service))))
                installed = hook
            }).also { it.applied = false }
        } catch (e: ReflectiveOperationException) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            throw AvfException("cannot add the display memory to the VM: $cause", cause)
        }
    }
}

/** A VM that was started. All calls may block. */
class RunningVm(private val vm: Any, private val stopReason: CompletableFuture<Int>) {
    val isRunning: Boolean get() = runCatching { Avf.call(vm, "getStatus") == STATUS_RUNNING }.getOrDefault(false)

    fun consoleOutput() = Avf.call(vm, "getConsoleOutput") as FileInputStream

    fun logOutput() = Avf.call(vm, "getLogOutput") as FileInputStream

    fun connect(port: Long): ParcelFileDescriptor = Avf.call(vm, "connectVsock", port) as ParcelFileDescriptor

    /** Whether the VM, which has ended by itself, was shut down or rebooted from inside Linux. */
    fun endedCleanly(): Boolean =
        runCatching { stopReason.get(2, TimeUnit.SECONDS) }.getOrNull() in setOf(REASON_SHUTDOWN, REASON_REBOOT)

    /** Like pulling the plug. */
    fun kill() {
        runCatching { Avf.call(vm, "close") }
    }

    private companion object {
        const val STATUS_RUNNING = 1
        const val REASON_SHUTDOWN = 3
        const val REASON_REBOOT = 5
    }
}
