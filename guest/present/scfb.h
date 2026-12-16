/* Shared framebuffer between the guest and the Android app, at the start of the shared memory.
 *
 * Derived from SCFB in dylanneve1/scion-avf (MIT-0), but not compatible with it: damage is kept per
 * buffer, the frame number selects the buffer, and fields written by the two sides never share a
 * cache line. Used by guest/present/present.c and app/src/main/cpp/framebuffer.c.
 *
 * Frame N lives in buffer N & 1. The guest draws frame N + 1 into the other buffer, stores its
 * damage, and then sets frame_seq to N + 1. So everything that belongs to frame N stays untouched
 * until the guest starts on frame N + 2, and before that it waits (bounded) while host_reading is N.
 */
#ifndef SCFB_H
#define SCFB_H

#include <stdint.h>

#define SCFB_MAGIC 0x42464353u /* "SCFB" */
#define SCFB_VERSION 2u
#define SCFB_READY 1u
#define SCFB_XR24 0x34325258u /* bytes B,G,R,X */
#define SCFB_XB24 0x34324258u /* bytes R,G,B,X */
#define SCFB_PIXELS 0x10000u  /* offset of the first buffer */

#define SCFB_LINE 128 /* at least one cache line on every ARM64 core */

struct scfb {
    /* Written by the guest, only while SCFB_READY is clear. */
    uint32_t magic, version;
    uint32_t width, height;
    uint32_t stride, format;
    uint32_t buf_offset[2];
    uint32_t flags;
    /* Written by the guest for every frame. */
    uint32_t dirty[2][4] __attribute__((aligned(SCFB_LINE))); /* x, y, width, height */
    uint64_t frame_seq __attribute__((aligned(SCFB_LINE)));
    /* Written by the host. */
    uint64_t host_reading __attribute__((aligned(SCFB_LINE)));
};

#endif
