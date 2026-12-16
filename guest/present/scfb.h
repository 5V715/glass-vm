/* Shared framebuffer between the guest and the Android app, at the start of the shared memory.
 *
 * Layout and flip protocol follow SCFB version 1 from dylanneve1/scion-avf (MIT-0).
 * All fields are little-endian. Used by guest/present/present.c and app/src/main/cpp/framebuffer.c.
 *
 * The guest draws into the buffer the host is not showing, writes the fields, and increments
 * frame_seq last. The host sets host_reading to the frame it copies and clears it afterwards.
 * The guest waits (bounded) before it draws into a buffer that is still being read.
 */
#ifndef SCFB_H
#define SCFB_H

#include <stdint.h>

#define SCFB_MAGIC 0x42464353u /* "SCFB" */
#define SCFB_VERSION 1u
#define SCFB_READY 1u
#define SCFB_XR24 0x34325258u /* bytes B,G,R,X */
#define SCFB_XB24 0x34324258u /* bytes R,G,B,X */
#define SCFB_PIXELS 0x10000u  /* offset of the first buffer */

struct scfb {
    uint32_t magic, version;
    uint32_t width, height;
    uint32_t stride, format;
    uint32_t buf_offset[2];
    uint32_t nbufs, flags;
    uint32_t front, drawing;
    uint64_t frame_seq;
    uint64_t input_seq;
    uint64_t guest_ns;
    uint32_t dirty[4]; /* x, y, width, height changed since the previous frame */
    uint64_t host_seq;
    uint64_t host_reading;
    uint64_t host_ns;
};

#endif
