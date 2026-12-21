/*
 * Records the first Vulkan calls of a program in the kernel log. When Android's side crashes, the
 * VM dies at once, and the last line shows which call did it. The kernel log goes straight to the
 * serial console, so unlike normal output it is not lost with the VM. GLASSVM_VK_TRACE is 1 for all
 * programs, or the name of the one to record. With "stderr" the calls go to the terminal instead.
 *
 * A call is written before it is made. Drivers for virtual machines only queue most calls. So after
 * each submission this asks for something that only the other side can answer, and waits a moment.
 * It must not wait for the GPU itself: the work may depend on a later call.
 */
#define _GNU_SOURCE
#include "trace.h"

#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define LINES limit_of("GLASSVM_VK_TRACE_LINES", 500)
#define SHADERS_IN_FULL limit_of("GLASSVM_VK_TRACE_SHADERS", 0)
#define U(x) ((unsigned)(x))

static PFN_vkGetDeviceProcAddr next_get_device_proc;
static VkDevice the_device;
static atomic_int lines, shaders;

int trace_wanted(void) {
    const char *value = getenv("GLASSVM_VK_TRACE");
    return value && *value && (!strcmp(value, "1") || !strcmp(value, "stderr") || !strcmp(value, program_invocation_short_name));
}

static int limit_of(const char *name, int otherwise) {
    const char *value = getenv(name);
    return value ? atoi(value) : otherwise;
}

static bool active(void) { return atomic_load(&lines) < LINES; }

static void say(const char *format, ...) {
    static atomic_int output = -1;
    int number = atomic_fetch_add(&lines, 1);
    if (number >= LINES) return;
    int fd = atomic_load(&output);
    if (fd < 0) {
        fd = strcmp(getenv("GLASSVM_VK_TRACE"), "stderr") ? open("/dev/kmsg", O_WRONLY | O_CLOEXEC) : -1;
        if (fd < 0) fd = STDERR_FILENO;
        atomic_store(&output, fd);
    }
    char line[900];
    int length = snprintf(line, sizeof(line), "%svk %d: ", fd == STDERR_FILENO ? "" : "<3>", number);
    va_list arguments;
    va_start(arguments, format);
    vsnprintf(line + length, sizeof(line) - length - 1, format, arguments);
    va_end(arguments);
    strcat(line, "\n");
    if (write(fd, line, strlen(line)) < 0) return;
}

/* The structure types behind pNext, which show the extensions and features in use. */
static const char *chain(const void *next, char *out, size_t size) {
    size_t used = 0;
    out[0] = 0;
    for (const VkBaseInStructure *s = next; s && used + 16 < size; s = s->pNext)
        used += snprintf(out + used, size - used, "%s%d", used ? "," : "", s->sType);
    return out;
}

