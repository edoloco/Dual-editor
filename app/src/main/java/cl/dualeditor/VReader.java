package cl.dualeditor;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * Lee un video cuadro a cuadro hacia una textura de OpenGL (GL_TEXTURE_EXTERNAL_OES): MediaExtractor +
 * MediaCodec que entrega en una SurfaceTexture. frameAt(us) deja en la textura el cuadro que se ve en ese
 * instante del archivo: avanza decodificando (y saltando cuadros que ya pasaron) o, si hay que ir atrás o muy
 * adelante, busca el cuadro clave anterior y decodifica desde ahí. Debe usarse en el hilo que tiene el contexto
 * de OpenGL (el mismo que lo creó).
 */
final class VReader {
    private static HandlerThread frames;

    private static synchronized Handler frameHandler() {
        if (frames == null) { frames = new HandlerThread("de-cuadros"); frames.start(); }
        return new Handler(frames.getLooper());
    }

    final int tex;
    final float[] texM = new float[16];
    private final MediaExtractor ex;
    private final MediaCodec dec;
    private final SurfaceTexture st;
    private final Surface surf;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final Object lock = new Object();
    private boolean avail, inEos, outEos, seeked;
    private int held = -1, cand = -1;
    private long heldPts, candPts;
    /** Instante (us) del cuadro que hay en la textura; -1 si todavía no hay. */
    long lastPts = -1;
    private long frameUs = 33_333;
    long lastUse;

    VReader(Context c, Uri u) throws Exception {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        tex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        st = new SurfaceTexture(tex);
        st.setOnFrameAvailableListener(s -> { synchronized (lock) { avail = true; lock.notifyAll(); } }, frameHandler());
        surf = new Surface(st);
        ex = new MediaExtractor();
        MediaCodec d = null;
        try {
            ex.setDataSource(c, u, null);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat m = ex.getTrackFormat(i);
                String mime = m.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) { track = i; fmt = m; break; }
            }
            if (track < 0) throw new Exception("sin video");
            ex.selectTrack(track);
            if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                try { frameUs = 1_000_000L / Math.max(1, fmt.getInteger(MediaFormat.KEY_FRAME_RATE)); } catch (Exception ignored) { }
            }
            d = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            d.configure(fmt, surf, null, 0); // con superficie, el decodificador aplica el giro del video
            d.start();
        } catch (Exception e) {
            if (d != null) d.release();
            ex.release();
            surf.release();
            st.release();
            GLES20.glDeleteTextures(1, t, 0);
            throw e;
        }
        dec = d;
    }

    /**
     * Deja en la textura el cuadro del instante us (del archivo). budgetMs: cuánto puede tardar como máximo
     * (en la reproducción poco; al exportar o con pausa, lo necesario para que sea exacto).
     * Devuelve true si hay un cuadro en la textura.
     */
    boolean frameAt(long us, long budgetMs, boolean loose) {
        lastUse = System.currentTimeMillis();
        long tol = frameUs / 2;
        boolean back = lastPts >= 0 && us < lastPts - tol;
        boolean far = lastPts >= 0 && us > lastPts + 2_000_000 && (held < 0 || heldPts < us - 2_000_000);
        if (lastPts < 0 && held < 0 && cand < 0 && !inEos) seek(us, loose);
        else if (back || far) seek(us, loose);
        long until = System.currentTimeMillis() + budgetMs;
        try {
            while (System.currentTimeMillis() < until) {
                if (held < 0 && !outEos) { pump(); continue; }
                // al arrastrar: recién buscado y el primer cuadro (el clave) ya salió: se muestra ese
                if (loose && seeked && held >= 0 && cand < 0 && heldPts > us + tol) {
                    cand = held; candPts = heldPts; held = -1;
                    break;
                }
                if (held >= 0 && heldPts <= us + tol) {
                    if (cand >= 0) dec.releaseOutputBuffer(cand, false); // ya pasó: no se muestra
                    cand = held; candPts = heldPts; held = -1;
                    continue;
                }
                break; // lo que viene es futuro (o se acabó el video)
            }
            if (cand >= 0) {
                synchronized (lock) { avail = false; }
                dec.releaseOutputBuffer(cand, true);
                cand = -1;
                synchronized (lock) {
                    long w = System.currentTimeMillis() + 500;
                    while (!avail && System.currentTimeMillis() < w) lock.wait(50);
                    if (avail) { st.updateTexImage(); st.getTransformMatrix(texM); lastPts = candPts; seeked = false; }
                }
            }
        } catch (Exception e) {
            // el decodificador se trabó: se vuelve a buscar la próxima vez
            try { seekRaw(us, false); } catch (Exception ignored) { }
        }
        return lastPts >= 0;
    }

    private void seek(long us, boolean closest) {
        try { seekRaw(us, closest); } catch (Exception ignored) { }
    }

    /** closest: al cuadro clave más cercano (puede quedar un poco después): rápido al arrastrar. */
    private void seekRaw(long us, boolean closest) {
        ex.seekTo(Math.max(0, us), closest ? MediaExtractor.SEEK_TO_CLOSEST_SYNC : MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        seeked = true;
        dec.flush(); // los búferes retenidos dejan de valer
        held = -1; cand = -1;
        inEos = false; outEos = false;
    }

    /** Mete datos al decodificador y saca un cuadro si hay. */
    private void pump() {
        while (!inEos) {
            int ib = dec.dequeueInputBuffer(0);
            if (ib < 0) break;
            ByteBuffer b = dec.getInputBuffer(ib);
            int n = b == null ? -1 : ex.readSampleData(b, 0);
            if (n < 0) { dec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
            else { dec.queueInputBuffer(ib, 0, n, ex.getSampleTime(), 0); ex.advance(); }
        }
        int ob = dec.dequeueOutputBuffer(info, 4000);
        if (ob < 0) return;
        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        if (info.size <= 0 && eos) { dec.releaseOutputBuffer(ob, false); outEos = true; return; }
        held = ob;
        heldPts = info.presentationTimeUs;
        if (eos) outEos = true;
    }

    void release() {
        try { dec.stop(); } catch (Exception ignored) { }
        try { dec.release(); } catch (Exception ignored) { }
        try { ex.release(); } catch (Exception ignored) { }
        surf.release();
        st.release();
        GLES20.glDeleteTextures(1, new int[]{tex}, 0);
    }
}
