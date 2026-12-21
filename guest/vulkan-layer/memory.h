#ifndef MEMORY_H
#define MEMORY_H
#include <stdbool.h>
#include <vulkan/vulkan.h>

/* Flushes GPU memory inside Linux instead of asking Android to do it, see memory.c. */
VkResult memory_add_device(VkDevice device, PFN_vkGetDeviceProcAddr get_proc, bool is_opengl, bool adds_divisor);
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL memory_get_device_proc(VkDevice device, const char *name);

#endif
