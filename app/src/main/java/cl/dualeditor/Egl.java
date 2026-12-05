package cl.dualeditor;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;

/** Contexto de OpenGL ES 2 para dibujar en una superficie (la vista previa o la del codificador de video). */
final class Egl {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    final EGLDisplay dpy;
    final EGLContext ctx;
    final EGLConfig cfg;
    private final EGLSurface pbuf;

    /** recordable: para la superficie del codificador (exportar). La vista previa no lo pide: más teléfonos la aceptan. */
    Egl(boolean recordable) throws Exception {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw new Exception("No se pudo iniciar OpenGL");
        int[] attr = recordable
                ? new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}
                : new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE};
        EGLConfig[] cf = new EGLConfig[1];
        int[] n = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attr, 0, cf, 0, 1, n, 0) || n[0] < 1) {
            int[] a2 /* lo mínimo */ = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
            if (!EGL14.eglChooseConfig(dpy, a2, 0, cf, 0, 1, n, 0) || n[0] < 1)
                throw new Exception("OpenGL sin configuración para video");
        }
        cfg = cf[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) throw new Exception("OpenGL sin contexto");
        // una superficie chiquita para tener el contexto activo aunque no haya pantalla (texturas, lectores)
        EGLSurface pb = null;
        try { pb = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0); }
        catch (Exception ignored) { }
        pbuf = pb == EGL14.EGL_NO_SURFACE ? null : pb;
        idle();
    }

    EGLSurface window(Object surface) {
        EGLSurface s = EGL14.eglCreateWindowSurface(dpy, cfg, surface, new int[]{EGL14.EGL_NONE}, 0);
        return s == null || s == EGL14.EGL_NO_SURFACE ? null : s;
    }

    void current(EGLSurface s) { EGL14.eglMakeCurrent(dpy, s, s, ctx); }

    /** Deja el contexto activo sin pantalla. */
    void idle() {
        if (pbuf != null) EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx);
        else EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, ctx);
    }

    void swap(EGLSurface s) { EGL14.eglSwapBuffers(dpy, s); }

    void time(EGLSurface s, long nanos) { EGLExt.eglPresentationTimeANDROID(dpy, s, nanos); }

    void destroy(EGLSurface s) {
        if (s == null) return;
        idle();
        EGL14.eglDestroySurface(dpy, s);
    }

    void release() {
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (pbuf != null) EGL14.eglDestroySurface(dpy, pbuf);
        EGL14.eglDestroyContext(dpy, ctx);
        EGL14.eglReleaseThread(); // sin eglTerminate: la vista previa y la exportación comparten la pantalla de EGL
    }
}
