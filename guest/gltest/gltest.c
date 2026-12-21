/*
 * Tests single OpenGL features that Firefox needs, and prints which ones draw wrong pixels.
 * Usage: glassvm-gltest gl|gles
 *
 * Each test fills a 64x64 target. The expected pixels are simple enough to be worked out on the CPU.
 * The last tests show pictures in full-screen windows and look at the screen with grim.
 */
#include <EGL/egl.h>
#include <EGL/eglext.h>
#define GL_GLEXT_PROTOTYPES
#include <GLES3/gl31.h>
#include <GLES2/gl2ext.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <wayland-client.h>
#include <wayland-egl.h>

#include "xdg-shell-client-protocol.h"

#define N 64
typedef unsigned char Pixels[N][N][4];
typedef void Expected(int x, int y, int *out);

static bool desktop_gl;
static int failed, width = 1280, height = 720;
static GLuint target, target_texture, quad_array, quad_buffer;

/* ---------------------------------------------------------------- helpers */

static GLuint compile(GLenum kind, const char *body) {
    char text[8192];
    snprintf(text, sizeof(text), "%s\n%s", desktop_gl ? "#version 150\n#extension GL_ARB_explicit_attrib_location : require" :
             "#version 300 es\nprecision highp float;precision highp int;precision highp sampler2D;"
             "precision highp isampler2D;precision highp sampler2DArray;", body);
    const char *source = text;
    GLuint shader = glCreateShader(kind);
    glShaderSource(shader, 1, &source, NULL);
    glCompileShader(shader);
    GLint good;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &good);
    if (!good) {
        char log[600];
        glGetShaderInfoLog(shader, sizeof(log), NULL, log);
        printf("glassvm: gltest: shader error: %s\n", log);
    }
    return shader;
}

static GLuint program(const char *vertex, const char *fragment) {
    GLuint result = glCreateProgram();
    glAttachShader(result, compile(GL_VERTEX_SHADER, vertex));
    glAttachShader(result, compile(GL_FRAGMENT_SHADER, fragment));
    glLinkProgram(result);
    glUseProgram(result);
    GLint textures = glGetUniformLocation(result, "t");
    if (textures >= 0) glUniform1i(textures, 0);
    textures = glGetUniformLocation(result, "u");
    if (textures >= 0) glUniform1i(textures, 1);
    return result;
}

/* A quad over the whole target, with p from 0 to 1. */
#define QUAD "layout(location=0) in vec2 p;out vec2 uv;void main(){uv=p;gl_Position=vec4(p*2.-1.,0.,1.);}"
#define COLOR "out vec4 c;in vec2 uv;"

static void use_quad(void) {
    glBindVertexArray(quad_array);
    glBindBuffer(GL_ARRAY_BUFFER, quad_buffer);
}

static void draw_quad(void) {
    use_quad();
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

static GLuint texture(GLenum kind, GLenum filter) {
    GLuint result;
    glGenTextures(1, &result);
    glBindTexture(kind, result);
    glTexParameteri(kind, GL_TEXTURE_MIN_FILTER, filter);
    glTexParameteri(kind, GL_TEXTURE_MAG_FILTER, filter);
    glTexParameteri(kind, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(kind, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    return result;
}

static GLuint attach(GLuint image) {
    GLuint result;
    glGenFramebuffers(1, &result);
    glBindFramebuffer(GL_FRAMEBUFFER, result);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, image, 0);
    return result;
}

static void begin(void) {
    glUseProgram(0);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_SCISSOR_TEST);
    glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, target);
    glViewport(0, 0, N, N);
    glClearColor(0, 0, 0, 0);
    glClear(GL_COLOR_BUFFER_BIT);
}

static void report(const char *name, int wrong, const char *details) {
    if (wrong) failed++;
    printf("glassvm: gltest %s: %s: %s%s\n", desktop_gl ? "gl" : "gles", name, wrong ? "WRONG " : "ok", wrong ? details : "");
    fflush(stdout);
}

