#ifndef KEEP_H
#define KEEP_H
#include <stdbool.h>
#include <vulkan/vulkan.h>

/* GLASSVM_VK_KEEP=1: the GPU never throws away the content of an image, see keep.c. */
bool keep_wanted(void);
VkResult keep_create_render_pass2(PFN_vkCreateRenderPass2 create, VkDevice device, const VkRenderPassCreateInfo2 *info,
                                  const VkAllocationCallbacks *allocator, VkRenderPass *out);
VkResult keep_create_render_pass(PFN_vkCreateRenderPass create, VkDevice device, const VkRenderPassCreateInfo *info,
                                 const VkAllocationCallbacks *allocator, VkRenderPass *out);
void keep_barrier2(PFN_vkCmdPipelineBarrier2 barrier, VkCommandBuffer buffer, const VkDependencyInfo *info);
void keep_barrier(PFN_vkCmdPipelineBarrier barrier, VkCommandBuffer buffer, VkPipelineStageFlags from, VkPipelineStageFlags to,
                  VkDependencyFlags flags, uint32_t memory_count, const VkMemoryBarrier *memory, uint32_t buffer_count,
                  const VkBufferMemoryBarrier *buffers, uint32_t image_count, const VkImageMemoryBarrier *images);

#endif
