/*
 * Instancing for OpenGL.
 *
 * In OpenGL a vertex attribute can advance once per instance, or once per N instances (the divisor).
 * Vulkan has the first built in, and VK_EXT_vertex_attribute_divisor adds the second. Mesa's OpenGL
 * driver needs the extension for both. Without it there is no OpenGL ES 3 and no OpenGL 3.3, and
 * glVertexAttribDivisor fails. Firefox ignores that error: it draws the page as instances of one
 * rectangle, every corner then gets the data of a different rectangle, and the page stays empty.
 *
 * The GPU of the Pixel 9a comes without the extension. So the layer offers it with a largest divisor
 * of 1, which plain Vulkan can do, and removes it from what the driver gets to see. Programs with
 * larger divisors draw wrongly, but hardly any use them.
 */
#include "divisor.h"

#include <stdlib.h>

void *divisor_unlink(void *chain, VkStructureType type) {
    for (VkBaseOutStructure *before = chain; before && before->pNext; before = before->pNext) {
        VkBaseOutStructure *found = before->pNext;
        if (found->sType != type) continue;
        before->pNext = found->pNext;
        return found;
    }
    return NULL;
}

VkResult divisor_create_pipelines(PFN_vkCreateGraphicsPipelines create, VkDevice device, VkPipelineCache cache, uint32_t count,
                                  const VkGraphicsPipelineCreateInfo *infos, const VkAllocationCallbacks *allocator, VkPipeline *out) {
    VkGraphicsPipelineCreateInfo *changed = calloc(count, sizeof(*changed));
    VkPipelineVertexInputStateCreateInfo *inputs = calloc(count, sizeof(*inputs));
    VkResult result = VK_ERROR_OUT_OF_HOST_MEMORY;
    if (changed && inputs) {
        for (uint32_t i = 0; i < count; i++) {
            changed[i] = infos[i];
            if (!infos[i].pVertexInputState) continue;
            inputs[i] = *infos[i].pVertexInputState;
            /* Mesa puts it directly behind the vertex input. */
            const VkBaseInStructure *next = inputs[i].pNext;
            if (next && next->sType == VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_DIVISOR_STATE_CREATE_INFO_EXT) inputs[i].pNext = next->pNext;
            changed[i].pVertexInputState = &inputs[i];
        }
        result = create(device, cache, count, changed, allocator, out);
    }
    free(changed);
    free(inputs);
    return result;
}
