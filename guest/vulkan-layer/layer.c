/*
 * Vulkan layer between programs and the GPU driver. GLASSVM_VK_LAYER=1 loads it.
 *
 * GLASSVM_GPU_APPS=1 is for "GPU for apps" mode. Apps render on the GPU and pass finished frames to
 * the desktop as plain shared memory.
 *
 * - It hides the extensions for sharing GPU memory, so no such buffers are created.
 * - It reports the GPU as a CPU device. Mesa's OpenGL driver (zink) passes frames as shared memory
 *   only for those.
 *
 * Newer features may crash Android's side, so two variables make the driver look simpler:
 * - GLASSVM_VK_LEVEL=safe reports Vulkan 1.1. Mesa then uses the older shader format (SPIR-V 1.3) and
 *   the older draw calls. It also hides geometry shaders, which crash the compiler of some Mali GPUs.
 * - GLASSVM_VK_EXTENSIONS lists the only extensions that may be used, separated by spaces.
 * GLASSVM_VK_NARROW_TARGETS=1 and GLASSVM_VK_LIKE=mali are for tests, see below.
 *
 * It also gives OpenGL instancing where the GPU lacks an extension for it, see divisor.c.
 *
 * While rendering it only handles the flushing of memory, see memory.c, so it costs next to nothing.
 * The exception is the recorder for tests, see trace.c.
 */
#include "divisor.h"
#include "memory.h"
#include "trace.h"

#include <pthread.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vk_layer.h>
#include <vulkan/vulkan.h>

#define EXPORT __attribute__((visibility("default")))
#define MAX_INSTANCES 64

struct instance {
    void *key;
    VkInstance handle;
    PFN_vkGetInstanceProcAddr get_proc;
    PFN_vkDestroyInstance destroy;
    PFN_vkGetPhysicalDeviceProperties properties;
    PFN_vkGetPhysicalDeviceProperties2 properties2;
    PFN_vkEnumerateDeviceExtensionProperties extensions;
    bool is_opengl;
    PFN_vkGetPhysicalDeviceMemoryProperties memory;
    PFN_vkGetPhysicalDeviceMemoryProperties2 memory2;
    PFN_vkGetPhysicalDeviceFeatures features;
    PFN_vkGetPhysicalDeviceFeatures2 features2;
    PFN_vkGetPhysicalDeviceFormatProperties formats;
    PFN_vkGetPhysicalDeviceFormatProperties2 formats2;
    PFN_vkGetPhysicalDeviceImageFormatProperties image_formats;
    PFN_vkGetPhysicalDeviceImageFormatProperties2 image_formats2;
};

static struct instance instances[MAX_INSTANCES];
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static const char *const HIDDEN[] = {
    "VK_KHR_external_memory_fd",
    "VK_EXT_external_memory_dma_buf",
    "VK_EXT_image_drm_format_modifier",
};

static bool is_apps_mode(void) {
    const char *value = getenv("GLASSVM_GPU_APPS");
    return value && *value == '1';
}

static bool is_simplified(void) {
    const char *level = getenv("GLASSVM_VK_LEVEL");
    return level && !strcmp(level, "safe");
}


/* The loader puts the same dispatch pointer into an instance and its physical devices. */
static void *key_of(const void *handle) { return *(void *const *)handle; }

static struct instance find(const void *handle) {
    struct instance result = {0};
    pthread_mutex_lock(&lock);
    for (int i = 0; i < MAX_INSTANCES; i++)
        if (instances[i].key == key_of(handle)) result = instances[i];
    pthread_mutex_unlock(&lock);
    return result;
}

