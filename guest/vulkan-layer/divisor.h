#ifndef DIVISOR_H
#define DIVISOR_H
#include <stdbool.h>
#include <vulkan/vulkan.h>

/* Offers VK_EXT_vertex_attribute_divisor to Mesa's OpenGL driver where the GPU lacks it, see divisor.c. */
#define DIVISOR_EXTENSION VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME

/* Takes the structure with this type out of the chain and returns it. */
void *divisor_unlink(void *chain, VkStructureType type);
VkResult divisor_create_pipelines(PFN_vkCreateGraphicsPipelines create, VkDevice device, VkPipelineCache cache, uint32_t count,
                                  const VkGraphicsPipelineCreateInfo *infos, const VkAllocationCallbacks *allocator, VkPipeline *out);

#endif