static void check(const char *name, Expected *expected) {
    Pixels pixels;
    glBindFramebuffer(GL_FRAMEBUFFER, target);
    glReadPixels(0, 0, N, N, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
    GLenum error = glGetError();
    int wrong = 0, first = -1, want[4];
    for (int y = 0; y < N; y++)
        for (int x = 0; x < N; x++) {
            expected(x, y, want);
            bool bad = false;
            for (int i = 0; i < 4; i++) bad |= abs(pixels[y][x][i] - want[i]) > 2;
            if (bad && !wrong++) first = y * N + x;
        }
    char details[200] = "";
    if (wrong) {
        const unsigned char *got = pixels[first / N][first % N];
        expected(first % N, first / N, want);
        snprintf(details, sizeof(details), "%d of %d pixels, at %d,%d got %d %d %d %d, not %d %d %d %d, GL error %x", wrong, N * N,
                 first % N, first / N, got[0], got[1], got[2], got[3], want[0], want[1], want[2], want[3], error);
    } else if (error) {
        snprintf(details, sizeof(details), "GL error %x", error);
    }
    report(name, wrong + (error != 0), details);
}

static void set(int *out, int r, int g, int b, int a) { out[0] = r, out[1] = g, out[2] = b, out[3] = a; }
static void solid(int x, int y, int *out) { (void)x, (void)y, set(out, 255, 128, 64, 255); }
static void gradient(int x, int y, int *out) { set(out, x * 4, y * 4, (x ^ y) * 4, 255); }
static void cells(int x, int y, int *out) { set(out, x / 16 * 64, y / 16 * 64, 128, 255); }
static void lower_left(int x, int y, int *out) {
    if (x < 32 && y < 32) set(out, 255, 128, 64, 255);
    else set(out, 0, 0, 0, 0);
}

#define SOLID "void main(){c=vec4(1.,128./255.,64./255.,1.);}"

/* ---------------------------------------------------------------- drawing */

static void test_clear(void) {
    begin();
    glClearColor(1, 128 / 255.f, 64 / 255.f, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    check("clear", solid);
    begin();
    glEnable(GL_SCISSOR_TEST);
    glScissor(0, 0, 32, 32);
    glClearColor(1, 128 / 255.f, 64 / 255.f, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    check("clear with scissor", lower_left);
}

static void test_draw(void) {
    begin();
    program(QUAD, COLOR SOLID);
    draw_quad();
    check("draw", solid);

    begin();
    program(QUAD, COLOR SOLID);
    glEnable(GL_SCISSOR_TEST);
    glScissor(0, 0, 32, 32);
    draw_quad();
    check("draw with scissor", lower_left);

    static const unsigned short indices[] = {0, 1, 2, 2, 1, 3};
    GLuint buffer;
    begin();
    program(QUAD, COLOR SOLID);
    use_quad();
    glGenBuffers(1, &buffer);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffer);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(indices), indices, GL_STATIC_DRAW);
    glDrawElements(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, NULL);
    check("draw with indices", solid);

#define CELL "flat out vec4 v;void main(){gl_Position=vec4((p+vec2(i))/4.*2.-1.,0.,1.);v=vec4(vec2(i)*64./255.,128./255.,1.);}"
#define FLAT "flat in vec4 v;out vec4 c;void main(){c=v;}"
    begin();
    program("layout(location=0) in vec2 p;\n#define i ivec2(gl_InstanceID%4,gl_InstanceID/4)\n" CELL, FLAT);
    use_quad();
    glDrawElementsInstanced(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, NULL, 16);
    check("instances by number", cells);

    int instances[16][4];
    for (int i = 0; i < 16; i++) instances[i][0] = i % 4, instances[i][1] = i / 4, instances[i][2] = instances[i][3] = -1;
    begin();
    program("layout(location=0) in vec2 p;layout(location=1) in ivec4 d;\n#define i d.xy\n" CELL, FLAT);
    use_quad();
    glGenBuffers(1, &buffer);
    glBindBuffer(GL_ARRAY_BUFFER, buffer);
    glBufferData(GL_ARRAY_BUFFER, sizeof(instances), instances, GL_STREAM_DRAW);
    glEnableVertexAttribArray(1);
    glVertexAttribIPointer(1, 4, GL_INT, 16, NULL);
    glVertexAttribDivisor(1, 1);
    glDrawElementsInstanced(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, NULL, 16);
    check("instances with integer data", cells);

    float floats[16][4];
    for (int i = 0; i < 16; i++) floats[i][0] = i % 4, floats[i][1] = i / 4, floats[i][2] = floats[i][3] = 0;
    begin();
    program("layout(location=0) in vec2 p;layout(location=1) in vec4 d;\n#define i d.xy\n" CELL, FLAT);
    glBufferData(GL_ARRAY_BUFFER, sizeof(floats), floats, GL_STREAM_DRAW);
    glVertexAttribPointer(1, 4, GL_FLOAT, GL_FALSE, 16, NULL);
    glDrawElementsInstanced(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, NULL, 16);
    check("instances with float data", cells);
    glDisableVertexAttribArray(1);

    /* Firefox's corner coordinates are bytes. */
    static const unsigned char corners[] = {0, 0, 255, 0, 0, 255, 255, 255};
    GLuint array;
    begin();
    glGenVertexArrays(1, &array);
    glBindVertexArray(array);
    glGenBuffers(1, &buffer);
    glBindBuffer(GL_ARRAY_BUFFER, buffer);
    glBufferData(GL_ARRAY_BUFFER, sizeof(corners), corners, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_UNSIGNED_BYTE, GL_TRUE, 2, NULL);
    program(QUAD, COLOR SOLID);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    check("byte coordinates", solid);

    begin();
    glBindVertexArray(quad_array);
    program("layout(location=0) in vec2 p;flat out ivec4 v;out vec2 uv;void main(){uv=p;v=ivec4(255,128,64,255);gl_Position=vec4(p*2.-1.,0.,1.);}",
            "flat in ivec4 v;in vec2 uv;out vec4 c;void main(){c=vec4(v)/255.;}");
    draw_quad();
    check("flat integers", solid);
}

static void test_blend(void) {
    begin();
    glClearColor(0, 1, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    program(QUAD, COLOR "void main(){c=vec4(1.,1./255.,64./255.,128./255.);}");
    glEnable(GL_BLEND);
    glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    draw_quad();
    check("blend", solid);

    GLuint depth, formats[] = {GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT32F, GL_DEPTH24_STENCIL8};
    const char *names[] = {"depth 24", "depth 32F", "depth 24 stencil 8"};
    for (int i = 0; i < 3; i++) {
        begin();
        glGenRenderbuffers(1, &depth);
        glBindRenderbuffer(GL_RENDERBUFFER, depth);
        glRenderbufferStorage(GL_RENDERBUFFER, formats[i], N, N);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, depth);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);
        glDepthMask(GL_TRUE);
        glClearDepthf(1);
        glClear(GL_DEPTH_BUFFER_BIT | GL_COLOR_BUFFER_BIT);
        GLuint p = program("layout(location=0) in vec2 p;uniform float z;void main(){gl_Position=vec4(p*2.-1.,z,1.);}",
                           "uniform vec4 k;out vec4 c;void main(){c=k;}");
        glUniform1f(glGetUniformLocation(p, "z"), -0.5f);
        glUniform4f(glGetUniformLocation(p, "k"), 1, 128 / 255.f, 64 / 255.f, 1);
        draw_quad();
        glUniform1f(glGetUniformLocation(p, "z"), 0.5f);
        glUniform4f(glGetUniformLocation(p, "k"), 0, 0, 1, 1);
        draw_quad();
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, 0);
        check(names[i], solid);
    }
}