static VKAPI_ATTR VkResult VKAPI_CALL create_instance(const VkInstanceCreateInfo *info,
                                                      const VkAllocationCallbacks *allocator, VkInstance *out) {
    VkLayerInstanceCreateInfo *link = (VkLayerInstanceCreateInfo *)info->pNext;
    while (link && !(link->sType == VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO && link->function == VK_LAYER_LINK_INFO))
        link = (VkLayerInstanceCreateInfo *)link->pNext;
    if (!link) return VK_ERROR_INITIALIZATION_FAILED;

    PFN_vkGetInstanceProcAddr get_proc = link->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    link->u.pLayerInfo = link->u.pLayerInfo->pNext;
    PFN_vkCreateInstance create = (PFN_vkCreateInstance)get_proc(NULL, "vkCreateInstance");
    VkResult result = create(info, allocator, out);
    if (result != VK_SUCCESS) return result;

#define NEXT(name) (PFN_##name) get_proc(*out, #name)
    struct instance new = {
        .key = key_of(*out),
        .handle = *out,
        .get_proc = get_proc,
        .destroy = NEXT(vkDestroyInstance),
        .properties = NEXT(vkGetPhysicalDeviceProperties),
        .properties2 = NEXT(vkGetPhysicalDeviceProperties2),
        .extensions = NEXT(vkEnumerateDeviceExtensionProperties),
        .is_opengl = info->pApplicationInfo && info->pApplicationInfo->pEngineName &&
                     !strcmp(info->pApplicationInfo->pEngineName, "mesa zink"),
        .memory = NEXT(vkGetPhysicalDeviceMemoryProperties),
        .memory2 = NEXT(vkGetPhysicalDeviceMemoryProperties2),
        .features = NEXT(vkGetPhysicalDeviceFeatures),
        .features2 = NEXT(vkGetPhysicalDeviceFeatures2),
        .formats = NEXT(vkGetPhysicalDeviceFormatProperties),
        .formats2 = NEXT(vkGetPhysicalDeviceFormatProperties2),
        .image_formats = NEXT(vkGetPhysicalDeviceImageFormatProperties),
        .image_formats2 = NEXT(vkGetPhysicalDeviceImageFormatProperties2),
    };
    if (!new.properties2)
        new.properties2 = (PFN_vkGetPhysicalDeviceProperties2)get_proc(*out, "vkGetPhysicalDeviceProperties2KHR");

    if (!new.memory2)
        new.memory2 = (PFN_vkGetPhysicalDeviceMemoryProperties2)get_proc(*out, "vkGetPhysicalDeviceMemoryProperties2KHR");
    if (!new.formats2)
        new.formats2 = (PFN_vkGetPhysicalDeviceFormatProperties2)get_proc(*out, "vkGetPhysicalDeviceFormatProperties2KHR");
    if (!new.image_formats2)
        new.image_formats2 = (PFN_vkGetPhysicalDeviceImageFormatProperties2)get_proc(*out, "vkGetPhysicalDeviceImageFormatProperties2KHR");
    if (!new.features2)
        new.features2 = (PFN_vkGetPhysicalDeviceFeatures2)get_proc(*out, "vkGetPhysicalDeviceFeatures2KHR");

    bool stored = false;
    pthread_mutex_lock(&lock);
    for (int i = 0; i < MAX_INSTANCES && !stored; i++)
        if (!instances[i].key) instances[i] = new, stored = true;
    pthread_mutex_unlock(&lock);
    if (stored) return VK_SUCCESS;
    new.destroy(*out, allocator);
    return VK_ERROR_OUT_OF_HOST_MEMORY;
}

static VKAPI_ATTR void VKAPI_CALL destroy_instance(VkInstance handle, const VkAllocationCallbacks *allocator) {
    if (!handle) return;
    struct instance instance = find(handle);
    pthread_mutex_lock(&lock);
    for (int i = 0; i < MAX_INSTANCES; i++)
        if (instances[i].key == instance.key) instances[i].key = NULL;
    pthread_mutex_unlock(&lock);
    instance.destroy(handle, allocator);
}

static bool is_hidden(const char *name) {
    for (size_t i = 0; is_apps_mode() && i < sizeof(HIDDEN) / sizeof(*HIDDEN); i++)
        if (!strcmp(name, HIDDEN[i])) return true;
    const char *allowed = getenv("GLASSVM_VK_EXTENSIONS");
    size_t length = strlen(name);
    for (const char *at = allowed; at && (at = strstr(at, name)); at += length)
        if ((at == allowed || at[-1] == ' ') && (!at[length] || at[length] == ' ')) return false;
    return allowed != NULL;
}

