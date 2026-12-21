// Puts the guest's frames from the shared memory onto a Surface. See guest/present/scfb.h.
//
// The guest can write anything into this memory at any time. Every header field is therefore read
// once into a local variable and checked before it is used.

#include <android/native_window_jni.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#include "scfb.h"

#define BGRA_8888 5 // HAL_PIXEL_FORMAT_BGRA_8888, accepted by buffer queues but missing in the NDK

struct presenter {
    atomic_int stop;
    atomic_long frames;
};

static void pause_us(long us) {
    struct timespec ts = {0, us * 1000};
    nanosleep(&ts, NULL);
}

// Linux maps the region uncached, this app maps it cached. From ARMv8.4 on, the hypervisor makes the
// VM's accesses coherent (FEAT_S2FWB). Older CPUs need the cache written back and dropped by hand.
// HWCAP_USCAT marks another feature that ARMv8.4 requires, and all cores must have it to be listed.
static int needs_cache_sync(void) {
    static int cached = -1;
    if (cached < 0) cached = !(getauxval(AT_HWCAP) & (1ul << 25));
    return cached;
}

static void sync_cache(const volatile void *start, size_t size) {
    if (!needs_cache_sync()) return;
    uint64_t ctr;
    __asm__ volatile("mrs %0, ctr_el0" : "=r"(ctr));
    uintptr_t line = 4ul << (ctr >> 16 & 15);
    __asm__ volatile("dsb ish" ::: "memory");
    for (uintptr_t p = (uintptr_t)start & ~(line - 1); p < (uintptr_t)start + size; p += line)
        __asm__ volatile("dc civac, %0" ::"r"(p) : "memory");
    __asm__ volatile("dsb ish" ::: "memory");
}

static uint64_t load_seq(volatile struct scfb *fb) {
    sync_cache(&fb->frame_seq, sizeof fb->frame_seq);
    return __atomic_load_n(&fb->frame_seq, __ATOMIC_ACQUIRE);
}

static void set_reading(volatile struct scfb *fb, uint64_t seq) {
    __atomic_store_n(&fb->host_reading, seq, __ATOMIC_RELEASE);
    sync_cache(&fb->host_reading, sizeof fb->host_reading);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
}

