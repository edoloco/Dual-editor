package cl.dualeditor;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Medios: importar videos, fotos y audio (el archivo se queda donde está: se guarda el permiso de lectura),
 * miniaturas para la línea de tiempo (una tira de cuadros por video), forma de onda, y su viaje al extendido
 * (deThumb / dePeaks): la mesa de edición solo necesita las miniaturas y los picos, nunca el video.
 */
final class Media {
    private Media() { }

    private static final Handler main = new Handler(Looper.getMainLooper());
    /** Aviso para redibujar cuando llega o se termina de hacer una miniatura. */
    static volatile Runnable onChange;

    static void changed() { Runnable r = onChange; if (r != null) main.post(r); }

    static File dir(Context c, String name) {
        File d = new File(c.getFilesDir(), name);
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static File thumbFile(Context c, String id) { return new File(dir(c, "miniaturas"), id + ".jpg"); }

    static File peaksFile(Context c, String id) { return new File(dir(c, "picos"), id + ".bin"); }

    /** Alto de cada miniatura de la tira. */
    static final int TH = 72;

    // ---------------------------------------------------------------- importar
    interface Done { void done(Proj.Media m, String error); }

    static String displayName(Context c, Uri u) {
        try (Cursor cur = c.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) { String s = cur.getString(0); if (s != null) return s; }
        } catch (Exception ignored) { }
        String s = u.getLastPathSegment();
        return s == null ? "archivo" : s;
    }

