#ifndef TRACE_H
#define TRACE_H
#include <vulkan/vulkan.h>

/* With GLASSVM_VK_TRACE set, the layer records Vulkan calls, see trace.c. */
int trace_wanted(void);
VkResult trace_create_device(PFN_vkGetInstanceProcAddr get_instance_proc, PFN_vkGetDeviceProcAddr get_device_proc,
                             VkPhysicalDevice gpu, const VkDeviceCreateInfo *info,
                             const VkAllocationCallbacks *allocator, VkDevice *out);
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL trace_get_device_proc(VkDevice device, const char *name);

#endif