JNIEXPORT jlong JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_map(JNIEnv *env, jclass type, jint fd, jlong size) {
    (void)env, (void)type;
    void *memory = mmap(NULL, (size_t)size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    return memory == MAP_FAILED ? 0 : (jlong)(uintptr_t)memory;
}

// crosvm may map ashmem, but not an app's memfd. Where SharedMemory hands out a memfd, this opens
// the ashmem device that libcutils uses. Returns a descriptor or -errno.
JNIEXPORT jint JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_openAshmem(JNIEnv *env, jclass type, jlong size) {
    (void)env, (void)type;
    char path[64] = "/dev/ashmem", id[37] = {0};
    int boot_id = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
    if (boot_id >= 0) {
        if (read(boot_id, id, 36) == 36) snprintf(path, sizeof path, "/dev/ashmem%s", id);
        close(boot_id);
    }
    int fd = open(path, O_RDWR | O_CLOEXEC);
    if (fd < 0) return -errno;
    if (ioctl(fd, _IOW(0x77, 3, size_t), (size_t)size) < 0) { // ASHMEM_SET_SIZE
        int error = errno;
        close(fd);
        return -error;
    }
    return fd;
}

// Clears the header before a VM starts, so frames of the previous VM are not shown.
JNIEXPORT void JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_reset(JNIEnv *env, jclass type, jlong base) {
    (void)env, (void)type;
    memset((void *)(uintptr_t)base, 0, sizeof(struct scfb));
    sync_cache((void *)(uintptr_t)base, sizeof(struct scfb));
}

JNIEXPORT jlong JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_create(JNIEnv *env, jclass type) {
    (void)env, (void)type;
    struct presenter *p = calloc(1, sizeof *p);
    return (jlong)(uintptr_t)p;
}

JNIEXPORT void JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_stop(JNIEnv *env, jclass type, jlong presenter) {
    (void)env, (void)type;
    atomic_store(&((struct presenter *)(uintptr_t)presenter)->stop, 1);
}

JNIEXPORT void JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_destroy(JNIEnv *env, jclass type, jlong presenter) {
    (void)env, (void)type;
    free((void *)(uintptr_t)presenter);
}

JNIEXPORT jlong JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_frames(JNIEnv *env, jclass type, jlong presenter) {
    (void)env, (void)type;
    return atomic_load(&((struct presenter *)(uintptr_t)presenter)->frames);
}

struct layout {
    uint32_t width, height, stride, format, offset;
};

// Reads the layout for frame `seq`. Returns 0 unless it lies completely inside the region.
static int read_layout(volatile struct scfb *fb, uint64_t seq, uint64_t size, struct layout *out) {
    sync_cache(fb, offsetof(struct scfb, frame_seq));
    if (fb->magic != SCFB_MAGIC || fb->version != SCFB_VERSION || !(fb->flags & SCFB_READY)) return 0;
    out->width = fb->width;
    out->height = fb->height;
    out->stride = fb->stride;
    out->format = fb->format;
    out->offset = fb->buf_offset[seq & 1];
    if (out->width == 0 || out->width > 8192 || out->height == 0 || out->height > 8192) return 0;
    if (out->format != SCFB_XR24 && out->format != SCFB_XB24) return 0;
    if (out->stride < out->width * 4 || out->stride % 4 || out->offset < SCFB_PIXELS || out->offset % 4) return 0;
    return (uint64_t)out->offset + (uint64_t)out->stride * out->height <= size;
}

static void copy(const ANativeWindow_Buffer *target, const uint8_t *source, const struct layout *l, const ARect *area,
                 int swap) {
    size_t count = (size_t)(area->right - area->left);
    for (int32_t y = area->top; y < area->bottom; y++) {
        uint32_t *d = (uint32_t *)target->bits + (size_t)y * (size_t)target->stride + area->left;
        const uint32_t *s = (const uint32_t *)(source + (size_t)y * l->stride) + area->left;
        sync_cache(s, count * 4);
        if (!swap) {
            memcpy(d, s, count * 4);
        } else {
            for (size_t x = 0; x < count; x++) {
                uint32_t v = s[x];
                d[x] = (v & 0xff00ff00u) | (v & 0xff) << 16 | (v >> 16 & 0xff);
            }
        }
    }
}

// Shows frames until stop(). Returns 0, or a negative number if the surface stopped accepting frames.
JNIEXPORT jint JNICALL Java_dev_silas_glassvm_display_NativeFramebuffer_present(JNIEnv *env, jclass type, jlong presenter,
                                                                           jobject surface, jlong base, jlong size) {
    (void)type;
    struct presenter *p = (struct presenter *)(uintptr_t)presenter;
    volatile struct scfb *fb = (volatile struct scfb *)(uintptr_t)base;
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) return -1;

    struct layout shown = {0};
    uint64_t last = 0;
    int swap = 0, result = 0;
    while (!atomic_load(&p->stop)) {
        uint64_t seq = load_seq(fb);
        if (seq == last) {
            pause_us(300);
            continue;
        }
        // If `seq` is still the newest frame after this, the guest leaves its pixels and damage alone.
        set_reading(fb, seq);
        struct layout l;
        if (load_seq(fb) != seq || !read_layout(fb, seq, (uint64_t)size, &l)) {
            set_reading(fb, 0);
            pause_us(300); // a newer frame, or a new size that is not complete yet
            continue;
        }

        int same = l.width == shown.width && l.height == shown.height && l.format == shown.format;
        if (!same) {
            swap = 0;
            int32_t w = (int32_t)l.width, h = (int32_t)l.height;
            int32_t format = l.format == SCFB_XR24 ? BGRA_8888 : WINDOW_FORMAT_RGBX_8888;
            if (ANativeWindow_setBuffersGeometry(window, w, h, format) != 0) {
                swap = format == BGRA_8888;
                if (!swap || ANativeWindow_setBuffersGeometry(window, w, h, WINDOW_FORMAT_RGBX_8888) != 0) {
                    result = -2;
                    break;
                }
            }
        }
        // Only the changed rectangle, unless a frame was skipped or the size is new.
        ARect area = {0, 0, (int32_t)l.width, (int32_t)l.height};
        if (same && seq == last + 1) {
            volatile uint32_t *dirty = fb->dirty[seq & 1];
            uint32_t x = dirty[0], y = dirty[1], w = dirty[2], h = dirty[3];
            if (x < l.width && y < l.height && w <= l.width - x && h <= l.height - y)
                area = (ARect){(int32_t)x, (int32_t)y, (int32_t)(x + w), (int32_t)(y + h)};
        }
        // The buffer queue may enlarge the rectangle; the source always holds the whole picture.
        ANativeWindow_Buffer target;
        if (ANativeWindow_lock(window, &target, &area) != 0) {
            result = -3;
            break;
        }
        if (area.left < 0) area.left = 0;
        if (area.top < 0) area.top = 0;
        if (area.right > (int32_t)l.width) area.right = (int32_t)l.width;
        if (area.bottom > (int32_t)l.height) area.bottom = (int32_t)l.height;
        if (area.right > target.width) area.right = target.width;
        if (area.bottom > target.height) area.bottom = target.height;
        if (area.left < area.right && area.top < area.bottom)
            copy(&target, (const uint8_t *)(uintptr_t)base + l.offset, &l, &area, swap);
        set_reading(fb, 0);
        if (ANativeWindow_unlockAndPost(window) != 0) {
            result = -4;
            break;
        }
        shown = l;
        last = seq;
        atomic_fetch_add(&p->frames, 1);
    }
    set_reading(fb, 0);
    ANativeWindow_release(window);
    return result;
}
