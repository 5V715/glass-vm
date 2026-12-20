/*
 * Keeping image content.
 *
 * Programs tell the GPU when the content of an image no longer matters: "don't care" at the start or
 * end of a render pass, and "undefined" as the old layout of an image. Tile-based GPUs like Mali really
 * throw the content away then, while lavapipe, used for the tests, always keeps it. A wrong "don't
 * care" therefore only shows on the phone. This turns every one into "keep", for a test with Firefox.
 */
#include "keep.h"

#include <stdlib.h>
#include <string.h>

bool keep_wanted(void) {
    const char *value = getenv("GLASSVM_VK_KEEP");
    return value && *value == '1';
}

static void keep_ops(VkAttachmentLoadOp *load, VkAttachmentStoreOp *store) {
    if (*load == VK_ATTACHMENT_LOAD_OP_DONT_CARE) *load = VK_ATTACHMENT_LOAD_OP_LOAD;
    if (*store == VK_ATTACHMENT_STORE_OP_DONT_CARE) *store = VK_ATTACHMENT_STORE_OP_STORE;
}

VkResult keep_create_render_pass2(PFN_vkCreateRenderPass2 create, VkDevice device, const VkRenderPassCreateInfo2 *info,
                                  const VkAllocationCallbacks *allocator, VkRenderPass *out) {
    VkAttachmentDescription2 *attachments = calloc(info->attachmentCount + 1, sizeof(*attachments));
    if (!attachments) return VK_ERROR_OUT_OF_HOST_MEMORY;
    for (uint32_t i = 0; i < info->attachmentCount; i++) {
        attachments[i] = info->pAttachments[i];
        keep_ops(&attachments[i].loadOp, &attachments[i].storeOp);
        keep_ops(&attachments[i].stencilLoadOp, &attachments[i].stencilStoreOp);
    }
    VkRenderPassCreateInfo2 changed = *info;
    changed.pAttachments = attachments;
    VkResult result = create(device, &changed, allocator, out);
    free(attachments);
    return result;
}

VkResult keep_create_render_pass(PFN_vkCreateRenderPass create, VkDevice device, const VkRenderPassCreateInfo *info,
                                 const VkAllocationCallbacks *allocator, VkRenderPass *out) {
    VkAttachmentDescription *attachments = calloc(info->attachmentCount + 1, sizeof(*attachments));
    if (!attachments) return VK_ERROR_OUT_OF_HOST_MEMORY;
    for (uint32_t i = 0; i < info->attachmentCount; i++) {
        attachments[i] = info->pAttachments[i];
        keep_ops(&attachments[i].loadOp, &attachments[i].storeOp);
        keep_ops(&attachments[i].stencilLoadOp, &attachments[i].stencilStoreOp);
    }
    VkRenderPassCreateInfo changed = *info;
    changed.pAttachments = attachments;
    VkResult result = create(device, &changed, allocator, out);
    free(attachments);
    return result;
}

/* GENERAL fits every use, so the GPU keeps the content whatever layout the image really had. */
void keep_barrier2(PFN_vkCmdPipelineBarrier2 barrier, VkCommandBuffer buffer, const VkDependencyInfo *info) {
    VkImageMemoryBarrier2 *images = calloc(info->imageMemoryBarrierCount + 1, sizeof(*images));
    if (!images) return barrier(buffer, info);
    for (uint32_t i = 0; i < info->imageMemoryBarrierCount; i++) {
        images[i] = info->pImageMemoryBarriers[i];
        if (images[i].oldLayout == VK_IMAGE_LAYOUT_UNDEFINED) images[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    }
    VkDependencyInfo changed = *info;
    changed.pImageMemoryBarriers = images;
    barrier(buffer, &changed);
    free(images);
}

void keep_barrier(PFN_vkCmdPipelineBarrier barrier, VkCommandBuffer buffer, VkPipelineStageFlags from, VkPipelineStageFlags to,
                  VkDependencyFlags flags, uint32_t memory_count, const VkMemoryBarrier *memory, uint32_t buffer_count,
                  const VkBufferMemoryBarrier *buffers, uint32_t image_count, const VkImageMemoryBarrier *images) {
    VkImageMemoryBarrier *changed = calloc(image_count + 1, sizeof(*changed));
    if (!changed) return barrier(buffer, from, to, flags, memory_count, memory, buffer_count, buffers, image_count, images);
    for (uint32_t i = 0; i < image_count; i++) {
        changed[i] = images[i];
        if (changed[i].oldLayout == VK_IMAGE_LAYOUT_UNDEFINED) changed[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    }
    barrier(buffer, from, to, flags, memory_count, memory, buffer_count, buffers, image_count, changed);
    free(changed);
}
