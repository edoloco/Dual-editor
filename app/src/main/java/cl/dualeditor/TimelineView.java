package cl.dualeditor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

/**
 * La línea de tiempo (la mesa de edición): pistas con sus clips (miniaturas del video, forma de onda del sonido,
 * textos), regla y cabezal rojo. Tocar un clip lo elige; arrastrarlo lo mueve (también a otra pista del mismo
 * tipo) con imán a los bordes y al cabezal; las manillas del clip elegido lo recortan; mantenerlo abre su menú.
 * Arrastrar en la regla mueve el cabezal; en lo vacío se desliza la vista; con dos dedos, zoom.
 */
final class TimelineView extends View {

    interface Host {
        Proj proj();
        long playhead();
        void seek(long ms, boolean scrub);
        String selected();
        void select(String id);
        void request(JSONObject op);
        void clipMenu(String id);
        void trackMenu(int i);
        boolean snapOn();
    }

    private Host host; // no final: lo usa longPress (definido como campo)
    private final float d;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), tp = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Rect src = new Rect(), dst = new Rect();

    /** píxeles por segundo (zoom) y desplazamiento. */
    private float pps, sx, sy;
    private final int HDR, RULER;

    TimelineView(Context c, Host h) {
        super(c);
        host = h;
        d = c.getResources().getDisplayMetrics().density;
        pps = 90 * d;
        HDR = Math.round(86 * d);
        RULER = Math.round(26 * d);
        tp.setTextSize(11 * d);
        tp.setColor(0xFFFFFFFF);
    }

    private float rowH(Proj.Track t) { return (t.video() ? 60 : t.text() ? 38 : 48) * d; }

    private float x(long ms) { return HDR + ms * pps / 1000f - sx; }

    private long ms(float x) { return Math.max(0, (long) ((x - HDR + sx) * 1000f / pps)); }

    private float rowTop(int i) {
        Proj p = host.proj();
        float y = RULER - sy;
        for (int k = 0; k < i && k < p.tracks.size(); k++) y += rowH(p.tracks.get(k));
        return y;
    }

    private int rowAt(float y) {
        Proj p = host.proj();
        float top = RULER - sy;
        for (int i = 0; i < p.tracks.size(); i++) {
            float h = rowH(p.tracks.get(i));
            if (y >= top && y < top + h) return i;
            top += h;
        }
        return -1;
    }

    private float contentH() {
        float h = 0;
        for (Proj.Track t : host.proj().tracks) h += rowH(t);
        return h;
    }

    /**
     * Ajuste automático: la línea de tiempo ocupa todo el ancho con el video entero, igual que la barra de avance
     * del principal (así la aguja y la barra quedan en la misma posición). Se apaga al hacer zoom a mano y vuelve
     * con ⤢.
     */
    private boolean autoFit = true;
    private long fitLen = -1;
    private int fitW = -1;

    /** Zoom para ver todo el video (y deja encendido el ajuste automático). */
    void fitAll() {
        autoFit = true;
        fitLen = -1;
        fit();
        invalidate();
    }

    private void fit() {
        long len = Math.max(500, host.proj().length());
        float w = Math.max(100, getWidth() - HDR - 12 * d);
        pps = Math.max(0.05f * d, w * 1000f / len);
        sx = 0;
        fitLen = host.proj().length();
        fitW = getWidth();
    }

    void zoom(float k) {
        autoFit = false;
        long center = ms(HDR + (getWidth() - HDR) / 2f);
        pps = Math.max(0.05f * d, Math.min(2000 * d, pps * k));
        sx = Math.max(0, center * pps / 1000f - (getWidth() - HDR) / 2f);
        invalidate();
    }

    /** Que la aguja no se salga de la vista (al reproducir o cuando la mueve el otro teléfono). */
    void follow() {
        float px = x(host.playhead());
        // mientras se arrastra en esta misma línea de tiempo no se mueve la vista bajo el dedo
        if (!autoFit && mode == NONE && getWidth() > 0 && (px > getWidth() - 30 * d || px < HDR)) {
            sx = Math.max(0, host.playhead() * pps / 1000f - (getWidth() - HDR) * 0.2f);
        }
        invalidate();
    }

    // ---------------------------------------------------------------- dibujar
    @Override protected void onDraw(Canvas c) {
        Proj pr = host.proj();
        if (autoFit && mode == NONE && (pr.length() != fitLen || getWidth() != fitW)) fit();
        int W = getWidth(), H = getHeight();
        c.drawColor(0xFF23272B);
        String sel = host.selected();
        // filas
        float y = RULER - sy;
        for (int i = 0; i < pr.tracks.size(); i++) {
            Proj.Track t = pr.tracks.get(i);
            float h = rowH(t);
            p.setStyle(Paint.Style.FILL);
            p.setColor(i % 2 == 0 ? 0xFF2B3035 : 0xFF30363C);
            c.drawRect(HDR, y, W, y + h, p);
            p.setColor(0xFF1B1E21);
            c.drawRect(HDR, y + h - d, W, y + h, p);
            for (Proj.Clip k : t.clips) {
                if (dragId != null && k.id.equals(dragId)) continue;
                drawClip(c, pr, t, k, x(k.at), y, x(k.end()), h, k.id.equals(sel), t.hide || (t.audio() && t.mute));
            }
            y += h;
        }
        // lo que se está arrastrando o recortando
        if (dragId != null) {
            Proj.Clip k = pr.clip(dragId);
            if (k != null && dragTrack >= 0 && dragTrack < pr.tracks.size()) {
                Proj.Track t = pr.tracks.get(dragTrack);
                float ty = rowTop(dragTrack);
                Proj.Clip g = k.copy(k.id);
                g.at = dAt; g.in = dIn; g.len = dLen;
                drawClip(c, pr, t, g, x(g.at), ty, x(g.end()), rowH(t), true, false);
                if (!pr.free(dragTrack, dAt, dLen, k.id)) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(0x66E53935);
                    c.drawRect(x(g.at), ty + 2 * d, x(g.end()), ty + rowH(t) - 2 * d, p);
                }
            }
        }
        if (snapX >= 0) {
            p.setColor(0xFFFFEB3B);
            p.setStrokeWidth(1.5f * d);
            c.drawLine(snapX, RULER, snapX, H, p);
        }
        drawRuler(c, W);
        // cabezal
        float ph = x(host.playhead());
        if (ph >= HDR - 1) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFE53935);
            c.drawRect(ph - d, 0, ph + d, H, p);
            Path tri = new Path();
            tri.moveTo(ph - 7 * d, 0); tri.lineTo(ph + 7 * d, 0); tri.lineTo(ph, 10 * d); tri.close();
            c.drawPath(tri, p);
        }
        drawHeaders(c, pr);
    }

    private void drawRuler(Canvas c, int W) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF1B1E21);
        c.drawRect(0, 0, W, RULER, p);
        // paso de las marcas según el zoom
        long[] steps = {100, 250, 500, 1000, 2000, 5000, 10000, 15000, 30000, 60000, 120000, 300000, 600000};
        long step = steps[steps.length - 1];
        for (long s : steps) if (s * pps / 1000f >= 60 * d) { step = s; break; }
        long t0 = ms(HDR) / step * step;
        tp.setColor(0xFFB0BEC5);
        tp.setTextSize(10 * d);
        p.setColor(0xFF78909C);
        p.setStrokeWidth(d);
        for (long t = t0; ; t += step) {
            float px = x(t);
            if (px > W) break;
            if (px < HDR) continue;
            c.drawLine(px, RULER * 0.45f, px, RULER, p);
            float half = x(t + step / 2);
            c.drawLine(half, RULER * 0.75f, half, RULER, p);
            c.drawText(step < 1000 ? Media.time(t) : Media.time(t).replaceAll("\\.\\d$", ""), px + 3 * d, RULER * 0.55f, tp);
        }
    }

    private void drawHeaders(Canvas c, Proj pr) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF1B1E21);
        c.drawRect(0, 0, HDR, getHeight(), p);
        tp.setTextSize(11 * d);
        tp.setTypeface(Typeface.DEFAULT_BOLD);
        float y = RULER - sy;
        for (int i = 0; i < pr.tracks.size(); i++) {
            Proj.Track t = pr.tracks.get(i);
            float h = rowH(t);
            if (y + h > RULER) {
                int col = t.video() ? Ui.BLUE : t.text() ? 0xFF8E44AD : Ui.GREEN;
                p.setColor(col);
                c.drawRect(0, Math.max(RULER, y), 4 * d, y + h - d, p);
                tp.setColor(0xFFFFFFFF);
                c.save();
                c.clipRect(0, RULER, HDR, getHeight());
                c.drawText(ellipsize(t.name, HDR - 12 * d), 9 * d, y + 16 * d, tp);
                // botones: ojo (ver/ocultar) y parlante (sonido)
                tp.setTextSize(15 * d);
                tp.setTypeface(Typeface.DEFAULT);
                float by = y + h - 9 * d;
                if (!t.audio()) { tp.setColor(t.hide ? 0x66FFFFFF : 0xFFFFFFFF); c.drawText(t.hide ? "◌" : "◉", 9 * d, by, tp); }
                if (!t.text()) { tp.setColor(t.mute ? 0xFFE57373 : 0xFFFFFFFF); c.drawText(t.mute ? "🔇" : "🔊", 40 * d, by, tp); }
                tp.setTextSize(11 * d);
                tp.setTypeface(Typeface.DEFAULT_BOLD);
                c.restore();
                p.setColor(0xFF2B3035);
                c.drawRect(0, y + h - d, HDR, y + h, p);
            }
            y += h;
        }
        tp.setTypeface(Typeface.DEFAULT);
    }

    private String ellipsize(String s, float w) {
        if (tp.measureText(s) <= w) return s;
        while (s.length() > 1 && tp.measureText(s + "…") > w) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    private void drawClip(Canvas c, Proj pr, Proj.Track t, Proj.Clip k, float x0, float y0, float x1, float h,
                          boolean sel, boolean dim) {
        if (x1 < HDR || x0 > getWidth()) return;
        float top = y0 + 3 * d, bot = y0 + h - 3 * d;
        r.set(x0, top, Math.max(x0 + 2 * d, x1), bot);
        Proj.Media m = pr.media(k.m);
        int base = m == null ? 0xFF8E44AD : m.isAudio() ? 0xFF2FA866 : m.isImage() ? 0xFFF57C1F : 0xFF2F7BE0;
        p.setStyle(Paint.Style.FILL);
        p.setColor(base);
        float rad = 5 * d;
        c.save();
        c.clipRect(HDR, 0, getWidth(), getHeight());
        c.drawRoundRect(r, rad, rad, p);
        c.save();
        c.clipRect(r);
        if (m != null && (m.isVideo() || m.isImage())) drawThumbs(c, m, k, r);
        if (m != null && m.au) drawWave(c, m, k, r, m.isAudio() ? r.top + 3 * d : r.bottom - 14 * d, r.bottom - 2 * d);
        // nombre
        String name = m == null ? (k.tx.isEmpty() ? "Texto" : k.tx.replace('\n', ' ')) : m.name;
        tp.setTextSize(11 * d);
        tp.setTypeface(Typeface.DEFAULT_BOLD);
        float tw = Math.min(tp.measureText(name) + 8 * d, r.width());
        p.setColor(0x88000000);
        c.drawRect(r.left, r.top, r.left + tw, r.top + 15 * d, p);
        tp.setColor(0xFFFFFFFF);
        c.drawText(name, r.left + 4 * d, r.top + 11.5f * d, tp);
        tp.setTypeface(Typeface.DEFAULT);
        // fundidos y transición
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f * d);
        p.setColor(0xDDFFFFFF);
        if (k.fi > 0) c.drawLine(r.left, r.bottom, r.left + k.fi * pps / 1000f, r.top, p);
        if (k.fo > 0) c.drawLine(r.right - k.fo * pps / 1000f, r.top, r.right, r.bottom, p);
        if (k.tr > 0) {
            float tw2 = k.td * pps / 1000f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x55FFFFFF);
            c.drawRect(r.left, r.top, r.left + tw2, r.bottom, p);
            p.setColor(0xFFFFFFFF);
            Path bow = new Path();
            float cx = r.left + Math.min(tw2, r.width()) / 2, cy = (r.top + r.bottom) / 2, s = 6 * d;
            bow.moveTo(cx - s, cy - s); bow.lineTo(cx + s, cy + s); bow.lineTo(cx + s, cy - s); bow.lineTo(cx - s, cy + s); bow.close();
            c.drawPath(bow, p);
        }
        if (k.fx > 0 || k.kb > 0) { // insignia de efecto
            tp.setTextSize(10 * d);
            tp.setTypeface(Typeface.DEFAULT_BOLD);
            float bw = tp.measureText("fx") + 6 * d;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF2FA866);
            c.drawRoundRect(new RectF(r.right - bw - 3 * d, r.top + 2 * d, r.right - 3 * d, r.top + 15 * d), 4 * d, 4 * d, p);
            tp.setColor(0xFFFFFFFF);
            c.drawText("fx", r.right - bw, r.top + 12 * d, tp);
            tp.setTypeface(Typeface.DEFAULT);
        }
        if (dim) { p.setStyle(Paint.Style.FILL); p.setColor(0x88000000); c.drawRect(r, p); }
        c.restore();
        // borde y manillas si está elegido
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth((sel ? 3 : 1) * d);
        p.setColor(sel ? Ui.ORANGE : 0x66000000);
        c.drawRoundRect(r, rad, rad, p);
        if (sel) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFFFFFFF);
            float hw = 5 * d, hh = Math.min(h * 0.5f, 26 * d), cy = (r.top + r.bottom) / 2;
            c.drawRoundRect(new RectF(r.left - hw / 2, cy - hh / 2, r.left + hw / 2, cy + hh / 2), hw, hw, p);
            c.drawRoundRect(new RectF(r.right - hw / 2, cy - hh / 2, r.right + hw / 2, cy + hh / 2), hw, hw, p);
        }
        c.restore();
    }

    private void drawThumbs(Canvas c, Proj.Media m, Proj.Clip k, RectF r) {
        Bitmap b = Media.thumb(getContext(), m.id);
        if (b == null || m.tn <= 0) return;
        int tw = b.getWidth() / m.tn, th = b.getHeight();
        float ih = r.height() - (m.au && m.isVideo() ? 14 * d : 0);
        float dw = tw * ih / th;
        if (dw < 4) return;
        float start = Math.max(r.left, HDR - dw);
        float firstTile = r.left + (float) Math.floor((start - r.left) / dw) * dw;
        for (float px = firstTile; px < r.right && px < getWidth(); px += dw) {
            int idx = 0;
            if (m.isVideo() && m.dur > 0) {
                long srcMs = k.in + (long) ((px - r.left) * 1000f / pps);
                idx = (int) Math.max(0, Math.min(m.tn - 1, srcMs * m.tn / m.dur));
            }
            src.set(idx * tw, 0, idx * tw + tw, th);
            dst.set(Math.round(px), Math.round(r.top), Math.round(px + dw), Math.round(r.top + ih));
            c.drawBitmap(b, src, dst, null);
        }
    }

    private void drawWave(Canvas c, Proj.Media m, Proj.Clip k, RectF r, float top, float bot) {
        byte[] pk = Media.peaks(getContext(), m.id);
        if (m.isVideo()) { p.setStyle(Paint.Style.FILL); p.setColor(0x99000000); c.drawRect(r.left, top, r.right, bot, p); }
        if (pk == null) return;
        p.setStyle(Paint.Style.FILL);
        p.setColor(m.isAudio() ? 0xEEFFFFFF : 0xCC9CCC65);
        float mid = (top + bot) / 2, half = (bot - top) / 2;
        float from = Math.max(r.left, HDR), to = Math.min(r.right, getWidth());
        float step = Math.max(1, 2 * d);
        for (float px = from; px < to; px += step) {
            long srcMs = k.in + (long) ((px - r.left) * 1000f / pps);
            int i = (int) (srcMs / Audio.PEAK_MS);
            if (i < 0 || i >= pk.length) continue;
            float a = (pk[i] & 0xFF) / 255f * half * Math.min(1.5f, k.v);
            c.drawRect(px, mid - a - 0.5f, px + step * 0.7f, mid + a + 0.5f, p);
        }
    }

    // ---------------------------------------------------------------- tocar
    private static final int NONE = 0, SCRUB = 1, SCROLL = 2, MOVE = 3, TRIM_L = 4, TRIM_R = 5, PINCH = 6,
            PEND_CLIP = 7, PEND_EMPTY = 8, HEADER = 9;
    private int mode;
    private float downX, downY, lastX, lastY;
    private String dragId;
    private int dragTrack, origTrack;
    private long oAt, oIn, oLen, dAt, dIn, dLen;
    private float snapX = -1;
    private float span0, pps0;
    private long focusMs;
    private final Runnable longPress = () -> {
        if (mode == PEND_CLIP && dragId != null) {
            String id = dragId;
            mode = NONE;
            dragId = null;
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            host.select(id);
            host.clipMenu(id);
        }
    };

    @Override public boolean onTouchEvent(MotionEvent e) {
        Proj pr = host.proj();
        float ex = e.getX(), ey = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = lastX = ex; downY = lastY = ey;
                dragId = null; snapX = -1;
                if (ex < HDR) { mode = ey > RULER ? HEADER : NONE; return true; }
                if (ey < RULER) { mode = SCRUB; host.seek(ms(ex), true); return true; }
                int row = rowAt(ey);
                Proj.Clip hit = row >= 0 ? clipAt(pr.tracks.get(row), ms(ex)) : null;
                String sel = host.selected();
                // manillas del elegido (con margen para el dedo)
                if (sel != null && row >= 0) {
                    Proj.Clip s = pr.clip(sel);
                    int sr = pr.trackOf(sel);
                    if (s != null && sr == row) {
                        float slop = 18 * d;
                        if (Math.abs(ex - x(s.at)) < slop) { startDrag(pr, s, row, TRIM_L); return true; }
                        if (Math.abs(ex - x(s.end())) < slop) { startDrag(pr, s, row, TRIM_R); return true; }
                    }
                }
                if (hit != null) {
                    startDrag(pr, hit, row, PEND_CLIP);
                    postDelayed(longPress, 520);
                } else mode = PEND_EMPTY;
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2) {
                    removeCallbacks(longPress);
                    dragId = null; snapX = -1;
                    mode = PINCH;
                    span0 = Math.max(10 * d, Math.abs(e.getX(0) - e.getX(1)));
                    pps0 = pps;
                    focusMs = ms((e.getX(0) + e.getX(1)) / 2);
                    lastX = (e.getX(0) + e.getX(1)) / 2;
                    lastY = (e.getY(0) + e.getY(1)) / 2;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                float slop = 8 * d;
                boolean moved = Math.abs(ex - downX) > slop || Math.abs(ey - downY) > slop;
                switch (mode) {
                    case SCRUB: host.seek(ms(ex), true); break;
                    case PEND_EMPTY: if (moved) mode = SCROLL; break;
                    case PEND_CLIP:
                        if (moved) { removeCallbacks(longPress); mode = MOVE; host.select(dragId); }
                        break;
                    case PINCH: {
                        if (e.getPointerCount() < 2) break;
                        float span = Math.max(10 * d, Math.abs(e.getX(0) - e.getX(1)));
                        float fx = (e.getX(0) + e.getX(1)) / 2, fy = (e.getY(0) + e.getY(1)) / 2;
                        autoFit = false;
                        pps = Math.max(0.05f * d, Math.min(2000 * d, pps0 * span / span0));
                        sx = Math.max(0, focusMs * pps / 1000f - (fx - HDR));
                        sy = clampY(sy - (fy - lastY));
                        lastY = fy;
                        invalidate();
                        return true;
                    }
                }
                if (mode == SCROLL) {
                    sx = Math.max(0, sx - (ex - lastX));
                    sy = clampY(sy - (ey - lastY));
                    invalidate();
                } else if (mode == MOVE) dragMove(pr, ex, ey);
                else if (mode == TRIM_L || mode == TRIM_R) dragTrim(pr, ex);
                lastX = ex; lastY = ey;
                return true;
            }
            case MotionEvent.ACTION_UP: {
                removeCallbacks(longPress);
                switch (mode) {
                    case PEND_CLIP: host.select(dragId); break;
                    case PEND_EMPTY: host.select(null); host.seek(ms(ex), false); break;
                    case SCRUB: host.seek(ms(ex), false); break;
                    case MOVE: dropMove(pr); break;
                    case TRIM_L: case TRIM_R: dropTrim(pr); break;
                    case HEADER: headerTap(pr, ex, ey); break;
                }
                mode = NONE; dragId = null; snapX = -1;
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                mode = NONE; dragId = null; snapX = -1;
                invalidate();
                return true;
        }
        return true;
    }

    private float clampY(float y) { return Math.max(0, Math.min(y, Math.max(0, contentH() - (getHeight() - RULER) + 20 * d))); }

    private Proj.Clip clipAt(Proj.Track t, long ms) {
        for (Proj.Clip c : t.clips) if (ms >= c.at && ms < c.end()) return c;
        return null;
    }

    private void startDrag(Proj pr, Proj.Clip c, int row, int m) {
        mode = m;
        dragId = c.id;
        dragTrack = origTrack = row;
        oAt = dAt = c.at; oIn = dIn = c.in; oLen = dLen = c.len;
        if (m == TRIM_L || m == TRIM_R) invalidate();
        if (m == PEND_CLIP) dragId = c.id;
    }

    /** Imán: el tiempo más cercano a t entre bordes de clips, el cabezal y el cero. */
    private long snap(Proj pr, long t, String except) {
        snapX = -1;
        if (!host.snapOn()) return t;
        long best = t, lim = (long) (10 * d * 1000f / pps);
        long bd = lim + 1;
        long[] fixed = {0, host.playhead()};
        for (long f : fixed) if (Math.abs(f - t) < bd) { bd = Math.abs(f - t); best = f; }
        for (Proj.Track tr : pr.tracks) for (Proj.Clip c : tr.clips) {
            if (c.id.equals(except)) continue;
            if (Math.abs(c.at - t) < bd) { bd = Math.abs(c.at - t); best = c.at; }
            if (Math.abs(c.end() - t) < bd) { bd = Math.abs(c.end() - t); best = c.end(); }
        }
        if (bd <= lim) { snapX = x(best); return best; }
        return t;
    }

    private void dragMove(Proj pr, float ex, float ey) {
        Proj.Clip c = pr.clip(dragId);
        if (c == null) return;
        long dms = (long) ((ex - downX) * 1000f / pps);
        long at = Math.max(0, oAt + dms);
        long s1 = snap(pr, at, c.id);
        float sx1 = snapX;
        long s2 = snap(pr, at + oLen, c.id) - oLen;
        float sx2 = snapX;
        if (s1 != at && (s2 == at || Math.abs(s1 - at) <= Math.abs(s2 - at))) { at = s1; snapX = sx1; }
        else if (s2 != at) { at = Math.max(0, s2); snapX = sx2; }
        else snapX = -1;
        dAt = at;
        // cambiar de pista (solo a una del mismo tipo)
        int row = rowAt(ey);
        if (row >= 0) {
            Proj.Track to = pr.tracks.get(row), from = pr.tracks.get(origTrack);
            if (to.k.equals(from.k)) dragTrack = row;
        }
        invalidate();
    }

    private void dragTrim(Proj pr, float ex) {
        Proj.Clip c = pr.clip(dragId);
        if (c == null) return;
        Proj.Media m = pr.media(c.m);
        boolean limited = m != null && !m.isImage() && m.dur > 0;
        long dms = (long) ((ex - downX) * 1000f / pps);
        if (mode == TRIM_L) {
            long at = snap(pr, Math.max(0, oAt + dms), c.id);
            long delta = at - oAt;
            if (limited && oIn + delta < 0) delta = -oIn;
            if (oLen - delta < 100) delta = oLen - 100;
            dAt = oAt + delta; dIn = Math.max(0, oIn + delta); dLen = oLen - delta;
        } else {
            long end = snap(pr, oAt + oLen + dms, c.id);
            long len = Math.max(100, end - oAt);
            if (limited) len = Math.min(len, m.dur - oIn);
            dLen = len;
        }
        invalidate();
    }

    private void dropMove(Proj pr) {
        Proj.Clip c = pr.clip(dragId);
        if (c == null) return;
        if (dAt == c.at && dragTrack == origTrack) return;
        if (!pr.free(dragTrack, dAt, c.len, c.id)) { Ui.toast(getContext(), "Ahí ya hay otro clip"); return; }
        JSONObject o = Proj.op("set", "id", c.id, "at", dAt);
        if (dragTrack != origTrack) try { o.put("tr", dragTrack); } catch (Exception ignored) { }
        host.request(o);
    }

    private void dropTrim(Proj pr) {
        Proj.Clip c = pr.clip(dragId);
        if (c == null) return;
        if (dAt == c.at && dIn == c.in && dLen == c.len) return;
        if (!pr.free(origTrack, dAt, dLen, c.id)) { Ui.toast(getContext(), "Se toparía con otro clip"); return; }
        host.request(Proj.op("set", "id", c.id, "at", dAt, "in", dIn, "len", dLen));
    }

    private void headerTap(Proj pr, float ex, float ey) {
        int row = rowAt(ey);
        if (row < 0) return;
        Proj.Track t = pr.tracks.get(row);
        float top = rowTop(row), h = rowH(t);
        if (ey > top + h - 26 * d) { // fila de botones
            if (ex < 34 * d && !t.audio()) { host.request(Proj.op("trackSet", "i", row, "hide", !t.hide)); return; }
            if (ex >= 34 * d && ex < 66 * d && !t.text()) { host.request(Proj.op("trackSet", "i", row, "mute", !t.mute)); return; }
        }
        host.trackMenu(row);
    }
}