/* ---------------------------------------------------------------- textures */

static unsigned char bytes[N][N][4];
static float floats[N][N][4];
static int integers[N][N][4];

#define FETCH COLOR "uniform sampler2D t;void main(){c=texelFetch(t,ivec2(gl_FragCoord.xy),0);}"

static void test_textures(void) {
    GLuint buffer;
    for (int y = 0; y < N; y++)
        for (int x = 0; x < N; x++) {
            gradient(x, y, integers[y][x]);
            for (int i = 0; i < 4; i++) bytes[y][x][i] = integers[y][x][i], floats[y][x][i] = integers[y][x][i] / 255.f;
        }
    begin();
    texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, N, N, 0, GL_RGBA, GL_UNSIGNED_BYTE, bytes);
    program(QUAD, FETCH);
    draw_quad();
    check("fetch bytes", gradient);

    begin();
    program(QUAD, COLOR "uniform sampler2D t;void main(){c=texture(t,uv);}");
    draw_quad();
    check("sample bytes", gradient);

    begin();
    texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32F, N, N);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, N, N, GL_RGBA, GL_FLOAT, floats);
    program(QUAD, FETCH);
    draw_quad();
    check("fetch floats", gradient);

#define VERTEX_FETCH(type, scale) "layout(location=0) in vec2 p;uniform " type " t;flat out vec4 v;void main(){" \
    "ivec2 i=ivec2(gl_InstanceID%64,gl_InstanceID/64);gl_Position=vec4((p+vec2(i))/64.*2.-1.,0.,1.);v=vec4(texelFetch(t,i,0))" scale ";}"
    begin();
    program(VERTEX_FETCH("sampler2D", ""), FLAT);
    use_quad();
    glDrawElementsInstanced(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, NULL, N * N);
    check("fetch floats in the vertex shader", gradient);

    begin();
    texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32I, N, N);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, N, N, GL_RGBA_INTEGER, GL_INT, integers);
    program(QUAD, COLOR "uniform isampler2D t;void main(){c=vec4(texelFetch(t,ivec2(gl_FragCoord.xy),0))/255.;}");
    draw_quad();
    check("fetch integers", gradient);

    begin();
    program(VERTEX_FETCH("isampler2D", "/255."), FLAT);
    use_quad();
    glDrawElementsInstanced(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, NULL, N * N);
    check("fetch integers in the vertex shader", gradient);

    begin();
    texture(GL_TEXTURE_2D_ARRAY, GL_NEAREST);
    glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, GL_RGBA8, N, N, 3);
    glTexSubImage3D(GL_TEXTURE_2D_ARRAY, 0, 0, 0, 2, N, N, 1, GL_RGBA, GL_UNSIGNED_BYTE, bytes);
    program(QUAD, COLOR "uniform sampler2DArray t;void main(){c=texelFetch(t,ivec3(gl_FragCoord.xy,2),0);}");
    draw_quad();
    check("texture array", gradient);

    /* The formats Firefox uses for pictures and text, in textures of the size of its atlases. */
    unsigned char swapped[N][N][4], gray[N][N];
    for (int y = 0; y < N; y++)
        for (int x = 0; x < N; x++) {
            for (int i = 0; i < 4; i++) swapped[y][x][i] = bytes[y][x][i == 3 ? 3 : 2 - i];
            gray[y][x] = bytes[y][x][0];
        }
    static const int sizes[] = {256, 1024, 2048};
    for (int i = 0; i < 3; i++) {
        char name[60];
        begin();
        texture(GL_TEXTURE_2D, GL_LINEAR);
        if (desktop_gl) glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, sizes[i], sizes[i], 0, GL_BGRA_EXT, GL_UNSIGNED_BYTE, NULL);
        else glTexStorage2D(GL_TEXTURE_2D, 1, GL_BGRA8_EXT, sizes[i], sizes[i]);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 100, 60, N, N, GL_BGRA_EXT, GL_UNSIGNED_BYTE, swapped);
        program(QUAD, COLOR "uniform sampler2D t;void main(){c=texelFetch(t,ivec2(gl_FragCoord.xy)+ivec2(100,60),0);}");
        draw_quad();
        snprintf(name, sizeof(name), "part of a BGRA texture, %d", sizes[i]);
        check(name, gradient);

        begin();
        glGenBuffers(1, &buffer);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, buffer);
        glBufferData(GL_PIXEL_UNPACK_BUFFER, 1 << 20, NULL, GL_DYNAMIC_DRAW);
        void *memory = glMapBufferRange(GL_PIXEL_UNPACK_BUFFER, 4096, sizeof(swapped), GL_MAP_WRITE_BIT | GL_MAP_UNSYNCHRONIZED_BIT);
        if (memory) memcpy(memory, swapped, sizeof(swapped));
        glUnmapBuffer(GL_PIXEL_UNPACK_BUFFER);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 130, 160, N, N, GL_BGRA_EXT, GL_UNSIGNED_BYTE, (void *)4096);
        program(QUAD, COLOR "uniform sampler2D t;void main(){c=texelFetch(t,ivec2(gl_FragCoord.xy)+ivec2(130,160),0);}");
        draw_quad();
        snprintf(name, sizeof(name), "upload through a buffer, %d", sizes[i]);
        check(name, gradient);
    }
    begin();
    texture(GL_TEXTURE_2D, GL_LINEAR);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_R8, 512, 512);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 100, 60, N, N, GL_RED, GL_UNSIGNED_BYTE, gray);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    program(QUAD, COLOR "uniform sampler2D t;void main(){ivec2 i=ivec2(gl_FragCoord.xy);"
                  "c=vec4(texelFetch(t,i+ivec2(100,60),0).r,float(i.y)*4./255.,float(i.x^i.y)*4./255.,1.);}");
    draw_quad();
    check("gray texture", gradient);
}


