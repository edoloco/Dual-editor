package cl.dualeditor;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Sonido (como en DUAL Motion): el audio de cada medio (videos con sonido y archivos de audio) se decodifica una
 * vez a PCM 16 bits estéreo 44,1 kHz en files/pcm/ID.pcm y se lee con memoria mapeada (un video largo no llena la
 * memoria). Aquí también: picos para la forma de onda, mezcla de los clips con volumen y fundidos, reproducción
 * y el sonido al mover la aguja. Solo en el principal (o un solo teléfono): ahí están los archivos.
 */
final class Audio {
    private Audio() { }

    static final int RATE = 44100;
    /** Un valor de forma de onda cada 50 ms. */
    static final int PEAK_MS = 50;

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "pcm");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static File pcmFile(Context c, String id) { return new File(dir(c), id + ".pcm"); }

    static final class Pcm {
        private final java.nio.ShortBuffer b;
        final int length; // muestras (2 por instante)
        Pcm(java.nio.ShortBuffer b) { this.b = b; this.length = b.limit(); }
        short get(int i) { return b.get(i); }
        int frames() { return length / 2; }
    }

    private static final HashMap<String, Pcm> cache = new HashMap<>();
    private static final Object decoding = new Object();

    static synchronized Pcm cached(String id) { return cache.get(id); }

    /** PCM del medio; lo decodifica la primera vez (puede tardar: nunca desde la pantalla). */
    static Pcm pcm(Context c, Proj.Media m) {
        if (m == null || !m.au) return null;
        Pcm p = cached(m.id);
        if (p != null) return p;
        synchronized (decoding) {
            p = cached(m.id);
            if (p != null) return p;
            File pf = pcmFile(c, m.id);
            try {
                if (!pf.isFile() || pf.length() < 4) decodeTo(c, Uri.parse(m.uri), pf);
                p = map(pf);
            } catch (Throwable e) { return null; }
            if (p.length < 2) return null;
            Media.savePeaks(c, m.id, peaks(p));
            synchronized (Audio.class) { cache.put(m.id, p); }
        }
        return p;
    }

    private static Pcm map(File f) throws Exception {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
             java.nio.channels.FileChannel ch = raf.getChannel()) {
            long n = ch.size() & ~1L;
            java.nio.MappedByteBuffer mb = ch.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, n);
            return new Pcm(mb.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer());
        }
    }

    /** Carga en segundo plano el sonido de todos los medios del proyecto. */
    static void warm(final Context c, Proj p) {
        final ArrayList<Proj.Media> list = new ArrayList<>();
        for (Proj.Media m : p.media) if (m.au && cached(m.id) == null) list.add(m);
        if (list.isEmpty()) return;
        new Thread(() -> {
            for (Proj.Media m : list) if (pcm(c, m) != null) Media.changed();
        }, "de-sonidos").start();
    }

    /** Picos de 0 a 255, uno cada PEAK_MS. */
    static byte[] peaks(Pcm p) {
        int per = RATE * PEAK_MS / 1000;
        int frames = p.frames();
        byte[] out = new byte[frames / per + 1];
        int k = 0, max = 0;
        for (int i = 0; i < frames; i++) {
            int a = Math.max(Math.abs(p.get(i * 2)), Math.abs(p.get(i * 2 + 1)));
            if (a > max) max = a;
            if ((i + 1) % per == 0) { out[k++] = (byte) Math.min(255, max * 255 / 32767); max = 0; }
        }
        if (k < out.length) out[k] = (byte) Math.min(255, max * 255 / 32767);
        return out;
    }

    // ---------------------------------------------------------------- decodificar a estéreo 44,1 kHz
    static void decodeTo(Context c, Uri u, File pcmFile) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(c, u, null);
        int track = -1;
        MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat m = ex.getTrackFormat(i);
            String mime = m.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) { track = i; fmt = m; break; }
        }
        if (track < 0) { ex.release(); throw new Exception("sin audio"); }
        ex.selectTrack(track);
        int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        boolean isFloat = false;
        MediaCodec dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
        dec.configure(fmt, null, null, 0);
        dec.start();
        File tmp = new File(pcmFile.getPath() + ".tmp");
        Resampler rs = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false, outDone = false;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16)) {
            while (!outDone) {
                if (!inDone) {
                    int ib = dec.dequeueInputBuffer(5000);
                    if (ib >= 0) {
                        ByteBuffer buf = dec.getInputBuffer(ib);
                        int n = buf == null ? -1 : ex.readSampleData(buf, 0);
                        if (n < 0) { dec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
                        else { dec.queueInputBuffer(ib, 0, n, ex.getSampleTime(), 0); ex.advance(); }
                    }
                }
                int ob = dec.dequeueOutputBuffer(info, 5000);
                if (ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (of.containsKey("pcm-encoding")) isFloat = of.getInteger("pcm-encoding") == 4;
                } else if (ob >= 0) {
                    ByteBuffer buf = dec.getOutputBuffer(ob);
                    if (buf != null && info.size > 0) {
                        if (rs == null) rs = new Resampler(Math.max(1, ch), Math.max(1, rate), out);
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        ByteBuffer le = buf.slice().order(ByteOrder.nativeOrder());
                        if (isFloat) { while (le.remaining() >= 4) rs.add((short) Math.max(-32768, Math.min(32767, le.getFloat() * 32767f))); }
                        else { while (le.remaining() >= 2) rs.add(le.getShort()); }
                    }
                    dec.releaseOutputBuffer(ob, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }
            if (rs != null) rs.finish();
        } finally {
            try { dec.stop(); } catch (Exception ignored) { }
            dec.release();
            ex.release();
        }
        if (rs == null) { //noinspection ResultOfMethodCallIgnored
            tmp.delete(); throw new Exception("sin muestras"); }
        if (!tmp.renameTo(pcmFile)) throw new Exception("no se pudo guardar");
    }

    /** Cualquier cantidad de canales y frecuencia → estéreo 44,1 kHz, al disco sobre la marcha. */
    static final class Resampler {
        private final int ch;
        private final double step;
        private final OutputStream out;
        private final ByteBuffer bb = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
        private final short[] frame;
        private int got;
        private long inFrames, outFrames;
        private double pos;
        private float pl, pr;

        Resampler(int ch, int rate, OutputStream out) {
            this.ch = ch;
            this.step = rate / (double) RATE;
            this.out = out;
            this.frame = new short[ch];
        }

        void add(short v) throws java.io.IOException {
            frame[got++] = v;
            if (got < ch) return;
            got = 0;
            float l = frame[0], r = ch == 1 ? frame[0] : frame[1];
            if (inFrames > 0) {
                while (pos < inFrames) {
                    float t = (float) (pos - (inFrames - 1));
                    put(pl + (l - pl) * t, pr + (r - pr) * t);
                    pos = ++outFrames * step;
                }
            }
            pl = l; pr = r;
            inFrames++;
        }

        void finish() throws java.io.IOException {
            long total = (long) (inFrames / step);
            while (outFrames < total) { put(pl, pr); outFrames++; }
            out.write(bb.array(), 0, bb.position());
            bb.clear();
        }

        private void put(float l, float r) throws java.io.IOException {
            if (bb.remaining() < 4) { out.write(bb.array(), 0, bb.position()); bb.clear(); }
            bb.putShort((short) l);
            bb.putShort((short) r);
        }
    }

    // ---------------------------------------------------------------- mezcla
    /** Lo que suena: una entrada por clip con sonido (se arma en la pantalla; se mezcla en otro hilo). */
    static final class Plan {
        final ArrayList<Pcm> pcm = new ArrayList<>();
        /** inicio en la línea de tiempo, inicio en el medio, largo, fundido de entrada y de salida (muestras). */
        final ArrayList<long[]> pos = new ArrayList<>();
        final ArrayList<Float> vol = new ArrayList<>();
        boolean isEmpty() { return pcm.isEmpty(); }
    }

    static long smp(long ms) { return ms * RATE / 1000; }

    /** load = decodificar lo que falte (en otro hilo); si no, solo suena lo que ya está cargado. */
    static Plan plan(Context c, Proj p, boolean load) {
        Plan pl = new Plan();
        for (Proj.Track t : p.tracks) {
            if (t.mute || t.text()) continue;
            for (Proj.Clip k : t.clips) {
                Proj.Media m = p.media(k.m);
                if (m == null || !m.au || m.isImage() || k.v <= 0) continue;
                Pcm data = load ? pcm(c, m) : cached(m.id);
                if (data == null) continue;
                pl.pcm.add(data);
                pl.pos.add(new long[]{smp(k.at), smp(k.in), smp(k.len), smp(k.fi), smp(k.fo)});
                pl.vol.add(k.v * t.vol);
            }
        }
        return pl;
    }

    /** Mezcla "frames" instantes desde start (en muestras) en out (estéreo intercalado). */
    static void mix(Plan p, long start, short[] out, int frames) {
        int[] acc = new int[frames * 2];
        for (int k = 0; k < p.pcm.size(); k++) {
            Pcm src = p.pcm.get(k);
            long[] q = p.pos.get(k);
            float v = p.vol.get(k);
            long a = Math.max(start, q[0]), b = Math.min(start + frames, q[0] + q[2]);
            long end = q[0] + q[2];
            for (long t = a; t < b; t++) {
                long si = (q[1] + (t - q[0])) * 2;
                if (si + 1 >= src.length) break;
                float g = v;
                if (q[3] > 0 && t - q[0] < q[3]) g *= (t - q[0]) / (float) q[3];
                if (q[4] > 0 && end - t < q[4]) g *= (end - t) / (float) q[4];
                int o = (int) (t - start) * 2;
                acc[o] += (int) (src.get((int) si) * g);
                acc[o + 1] += (int) (src.get((int) si + 1) * g);
            }
        }
        for (int i = 0; i < frames * 2; i++) out[i] = (short) Math.max(-32768, Math.min(32767, acc[i]));
    }

    // ---------------------------------------------------------------- reproducción
    /** Reproduce la mezcla; la imagen se guía por lo que de verdad ya sonó (positionMs). */
    static final class Player {
        private volatile boolean run;
        private AudioTrack track;
        private Thread th;
        private long from;

        void start(final Plan p, long fromMs) {
            stop();
            if (p.isEmpty()) return;
            from = smp(fromMs);
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            try {
                track = new AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 8192) * 2, AudioTrack.MODE_STREAM);
                track.play();
            } catch (Exception e) { track = null; return; }
            run = true;
            final AudioTrack t = track;
            th = new Thread(() -> {
                short[] buf = new short[1024 * 2];
                long pos = from;
                while (run) {
                    mix(p, pos, buf, 1024);
                    if (t.write(buf, 0, 2048) < 0) break;
                    pos += 1024;
                }
            }, "de-audio");
            th.start();
        }

        boolean active() { return run && track != null; }

        /** Lo que ya sonó, en ms de la línea de tiempo (o -1). */
        long positionMs() {
            AudioTrack t = track;
            if (!run || t == null) return -1;
            long s = from + (t.getPlaybackHeadPosition() & 0xFFFFFFFFL);
            return s * 1000 / RATE;
        }

        void stop() {
            run = false;
            Thread x = th;
            th = null;
            if (x != null) try { x.join(300); } catch (InterruptedException ignored) { }
            AudioTrack t = track;
            track = null;
            if (t != null) { try { t.pause(); t.flush(); t.stop(); } catch (Exception ignored) { } t.release(); }
        }
    }

    /** Sonido al mover la aguja: un trocito de la mezcla en ese punto (si se arrastra rápido salta a lo último). */
    static final class Scrub {
        private final Object lock = new Object();
        private Plan plan;
        private long reqAt = -1, lastReq;
        private int reqLen;
        private Thread th;

        void play(Plan p, long atMs, int durMs) {
            if (p == null || p.isEmpty()) return;
            synchronized (lock) {
                plan = p;
                reqAt = smp(atMs);
                reqLen = Math.max(256, durMs * RATE / 1000);
                lastReq = System.currentTimeMillis();
                if (th == null) { th = new Thread(this::loop, "de-scrub"); th.start(); }
                lock.notifyAll();
            }
        }

        private void loop() {
            AudioTrack t = null;
            try {
                int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                t = new AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 4096), AudioTrack.MODE_STREAM);
                t.play();
                while (true) {
                    Plan p; long at; int n;
                    synchronized (lock) {
                        while (reqAt < 0) {
                            if (System.currentTimeMillis() - lastReq > 2500) { th = null; return; }
                            try { lock.wait(500); } catch (InterruptedException e) { th = null; return; }
                        }
                        p = plan; at = reqAt; n = reqLen;
                        reqAt = -1;
                    }
                    short[] buf = new short[n * 2];
                    mix(p, at, buf, n);
                    int fade = Math.min(n / 4, RATE / 200);
                    for (int i = 0; i < fade; i++) {
                        float g = i / (float) fade;
                        buf[i * 2] = (short) (buf[i * 2] * g); buf[i * 2 + 1] = (short) (buf[i * 2 + 1] * g);
                        int j = n - 1 - i;
                        buf[j * 2] = (short) (buf[j * 2] * g); buf[j * 2 + 1] = (short) (buf[j * 2 + 1] * g);
                    }
                    if (t.write(buf, 0, n * 2) < 0) break;
                }
            } catch (Exception ignored) {
            } finally {
                synchronized (lock) { if (th == Thread.currentThread()) th = null; }
                if (t != null) { try { t.stop(); } catch (Exception ignored) { } t.release(); }
            }
        }
    }
}
