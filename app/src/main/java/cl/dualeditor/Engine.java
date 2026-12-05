package cl.dualeditor;

import android.content.Context;
import android.opengl.EGLSurface;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Surface;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * La vista previa: un hilo con OpenGL que dibuja el proyecto en el visor (una TextureView). En pausa muestra el
 * cuadro exacto del cabezal; al reproducir sigue al sonido (lo que ya sonó) y, si no hay sonido, al reloj.
 * Trabaja con una copia del proyecto (setProject) para no tocar el de la pantalla desde otro hilo.
 */
final class Engine {
    interface Listener { void onTime(long ms, boolean playing); }

    private final Context ctx;
    private final Listener listener;
    private final HandlerThread th = new HandlerThread("de-vista-previa");
    private final Handler h;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Egl egl;
    private Comp comp;
    private EGLSurface win;
    private int sw, sh;
    private volatile Proj proj = new Proj();

    private long showMs;
    private boolean showPending, showFast;
    private volatile boolean playing;
    private long playFrom, playNs, lastTick;
    private final Audio.Player player = new Audio.Player();

    Engine(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
        th.start();
        h = new Handler(th.getLooper());
        h.post(() -> {
            try { egl = new Egl(false); } catch (Exception e) { egl = null; }
        });
    }

    boolean isPlaying() { return playing; }

    // ---------------------------------------------------------------- superficie del visor
    void setSurface(final Surface s, final int w, final int hh) {
        h.post(() -> {
            if (egl == null) return;
            if (win != null) egl.destroy(win);
            win = egl.window(s);
            sw = w; sh = hh;
            if (!playing) render(showMs, 1500, false);
        });
    }

    void resize(final int w, final int hh) {
        h.post(() -> { sw = w; sh = hh; if (!playing) render(showMs, 1500, false); });
    }

    /** El visor se va: hay que soltar la superficie antes de que desaparezca. */
    void clearSurface() {
        final CountDownLatch done = new CountDownLatch(1);
        h.post(() -> {
            if (egl != null && win != null) egl.destroy(win);
            win = null;
            done.countDown();
        });
        try { done.await(800, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
    }

    // ---------------------------------------------------------------- qué mostrar
    void setProject(Proj p) {
        proj = p;
        h.post(() -> { if (comp != null) comp.forgetBroken(); });
        if (!playing) show(showMs);
    }

    void show(long ms) { show(ms, false); }

    /**
     * Muestra el cuadro de ese instante (si llegan muchos pedidos seguidos, solo el último).
     * fast (se está arrastrando la aguja): avanza hacia el cuadro exacto lo que alcance en 0,2 s y, cuando la
     * aguja se queda quieta, termina en el cuadro exacto de la aguja.
     */
    void show(long ms, boolean fast) {
        synchronized (this) {
            showMs = ms;
            showFast = fast;
            if (showPending) return;
            showPending = true;
        }
        h.post(() -> {
            long t;
            boolean f;
            synchronized (Engine.this) { showPending = false; t = showMs; f = showFast; }
            if (playing) return;
            h.removeCallbacks(exact);
            // arrastrando: decodifica hacia el cuadro exacto lo que alcance (nunca muestra uno de más adelante);
            // al quedarse quieta la aguja, termina de llegar al cuadro exacto
            render(t, f ? 200 : 2500, false);
            if (f) h.postDelayed(exact, 150);
        });
    }

    private final Runnable exact = () -> { if (!playing) render(showMs, 2500, false); };

    void play(final long from, final Audio.Plan plan) {
        h.post(() -> {
            playing = true;
            playFrom = from;
            playNs = System.nanoTime();
            player.start(plan, from);
            lastTick = 0;
            h.removeCallbacks(frame);
            h.post(frame);
        });
    }

    void stop() {
        playing = false;
        h.post(() -> {
            h.removeCallbacks(frame);
            player.stop();
        });
    }

    private long clock() {
        long a = player.positionMs();
        return a >= 0 ? a : playFrom + (System.nanoTime() - playNs) / 1_000_000L;
    }

    private final Runnable frame = new Runnable() {
        @Override public void run() {
            if (!playing) return;
            long len = proj.length();
            long t = clock();
            if (t >= len) {
                playing = false;
                player.stop();
                showMs = len;
                render(len, 1500, false);
                final long fl = len;
                main.post(() -> listener.onTime(fl, false));
                return;
            }
            showMs = t;
            render(t, 120, false);
            long now = System.currentTimeMillis();
            if (now - lastTick > 40) {
                lastTick = now;
                final long ft = t;
                main.post(() -> { if (playing) listener.onTime(ft, true); });
            }
            h.postDelayed(this, 4);
        }
    };

    // ---------------------------------------------------------------- dibujar
    private void render(long t, long budget, boolean loose) {
        if (egl == null || win == null || sw <= 0 || sh <= 0) return;
        Proj p = proj;
        egl.current(win);
        if (comp == null) { // se crea con la pantalla ya activa (hay teléfonos sin superficie de reserva)
            try { comp = new Comp(ctx); } catch (Exception e) { return; }
        }
        // el video con sus proporciones, centrado (franjas negras alrededor)
        float k = Math.min(sw / (float) p.w, sh / (float) p.h);
        int vw = Math.max(1, Math.round(p.w * k)), vh = Math.max(1, Math.round(p.h * k));
        int vx = (sw - vw) / 2, vy = (sh - vh) / 2;
        android.opengl.GLES20.glDisable(android.opengl.GLES20.GL_SCISSOR_TEST);
        android.opengl.GLES20.glViewport(0, 0, sw, sh);
        android.opengl.GLES20.glClearColor(0.07f, 0.08f, 0.09f, 1);
        android.opengl.GLES20.glClear(android.opengl.GLES20.GL_COLOR_BUFFER_BIT);
        try { comp.draw(p, t, vx, vy, vw, vh, budget, loose); } catch (Exception ignored) { }
        egl.swap(win);
    }

    void release() {
        playing = false;
        h.post(() -> {
            player.stop();
            if (comp != null) { if (win != null) egl.current(win); comp.release(); }
            if (egl != null) { if (win != null) egl.destroy(win); egl.release(); }
            comp = null; egl = null; win = null;
            th.quitSafely();
        });
    }
}