/* ---------------------------------------------------------------- uploads like Firefox */

/* Writes data into a buffer and copies it from there into a texture, which Mesa does by drawing. */
static void upload_through_buffer(GLenum format, GLenum type, int x, int y, int w, int h, const void *data, size_t size) {
    GLuint buffer;
    glGenBuffers(1, &buffer);
    glBindBuffer(GL_PIXEL_UNPACK_BUFFER, buffer);
    glBufferData(GL_PIXEL_UNPACK_BUFFER, size + 4096, NULL, GL_STREAM_DRAW);
    void *memory = glMapBufferRange(GL_PIXEL_UNPACK_BUFFER, 4096, size, GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_RANGE_BIT);
    if (memory) memcpy(memory, data, size);
    glUnmapBuffer(GL_PIXEL_UNPACK_BUFFER);
    glTexSubImage2D(GL_TEXTURE_2D, 0, x, y, w, h, format, type, (void *)4096);
    glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
    glDeleteBuffers(1, &buffer);
}

#define ROW_FETCH(type, scale) COLOR "uniform " type " t;void main(){ivec2 i=ivec2(gl_FragCoord.xy);" \
    "c=vec4(texelFetch(t,ivec2(i.x+64*(i.y%16),i.y/16+3),0))" scale ";}"

/* Firefox keeps the data of what it draws in float and integer textures 1024 wide, and sends a few
 * rows every frame. Letters go into a large gray texture. */
static void test_uploads(void) {
    static float float_rows[4][1024][4];
    static int int_rows[4][1024][4];
    for (int i = 0; i < 4 * 1024; i++) {
        int y = i / 1024 * 16 + i % 1024 / 64, x = i % 64, want[4];
        gradient(x, y, want);
        for (int k = 0; k < 4; k++) float_rows[i / 1024][i % 1024][k] = want[k] / 255.f, int_rows[i / 1024][i % 1024][k] = want[k];
    }
    for (int pass = 0; pass < 2; pass++) {
        const char *how = pass ? "through a buffer" : "directly";
        char name[80];
        begin();
        texture(GL_TEXTURE_2D, GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32F, 1024, 8);
        if (pass) upload_through_buffer(GL_RGBA, GL_FLOAT, 0, 3, 1024, 4, float_rows, sizeof(float_rows));
        else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 3, 1024, 4, GL_RGBA, GL_FLOAT, float_rows);
        program(QUAD, ROW_FETCH("sampler2D", ""));
        draw_quad();
        snprintf(name, sizeof(name), "float rows %s", how);
        check(name, gradient);

        begin();
        texture(GL_TEXTURE_2D, GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32I, 1024, 8);
        if (pass) upload_through_buffer(GL_RGBA_INTEGER, GL_INT, 0, 3, 1024, 4, int_rows, sizeof(int_rows));
        else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 3, 1024, 4, GL_RGBA_INTEGER, GL_INT, int_rows);
        program(QUAD, ROW_FETCH("isampler2D", "/255."));
        draw_quad();
        snprintf(name, sizeof(name), "integer rows %s", how);
        check(name, gradient);

        /* Rows change between draws, like from frame to frame. */
        begin();
        texture(GL_TEXTURE_2D, GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32F, 1024, 8);
        program(QUAD, ROW_FETCH("sampler2D", ""));
        glEnable(GL_SCISSOR_TEST);
        for (int row = 0; row < 4; row++) {
            static float wrong_rows[4][1024][4];
            if (pass) upload_through_buffer(GL_RGBA, GL_FLOAT, 0, 3, 1024, 4, wrong_rows, sizeof(wrong_rows));
            else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 3, 1024, 4, GL_RGBA, GL_FLOAT, wrong_rows);
            if (pass) upload_through_buffer(GL_RGBA, GL_FLOAT, 0, 3 + row, 1024, 1, float_rows[row], sizeof(float_rows[row]));
            else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 3 + row, 1024, 1, GL_RGBA, GL_FLOAT, float_rows[row]);
            glScissor(0, row * 16, N, 16);
            draw_quad();
        }
        glDisable(GL_SCISSOR_TEST);
        snprintf(name, sizeof(name), "float rows changing between draws, %s", how);
        check(name, gradient);

        /* Firefox sends small pieces of rows at many places. */
        for (int kind = 0; kind < 2; kind++) {
            begin();
            texture(GL_TEXTURE_2D, GL_NEAREST);
            glTexStorage2D(GL_TEXTURE_2D, 1, kind ? GL_RGBA32I : GL_RGBA32F, 1024, 8);
            for (int row = 0; row < 4; row++)
                for (int x = 0; x < 1024; x += 37) {
                    int w = x + 37 > 1024 ? 1024 - x : 37;
                    const void *data = kind ? (const void *)int_rows[row][x] : (const void *)float_rows[row][x];
                    GLenum format = kind ? GL_RGBA_INTEGER : GL_RGBA, type = kind ? GL_INT : GL_FLOAT;
                    if (pass) upload_through_buffer(format, type, x, 3 + row, w, 1, data, (size_t)w * 16);
                    else glTexSubImage2D(GL_TEXTURE_2D, 0, x, 3 + row, w, 1, format, type, data);
                }
            program(QUAD, kind ? ROW_FETCH("isampler2D", "/255.") : ROW_FETCH("sampler2D", ""));
            draw_quad();
            snprintf(name, sizeof(name), "%s in small pieces %s", kind ? "integer rows" : "float rows", how);
            check(name, gradient);
        }

        begin();
        texture(GL_TEXTURE_2D, GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_R8, 2048, 2048);
        unsigned char gray[N][N];
        for (int y = 0; y < N; y++)
            for (int x = 0; x < N; x++) gray[y][x] = bytes[y][x][0];
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        if (pass) upload_through_buffer(GL_RED, GL_UNSIGNED_BYTE, 700, 900, N, N, gray, sizeof(gray));
        else glTexSubImage2D(GL_TEXTURE_2D, 0, 700, 900, N, N, GL_RED, GL_UNSIGNED_BYTE, gray);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        program(QUAD, COLOR "uniform sampler2D t;void main(){ivec2 i=ivec2(gl_FragCoord.xy);"
                      "c=vec4(texelFetch(t,i+ivec2(700,900),0).r,float(i.y)*4./255.,float(i.x^i.y)*4./255.,1.);}");
        draw_quad();
        snprintf(name, sizeof(name), "letters %s, gray 2048x2048", how);
        check(name, gradient);
    }
}


