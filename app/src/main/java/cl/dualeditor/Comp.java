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

    Comp(Context c) {
        ctx = c.getApplicationContext();
        Matrix.setIdentityM(ident, 0);
        String vs = "attribute vec2 aPos; attribute vec2 aTex; uniform mat4 uTexM; varying vec2 vT;"
                + "void main(){ vT = (uTexM * vec4(aTex, 0.0, 1.0)).xy; gl_Position = vec4(aPos, 0.0, 1.0); }";
        String body = "uniform mat3 uCM; uniform vec3 uOff; uniform float uA; uniform float uPre; varying vec2 vT;"
                + "void main(){ vec4 c = texture2D(s, vT); vec3 rgb = c.rgb;"
                + " if (uPre > 0.5 && c.a > 0.0) rgb = rgb / c.a;"
                + " rgb = clamp(uCM * rgb + uOff, 0.0, 1.0); float a = c.a * uA; gl_FragColor = vec4(rgb * a, a); }";
        progOes = program(vs, "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES s;" + body);
        prog2d = program(vs, "precision mediump float; uniform sampler2D s;" + body);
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

    private void drawClip(Proj p, int ti, Proj.Clip c, long t) {
        long local = t - c.at;
        float alpha = c.o, scale = 1f, offX = 0f, wipe = -1f;
        if (c.fi > 0 && local < c.fi) alpha *= local / (float) c.fi;
        if (c.fo > 0 && c.end() - t < c.fo) alpha *= (c.end() - t) / (float) c.fo;
        if (c.tr > 0 && local < c.td) {
            float pr = local / (float) c.td;
            Proj.Clip prev = p.before(ti, c);
            if (prev != null) content(p, prev, t, prev.o, 1f, 0f, -1f, "~"); // el anterior sigue un poco más
            switch (c.tr) {
                case 1: alpha *= pr; break;                         // disolver
                case 2: wipe = pr; break;                           // barrido
                case 3: offX = (1 - pr) * W; break;                 // deslizar
                case 4: scale = 0.3f + 0.7f * pr; alpha *= pr; break; // zoom
            }
        }
        if (alpha <= 0.001f) return;
        content(p, c, t, alpha, scale, offX, wipe, "");
    }

    /** Dibuja el contenido de un clip (video, imagen o texto). */
    private void content(Proj p, Proj.Clip c, long t, float alpha, float scaleMul, float offX, float wipe, String key) {
        Proj.Media m = p.media(c.m);
        float sw, sh, fit;
        int tex;
        boolean oes = false;
        float[] tm = ident;
        if (m == null) { // texto
            if (c.tx.isEmpty()) return;
            int[] tt = textTex(c);
            if (tt == null) return;
            tex = tt[0]; sw = tt[1]; sh = tt[2];
            fit = c.s * scaleMul;
        } else if (m.isImage()) {
            int[] tt = imageTex(m);
            if (tt == null) return;
            tex = tt[0]; sw = tt[1]; sh = tt[2];
            fit = Math.min(W / sw, H / sh) * c.s * scaleMul;
        } else if (m.isVideo()) {
            VReader r = reader(c.id + key, m);
            if (r == null) return;
            long us = (c.in + (t - c.at)) * 1000L;
            if (!r.frameAt(us, budget, loose)) return;
            tex = r.tex; oes = true; tm = r.texM;
            sw = Math.max(1, m.w); sh = Math.max(1, m.h);
            fit = Math.min(W / sw, H / sh) * c.s * scaleMul;
        } else return;
        float qw = sw * fit, qh = sh * fit;
        float cx = c.x * W + offX, cy = c.y * H;
        quad(cx, cy, qw, qh, c.r, oes);
        if (wipe >= 0) GLES20.glScissor(vx, vy, Math.round(vw * wipe), vh);
        int prog = oes ? progOes : prog2d;
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(oes ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D, tex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "s"), 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexM"), 1, false, tm, 0);
        float[] cm = new float[9], off = new float[3];
        colorMatrix(c, cm, off);
        GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(prog, "uCM"), 1, false, cm, 0);
        GLES20.glUniform3fv(GLES20.glGetUniformLocation(prog, "uOff"), 1, off, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uA"), alpha);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uPre"), oes ? 0f : 1f);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos"), aTex = GLES20.glGetAttribLocation(prog, "aTex");
        vb.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vb);
        GLES20.glEnableVertexAttribArray(aPos);
        vb.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vb);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        if (wipe >= 0) GLES20.glScissor(vx, vy, vw, vh);
    }

    /** Las 4 esquinas (arriba-izq, arriba-der, abajo-izq, abajo-der) en coordenadas de OpenGL, con su textura. */
    private void quad(float cx, float cy, float qw, float qh, float rotDeg, boolean oes) {
        double a = Math.toRadians(rotDeg);
        float cos = (float) Math.cos(a), sin = (float) Math.sin(a);
        float[][] corners = {{-qw / 2, -qh / 2}, {qw / 2, -qh / 2}, {-qw / 2, qh / 2}, {qw / 2, qh / 2}};
        // en la superficie de video la fila de arriba es v = 1; en un Bitmap, v = 0
        float[][] uv = oes ? new float[][]{{0, 1}, {1, 1}, {0, 0}, {1, 0}} : new float[][]{{0, 0}, {1, 0}, {0, 1}, {1, 1}};
        vb.position(0);
        for (int i = 0; i < 4; i++) {
            float x = cx + corners[i][0] * cos - corners[i][1] * sin;
            float y = cy + corners[i][0] * sin + corners[i][1] * cos;
            vb.put(x / W * 2f - 1f).put(1f - y / H * 2f).put(uv[i][0]).put(uv[i][1]);
        }
        vb.position(0);
    }

    /** Matriz de color (en columnas, como la pide OpenGL) y desplazamiento. */
    static void colorMatrix(Proj.Clip c, float[] cm, float[] off) {
        float s = c.fx == 1 ? 0f : c.sa;
        float lr = 0.2126f, lg = 0.7152f, lb = 0.0722f;
        float[][] S = {
                {lr * (1 - s) + s, lg * (1 - s), lb * (1 - s)},
                {lr * (1 - s), lg * (1 - s) + s, lb * (1 - s)},
                {lr * (1 - s), lg * (1 - s), lb * (1 - s) + s}};
        if (c.fx == 2) { // sepia sobre lo ya ajustado
            float[][] sp = {{0.393f, 0.769f, 0.189f}, {0.349f, 0.686f, 0.168f}, {0.272f, 0.534f, 0.131f}};
            float[][] r = new float[3][3];
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) for (int k = 0; k < 3; k++) r[i][j] += sp[i][k] * S[k][j];
            S = r;
        }
        float k = c.ct;
        for (int col = 0; col < 3; col++) for (int row = 0; row < 3; row++) cm[col * 3 + row] = S[row][col] * k;
        float o = 0.5f * (1 - k) + 0.5f * c.br;
        off[0] = o; off[1] = o; off[2] = o;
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