    /** Lee el archivo elegido, hace las miniaturas y decodifica el sonido (en otro hilo). */
    static void importUri(final Context c, final Uri u, final Done done) {
        try { c.getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (Exception ignored) { }
        new Thread(() -> {
            Proj.Media m = new Proj.Media();
            try {
                m.id = Proj.newId("m");
                m.uri = u.toString();
                String name = displayName(c, u);
                int dot = name.lastIndexOf('.');
                m.name = dot > 0 ? name.substring(0, dot) : name;
                String mime = c.getContentResolver().getType(u);
                if (mime == null) mime = "";
                String low = name.toLowerCase(Locale.ROOT);
                boolean image = mime.startsWith("image/") || low.matches(".*\\.(jpe?g|png|webp|gif|bmp|heic)$");
                if (image) probeImage(c, u, m);
                else probeAv(c, u, m);
                if (m.au) Audio.pcm(c, m); // deja listo el sonido y su forma de onda
                main.post(() -> done.done(m, null));
            } catch (Throwable e) {
                final String msg = e.getMessage() != null ? e.getMessage() : "no se pudo leer el archivo";
                main.post(() -> done.done(null, msg));
            }
        }, "de-importar").start();
    }

    private static void probeImage(Context c, Uri u, Proj.Media m) throws Exception {
        m.kind = "i";
        String low = displayName(c, u).toLowerCase(Locale.ROOT);
        String mime = c.getContentResolver().getType(u);
        if ("image/gif".equals(mime) || low.endsWith(".gif")) {
            android.graphics.Movie mv = movie(c, u);
            if (mv != null && mv.duration() > 0) { m.gif = true; m.dur = mv.duration(); }
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = c.getContentResolver().openInputStream(u)) { BitmapFactory.decodeStream(in, null, o); }
        if (o.outWidth <= 0) throw new Exception("la imagen no se puede leer");
        Bitmap b = loadImage(c, u, 256);
        if (b == null) throw new Exception("la imagen no se puede leer");
        m.w = b.getWidth(); // ya girada según la foto: sirve para la proporción
        m.h = b.getHeight();
        Bitmap row = scaledThumb(b, m.w, m.h);
        writeJpeg(row, thumbFile(c, m.id));
        m.tn = 1;
        b.recycle();
    }

    private static void probeAv(Context c, Uri u, Proj.Media m) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(c, u);
            String hv = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
            String ha = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
            m.dur = parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            m.au = "yes".equals(ha);
            if ("yes".equals(hv)) {
                m.kind = "v";
                int w = (int) parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                int h = (int) parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                m.rot = (int) parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
                boolean swap = m.rot == 90 || m.rot == 270;
                m.w = swap ? h : w;
                m.h = swap ? w : h;
                // tira de miniaturas: una cada ~1 s, entre 1 y 40
                int n = (int) Math.max(1, Math.min(40, m.dur / 1000));
                int tw = Math.max(40, Math.min(128, Math.round(TH * m.w / (float) Math.max(1, m.h))));
                Bitmap strip = Bitmap.createBitmap(tw * n, TH, Bitmap.Config.RGB_565);
                Canvas cv = new Canvas(strip);
                cv.drawColor(0xFF263238);
                for (int i = 0; i < n; i++) {
                    long us = (m.dur * 1000L) * i / n + (m.dur * 500L) / n;
                    Bitmap f = null;
                    try { f = r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, tw, TH); }
                    catch (Throwable ignored) { }
                    if (f == null) try { f = r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC); } catch (Throwable ignored) { }
                    if (f != null) {
                        cv.drawBitmap(f, null, new android.graphics.Rect(i * tw, 0, (i + 1) * tw, TH), null);
                        f.recycle();
                    }
                }
                writeJpeg(strip, thumbFile(c, m.id));
                strip.recycle();
                m.tn = n;
            } else if (m.au) {
                m.kind = "a";
            } else throw new Exception("el archivo no tiene video ni sonido que se pueda leer");
            if (m.dur <= 0) throw new Exception("no se pudo saber cuánto dura");
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    /** Un GIF animado (android.graphics.Movie deja pedir el cuadro de cualquier instante). */
    @SuppressWarnings("deprecation")
    static android.graphics.Movie movie(Context c, Uri u) {
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            if (in == null) return null;
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) { b.write(buf, 0, n); if (b.size() > 60_000_000) return null; }
            byte[] all = b.toByteArray();
            return android.graphics.Movie.decodeByteArray(all, 0, all.length);
        } catch (Throwable e) { return null; }
    }

    private static long parse(String s) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; } }

    private static Bitmap scaledThumb(Bitmap b, int w, int h) {
        int tw = Math.max(40, Math.min(128, Math.round(TH * w / (float) Math.max(1, h))));
        return Bitmap.createScaledBitmap(b, tw, TH, true);
    }

    private static void writeJpeg(Bitmap b, File f) throws Exception {
        try (FileOutputStream o = new FileOutputStream(f)) { b.compress(Bitmap.CompressFormat.JPEG, 70, o); }
    }

    /** Carga una imagen achicada (lado mayor ≤ max), respetando el giro de la foto. */
    static Bitmap loadImage(Context c, Uri u, int max) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = c.getContentResolver().openInputStream(u)) { BitmapFactory.decodeStream(in, null, o); }
            int s = 1;
            while (Math.max(o.outWidth, o.outHeight) / (s * 2) >= max) s *= 2;
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = s;
            Bitmap b;
            try (InputStream in = c.getContentResolver().openInputStream(u)) { b = BitmapFactory.decodeStream(in, null, d); }
            if (b == null) return null;
            int rot = 0;
            try (InputStream in = c.getContentResolver().openInputStream(u)) {
                android.media.ExifInterface ex = new android.media.ExifInterface(in);
                int or = ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
                rot = or == 6 ? 90 : or == 3 ? 180 : or == 8 ? 270 : 0;
            } catch (Exception ignored) { }
            if (rot != 0) {
                android.graphics.Matrix mx = new android.graphics.Matrix();
                mx.postRotate(rot);
                Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), mx, true);
                if (r != b) b.recycle();
                b = r;
            }
            if (Math.max(b.getWidth(), b.getHeight()) > max) {
                float k = max / (float) Math.max(b.getWidth(), b.getHeight());
                Bitmap r = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
                if (r != b) b.recycle();
                b = r;
            }
            return b;
        } catch (Throwable e) { return null; }
    }

    /** ¿Se puede leer todavía el archivo? (si se borró o el proyecto vino de otro teléfono, no). */
    static boolean readable(Context c, Proj.Media m) {
        try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(m.uri))) { return in != null; }
        catch (Exception e) { return false; }
    }

    // ---------------------------------------------------------------- miniaturas y picos (para dibujar)
    private static final LinkedHashMap<String, Bitmap> thumbs = new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) { return size() > 60; }
    };
    private static final HashMap<String, byte[]> peakCache = new HashMap<>();
    private static final HashSet<String> loading = new HashSet<>();

    /** La tira de miniaturas (null mientras se carga: avisa con onChange). */
    static Bitmap thumb(final Context c, final String id) {
        synchronized (thumbs) {
            Bitmap b = thumbs.get(id);
            if (b != null || loading.contains("t" + id)) return b;
            loading.add("t" + id);
        }
        new Thread(() -> {
            File f = thumbFile(c, id);
            Bitmap b = f.isFile() ? BitmapFactory.decodeFile(f.getPath()) : null;
            synchronized (thumbs) { if (b != null) thumbs.put(id, b); loading.remove("t" + id); }
            if (b != null) changed();
        }, "de-miniatura").start();
        return null;
    }

    static byte[] peaks(final Context c, final String id) {
        synchronized (peakCache) {
            byte[] p = peakCache.get(id);
            if (p != null || loading.contains("p" + id)) return p;
            loading.add("p" + id);
        }
        new Thread(() -> {
            byte[] p = readAll(peaksFile(c, id));
            synchronized (peakCache) { if (p != null) peakCache.put(id, p); loading.remove("p" + id); }
            if (p != null) changed();
        }, "de-picos").start();
        return null;
    }

    static void savePeaks(Context c, String id, byte[] p) {
        try (FileOutputStream o = new FileOutputStream(peaksFile(c, id))) { o.write(p); } catch (Exception ignored) { }
        synchronized (peakCache) { peakCache.put(id, p); }
    }

    private static byte[] readAll(File f) {
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            return b;
        } catch (Exception e) { return null; }
    }

    // ---------------------------------------------------------------- viaje al extendido
    /** Principal: manda miniatura y picos de un medio (son livianos). */
    static void send(final Context c, final String id) {
        new Thread(() -> {
            byte[] t = readAll(thumbFile(c, id)), p = readAll(peaksFile(c, id));
            try {
                if (t != null) {
                    JSONObject m = new JSONObject();
                    m.put("t", "deThumb"); m.put("id", id); m.put("d", Base64.encodeToString(t, Base64.NO_WRAP));
                    LinkService.send(m);
                }
                if (p != null) {
                    JSONObject m = new JSONObject();
                    m.put("t", "dePeaks"); m.put("id", id); m.put("d", Base64.encodeToString(p, Base64.NO_WRAP));
                    LinkService.send(m);
                }
            } catch (Exception ignored) { }
        }, "de-mandar-miniatura").start();
    }

    static void sendAll(Context c, Proj p) { for (Proj.Media m : p.media) send(c, m.id); }

    /** Extendido: llegó una miniatura o los picos. */
    static void received(Context c, JSONObject m, boolean thumb) {
        String id = m.optString("id");
        if (!id.matches("[a-z0-9]+")) return;
        byte[] d;
        try { d = Base64.decode(m.optString("d"), Base64.NO_WRAP); } catch (Exception e) { return; }
        File f = thumb ? thumbFile(c, id) : peaksFile(c, id);
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(d); } catch (Exception e) { return; }
        if (thumb) { synchronized (thumbs) { thumbs.remove(id); } }
        else { synchronized (peakCache) { peakCache.put(id, d); } }
        changed();
    }

    static String time(long ms) {
        long s = Math.max(0, ms) / 1000;
        long d = (Math.max(0, ms) % 1000) / 100;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d.%d", s / 3600, s / 60 % 60, s % 60, d)
                : String.format(Locale.ROOT, "%d:%02d.%d", s / 60, s % 60, d);
    }
}