/* ---------------------------------------------------------------- copies and swizzles like Firefox */

typedef void (*CopyImage)(GLuint, GLenum, GLint, GLint, GLint, GLint, GLuint, GLenum, GLint, GLint, GLint, GLint, GLsizei, GLsizei, GLsizei);

/* Firefox collects small uploads in one texture and copies the pieces to their places, and it remaps
 * colour channels with swizzles. */
static void test_copies(void) {
    CopyImage copy_image = (CopyImage)eglGetProcAddress("glCopyImageSubData");
    if (!copy_image) copy_image = (CopyImage)eglGetProcAddress("glCopyImageSubDataEXT");
    if (!copy_image) copy_image = (CopyImage)eglGetProcAddress("glCopyImageSubDataOES");
    GLint count = 0;
    bool has_copy = false;
    glGetIntegerv(GL_NUM_EXTENSIONS, &count);
    for (GLint i = 0; i < count; i++) has_copy |= strstr((const char *)glGetStringi(GL_EXTENSIONS, i), "copy_image") != NULL;
    has_copy &= copy_image != NULL;
    unsigned char gray[N][N];
    for (int y = 0; y < N; y++)
        for (int x = 0; x < N; x++) gray[y][x] = bytes[y][x][0];
    for (int kind = 0; kind < 2; kind++) {
        GLenum format = kind ? GL_R8 : GL_RGBA8, data_format = kind ? GL_RED : GL_RGBA;
        const void *data = kind ? (const void *)gray : (const void *)bytes;
        const char *what = kind ? "gray" : "RGBA";
        const char *show = kind ? COLOR "uniform sampler2D t;void main(){ivec2 i=ivec2(gl_FragCoord.xy);"
                                        "c=vec4(texelFetch(t,i+ivec2(300,500),0).r,float(i.y)*4./255.,float(i.x^i.y)*4./255.,1.);}"
                                : COLOR "uniform sampler2D t;void main(){c=texelFetch(t,ivec2(gl_FragCoord.xy)+ivec2(300,500),0);}";
        char name[80];
        GLuint staging = texture(GL_TEXTURE_2D, GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D, 1, format, 512, 512);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 20, 40, N, N, data_format, GL_UNSIGNED_BYTE, data);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        GLuint atlas = texture(GL_TEXTURE_2D, GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D, 1, format, 2048, 2048);
        if (has_copy) {
            begin();
            copy_image(staging, GL_TEXTURE_2D, 0, 20, 40, 0, atlas, GL_TEXTURE_2D, 0, 300, 500, 0, N, N, 1);
            glBindTexture(GL_TEXTURE_2D, atlas);
            program(QUAD, show);
            draw_quad();
            snprintf(name, sizeof(name), "copy between textures, %s", what);
            check(name, gradient);
        } else {
            printf("glassvm: gltest: no glCopyImageSubData\n");
        }

        begin();
        GLuint from = attach(staging), to = attach(atlas);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, from);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, to);
        glBlitFramebuffer(20, 40, 20 + N, 40 + N, 300, 500, 300 + N, 500 + N, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        glBindFramebuffer(GL_FRAMEBUFFER, target);
        glBindTexture(GL_TEXTURE_2D, atlas);
        program(QUAD, show);
        draw_quad();
        snprintf(name, sizeof(name), "blit between textures, %s", what);
        check(name, gradient);
        glDeleteFramebuffers(1, &from);
        glDeleteFramebuffers(1, &to);
    }

    /* BGRA data in an RGBA texture, put right by a swizzle. */
    unsigned char swapped[N][N][4];
    for (int y = 0; y < N; y++)
        for (int x = 0; x < N; x++)
            for (int i = 0; i < 4; i++) swapped[y][x][i] = bytes[y][x][i == 3 ? 3 : 2 - i];
    begin();
    texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, N, N);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, N, N, GL_RGBA, GL_UNSIGNED_BYTE, swapped);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R, GL_BLUE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_B, GL_RED);
    program(QUAD, COLOR "uniform sampler2D t;void main(){c=texture(t,uv);}");
    draw_quad();
    check("swizzled colours", gradient);

    /* A gray texture read as transparency, like letters. */
    begin();
    texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_R8, N, N);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, N, N, GL_RED, GL_UNSIGNED_BYTE, gray);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R, GL_ONE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G, GL_ZERO);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_B, GL_ZERO);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_A, GL_RED);
    program(QUAD, COLOR "uniform sampler2D t;void main(){vec4 a=texture(t,uv);ivec2 i=ivec2(gl_FragCoord.xy);"
                  "c=vec4(a.a,float(i.y)*4./255.*a.r,float(i.x^i.y)*4./255.+a.g+a.b,1.);}");
    draw_quad();
    check("gray as transparency", gradient);
}


