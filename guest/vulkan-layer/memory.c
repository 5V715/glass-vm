/*
 * Flushes and invalidates GPU memory inside Linux.
 *
 * Mesa's gfxstream driver passes vkFlushMappedMemoryRanges and vkInvalidateMappedMemoryRanges on to
 * Android. With external blobs the memory is mapped only in Linux, but Vulkan allows these calls only
 * for memory that the caller has mapped. Android's GPU driver then works on an address it doesn't have.
 *
 * Both sides see the same physical pages, so cleaning the CPU caches here has the same effect.
 */
#include "memory.h"

#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define MAX_DEVICES 64

struct device {
    void *key;
    PFN_vkGetDeviceProcAddr get_proc;
    PFN_vkDestroyDevice destroy;
    PFN_vkAllocateMemory allocate;
    PFN_vkFreeMemory free;
    PFN_vkMapMemory map;
    PFN_vkUnmapMemory unmap;
    PFN_vkMapMemory2KHR map2;
    PFN_vkUnmapMemory2KHR unmap2;
};

struct memory {
    struct memory *next;
    void *device;
    VkDeviceMemory handle;
    VkDeviceSize size;
    /* Where offset 0 is or would be. */
    char *start;
    bool mapped;
};

static struct device devices[MAX_DEVICES];
static struct memory *memories[1024];
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static void *key_of(const void *handle) { return *(void *const *)handle; }

static struct device find(VkDevice handle) {
    struct device result = {0};
    pthread_mutex_lock(&lock);
    for (int i = 0; i < MAX_DEVICES; i++)
        if (devices[i].key == key_of(handle)) result = devices[i];
    pthread_mutex_unlock(&lock);
    return result;
}

/* The link that points to this memory, or to NULL at the end of its list. Needs the lock. */
static struct memory **link_to(VkDevice device, VkDeviceMemory handle) {
    uint64_t number = (uint64_t)(uintptr_t)handle;
    struct memory **link = &memories[(number >> 4 ^ number >> 14) % (sizeof(memories) / sizeof(*memories))];
    while (*link && ((*link)->handle != handle || (*link)->device != key_of(device))) link = &(*link)->next;
    return link;
}

static void clean_caches(char *start, VkDeviceSize size) {
#ifdef __aarch64__
    uint64_t type;
    __asm__("mrs %0, ctr_el0" : "=r"(type));
    uintptr_t line = (uintptr_t)4 << (type >> 16 & 15), end = (uintptr_t)start + size;
    for (uintptr_t at = (uintptr_t)start & ~(line - 1); at < end; at += line)
        __asm__ volatile("dc civac, %0" : : "r"(at) : "memory");
    __asm__ volatile("dsb sy" : : : "memory");
#else
    (void)start, (void)size;
    __sync_synchronize();
#endif
}