/* Whether this layer stands in for the extension. Also if the GPU has it, but not the feature. */
static bool adds_divisor(const struct instance *instance, VkPhysicalDevice device) {
    if (!instance->is_opengl || !instance->features2) return false;
    uint32_t count = 0;
    bool found = false;
    if (instance->extensions(device, NULL, &count, NULL) != VK_SUCCESS) return false;
    VkExtensionProperties *all = calloc(count + 1, sizeof(*all));
    if (!all) return false;
    if (instance->extensions(device, NULL, &count, all) >= 0)
        for (uint32_t i = 0; i < count; i++) found |= !strcmp(all[i].extensionName, DIVISOR_EXTENSION);
    free(all);
    if (!found || is_hidden(DIVISOR_EXTENSION)) return true;
    VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT divisor = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT};
    VkPhysicalDeviceFeatures2 features = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &divisor};
    instance->features2(device, &features);
    return !divisor.vertexAttributeInstanceRateDivisor;
}

static void change_properties(VkPhysicalDeviceProperties *properties) {
    if (is_apps_mode()) properties->deviceType = VK_PHYSICAL_DEVICE_TYPE_CPU;
    if (is_simplified() && properties->apiVersion > VK_API_VERSION_1_1) properties->apiVersion = VK_API_VERSION_1_1;
}

static VKAPI_ATTR void VKAPI_CALL get_properties(VkPhysicalDevice device, VkPhysicalDeviceProperties *out) {
    find(device).properties(device, out);
    change_properties(out);
}

static VKAPI_ATTR void VKAPI_CALL get_properties2(VkPhysicalDevice device, VkPhysicalDeviceProperties2 *out) {
    struct instance instance = find(device);
    VkPhysicalDeviceVertexAttributeDivisorPropertiesEXT *divisor =
        adds_divisor(&instance, device) ? divisor_unlink(out, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_PROPERTIES_EXT) : NULL;
    instance.properties2(device, out);
    change_properties(&out->properties);
    if (!divisor) return;
    divisor->maxVertexAttribDivisor = 1;
    divisor->pNext = out->pNext;
    out->pNext = divisor;
}

/* See memory.c. Without the flag Mesa's OpenGL driver flushes what it writes and reads. Other programs
 * may insist on the flag, because Vulkan guarantees such memory, so they still see it. */
static void change_memory(const struct instance *instance, VkPhysicalDeviceMemoryProperties *memory) {
    for (uint32_t i = 0; instance->is_opengl && i < memory->memoryTypeCount; i++)
        memory->memoryTypes[i].propertyFlags &= ~VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
}

static VKAPI_ATTR void VKAPI_CALL get_memory(VkPhysicalDevice device, VkPhysicalDeviceMemoryProperties *out) {
    struct instance instance = find(device);
    instance.memory(device, out);
    change_memory(&instance, out);
}

static VKAPI_ATTR void VKAPI_CALL get_memory2(VkPhysicalDevice device, VkPhysicalDeviceMemoryProperties2 *out) {
    struct instance instance = find(device);
    instance.memory2(device, out);
    change_memory(&instance, &out->memoryProperties);
}

/* For tests on a computer: hides what the phone's GPU lacks, because OpenGL then offers less too. */
static void change_features(VkPhysicalDeviceFeatures *features) {
    if (is_simplified()) features->geometryShader = VK_FALSE;
    const char *like = getenv("GLASSVM_VK_LIKE");
    if (!like || strcmp(like, "mali")) return;
    features->fillModeNonSolid = VK_FALSE;
    features->shaderClipDistance = VK_FALSE;
    features->shaderCullDistance = VK_FALSE;
    features->textureCompressionBC = VK_FALSE;
    features->shaderFloat64 = VK_FALSE;
    features->multiViewport = VK_FALSE;
    features->wideLines = VK_FALSE;
    features->alphaToOne = VK_FALSE;
    features->depthBounds = VK_FALSE;
    features->dualSrcBlend = VK_FALSE;
}