/* ---------------------------------------------------------------- targets */

static void test_targets(void) {
    static const struct {
        const char *name;
        GLenum format;
        int width, height;
    } kinds[] = {
        {"RGBA 1024x512", GL_RGBA8, 1024, 512}, {"RGBA 2048x2048", GL_RGBA8, 2048, 2048}, {"gray 1024x1024", GL_R8, 1024, 1024},
        {"half floats 256x256", GL_RGBA16F, 256, 256}, {"floats 1024x256", GL_RGBA32F, 1024, 256},
    };
    for (size_t i = 0; i < sizeof(kinds) / sizeof(*kinds); i++) {
        char name[80];
        begin();
        GLuint image = texture(GL_TEXTURE_2D, GL_NEAREST);
        glTexStorage2D(GL_TEXTURE_2D, 1, kinds[i].format, kinds[i].width, kinds[i].height);
        GLuint frame = attach(image);
        glViewport(64, 128, N, N);
        program(QUAD, COLOR "void main(){ivec2 i=ivec2(gl_FragCoord.xy)-ivec2(64,128);c=vec4(vec3(i.x,i.y,i.x^i.y)*4./255.,1.);}");
        glEnable(GL_SCISSOR_TEST);
        glScissor(64, 128, N, N);
        draw_quad();
        glDisable(GL_SCISSOR_TEST);
        glBindFramebuffer(GL_FRAMEBUFFER, target);
        glViewport(0, 0, N, N);
        program(QUAD, kinds[i].format == GL_R8
                          ? COLOR "uniform sampler2D t;void main(){ivec2 i=ivec2(gl_FragCoord.xy);"
                                  "c=vec4(texelFetch(t,i+ivec2(64,128),0).r,float(i.y)*4./255.,float(i.x^i.y)*4./255.,1.);}"
                          : COLOR "uniform sampler2D t;void main(){c=texelFetch(t,ivec2(gl_FragCoord.xy)+ivec2(64,128),0);}");
        draw_quad();
        snprintf(name, sizeof(name), "draw into a texture, %s", kinds[i].name);
        check(name, gradient);
        if (kinds[i].format != GL_RGBA8) continue;
        begin();
        glBindFramebuffer(GL_READ_FRAMEBUFFER, frame);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
        glBlitFramebuffer(64, 128, 64 + N, 128 + N, 0, 0, N, N, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        snprintf(name, sizeof(name), "copy from a texture, %s", kinds[i].name);
        check(name, gradient);
    }
}

/* Firefox writes its float data with draws when it changes much at once. Integers are written likewise. */
static void test_integer_target(void) {
    begin();
    GLuint image = texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32I, 1024, 256);
    attach(image);
    glViewport(0, 0, N, N);
    program(QUAD, "out ivec4 c;in vec2 uv;void main(){ivec2 i=ivec2(gl_FragCoord.xy);c=ivec4(i.x*4,i.y*4,(i.x^i.y)*4,255);}");
    draw_quad();
    glBindFramebuffer(GL_FRAMEBUFFER, target);
    program(QUAD, COLOR "uniform isampler2D t;void main(){c=vec4(texelFetch(t,ivec2(gl_FragCoord.xy),0))/255.;}");
    draw_quad();
    check("draw into a texture, integers 1024x256", gradient);
}

