/* Copies the desktop into the memory shared with the Android app.
 *
 * Usage: glassvm-present <physical address> <size>
 *
 * Waits for the compositor to change something, copies the changed rectangle into the back
 * buffer and flips. Raw pixels only: nothing is compressed and nothing goes over a network.
 * Starts as root to map the memory, then drops to the user that owns the desktop.
 */
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>

#include "scfb.h"
#include "wlr-screencopy-client-protocol.h"

struct rect { uint32_t x0, y0, x1, y1; };

static volatile struct scfb *fb;
static uint8_t *region;
static size_t region_size;

static struct wl_display *display;
static struct wl_shm *shm;
static struct wl_output *output;
static struct zwlr_screencopy_manager_v1 *manager;

static struct wl_buffer *buffer;
static uint8_t *pixels;
static size_t pixels_size;
static uint32_t width, height, stride, shm_format;

static struct {
    uint32_t format, width, height, stride;
    int have_buffer, ready, failed, y_invert;
    struct rect damage;
} frame;

static void die(const char *what) {
    fprintf(stderr, "glassvm-present: %s%s%s\n", what, errno ? ": " : "", errno ? strerror(errno) : "");
    exit(1);
}

static uint32_t min(uint32_t a, uint32_t b) { return a < b ? a : b; }
static uint32_t max(uint32_t a, uint32_t b) { return a > b ? a : b; }
static int empty(struct rect r) { return r.x0 >= r.x1 || r.y0 >= r.y1; }
static struct rect unite(struct rect a, struct rect b) {
    if (empty(a)) return b;
    if (empty(b)) return a;
    return (struct rect){min(a.x0, b.x0), min(a.y0, b.y0), max(a.x1, b.x1), max(a.y1, b.y1)};
}

/* The kernel maps this memory as Device memory, which faults on unaligned access, and memcpy may
 * use unaligned accesses. Rows are copied as whole aligned 64-bit words; rectangles are widened
 * to even pixels for that. */
static void copy_row(uint8_t *target, const uint8_t *source, size_t bytes) {
    volatile uint64_t *d = (volatile uint64_t *)target;
    const uint64_t *s = (const uint64_t *)source;
    size_t words = bytes / 8, i = 0;
#ifdef __aarch64__
    for (; i + 8 <= words && ((uintptr_t)(d + i) & 15) == 0; i += 8) {
        __asm__ volatile(
            "ldp q0, q1, [%1]\n ldp q2, q3, [%1, #32]\n"
            "stp q0, q1, [%0]\n stp q2, q3, [%0, #32]\n"
            : : "r"(d + i), "r"(s + i) : "v0", "v1", "v2", "v3", "memory");
    }
#endif
    for (; i < words; i++) d[i] = s[i];
}

static void on_buffer(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t format, uint32_t w,
                      uint32_t h, uint32_t s) {
    (void)data; (void)f;
    frame.format = format;
    frame.width = w;
    frame.height = h;
    frame.stride = s;
    frame.have_buffer = 1;
}
static void on_flags(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t flags) {
    (void)data; (void)f;
    frame.y_invert = (flags & ZWLR_SCREENCOPY_FRAME_V1_FLAGS_Y_INVERT) != 0;
}
static void on_ready(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t a, uint32_t b, uint32_t c) {
    (void)data; (void)f; (void)a; (void)b; (void)c;
    frame.ready = 1;
}
static void on_failed(void *data, struct zwlr_screencopy_frame_v1 *f) {
    (void)data; (void)f;
    frame.failed = 1;
}
static void on_damage(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t x, uint32_t y, uint32_t w,
                      uint32_t h) {
    (void)data; (void)f;
    frame.damage = unite(frame.damage, (struct rect){x, y, x + w, y + h});
}
static void on_dmabuf(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t a, uint32_t b, uint32_t c) {
    (void)data; (void)f; (void)a; (void)b; (void)c;
}
static void on_buffer_done(void *data, struct zwlr_screencopy_frame_v1 *f) { (void)data; (void)f; }

