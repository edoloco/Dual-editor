package cl.dualeditor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * El compositor: dibuja con OpenGL lo que se ve en un instante del proyecto. Las pistas se pintan de abajo hacia
 * arriba (la de arriba tapa); cada clip con su posición, tamaño, giro, opacidad, color (brillo, contraste,
 * saturación, blanco y negro, sepia), fundidos y transición de entrada. Lo usan la vista previa y la exportación
 * (cada una con su propio contexto, en su propio hilo).
 */
final class Comp {
    private final Context ctx;
    private int progOes, prog2d;
    private final FloatBuffer vb = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] ident = new float[16];
    private final HashMap<String, VReader> readers = new HashMap<>();
    /** Medios que fallaron y cuándo (se reintenta a los 3 s: a veces el decodificador estaba ocupado). */
    private final HashMap<String, Long> broken = new HashMap<>();
    /** Texturas de imágenes y textos: {textura, ancho, alto}. */
    private final LinkedHashMap<String, int[]> texs = new LinkedHashMap<>(16, 0.75f, true);
    private int[] white;

    Comp(Context c) {
        ctx = c.getApplicationContext();
        Matrix.setIdentityM(ident, 0);
        String vs = "attribute vec2 aPos; attribute vec2 aTex; uniform mat4 uTexM; varying vec2 vT; varying vec2 vQ;"
                + "void main(){ vT = (uTexM * vec4(aTex, 0.0, 1.0)).xy; vQ = aTex; gl_Position = vec4(aPos, 0.0, 1.0); }";
        // uFx: 3 negativo, 4 desenfoque, 5 pixelado, 6 viñeta, 7 póster, 11 antiguo (viñeta suave)
        // uMask.x: 1 círculo, 2 persianas, 3 reloj; uMask.y = avance (0..1); uVp = área del video en la pantalla
        String body = "uniform mat3 uCM; uniform vec3 uOff; uniform float uA; uniform float uPre; uniform float uFx;"
                + " uniform vec2 uTexel; uniform vec4 uMask; uniform vec4 uVp; varying vec2 vT; varying vec2 vQ;"
                + "void main(){"
                + " if (uMask.x > 0.5) { vec2 p = (gl_FragCoord.xy - uVp.xy) / uVp.zw; float pr = uMask.y;"
                + "  if (uMask.x < 1.5) { float asp = uVp.z / uVp.w; vec2 d = (p - 0.5) * vec2(asp, 1.0);"
                + "   if (length(d) > pr * length(vec2(asp * 0.5, 0.5))) discard; }"
                + "  else if (uMask.x < 2.5) { if (fract(p.y * 8.0) > pr) discard; }"
                + "  else { float a = atan(p.x - 0.5, p.y - 0.5) / 6.28318 + 0.5; if (a > pr) discard; } }"
                + " vec2 t = vT;"
                + " if (uFx > 4.5 && uFx < 5.5) { vec2 g = uTexel * 14.0; t = (floor(t / g) + 0.5) * g; }"
                + " vec4 c;"
                + " if (uFx > 3.5 && uFx < 4.5) { c = vec4(0.0);"
                + "  for (int i = -2; i <= 2; i++) for (int j = -2; j <= 2; j++) c += texture2D(s, t + vec2(float(i), float(j)) * uTexel * 2.5);"
                + "  c = c / 25.0; } else c = texture2D(s, t);"
                + " vec3 rgb = c.rgb; if (uPre > 0.5 && c.a > 0.0) rgb = rgb / c.a;"
                + " rgb = clamp(uCM * rgb + uOff, 0.0, 1.0);"
                + " if (uFx > 2.5 && uFx < 3.5) rgb = 1.0 - rgb;"
                + " if (uFx > 6.5 && uFx < 7.5) rgb = floor(rgb * 4.0 + 0.5) / 4.0;"
                + " if ((uFx > 5.5 && uFx < 6.5) || uFx > 10.5) { vec2 q = vQ - 0.5; rgb *= 1.0 - smoothstep(uFx > 10.5 ? 0.45 : 0.3, 0.75, length(q)); }"
                + " float a = c.a * uA; gl_FragColor = vec4(rgb * a, a); }";
        progOes = program(vs, "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES s;" + body);
        prog2d = program(vs, "precision mediump float; uniform sampler2D s;" + body);
        // una textura blanca de 1 px: para el fundido a blanco
        Bitmap w = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        w.eraseColor(0xFFFFFFFF);
        white = upload(w);
        w.recycle();
    }

    // ---------------------------------------------------------------- dibujar un instante
    private int W, H, vx, vy, vw, vh;
    private long budget;
    private boolean loose;

    /**
     * Dibuja el instante t (ms) del proyecto en el área (vx, vy, vw, vh) de la superficie actual (en píxeles de
     * OpenGL: y desde abajo). budgetMs: cuánto puede esperar a cada video.
     */
    void draw(Proj p, long t, int vx, int vy, int vw, int vh, long budgetMs) { draw(p, t, vx, vy, vw, vh, budgetMs, false); }

    /** loose: vale mostrar un cuadro cercano si el exacto tarda (al arrastrar la aguja). */
    void draw(Proj p, long t, int vx, int vy, int vw, int vh, long budgetMs, boolean loose) {
        this.loose = loose;
        W = p.w; H = p.h;
        this.vx = vx; this.vy = vy; this.vw = vw; this.vh = vh;
        budget = budgetMs;
        GLES20.glViewport(vx, vy, vw, vh);
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        GLES20.glScissor(vx, vy, vw, vh);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        long now = System.currentTimeMillis();
        for (int ti = p.tracks.size() - 1; ti >= 0; ti--) {
            Proj.Track tr = p.tracks.get(ti);
            if (tr.audio() || tr.hide) continue;
            for (Proj.Clip c : tr.clips) {
                if (t < c.at || t >= c.end()) continue;
                drawClip(p, ti, c, t);
            }
        }
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        // suelta los lectores que no se usan hace rato (cada decodificador ocupa memoria del teléfono)
        Iterator<Map.Entry<String, VReader>> it = readers.entrySet().iterator();
        while (it.hasNext()) {
            VReader r = it.next().getValue();
            if (now - r.lastUse > 3000 || (readers.size() > 6 && now - r.lastUse > 200)) { r.release(); it.remove(); }
        }
    }

    /** Cómo se dibuja un clip en este instante (lo cambian la transición y el movimiento). */
    private static final class Look {
        float alpha = 1, scale = 1, offX, offY, maskPr;
        int[] scis;   // recorte rectangular (barridos) en píxeles de OpenGL, o null
        int mask;     // 1 círculo, 2 persianas, 3 reloj
    }

    /** Nombres de las transiciones (el número es Proj.Clip.tr). */
    static final String[] TRANSITIONS = {"Ninguna", "Disolver", "Barrido →", "Deslizar ←", "Zoom",
            "Fundido a negro", "Fundido a blanco", "Barrido ←", "Barrido ↓", "Barrido ↑", "Deslizar →",
            "Deslizar ↓", "Deslizar ↑", "Empujar", "Abrir desde el centro", "Círculo", "Persianas", "Reloj"};

    /** Nombres de los efectos (el número es Proj.Clip.fx). */
    static final String[] EFFECTS = {"Normal", "Blanco y negro", "Sepia", "Negativo", "Desenfoque", "Pixelado",
            "Viñeta", "Póster", "Espejo", "Tonos fríos", "Tonos cálidos", "Antiguo"};

    /** Movimiento de cámara (Proj.Clip.kb). */
    static final String[] MOTIONS = {"Sin movimiento", "Acercar lento", "Alejar lento", "Recorrer →", "Recorrer ←"};

    private void drawClip(Proj p, int ti, Proj.Clip c, long t) {
        long local = t - c.at;
        Look me = new Look();
        me.alpha = c.o;
        if (c.fi > 0 && local < c.fi) me.alpha *= local / (float) c.fi;
        if (c.fo > 0 && c.end() - t < c.fo) me.alpha *= (c.end() - t) / (float) c.fo;
        float whiteA = 0;
        if (c.tr > 0 && local < c.td) {
            float pr = local / (float) c.td;
            Proj.Clip prev = p.before(ti, c);
            Look pv = new Look();
            pv.alpha = prev == null ? 0 : prev.o;
            switch (c.tr) {
                case 1: me.alpha *= pr; break;                                                  // disolver
                case 2: me.scis = new int[]{vx, vy, Math.round(vw * pr), vh}; break;            // barrido →
                case 3: me.offX = (1 - pr) * W; break;                                          // deslizar desde la derecha
                case 4: me.scale = 0.3f + 0.7f * pr; me.alpha *= pr; break;                     // zoom
                case 5: pv.alpha *= Math.max(0, 1 - 2 * pr); me.alpha *= Math.max(0, 2 * pr - 1); break; // a negro
                case 6: if (pr < 0.5f) me.alpha = 0; else pv.alpha = 0; whiteA = 1 - Math.abs(2 * pr - 1); break;
                case 7: { int w = Math.round(vw * pr); me.scis = new int[]{vx + vw - w, vy, w, vh}; break; }
                case 8: { int h = Math.round(vh * pr); me.scis = new int[]{vx, vy + vh - h, vw, h}; break; }
                case 9: me.scis = new int[]{vx, vy, vw, Math.round(vh * pr)}; break;
                case 10: me.offX = -(1 - pr) * W; break;
                case 11: me.offY = -(1 - pr) * H; break;
                case 12: me.offY = (1 - pr) * H; break;
                case 13: me.offX = (1 - pr) * W; pv.offX = -pr * W; break;                     // empujar
                case 14: { int w = Math.round(vw * pr); me.scis = new int[]{vx + (vw - w) / 2, vy, w, vh}; break; }
                case 15: me.mask = 1; me.maskPr = pr; break;
                case 16: me.mask = 2; me.maskPr = pr; break;
                case 17: me.mask = 3; me.maskPr = pr; break;
            }
            if (prev != null && pv.alpha > 0.001f) content(p, prev, t, pv, "~"); // el anterior sigue un poco más
        }
        if (me.alpha > 0.001f) content(p, c, t, me, "");
        if (whiteA > 0.001f) { // fundido a blanco: una capa blanca encima
            Look w = new Look();
            w.alpha = whiteA;
            solid(w);
        }
    }

    /** Dibuja el contenido de un clip (video, imagen o texto). */
    private void content(Proj p, Proj.Clip c, long t, Look lk, String key) {
        Proj.Media m = p.media(c.m);
        float sw, sh, fit;
        int tex;
        boolean oes = false;
        float[] tm = ident;
        // movimiento de cámara a lo largo del clip (como Ken Burns)
        float kb = c.len <= 0 ? 0 : Math.max(0, Math.min(1, (t - c.at) / (float) c.len));
        float mScale = 1, mOff = 0;
        switch (c.kb) {
            case 1: mScale = 1f + 0.25f * kb; break;
            case 2: mScale = 1.25f - 0.25f * kb; break;
            case 3: mScale = 1.2f; mOff = (0.5f - kb) * 0.16f * W; break;
            case 4: mScale = 1.2f; mOff = (kb - 0.5f) * 0.16f * W; break;
        }
        if (m == null) { // texto
            if (c.tx.isEmpty()) return;
            int[] tt = textTex(c);
            if (tt == null) return;
            tex = tt[0]; sw = tt[1]; sh = tt[2];
            fit = c.s;
        } else if (m.isImage()) {
            int[] tt = m.gif ? gifTex(m, c.in + (t - c.at)) : imageTex(m);
            if (tt == null) return;
            tex = tt[0]; sw = tt[1]; sh = tt[2];
            fit = Math.min(W / sw, H / sh) * c.s;
        } else if (m.isVideo()) {
            VReader r = reader(c.id + key, m);
            if (r == null) return;
            long us = (c.in + (t - c.at)) * 1000L;
            if (!r.frameAt(us, budget, loose)) return;
            tex = r.tex; oes = true; tm = r.texM;
            sw = Math.max(1, m.w); sh = Math.max(1, m.h);
            fit = Math.min(W / sw, H / sh) * c.s;
        } else return;
        fit *= lk.scale * mScale;
        float qw = sw * fit, qh = sh * fit;
        float cx = c.x * W + lk.offX + mOff, cy = c.y * H + lk.offY;
        // con movimiento, lo que sale del cuadro original del clip se recorta (la cámara se acerca, no crece)
        int[] scis = lk.scis;
        if (c.kb > 0 && scis == null) {
            float bw = sw * fit / mScale, bh = sh * fit / mScale;
            float x0 = (c.x * W + lk.offX - bw / 2) / W, y0 = (c.y * H + lk.offY - bh / 2) / H;
            int sx0 = vx + Math.round(x0 * vw), sy0 = vy + Math.round((1 - y0 - bh / H) * vh);
            scis = new int[]{Math.max(vx, sx0), Math.max(vy, sy0), Math.round(bw / W * vw), Math.round(bh / H * vh)};
        }
        quad(cx, cy, qw, qh, c.r, oes, c.fx == 8);
        float[] cm = new float[9], off = new float[3];
        colorMatrix(c, cm, off);
        draw(oes, tex, tm, cm, off, lk.alpha, c.fx, 1f / sw, 1f / sh, scis, lk.mask, lk.maskPr);
    }

    /** Una capa de color blanco sobre todo el video (fundido a blanco). */
    private void solid(Look lk) {
        quad(W / 2f, H / 2f, W, H, 0, false, false);
        float[] cm = {1, 0, 0, 0, 1, 0, 0, 0, 1}, off = {0, 0, 0};
        draw(false, white[0], ident, cm, off, lk.alpha, 0, 1, 1, null, 0, 0);
    }

    private void draw(boolean oes, int tex, float[] tm, float[] cm, float[] off, float alpha, int fx, float tx, float ty,
                      int[] scis, int mask, float maskPr) {
        if (scis != null) GLES20.glScissor(scis[0], scis[1], Math.max(0, scis[2]), Math.max(0, scis[3]));
        int prog = oes ? progOes : prog2d;
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(oes ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "s"), 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexM"), 1, false, tm, 0);
        GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(prog, "uCM"), 1, false, cm, 0);
        GLES20.glUniform3fv(GLES20.glGetUniformLocation(prog, "uOff"), 1, off, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uA"), alpha);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uPre"), oes ? 0f : 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uFx"), fx);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uTexel"), tx, ty);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uMask"), mask, maskPr, 0, 0);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(prog, "uVp"), vx, vy, vw, vh);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos"), aTex = GLES20.glGetAttribLocation(prog, "aTex");
        vb.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vb);
        GLES20.glEnableVertexAttribArray(aPos);
        vb.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vb);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        if (scis != null) GLES20.glScissor(vx, vy, vw, vh);
    }

    /** Las 4 esquinas (arriba-izq, arriba-der, abajo-izq, abajo-der) en coordenadas de OpenGL, con su textura. */
    private void quad(float cx, float cy, float qw, float qh, float rotDeg, boolean oes, boolean mirror) {
        double a = Math.toRadians(rotDeg);
        float cos = (float) Math.cos(a), sin = (float) Math.sin(a);
        float[][] corners = {{-qw / 2, -qh / 2}, {qw / 2, -qh / 2}, {-qw / 2, qh / 2}, {qw / 2, qh / 2}};
        // en la superficie de video la fila de arriba es v = 1; en un Bitmap, v = 0
        float[][] uv = oes ? new float[][]{{0, 1}, {1, 1}, {0, 0}, {1, 0}} : new float[][]{{0, 0}, {1, 0}, {0, 1}, {1, 1}};
        vb.position(0);
        for (int i = 0; i < 4; i++) {
            float x = cx + corners[i][0] * cos - corners[i][1] * sin;
            float y = cy + corners[i][0] * sin + corners[i][1] * cos;
            float u = mirror ? 1 - uv[i][0] : uv[i][0];
            vb.put(x / W * 2f - 1f).put(1f - y / H * 2f).put(u).put(uv[i][1]);
        }
        vb.position(0);
    }

    /** Matriz de color (en columnas, como la pide OpenGL) y desplazamiento. */
    static void colorMatrix(Proj.Clip c, float[] cm, float[] off) {
        float s = c.fx == 1 ? 0f : c.fx == 11 ? c.sa * 0.55f : c.sa;
        float lr = 0.2126f, lg = 0.7152f, lb = 0.0722f;
        float[][] S = {
                {lr * (1 - s) + s, lg * (1 - s), lb * (1 - s)},
                {lr * (1 - s), lg * (1 - s) + s, lb * (1 - s)},
                {lr * (1 - s), lg * (1 - s), lb * (1 - s) + s}};
        if (c.fx == 2 || c.fx == 11) { // sepia (entera, o suave en "antiguo")
            float[][] sp = {{0.393f, 0.769f, 0.189f}, {0.349f, 0.686f, 0.168f}, {0.272f, 0.534f, 0.131f}};
            float[][] r = new float[3][3];
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) for (int k = 0; k < 3; k++) r[i][j] += sp[i][k] * S[k][j];
            if (c.fx == 11) for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) r[i][j] = 0.5f * r[i][j] + 0.5f * S[i][j];
            S = r;
        }
        float k = c.ct;
        for (int col = 0; col < 3; col++) for (int row = 0; row < 3; row++) cm[col * 3 + row] = S[row][col] * k;
        float o = 0.5f * (1 - k) + 0.5f * c.br;
        off[0] = o; off[1] = o; off[2] = o;
        if (c.fx == 9) { off[0] -= 0.06f; off[2] += 0.08f; }                   // fríos
        if (c.fx == 10) { off[0] += 0.08f; off[1] += 0.02f; off[2] -= 0.07f; } // cálidos
        if (c.fx == 11) { off[0] += 0.03f; off[2] -= 0.03f; }
    }

    // ---------------------------------------------------------------- lectores de video
    private VReader reader(String key, Proj.Media m) {
        VReader r = readers.get(key);
        if (r != null) return r;
        if (failed(m.id)) return null;
        try {
            r = new VReader(ctx, Uri.parse(m.uri));
            readers.put(key, r);
            return r;
        } catch (Exception e) {
            broken.put(m.id, System.currentTimeMillis()); // ocupado, borrado o ilegible
            return null;
        }
    }

    // ---------------------------------------------------------------- imágenes y textos
    private int[] imageTex(Proj.Media m) {
        String k = "i" + m.id;
        int[] t = texs.get(k);
        if (t != null) return t;
        if (failed(m.id)) return null;
        Bitmap b = Media.loadImage(ctx, Uri.parse(m.uri), Math.min(2048, Math.max(W, H)));
        if (b == null) { broken.put(m.id, System.currentTimeMillis()); return null; }
        t = upload(b);
        b.recycle();
        put(k, t);
        return t;
    }

    // ---- GIF animados: un Movie por medio, su cuadro se dibuja a un Bitmap y se sube a una textura fija
    private final HashMap<String, android.graphics.Movie> movies = new HashMap<>();
    private final HashMap<String, Bitmap> gifBmp = new HashMap<>();
    private final HashMap<String, int[]> gifTexs = new HashMap<>();
    private final HashMap<String, Integer> gifLast = new HashMap<>();
    private final java.util.HashSet<String> noGif = new java.util.HashSet<>();

    /** Textura con el cuadro del GIF en ese instante del clip (se repite en bucle). */
    @SuppressWarnings("deprecation")
    private int[] gifTex(Proj.Media m, long ms) {
        if (noGif.contains(m.id)) return imageTex(m);
        android.graphics.Movie mv = movies.get(m.id);
        if (mv == null) {
            if (failed(m.id)) return null;
            mv = Media.movie(ctx, Uri.parse(m.uri));
            if (mv == null || mv.width() <= 0 || mv.height() <= 0) {
                noGif.add(m.id);
                return imageTex(m); // si no se puede animar, al menos la imagen quieta
            }
            movies.put(m.id, mv);
        }
        int dur = Math.max(1, mv.duration());
        int ft = (int) (Math.max(0, ms) % dur);
        Bitmap b = gifBmp.get(m.id);
        if (b == null) {
            b = Bitmap.createBitmap(mv.width(), mv.height(), Bitmap.Config.ARGB_8888);
            gifBmp.put(m.id, b);
        }
        int[] t = gifTexs.get(m.id);
        Integer last = gifLast.get(m.id);
        if (t != null && last != null && last == ft) return t;
        b.eraseColor(0);
        mv.setTime(ft);
        mv.draw(new Canvas(b), 0, 0);
        if (t == null) { t = upload(b); gifTexs.put(m.id, t); }
        else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, b);
        }
        gifLast.put(m.id, ft);
        return t;
    }

    private int[] textTex(Proj.Clip c) {
        String k = "t" + c.tx.hashCode() + "|" + c.tx.length() + "|" + c.ts + "|" + c.tc + "|" + c.tb + "|" + H;
        int[] t = texs.get(k);
        if (t != null) return t;
        Bitmap b = textBitmap(c, H);
        if (b == null) return null;
        t = upload(b);
        b.recycle();
        put(k, t);
        return t;
    }

    /** El texto en un Bitmap a su tamaño real en el video (alto del video H). */
    static Bitmap textBitmap(Proj.Clip c, int H) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(Math.max(8, c.ts * H));
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setColor(c.tc);
        String[] lines = c.tx.split("\n");
        Paint.FontMetrics fm = p.getFontMetrics();
        float lh = fm.descent - fm.ascent;
        float w = 0;
        for (String l : lines) w = Math.max(w, p.measureText(l));
        float pad = p.getTextSize() * (c.tb ? 0.45f : 0.2f);
        int bw = (int) Math.ceil(w + pad * 2), bh = (int) Math.ceil(lh * lines.length + pad * 2);
        if (bw < 2 || bh < 2 || bw > 8192 || bh > 8192) return null;
        Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        if (c.tb) {
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(0x99000000);
            cv.drawRoundRect(new RectF(0, 0, bw, bh), pad * 0.6f, pad * 0.6f, bg);
        } else p.setShadowLayer(Math.max(2, p.getTextSize() * 0.08f), 0, p.getTextSize() * 0.04f, 0xCC000000);
        p.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < lines.length; i++) cv.drawText(lines[i], bw / 2f, pad - fm.ascent + i * lh, p);
        return b;
    }

    private static int[] upload(Bitmap b) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
        return new int[]{t[0], b.getWidth(), b.getHeight()};
    }

    private void put(String k, int[] t) {
        texs.put(k, t);
        if (texs.size() > 40) {
            Iterator<Map.Entry<String, int[]>> it = texs.entrySet().iterator();
            Map.Entry<String, int[]> e = it.next();
            GLES20.glDeleteTextures(1, new int[]{e.getValue()[0]}, 0);
            it.remove();
        }
    }

    private boolean failed(String id) {
        Long t = broken.get(id);
        return t != null && System.currentTimeMillis() - t < 3000;
    }

    /** El proyecto cambió de archivos: vuelve a intentar los que fallaron. */
    void forgetBroken() { broken.clear(); }

    void release() {
        for (VReader r : readers.values()) r.release();
        readers.clear();
        ArrayList<int[]> all = new ArrayList<>(texs.values());
        for (int[] t : all) GLES20.glDeleteTextures(1, new int[]{t[0]}, 0);
        texs.clear();
        if (white != null) GLES20.glDeleteTextures(1, new int[]{white[0]}, 0);
        for (int[] t : gifTexs.values()) GLES20.glDeleteTextures(1, new int[]{t[0]}, 0);
        for (Bitmap b : gifBmp.values()) b.recycle();
        gifTexs.clear(); gifBmp.clear(); movies.clear();
        GLES20.glDeleteProgram(progOes);
        GLES20.glDeleteProgram(prog2d);
    }

    private static int program(String vs, String fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(p);
        return p;
    }

    private static int shader(int type, String src) {
        int sh = GLES20.glCreateShader(type);
        GLES20.glShaderSource(sh, src);
        GLES20.glCompileShader(sh);
        return sh;
    }
}
