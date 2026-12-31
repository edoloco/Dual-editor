package cl.dualeditor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;

/**
 * El proyecto de video: biblioteca de medios, pistas y clips. Todo cambio entra como una orden JSON
 * ({op: …}) por apply(), que también guarda el paso para deshacer. El dueño del proyecto (principal o un solo
 * teléfono) aplica cada orden y la reenvía; el extendido aplica las mismas en el mismo orden.
 * Tiempos en milisegundos.
 */
final class Proj {

    /** Un archivo de la biblioteca: video (v), imagen (i) o audio (a). */
    static final class Media {
        String id, kind = "v", name = "", uri = "";
        long dur;      // ms (0 en imágenes)
        int w, h, rot; // tamaño del video ya girado
        boolean au;    // tiene sonido
        int tn;        // cuántas miniaturas tiene la tira
        boolean gif;   // imagen animada (GIF): dur = una vuelta; el clip la repite en bucle

        boolean isVideo() { return "v".equals(kind); }
        boolean isImage() { return "i".equals(kind); }
        boolean isAudio() { return "a".equals(kind); }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id); o.put("k", kind); o.put("name", name); o.put("uri", uri);
            o.put("dur", dur); o.put("w", w); o.put("h", h); o.put("rot", rot); o.put("au", au); o.put("tn", tn);
            if (gif) o.put("gif", true);
            return o;
        }

        static Media from(JSONObject o) {
            Media m = new Media();
            m.id = o.optString("id"); m.kind = o.optString("k", "v"); m.name = o.optString("name");
            m.uri = o.optString("uri"); m.dur = o.optLong("dur"); m.w = o.optInt("w"); m.h = o.optInt("h");
            m.rot = o.optInt("rot"); m.au = o.optBoolean("au"); m.tn = o.optInt("tn"); m.gif = o.optBoolean("gif");
            return m;
        }
    }

    /** Un trozo en la línea de tiempo. */
    static final class Clip {
        String id, m = "";          // m = id del medio ("" en los textos)
        long at, in, len = 3000;    // dónde empieza, desde dónde del medio, cuánto dura
        float x = 0.5f, y = 0.5f, s = 1f, r = 0f, o = 1f; // centro (0..1), tamaño, giro (grados), opacidad
        float br = 0f, ct = 1f, sa = 1f;                   // brillo (-1..1), contraste y saturación (0..2)
        int fx;                     // efecto: ver Comp.EFFECTS (0 normal, 1 BN, 2 sepia, 3 negativo, …)
        int kb;                     // movimiento de cámara: ver Comp.MOTIONS
        int tr;                     // transición de entrada: ver Comp.TRANSITIONS
        long td = 800, fi, fo;      // duración de la transición, fundido de entrada y de salida
        float v = 1f;               // volumen (0..2)
        String tx = "";             // texto
        float ts = 0.08f;           // tamaño del texto (fracción del alto)
        int tc = 0xFFFFFFFF;        // color del texto
        boolean tb;                 // texto con fondo

        long end() { return at + len; }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id); o.put("m", m); o.put("at", at); o.put("in", in); o.put("len", len);
            o.put("x", x); o.put("y", y); o.put("s", s); o.put("r", r); o.put("o", this.o);
            o.put("br", br); o.put("ct", ct); o.put("sa", sa); o.put("fx", fx); o.put("kb", kb);
            o.put("tr", tr); o.put("td", td); o.put("fi", fi); o.put("fo", fo); o.put("v", v);
            if (!tx.isEmpty()) { o.put("tx", tx); o.put("ts", ts); o.put("tc", tc); o.put("tb", tb); }
            return o;
        }

        /** Cambia los campos que trae o (los que no trae quedan igual). */
        void set(JSONObject j) {
            if (j.has("m")) m = j.optString("m");
            if (j.has("at")) at = Math.max(0, j.optLong("at"));
            if (j.has("in")) in = Math.max(0, j.optLong("in"));
            if (j.has("len")) len = Math.max(100, j.optLong("len"));
            if (j.has("x")) x = (float) j.optDouble("x");
            if (j.has("y")) y = (float) j.optDouble("y");
            if (j.has("s")) s = (float) Math.max(0.02, j.optDouble("s"));
            if (j.has("r")) r = (float) j.optDouble("r");
            if (j.has("o")) o = (float) Math.max(0, Math.min(1, j.optDouble("o")));
            if (j.has("br")) br = (float) j.optDouble("br");
            if (j.has("ct")) ct = (float) j.optDouble("ct");
            if (j.has("sa")) sa = (float) j.optDouble("sa");
            if (j.has("fx")) fx = j.optInt("fx");
            if (j.has("kb")) kb = j.optInt("kb");
            if (j.has("tr")) tr = j.optInt("tr");
            if (j.has("td")) td = Math.max(100, j.optLong("td"));
            if (j.has("fi")) fi = Math.max(0, j.optLong("fi"));
            if (j.has("fo")) fo = Math.max(0, j.optLong("fo"));
            if (j.has("v")) v = (float) Math.max(0, Math.min(2, j.optDouble("v")));
            if (j.has("tx")) tx = j.optString("tx");
            if (j.has("ts")) ts = (float) j.optDouble("ts");
            if (j.has("tc")) tc = j.optInt("tc");
            if (j.has("tb")) tb = j.optBoolean("tb");
        }

        static Clip from(JSONObject o) {
            Clip c = new Clip();
            c.id = o.optString("id");
            c.set(o);
            return c;
        }

        Clip copy(String nid) {
            try { Clip c = from(toJson()); c.id = nid; return c; } catch (JSONException e) { return null; }
        }
    }

    /** Pista: video (v, también imágenes), texto (t) o audio (a). */
    static final class Track {
        String id, k = "v", name = "";
        boolean hide, mute;
        float vol = 1f;
        final ArrayList<Clip> clips = new ArrayList<>();

        boolean video() { return "v".equals(k); }
        boolean text() { return "t".equals(k); }
        boolean audio() { return "a".equals(k); }

        void sort() { Collections.sort(clips, (a, b) -> Long.compare(a.at, b.at)); }

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("id", id); o.put("k", k); o.put("name", name); o.put("hide", hide); o.put("mute", mute); o.put("vol", vol);
            JSONArray a = new JSONArray();
            for (Clip c : clips) a.put(c.toJson());
            o.put("clips", a);
            return o;
        }

        static Track from(JSONObject o) {
            Track t = new Track();
            t.id = o.optString("id"); t.k = o.optString("k", "v"); t.name = o.optString("name");
            t.hide = o.optBoolean("hide"); t.mute = o.optBoolean("mute"); t.vol = (float) o.optDouble("vol", 1);
            JSONArray a = o.optJSONArray("clips");
            for (int i = 0; a != null && i < a.length(); i++) { JSONObject c = a.optJSONObject(i); if (c != null) t.clips.add(Clip.from(c)); }
            t.sort();
            return t;
        }
    }

    String name = "Mi video";
    int w = 1280, h = 720, fps = 30;
    final ArrayList<Media> media = new ArrayList<>();
    /** De arriba a abajo como se ven en la línea de tiempo; se dibujan de abajo hacia arriba (la de arriba tapa). */
    final ArrayList<Track> tracks = new ArrayList<>();

    private final ArrayList<String> undo = new ArrayList<>(), redo = new ArrayList<>();
    /** Sube con cada cambio (para cachés). */
    int version;

    Proj() { defaults(); }

    private void defaults() {
        tracks.clear();
        tracks.add(track("t", "Texto 1"));
        tracks.add(track("v", "Video 2"));
        tracks.add(track("v", "Video 1"));
        tracks.add(track("a", "Audio 1"));
    }

    private static int seq;

    static String newId(String p) {
        return p + Long.toString(System.currentTimeMillis(), 36) + Integer.toString(++seq % 1296 + (int) (Math.random() * 1296) * 1296, 36);
    }

    static Track track(String k, String name) {
        Track t = new Track();
        t.id = newId("p");
        t.k = k;
        t.name = name;
        return t;
    }

    // ---------------------------------------------------------------- buscar
    Media media(String id) {
        if (id == null) return null;
        for (Media m : media) if (m.id.equals(id)) return m;
        return null;
    }

    Clip clip(String id) {
        if (id == null) return null;
        for (Track t : tracks) for (Clip c : t.clips) if (c.id.equals(id)) return c;
        return null;
    }

    int trackOf(String id) {
        for (int i = 0; i < tracks.size(); i++) for (Clip c : tracks.get(i).clips) if (c.id.equals(id)) return i;
        return -1;
    }

    /** Largo total del video (el final del último clip). */
    long length() {
        long e = 0;
        for (Track t : tracks) for (Clip c : t.clips) e = Math.max(e, c.end());
        return e;
    }

    /** Final del último clip de esa pista. */
    long end(int tr) {
        long e = 0;
        if (tr < 0 || tr >= tracks.size()) return 0;
        for (Clip c : tracks.get(tr).clips) e = Math.max(e, c.end());
        return e;
    }

    /** ¿Está libre ese tramo de la pista? (sin contar el clip "except"). */
    boolean free(int tr, long at, long len, String except) {
        if (tr < 0 || tr >= tracks.size()) return false;
        for (Clip c : tracks.get(tr).clips) {
            if (c.id.equals(except)) continue;
            if (at < c.end() && at + len > c.at) return false;
        }
        return true;
    }

    /** Clip de la pista que termina justo donde empieza c (para las transiciones). */
    Clip before(int tr, Clip c) {
        if (tr < 0 || tr >= tracks.size()) return null;
        Clip best = null;
        for (Clip o : tracks.get(tr).clips) {
            if (o == c) continue;
            if (Math.abs(o.end() - c.at) <= 60 && (best == null || o.end() > best.end())) best = o;
        }
        return best;
    }

    /** ¿Qué clase de pista acepta este medio? */
    static String trackKind(Media m) { return m == null ? "t" : m.isAudio() ? "a" : "v"; }

    /** Largo máximo de un clip de ese medio desde "in" (imágenes y textos no tienen límite). */
    long maxLen(Clip c) {
        Media m = media(c.m);
        if (m == null || m.isImage() || m.dur <= 0) return Long.MAX_VALUE / 4;
        return Math.max(100, m.dur - c.in);
    }

    // ---------------------------------------------------------------- JSON
    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("v", 1); o.put("name", name); o.put("w", w); o.put("h", h); o.put("fps", fps);
            JSONArray a = new JSONArray();
            for (Media m : media) a.put(m.toJson());
            o.put("media", a);
            JSONArray t = new JSONArray();
            for (Track k : tracks) t.put(k.toJson());
            o.put("tracks", t);
        } catch (JSONException ignored) { }
        return o;
    }

    void load(JSONObject o) {
        name = o.optString("name", "Mi video");
        w = Math.max(16, o.optInt("w", 1280));
        h = Math.max(16, o.optInt("h", 720));
        fps = Math.max(10, Math.min(60, o.optInt("fps", 30)));
        media.clear();
        JSONArray a = o.optJSONArray("media");
        for (int i = 0; a != null && i < a.length(); i++) { JSONObject m = a.optJSONObject(i); if (m != null) media.add(Media.from(m)); }
        tracks.clear();
        JSONArray t = o.optJSONArray("tracks");
        for (int i = 0; t != null && i < t.length(); i++) { JSONObject k = t.optJSONObject(i); if (k != null) tracks.add(Track.from(k)); }
        if (tracks.isEmpty()) defaults();
        version++;
    }

    /** Copia independiente (para el motor de video, que trabaja en otro hilo). */
    Proj copy() {
        Proj p = new Proj();
        p.load(toJson());
        p.version = version;
        return p;
    }

    // ---------------------------------------------------------------- órdenes
    static JSONObject op(String name, Object... kv) {
        JSONObject o = new JSONObject();
        try {
            o.put("op", name);
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (JSONException ignored) { }
        return o;
    }

    boolean canUndo() { return !undo.isEmpty(); }
    boolean canRedo() { return !redo.isEmpty(); }

    private void step() {
        undo.add(toJson().toString());
        if (undo.size() > 100) undo.remove(0);
        redo.clear();
    }

    private void restore(String s) {
        try { load(new JSONObject(s)); } catch (JSONException ignored) { }
    }

    /** Aplica una orden. Devuelve true si cambió algo. */
    boolean apply(JSONObject o) {
        String op = o.optString("op");
        switch (op) {
            case "undo":
                if (undo.isEmpty()) return false;
                redo.add(toJson().toString());
                restore(undo.remove(undo.size() - 1));
                return true;
            case "redo":
                if (redo.isEmpty()) return false;
                undo.add(toJson().toString());
                restore(redo.remove(redo.size() - 1));
                return true;
            case "load": {
                JSONObject d = o.optJSONObject("doc");
                if (d == null) return false;
                step();
                load(d);
                return true;
            }
            case "new": {
                step();
                Proj n = new Proj();
                load(n.toJson());
                return true;
            }
            case "cfg":
                step();
                if (o.has("w")) w = Math.max(16, o.optInt("w"));
                if (o.has("h")) h = Math.max(16, o.optInt("h"));
                if (o.has("fps")) fps = Math.max(10, Math.min(60, o.optInt("fps")));
                if (o.has("name")) name = o.optString("name");
                version++;
                return true;
            case "media": {
                JSONObject mj = o.optJSONObject("m");
                if (mj == null) return false;
                Media m = Media.from(mj);
                Media old = media(m.id);
                if (old != null) media.set(media.indexOf(old), m); else media.add(m);
                version++;
                return true; // agregar a la biblioteca no se deshace (el archivo ya está)
            }
            case "mediaDel": {
                Media m = media(o.optString("id"));
                if (m == null) return false;
                step();
                media.remove(m);
                for (Track t : tracks) { for (int i = t.clips.size() - 1; i >= 0; i--) if (m.id.equals(t.clips.get(i).m)) t.clips.remove(i); }
                version++;
                return true;
            }
            case "add": {
                int tr = o.optInt("tr", -1);
                JSONObject cj = o.optJSONObject("c");
                if (cj == null || tr < 0 || tr >= tracks.size()) return false;
                step();
                Clip c = Clip.from(cj);
                if (c.id.isEmpty()) c.id = newId("c");
                tracks.get(tr).clips.add(c);
                tracks.get(tr).sort();
                version++;
                return true;
            }
            case "set": {
                Clip c = clip(o.optString("id"));
                if (c == null) return false;
                step();
                int from = trackOf(c.id);
                long oldEnd = c.end();
                c.set(o);
                if (o.optBoolean("rip") && from >= 0) { // correr lo que sigue en la pista (alargar sin topar)
                    long d = c.end() - oldEnd;
                    for (Clip k : tracks.get(from).clips) if (k != c && k.at >= oldEnd) k.at = Math.max(0, k.at + d);
                }
                if (o.has("tr")) {
                    int to = o.optInt("tr");
                    if (to >= 0 && to < tracks.size() && to != from) { tracks.get(from).clips.remove(c); tracks.get(to).clips.add(c); }
                }
                for (Track t : tracks) t.sort();
                version++;
                return true;
            }
            case "del": {
                int tr = trackOf(o.optString("id"));
                if (tr < 0) return false;
                step();
                tracks.get(tr).clips.remove(clip(o.optString("id")));
                version++;
                return true;
            }
            case "rdel": { // borrar y correr hacia atrás lo que sigue en la pista (cierra el hueco)
                int tr = trackOf(o.optString("id"));
                if (tr < 0) return false;
                step();
                Clip c = clip(o.optString("id"));
                tracks.get(tr).clips.remove(c);
                for (Clip k : tracks.get(tr).clips) if (k.at >= c.end()) k.at -= c.len;
                version++;
                return true;
            }
            case "split": {
                Clip c = clip(o.optString("id"));
                long t = o.optLong("t");
                if (c == null || t <= c.at + 50 || t >= c.end() - 50) return false;
                step();
                int tr = trackOf(c.id);
                Clip b = c.copy(o.optString("nid", newId("c")));
                long cut = t - c.at;
                c.len = cut;
                c.fo = 0;
                b.at = t;
                b.in = c.in + cut;
                b.len -= cut;
                b.fi = 0;
                b.tr = 0;
                tracks.get(tr).clips.add(b);
                tracks.get(tr).sort();
                version++;
                return true;
            }
            case "dup": {
                Clip c = clip(o.optString("id"));
                if (c == null) return false;
                step();
                int tr = trackOf(c.id);
                Clip b = c.copy(o.optString("nid", newId("c")));
                b.at = free(tr, c.end(), c.len, null) ? c.end() : end(tr);
                tracks.get(tr).clips.add(b);
                tracks.get(tr).sort();
                version++;
                return true;
            }
            case "trackAdd": {
                step();
                String k = o.optString("k", "v");
                int n = 1;
                for (Track t : tracks) if (t.k.equals(k)) n++;
                Track t = track(k, ("a".equals(k) ? "Audio " : "t".equals(k) ? "Texto " : "Video ") + n);
                if (o.has("id")) t.id = o.optString("id");
                int at = o.optInt("at", "a".equals(k) ? tracks.size() : 0);
                tracks.add(Math.max(0, Math.min(tracks.size(), at)), t);
                version++;
                return true;
            }
            case "trackSet": {
                int i = o.optInt("i", -1);
                if (i < 0 || i >= tracks.size()) return false;
                step();
                Track t = tracks.get(i);
                if (o.has("hide")) t.hide = o.optBoolean("hide");
                if (o.has("mute")) t.mute = o.optBoolean("mute");
                if (o.has("vol")) t.vol = (float) Math.max(0, Math.min(2, o.optDouble("vol")));
                if (o.has("name")) t.name = o.optString("name");
                version++;
                return true;
            }
            case "trackDel": {
                int i = o.optInt("i", -1);
                if (i < 0 || i >= tracks.size() || tracks.size() <= 1) return false;
                step();
                tracks.remove(i);
                version++;
                return true;
            }
            case "trackMove": {
                int i = o.optInt("i", -1), to = o.optInt("to", -1);
                if (i < 0 || i >= tracks.size() || to < 0 || to >= tracks.size() || i == to) return false;
                step();
                Track t = tracks.remove(i);
                tracks.add(to, t);
                version++;
                return true;
            }
        }
        return false;
    }
}
