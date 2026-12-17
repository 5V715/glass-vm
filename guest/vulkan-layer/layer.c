/*
 * Vulkan layer for "GPU for apps" mode. Apps render on the GPU and pass finished frames to the
 * desktop as plain shared memory.
 *
 * - It hides the extensions for sharing GPU memory. Creating such a buffer crashes Android's side
 *   of gfxstream on a Pixel 9a, which takes the whole VM down.
 * - It reports the GPU as a CPU device. Mesa's OpenGL driver (zink) passes frames as shared memory
 *   only for those.
 *
 * It works on instance level only, so it costs nothing while rendering.
 */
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
};

static struct instance instances[MAX_INSTANCES];
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static const char *const HIDDEN[] = {
    "VK_KHR_external_memory_fd",
    "VK_EXT_external_memory_dma_buf",
    "VK_EXT_image_drm_format_modifier",
};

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
    };
    if (!new.properties2)
        new.properties2 = (PFN_vkGetPhysicalDeviceProperties2)get_proc(*out, "vkGetPhysicalDeviceProperties2KHR");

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

static VKAPI_ATTR void VKAPI_CALL get_properties(VkPhysicalDevice device, VkPhysicalDeviceProperties *out) {
    find(device).properties(device, out);
    out->deviceType = VK_PHYSICAL_DEVICE_TYPE_CPU;
}

static VKAPI_ATTR void VKAPI_CALL get_properties2(VkPhysicalDevice device, VkPhysicalDeviceProperties2 *out) {
    find(device).properties2(device, out);
    out->properties.deviceType = VK_PHYSICAL_DEVICE_TYPE_CPU;
}

static bool is_hidden(const char *name) {
    for (size_t i = 0; i < sizeof(HIDDEN) / sizeof(*HIDDEN); i++)
        if (!strcmp(name, HIDDEN[i])) return true;
    return false;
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

    uint32_t visible = 0;
    for (uint32_t i = 0; i < total; i++) {
        if (is_hidden(all[i].extensionName)) continue;
        if (out && visible < *count) out[visible] = all[i];
        visible++;
    }
    free(all);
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
        {"vkDestroyInstance", (PFN_vkVoidFunction)destroy_instance},
        {"vkGetPhysicalDeviceProperties", (PFN_vkVoidFunction)get_properties},
        {"vkGetPhysicalDeviceProperties2", (PFN_vkVoidFunction)get_properties2},
        {"vkGetPhysicalDeviceProperties2KHR", (PFN_vkVoidFunction)get_properties2},
        {"vkEnumerateDeviceExtensionProperties", (PFN_vkVoidFunction)get_extensions},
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
    interface->pfnGetDeviceProcAddr = NULL;
    interface->pfnGetPhysicalDeviceProcAddr = NULL;
    return VK_SUCCESS;
}