static VKAPI_ATTR void VKAPI_CALL get_features(VkPhysicalDevice device, VkPhysicalDeviceFeatures *out) {
    find(device).features(device, out);
    change_features(out);
}

static VKAPI_ATTR void VKAPI_CALL get_features2(VkPhysicalDevice device, VkPhysicalDeviceFeatures2 *out) {
    struct instance instance = find(device);
    VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT *divisor =
        adds_divisor(&instance, device) ? divisor_unlink(out, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT) : NULL;
    instance.features2(device, out);
    change_features(&out->features);
    if (!divisor) return;
    divisor->vertexAttributeInstanceRateDivisor = VK_TRUE;
    divisor->vertexAttributeInstanceRateZeroDivisor = VK_FALSE;
    divisor->pNext = out->pNext;
    out->pNext = divisor;
}

/* GLASSVM_VK_NARROW_TARGETS=1: no drawing into textures with 128 bits per pixel. A test for Firefox,
 * whose data in such textures seems to get lost on the phone. Mesa and Firefox then upload it instead. */
static bool is_wide(VkFormat format) {
    const char *value = getenv("GLASSVM_VK_NARROW_TARGETS");
    return value && *value == '1' &&
           (format == VK_FORMAT_R32G32B32A32_SFLOAT || format == VK_FORMAT_R32G32B32A32_SINT || format == VK_FORMAT_R32G32B32A32_UINT);
}

#define TARGET_BITS (VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT)

/* On the Pixel 9a, shaders read only zeros from texel buffers with 128-bit integers. Mesa uploads
 * integer textures through such buffers, so Firefox lost half of its data. Without the ability Mesa
 * copies the data instead. GLASSVM_VK_INTEGER_TEXEL_BUFFERS=1 keeps it, for tests. */
static bool hides_texel_buffer(VkFormat format) {
    const char *value = getenv("GLASSVM_VK_INTEGER_TEXEL_BUFFERS");
    return false && is_apps_mode() && !(value && *value == '1') &&
           (format == VK_FORMAT_R32G32B32A32_SINT || format == VK_FORMAT_R32G32B32A32_UINT);
}

#define TEXEL_BUFFER_BITS (VK_FORMAT_FEATURE_UNIFORM_TEXEL_BUFFER_BIT | VK_FORMAT_FEATURE_STORAGE_TEXEL_BUFFER_BIT)

static void narrow(VkFormat format, VkFormatProperties *out) {
    if (hides_texel_buffer(format)) out->bufferFeatures &= ~TEXEL_BUFFER_BITS;
    if (!is_wide(format)) return;
    out->linearTilingFeatures &= ~TARGET_BITS;
    out->optimalTilingFeatures &= ~TARGET_BITS;
}

static VKAPI_ATTR void VKAPI_CALL get_formats(VkPhysicalDevice device, VkFormat format, VkFormatProperties *out) {
    find(device).formats(device, format, out);
    narrow(format, out);
}

static VKAPI_ATTR void VKAPI_CALL get_formats2(VkPhysicalDevice device, VkFormat format, VkFormatProperties2 *out) {
    find(device).formats2(device, format, out);
    narrow(format, &out->formatProperties);
    for (VkBaseOutStructure *next = out->pNext; next; next = next->pNext)
        if (next->sType == VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_3) {
            VkFormatProperties3 *more = (VkFormatProperties3 *)next;
            if (hides_texel_buffer(format)) more->bufferFeatures &= ~(VkFormatFeatureFlags2)TEXEL_BUFFER_BITS;
            if (!is_wide(format)) continue;
            more->linearTilingFeatures &= ~(VkFormatFeatureFlags2)TARGET_BITS;
            more->optimalTilingFeatures &= ~(VkFormatFeatureFlags2)TARGET_BITS;
        }
}

