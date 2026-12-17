/* Runs memory.c on top of a fake driver. */
#include "memory.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define CHECK(condition) \
    if (!(condition)) return printf("failed: %s (line %d)\n", #condition, __LINE__), 1

static char storage[2][8192];
static int allocated, forwarded, destroyed, maps;

static VkResult allocate(VkDevice d, const VkMemoryAllocateInfo *i, const VkAllocationCallbacks *a, VkDeviceMemory *out) {
    (void)d, (void)i, (void)a;
    /* The same hash bucket for both. */
    *out = (VkDeviceMemory)(uintptr_t)(1 + allocated++);
    return VK_SUCCESS;
}
static VkResult map(VkDevice d, VkDeviceMemory m, VkDeviceSize o, VkDeviceSize s, VkMemoryMapFlags f, void **out) {
    (void)d, (void)s, (void)f;
    maps++;
    *out = storage[(uintptr_t)m - 1] + o;
    return VK_SUCCESS;
}
static void no_memory(void) {}
static void destroy(void) { destroyed++; }
static VkResult forward(void) { return forwarded++, VK_SUCCESS; }

static PFN_vkVoidFunction get_proc(VkDevice device, const char *name) {
    (void)device;
    if (!strcmp(name, "vkAllocateMemory")) return (PFN_vkVoidFunction)allocate;
    if (!strcmp(name, "vkMapMemory")) return (PFN_vkVoidFunction)map;
    if (!strcmp(name, "vkDestroyDevice")) return (PFN_vkVoidFunction)destroy;
    if (strstr(name, "MappedMemoryRanges")) return (PFN_vkVoidFunction)forward;
    if (strstr(name, "2")) return NULL;
    return (PFN_vkVoidFunction)no_memory;
}

int main(void) {
    void *table = NULL;
    void *object = &table;
    VkDevice device = (VkDevice)&object;
    CHECK(memory_add_device(device, (PFN_vkGetDeviceProcAddr)get_proc, true, false) == VK_SUCCESS);
#define GET(name) PFN_##name name = (PFN_##name)memory_get_device_proc(device, #name)
    GET(vkAllocateMemory);
    GET(vkMapMemory);
    GET(vkUnmapMemory);
    GET(vkFreeMemory);
    GET(vkFlushMappedMemoryRanges);
    GET(vkInvalidateMappedMemoryRanges);
    GET(vkDestroyDevice);
    CHECK(!memory_get_device_proc(device, "vkMapMemory2"));

    VkDeviceMemory memory[2];
    const VkMemoryAllocateInfo info = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = 8192};
    void *at;
    for (int i = 0; i < 2; i++) {
        CHECK(vkAllocateMemory(device, &info, NULL, &memory[i]) == VK_SUCCESS);
        CHECK(vkMapMemory(device, memory[i], 4096, VK_WHOLE_SIZE, 0, &at) == VK_SUCCESS && at == storage[i] + 4096);
        memset(at, i + 1, 4096);
    }
    const VkMappedMemoryRange ranges[] = {
        {.memory = memory[0], .offset = 4096, .size = VK_WHOLE_SIZE},
        {.memory = memory[1], .offset = 4100, .size = 10},
        {.memory = memory[1], .offset = 8000, .size = 100000},
        {.memory = memory[1], .offset = 100000, .size = VK_WHOLE_SIZE},
    };
    CHECK(vkFlushMappedMemoryRanges(device, 4, ranges) == VK_SUCCESS);
    CHECK(vkInvalidateMappedMemoryRanges(device, 4, ranges) == VK_SUCCESS);
    CHECK(storage[0][4096] == 1 && storage[0][8191] == 1 && storage[1][4100] == 2);

    /* The driver keeps the mapping. */
    vkUnmapMemory(device, memory[0]);
    CHECK(vkMapMemory(device, memory[0], 10, 20, 0, &at) == VK_SUCCESS && at == storage[0] + 10 && maps == 2);
    CHECK(vkFlushMappedMemoryRanges(device, 1, ranges) == VK_SUCCESS);
    vkFreeMemory(device, memory[0], NULL);
    CHECK(vkFlushMappedMemoryRanges(device, 2, ranges) == VK_SUCCESS);
    CHECK(forwarded == 0);
    vkDestroyDevice(device, NULL);
    CHECK(destroyed == 1 && !memory_get_device_proc(device, "vkMapMemory"));
    puts("memory.c works");
    return 0;
}