static VkResult clean(VkDevice device, uint32_t count, const VkMappedMemoryRange *ranges) {
    for (uint32_t i = 0; i < count; i++) {
        pthread_mutex_lock(&lock);
        const struct memory *found = *link_to(device, ranges[i].memory);
        struct memory memory = found ? *found : (struct memory){0};
        pthread_mutex_unlock(&lock);
        if (!memory.mapped || ranges[i].offset >= memory.size) continue;
        VkDeviceSize size = memory.size - ranges[i].offset;
        if (ranges[i].size < size) size = ranges[i].size;
        clean_caches(memory.start + ranges[i].offset, size);
    }
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL flush(VkDevice device, uint32_t count, const VkMappedMemoryRange *ranges) {
    return clean(device, count, ranges);
}

static VKAPI_ATTR VkResult VKAPI_CALL invalidate(VkDevice device, uint32_t count, const VkMappedMemoryRange *ranges) {
    return clean(device, count, ranges);
}

static VKAPI_ATTR VkResult VKAPI_CALL allocate(VkDevice device, const VkMemoryAllocateInfo *info,
                                               const VkAllocationCallbacks *allocator, VkDeviceMemory *out) {
    struct device next = find(device);
    VkResult result = next.allocate(device, info, allocator, out);
    if (result != VK_SUCCESS) return result;
    struct memory *memory = malloc(sizeof(*memory));
    if (!memory) {
        next.free(device, *out, allocator);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    *memory = (struct memory){.device = key_of(device), .handle = *out, .size = info->allocationSize};
    pthread_mutex_lock(&lock);
    struct memory **link = link_to(device, *out);
    memory->next = *link;
    *link = memory;
    pthread_mutex_unlock(&lock);
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL free_memory(VkDevice device, VkDeviceMemory handle, const VkAllocationCallbacks *allocator) {
    pthread_mutex_lock(&lock);
    struct memory **link = link_to(device, handle), *memory = *link;
    if (memory) *link = memory->next;
    pthread_mutex_unlock(&lock);
    free(memory);
    find(device).free(device, handle, allocator);
}

static void set_mapped(VkDevice device, VkDeviceMemory handle, char *start) {
    pthread_mutex_lock(&lock);
    struct memory *memory = *link_to(device, handle);
    if (memory) memory->start = start, memory->mapped = start != NULL;
    pthread_mutex_unlock(&lock);
}

static VKAPI_ATTR VkResult VKAPI_CALL map(VkDevice device, VkDeviceMemory handle, VkDeviceSize offset, VkDeviceSize size,
                                          VkMemoryMapFlags flags, void **out) {
    VkResult result = find(device).map(device, handle, offset, size, flags, out);
    if (result == VK_SUCCESS) set_mapped(device, handle, (char *)*out - offset);
    return result;
}

static VKAPI_ATTR void VKAPI_CALL unmap(VkDevice device, VkDeviceMemory handle) {
    set_mapped(device, handle, NULL);
    find(device).unmap(device, handle);
}

static VKAPI_ATTR VkResult VKAPI_CALL map2(VkDevice device, const VkMemoryMapInfoKHR *info, void **out) {
    VkResult result = find(device).map2(device, info, out);
    if (result == VK_SUCCESS) set_mapped(device, info->memory, (char *)*out - info->offset);
    return result;
}

static VKAPI_ATTR VkResult VKAPI_CALL unmap2(VkDevice device, const VkMemoryUnmapInfoKHR *info) {
    set_mapped(device, info->memory, NULL);
    return find(device).unmap2(device, info);
}

static VKAPI_ATTR void VKAPI_CALL destroy(VkDevice device, const VkAllocationCallbacks *allocator) {
    if (!device) return;
    struct device next = find(device);
    pthread_mutex_lock(&lock);
    for (int i = 0; i < MAX_DEVICES; i++)
        if (devices[i].key == next.key) devices[i].key = NULL;
    for (size_t i = 0; i < sizeof(memories) / sizeof(*memories); i++)
        for (struct memory **link = &memories[i]; *link;) {
            struct memory *memory = *link;
            if (memory->device != next.key) {
                link = &memory->next;
                continue;
            }
            *link = memory->next;
            free(memory);
        }
    pthread_mutex_unlock(&lock);
    next.destroy(device, allocator);
}

VkResult memory_add_device(VkDevice handle, PFN_vkGetDeviceProcAddr get_proc) {
#define NEXT(name) (PFN_##name) get_proc(handle, #name)
    struct device new = {
        .key = key_of(handle),
        .get_proc = get_proc,
        .destroy = NEXT(vkDestroyDevice),
        .allocate = NEXT(vkAllocateMemory),
        .free = NEXT(vkFreeMemory),
        .map = NEXT(vkMapMemory),
        .unmap = NEXT(vkUnmapMemory),
        .map2 = (PFN_vkMapMemory2KHR)get_proc(handle, "vkMapMemory2"),
        .unmap2 = (PFN_vkUnmapMemory2KHR)get_proc(handle, "vkUnmapMemory2"),
    };
    if (!new.map2) new.map2 = NEXT(vkMapMemory2KHR);
    if (!new.unmap2) new.unmap2 = NEXT(vkUnmapMemory2KHR);
    bool stored = false;
    pthread_mutex_lock(&lock);
    for (int i = 0; i < MAX_DEVICES && !stored; i++)
        if (!devices[i].key) devices[i] = new, stored = true;
    pthread_mutex_unlock(&lock);
    if (stored) return VK_SUCCESS;
    new.destroy(handle, NULL);
    return VK_ERROR_OUT_OF_HOST_MEMORY;
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL memory_get_device_proc(VkDevice handle, const char *name) {
    static const struct {
        const char *name;
        PFN_vkVoidFunction function;
    } own[] = {
        {"vkGetDeviceProcAddr", (PFN_vkVoidFunction)memory_get_device_proc},
        {"vkDestroyDevice", (PFN_vkVoidFunction)destroy},
        {"vkAllocateMemory", (PFN_vkVoidFunction)allocate},
        {"vkFreeMemory", (PFN_vkVoidFunction)free_memory},
        {"vkMapMemory", (PFN_vkVoidFunction)map},
        {"vkUnmapMemory", (PFN_vkVoidFunction)unmap},
        {"vkMapMemory2", (PFN_vkVoidFunction)map2},
        {"vkMapMemory2KHR", (PFN_vkVoidFunction)map2},
        {"vkUnmapMemory2", (PFN_vkVoidFunction)unmap2},
        {"vkUnmapMemory2KHR", (PFN_vkVoidFunction)unmap2},
        {"vkFlushMappedMemoryRanges", (PFN_vkVoidFunction)flush},
        {"vkInvalidateMappedMemoryRanges", (PFN_vkVoidFunction)invalidate},
    };
    struct device device = find(handle);
    PFN_vkVoidFunction next = device.get_proc ? device.get_proc(handle, name) : NULL;
    for (size_t i = 0; next && i < sizeof(own) / sizeof(*own); i++)
        if (!strcmp(name, own[i].name)) return own[i].function;
    return next;
}
