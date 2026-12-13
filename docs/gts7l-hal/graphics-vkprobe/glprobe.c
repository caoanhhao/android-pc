// glprobe: which GLES driver EGL picks on gts7l, and a rough fill-rate and draw-call figure.
// Build (NDK): aarch64-linux-android34-clang -O2 glprobe.c -lEGL -lGLESv3 -o glprobe
// Run: adb push glprobe /data/local/tmp/ && adb shell /data/local/tmp/glprobe [seconds]
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>

static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}

static GLuint shader(GLenum type, const char *src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024];
        glGetShaderInfoLog(s, sizeof log, NULL, log);
        fprintf(stderr, "shader: %s\n", log);
        exit(1);
    }
    return s;
}

int main(int argc, char **argv) {
    double secs = argc > 1 ? atof(argv[1]) : 3;
    const int W = 2560, H = 1600;
    EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (!eglInitialize(d, NULL, NULL)) { fprintf(stderr, "eglInitialize failed\n"); return 1; }
    printf("EGL_VENDOR %s, EGL_VERSION %s\n", eglQueryString(d, EGL_VENDOR),
           eglQueryString(d, EGL_VERSION));
    EGLint ca[] = { EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                    EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                    EGL_NONE };
    EGLConfig cfg; EGLint n = 0;
    if (!eglChooseConfig(d, ca, &cfg, 1, &n) || n < 1) { fprintf(stderr, "no config\n"); return 1; }
    EGLint sa[] = { EGL_WIDTH, W, EGL_HEIGHT, H, EGL_NONE };
    EGLSurface s = eglCreatePbufferSurface(d, cfg, sa);
    EGLint xa[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    EGLContext c = eglCreateContext(d, cfg, EGL_NO_CONTEXT, xa);
    if (s == EGL_NO_SURFACE || c == EGL_NO_CONTEXT || !eglMakeCurrent(d, s, s, c)) {
        fprintf(stderr, "context/surface failed 0x%x\n", eglGetError()); return 1;
    }
    printf("GL_RENDERER %s\nGL_VERSION %s\n", glGetString(GL_RENDERER), glGetString(GL_VERSION));

    GLuint p = glCreateProgram();
    glAttachShader(p, shader(GL_VERTEX_SHADER,
        "#version 300 es\nuniform vec2 o;\nout vec2 uv;\n"
        "void main(){vec2 v=vec2(gl_VertexID&1,gl_VertexID>>1)*2.0-1.0;uv=v;"
        "gl_Position=vec4(v*0.98+o*0.01,0,1);}"));
    glAttachShader(p, shader(GL_FRAGMENT_SHADER,
        "#version 300 es\nprecision mediump float;\nin vec2 uv;\nuniform float t;\nout vec4 f;\n"
        "void main(){f=vec4(0.5+0.5*sin(uv.x*10.0+t),0.5+0.5*cos(uv.y*7.0+t),0.25,0.5);}"));
    glLinkProgram(p);
    glUseProgram(p);
    GLint ut = glGetUniformLocation(p, "t"), uo = glGetUniformLocation(p, "o");
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glViewport(0, 0, W, H);

    // Correctness: clear to a known colour, read it back.
    glClearColor(0.0f, 1.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    unsigned char px[4] = { 0 };
    glReadPixels(W / 2, H / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
    printf("clear readback %u,%u,%u,%u (%s)\n", px[0], px[1], px[2], px[3],
           px[0] == 0 && px[1] == 255 && px[2] == 0 ? "ok" : "WRONG");

    // Fill rate: 8 blended full-screen quads per frame.
    long frames = 0;
    double t0 = now();
    while (now() - t0 < secs) {
        glClear(GL_COLOR_BUFFER_BIT);
        for (int i = 0; i < 8; i++) {
            glUniform1f(ut, (float)(frames * 8 + i));
            glUniform2f(uo, (float)(i & 1), (float)(i >> 1 & 1));
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        glReadPixels(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);   // one sync per frame
        frames++;
    }
    double dt = now() - t0;
    printf("fill: %.1f frames/s of 8 blended 2560x1600 quads (%.2f Gpix/s)\n", frames / dt,
           frames * 8.0 * W * H / dt / 1e9);

    // Draw calls: 2000 tiny draws per frame.
    frames = 0;
    t0 = now();
    while (now() - t0 < secs) {
        for (int i = 0; i < 2000; i++) {
            glUniform2f(uo, (float)(i % 50), (float)(i / 50));
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        glReadPixels(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
        frames++;
    }
    dt = now() - t0;
    printf("draws: %.0f draw calls/s\n", frames * 2000.0 / dt);
    printf("glGetError 0x%x\n", glGetError());
    eglTerminate(d);
    return 0;
}
