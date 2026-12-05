package cl.dualeditor;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.opengl.EGLSurface;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/**
 * Exporta el proyecto a MP4: cada cuadro lo dibuja el compositor (OpenGL) directo en la superficie del
 * codificador H.264 con su tiempo exacto (i / fps), y el sonido es la mezcla de todos los clips en AAC.
 * Corre en su propio hilo con una copia del proyecto. Queda en Películas › DUAL Editor.
 */
final class Export {
    private Export() { }

    interface Listener {
        void progress(int done, int total);
        void finished(Uri uri, String error);
    }

    static volatile boolean cancel;

    static void start(final Context c, final Proj p, final Listener l) {
        cancel = false;
        new Thread(() -> {
            File tmp = new File(c.getCacheDir(), "exportar.mp4");
            try {
                if (p.length() <= 0) throw new Exception("la línea de tiempo está vacía");
                Audio.Plan plan = Audio.plan(c, p, true);
                encode(c, p, plan, tmp, l);
                if (cancel) throw new Exception("Cancelado");
                Uri u = publish(c, tmp, p.name);
                l.finished(u, null);
            } catch (Exception e) {
                l.finished(null, e.getMessage() != null ? e.getMessage() : "error al codificar");
            } catch (OutOfMemoryError e) {
                l.finished(null, "falta memoria");
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }, "de-exportar").start();
    }

    private static final class Sample { byte[] data; long pts; int flags; }

    private static void encode(Context c, Proj p, Audio.Plan plan, File out, Listener l) throws Exception {
        // tamaño par y como mucho 1920 por lado (los codificadores lo piden así)
        float sc = Math.min(1f, 1920f / Math.max(p.w, p.h));
        int W = Math.max(16, Math.round(p.w * sc / 2) * 2), H = Math.max(16, Math.round(p.h * sc / 2) * 2);
        int fps = p.fps;
        long durMs = p.length();
        int frames = (int) Math.max(1, durMs * fps / 1000);

        ArrayList<Sample> audio = new ArrayList<>();
        MediaFormat audioFmt = plan.isEmpty() ? null : encodeAudio(plan, durMs * 1000L, audio);

        MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H);
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        vf.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(2_000_000, (int) Math.min(20_000_000L, W * (long) H * fps / 8)));
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        enc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface surface = enc.createInputSurface();
        enc.start();
        MediaMuxer mux = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int[] tracks = {-1, -1};
        long[] last = {-1};
        boolean[] started = {false};
        Egl egl = null;
        EGLSurface win = null;
        Comp comp = null;
        try {
            egl = new Egl(true);
            win = egl.window(surface);
            if (win == null) throw new Exception("OpenGL sin superficie para el video");
            egl.current(win);
            comp = new Comp(c);
            // el proyecto se dibuja a su tamaño (p.w × p.h) y OpenGL lo escala al del video (W × H)
            for (int i = 0; i < frames && !cancel; i++) {
                long t = i * 1000L / fps;
                comp.draw(p, t, 0, 0, W, H, 4000);
                egl.time(win, i * 1_000_000_000L / fps);
                egl.swap(win);
                drain(enc, mux, tracks, started, audioFmt, audio, last, false);
                if (l != null && (i % 5 == 0 || i == frames - 1)) l.progress(i + 1, frames);
            }
            enc.signalEndOfInputStream();
            drain(enc, mux, tracks, started, audioFmt, audio, last, true);
        } finally {
            if (comp != null) comp.release();
            if (egl != null) { if (win != null) egl.destroy(win); egl.release(); }
            try { enc.stop(); } catch (Exception ignored) { }
            enc.release();
            surface.release();
            try { if (started[0]) mux.stop(); } catch (Exception ignored) { }
            mux.release();
        }
        if (!started[0]) throw new Exception("El codificador de video no entregó nada");
    }

    private static void drain(MediaCodec enc, MediaMuxer mux, int[] tracks, boolean[] started, MediaFormat audioFmt,
                              ArrayList<Sample> audio, long[] last, boolean end) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long until = System.currentTimeMillis() + (end ? 5000 : 0);
        while (true) {
            int ob = enc.dequeueOutputBuffer(info, end ? 10000 : 0);
            if (ob == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!end || System.currentTimeMillis() > until) return;
                continue;
            }
            if (ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                tracks[0] = mux.addTrack(enc.getOutputFormat());
                if (audioFmt != null) tracks[1] = mux.addTrack(audioFmt);
                mux.start();
                started[0] = true;
                if (tracks[1] >= 0) {
                    MediaCodec.BufferInfo ai = new MediaCodec.BufferInfo();
                    for (Sample s : audio) {
                        ai.set(0, s.data.length, s.pts, s.flags);
                        mux.writeSampleData(tracks[1], ByteBuffer.wrap(s.data), ai);
                    }
                }
                continue;
            }
            if (ob < 0) continue;
            ByteBuffer buf = enc.getOutputBuffer(ob);
            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            if (buf != null && info.size > 0 && !config && started[0] && info.presentationTimeUs > last[0]) {
                buf.position(info.offset);
                buf.limit(info.offset + info.size);
                mux.writeSampleData(tracks[0], buf, info);
                last[0] = info.presentationTimeUs;
            }
            enc.releaseOutputBuffer(ob, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
        }
    }

    private static MediaFormat encodeAudio(Audio.Plan plan, long durUs, ArrayList<Sample> out) throws Exception {
        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, Audio.RATE, 2);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        enc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        enc.start();
        long total = durUs * Audio.RATE / 1_000_000L;
        long pos = 0;
        short[] buf = new short[2048 * 2];
        MediaFormat fmt = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false;
        try {
            while (true) {
                if (!inDone) {
                    int ib = enc.dequeueInputBuffer(10000);
                    if (ib >= 0) {
                        ByteBuffer in = enc.getInputBuffer(ib);
                        long pts = pos * 1_000_000L / Audio.RATE;
                        if (pos >= total || in == null) {
                            enc.queueInputBuffer(ib, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            int n = (int) Math.min(Math.min(2048, total - pos), in.capacity() / 4);
                            Audio.mix(plan, pos, buf, n);
                            in.clear();
                            in.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buf, 0, n * 2);
                            enc.queueInputBuffer(ib, 0, n * 4, pts, 0);
                            pos += n;
                        }
                    }
                }
                int ob = enc.dequeueOutputBuffer(info, 10000);
                if (ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) fmt = enc.getOutputFormat();
                else if (ob >= 0) {
                    ByteBuffer b = enc.getOutputBuffer(ob);
                    if (b != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        Sample s = new Sample();
                        s.data = new byte[info.size];
                        b.position(info.offset);
                        b.get(s.data);
                        s.pts = info.presentationTimeUs;
                        s.flags = info.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                        out.add(s);
                    }
                    enc.releaseOutputBuffer(ob, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
                if (cancel) break;
            }
        } finally {
            try { enc.stop(); } catch (Exception ignored) { }
            enc.release();
        }
        return fmt;
    }

    private static Uri publish(Context c, File tmp, String name) throws Exception {
        String file = (name == null || name.trim().isEmpty() ? "video" : name.trim()).replaceAll("[\\\\/:*?\"<>|]", "_") + ".mp4";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, file);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            v.put("relative_path", Environment.DIRECTORY_MOVIES + "/DUAL Editor");
            v.put("is_pending", 1);
            Uri u = c.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new Exception("No se pudo crear el video en Películas");
            try (InputStream in = new FileInputStream(tmp); OutputStream o = c.getContentResolver().openOutputStream(u)) {
                if (o == null) throw new Exception("No se pudo escribir el video");
                copy(in, o);
            }
            v.clear();
            v.put("is_pending", 0);
            c.getContentResolver().update(u, v, null, null);
            return u;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "DUAL Editor");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File f = new File(dir, file);
        try (InputStream in = new FileInputStream(tmp); OutputStream o = new java.io.FileOutputStream(f)) { copy(in, o); }
        MediaScannerConnection.scanFile(c, new String[]{f.getPath()}, new String[]{"video/mp4"}, null);
        return Uri.fromFile(f);
    }

    private static void copy(InputStream in, OutputStream o) throws Exception {
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
    }
}