static const struct zwlr_screencopy_frame_v1_listener frame_listener = {
    .buffer = on_buffer, .flags = on_flags, .ready = on_ready, .failed = on_failed,
    .damage = on_damage, .linux_dmabuf = on_dmabuf, .buffer_done = on_buffer_done,
};

static void on_global(void *data, struct wl_registry *registry, uint32_t name, const char *interface,
                      uint32_t version) {
    (void)data;
    if (!strcmp(interface, wl_shm_interface.name)) {
        shm = wl_registry_bind(registry, name, &wl_shm_interface, 1);
    } else if (!strcmp(interface, wl_output_interface.name) && !output) {
        output = wl_registry_bind(registry, name, &wl_output_interface, 1);
    } else if (!strcmp(interface, zwlr_screencopy_manager_v1_interface.name) && version >= 3) {
        manager = wl_registry_bind(registry, name, &zwlr_screencopy_manager_v1_interface, 3);
    }
}
static void on_global_remove(void *data, struct wl_registry *registry, uint32_t name) {
    (void)data; (void)registry; (void)name;
}
static const struct wl_registry_listener registry_listener = {on_global, on_global_remove};

static void dispatch_until(const int *a, const int *b) {
    while (!*a && !*b)
        if (wl_display_dispatch(display) < 0) die("the desktop closed the connection");
}

/* Waits until the host no longer reads `seq`. Bounded, so a stopped app can't freeze the desktop. */
static void wait_for_host(uint64_t seq) {
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    for (int i = 0; i < 400 && seq && __atomic_load_n(&fb->host_reading, __ATOMIC_ACQUIRE) == seq; i++)
        nanosleep(&(struct timespec){0, 250000}, NULL);
}

/* Adopts the size and format the compositor announced. */
static void resize(void) {
    uint32_t format;
    if (frame.format == WL_SHM_FORMAT_XRGB8888 || frame.format == WL_SHM_FORMAT_ARGB8888) format = SCFB_XR24;
    else if (frame.format == WL_SHM_FORMAT_XBGR8888 || frame.format == WL_SHM_FORMAT_ABGR8888) format = SCFB_XB24;
    else { errno = 0; die("the desktop uses an unsupported pixel format"); }
    if (frame.stride < frame.width * 4 || frame.stride % 8) { errno = 0; die("unsupported row length"); }

    size_t size = (size_t)frame.stride * frame.height;
    size_t second = SCFB_PIXELS + ((size + 0xffff) & ~(size_t)0xffff);
    if (second + size > region_size) { errno = 0; die("the picture does not fit into the shared memory"); }

    if (buffer) {
        wl_buffer_destroy(buffer);
        munmap(pixels, pixels_size);
    }
    int fd = memfd_create("glassvm", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, (off_t)size)) die("memfd");
    pixels = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) die("mmap");
    pixels_size = size;
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, (int32_t)size);
    buffer = wl_shm_pool_create_buffer(pool, 0, (int32_t)frame.width, (int32_t)frame.height,
                                       (int32_t)frame.stride, frame.format);
    wl_shm_pool_destroy(pool);
    close(fd);
    width = frame.width;
    height = frame.height;
    stride = frame.stride;
    shm_format = frame.format;

    fb->flags = 0; /* the host stops copying until the new layout is complete */
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    wait_for_host(fb->frame_seq);
    fb->version = SCFB_VERSION;
    fb->width = width;
    fb->height = height;
    fb->stride = stride;
    fb->format = format;
    fb->buf_offset[0] = SCFB_PIXELS;
    fb->buf_offset[1] = (uint32_t)second;
    __atomic_store_n(&fb->magic, SCFB_MAGIC, __ATOMIC_RELEASE);
}