/* Draws the way Firefox does: instances with integers, everything else in textures. */
static void test_like_firefox(void) {
    begin();
    GLuint headers = texture(GL_TEXTURE_2D, GL_NEAREST);
    int data[4][8][4] = {0};
    float rects[4][8][4] = {0};
    for (int i = 0; i < 16; i++) {
        int *at = data[i / 8][i % 8];
        at[0] = i % 4 * 16, at[1] = i / 4 * 16, at[2] = i, at[3] = 1;
        cells(at[0], at[1], at);
        int packed = at[0] | at[1] << 8 | at[2] << 16;
        at[0] = i % 4 * 16, at[1] = i / 4 * 16, at[2] = packed, at[3] = i;
        rects[i / 8][i % 8][0] = i % 4 * 16, rects[i / 8][i % 8][1] = i / 4 * 16, rects[i / 8][i % 8][2] = rects[i / 8][i % 8][3] = 16;
    }
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32I, 8, 4);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 8, 4, GL_RGBA_INTEGER, GL_INT, data);
    glActiveTexture(GL_TEXTURE1);
    texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA32F, 8, 4);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 8, 4, GL_RGBA, GL_FLOAT, rects);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, headers);
    GLuint p = program("layout(location=0) in vec2 p;layout(location=1) in ivec4 d;uniform mat4 m;uniform isampler2D t;uniform sampler2D u;"
                       "flat out vec4 v;void main(){ivec2 i=ivec2(d.x&7,d.x>>3);ivec4 h=texelFetch(t,i,0);vec4 r=texelFetch(u,i,0);"
                       "v=vec4(float(h.z&255),float(h.z>>8&255),float(h.z>>16&255),255.)/255.;gl_Position=m*vec4(r.xy+p*r.zw,0.,1.);}", FLAT);
    const float ortho[16] = {2.f / N, 0, 0, 0, 0, 2.f / N, 0, 0, 0, 0, 1, 0, -1, -1, 0, 1};
    glUniformMatrix4fv(glGetUniformLocation(p, "m"), 1, GL_FALSE, ortho);
    int instances[16][4] = {0};
    for (int i = 0; i < 16; i++) instances[i][0] = i;
    GLuint buffer;
    use_quad();
    glGenBuffers(1, &buffer);
    glBindBuffer(GL_ARRAY_BUFFER, buffer);
    glBufferData(GL_ARRAY_BUFFER, sizeof(instances), instances, GL_STREAM_DRAW);
    glEnableVertexAttribArray(1);
    glVertexAttribIPointer(1, 4, GL_INT, 16, NULL);
    glVertexAttribDivisor(1, 1);
    glDrawElementsInstanced(GL_TRIANGLES, 6, GL_UNSIGNED_SHORT, NULL, 16);
    glDisableVertexAttribArray(1);
    check("everything from textures", cells);
}

/* ---------------------------------------------------------------- windows */

static EGLDisplay display;
static EGLContext context;
static EGLConfig config;
static struct wl_display *wayland;
static struct wl_compositor *compositor;
static struct xdg_wm_base *shell;
static bool configured;

static void on_global(void *data, struct wl_registry *registry, uint32_t name, const char *interface, uint32_t version) {
    (void)data, (void)version;
    if (!strcmp(interface, "wl_compositor")) compositor = wl_registry_bind(registry, name, &wl_compositor_interface, 4);
    if (!strcmp(interface, "xdg_wm_base")) shell = wl_registry_bind(registry, name, &xdg_wm_base_interface, 1);
}
static void on_global_remove(void *data, struct wl_registry *registry, uint32_t name) { (void)data, (void)registry, (void)name; }
static const struct wl_registry_listener registry_listener = {on_global, on_global_remove};
static void on_ping(void *data, struct xdg_wm_base *base, uint32_t serial) { (void)data, xdg_wm_base_pong(base, serial); }
static const struct xdg_wm_base_listener shell_listener = {on_ping};
static void on_surface(void *data, struct xdg_surface *surface, uint32_t serial) {
    (void)data, xdg_surface_ack_configure(surface, serial), configured = true;
}
static const struct xdg_surface_listener surface_listener = {on_surface};
static void on_toplevel(void *data, struct xdg_toplevel *top, int32_t w, int32_t h, struct wl_array *states) {
    (void)data, (void)top, (void)states;
    if (w > 0 && h > 0) width = w, height = h;
}
static void on_close(void *data, struct xdg_toplevel *top) { (void)data, (void)top; }
static const struct xdg_toplevel_listener toplevel_listener = {.configure = on_toplevel, .close = on_close};

/* The screen shows a gradient from left to right and from top to bottom, except for squares that were redrawn. */
static int count_wrong(const unsigned char *pixels, int w, int h, int squares, char *details, size_t size) {
    int wrong = 0;
    for (int y = 1; y < h; y += 7)
        for (int x = 1; x < w; x += 7) {
            const unsigned char *got = pixels + (y * w + x) * 3;
            int want[3] = {x * 255 / w, (h - 1 - y) * 255 / h, 80};
            for (int i = 0; i < squares; i++)
                if (x >= 50 * i + 20 && x < 50 * i + 60 - 1 && h - 1 - y >= 100 && h - 1 - y < 140) want[0] = want[1] = 255, want[2] = 0;
            bool edge = squares && h - 1 - y >= 98 && h - 1 - y < 142;
            if (!edge && (abs(got[0] - want[0]) > 6 || abs(got[1] - want[1]) > 6 || abs(got[2] - want[2]) > 6) && !wrong++)
                snprintf(details, size, "at %d,%d got %d %d %d, not %d %d %d", x, y, got[0], got[1], got[2], want[0], want[1], want[2]);
        }
    int total = (w / 7 + 1) * (h / 7 + 1);
    size_t used = strlen(details);
    if (wrong) snprintf(details + used, size - used, ", %d%% of the picture", wrong * 100 / total);
    /* The mouse pointer is in the picture, too. */
    return wrong > 20 ? wrong : 0;
}

static void look(const char *name, int squares) {
    char details[200] = "";
    glFinish();
    usleep(400000);
    FILE *pipe = popen("grim -t ppm -", "r");
    int w = 0, h = 0;
    if (!pipe || fscanf(pipe, "P6 %d %d 255", &w, &h) != 2 || w <= 0 || h <= 0 || w > 8192 || h > 8192) {
        report(name, 1, "grim failed");
        if (pipe) pclose(pipe);
        return;
    }
    fgetc(pipe);
    unsigned char *pixels = malloc((size_t)w * h * 3);
    size_t got = fread(pixels, 3, (size_t)w * h, pipe);
    pclose(pipe);
    if (got != (size_t)w * h) report(name, 1, "grim failed");
    else report(name, count_wrong(pixels, w, h, squares, details, sizeof(details)), details);
    free(pixels);
}

