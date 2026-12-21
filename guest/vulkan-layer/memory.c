/*
 * Flushes and invalidates GPU memory inside Linux.
 *
 * Mesa's gfxstream driver passes vkFlushMappedMemoryRanges and vkInvalidateMappedMemoryRanges on to
 * Android. With external blobs the memory is mapped only in Linux, but Vulkan allows these calls only
 * for memory that the caller has mapped. Android's GPU driver then works on an address it doesn't have.
 *
 * Both sides see the same physical pages, so cleaning the CPU caches here has the same effect.
 *
 * It is also necessary. Android's hypervisor forces Linux to use the CPU caches for this memory, but
 * the Mali GPU of a Pixel reads and writes past them. So no GPU memory is really coherent, whatever
 * Android's driver says, and layer.c tells Mesa's OpenGL driver so. That driver (zink) was written
 * for coherent memory and has gaps, which are closed here:
 * - It reads images back without invalidating the buffer. So after each wait this invalidates the
 *   buffers that images were copied to.
 * - It flushes some memory after unmapping it. So memory stays mapped until it is freed.
 * - It never flushes the upload buffers that it keeps mapped. It invalidates every buffer when mapping
 *   and flushes it when unmapping, so what was not flushed is still in use and is flushed on each
 *   submission.
 * - It flushes more than the buffer. The range is cut here, because flushing 2 MB takes a while.
 *
 * For other programs, which rely on coherent memory, everything mapped is cleaned on each submission
 * and after each wait. That is slow but correct.
 *
 * GLASSVM_VK_SHADOW=1 is for tests on other machines. Programs then get a copy of the memory, which
 * is only updated by these calls, as if the caches never wrote anything back on their own.
 */
#define _GNU_SOURCE
#include "divisor.h"
#include "keep.h"
#include "memory.h"

#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define MAX_DEVICES 64
/* Android needs a contiguous list of the pages. Above this size it takes more than 32 KB, and the
 * kernel gives up early if its memory is fragmented. */
#define EASY_SIZE (16 << 20)
#define TRIES 25

struct device {
    void *key;
    bool is_opengl, adds_divisor;
    PFN_vkCreateGraphicsPipelines create_pipelines;
    PFN_vkQueueWaitIdle wait_idle;
    PFN_vkCreateRenderPass create_pass;
    PFN_vkCreateRenderPass2 create_pass2;
    PFN_vkCmdPipelineBarrier barrier;
    PFN_vkCmdPipelineBarrier2 barrier2;
    PFN_vkGetDeviceProcAddr get_proc;
    PFN_vkDestroyDevice destroy;
    PFN_vkAllocateMemory allocate;
    PFN_vkFreeMemory free;
    PFN_vkMapMemory map;
    PFN_vkUnmapMemory unmap;
    PFN_vkBindBufferMemory bind;
    PFN_vkBindBufferMemory2 bind2;
    PFN_vkDestroyBuffer destroy_buffer;
    PFN_vkCmdCopyImageToBuffer copy;
    PFN_vkCmdCopyImageToBuffer2 copy2;
    PFN_vkWaitSemaphores wait_semaphores;
    PFN_vkGetSemaphoreCounterValue semaphore_value;
    PFN_vkWaitForFences wait_fences;
    PFN_vkGetFenceStatus fence_status;
    PFN_vkQueueSubmit submit;
    PFN_vkQueueSubmit2 submit2;
};

struct buffer;
struct memory {
    struct memory *next;
    struct buffer *buffers;
    void *device;
    VkDeviceMemory handle;
    VkDeviceSize size;
    /* NULL if it was never mapped. */
    char *start;
    /* For tests: the real memory, and what the copy at start looked like after the last update. */
    char *real, *before;
};

struct buffer {
    struct buffer *next, *next_in_memory;
    void *device;
    VkBuffer handle;
    VkDeviceMemory memory;
    VkDeviceSize offset, size;
    bool has_image_data;
    /* How often it is mapped now, and the part of the memory. */
    int mapped;
    VkDeviceSize mapped_start, mapped_end;
};