static VKAPI_ATTR VkResult VKAPI_CALL get_image_formats(VkPhysicalDevice device, VkFormat format, VkImageType type, VkImageTiling tiling,
                                                        VkImageUsageFlags usage, VkImageCreateFlags flags, VkImageFormatProperties *out) {
    if (is_wide(format) && usage & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    return find(device).image_formats(device, format, type, tiling, usage, flags, out);
}

static VKAPI_ATTR VkResult VKAPI_CALL get_image_formats2(VkPhysicalDevice device, const VkPhysicalDeviceImageFormatInfo2 *info,
                                                         VkImageFormatProperties2 *out) {
    if (is_wide(info->format) && info->usage & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) return VK_ERROR_FORMAT_NOT_SUPPORTED;
    return find(device).image_formats2(device, info, out);
}

static VKAPI_ATTR VkResult VKAPI_CALL create_device(VkPhysicalDevice gpu, const VkDeviceCreateInfo *info,
                                                    const VkAllocationCallbacks *allocator, VkDevice *out) {
    VkLayerDeviceCreateInfo *link = (VkLayerDeviceCreateInfo *)info->pNext;
    while (link && !(link->sType == VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO && link->function == VK_LAYER_LINK_INFO))
        link = (VkLayerDeviceCreateInfo *)link->pNext;
    if (!link) return VK_ERROR_INITIALIZATION_FAILED;
    PFN_vkGetInstanceProcAddr get_instance = link->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr get_device = link->u.pLayerInfo->pfnNextGetDeviceProcAddr;
    link->u.pLayerInfo = link->u.pLayerInfo->pNext;
    PFN_vkCreateDevice create = (PFN_vkCreateDevice)get_instance(NULL, "vkCreateDevice");
    if (!create) create = (PFN_vkCreateDevice)get_instance(find(gpu).handle, "vkCreateDevice");
    if (!create) return VK_ERROR_INITIALIZATION_FAILED;

    /* The driver must not hear of the extension that only this layer knows. */
    struct instance instance = find(gpu);
    bool adds = adds_divisor(&instance, gpu);
    VkDeviceCreateInfo changed = *info;
    const char **names = calloc(info->enabledExtensionCount + 1, sizeof(*names));
    if (!names) return VK_ERROR_OUT_OF_HOST_MEMORY;
    if (adds) {
        changed.enabledExtensionCount = 0;
        for (uint32_t i = 0; i < info->enabledExtensionCount; i++)
            if (strcmp(info->ppEnabledExtensionNames[i], DIVISOR_EXTENSION))
                names[changed.enabledExtensionCount++] = info->ppEnabledExtensionNames[i];
        changed.ppEnabledExtensionNames = names;
        divisor_unlink(&changed, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VERTEX_ATTRIBUTE_DIVISOR_FEATURES_EXT);
    }
    VkResult result = trace_wanted() ? trace_create_device(create, get_device, gpu, &changed, allocator, out)
                                     : create(gpu, &changed, allocator, out);
    free(names);
    if (result != VK_SUCCESS) return result;
    return memory_add_device(*out, trace_wanted() ? trace_get_device_proc : get_device, instance.is_opengl, adds);
}

static VKAPI_ATTR VkResult VKAPI_CALL get_extensions(VkPhysicalDevice device, const char *layer, uint32_t *count,
                                                     VkExtensionProperties *out) {
    struct instance instance = find(device);
    if (layer) return instance.extensions(device, layer, count, out);

    uint32_t total = 0;
    VkResult result = instance.extensions(device, NULL, &total, NULL);
    if (result != VK_SUCCESS) return result;
    VkExtensionProperties *all = calloc(total + 1, sizeof(*all));
    if (!all) return VK_ERROR_OUT_OF_HOST_MEMORY;
    result = instance.extensions(device, NULL, &total, all);
    if (result < 0) {
        free(all);
        return result;
    }

    bool adds = adds_divisor(&instance, device);
    uint32_t visible = 0;
    for (uint32_t i = 0; i < total; i++) {
        if (is_hidden(all[i].extensionName) || (adds && !strcmp(all[i].extensionName, DIVISOR_EXTENSION))) continue;
        if (out && visible < *count) out[visible] = all[i];
        visible++;
    }
    free(all);
    if (adds) {
        if (out && visible < *count) out[visible] = (VkExtensionProperties){DIVISOR_EXTENSION, VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_SPEC_VERSION};
        visible++;
    }
    if (!out) {
        *count = visible;
        return VK_SUCCESS;
    }
    if (visible > *count) return VK_INCOMPLETE;
    *count = visible;
    return VK_SUCCESS;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL get_instance_proc(VkInstance handle, const char *name) {
    static const struct {
        const char *name;
        PFN_vkVoidFunction function;
    } own[] = {
        {"vkGetInstanceProcAddr", (PFN_vkVoidFunction)get_instance_proc},
        {"vkCreateInstance", (PFN_vkVoidFunction)create_instance},
        {"vkCreateDevice", (PFN_vkVoidFunction)create_device},
        {"vkDestroyInstance", (PFN_vkVoidFunction)destroy_instance},
        {"vkGetPhysicalDeviceProperties", (PFN_vkVoidFunction)get_properties},
        {"vkGetPhysicalDeviceProperties2", (PFN_vkVoidFunction)get_properties2},
        {"vkGetPhysicalDeviceProperties2KHR", (PFN_vkVoidFunction)get_properties2},
        {"vkGetPhysicalDeviceMemoryProperties", (PFN_vkVoidFunction)get_memory},
        {"vkGetPhysicalDeviceMemoryProperties2", (PFN_vkVoidFunction)get_memory2},
        {"vkGetPhysicalDeviceMemoryProperties2KHR", (PFN_vkVoidFunction)get_memory2},
        {"vkGetPhysicalDeviceFeatures", (PFN_vkVoidFunction)get_features},
        {"vkGetPhysicalDeviceFeatures2", (PFN_vkVoidFunction)get_features2},
        {"vkGetPhysicalDeviceFeatures2KHR", (PFN_vkVoidFunction)get_features2},
        {"vkEnumerateDeviceExtensionProperties", (PFN_vkVoidFunction)get_extensions},
        {"vkGetPhysicalDeviceFormatProperties", (PFN_vkVoidFunction)get_formats},
        {"vkGetPhysicalDeviceFormatProperties2", (PFN_vkVoidFunction)get_formats2},
        {"vkGetPhysicalDeviceFormatProperties2KHR", (PFN_vkVoidFunction)get_formats2},
        {"vkGetPhysicalDeviceImageFormatProperties", (PFN_vkVoidFunction)get_image_formats},
        {"vkGetPhysicalDeviceImageFormatProperties2", (PFN_vkVoidFunction)get_image_formats2},
        {"vkGetPhysicalDeviceImageFormatProperties2KHR", (PFN_vkVoidFunction)get_image_formats2},
    };
    for (size_t i = 0; i < sizeof(own) / sizeof(*own); i++)
        if (!strcmp(name, own[i].name)) return own[i].function;
    if (!handle) return NULL;
    struct instance instance = find(handle);
    return instance.get_proc ? instance.get_proc(handle, name) : NULL;
}

EXPORT VKAPI_ATTR VkResult VKAPI_CALL vkNegotiateLoaderLayerInterfaceVersion(VkNegotiateLayerInterface *interface) {
    if (interface->loaderLayerInterfaceVersion < 2) return VK_ERROR_INITIALIZATION_FAILED;
    interface->loaderLayerInterfaceVersion = 2;
    interface->pfnGetInstanceProcAddr = get_instance_proc;
    interface->pfnGetDeviceProcAddr = memory_get_device_proc;
    interface->pfnGetPhysicalDeviceProcAddr = NULL;
    return VK_SUCCESS;
}
