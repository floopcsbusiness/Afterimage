// Milestone 1 check: OpenGL -> fwbridge (D3D12 Frame Warp) -> OpenGL, the way the Minecraft mod will do it.
// Renders a two-colour split in GL into the shared textures, warps it with a known camera turn, reads the
// result back in GL and checks the split moved the right way by the right amount.
// Usage: fwbridge_roundtrip.exe <folder with nvngx_latewarp.dll>   (exit code 0 = pass)
#include <windows.h>
#include <GL/gl.h>
#include <cmath>
#include <cstdio>
#include <vector>
#include "fwbridge.h"

// GL_EXT_memory_object(_win32), GL_EXT_semaphore(_win32), GL 3.0 framebuffers
#define GL_TEXTURE_TILING_EXT 0x9580
#define GL_DEDICATED_MEMORY_OBJECT_EXT 0x9581
#define GL_OPTIMAL_TILING_EXT 0x9584
#define GL_HANDLE_TYPE_D3D12_RESOURCE_EXT 0x958A
#define GL_LAYOUT_GENERAL_EXT 0x958D
#define GL_HANDLE_TYPE_D3D12_FENCE_EXT 0x9594
#define GL_D3D12_FENCE_VALUE_EXT 0x9595
#define GL_DEVICE_LUID_EXT 0x9599
#define GL_FRAMEBUFFER 0x8D40
#define GL_READ_FRAMEBUFFER 0x8CA8
#define GL_COLOR_ATTACHMENT0 0x8CE0
#define GL_FRAMEBUFFER_COMPLETE 0x8CD5
#define GL_RGBA8 0x8058
#define GL_R32F 0x822E
#define GL_R8 0x8229
#define GL_COLOR 0x1800
typedef unsigned long long GLuint64;

#define GLFN(ret, name, args) typedef ret(APIENTRY* PFN_##name) args; PFN_##name name;
GLFN(void, glCreateMemoryObjectsEXT, (GLsizei, GLuint*))
GLFN(void, glMemoryObjectParameterivEXT, (GLuint, GLenum, const GLint*))
GLFN(void, glImportMemoryWin32HandleEXT, (GLuint, GLuint64, GLenum, void*))
GLFN(void, glTexStorageMem2DEXT, (GLenum, GLsizei, GLenum, GLsizei, GLsizei, GLuint, GLuint64))
GLFN(void, glGenSemaphoresEXT, (GLsizei, GLuint*))
GLFN(void, glImportSemaphoreWin32HandleEXT, (GLuint, GLenum, void*))
GLFN(void, glSemaphoreParameterui64vEXT, (GLuint, GLenum, const GLuint64*))
GLFN(void, glSignalSemaphoreEXT, (GLuint, GLuint, const GLuint*, GLuint, const GLuint*, const GLenum*))
GLFN(void, glWaitSemaphoreEXT, (GLuint, GLuint, const GLuint*, GLuint, const GLuint*, const GLenum*))
GLFN(void, glGetUnsignedBytevEXT, (GLenum, GLubyte*))
GLFN(void, glGenFramebuffers, (GLsizei, GLuint*))
GLFN(void, glBindFramebuffer, (GLenum, GLuint))
GLFN(void, glFramebufferTexture2D, (GLenum, GLenum, GLenum, GLuint, GLint))
GLFN(GLenum, glCheckFramebufferStatus, (GLenum))
GLFN(void, glClearBufferfv, (GLenum, GLint, const GLfloat*))

static bool loadGL() {
    bool ok = true;
#define LOAD(name) ok &= (name = (PFN_##name)wglGetProcAddress(#name)) != nullptr; if (!name) printf("missing GL function %s\n", #name);
    LOAD(glCreateMemoryObjectsEXT) LOAD(glMemoryObjectParameterivEXT) LOAD(glImportMemoryWin32HandleEXT) LOAD(glTexStorageMem2DEXT)
    LOAD(glGenSemaphoresEXT) LOAD(glImportSemaphoreWin32HandleEXT) LOAD(glSemaphoreParameterui64vEXT) LOAD(glSignalSemaphoreEXT)
    LOAD(glWaitSemaphoreEXT) LOAD(glGetUnsignedBytevEXT) LOAD(glGenFramebuffers) LOAD(glBindFramebuffer) LOAD(glFramebufferTexture2D)
    LOAD(glCheckFramebufferStatus) LOAD(glClearBufferfv)
#undef LOAD
    return ok;
}