static void fill_window(void) {
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glViewport(0, 0, width, height);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    program(QUAD, COLOR "void main(){c=vec4(uv,80./255.,1.);}");
    draw_quad();
}

static void test_window(void) {
    struct wl_surface *surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg = xdg_wm_base_get_xdg_surface(shell, surface);
    xdg_surface_add_listener(xdg, &surface_listener, NULL);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(xdg);
    xdg_toplevel_add_listener(top, &toplevel_listener, NULL);
    xdg_toplevel_set_fullscreen(top, NULL);
    wl_surface_commit(surface);
    while (!configured && wl_display_roundtrip(wayland) >= 0) {}
    struct wl_egl_window *window = wl_egl_window_create(surface, width, height);
    EGLSurface egl = eglCreateWindowSurface(display, config, (EGLNativeWindowType)window, NULL);
    if (egl == EGL_NO_SURFACE || !eglMakeCurrent(display, egl, egl, context)) {
        report("window", 1, "could not be created");
        return;
    }
    printf("glassvm: gltest: window of %dx%d\n", width, height);
    for (int i = 0; i < 6; i++) {
        fill_window();
        eglSwapBuffers(display, egl);
        wl_display_roundtrip(wayland);
    }
    look("window", 0);

    /* Only squares are drawn now, the rest stays from older frames. */
    PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC swap = (PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC)eglGetProcAddress("eglSwapBuffersWithDamageKHR");
    if (!swap) swap = (PFNEGLSWAPBUFFERSWITHDAMAGEKHRPROC)eglGetProcAddress("eglSwapBuffersWithDamageEXT");
    int ages[8], squares = 8;
    for (int i = 0; i < squares; i++) {
        EGLint age = 0;
        eglQuerySurface(display, egl, EGL_BUFFER_AGE_EXT, &age);
        ages[i] = age;
        int oldest = age > 0 && age <= i ? i - age + 1 : 0;
        if (age == 0) fill_window();
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, width, height);
        program(QUAD, COLOR "void main(){c=vec4(1.,1.,0.,1.);}");
        glEnable(GL_SCISSOR_TEST);
        for (int k = age == 0 ? 0 : oldest; k <= i; k++) {
            glScissor(50 * k + 20, 100, 40, 40);
            draw_quad();
        }
        glDisable(GL_SCISSOR_TEST);
        EGLint damage[4] = {50 * i + 20, 100, 40, 40};
        if (swap) swap(display, egl, damage, 1);
        else eglSwapBuffers(display, egl);
        wl_display_roundtrip(wayland);
    }
    printf("glassvm: gltest: buffer ages %d %d %d %d %d %d %d %d\n", ages[0], ages[1], ages[2], ages[3], ages[4], ages[5], ages[6], ages[7]);
    look("window with partial redraws", squares);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, context);
    eglDestroySurface(display, egl);
    wl_egl_window_destroy(window);
}

int main(int argc, char **argv) {
    desktop_gl = argc > 1 && !strcmp(argv[1], "gl");
    wayland = wl_display_connect(NULL);
    if (!wayland) return puts("glassvm: gltest: no desktop"), 1;
    struct wl_registry *registry = wl_display_get_registry(wayland);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(wayland);
    if (!compositor || !shell) return puts("glassvm: gltest: the desktop lacks a protocol"), 1;
    xdg_wm_base_add_listener(shell, &shell_listener, NULL);

    display = eglGetPlatformDisplay(EGL_PLATFORM_WAYLAND_KHR, wayland, NULL);
    eglInitialize(display, NULL, NULL);
    eglBindAPI(desktop_gl ? EGL_OPENGL_API : EGL_OPENGL_ES_API);
    const EGLint wanted[] = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, desktop_gl ? EGL_OPENGL_BIT : EGL_OPENGL_ES3_BIT,
                             EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    const EGLint desktop_version[] = {EGL_CONTEXT_MAJOR_VERSION, 3, EGL_CONTEXT_MINOR_VERSION, 2, EGL_NONE};
    const EGLint embedded_version[] = {EGL_CONTEXT_MAJOR_VERSION, 3, EGL_NONE};
    EGLint count = 0;
    eglChooseConfig(display, wanted, &config, 1, &count);
    context = count ? eglCreateContext(display, config, EGL_NO_CONTEXT, desktop_gl ? desktop_version : embedded_version) : EGL_NO_CONTEXT;
    if (context == EGL_NO_CONTEXT || !eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, context))
        return printf("glassvm: gltest: no context, error %x\n", eglGetError()), 1;
    printf("glassvm: gltest: %s, %s\n", glGetString(GL_RENDERER), glGetString(GL_VERSION));

    static const float corners[] = {0, 0, 1, 0, 0, 1, 1, 1};
    glGenVertexArrays(1, &quad_array);
    glBindVertexArray(quad_array);
    glGenBuffers(1, &quad_buffer);
    glBindBuffer(GL_ARRAY_BUFFER, quad_buffer);
    glBufferData(GL_ARRAY_BUFFER, sizeof(corners), corners, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, NULL);
    target_texture = texture(GL_TEXTURE_2D, GL_NEAREST);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, N, N);
    target = attach(target_texture);

    test_clear();
    test_draw();
    test_blend();
    test_textures();
    test_uploads();
    test_targets();
    test_integer_target();
    test_like_firefox();
    test_window();
    /* Last: on the test machine something in it hung once with OpenGL ES. */
    test_copies();
    printf("glassvm: gltest %s: finished, %d wrong\n", desktop_gl ? "gl" : "gles", failed);
    return failed != 0;
}