static void dump_shader(const uint32_t *code, size_t bytes) {
    static const char digits[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    const unsigned char *in = (const unsigned char *)code;
    for (size_t i = 0; i < bytes;) {
        char text[361];
        size_t n = 0;
        for (; i < bytes && n + 4 < sizeof(text); i += 3) {
            unsigned v = in[i] << 16 | (i + 1 < bytes ? in[i + 1] << 8 : 0) | (i + 2 < bytes ? in[i + 2] : 0);
            for (int shift = 18; shift >= 0; shift -= 6) text[n++] = digits[v >> shift & 63];
        }
        text[n] = 0;
        say("spirv %s", text);
    }
}

#define RESULT(name, parameters, arguments, ...)            \
    static PFN_vk##name next_##name;                        \
    static VKAPI_ATTR VkResult VKAPI_CALL my_##name parameters { \
        char extra[300];                                    \
        (void)extra;                                        \
        if (active()) say(#name " " __VA_ARGS__);           \
        VkResult result = next_##name arguments;            \
        if (result != VK_SUCCESS && active()) say(#name " returned %d", result); \
        return result;                                      \
    }
#define VOID(name, parameters, arguments, ...)              \
    static PFN_vk##name next_##name;                        \
    static VKAPI_ATTR void VKAPI_CALL my_##name parameters { \
        char extra[300];                                    \
        (void)extra;                                        \
        if (active()) say(#name " " __VA_ARGS__);           \
        next_##name arguments;                              \
    }
#define CHAIN chain(info->pNext, extra, sizeof(extra))
#define CREATE(name, type, ...) \
    RESULT(Create##name, (VkDevice d, const Vk##name##CreateInfo *info, const VkAllocationCallbacks *a, type *out), \
           (d, info, a, out), __VA_ARGS__)

/* ---------------------------------------------------------------- objects */

CREATE(PipelineLayout, VkPipelineLayout, "sets=%u constants=%u", info->setLayoutCount, info->pushConstantRangeCount)
CREATE(PipelineCache, VkPipelineCache, "bytes=%zu", info->initialDataSize)
CREATE(DescriptorPool, VkDescriptorPool, "flags=%x sets=%u next=%s", info->flags, info->maxSets, CHAIN)
CREATE(DescriptorUpdateTemplate, VkDescriptorUpdateTemplate, "type=%d entries=%u", info->templateType, info->descriptorUpdateEntryCount)
CREATE(RenderPass, VkRenderPass, "attachments=%u", info->attachmentCount)
CREATE(Framebuffer, VkFramebuffer, "flags=%x %ux%u next=%s", info->flags, info->width, info->height, CHAIN)
CREATE(Image, VkImage, "flags=%x type=%d format=%d %ux%u levels=%u layers=%u samples=%d tiling=%d usage=%x next=%s", info->flags,
       info->imageType, info->format, info->extent.width, info->extent.height, info->mipLevels, info->arrayLayers,
       info->samples, info->tiling, info->usage, CHAIN)
CREATE(ImageView, VkImageView, "type=%d format=%d swizzle=%d%d%d%d aspect=%x next=%s", info->viewType, info->format,
       info->components.r, info->components.g, info->components.b, info->components.a, info->subresourceRange.aspectMask, CHAIN)
CREATE(Buffer, VkBuffer, "flags=%x size=%llu usage=%x next=%s", info->flags, (unsigned long long)info->size, info->usage, CHAIN)
CREATE(BufferView, VkBufferView, "format=%d", info->format)
CREATE(Sampler, VkSampler, "flags=%x next=%s", info->flags, CHAIN)
CREATE(Semaphore, VkSemaphore, "next=%s", CHAIN)
CREATE(Fence, VkFence, "next=%s", CHAIN)
CREATE(QueryPool, VkQueryPool, "type=%d count=%u", info->queryType, info->queryCount)
RESULT(CreateSwapchainKHR, (VkDevice d, const VkSwapchainCreateInfoKHR *info, const VkAllocationCallbacks *a, VkSwapchainKHR *out),
       (d, info, a, out), "flags=%x images=%u format=%d %ux%u mode=%d usage=%x next=%s", info->flags, info->minImageCount,
       info->imageFormat, info->imageExtent.width, info->imageExtent.height, info->presentMode, info->imageUsage, CHAIN)
/* Per attachment: format, load and store op, initial and final layout. Mali throws away what is "don't care" (2). */
#define ATTACHMENT(k) info->attachmentCount > k ? (int)info->pAttachments[k].format : -1, \
    info->attachmentCount > k ? (int)info->pAttachments[k].loadOp : -1, info->attachmentCount > k ? (int)info->pAttachments[k].storeOp : -1, \
    info->attachmentCount > k ? (int)info->pAttachments[k].initialLayout : -1, info->attachmentCount > k ? (int)info->pAttachments[k].finalLayout : -1
RESULT(CreateRenderPass2, (VkDevice d, const VkRenderPassCreateInfo2 *info, const VkAllocationCallbacks *a, VkRenderPass *out),
       (d, info, a, out), "attachments=%u subpasses=%u [%d load=%d store=%d %d>%d] [%d load=%d store=%d %d>%d] next=%s",
       info->attachmentCount, info->subpassCount, ATTACHMENT(0), ATTACHMENT(1), CHAIN)

static PFN_vkCreateDescriptorSetLayout next_CreateDescriptorSetLayout;
static VKAPI_ATTR VkResult VKAPI_CALL my_CreateDescriptorSetLayout(VkDevice d, const VkDescriptorSetLayoutCreateInfo *info,
                                                                   const VkAllocationCallbacks *a, VkDescriptorSetLayout *out) {
    if (active()) {
        char extra[300], text[400] = "";
        size_t used = 0;
        for (uint32_t i = 0; i < info->bindingCount && used + 40 < sizeof(text); i++)
            used += snprintf(text + used, sizeof(text) - used, " [%u type=%d count=%u stages=%x]", info->pBindings[i].binding,
                             info->pBindings[i].descriptorType, info->pBindings[i].descriptorCount, info->pBindings[i].stageFlags);
        say("CreateDescriptorSetLayout flags=%x next=%s%s", info->flags, CHAIN, text);
    }
    return next_CreateDescriptorSetLayout(d, info, a, out);
}

static PFN_vkCreateShaderModule next_CreateShaderModule;
static VKAPI_ATTR VkResult VKAPI_CALL my_CreateShaderModule(VkDevice d, const VkShaderModuleCreateInfo *info,
                                                            const VkAllocationCallbacks *a, VkShaderModule *out) {
    if (active()) {
        /* Values the GPU may compute in 16 bits, see precision.c. */
        int relaxed = 0;
        for (size_t at = 5, words = info->codeSize / 4; at < words && info->pCode[at] >> 16; at += info->pCode[at] >> 16) {
            uint32_t op = info->pCode[at] & 0xffff, count = info->pCode[at] >> 16;
            relaxed += (op == 71 && count == 3 && info->pCode[at + 2] == 0) || (op == 72 && count == 4 && info->pCode[at + 3] == 0);
        }
        say("CreateShaderModule bytes=%zu version=%x relaxed=%d", info->codeSize, info->pCode[1], relaxed);
        if (atomic_fetch_add(&shaders, 1) < SHADERS_IN_FULL) dump_shader(info->pCode, info->codeSize);
    }
    VkResult result = next_CreateShaderModule(d, info, a, out);
    if (active()) say("CreateShaderModule returned %d, %p", result, result == VK_SUCCESS ? (void *)*out : NULL);
    return result;
}

static PFN_vkCreateGraphicsPipelines next_CreateGraphicsPipelines;
static VKAPI_ATTR VkResult VKAPI_CALL my_CreateGraphicsPipelines(VkDevice d, VkPipelineCache cache, uint32_t count,
                                                                 const VkGraphicsPipelineCreateInfo *infos,
                                                                 const VkAllocationCallbacks *a, VkPipeline *out) {
    for (uint32_t i = 0; i < count && active(); i++) {
        const VkGraphicsPipelineCreateInfo *info = &infos[i];
        char extra[300], text[500] = "";
        size_t used = 0;
        for (uint32_t s = 0; s < info->stageCount && used + 80 < sizeof(text); s++)
            used += snprintf(text + used, sizeof(text) - used, " [stage=%x module=%p special=%u]", info->pStages[s].stage,
                             (void *)info->pStages[s].module,
                             info->pStages[s].pSpecializationInfo ? info->pStages[s].pSpecializationInfo->mapEntryCount : 0);
        used += snprintf(text + used, sizeof(text) - used, " dynamic=");
        const VkPipelineDynamicStateCreateInfo *dynamic = info->pDynamicState;
        for (uint32_t s = 0; dynamic && s < dynamic->dynamicStateCount && used + 14 < sizeof(text); s++)
            used += snprintf(text + used, sizeof(text) - used, "%d,", dynamic->pDynamicStates[s]);
        say("CreateGraphicsPipelines flags=%x cache=%d pass=%d next=%s%s", info->flags, cache != VK_NULL_HANDLE,
            info->renderPass != VK_NULL_HANDLE, CHAIN, text);
    }
    VkResult result = next_CreateGraphicsPipelines(d, cache, count, infos, a, out);
    if (active()) say("CreateGraphicsPipelines returned %d", result);
    return result;
}

RESULT(CreateComputePipelines, (VkDevice d, VkPipelineCache c, uint32_t n, const VkComputePipelineCreateInfo *info,
       const VkAllocationCallbacks *a, VkPipeline *out), (d, c, n, info, a, out), "%u next=%s", n, CHAIN)
RESULT(AllocateDescriptorSets, (VkDevice d, const VkDescriptorSetAllocateInfo *info, VkDescriptorSet *out), (d, info, out),
       "%u", info->descriptorSetCount)
RESULT(AllocateMemory, (VkDevice d, const VkMemoryAllocateInfo *info, const VkAllocationCallbacks *a, VkDeviceMemory *out),
       (d, info, a, out), "size=%llu type=%u next=%s", (unsigned long long)info->allocationSize, info->memoryTypeIndex, CHAIN)
RESULT(BindBufferMemory, (VkDevice d, VkBuffer b, VkDeviceMemory m, VkDeviceSize o), (d, b, m, o), "at=%llu", (unsigned long long)o)
RESULT(BindImageMemory, (VkDevice d, VkImage b, VkDeviceMemory m, VkDeviceSize o), (d, b, m, o), "at=%llu", (unsigned long long)o)
RESULT(BindImageMemory2, (VkDevice d, uint32_t n, const VkBindImageMemoryInfo *info), (d, n, info), "%u next=%s", n, CHAIN)
RESULT(MapMemory, (VkDevice d, VkDeviceMemory m, VkDeviceSize o, VkDeviceSize s, VkMemoryMapFlags f, void **p), (d, m, o, s, f, p), "")
RESULT(FlushMappedMemoryRanges, (VkDevice d, uint32_t n, const VkMappedMemoryRange *r), (d, n, r), "reaches Android")
RESULT(InvalidateMappedMemoryRanges, (VkDevice d, uint32_t n, const VkMappedMemoryRange *r), (d, n, r), "reaches Android")
RESULT(GetMemoryFdKHR, (VkDevice d, const VkMemoryGetFdInfoKHR *info, int *fd), (d, info, fd), "type=%x", info->handleType)
RESULT(GetMemoryFdPropertiesKHR, (VkDevice d, VkExternalMemoryHandleTypeFlagBits t, int fd, VkMemoryFdPropertiesKHR *p),
       (d, t, fd, p), "type=%x", t)
RESULT(GetSemaphoreFdKHR, (VkDevice d, const VkSemaphoreGetFdInfoKHR *info, int *fd), (d, info, fd), "type=%x", info->handleType)
RESULT(ImportSemaphoreFdKHR, (VkDevice d, const VkImportSemaphoreFdInfoKHR *info), (d, info), "type=%x fd=%d", info->handleType, info->fd)
VOID(UpdateDescriptorSets, (VkDevice d, uint32_t n, const VkWriteDescriptorSet *w, uint32_t m, const VkCopyDescriptorSet *c),
     (d, n, w, m, c), "%u %u", n, m)
VOID(UpdateDescriptorSetWithTemplate, (VkDevice d, VkDescriptorSet s, VkDescriptorUpdateTemplate t, const void *p), (d, s, t, p), "")

/* ---------------------------------------------------------------- queue */

static void settle(const char *after) {
    if (!active()) return;
    PFN_vkCreateFence create = (PFN_vkCreateFence)next_get_device_proc(the_device, "vkCreateFence");
    PFN_vkGetFenceStatus status = (PFN_vkGetFenceStatus)next_get_device_proc(the_device, "vkGetFenceStatus");
    PFN_vkDestroyFence destroy = (PFN_vkDestroyFence)next_get_device_proc(the_device, "vkDestroyFence");
    const VkFenceCreateInfo info = {.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    VkFence fence;
    if (create(the_device, &info, NULL, &fence) != VK_SUCCESS) return;
    status(the_device, fence);
    destroy(the_device, fence, NULL);
    usleep(20000);
    say("survived %s", after);
}

/* Makes one call per batch, so that the record shows which of them is the problem. */
static PFN_vkQueueSubmit next_QueueSubmit;
static VKAPI_ATTR VkResult VKAPI_CALL my_QueueSubmit(VkQueue q, uint32_t n, const VkSubmitInfo *infos, VkFence f) {
    if (!active() || !n) return next_QueueSubmit(q, n, infos, f);
    for (uint32_t i = 0; i < n; i++) {
        const VkSubmitInfo *info = &infos[i];
        char extra[300], name[40];
        snprintf(name, sizeof(name), "QueueSubmit %u/%u", i + 1, n);
        say("%s wait=%u commands=%u signal=%u fence=%d next=%s", name, info->waitSemaphoreCount, info->commandBufferCount,
            info->signalSemaphoreCount, i + 1 == n && f, CHAIN);
        VkResult result = next_QueueSubmit(q, 1, info, i + 1 == n ? f : VK_NULL_HANDLE);
        if (result != VK_SUCCESS) {
            say("%s returned %d", name, result);
            return result;
        }
        settle(name);
    }
    return VK_SUCCESS;
}

static PFN_vkQueueSubmit2 next_QueueSubmit2;
static VKAPI_ATTR VkResult VKAPI_CALL my_QueueSubmit2(VkQueue q, uint32_t n, const VkSubmitInfo2 *info, VkFence f) {
    if (active()) say("QueueSubmit2 %u", n);
    VkResult result = next_QueueSubmit2(q, n, info, f);
    settle("QueueSubmit2");
    return result;
}

RESULT(QueuePresentKHR, (VkQueue q, const VkPresentInfoKHR *info), (q, info), "next=%s", CHAIN)
RESULT(AcquireNextImageKHR, (VkDevice d, VkSwapchainKHR s, uint64_t t, VkSemaphore w, VkFence f, uint32_t *i), (d, s, t, w, f, i), "")
RESULT(WaitSemaphores, (VkDevice d, const VkSemaphoreWaitInfo *i, uint64_t t), (d, i, t), "")
RESULT(WaitForFences, (VkDevice d, uint32_t n, const VkFence *f, VkBool32 a, uint64_t t), (d, n, f, a, t), "%u", n)
RESULT(BeginCommandBuffer, (VkCommandBuffer c, const VkCommandBufferBeginInfo *i), (c, i), "%p", (void *)c)
RESULT(EndCommandBuffer, (VkCommandBuffer c), (c), "%p", (void *)c)

/* ---------------------------------------------------------------- commands */

VOID(CmdBindPipeline, (VkCommandBuffer c, VkPipelineBindPoint b, VkPipeline p), (c, b, p), "")
VOID(CmdBeginRendering, (VkCommandBuffer c, const VkRenderingInfo *info), (c, info), "colors=%u flags=%x next=%s",
     info->colorAttachmentCount, info->flags, CHAIN)
VOID(CmdEndRendering, (VkCommandBuffer c), (c), "")
VOID(CmdBeginRenderPass, (VkCommandBuffer c, const VkRenderPassBeginInfo *info, VkSubpassContents s), (c, info, s), "next=%s", CHAIN)
VOID(CmdBeginRenderPass2, (VkCommandBuffer c, const VkRenderPassBeginInfo *info, const VkSubpassBeginInfo *s), (c, info, s), "next=%s", CHAIN)
VOID(CmdEndRenderPass, (VkCommandBuffer c), (c), "")
VOID(CmdPipelineBarrier, (VkCommandBuffer c, VkPipelineStageFlags s, VkPipelineStageFlags t, VkDependencyFlags f, uint32_t m,
     const VkMemoryBarrier *pm, uint32_t b, const VkBufferMemoryBarrier *pb, uint32_t i, const VkImageMemoryBarrier *pi),
     (c, s, t, f, m, pm, b, pb, i, pi), "%x>%x memory=%u buffers=%u images=%u", U(s), U(t), m, b, i)
#define LAYOUTS(k) i->imageMemoryBarrierCount > k ? (int)i->pImageMemoryBarriers[k].oldLayout : -1, \
    i->imageMemoryBarrierCount > k ? (int)i->pImageMemoryBarriers[k].newLayout : -1
VOID(CmdPipelineBarrier2, (VkCommandBuffer c, const VkDependencyInfo *i), (c, i), "images=%u %d>%d %d>%d", i->imageMemoryBarrierCount,
     LAYOUTS(0), LAYOUTS(1))
VOID(CmdDraw, (VkCommandBuffer c, uint32_t v, uint32_t i, uint32_t fv, uint32_t fi), (c, v, i, fv, fi), "%u %u", v, i)
VOID(CmdDrawIndexed, (VkCommandBuffer c, uint32_t n, uint32_t i, uint32_t f, int32_t v, uint32_t fi), (c, n, i, f, v, fi), "%u %u", n, i)
VOID(CmdBindVertexBuffers, (VkCommandBuffer c, uint32_t f, uint32_t n, const VkBuffer *b, const VkDeviceSize *o), (c, f, n, b, o),
     "%u first=%p", n, n ? (void *)b[0] : NULL)
VOID(CmdBindVertexBuffers2, (VkCommandBuffer c, uint32_t f, uint32_t n, const VkBuffer *b, const VkDeviceSize *o,
     const VkDeviceSize *s, const VkDeviceSize *t), (c, f, n, b, o, s, t), "%u first=%p", n, n ? (void *)b[0] : NULL)
VOID(CmdBindIndexBuffer, (VkCommandBuffer c, VkBuffer b, VkDeviceSize o, VkIndexType t), (c, b, o, t), "")
VOID(CmdBindDescriptorSets, (VkCommandBuffer c, VkPipelineBindPoint p, VkPipelineLayout l, uint32_t f, uint32_t n,
     const VkDescriptorSet *s, uint32_t dn, const uint32_t *o), (c, p, l, f, n, s, dn, o), "%u+%u offsets=%u", f, n, dn)
VOID(CmdPushConstants, (VkCommandBuffer c, VkPipelineLayout l, VkShaderStageFlags s, uint32_t o, uint32_t n, const void *p),
     (c, l, s, o, n, p), "%u+%u stages=%x", o, n, s)
VOID(CmdCopyBuffer, (VkCommandBuffer c, VkBuffer s, VkBuffer d, uint32_t n, const VkBufferCopy *r), (c, s, d, n, r), "")
VOID(CmdCopyImage, (VkCommandBuffer c, VkImage s, VkImageLayout sl, VkImage d, VkImageLayout dl, uint32_t n, const VkImageCopy *r),
     (c, s, sl, d, dl, n, r), "")
VOID(CmdCopyBufferToImage, (VkCommandBuffer c, VkBuffer s, VkImage d, VkImageLayout l, uint32_t n, const VkBufferImageCopy *r),
     (c, s, d, l, n, r), "")
VOID(CmdCopyImageToBuffer, (VkCommandBuffer c, VkImage s, VkImageLayout l, VkBuffer d, uint32_t n, const VkBufferImageCopy *r),
     (c, s, l, d, n, r), "")
VOID(CmdClearColorImage, (VkCommandBuffer c, VkImage i, VkImageLayout l, const VkClearColorValue *v, uint32_t n,
     const VkImageSubresourceRange *r), (c, i, l, v, n, r), "")
VOID(CmdClearAttachments, (VkCommandBuffer c, uint32_t n, const VkClearAttachment *a, uint32_t m, const VkClearRect *r), (c, n, a, m, r), "")
VOID(CmdSetViewport, (VkCommandBuffer c, uint32_t f, uint32_t n, const VkViewport *v), (c, f, n, v), "%u", n)
VOID(CmdSetScissor, (VkCommandBuffer c, uint32_t f, uint32_t n, const VkRect2D *v), (c, f, n, v), "%u", n)
VOID(CmdSetViewportWithCount, (VkCommandBuffer c, uint32_t n, const VkViewport *v), (c, n, v), "%u", n)
VOID(CmdSetScissorWithCount, (VkCommandBuffer c, uint32_t n, const VkRect2D *v), (c, n, v), "%u", n)
VOID(CmdSetLineWidth, (VkCommandBuffer c, float v), (c, v), "")
VOID(CmdSetDepthBias, (VkCommandBuffer c, float a, float b, float s), (c, a, b, s), "")
VOID(CmdSetBlendConstants, (VkCommandBuffer c, const float v[4]), (c, v), "")
VOID(CmdSetStencilReference, (VkCommandBuffer c, VkStencilFaceFlags f, uint32_t v), (c, f, v), "")
VOID(CmdSetCullMode, (VkCommandBuffer c, VkCullModeFlags v), (c, v), "")
VOID(CmdSetFrontFace, (VkCommandBuffer c, VkFrontFace v), (c, v), "")
VOID(CmdSetPrimitiveTopology, (VkCommandBuffer c, VkPrimitiveTopology v), (c, v), "")
VOID(CmdSetPrimitiveRestartEnable, (VkCommandBuffer c, VkBool32 v), (c, v), "")
VOID(CmdSetRasterizerDiscardEnable, (VkCommandBuffer c, VkBool32 v), (c, v), "")
VOID(CmdSetDepthBiasEnable, (VkCommandBuffer c, VkBool32 v), (c, v), "")
VOID(CmdSetDepthTestEnable, (VkCommandBuffer c, VkBool32 v), (c, v), "")
VOID(CmdSetDepthWriteEnable, (VkCommandBuffer c, VkBool32 v), (c, v), "")
VOID(CmdSetDepthCompareOp, (VkCommandBuffer c, VkCompareOp v), (c, v), "")
VOID(CmdSetDepthBoundsTestEnable, (VkCommandBuffer c, VkBool32 v), (c, v), "")
VOID(CmdSetStencilTestEnable, (VkCommandBuffer c, VkBool32 v), (c, v), "")

#define ENTRY(name) {"vk" #name, (PFN_vkVoidFunction)my_##name, (PFN_vkVoidFunction *)&next_##name}
static const struct {
    const char *name;
    PFN_vkVoidFunction mine;
    PFN_vkVoidFunction *next;
} FUNCTIONS[] = {
    ENTRY(CreatePipelineLayout), ENTRY(CreatePipelineCache), ENTRY(CreateDescriptorPool), ENTRY(CreateDescriptorUpdateTemplate),
    ENTRY(CreateRenderPass), ENTRY(CreateRenderPass2), ENTRY(CreateFramebuffer), ENTRY(CreateImage), ENTRY(CreateImageView),
    ENTRY(CreateBuffer), ENTRY(CreateBufferView), ENTRY(CreateSampler), ENTRY(CreateSemaphore), ENTRY(CreateFence),
    ENTRY(CreateQueryPool), ENTRY(CreateSwapchainKHR), ENTRY(CreateDescriptorSetLayout), ENTRY(CreateShaderModule),
    ENTRY(CreateGraphicsPipelines), ENTRY(CreateComputePipelines), ENTRY(AllocateDescriptorSets), ENTRY(AllocateMemory),
    ENTRY(BindBufferMemory), ENTRY(BindImageMemory), ENTRY(BindImageMemory2), ENTRY(MapMemory), ENTRY(UpdateDescriptorSets),
    ENTRY(FlushMappedMemoryRanges), ENTRY(InvalidateMappedMemoryRanges), ENTRY(GetMemoryFdKHR), ENTRY(GetMemoryFdPropertiesKHR),
    ENTRY(GetSemaphoreFdKHR), ENTRY(ImportSemaphoreFdKHR),
    ENTRY(UpdateDescriptorSetWithTemplate), ENTRY(QueueSubmit), ENTRY(QueueSubmit2), ENTRY(QueuePresentKHR),
    ENTRY(AcquireNextImageKHR), ENTRY(WaitSemaphores), ENTRY(WaitForFences), ENTRY(BeginCommandBuffer), ENTRY(EndCommandBuffer),
    ENTRY(CmdBindPipeline), ENTRY(CmdBeginRendering), ENTRY(CmdEndRendering), ENTRY(CmdBeginRenderPass),
    ENTRY(CmdBeginRenderPass2), ENTRY(CmdEndRenderPass), ENTRY(CmdPipelineBarrier), ENTRY(CmdPipelineBarrier2), ENTRY(CmdDraw),
    ENTRY(CmdDrawIndexed), ENTRY(CmdBindVertexBuffers), ENTRY(CmdBindVertexBuffers2), ENTRY(CmdBindIndexBuffer),
    ENTRY(CmdBindDescriptorSets), ENTRY(CmdPushConstants), ENTRY(CmdCopyBuffer), ENTRY(CmdCopyImage), ENTRY(CmdCopyBufferToImage),
    ENTRY(CmdCopyImageToBuffer), ENTRY(CmdClearColorImage), ENTRY(CmdClearAttachments), ENTRY(CmdSetViewport), ENTRY(CmdSetScissor),
    ENTRY(CmdSetViewportWithCount), ENTRY(CmdSetScissorWithCount), ENTRY(CmdSetLineWidth), ENTRY(CmdSetDepthBias),
    ENTRY(CmdSetBlendConstants), ENTRY(CmdSetStencilReference), ENTRY(CmdSetCullMode), ENTRY(CmdSetFrontFace),
    ENTRY(CmdSetPrimitiveTopology), ENTRY(CmdSetPrimitiveRestartEnable), ENTRY(CmdSetRasterizerDiscardEnable),
    ENTRY(CmdSetDepthBiasEnable), ENTRY(CmdSetDepthTestEnable), ENTRY(CmdSetDepthWriteEnable), ENTRY(CmdSetDepthCompareOp),
    ENTRY(CmdSetDepthBoundsTestEnable), ENTRY(CmdSetStencilTestEnable),
};

/* Whether [name] is [base], or [base] with the suffix it had before it became a core function. */
static bool same_function(const char *name, const char *base) {
    size_t length = strlen(base);
    if (strncmp(name, base, length)) return false;
    const char *rest = name + length;
    return !*rest || !strcmp(rest, "KHR") || !strcmp(rest, "EXT");
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL trace_get_device_proc(VkDevice device, const char *name) {
    if (!strcmp(name, "vkGetDeviceProcAddr")) return (PFN_vkVoidFunction)trace_get_device_proc;
    PFN_vkVoidFunction next = next_get_device_proc ? next_get_device_proc(device, name) : NULL;
    if (!next) return NULL;
    for (size_t i = 0; i < sizeof(FUNCTIONS) / sizeof(*FUNCTIONS); i++) {
        if (!same_function(name, FUNCTIONS[i].name)) continue;
        *FUNCTIONS[i].next = next;
        return FUNCTIONS[i].mine;
    }
    return next;
}

VkResult trace_create_device(PFN_vkCreateDevice create, PFN_vkGetDeviceProcAddr get_device_proc,
                             VkPhysicalDevice gpu, const VkDeviceCreateInfo *info,
                             const VkAllocationCallbacks *allocator, VkDevice *out) {
    char extra[300];
    say("CreateDevice next=%s", CHAIN);
    for (uint32_t i = 0; i < info->enabledExtensionCount; i += 6) {
        char text[400] = "";
        for (uint32_t k = i; k < i + 6 && k < info->enabledExtensionCount; k++)
            snprintf(text + strlen(text), sizeof(text) - strlen(text), " %s", info->ppEnabledExtensionNames[k]);
        say("extensions%s", text);
    }
    VkResult result = create(gpu, info, allocator, out);
    if (result == VK_SUCCESS) {
        next_get_device_proc = get_device_proc;
        the_device = *out;
    }
    say("CreateDevice returned %d", result);
    return result;
}