static bool makeContext() {
    WNDCLASSW wc{};
    wc.lpfnWndProc = DefWindowProcW;
    wc.hInstance = GetModuleHandleW(nullptr);
    wc.lpszClassName = L"fwbridge_test";
    RegisterClassW(&wc);
    HWND wnd = CreateWindowW(wc.lpszClassName, L"", WS_OVERLAPPEDWINDOW, 0, 0, 64, 64, nullptr, nullptr, wc.hInstance, nullptr);
    HDC dc = GetDC(wnd);
    PIXELFORMATDESCRIPTOR pfd{sizeof(pfd), 1, PFD_DRAW_TO_WINDOW | PFD_SUPPORT_OPENGL | PFD_DOUBLEBUFFER, PFD_TYPE_RGBA, 32};
    SetPixelFormat(dc, ChoosePixelFormat(dc, &pfd), &pfd);
    HGLRC rc = wglCreateContext(dc);
    return rc && wglMakeCurrent(dc, rc);
}

static GLuint importTexture(void* handle, uint64_t size, GLenum format, int w, int h) {
    GLuint mem = 0, tex = 0;
    const GLint dedicated = GL_TRUE;
    glCreateMemoryObjectsEXT(1, &mem);
    glMemoryObjectParameterivEXT(mem, GL_DEDICATED_MEMORY_OBJECT_EXT, &dedicated);
    glImportMemoryWin32HandleEXT(mem, size, GL_HANDLE_TYPE_D3D12_RESOURCE_EXT, handle);
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_TILING_EXT, GL_OPTIMAL_TILING_EXT);
    glTexStorageMem2DEXT(GL_TEXTURE_2D, 1, format, w, h, mem, 0);
    return tex;
}

static GLuint fboFor(GLuint tex) {
    GLuint fbo = 0;
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) printf("framebuffer incomplete\n");
    return fbo;
}

// Column-major (GL/JOML) matrices.
static void identity(float m[16]) { for (int i = 0; i < 16; ++i) m[i] = (i % 5 == 0) ? 1.f : 0.f; }
static void perspective90(float m[16], float n, float f) {
    for (int i = 0; i < 16; ++i) m[i] = 0;
    m[0] = 1; m[5] = 1; m[10] = -(f + n) / (f - n); m[11] = -1; m[14] = -2 * f * n / (f - n);
}
static void yawRight(float m[16], float deg) {  // view matrix of a camera turned right by deg
    const float a = deg * 3.14159265f / 180, c = cosf(a), s = sinf(a);
    identity(m); m[0] = c; m[2] = -s; m[8] = s; m[10] = c;
}
static void pitchUp(float m[16], float deg) {  // view matrix of a camera tilted up by deg
    const float a = -deg * 3.14159265f / 180, c = cosf(a), s = sinf(a);
    identity(m); m[5] = c; m[6] = s; m[9] = -s; m[10] = c;
}