#define LISTS 1024
static struct device devices[MAX_DEVICES];
static struct memory *memories[LISTS];
static struct buffer *buffers[LISTS];
static int buffers_with_image_data, mapped_buffers;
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

static size_t list_of(const void *handle) {
    uint64_t number = (uint64_t)(uintptr_t)handle;
    return (number >> 4 ^ number >> 14) % LISTS;
}

/* The link that points to this memory, or to NULL at the end of its list. Needs the lock. */
static struct memory **link_to(VkDevice device, VkDeviceMemory handle) {
    struct memory **link = &memories[list_of((void *)handle)];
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

/* GLASSVM_VK_CLEAN=all also does it for OpenGL programs, to find out whether a flush is missing. */
static bool cleans_everything(const struct device *device) {
    const char *value = getenv("GLASSVM_VK_CLEAN");
    return !device->is_opengl || (value && !strcmp(value, "all"));
}

static bool is_shadowed(void) {
    const char *value = getenv("GLASSVM_VK_SHADOW");
    return value && *value == '1';
}

/* Like the hardware: changed bytes are written back, then everything is read again. */
static void update_copy(const struct memory *memory, VkDeviceSize offset, VkDeviceSize size) {
    for (VkDeviceSize i = offset; i < offset + size; i++)
        if (memory->start[i] != memory->before[i]) memory->real[i] = memory->start[i];
    memcpy(memory->start + offset, memory->real + offset, size);
    memcpy(memory->before + offset, memory->start + offset, size);
}

/* Needs the lock. */
static void clean_range(VkDevice device, VkDeviceMemory handle, VkDeviceSize offset, VkDeviceSize size) {
    const struct memory *memory = *link_to(device, handle);
    if (!memory || !memory->start || offset >= memory->size) return;
    if (size > memory->size - offset) size = memory->size - offset;
    if (memory->real) update_copy(memory, offset, size);
    else clean_caches(memory->start + offset, size);
}

/* The buffer that this range starts in. Needs the lock. */
static struct buffer *buffer_at(VkDevice device, const VkMappedMemoryRange *range) {
    const struct memory *memory = *link_to(device, range->memory);
    struct buffer *buffer = memory ? memory->buffers : NULL;
    while (buffer && (range->offset < buffer->offset || range->offset >= buffer->offset + buffer->size))
        buffer = buffer->next_in_memory;
    return buffer;
}

static void forget_mapping(struct buffer *buffer) {
    if (buffer->mapped) mapped_buffers--;
    buffer->mapped = 0;
}

static VKAPI_ATTR VkResult VKAPI_CALL flush(VkDevice device, uint32_t count, const VkMappedMemoryRange *ranges) {
    bool is_opengl = find(device).is_opengl;
    pthread_mutex_lock(&lock);
    for (uint32_t i = 0; i < count; i++) {
        struct buffer *buffer = is_opengl ? buffer_at(device, &ranges[i]) : NULL;
        VkDeviceSize size = ranges[i].size;
        if (buffer) {
            VkDeviceSize rest = buffer->offset + buffer->size - ranges[i].offset;
            if (size > rest) size = rest;
            if (buffer->mapped == 1) forget_mapping(buffer);
            else if (buffer->mapped) buffer->mapped--;
        }
        clean_range(device, ranges[i].memory, ranges[i].offset, size);
    }
    pthread_mutex_unlock(&lock);
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL invalidate(VkDevice device, uint32_t count, const VkMappedMemoryRange *ranges) {
    bool is_opengl = find(device).is_opengl;
    pthread_mutex_lock(&lock);
    for (uint32_t i = 0; i < count; i++) {
        VkDeviceSize start = ranges[i].offset, end = ranges[i].size == VK_WHOLE_SIZE ? VK_WHOLE_SIZE : start + ranges[i].size;
        clean_range(device, ranges[i].memory, start, ranges[i].size);
        struct buffer *buffer = is_opengl ? buffer_at(device, &ranges[i]) : NULL;
        if (!buffer) continue;
        if (end > buffer->offset + buffer->size) end = buffer->offset + buffer->size;
        if (!buffer->mapped) {
            mapped_buffers++;
            buffer->mapped_start = start;
            buffer->mapped_end = end;
        }
        buffer->mapped++;
        if (start < buffer->mapped_start) buffer->mapped_start = start;
        if (end > buffer->mapped_end) buffer->mapped_end = end;
    }
    pthread_mutex_unlock(&lock);
    return VK_SUCCESS;
}

/* Needs the lock. */
static void clean_everything(VkDevice device) {
    for (int i = 0; i < LISTS; i++)
        for (struct memory *memory = memories[i]; memory; memory = memory->next)
            if (memory->start && memory->device == key_of(device)) clean_range(device, memory->handle, 0, memory->size);
}

/* A queue has the same dispatch pointer as its device, so it also works as a key. */
static struct device before_submit(VkQueue queue) {
    VkDevice device = (VkDevice)queue;
    struct device next = find(device);
    pthread_mutex_lock(&lock);
    if (cleans_everything(&next)) clean_everything(device);
    for (int i = 0; mapped_buffers && i < LISTS; i++)
        for (struct buffer *buffer = buffers[i]; buffer; buffer = buffer->next)
            if (buffer->mapped && buffer->device == key_of(device))
                clean_range(device, buffer->memory, buffer->mapped_start, buffer->mapped_end - buffer->mapped_start);
    pthread_mutex_unlock(&lock);
    return next;
}

/* GLASSVM_VK_SYNC=1: waits until the GPU has really done each submission. If gfxstream reported work
 * as done too early, Mesa would overwrite upload memory that the GPU still reads. For a test. */
static VkResult after_submit(VkQueue queue, VkResult result) {
    static int wanted = -1;
    if (wanted < 0) wanted = getenv("GLASSVM_VK_SYNC") && *getenv("GLASSVM_VK_SYNC") == '1';
    if (!wanted || result != VK_SUCCESS) return result;
    struct device device = find((VkDevice)queue);
    return device.wait_idle ? device.wait_idle(queue) : result;
}

static VKAPI_ATTR VkResult VKAPI_CALL submit(VkQueue queue, uint32_t count, const VkSubmitInfo *infos, VkFence fence) {
    return after_submit(queue, before_submit(queue).submit(queue, count, infos, fence));
}

static VKAPI_ATTR VkResult VKAPI_CALL submit2(VkQueue queue, uint32_t count, const VkSubmitInfo2 *infos, VkFence fence) {
    return after_submit(queue, before_submit(queue).submit2(queue, count, infos, fence));
}

static VKAPI_ATTR VkResult VKAPI_CALL allocate(VkDevice device, const VkMemoryAllocateInfo *info,
                                               const VkAllocationCallbacks *allocator, VkDeviceMemory *out) {
    struct device next = find(device);
    VkResult result = next.allocate(device, info, allocator, out);
    int tries = 1;
    for (; result == VK_ERROR_OUT_OF_HOST_MEMORY && info->allocationSize > EASY_SIZE && tries < TRIES; tries++) {
        usleep(10000);
        result = next.allocate(device, info, allocator, out);
    }
    if (tries > 1)
        fprintf(stderr, "glassvm: %llu bytes of GPU memory: %s after %d tries\n", (unsigned long long)info->allocationSize,
                result == VK_SUCCESS ? "allocated" : "failed", tries);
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

static void drop_memory(struct memory *memory) {
    if (memory && memory->real) {
        free(memory->start);
        free(memory->before);
    }
    free(memory);
}

static VKAPI_ATTR void VKAPI_CALL free_memory(VkDevice device, VkDeviceMemory handle, const VkAllocationCallbacks *allocator) {
    pthread_mutex_lock(&lock);
    struct memory **link = link_to(device, handle), *memory = *link;
    if (memory) *link = memory->next;
    drop_memory(memory);
    pthread_mutex_unlock(&lock);
    find(device).free(device, handle, allocator);
}

static VKAPI_ATTR VkResult VKAPI_CALL map(VkDevice device, VkDeviceMemory handle, VkDeviceSize offset, VkDeviceSize size,
                                          VkMemoryMapFlags flags, void **out) {
    (void)size;
    struct device next = find(device);
    VkResult result = VK_SUCCESS;
    pthread_mutex_lock(&lock);
    struct memory *memory = *link_to(device, handle);
    void *start = NULL;
    if (!memory) result = VK_ERROR_MEMORY_MAP_FAILED;
    else if (!memory->start) result = next.map(device, handle, 0, VK_WHOLE_SIZE, flags, &start);
    if (start && is_shadowed()) {
        memory->real = start;
        memory->start = aligned_alloc(4096, (memory->size + 4095) & ~4095ull);
        memory->before = malloc(memory->size);
        memcpy(memory->start, start, memory->size);
        memcpy(memory->before, start, memory->size);
    } else if (start) {
        memory->start = start;
        /* The caches may still know what the pages contained before. */
        clean_caches(start, memory->size);
    }
    if (result == VK_SUCCESS) *out = memory->start + offset;
    pthread_mutex_unlock(&lock);
    return result;
}

static VKAPI_ATTR void VKAPI_CALL unmap(VkDevice device, VkDeviceMemory handle) { (void)device, (void)handle; }

static VKAPI_ATTR VkResult VKAPI_CALL map2(VkDevice device, const VkMemoryMapInfoKHR *info, void **out) {
    return map(device, info->memory, info->offset, info->size, info->flags, out);
}

static VKAPI_ATTR VkResult VKAPI_CALL unmap2(VkDevice device, const VkMemoryUnmapInfoKHR *info) {
    (void)device, (void)info;
    return VK_SUCCESS;
}

/* ---------------------------------------------------------------- images copied to buffers */

static struct buffer **link_to_buffer(void *device_key, VkBuffer handle) {
    struct buffer **link = &buffers[list_of((void *)handle)];
    while (*link && ((*link)->handle != handle || (*link)->device != device_key)) link = &(*link)->next;
    return link;
}

static void remember(VkDevice device, VkBuffer handle, VkDeviceMemory memory, VkDeviceSize offset) {
    PFN_vkGetBufferMemoryRequirements get =
        (PFN_vkGetBufferMemoryRequirements)find(device).get_proc(device, "vkGetBufferMemoryRequirements");
    VkMemoryRequirements needs;
    get(device, handle, &needs);
    struct buffer *buffer = malloc(sizeof(*buffer));
    if (!buffer) return;
    *buffer = (struct buffer){.device = key_of(device), .handle = handle, .memory = memory, .offset = offset, .size = needs.size};
    pthread_mutex_lock(&lock);
    struct buffer **link = &buffers[list_of((void *)handle)];
    buffer->next = *link;
    *link = buffer;
    struct memory *owner = *link_to(device, memory);
    if (owner) {
        buffer->next_in_memory = owner->buffers;
        owner->buffers = buffer;
    }
    pthread_mutex_unlock(&lock);
}

static VKAPI_ATTR VkResult VKAPI_CALL bind(VkDevice device, VkBuffer buffer, VkDeviceMemory memory, VkDeviceSize offset) {
    VkResult result = find(device).bind(device, buffer, memory, offset);
    if (result == VK_SUCCESS) remember(device, buffer, memory, offset);
    return result;
}

static VKAPI_ATTR VkResult VKAPI_CALL bind2(VkDevice device, uint32_t count, const VkBindBufferMemoryInfo *infos) {
    VkResult result = find(device).bind2(device, count, infos);
    for (uint32_t i = 0; result == VK_SUCCESS && i < count; i++)
        remember(device, infos[i].buffer, infos[i].memory, infos[i].memoryOffset);
    return result;
}

static VKAPI_ATTR void VKAPI_CALL destroy_buffer(VkDevice device, VkBuffer handle, const VkAllocationCallbacks *allocator) {
    pthread_mutex_lock(&lock);
    struct buffer **link = link_to_buffer(key_of(device), handle), *buffer = *link;
    if (buffer) {
        *link = buffer->next;
        buffers_with_image_data -= buffer->has_image_data;
        forget_mapping(buffer);
        struct memory *owner = *link_to(device, buffer->memory);
        for (struct buffer **at = owner ? &owner->buffers : NULL; at && *at; at = &(*at)->next_in_memory)
            if (*at == buffer) {
                *at = buffer->next_in_memory;
                break;
            }
    }
    pthread_mutex_unlock(&lock);
    free(buffer);
    find(device).destroy_buffer(device, handle, allocator);
}

static void will_get_image_data(VkCommandBuffer commands, VkBuffer handle) {
    pthread_mutex_lock(&lock);
    struct buffer *buffer = *link_to_buffer(key_of(commands), handle);
    if (buffer && !buffer->has_image_data) {
        buffer->has_image_data = true;
        buffers_with_image_data++;
    }
    pthread_mutex_unlock(&lock);
}

static VKAPI_ATTR void VKAPI_CALL copy(VkCommandBuffer commands, VkImage image, VkImageLayout layout, VkBuffer buffer,
                                       uint32_t count, const VkBufferImageCopy *regions) {
    will_get_image_data(commands, buffer);
    find((VkDevice)commands).copy(commands, image, layout, buffer, count, regions);
}

static VKAPI_ATTR void VKAPI_CALL copy2(VkCommandBuffer commands, const VkCopyImageToBufferInfo2 *info) {
    will_get_image_data(commands, info->dstBuffer);
    find((VkDevice)commands).copy2(commands, info);
}

/* The GPU has finished something. It is not known what, so this repeats for as long as a buffer lives. */
static VkResult after_wait(VkDevice device, VkResult result) {
    if (result != VK_SUCCESS) return result;
    struct device next = find(device);
    pthread_mutex_lock(&lock);
    if (cleans_everything(&next)) clean_everything(device);
    for (int i = 0; buffers_with_image_data && i < LISTS; i++)
        for (struct buffer *buffer = buffers[i]; buffer; buffer = buffer->next)
            if (buffer->has_image_data && buffer->device == key_of(device))
                clean_range(device, buffer->memory, buffer->offset, buffer->size);
    pthread_mutex_unlock(&lock);
    return result;
}

static VKAPI_ATTR VkResult VKAPI_CALL wait_semaphores(VkDevice device, const VkSemaphoreWaitInfo *info, uint64_t timeout) {
    return after_wait(device, find(device).wait_semaphores(device, info, timeout));
}

static VKAPI_ATTR VkResult VKAPI_CALL semaphore_value(VkDevice device, VkSemaphore semaphore, uint64_t *value) {
    return after_wait(device, find(device).semaphore_value(device, semaphore, value));
}

static VKAPI_ATTR VkResult VKAPI_CALL wait_fences(VkDevice device, uint32_t count, const VkFence *fences, VkBool32 all,
                                                  uint64_t timeout) {
    return after_wait(device, find(device).wait_fences(device, count, fences, all, timeout));
}

static VKAPI_ATTR VkResult VKAPI_CALL fence_status(VkDevice device, VkFence fence) {
    return after_wait(device, find(device).fence_status(device, fence));
}

/* ---------------------------------------------------------------- devices */

static VKAPI_ATTR void VKAPI_CALL destroy(VkDevice device, const VkAllocationCallbacks *allocator) {
    if (!device) return;
    struct device next = find(device);
    pthread_mutex_lock(&lock);
    for (int i = 0; i < MAX_DEVICES; i++)
        if (devices[i].key == next.key) devices[i].key = NULL;
    for (size_t i = 0; i < LISTS; i++) {
        for (struct buffer **link = &buffers[i]; *link;) {
            struct buffer *buffer = *link;
            if (buffer->device != next.key) {
                link = &buffer->next;
                continue;
            }
            *link = buffer->next;
            buffers_with_image_data -= buffer->has_image_data;
            forget_mapping(buffer);
            free(buffer);
        }
        for (struct memory **link = &memories[i]; *link;) {
            struct memory *memory = *link;
            if (memory->device != next.key) {
                link = &memory->next;
                continue;
            }
            *link = memory->next;
            drop_memory(memory);
        }
    }
    pthread_mutex_unlock(&lock);
    next.destroy(device, allocator);
}

static VKAPI_ATTR VkResult VKAPI_CALL create_pipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
                                                       const VkGraphicsPipelineCreateInfo *infos,
                                                       const VkAllocationCallbacks *allocator, VkPipeline *out) {
    return divisor_create_pipelines(find(device).create_pipelines, device, cache, count, infos, allocator, out);
}

static VKAPI_ATTR VkResult VKAPI_CALL create_pass(VkDevice device, const VkRenderPassCreateInfo *info,
                                                  const VkAllocationCallbacks *allocator, VkRenderPass *out) {
    return keep_create_render_pass(find(device).create_pass, device, info, allocator, out);
}

static VKAPI_ATTR VkResult VKAPI_CALL create_pass2(VkDevice device, const VkRenderPassCreateInfo2 *info,
                                                   const VkAllocationCallbacks *allocator, VkRenderPass *out) {
    return keep_create_render_pass2(find(device).create_pass2, device, info, allocator, out);
}

static VKAPI_ATTR void VKAPI_CALL barrier(VkCommandBuffer buffer, VkPipelineStageFlags from, VkPipelineStageFlags to,
                                          VkDependencyFlags flags, uint32_t memory_count, const VkMemoryBarrier *memory,
                                          uint32_t buffer_count, const VkBufferMemoryBarrier *buffers, uint32_t image_count,
                                          const VkImageMemoryBarrier *images) {
    /* A command buffer shares the dispatch key of its device. */
    keep_barrier(find((VkDevice)buffer).barrier, buffer, from, to, flags, memory_count, memory, buffer_count, buffers, image_count, images);
}

static VKAPI_ATTR void VKAPI_CALL barrier2(VkCommandBuffer buffer, const VkDependencyInfo *info) {
    keep_barrier2(find((VkDevice)buffer).barrier2, buffer, info);
}

VkResult memory_add_device(VkDevice handle, PFN_vkGetDeviceProcAddr get_proc, bool is_opengl, bool adds_divisor) {
#define NEXT(name) (PFN_##name) get_proc(handle, #name)
#define NEXT2(name) (PFN_##name)(get_proc(handle, #name) ? get_proc(handle, #name) : get_proc(handle, #name "KHR"))
    struct device new = {
        .key = key_of(handle),
        .is_opengl = is_opengl,
        .adds_divisor = adds_divisor,
        .create_pipelines = NEXT(vkCreateGraphicsPipelines),
        .wait_idle = NEXT(vkQueueWaitIdle),
        .create_pass = NEXT(vkCreateRenderPass),
        .create_pass2 = NEXT2(vkCreateRenderPass2),
        .barrier = NEXT(vkCmdPipelineBarrier),
        .barrier2 = NEXT2(vkCmdPipelineBarrier2),
        .get_proc = get_proc,
        .destroy = NEXT(vkDestroyDevice),
        .allocate = NEXT(vkAllocateMemory),
        .free = NEXT(vkFreeMemory),
        .map = NEXT(vkMapMemory),
        .unmap = NEXT(vkUnmapMemory),
        .bind = NEXT(vkBindBufferMemory),
        .bind2 = NEXT2(vkBindBufferMemory2),
        .destroy_buffer = NEXT(vkDestroyBuffer),
        .copy = NEXT(vkCmdCopyImageToBuffer),
        .copy2 = NEXT2(vkCmdCopyImageToBuffer2),
        .wait_semaphores = NEXT2(vkWaitSemaphores),
        .semaphore_value = NEXT2(vkGetSemaphoreCounterValue),
        .wait_fences = NEXT(vkWaitForFences),
        .fence_status = NEXT(vkGetFenceStatus),
        .submit = NEXT(vkQueueSubmit),
        .submit2 = NEXT2(vkQueueSubmit2),
    };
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
        {"vkBindBufferMemory", (PFN_vkVoidFunction)bind},
        {"vkBindBufferMemory2", (PFN_vkVoidFunction)bind2},
        {"vkBindBufferMemory2KHR", (PFN_vkVoidFunction)bind2},
        {"vkDestroyBuffer", (PFN_vkVoidFunction)destroy_buffer},
        {"vkCmdCopyImageToBuffer", (PFN_vkVoidFunction)copy},
        {"vkCmdCopyImageToBuffer2", (PFN_vkVoidFunction)copy2},
        {"vkCmdCopyImageToBuffer2KHR", (PFN_vkVoidFunction)copy2},
        {"vkWaitSemaphores", (PFN_vkVoidFunction)wait_semaphores},
        {"vkWaitSemaphoresKHR", (PFN_vkVoidFunction)wait_semaphores},
        {"vkGetSemaphoreCounterValue", (PFN_vkVoidFunction)semaphore_value},
        {"vkGetSemaphoreCounterValueKHR", (PFN_vkVoidFunction)semaphore_value},
        {"vkWaitForFences", (PFN_vkVoidFunction)wait_fences},
        {"vkGetFenceStatus", (PFN_vkVoidFunction)fence_status},
        {"vkQueueSubmit", (PFN_vkVoidFunction)submit},
        {"vkQueueSubmit2", (PFN_vkVoidFunction)submit2},
        {"vkQueueSubmit2KHR", (PFN_vkVoidFunction)submit2},
        {"vkFlushMappedMemoryRanges", (PFN_vkVoidFunction)flush},
        {"vkInvalidateMappedMemoryRanges", (PFN_vkVoidFunction)invalidate},
    };
    struct device device = find(handle);
    if (device.adds_divisor && !strcmp(name, "vkCreateGraphicsPipelines")) return (PFN_vkVoidFunction)create_pipelines;
    if (device.is_opengl && keep_wanted()) {
        static const struct {
            const char *name;
            PFN_vkVoidFunction function;
        } keeping[] = {
            {"vkCreateRenderPass", (PFN_vkVoidFunction)create_pass},
            {"vkCreateRenderPass2", (PFN_vkVoidFunction)create_pass2},
            {"vkCreateRenderPass2KHR", (PFN_vkVoidFunction)create_pass2},
            {"vkCmdPipelineBarrier", (PFN_vkVoidFunction)barrier},
            {"vkCmdPipelineBarrier2", (PFN_vkVoidFunction)barrier2},
            {"vkCmdPipelineBarrier2KHR", (PFN_vkVoidFunction)barrier2},
        };
        for (size_t i = 0; i < sizeof(keeping) / sizeof(*keeping); i++)
            if (!strcmp(name, keeping[i].name)) return device.get_proc(handle, name) ? keeping[i].function : NULL;
    }
    PFN_vkVoidFunction next = device.get_proc ? device.get_proc(handle, name) : NULL;
    for (size_t i = 0; next && i < sizeof(own) / sizeof(*own); i++)
        if (!strcmp(name, own[i].name)) return own[i].function;
    return next;
}