static void publish(struct rect damage, struct rect *previous) {
    damage.x0 &= ~1u;
    damage.x1 = min((damage.x1 + 1) & ~1u, width);
    damage.y1 = min(damage.y1, height);
    /* The back buffer is two frames old, so it also lacks the previous frame's changes. */
    struct rect copy = unite(damage, *previous);
    *previous = damage;
    uint64_t seq = fb->frame_seq;
    uint32_t back = (seq + 1) & 1;
    wait_for_host(seq - 1);
    uint8_t *target = region + fb->buf_offset[back];
    size_t bytes = ((size_t)(copy.x1 - copy.x0) * 4 + 7) & ~(size_t)7;
    for (uint32_t y = copy.y0; y < copy.y1; y++) {
        uint32_t row = frame.y_invert ? height - 1 - y : y;
        size_t x = (size_t)copy.x0 * 4;
        copy_row(target + (size_t)y * stride + x, pixels + (size_t)row * stride + x, min(bytes, stride - x));
    }
    /* Pixels, then damage, then the frame number; READY last, so a new size is complete before use. */
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    fb->dirty[back][0] = damage.x0;
    fb->dirty[back][1] = damage.y0;
    fb->dirty[back][2] = damage.x1 - damage.x0;
    fb->dirty[back][3] = damage.y1 - damage.y0;
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    __atomic_store_n(&fb->frame_seq, seq + 1, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    fb->flags = SCFB_READY;
}

static void map_region(const char *address, const char *size) {
    region_size = strtoull(size, NULL, 0);
    int fd = open("/dev/mem", O_RDWR | O_CLOEXEC);
    if (fd < 0) die("/dev/mem");
    region = mmap(NULL, region_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, (off_t)strtoull(address, NULL, 0));
    if (region == MAP_FAILED) die("mapping the shared memory");
    close(fd);
    fb = (volatile struct scfb *)region;
}

static void drop_root(void) {
    const char *uid = getenv("SUDO_UID"), *gid = getenv("SUDO_GID");
    if (geteuid() != 0 || !uid || !gid) return;
    if (setgroups(0, NULL) || setgid((gid_t)atoi(gid)) || setuid((uid_t)atoi(uid))) die("dropping root");
}

int main(int argc, char **argv) {
    if (argc != 3) {
        fprintf(stderr, "usage: %s <physical address> <size>\n", argv[0]);
        return 2;
    }
    map_region(argv[1], argv[2]);
    drop_root();

    display = wl_display_connect(NULL);
    if (!display) die("cannot reach the desktop");
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);
    errno = 0;
    if (!shm || !output || !manager) die("the desktop does not offer screencopy");

    struct rect previous = {0};
    int whole = 1, failures = 0;
    for (;;) {
        memset(&frame, 0, sizeof frame);
        struct zwlr_screencopy_frame_v1 *copy = zwlr_screencopy_manager_v1_capture_output(manager, 1, output);
        zwlr_screencopy_frame_v1_add_listener(copy, &frame_listener, NULL);
        dispatch_until(&frame.have_buffer, &frame.failed);
        if (!frame.failed) {
            if (frame.width != width || frame.height != height || frame.stride != stride || frame.format != shm_format) {
                resize();
                whole = 1;
            }
            /* The first picture is taken at once; later ones wait until something changes. */
            if (whole) zwlr_screencopy_frame_v1_copy(copy, buffer);
            else zwlr_screencopy_frame_v1_copy_with_damage(copy, buffer);
            dispatch_until(&frame.ready, &frame.failed);
        }
        if (frame.failed) { /* happens while the output changes its mode */
            if (++failures > 100) { errno = 0; die("screencopy keeps failing"); }
            whole = 1;
            nanosleep(&(struct timespec){0, 20000000}, NULL);
        } else {
            failures = 0;
            struct rect all = {0, 0, width, height};
            if (whole) previous = all;
            publish(whole || empty(frame.damage) ? all : frame.damage, &previous);
            whole = 0;
        }
        zwlr_screencopy_frame_v1_destroy(copy);
    }
}