int main(int argc, char** argv) {
    const int W = 256, H = 256;
    const uint64_t kBase = 1;
    if (!makeContext() || !loadGL()) { printf("FAIL: no OpenGL context with GL_EXT_memory_object_win32 / GL_EXT_semaphore_win32\n"); return 1; }
    printf("GL: %s\n", (const char*)glGetString(GL_RENDERER));

    GLubyte luid[8] = {};
    glGetUnsignedBytevEXT(GL_DEVICE_LUID_EXT, luid);
    wchar_t dir[MAX_PATH] = L".";
    if (argc > 1) MultiByteToWideChar(CP_ACP, 0, argv[1], -1, dir, MAX_PATH);
    if (fw_init(dir, L"fwbridge_logs", luid)) { printf("FAIL: fw_init: %s\n", fw_status()); return 1; }

    FwShared sh;
    if (fw_resize(W, H, &sh)) { printf("FAIL: fw_resize: %s\n", fw_status()); return 1; }
    const GLuint color = importTexture(sh.color, sh.colorSize, GL_RGBA8, W, H);
    const GLuint depth = importTexture(sh.depth, sh.depthSize, GL_R32F, W, H);
    const GLuint output = importTexture(sh.output, sh.outputSize, GL_RGBA8, W, H);
    const GLuint mask = importTexture(sh.mask, sh.maskSize, GL_R8, W, H);
    GLuint sem = 0;
    glGenSemaphoresEXT(1, &sem);
    glImportSemaphoreWin32HandleEXT(sem, GL_HANDLE_TYPE_D3D12_FENCE_EXT, sh.fence);
    const GLuint colorFbo = fboFor(color), depthFbo = fboFor(depth), outFbo = fboFor(output), maskFbo = fboFor(mask);
    if (glGetError() != GL_NO_ERROR) { printf("FAIL: GL import error\n"); return 1; }

    float proj[16], still[16];
    perspective90(proj, 0.05f, 100.f);
    identity(still);
    uint64_t fenceValue = kBase;
    std::vector<unsigned char> px(W * H * 4);

    // vertical: split at x = W/2 (left red, right blue). horizontal: split at y = H/2 (GL bottom red, top green).
    auto run = [&](bool vertical, const float* target, float maskValue, bool latch) {
        glBindFramebuffer(GL_FRAMEBUFFER, colorFbo);
        glViewport(0, 0, W, H);
        glEnable(GL_SCISSOR_TEST);
        glScissor(0, 0, W, H);
        glClearColor(1, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        vertical ? glScissor(W / 2, 0, W / 2, H) : glScissor(0, H / 2, W, H / 2);
        vertical ? glClearColor(0, 0, 1, 1) : glClearColor(0, 1, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glDisable(GL_SCISSOR_TEST);
        glBindFramebuffer(GL_FRAMEBUFFER, depthFbo);
        const float d[4] = {0.99f, 0, 0, 0};  // a wall about 5 m away
        glClearBufferfv(GL_COLOR, 0, d);
        glBindFramebuffer(GL_FRAMEBUFFER, maskFbo);
        const float m[4] = {maskValue, 0, 0, 0};
        glClearBufferfv(GL_COLOR, 0, m);

        const GLenum layout = GL_LAYOUT_GENERAL_EXT;
        const GLuint texs[4] = {color, depth, output, mask};
        const GLenum layouts[4] = {layout, layout, layout, layout};
        const GLuint64 signal = fenceValue, done = fenceValue + 1;
        fenceValue += 2;
        glSemaphoreParameterui64vEXT(sem, GL_D3D12_FENCE_VALUE_EXT, &signal);
        glSignalSemaphoreEXT(sem, 0, nullptr, 4, texs, layouts);
        glFlush();
        if (fw_warp_begin(signal, done, still, proj)) printf("fw_warp_begin: %s\n", fw_status());
        // Latched after the begin call returned, as the mod does at the start of the next frame.
        if (latch && fw_warp_latch(target, proj) != 1) printf("fw_warp_latch: nothing was waiting\n");
        glSemaphoreParameterui64vEXT(sem, GL_D3D12_FENCE_VALUE_EXT, &done);
        glWaitSemaphoreEXT(sem, 0, nullptr, 4, texs, layouts);

        glBindFramebuffer(GL_READ_FRAMEBUFFER, outFbo);
        glReadPixels(0, 0, W, H, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
        // Find the split along the middle row/column: first pixel (from the low side) that is no longer red.
        for (int i = 0; i < (vertical ? W : H); ++i) {
            const int x = vertical ? i : W / 2, y = vertical ? H / 2 : i;
            if (px[(y * W + x) * 4] < 128) return i;
        }
        return -1;
    };

    // Pure rotation: the split moves by tan(angle) * half the screen (90 degree FOV), independent of depth.
    const float deg = 5;
    const int expected = (int)lroundf(tanf(deg * 3.14159265f / 180) * W / 2);
    float target[16];
    // Sideways step: the shift depends on distance, so this one checks the depth conversion.
    // GL depth 0.99 with near 0.05 / far 100 is 10 / (100.05 - 0.98 * 99.95) = 4.76 m away.
    const float n = 0.05f, f = 100.f, dist = 2 * f * n / (f + n - (2 * 0.99f - 1) * (f - n)), step = 0.5f;
    const int stepShift = (int)lroundf(step / dist * W / 2);
    struct Case { const char* name; bool vertical; int want; } cases[] = {
        {"no turn        ", true, W / 2},
        {"turn right 5deg", true, W / 2 - expected},  // the world slides left
        {"look up 5deg   ", false, H / 2 - expected}, // the world slides down (GL rows count up from the bottom)
        {"step right 0.5m", true, W / 2 - stepShift},
        {"turn, all masked", true, W / 2},  // the no-warp mask keeps every pixel where it was
        {"turn, never latched", true, W / 2},  // the 50 ms watchdog releases the GPU without moving the image
    };
    bool pass = true;
    for (int i = 0; i < 6; ++i) {
        if (i == 0) identity(target);
        if (i == 1) yawRight(target, deg);
        if (i == 2) pitchUp(target, deg);
        if (i == 3) { identity(target); target[12] = -step; }
        if (i == 4 || i == 5) yawRight(target, deg);
        const int got = run(cases[i].vertical, target, i == 4 ? 1.f : 0.f, i != 5);
        const bool ok = got >= 0 && abs(got - cases[i].want) <= 2;
        pass &= ok;
        printf("%s: split at %d, expected %d  %s\n", cases[i].name, got, cases[i].want, ok ? "ok" : "WRONG");
    }
    if (fw_latch_timeouts() != 1) { printf("watchdog releases: %llu, expected 1\n", fw_latch_timeouts()); pass = false; }
    if (glGetError() != GL_NO_ERROR) { printf("GL error\n"); pass = false; }
    fw_shutdown();
    printf("ROUNDTRIP RESULT: %s\n", pass ? "PASS" : "FAIL");
    return pass ? 0 : 1;
}
