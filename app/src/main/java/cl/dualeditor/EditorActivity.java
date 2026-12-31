package cl.dualeditor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * DUAL Editor: editor de video en dos pantallas (sistema ChronOS, como DUAL Motion y DUAL Draw).
 *  - "view" (principal, arriba): el visor con la vista previa, la biblioteca de medios y las propiedades del
 *    clip elegido. Es el DUEÑO del proyecto (ahí están los archivos de video): aplica cada orden y la reenvía.
 *  - "edit" (extendido, abajo): la mesa de edición = la línea de tiempo con sus herramientas. Pide órdenes.
 *  - "solo" (un teléfono, parado): arriba el visor y los paneles, abajo la línea de tiempo.
 * Mensajes: de {o} (orden aplicada), deFull {doc}, deReq {o}, deState {ms, sel, sc}, dePlay {on, ms}, deTick {ms} (nunca usar "t" como dato: es el tipo del mensaje),
 * deCmd {c}, deThumb / dePeaks (miniaturas y forma de onda), deShow / deHide / deVis, deMsg, deQuit, deUpdate.
 */
public final class EditorActivity extends Activity implements TimelineView.Host, Net.Listener, Engine.Listener {

    public static final String VIEW = "view", EDIT = "edit", SOLO = "solo";

    private SharedPreferences prefs;
    private String role;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Proj doc = new Proj();
    private long playhead;
    private String sel;
    private boolean playing, connected;
    /** Pantalla de DUAL Editor a la vista (el servicio lo mira antes de traer la mesa al frente). */
    static volatile boolean visible;
    private boolean stageShown, keepStage;

    private Engine engine;
    private final Audio.Scrub scrubber = new Audio.Scrub();

    private FrameLayout root;
    private TimelineView tl;
    private TextureView visor;
    private TextView connLabel, docLabel, timeLabel, playBtn, playBtn2, snapBtn, missingLabel;
    private SeekBar scrubBar;
    private LinearLayout mediaBox, propsBox;
    private View mediaScroll, propsScroll;
    private TextView[] tabs;

    // ================================================================ ciclo de vida
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Crash.install(this);
        prefs = getSharedPreferences("de", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams wlp = getWindow().getAttributes();
        wlp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(wlp);
        String r = getIntent().getStringExtra("role");
        if (r == null) r = prefs.getString("role", null);
        if (r == null) { setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE); chooseRole(); return; }
        start(r);
    }

    private void start(String r) {
        role = r;
        if (isEdit()) { setShowWhenLocked(true); setTurnScreenOn(true); }
        if (owner()) {
            loadAutosave();
            playhead = prefs.getLong("playhead", 0);
            engine = new Engine(this, this);
            engine.setProject(doc.copy());
            Audio.warm(this, doc);
        }
        Media.onChange = () -> { if (tl != null) tl.invalidate(); refreshMedia(); };
        if (isEdit()) buildEdit(); else if (isSolo()) buildSolo(); else buildMain();
        keepClearOfCutout(root);
        if (!isSolo()) { LinkService.start(this, role); LinkService.attach(this); }
        ui.postDelayed(() -> Crash.showIfAny(this), 800);
        askPermissions();
        if (!isEdit()) Updater.checkQuiet(this);
        refreshAll();
        if (owner()) ui.postDelayed(this::checkMissing, 1200);
    }

    private boolean isView() { return VIEW.equals(role); }
    private boolean isEdit() { return EDIT.equals(role); }
    private boolean isSolo() { return SOLO.equals(role); }
    /** Dueño del proyecto: donde están los archivos, la vista previa y la exportación. */
    private boolean owner() { return !isEdit(); }

    private void askPermissions() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && !isSolo()
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 5);
        if (isEdit() && xiaomi() && !prefs.getBoolean("miuiAsked", false)) {
            prefs.edit().putBoolean("miuiAsked", true).putBoolean("overlayAsked", true).apply();
            permsDialog();
            return;
        }
        if (isEdit() && !android.provider.Settings.canDrawOverlays(this) && !prefs.getBoolean("overlayAsked", false)) {
            prefs.edit().putBoolean("overlayAsked", true).apply();
            dialog().setTitle("Mesa automática")
                    .setMessage("Para que la línea de tiempo aparezca sola cuando abras DUAL Editor en el principal, "
                            + "Android pide permitir \"Mostrar sobre otras apps\" para DUAL Editor en este teléfono.")
                    .setNegativeButton("Ahora no", null)
                    .setPositiveButton("Abrir ajustes", (d, w) -> openOr(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())))).show();
        }
    }

    static boolean xiaomi() {
        String m = (android.os.Build.MANUFACTURER + " " + android.os.Build.BRAND).toLowerCase(Locale.ROOT);
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco");
    }

    private void permsDialog() {
        boolean mi = xiaomi();
        String msg = (isView() ? "Esto se revisa en el EXTENDIDO (el de la línea de tiempo). En este teléfono basta con permitir los avisos.\n\n" : "")
                + "Para que la mesa de edición aparezca sola al abrir DUAL Editor en el principal:\n\n"
                + "• Mostrar sobre otras apps: " + (android.provider.Settings.canDrawOverlays(this) ? "listo ✓" : "falta") + "\n"
                + (mi ? "• Xiaomi: en Otros permisos, activa \"Mostrar ventanas emergentes mientras se ejecuta en segundo plano\" "
                        + "y \"Mostrar en pantalla de bloqueo\".\n• Xiaomi: activa el Inicio automático.\n"
                        + "• Ahorro de batería de la app: Sin restricciones.\n" : "")
                + "\nSi aun así no aparece, en el extendido sale un aviso de DUAL Editor para tocar.";
        AlertDialog.Builder b = dialog().setTitle("Permisos para la mesa").setMessage(msg).setNegativeButton("Cerrar", null);
        b.setPositiveButton(mi ? "Otros permisos" : "Mostrar sobre otras apps", (d, w) -> {
            Intent i;
            if (mi) i = new Intent("miui.intent.action.APP_PERM_EDITOR")
                    .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                    .putExtra("extra_pkgname", getPackageName());
            else i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
            openOr(i);
        });
        b.setNeutralButton(mi ? "Inicio automático" : "Ajustes de la app", (d, w) -> openOr(mi ? new Intent().setComponent(
                new android.content.ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")) : null));
        b.show();
    }

    private void openOr(Intent i) {
        try { if (i != null) { startActivity(i); return; } } catch (Exception ignored) { }
        try { startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
        catch (Exception ignored) { }
    }

    @Override protected void onResume() { super.onResume(); hideBars(); keepStage = false; }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (role == null) return;
        if (isEdit()) { send("deVis", "on", true); LinkService.cancelStageNotice(this); }
        else if (isView() && connected) askStage();
    }

    @Override protected void onStop() {
        super.onStop();
        visible = false;
        if (role == null) return;
        if (owner()) { if (playing) togglePlay(); saveNow(); saveFileNow(); }
        if (isEdit()) send("deVis", "on", false);
        else if (isView() && connected && !keepStage && !isChangingConfigurations()) send("deHide");
    }

    @Override public void startActivityForResult(Intent i, int code, Bundle opts) { keepStage = true; super.startActivityForResult(i, code, opts); }

    @Override public void startActivity(Intent i) { keepStage = true; super.startActivity(i); }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) hideBars(); }

    @Override protected void onPause() {
        super.onPause();
        if (role == null) return;
        if (owner()) prefs.edit().putLong("playhead", playhead).apply();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (engine != null) engine.release();
        engine = null;
        LinkService.detach(this);
    }

    @Override public void onBackPressed() {
        if (playing) { togglePlay(); return; }
        super.onBackPressed();
    }

    /** Teclado físico: espacio = reproducir; "," y "." = un cuadro atrás / adelante. */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        boolean typing = getCurrentFocus() instanceof EditText;
        if (!typing && role != null && e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            switch (e.getKeyCode()) {
                case android.view.KeyEvent.KEYCODE_SPACE: playCmd(); return true;
                case android.view.KeyEvent.KEYCODE_COMMA: seek(playhead - 1000 / doc.fps, false); return true;
                case android.view.KeyEvent.KEYCODE_PERIOD: seek(playhead + 1000 / doc.fps, false); return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    @SuppressWarnings("deprecation")
    private void hideBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private int dp(float v) { return Ui.dp(this, v); }

    private AlertDialog.Builder dialog() { return new AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert); }

    // ================================================================ mesa del extendido (como DUAL Motion)
    private void askStage() {
        send("deShow");
        ui.removeCallbacks(stageRetry);
        stageTries = 0;
        ui.postDelayed(stageRetry, 2500);
    }

    private void bringStage() {
        if (!connected) { Ui.toast(this, "Sin conexión con el extendido"); return; }
        send("deShow", "force", true);
        ui.removeCallbacks(stageRetry);
        stageTries = 0;
        stageShown = false;
        ui.postDelayed(stageRetry, 2500);
        Ui.toast(this, "Trayendo la línea de tiempo al frente…");
    }

    private int stageTries;
    private final Runnable stageRetry = new Runnable() {
        @Override public void run() {
            if (!visible || !connected || stageShown || !isView()) return;
            if (++stageTries <= 2) { send("deShow"); ui.postDelayed(this, 2500); }
            else Ui.toast(EditorActivity.this, "La línea de tiempo no se abrió sola: en el extendido toca el aviso de DUAL Editor");
        }
    };

    // ================================================================ elegir el papel
    private void chooseRole() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Ui.WORK);
        box.setPadding(dp(24), dp(16), dp(24), dp(16));
        TextView t = Ui.label(this, "DUAL Editor", 30, 0xFFFFFFFF);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        box.addView(t);
        TextView q = Ui.label(this, "¿Qué es este teléfono?", 16, 0xFFFFFFFF);
        q.setGravity(Gravity.CENTER);
        q.setPadding(0, dp(4), 0, dp(16));
        box.addView(q);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        row.addView(roleCard("Principal", "Arriba: el visor, los medios y las propiedades", VIEW, true));
        row.addView(roleCard("Extendido", "Abajo: la línea de tiempo para editar", EDIT, false));
        row.addView(roleCard("Un solo teléfono", "Parado: arriba el visor, abajo la línea de tiempo", SOLO, false));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.addView(row);
        box.addView(hs);
        setContentView(box);
    }

    private View roleCard(String title, String sub, final String r, boolean orange) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER);
        c.setPadding(dp(16), dp(18), dp(16), dp(18));
        Ui.panel(c, orange ? Ui.orange(this) : Ui.glass(this));
        TextView a = Ui.label(this, title, 20, orange ? 0xFFFFFFFF : Ui.INK);
        a.setTypeface(Typeface.DEFAULT_BOLD);
        a.setGravity(Gravity.CENTER);
        TextView b = Ui.label(this, sub, 13, orange ? 0xFFFFFFFF : 0xFF555555);
        b.setGravity(Gravity.CENTER);
        c.addView(a);
        c.addView(b);
        c.setOnClickListener(v -> { prefs.edit().putString("role", r).apply(); recreate(); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(200), dp(130));
        lp.setMargins(dp(8), 0, dp(8), 0);
        c.setLayoutParams(lp);
        return c;
    }

    // ================================================================ armar pantallas
    /** Principal: visor y reproducción a la izquierda; medios / propiedades a la derecha. */
    private void buildMain() {
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.WORK);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));
        root.addView(row, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        row.addView(left, new LinearLayout.LayoutParams(0, -1, 1));
        left.addView(buildHead(true));
        left.addView(buildVisor(), new LinearLayout.LayoutParams(-1, 0, 1));
        left.addView(buildPlayer(), lp(-1, dp(50), 0, dp(6), 0, 0));
        scrubBar = new SeekBar(this);
        // un paso de la barra = un cuadro del video: así se deja justo donde se quiere cortar
        scrubBar.setMax(1);
        // barra verde gruesa y una perilla naranja grande, fácil de tomar con el dedo
        scrubBar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.GREEN));
        scrubBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x88FFFFFF));
        GradientDrawable knob = new GradientDrawable();
        knob.setShape(GradientDrawable.OVAL);
        knob.setColor(Ui.ORANGE);
        knob.setStroke(dp(2), 0xFFFFFFFF);
        knob.setSize(dp(24), dp(24));
        scrubBar.setThumb(knob);
        scrubBar.setScaleY(1f);
        scrubBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
                if (user) seek(frameMs(v), true);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { if (playing) togglePlay(); }
            @Override public void onStopTrackingTouch(SeekBar s) { seek(frameMs(s.getProgress()), false); }
        });
        left.addView(scrubBar, lp(-1, dp(36), 0, dp(2), 0, 0));

        row.addView(buildPanels(), lp(dp(300), -1, dp(8), 0, 0, 0));
        setContentView(root);
    }

    /** Extendido: barra de herramientas arriba y la línea de tiempo en todo lo demás. */
    private void buildEdit() {
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.WORK);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(8), dp(6), dp(8), dp(8));
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(buildTools());
        top.addView(hs, new LinearLayout.LayoutParams(0, -2, 1));
        timeLabel = Ui.label(this, "0:00.0", 14, 0xFFFFFFFF);
        timeLabel.setTypeface(Typeface.MONOSPACE);
        timeLabel.setPadding(dp(8), 0, dp(8), 0);
        top.addView(timeLabel);
        connLabel = Ui.label(this, "Esperando al principal…", 12, 0xFFFFFFFF);
        connLabel.setOnClickListener(v -> connectionDialog());
        top.addView(connLabel, lp(-2, -2, dp(4), 0, dp(4), 0));
        top.addView(Ui.sym(this, "☰", "Menú", this::menu), lp(dp(40), dp(40), dp(4), 0, 0, 0));
        top.addView(new Ui.AeroClose(this, this::askQuit), lp(dp(38), dp(38), dp(6), 0, 0, 0));
        col.addView(top);
        col.addView(buildTimeline(), lp(-1, 0, 0, dp(6), 0, 0));
        ((LinearLayout.LayoutParams) col.getChildAt(1).getLayoutParams()).weight = 1;
        setContentView(root);
    }

    /** Un solo teléfono, parado: visor, reproducción, paneles, herramientas y línea de tiempo. */
    private void buildSolo() {
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.WORK);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(6), dp(6), dp(6), dp(6));
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
        col.addView(buildHead(false));
        col.addView(buildVisor(), new LinearLayout.LayoutParams(-1, 0, 0.34f));
        col.addView(buildPlayer(), lp(-1, dp(46), 0, dp(4), 0, 0));
        View panels = buildPanels();
        col.addView(panels, lp(-1, 0, 0, dp(4), 0, 0));
        ((LinearLayout.LayoutParams) panels.getLayoutParams()).weight = 0.28f;
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(buildTools());
        col.addView(hs, lp(-1, -2, 0, dp(4), 0, 0));
        View t = buildTimeline();
        col.addView(t, lp(-1, 0, 0, dp(4), 0, 0));
        ((LinearLayout.LayoutParams) t.getLayoutParams()).weight = 0.38f;
        setContentView(root);
    }

    private View buildHead(boolean main) {
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(4), 0, dp(4), dp(4));
        docLabel = Ui.label(this, "", 14, 0xFFFFFFFF);
        docLabel.setTypeface(Typeface.DEFAULT_BOLD);
        docLabel.setSingleLine(true);
        docLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        docLabel.setOnClickListener(v -> renameProject());
        head.addView(docLabel, new LinearLayout.LayoutParams(0, -2, 1));
        if (main) {
            connLabel = Ui.label(this, "Buscando el extendido…", 12, 0xFFFFFFFF);
            connLabel.setOnClickListener(v -> {
                if (connected && !stageShown) { askStage(); Ui.toast(this, "Mostrando la línea de tiempo en el extendido…"); }
                else connectionDialog();
            });
            head.addView(connLabel);
            TextView front = Ui.label(this, "⇪ Mesa", 13, 0xFFFFFFFF);
            front.setGravity(Gravity.CENTER);
            front.setPadding(dp(8), 0, dp(8), 0);
            GradientDrawable fb = new GradientDrawable();
            fb.setColor(0x33FFFFFF);
            fb.setStroke(dp(1), 0x66FFFFFF);
            fb.setCornerRadius(dp(8));
            front.setBackground(fb);
            front.setOnClickListener(v -> bringStage());
            head.addView(front, lp(-2, dp(30), dp(8), 0, 0, 0));
        }
        TextView exp = Ui.label(this, "⤓ Exportar", 13, 0xFFFFFFFF);
        exp.setGravity(Gravity.CENTER);
        exp.setTypeface(Typeface.DEFAULT_BOLD);
        exp.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable eb = new GradientDrawable();
        eb.setColor(Ui.ORANGE);
        eb.setCornerRadius(dp(8));
        exp.setBackground(eb);
        exp.setOnClickListener(v -> exportVideo());
        head.addView(exp, lp(-2, dp(30), dp(8), 0, 0, 0));
        head.addView(Ui.sym(this, "☰", "Menú", this::menu), lp(dp(36), dp(34), dp(8), 0, 0, 0));
        head.addView(new Ui.AeroClose(this, this::askQuit), lp(dp(34), dp(34), dp(8), 0, 0, 0));
        return head;
    }

    /** El visor: la vista previa la dibuja el motor (OpenGL) en esta TextureView. */
    private View buildVisor() {
        FrameLayout box = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF121417);
        g.setCornerRadius(dp(12));
        box.setBackground(g);
        box.setClipToOutline(true);
        box.setElevation(dp(6));
        visor = new TextureView(this);
        visor.setOpaque(true);
        visor.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (engine != null) engine.setSurface(new Surface(st), w, h);
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                if (engine != null) engine.resize(w, h);
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (engine != null) engine.clearSurface();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        visor.setOnClickListener(v -> togglePlay());
        box.addView(visor, new FrameLayout.LayoutParams(-1, -1));
        missingLabel = Ui.label(this, "", 12, 0xFFFFFFFF);
        missingLabel.setBackgroundColor(0xAAE53935);
        missingLabel.setPadding(dp(8), dp(4), dp(8), dp(4));
        missingLabel.setVisibility(View.GONE);
        box.addView(missingLabel, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START));
        return box;
    }

    /** Barra de reproducción (como el control de video de ChronOS). */
    private View buildPlayer() {
        LinearLayout b = new LinearLayout(this);
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setPadding(dp(6), dp(4), dp(6), dp(4));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xEE1E2226);
        g.setCornerRadius(dp(14));
        b.setBackground(g);
        b.setElevation(dp(6));
        int s = isSolo() ? dp(38) : dp(42);
        b.addView(round("⏮", "Al comienzo", () -> seek(0, false), false), lp(s, s, 0, 0, dp(4), 0));
        b.addView(round("◀|", "Un cuadro atrás", () -> stepFrame(-1), false), lp(s, s, 0, 0, dp(4), 0));
        playBtn = round("▶", "Reproducir / pausar", this::playCmd, true);
        b.addView(playBtn, lp(s + dp(8), s + dp(8), dp(2), 0, dp(6), 0));
        b.addView(round("|▶", "Un cuadro adelante", () -> stepFrame(1), false), lp(s, s, 0, 0, dp(4), 0));
        b.addView(round("⏭", "Al final", () -> seek(doc.length(), false), false), lp(s, s, 0, 0, dp(4), 0));
        timeLabel = Ui.label(this, "0:00.0 / 0:00.0", isSolo() ? 13 : 15, 0xFFFFFFFF);
        timeLabel.setTypeface(Typeface.MONOSPACE);
        timeLabel.setPadding(dp(8), 0, dp(4), 0);
        timeLabel.setSingleLine(true);
        b.addView(timeLabel, new LinearLayout.LayoutParams(0, -2, 1));
        b.addView(round("✂", "Cortar en el cabezal", this::split, false), lp(s, s, 0, 0, 0, 0));
        return b;
    }

    private TextView round(String sym, String name, Runnable r, boolean red) {
        TextView t = new TextView(this);
        t.setText(sym);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(red ? 20 : 15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(red ? Ui.RED : 0x33FFFFFF);
        t.setBackground(g);
        t.setOnClickListener(v -> r.run());
        t.setOnLongClickListener(v -> { Ui.toast(this, name); return true; });
        t.setContentDescription(name);
        return t;
    }

    /** Herramientas de la línea de tiempo (extendido y un solo teléfono). */
    private View buildTools() {
        LinearLayout b = new LinearLayout(this);
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setPadding(dp(4), dp(3), dp(4), dp(3));
        Ui.panel(b, Ui.orange(this));
        int s = isSolo() ? dp(38) : dp(44);
        tool(b, "◀|", "Un cuadro atrás", () -> stepFrame(-1), s);
        playBtn2 = tool(b, "▶", "Reproducir / pausar", this::playCmd, s);
        tool(b, "|▶", "Un cuadro adelante", () -> stepFrame(1), s);
        tool(b, "✂", "Cortar el clip en el cabezal", this::split, s);
        tool(b, "🗑", "Borrar el clip elegido", this::delSel, s);
        tool(b, "⧉", "Duplicar el clip elegido", this::dupSel, s);
        tool(b, "↶", "Deshacer", () -> request(Proj.op("undo")), s);
        tool(b, "↷", "Rehacer", () -> request(Proj.op("redo")), s);
        tool(b, "🎞", "Agregar videos, fotos o música", this::addMediaCmd, s);
        tool(b, "T", "Agregar un texto en el cabezal", this::addTextCmd, s);
        tool(b, "✨", "Transiciones", this::transitionPicker, s);
        tool(b, "🎨", "Efectos", this::effectPicker, s);
        snapBtn = tool(b, "🧲", "Imán: pega los clips a los bordes y al cabezal", () -> {
            prefs.edit().putBoolean("snap", !snapOn()).apply();
            refreshTools();
        }, s);
        tool(b, "－", "Alejar", () -> tl.zoom(1 / 1.5f), s);
        tool(b, "＋", "Acercar", () -> tl.zoom(1.5f), s);
        tool(b, "⤢", "Ver todo el video", () -> tl.fitAll(), s);
        tool(b, "≡＋", "Agregar una pista", () -> addTrackDialog(0), s);
        return b;
    }

    private TextView tool(LinearLayout b, String sym, String name, Runnable r, int s) {
        TextView t = Ui.sym(this, sym, name, r);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(isSolo() ? 16 : 19);
        b.addView(t, lp(s + (sym.length() > 1 && !sym.startsWith("🎞") ? dp(8) : 0), s, dp(2), 0, dp(2), 0));
        return t;
    }

    private View buildTimeline() {
        tl = new TimelineView(this, this);
        FrameLayout box = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF23272B);
        g.setCornerRadius(dp(12));
        box.setBackground(g);
        box.setClipToOutline(true);
        box.setElevation(dp(6));
        box.addView(tl, new FrameLayout.LayoutParams(-1, -1));
        return box;
    }

    /** Pestañas: Medios (biblioteca) y Propiedades (del clip elegido). */
    private View buildPanels() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(6), dp(6), dp(6), dp(6));
        Ui.panel(p, Ui.glass(this));
        LinearLayout tabsRow = new LinearLayout(this);
        TextView t1 = tab("🎞 Medios"), t2 = tab("⚙ Propiedades");
        tabsRow.addView(t1, new LinearLayout.LayoutParams(0, dp(32), 1));
        tabsRow.addView(t2, lp(0, dp(32), dp(6), 0, 0, 0));
        ((LinearLayout.LayoutParams) t2.getLayoutParams()).weight = 1;
        p.addView(tabsRow);
        tabs = new TextView[]{t1, t2};
        FrameLayout content = new FrameLayout(this);
        ScrollView ms = new ScrollView(this);
        mediaBox = new LinearLayout(this);
        mediaBox.setOrientation(LinearLayout.VERTICAL);
        ms.addView(mediaBox);
        ScrollView ps = new ScrollView(this);
        propsBox = new LinearLayout(this);
        propsBox.setOrientation(LinearLayout.VERTICAL);
        ps.addView(propsBox);
        content.addView(ms, new FrameLayout.LayoutParams(-1, -1));
        content.addView(ps, new FrameLayout.LayoutParams(-1, -1));
        mediaScroll = ms;
        propsScroll = ps;
        p.addView(content, lp(-1, 0, 0, dp(6), 0, 0));
        ((LinearLayout.LayoutParams) content.getLayoutParams()).weight = 1;
        t1.setOnClickListener(v -> showTab(0));
        t2.setOnClickListener(v -> showTab(1));
        showTab(0);
        return p;
    }

    private TextView tab(String name) {
        TextView t = Ui.label(this, name, 13, Ui.INK);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private int tabNow;

    private void showTab(int i) {
        if (tabs == null) return;
        tabNow = i;
        mediaScroll.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
        propsScroll.setVisibility(i == 1 ? View.VISIBLE : View.GONE);
        for (int k = 0; k < 2; k++) {
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(16));
            g.setColor(k == i ? Ui.ORANGE : 0x14000000);
            tabs[k].setBackground(g);
            tabs[k].setTextColor(k == i ? 0xFFFFFFFF : Ui.INK);
        }
    }

    private void keepClearOfCutout(final View v) {
        if (v == null) return;
        final int bl = v.getPaddingLeft(), bt = v.getPaddingTop(), br = v.getPaddingRight(), bb = v.getPaddingBottom();
        v.setOnApplyWindowInsetsListener((view, in) -> {
            int l = 0, t = 0, r = 0, b = 0;
            android.view.DisplayCutout dc = in.getDisplayCutout();
            if (dc != null) { l = dc.getSafeInsetLeft(); t = dc.getSafeInsetTop(); r = dc.getSafeInsetRight(); b = dc.getSafeInsetBottom(); }
            if (isSolo()) t = Math.max(t, dp(28));
            view.setPadding(bl + l, bt + t, br + r, bb + b);
            return in;
        });
        v.requestApplyInsets();
    }

    private static LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    // ================================================================ TimelineView.Host
    @Override public Proj proj() { return doc; }
    @Override public long playhead() { return playhead; }
    @Override public String selected() { return sel; }
    @Override public boolean snapOn() { return prefs.getBoolean("snap", true); }

    @Override public void seek(long ms, boolean scrub) {
        if (playing && owner()) togglePlay();
        playhead = Math.max(0, Math.min(ms, Math.max(doc.length(), 0)));
        if (owner()) {
            if (engine != null) engine.show(playhead, scrub);
            if (scrub && prefs.getBoolean("scrubSnd", true)) scrubber.play(Audio.plan(this, doc, false), playhead, 1000 / doc.fps + 40);
        }
        sendState(scrub);
        refreshTime();
    }

    @Override public void select(String id) {
        if (id != null && id.equals(sel)) return;
        sel = id;
        sendState();
        if (tl != null) tl.invalidate();
        refreshProps();
        if (id != null && tabs != null && isSolo()) showTab(1);
    }

    @Override public void request(JSONObject op) {
        if (owner()) applyOwner(op);
        else send("deReq", "o", op);
    }

    private void applyOwner(JSONObject op) {
        if (!doc.apply(op)) return;
        if (isView()) send("de", "o", op);
        docChanged();
    }

    private void sendState() { sendState(false); }

    /** sc: la aguja se está arrastrando (el principal muestra cuadros rápidos). */
    private void sendState(boolean scrub) {
        if (isSolo()) return;
        send("deState", "ms", playhead, "sel", sel == null ? "" : sel, "sc", scrub);
    }

    // ================================================================ cambios del proyecto
    private void docChanged() {
        if (sel != null && doc.clip(sel) == null) sel = null;
        if (owner()) {
            if (engine != null) {
                engine.setProject(doc.copy());
                if (playing) { engine.stop(); engine.play(playhead, Audio.plan(this, doc, false)); }
            }
            saveSoon();
            markFileDirty();
        }
        refreshAll();
    }

    private void refreshAll() {
        if (tl != null) tl.invalidate();
        refreshTime();
        refreshProps();
        refreshMedia();
        refreshTools();
        refreshConn();
        if (docLabel != null) docLabel.setText(doc.name + (fileDirty ? " •" : prefs.getString("docUri", null) != null ? " ✓" : ""));
    }

    private void refreshTime() {
        long len = doc.length();
        String now = Media.time(playhead) + " · c" + frameOf(playhead);
        if (timeLabel != null) timeLabel.setText(isEdit() ? now : now + " / " + Media.time(len));
        if (scrubBar != null) {
            int max = Math.max(1, frameOf(len));
            if (scrubBar.getMax() != max) scrubBar.setMax(max);
            scrubBar.setProgress(frameOf(playhead));
        }
        // la aguja siempre a la vista (también cuando la mueve el otro teléfono)
        if (tl != null) tl.follow();
    }

    /** Número de cuadro de un instante (0 = el primero). */
    private int frameOf(long ms) { return (int) (Math.max(0, ms) * doc.fps / 1000); }

    /** Comienzo del cuadro f (se redondea hacia arriba para no caer en el cuadro anterior). */
    private long frameMs(int f) { return (f * 1000L + doc.fps - 1) / doc.fps; }

    /** Avanza o retrocede un cuadro exacto. */
    private void stepFrame(int d) { seek(frameMs(Math.max(0, frameOf(playhead) + d)), false); }

    private void refreshTools() {
        String s = playing ? "⏸" : "▶";
        if (playBtn != null) playBtn.setText(s);
        if (playBtn2 != null) playBtn2.setText(s);
        if (snapBtn != null) snapBtn.setAlpha(snapOn() ? 1f : 0.4f);
    }

    private void refreshConn() {
        if (connLabel == null) return;
        if (isView()) connLabel.setText(connected ? (stageShown ? "● Línea de tiempo a la vista" : "● Conectado (toca para mostrarla)") : "○ Buscando el extendido…");
        else if (isEdit()) connLabel.setText(connected ? "● Conectado" : "○ Esperando al principal…");
    }

    // ================================================================ reproducir
    private void playCmd() {
        if (isEdit()) { send("deCmd", "c", "play"); return; }
        togglePlay();
    }

    private void togglePlay() {
        if (engine == null) return;
        if (playing) {
            playing = false;
            engine.stop();
            engine.show(playhead);
            send("dePlay", "on", false, "ms", playhead);
        } else {
            long len = doc.length();
            if (len <= 0) { Ui.toast(this, "Primero agrega un video o una foto"); return; }
            if (playhead >= len - 50) playhead = 0;
            playing = true;
            engine.play(playhead, Audio.plan(this, doc, false));
            send("dePlay", "on", true, "ms", playhead);
        }
        refreshTools();
        refreshTime();
    }

    private long lastTickSent;

    @Override public void onTime(long ms, boolean nowPlaying) {
        playhead = ms;
        if (!nowPlaying && playing) {
            playing = false;
            send("dePlay", "on", false, "ms", ms);
            refreshTools();
        }
        long now = System.currentTimeMillis();
        if (nowPlaying && now - lastTickSent > 100) { lastTickSent = now; send("deTick", "ms", ms); }
        refreshTime();
    }

    // ================================================================ editar
    private Proj.Clip clipUnderHead() {
        Proj.Clip c = doc.clip(sel);
        if (c != null && playhead > c.at && playhead < c.end()) return c;
        // si no hay uno elegido: el de más arriba bajo el cabezal (video primero)
        for (Proj.Track t : doc.tracks) {
            if (t.audio()) continue;
            for (Proj.Clip k : t.clips) if (playhead > k.at && playhead < k.end()) return k;
        }
        for (Proj.Track t : doc.tracks) for (Proj.Clip k : t.clips) if (playhead > k.at && playhead < k.end()) return k;
        return null;
    }

    private void split() {
        Proj.Clip c = clipUnderHead();
        if (c == null) { Ui.toast(this, "Pon el cabezal sobre un clip para cortarlo"); return; }
        request(Proj.op("split", "id", c.id, "t", playhead, "nid", Proj.newId("c")));
    }

    private void delSel() {
        if (sel == null) { Ui.toast(this, "Toca un clip para elegirlo"); return; }
        request(Proj.op("del", "id", sel));
    }

    private void dupSel() {
        if (sel == null) { Ui.toast(this, "Toca un clip para elegirlo"); return; }
        request(Proj.op("dup", "id", sel, "nid", Proj.newId("c")));
    }

    private void addMediaCmd() {
        if (isEdit()) { send("deCmd", "c", "pick"); Ui.toast(this, "Elige los archivos en el principal"); return; }
        pickMedia();
    }

    private void addTextCmd() {
        if (isEdit()) { send("deCmd", "c", "text"); return; }
        addText();
    }

    /** Órdenes que el extendido le pide al principal. */
    private void cmd(String c) {
        switch (c) {
            case "play": togglePlay(); break;
            case "pick": pickMedia(); break;
            case "text": addText(); break;
            case "props": showTab(1); break;
            case "export": exportVideo(); break;
        }
    }

    /** Índice de la pista de ese tipo (de abajo hacia arriba) con el tramo libre; -1 si no hay. */
    private int freeTrack(String kind, long at, long len) {
        for (int i = doc.tracks.size() - 1; i >= 0; i--) {
            Proj.Track t = doc.tracks.get(i);
            if (t.k.equals(kind) && doc.free(i, at, len, null)) return i;
        }
        return -1;
    }

    /** La pista principal de un tipo: la de más abajo. */
    private int mainTrack(String kind) {
        for (int i = doc.tracks.size() - 1; i >= 0; i--) if (doc.tracks.get(i).k.equals(kind)) return i;
        return -1;
    }

    /** Pone un medio en la línea de tiempo (solo el dueño). where: 0 al final, 1 en el cabezal. */
    private void placeMedia(Proj.Media m, int where) {
        String kind = Proj.trackKind(m);
        long len = m.isImage() ? (m.gif ? gifLen(m) : 4000) : Math.max(100, m.dur);
        int tr;
        long at;
        if (where == 0) {
            tr = mainTrack(kind);
            if (tr < 0) { applyOwner(Proj.op("trackAdd", "k", kind)); tr = mainTrack(kind); }
            at = doc.end(tr);
        } else {
            at = playhead;
            tr = freeTrack(kind, at, len);
            if (tr < 0) { // pista nueva: video arriba de los videos, audio abajo
                applyOwner(Proj.op("trackAdd", "k", kind, "at", "a".equals(kind) ? doc.tracks.size() : firstOfKind("v")));
                tr = freeTrack(kind, at, len);
            }
        }
        if (tr < 0) return;
        Proj.Clip c = new Proj.Clip();
        c.id = Proj.newId("c");
        c.m = m.id;
        c.at = at;
        c.len = len;
        try { applyOwner(Proj.op("add", "tr", tr, "c", c.toJson())); } catch (JSONException ignored) { }
        select(c.id);
    }

    private int firstOfKind(String k) {
        for (int i = 0; i < doc.tracks.size(); i++) if (doc.tracks.get(i).k.equals(k)) return i;
        return 0;
    }

    private void addText() {
        long len = 3000;
        int tr = freeTrack("t", playhead, len);
        if (tr < 0) { applyOwner(Proj.op("trackAdd", "k", "t", "at", 0)); tr = freeTrack("t", playhead, len); }
        if (tr < 0) return;
        Proj.Clip c = new Proj.Clip();
        c.id = Proj.newId("c");
        c.at = playhead;
        c.len = len;
        c.tx = "Escribe tu texto";
        c.y = 0.82f;
        c.fi = 300;
        c.fo = 300;
        try { applyOwner(Proj.op("add", "tr", tr, "c", c.toJson())); } catch (JSONException ignored) { }
        select(c.id);
        showTab(1);
        editText(c.id);
    }

    // ================================================================ duración de fotos, GIF y textos
    /** Largo inicial de un GIF: vueltas enteras, al menos 3 s. */
    private static long gifLen(Proj.Media m) {
        long d = Math.max(50, m.dur);
        return d * Math.max(1, (3000 + d - 1) / d);
    }

    private static String loops(Proj.Clip c, Proj.Media m) {
        float n = c.len / (float) Math.max(1, m.dur);
        return Math.abs(n - Math.round(n)) < 0.02f ? Math.round(n) + (Math.round(n) == 1 ? " vuelta" : " vueltas")
                : String.format(Locale.ROOT, "%.1f vueltas", n);
    }

    /** Cuánto dura una foto, un GIF (por vueltas o por segundos) o un texto. Lo que sigue en la pista se corre. */
    private void durationDialog(final String id) {
        final Proj.Clip c = doc.clip(id);
        if (c == null) return;
        final Proj.Media m = doc.media(c.m);
        final ArrayList<Long> lens = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        if (m != null && m.gif) {
            for (int n : new int[]{1, 2, 3, 5, 10, 20}) {
                lens.add(m.dur * n);
                names.add("Repetir " + n + (n == 1 ? " vez" : " veces") + " (" + Media.time(m.dur * n) + ")");
            }
        }
        for (int sec : new int[]{2, 3, 5, 8, 10, 15, 30, 60}) { lens.add(sec * 1000L); names.add(sec + " segundos"); }
        names.add("Otra duración (en segundos)…");
        dialog().setTitle("¿Cuánto dura? (ahora " + Media.time(c.len) + ")")
                .setItems(names.toArray(new String[0]), (d, w) -> {
                    if (w < lens.size()) setLen(id, lens.get(w));
                    else askText("Segundos que dura", String.valueOf(c.len / 1000.0), s -> {
                        try { setLen(id, Math.round(Double.parseDouble(s.replace(',', '.')) * 1000)); }
                        catch (Exception e) { Ui.toast(this, "Escribe un número, por ejemplo 7 o 2,5"); }
                    });
                }).show();
    }

    private void setLen(String id, long len) {
        request(Proj.op("set", "id", id, "len", Math.max(100, len), "rip", true));
    }

    // ================================================================ transiciones y efectos (los dos teléfonos)
    /** El clip elegido o, si no hay, el de video bajo el cabezal. */
    private Proj.Clip target() {
        Proj.Clip c = doc.clip(sel);
        if (c == null) { c = clipUnderHead(); if (c != null) select(c.id); }
        if (c == null) Ui.toast(this, "Toca un clip en la línea de tiempo (o pon el cabezal sobre uno)");
        return c;
    }

    /** Transición de entrada del clip (como en VideoPad: se ve al pasar del clip anterior a este). */
    private void transitionPicker() {
        final Proj.Clip c = target();
        if (c == null) return;
        final int tr = doc.trackOf(c.id);
        String[] items = new String[Comp.TRANSITIONS.length + 1];
        for (int i = 0; i < Comp.TRANSITIONS.length; i++) items[i] = (i == c.tr ? "✓ " : "    ") + Comp.TRANSITIONS[i];
        items[items.length - 1] = "⧉ Usar la de este clip en toda la pista";
        dialog().setTitle("Transición de entrada")
                .setItems(items, (d, w) -> {
                    if (w < Comp.TRANSITIONS.length) {
                        if (w == 0) set(c.id, "tr", 0);
                        else durationPicker(c.id, w);
                        return;
                    }
                    if (c.tr == 0) { Ui.toast(this, "Este clip no tiene transición"); return; }
                    for (Proj.Clip k : doc.tracks.get(tr).clips)
                        if (k != c && doc.before(tr, k) != null) request(Proj.op("set", "id", k.id, "tr", c.tr, "td", c.td));
                    Ui.toast(this, "Listo: \"" + Comp.TRANSITIONS[c.tr] + "\" entre todos los clips de la pista");
                }).show();
    }

    private void durationPicker(final String id, final int tr) {
        final long[] ms = {300, 500, 800, 1000, 1500, 2000, 3000};
        String[] names = {"Muy rápida (0,3 s)", "Rápida (0,5 s)", "Normal (0,8 s)", "1 s", "1,5 s", "2 s", "Lenta (3 s)"};
        dialog().setTitle(Comp.TRANSITIONS[tr] + ": ¿cuánto dura?")
                .setItems(names, (d, w) -> {
                    request(Proj.op("set", "id", id, "tr", tr, "td", ms[w]));
                    if (doc.before(doc.trackOf(id), doc.clip(id)) == null && tr != 1 && tr != 4 && tr != 5)
                        Ui.toast(this, "Tip: se luce más si el clip va pegado justo después de otro");
                }).show();
    }

    private void effectPicker() {
        final Proj.Clip c = target();
        if (c == null) return;
        Proj.Media m = doc.media(c.m);
        if (m != null && m.isAudio()) { Ui.toast(this, "Los efectos son para videos, fotos y textos"); return; }
        String[] items = new String[Comp.EFFECTS.length + 2];
        for (int i = 0; i < Comp.EFFECTS.length; i++) items[i] = (i == c.fx ? "✓ " : "    ") + Comp.EFFECTS[i];
        items[Comp.EFFECTS.length] = "🎥 Movimiento de cámara…" + (c.kb > 0 ? " (" + Comp.MOTIONS[c.kb] + ")" : "");
        items[Comp.EFFECTS.length + 1] = "⟲ Quitar todos los efectos y el color";
        dialog().setTitle("Efectos")
                .setItems(items, (d, w) -> {
                    if (w < Comp.EFFECTS.length) set(c.id, "fx", w);
                    else if (w == Comp.EFFECTS.length) {
                        String[] mo = new String[Comp.MOTIONS.length];
                        for (int i = 0; i < mo.length; i++) mo[i] = (i == c.kb ? "✓ " : "    ") + Comp.MOTIONS[i];
                        dialog().setTitle("Movimiento de cámara").setItems(mo, (a, b) -> set(c.id, "kb", b)).show();
                    } else request(Proj.op("set", "id", c.id, "fx", 0, "kb", 0, "br", 0, "ct", 1, "sa", 1));
                }).show();
    }

    // ================================================================ menús de clip y pista (los dos teléfonos)
    @Override public void clipMenu(final String id) {
        final Proj.Clip c = doc.clip(id);
        if (c == null) return;
        final Proj.Media m = doc.media(c.m);
        ArrayList<String> items = new ArrayList<>();
        final ArrayList<Runnable> acts = new ArrayList<>();
        items.add("✂ Cortar en el cabezal"); acts.add(() -> {
            if (playhead <= c.at || playhead >= c.end()) Ui.toast(this, "El cabezal no está sobre este clip");
            else request(Proj.op("split", "id", id, "t", playhead, "nid", Proj.newId("c")));
        });
        items.add("⧉ Duplicar"); acts.add(() -> request(Proj.op("dup", "id", id, "nid", Proj.newId("c"))));
        items.add("🗑 Borrar"); acts.add(() -> request(Proj.op("del", "id", id)));
        items.add("🗑 Borrar y juntar lo que sigue"); acts.add(() -> request(Proj.op("rdel", "id", id)));
        items.add("✨ Transición…"); acts.add(this::transitionPicker);
        if (m == null || !m.isAudio()) { items.add("🎨 Efectos…"); acts.add(this::effectPicker); }
        items.add("⚙ Propiedades"); acts.add(() -> { if (isEdit()) send("deCmd", "c", "props"); else showTab(1); });
        if (m != null && m.au) {
            items.add(c.v > 0 ? "🔇 Silenciar este clip" : "🔊 Devolverle el sonido");
            acts.add(() -> request(Proj.op("set", "id", id, "v", c.v > 0 ? 0 : 1)));
        }
        if (m == null) { items.add("✎ Editar el texto"); acts.add(() -> editText(id)); }
        if (m == null || m.isImage()) { items.add("⏱ Cambiar la duración…"); acts.add(() -> durationDialog(id)); }
        items.add("⇤ Llevar el cabezal al comienzo del clip"); acts.add(() -> seek(c.at, false));
        dialog().setTitle(m != null ? m.name : "Texto")
                .setItems(items.toArray(new String[0]), (d, w) -> acts.get(w).run()).show();
    }

    @Override public void trackMenu(final int i) {
        if (i < 0 || i >= doc.tracks.size()) return;
        final Proj.Track t = doc.tracks.get(i);
        ArrayList<String> items = new ArrayList<>();
        final ArrayList<Runnable> acts = new ArrayList<>();
        items.add("Renombrar"); acts.add(() -> askText("Nombre de la pista", t.name, s -> request(Proj.op("trackSet", "i", i, "name", s))));
        if (!t.text()) { items.add(t.mute ? "🔊 Activar el sonido" : "🔇 Silenciar la pista"); acts.add(() -> request(Proj.op("trackSet", "i", i, "mute", !t.mute))); }
        if (!t.audio()) { items.add(t.hide ? "◉ Mostrar la pista" : "◌ Ocultar la pista"); acts.add(() -> request(Proj.op("trackSet", "i", i, "hide", !t.hide))); }
        if (!t.text()) { items.add("Volumen de la pista…"); acts.add(() -> trackVolume(i)); }
        if (i > 0) { items.add("↑ Subir"); acts.add(() -> request(Proj.op("trackMove", "i", i, "to", i - 1))); }
        if (i < doc.tracks.size() - 1) { items.add("↓ Bajar"); acts.add(() -> request(Proj.op("trackMove", "i", i, "to", i + 1))); }
        items.add("Agregar una pista…"); acts.add(() -> addTrackDialog(i));
        items.add("Borrar la pista"); acts.add(() -> {
            if (t.clips.isEmpty()) request(Proj.op("trackDel", "i", i));
            else dialog().setMessage("La pista \"" + t.name + "\" tiene " + t.clips.size() + " clips. ¿Borrarla con todo?")
                    .setPositiveButton("Borrar", (d, w) -> request(Proj.op("trackDel", "i", i)))
                    .setNegativeButton("Cancelar", null).show();
        });
        dialog().setTitle(t.name).setItems(items.toArray(new String[0]), (d, w) -> acts.get(w).run()).show();
    }

    private void addTrackDialog(final int at) {
        dialog().setTitle("Agregar una pista")
                .setItems(new String[]{"🎞 De video y fotos (va encima)", "T De texto", "♪ De audio y música"}, (d, w) -> {
                    String k = w == 0 ? "v" : w == 1 ? "t" : "a";
                    int pos = "a".equals(k) ? doc.tracks.size() : Math.min(at, doc.tracks.size());
                    request(Proj.op("trackAdd", "k", k, "at", pos, "id", Proj.newId("p")));
                }).show();
    }

    private void trackVolume(final int i) {
        final Proj.Track t = doc.tracks.get(i);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), 0);
        final TextView lab = Ui.label(this, Math.round(t.vol * 100) + " %", 15, Ui.INK);
        box.addView(lab);
        final SeekBar sb = new SeekBar(this);
        sb.setMax(200);
        sb.setProgress(Math.round(t.vol * 100));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean u) { lab.setText(v + " %"); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        box.addView(sb);
        dialog().setTitle("Volumen de " + t.name).setView(box)
                .setPositiveButton("Listo", (d, w) -> request(Proj.op("trackSet", "i", i, "vol", sb.getProgress() / 100.0)))
                .setNegativeButton("Cancelar", null).show();
    }

    interface Txt { void ok(String s); }

    private void askText(String title, String start, final Txt ok) {
        final EditText e = new EditText(this);
        e.setText(start);
        e.setSelectAllOnFocus(true);
        FrameLayout f = new FrameLayout(this);
        f.setPadding(dp(20), dp(8), dp(20), 0);
        f.addView(e);
        dialog().setTitle(title).setView(f)
                .setPositiveButton("Listo", (d, w) -> { String s = e.getText().toString().trim(); if (!s.isEmpty()) ok.ok(s); })
                .setNegativeButton("Cancelar", null).show();
    }

    private void editText(final String id) {
        final Proj.Clip c = doc.clip(id);
        if (c == null) return;
        final EditText e = new EditText(this);
        e.setText(c.tx);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        e.setMinLines(2);
        e.setSelectAllOnFocus(true);
        FrameLayout f = new FrameLayout(this);
        f.setPadding(dp(20), dp(8), dp(20), 0);
        f.addView(e);
        dialog().setTitle("Texto").setView(f)
                .setPositiveButton("Listo", (d, w) -> {
                    String s = e.getText().toString();
                    if (!s.trim().isEmpty()) request(Proj.op("set", "id", id, "tx", s));
                })
                .setNegativeButton("Cancelar", null).show();
    }

    private void renameProject() {
        askText("Nombre del video", doc.name, s -> request(Proj.op("cfg", "name", s)));
    }

    // ================================================================ biblioteca de medios (principal / solo)
    private int pickWhere;

    private void pickMedia() {
        if (!owner()) return;
        dialog().setTitle("¿Dónde los pongo?")
                .setItems(new String[]{"Al final del video (uno tras otro)", "En el cabezal", "Solo en la biblioteca"}, (d, w) -> {
                    pickWhere = w;
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "image/*", "audio/*"});
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    try { startActivityForResult(i, 41); } catch (Exception e) { Ui.toast(this, "No hay selector de archivos"); }
                }).show();
    }

    private int importing;

    private void importUris(ArrayList<Uri> list) {
        if (list.isEmpty()) return;
        // uno tras otro, en el orden elegido (así quedan en ese orden en la línea de tiempo)
        final Uri u = list.remove(0);
        importing++;
        refreshMedia();
        Media.importUri(this, u, (m, err) -> {
            importing--;
            if (m == null) Ui.toast(this, "No se pudo agregar: " + err);
            else {
                applyOwner(Proj.op("media", "m", mj(m)));
                if (isView()) Media.send(this, m.id);
                if (pickWhere < 2) placeMedia(m, pickWhere);
            }
            refreshMedia();
            importUris(list);
        });
    }

    private static JSONObject mj(Proj.Media m) {
        try { return m.toJson(); } catch (JSONException e) { return new JSONObject(); }
    }

    private void refreshMedia() {
        if (mediaBox == null) return;
        mediaBox.removeAllViews();
        LinearLayout row = new LinearLayout(this);
        row.addView(pill("＋ Video, foto o música", Ui.ORANGE, 0xFFFFFFFF, this::pickMedia), new LinearLayout.LayoutParams(0, dp(38), 1));
        row.addView(pill("＋ Texto", 0xFF8E44AD, 0xFFFFFFFF, this::addText), lp(-2, dp(38), dp(6), 0, 0, 0));
        mediaBox.addView(row);
        LinearLayout row2 = new LinearLayout(this);
        row2.addView(pill("✨ Transiciones", Ui.BLUE, 0xFFFFFFFF, this::transitionPicker), new LinearLayout.LayoutParams(0, dp(38), 1));
        row2.addView(pill("🎨 Efectos", Ui.GREEN, 0xFFFFFFFF, this::effectPicker), lp(0, dp(38), dp(6), 0, 0, 0));
        ((LinearLayout.LayoutParams) row2.getChildAt(1).getLayoutParams()).weight = 1;
        mediaBox.addView(row2, lp(-1, -2, 0, dp(6), 0, 0));
        if (importing > 0) {
            LinearLayout w = new LinearLayout(this);
            w.setGravity(Gravity.CENTER_VERTICAL);
            w.setPadding(0, dp(8), 0, 0);
            w.addView(new ProgressBar(this), new LinearLayout.LayoutParams(dp(26), dp(26)));
            w.addView(Ui.label(this, "  Preparando " + importing + " archivo(s)…", 13, Ui.INK));
            mediaBox.addView(w);
        }
        if (doc.media.isEmpty() && importing == 0) {
            TextView h = Ui.label(this, "\nAgrega tus videos, fotos y música. Quedan aquí, en la biblioteca, y en la línea de tiempo.\n\n"
                    + "Tócalos para ponerlos otra vez en el video.", 13, 0xFF555555);
            mediaBox.addView(h);
            return;
        }
        for (final Proj.Media m : doc.media) mediaBox.addView(mediaCard(m), lp(-1, dp(58), 0, dp(6), 0, 0));
    }

    private View mediaCard(final Proj.Media m) {
        LinearLayout c = new LinearLayout(this);
        c.setGravity(Gravity.CENTER_VERTICAL);
        c.setPadding(dp(4), dp(4), dp(8), dp(4));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x10000000);
        g.setCornerRadius(dp(10));
        c.setBackground(g);
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        android.graphics.Bitmap b = Media.thumb(this, m.id);
        if (b != null && m.tn > 0) {
            int tw = b.getWidth() / m.tn;
            int idx = m.tn / 2;
            try { iv.setImageBitmap(android.graphics.Bitmap.createBitmap(b, idx * tw, 0, tw, b.getHeight())); } catch (Exception ignored) { }
        } else {
            iv.setBackgroundColor(m.isAudio() ? Ui.GREEN : 0xFF263238);
        }
        c.addView(iv, new LinearLayout.LayoutParams(dp(80), -1));
        LinearLayout tx = new LinearLayout(this);
        tx.setOrientation(LinearLayout.VERTICAL);
        tx.setPadding(dp(8), 0, 0, 0);
        TextView n = Ui.label(this, (m.isAudio() ? "♪ " : m.isImage() ? "🖼 " : "🎞 ") + m.name, 13, Ui.INK);
        n.setSingleLine(true);
        n.setEllipsize(android.text.TextUtils.TruncateAt.END);
        n.setTypeface(Typeface.DEFAULT_BOLD);
        tx.addView(n);
        String info = m.gif ? "GIF · una vuelta dura " + Media.time(m.dur) : m.isImage() ? "Foto · " + m.w + "×" + m.h : Media.time(m.dur) + (m.isVideo() ? " · " + m.w + "×" + m.h : "")
                + (m.isVideo() && !m.au ? " · sin sonido" : "");
        tx.addView(Ui.label(this, info, 11, 0xFF666666));
        c.addView(tx, new LinearLayout.LayoutParams(0, -2, 1));
        c.setOnClickListener(v -> dialog().setTitle(m.name)
                .setItems(new String[]{"Agregar al final del video", "Agregar en el cabezal", "Quitar de la biblioteca (y de la línea de tiempo)"}, (d, w) -> {
                    if (w < 2) placeMedia(m, w);
                    else dialog().setMessage("¿Quitar \"" + m.name + "\" del proyecto? Tu archivo no se borra.")
                            .setPositiveButton("Quitar", (a, bb) -> request(Proj.op("mediaDel", "id", m.id)))
                            .setNegativeButton("Cancelar", null).show();
                }).show());
        return c;
    }

    private TextView pill(String s, int bg, int fg, Runnable r) {
        TextView t = Ui.label(this, s, 13, fg);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(10));
        t.setBackground(g);
        t.setOnClickListener(v -> r.run());
        return t;
    }

    /** Si el proyecto tiene archivos que ya no se pueden leer (borrados o de otro teléfono), avisa. */
    private void checkMissing() {
        if (missingLabel == null) return;
        final ArrayList<Proj.Media> list = new ArrayList<>(doc.media);
        new Thread(() -> {
            int n = 0;
            for (Proj.Media m : list) if (!Media.readable(this, m)) n++;
            final int fn = n;
            ui.post(() -> {
                missingLabel.setText("Faltan " + fn + " archivo(s): ya no están en el teléfono");
                missingLabel.setVisibility(fn > 0 ? View.VISIBLE : View.GONE);
            });
        }, "de-revisar").start();
    }

    // ================================================================ propiedades del clip elegido
    private String propsFor;
    private int propsVersion = -1;

    private void refreshProps() {
        if (propsBox == null) return;
        // no rehacer el panel si no cambió nada (así no se pierde lo que se está tocando)
        if (java.util.Objects.equals(propsFor, sel) && propsVersion == doc.version) return;
        propsFor = sel;
        propsVersion = doc.version;
        propsBox.removeAllViews();
        final Proj.Clip c = doc.clip(sel);
        if (c == null) { projectProps(); return; }
        final Proj.Media m = doc.media(c.m);
        final String id = c.id;
        boolean visual = m == null || m.isVideo() || m.isImage();
        TextView title = Ui.label(this, (m == null ? "T Texto" : m.isAudio() ? "♪ " + m.name : (m.isImage() ? "🖼 " : "🎞 ") + m.name), 15, Ui.INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        propsBox.addView(title);
        propsBox.addView(Ui.label(this, "Empieza en " + Media.time(c.at) + " · dura " + Media.time(c.len), 12, 0xFF666666));

        if (m == null) {
            section("Texto");
            propsBox.addView(pill("✎ Editar el texto", Ui.ORANGE, 0xFFFFFFFF, () -> editText(id)), lp(-1, dp(36), 0, dp(4), 0, 0));
            slider("Tamaño de letra", 2, 30, Math.round(c.ts * 100), v -> v + " %", v -> set(id, "ts", v / 100.0));
            colorRow(c.tc, col -> set(id, "tc", col));
            chips(new String[]{"Sin fondo", "Con fondo"}, c.tb ? 1 : 0, i -> set(id, "tb", i == 1));
        }
        if (visual) {
            section("Posición y tamaño");
            if (m != null) {
                String[] names = {"Completa", "↖", "↗", "↙", "↘", "◧ Mitad", "◨ Mitad"};
                final float[][] pos = {{0.5f, 0.5f, 1f}, {0.22f, 0.22f, 0.4f}, {0.78f, 0.22f, 0.4f}, {0.22f, 0.78f, 0.4f},
                        {0.78f, 0.78f, 0.4f}, {0.25f, 0.5f, 0.5f}, {0.75f, 0.5f, 0.5f}};
                chips(names, -1, i -> request(Proj.op("set", "id", id, "x", pos[i][0], "y", pos[i][1], "s", pos[i][2], "r", 0)));
            }
            slider("Tamaño", 5, 300, Math.round(c.s * 100), v -> v + " %", v -> set(id, "s", v / 100.0));
            slider("Horizontal", 0, 100, Math.round(c.x * 100), v -> v + " %", v -> set(id, "x", v / 100.0));
            slider("Vertical", 0, 100, Math.round(c.y * 100), v -> v + " %", v -> set(id, "y", v / 100.0));
            slider("Giro", -180, 180, Math.round(c.r), v -> v + "°", v -> set(id, "r", v));
            slider("Opacidad", 0, 100, Math.round(c.o * 100), v -> v + " %", v -> set(id, "o", v / 100.0));
        }
        if (m != null && !m.isAudio()) {
            section("Efecto");
            chips(Comp.EFFECTS, c.fx, i -> set(id, "fx", i));
            section("Movimiento de cámara");
            chips(Comp.MOTIONS, c.kb, i -> set(id, "kb", i));
            section("Color");
            slider("Brillo", -100, 100, Math.round(c.br * 100), v -> v + "", v -> set(id, "br", v / 100.0));
            slider("Contraste", 0, 200, Math.round(c.ct * 100), v -> v + " %", v -> set(id, "ct", v / 100.0));
            slider("Saturación", 0, 200, Math.round(c.sa * 100), v -> v + " %", v -> set(id, "sa", v / 100.0));
            propsBox.addView(pill("Volver al color original", 0x22000000, Ui.INK,
                    () -> request(Proj.op("set", "id", id, "fx", 0, "br", 0, "ct", 1, "sa", 1))), lp(-1, dp(32), 0, dp(4), 0, 0));
        }
        if (visual) {
            section("Transición de entrada");
            chips(Comp.TRANSITIONS, c.tr, i -> set(id, "tr", i));
            if (c.tr > 0) slider("Duración", 2, 30, (int) (c.td / 100), v -> String.format(Locale.ROOT, "%.1f s", v / 10f), v -> set(id, "td", v * 100));
        }
        if (m == null || m.isImage()) {
            section("Duración");
            propsBox.addView(pill("⏱ " + Media.time(c.len) + (m != null && m.gif ? " · " + loops(c, m) : "") + "  (cambiar)",
                    0x22000000, Ui.INK, () -> durationDialog(id)), lp(-1, dp(34), 0, dp(4), 0, 0));
        }
        section(m != null && m.isAudio() ? "Fundidos del sonido" : "Fundidos");
        slider("Al comenzar", 0, 50, (int) (c.fi / 100), v -> String.format(Locale.ROOT, "%.1f s", v / 10f), v -> set(id, "fi", v * 100));
        slider("Al terminar", 0, 50, (int) (c.fo / 100), v -> String.format(Locale.ROOT, "%.1f s", v / 10f), v -> set(id, "fo", v * 100));
        if (m != null && m.au) {
            section("Sonido");
            slider("Volumen", 0, 200, Math.round(c.v * 100), v -> v + " %", v -> set(id, "v", v / 100.0));
        }
        section("Clip");
        LinearLayout row = new LinearLayout(this);
        row.addView(pill("✂ Cortar", 0x22000000, Ui.INK, this::split), new LinearLayout.LayoutParams(0, dp(34), 1));
        row.addView(pill("⧉ Duplicar", 0x22000000, Ui.INK, this::dupSel), lp(0, dp(34), dp(4), 0, 0, 0));
        row.addView(pill("🗑 Borrar", 0x22E53935, Ui.RED, this::delSel), lp(0, dp(34), dp(4), 0, 0, 0));
        ((LinearLayout.LayoutParams) row.getChildAt(1).getLayoutParams()).weight = 1;
        ((LinearLayout.LayoutParams) row.getChildAt(2).getLayoutParams()).weight = 1;
        propsBox.addView(row, lp(-1, -2, 0, dp(4), 0, dp(10)));
    }

    /** Sin clip elegido: el formato del video. */
    private void projectProps() {
        TextView t = Ui.label(this, "Proyecto: " + doc.name, 15, Ui.INK);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        propsBox.addView(t);
        propsBox.addView(Ui.label(this, "Dura " + Media.time(doc.length()) + " · " + doc.media.size() + " medio(s)\n"
                + "Toca un clip en la línea de tiempo para ver y cambiar sus propiedades.", 12, 0xFF666666));
        section("Formato del video");
        final int[][] f = {{1280, 720}, {1920, 1080}, {720, 1280}, {1080, 1920}, {1080, 1080}};
        String[] names = {"HD 16:9", "Full HD", "Vertical", "Vertical Full HD", "Cuadrado"};
        int cur = -1;
        for (int i = 0; i < f.length; i++) if (f[i][0] == doc.w && f[i][1] == doc.h) cur = i;
        chips(names, cur, i -> request(Proj.op("cfg", "w", f[i][0], "h", f[i][1])));
        propsBox.addView(Ui.label(this, doc.w + " × " + doc.h, 12, 0xFF666666));
        section("Cuadros por segundo");
        final int[] fps = {24, 25, 30, 60};
        int cf = -1;
        for (int i = 0; i < fps.length; i++) if (fps[i] == doc.fps) cf = i;
        chips(new String[]{"24", "25", "30", "60"}, cf, i -> request(Proj.op("cfg", "fps", fps[i])));
    }

    private void set(String id, String key, Object v) { request(Proj.op("set", "id", id, key, v)); }

    private void section(String s) {
        TextView t = Ui.label(this, s.toUpperCase(Locale.ROOT), 11, Ui.ORANGE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(12), 0, dp(2));
        propsBox.addView(t);
    }

    interface IntFmt { String f(int v); }
    interface IntDo { void on(int v); }

    private void slider(String name, final int min, int max, int value, final IntFmt fmt, final IntDo done) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final TextView lab = Ui.label(this, name + ": " + fmt.f(value), 12, Ui.INK);
        lab.setMinWidth(dp(isSolo() ? 110 : 116));
        row.addView(lab);
        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(Math.max(0, Math.min(max - min, value - min)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean u) { if (u) lab.setText(name + ": " + fmt.f(v + min)); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { done.on(s.getProgress() + min); }
        });
        row.addView(sb, new LinearLayout.LayoutParams(0, dp(34), 1));
        propsBox.addView(row);
    }

    private void chips(String[] names, int selected, final IntDo on) {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        for (int i = 0; i < names.length; i++) {
            final int k = i;
            TextView t = Ui.label(this, names[i], 12, i == selected ? 0xFFFFFFFF : Ui.INK);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(10), 0, dp(10), 0);
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(14));
            g.setColor(i == selected ? Ui.GREEN : 0x16000000);
            t.setBackground(g);
            t.setOnClickListener(v -> on.on(k));
            row.addView(t, lp(-2, dp(30), 0, dp(3), dp(5), dp(3)));
        }
        hs.addView(row);
        propsBox.addView(hs);
    }

    private void colorRow(int cur, final IntDo on) {
        final int[] cols = {0xFFFFFFFF, 0xFF000000, 0xFFFFEB3B, 0xFFF57C1F, 0xFFE53935, 0xFFE91E63, 0xFF8E44AD,
                0xFF2F7BE0, 0xFF00BCD4, 0xFF2FA866};
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        for (final int col : cols) {
            View v = new View(this);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(col);
            g.setStroke(dp(col == cur ? 3 : 1), col == cur ? Ui.ORANGE : 0x55000000);
            v.setBackground(g);
            v.setOnClickListener(x -> on.on(col));
            row.addView(v, lp(dp(30), dp(30), 0, dp(4), dp(6), dp(4)));
        }
        hs.addView(row);
        propsBox.addView(hs);
    }

    // ================================================================ conexión y mensajes
    private void send(String t, Object... kv) {
        if (isSolo()) return;
        JSONObject m = new JSONObject();
        try {
            m.put("t", t);
            for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        } catch (JSONException ignored) { }
        LinkService.send(m);
    }

    @Override public void onState(boolean on, String info) {
        connected = on;
        if (isView() && on) {
            send("deFull", "doc", doc.toJson());
            Media.sendAll(this, doc);
            sendState();
            if (visible) askStage();
        } else if (isEdit() && on) send("deVis", "on", visible);
        if (!on) stageShown = false;
        refreshConn();
    }

    @Override public void onMessage(JSONObject m) {
        switch (m.optString("t")) {
            // ---- al extendido
            case "de": {
                JSONObject o = m.optJSONObject("o");
                if (o != null && doc.apply(o)) docChanged();
                break;
            }
            case "deFull": {
                JSONObject d = m.optJSONObject("doc");
                if (d != null) { doc.load(d); docChanged(); }
                break;
            }
            case "dePlay":
                playing = m.optBoolean("on");
                playhead = m.optLong("ms", playhead);
                refreshTools();
                refreshTime();
                break;
            case "deTick":
                playhead = m.optLong("ms", playhead);
                refreshTime();
                break;
            case "deThumb": Media.received(this, m, true); break;
            case "dePeaks": Media.received(this, m, false); break;
            case "deHide": if (isEdit() && visible) moveTaskToBack(true); break;
            // ---- al principal
            case "deReq": {
                JSONObject o = m.optJSONObject("o");
                if (o != null && owner()) applyOwner(o);
                break;
            }
            case "deCmd": if (owner()) cmd(m.optString("c")); break;
            case "deVis": stageShown = m.optBoolean("on"); refreshConn(); break;
            // ---- los dos
            case "deState": {
                long t = m.optLong("ms", playhead);
                String s = m.optString("sel", "");
                if (playing && owner() && Math.abs(t - playhead) > 200) togglePlay();
                playhead = Math.max(0, t);
                if (owner() && engine != null && !playing) {
                    boolean sc = m.optBoolean("sc");
                    engine.show(playhead, sc);
                    if (sc && prefs.getBoolean("scrubSnd", true)) scrubber.play(Audio.plan(this, doc, false), playhead, 1000 / doc.fps + 40);
                }
                if (!java.util.Objects.equals(s.isEmpty() ? null : s, sel)) { sel = s.isEmpty() ? null : s; refreshProps(); }
                refreshTime();
                break;
            }
            case "deMsg": Ui.toast(this, m.optString("msg")); break;
            case "deQuit": quit(false); break;
        }
    }

    // ================================================================ guardar
    private final ExecutorService disk = Executors.newSingleThreadExecutor();

    private File autosaveFile() { return new File(getFilesDir(), "actual.json"); }

    private final Runnable saveR = this::saveNow;

    private void saveSoon() { ui.removeCallbacks(saveR); ui.postDelayed(saveR, 800); }

    private void saveNow() {
        if (!owner()) return;
        ui.removeCallbacks(saveR);
        final String s = doc.toJson().toString();
        final File f = autosaveFile();
        disk.execute(() -> {
            File tmp = new File(f.getPath() + ".tmp");
            try (OutputStream o = new FileOutputStream(tmp)) { o.write(s.getBytes(StandardCharsets.UTF_8)); }
            catch (Exception e) { return; }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(f);
        });
    }

    private void loadAutosave() {
        File f = autosaveFile();
        if (!f.isFile()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int n = 0, r;
            while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            doc.load(new JSONObject(new String(b, 0, n, StandardCharsets.UTF_8)));
        } catch (Exception ignored) { }
    }

    // ---- archivo del proyecto (.dve): JSON con los medios por referencia
    private boolean fileDirty;
    private final Runnable fileR = this::saveFileNow;

    private void markFileDirty() {
        if (prefs.getString("docUri", null) == null) return;
        fileDirty = true;
        ui.removeCallbacks(fileR);
        ui.postDelayed(fileR, 6000);
    }

    private void saveFileNow() {
        ui.removeCallbacks(fileR);
        String u = prefs.getString("docUri", null);
        if (!fileDirty || u == null) return;
        writeProject(Uri.parse(u), true);
    }

    private void saveProject(boolean as) {
        String u = prefs.getString("docUri", null);
        if (!as && u != null) { writeProject(Uri.parse(u), false); return; }
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/octet-stream");
        i.putExtra(Intent.EXTRA_TITLE, doc.name + ".dve");
        try { startActivityForResult(i, 42); } catch (Exception e) { Ui.toast(this, "No hay selector de archivos"); }
    }

    private void writeProject(final Uri u, final boolean quiet) {
        final String s = doc.toJson().toString();
        fileDirty = false;
        disk.execute(() -> {
            boolean ok;
            try (OutputStream o = getContentResolver().openOutputStream(u, "wt")) {
                if (o == null) throw new Exception();
                o.write(s.getBytes(StandardCharsets.UTF_8));
                ok = true;
            } catch (Exception e) { ok = false; }
            final boolean fok = ok;
            ui.post(() -> {
                if (!fok) { fileDirty = true; Ui.toast(this, "No se pudo guardar el archivo"); }
                else if (!quiet) Ui.toast(this, "Guardado");
                refreshAll();
            });
        });
    }

    private void openProject() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, 43); } catch (Exception e) { Ui.toast(this, "No hay selector de archivos"); }
    }

    private void readProject(final Uri u) {
        disk.execute(() -> {
            String txt = null;
            try (InputStream in = getContentResolver().openInputStream(u)) {
                if (in != null) {
                    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                    txt = new String(b.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (Exception ignored) { }
            final String ft = txt;
            ui.post(() -> {
                try {
                    JSONObject d = new JSONObject(ft);
                    if (!d.has("tracks")) throw new Exception();
                    keepUri(u);
                    prefs.edit().putString("docUri", u.toString()).apply();
                    applyOwner(Proj.op("load", "doc", d));
                    playhead = 0;
                    sel = null;
                    if (isView()) Media.sendAll(this, doc);
                    Audio.warm(this, doc);
                    checkMissing();
                    refreshAll();
                } catch (Exception e) { Ui.toast(this, "Ese archivo no es un proyecto de DUAL Editor"); }
            });
        });
    }

    private void keepUri(Uri u) {
        try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION); }
        catch (Exception ignored) { }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == 41) {
            ArrayList<Uri> list = new ArrayList<>();
            if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) list.add(data.getClipData().getItemAt(i).getUri());
            else if (data.getData() != null) list.add(data.getData());
            importUris(list);
        } else if (req == 42 && data.getData() != null) {
            keepUri(data.getData());
            prefs.edit().putString("docUri", data.getData().toString()).apply();
            writeProject(data.getData(), false);
        } else if (req == 43 && data.getData() != null) readProject(data.getData());
    }

    // ================================================================ exportar
    private void exportVideo() {
        if (isEdit()) { send("deCmd", "c", "export"); Ui.toast(this, "Se exporta en el principal"); return; }
        if (doc.length() <= 0) { Ui.toast(this, "La línea de tiempo está vacía"); return; }
        if (playing) togglePlay();
        dialog().setTitle("Exportar video (MP4)")
                .setMessage("Nombre: " + doc.name + "\nFormato: " + doc.w + "×" + doc.h + ", " + doc.fps + " cuadros por segundo\n"
                        + "Dura: " + Media.time(doc.length()) + "\n\nQueda en Películas › DUAL Editor. Mientras tanto no cierres la app.")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Exportar", (d, w) -> runExport()).show();
    }

    private void runExport() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), 0);
        final TextView t = Ui.label(this, "Preparando…", 14, Ui.INK);
        box.addView(t);
        final ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(1000);
        box.addView(pb);
        final AlertDialog d = dialog().setTitle("Exportando").setView(box).setCancelable(false)
                .setNegativeButton("Cancelar", (a, b) -> Export.cancel = true).show();
        Export.start(this, doc.copy(), new Export.Listener() {
            @Override public void progress(int done, int total) {
                ui.post(() -> { pb.setProgress(done * 1000 / Math.max(1, total)); t.setText("Cuadro " + done + " de " + total); });
            }
            @Override public void finished(Uri uri, String error) {
                ui.post(() -> {
                    try { d.dismiss(); } catch (Exception ignored) { }
                    if (error != null) { dialog().setTitle("No se pudo exportar").setMessage(error).setPositiveButton("Cerrar", null).show(); return; }
                    exported(uri);
                });
            }
        });
    }

    private void exported(final Uri uri) {
        dialog().setTitle("¡Video listo!")
                .setMessage("Quedó en Películas › DUAL Editor.")
                .setNegativeButton("Cerrar", null)
                .setNeutralButton("Compartir", (d, w) -> {
                    Intent s = new Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try { startActivity(Intent.createChooser(s, "Compartir video")); } catch (Exception ignored) { }
                })
                .setPositiveButton("Ver", (d, w) -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); }
                    catch (Exception e) { Ui.toast(this, "No hay reproductor de video"); }
                }).show();
    }

    // ================================================================ menú
    private void menu() {
        ArrayList<String> items = new ArrayList<>();
        final ArrayList<Runnable> acts = new ArrayList<>();
        if (owner()) {
            items.add("Guardar"); acts.add(() -> saveProject(false));
            items.add("Guardar como…"); acts.add(() -> saveProject(true));
            items.add("Abrir…"); acts.add(this::openProject);
            items.add("Nuevo proyecto"); acts.add(() -> dialog().setMessage("¿Empezar un video nuevo? El actual queda en su archivo si lo guardaste.")
                    .setPositiveButton("Nuevo", (a, b) -> {
                        prefs.edit().remove("docUri").apply();
                        applyOwner(Proj.op("new"));
                        playhead = 0; sel = null;
                        refreshAll();
                    }).setNegativeButton("Cancelar", null).show());
            items.add("Agregar videos, fotos o música…"); acts.add(this::pickMedia);
            items.add("Exportar video (MP4)"); acts.add(this::exportVideo);
            items.add("Sonido al mover el cabezal: " + (prefs.getBoolean("scrubSnd", true) ? "sí ✓" : "no")); acts.add(() ->
                    prefs.edit().putBoolean("scrubSnd", !prefs.getBoolean("scrubSnd", true)).apply());
        }
        if (!isSolo()) {
            items.add("Conexión"); acts.add(this::connectionDialog);
            items.add("Permisos para la mesa"); acts.add(this::permsDialog);
        }
        if (isView()) { items.add("Traer la línea de tiempo al frente"); acts.add(this::bringStage); }
        items.add("Cambiar el papel de este teléfono"); acts.add(() -> {
            prefs.edit().remove("role").apply();
            LinkService.detach(this);
            LinkService.stop(this);
            recreate();
        });
        items.add("Buscar actualización"); acts.add(() -> Updater.check(this));
        items.add("Acerca de DUAL Editor"); acts.add(this::about);
        items.add("Cerrar DUAL Editor"); acts.add(this::askQuit);
        dialog().setItems(items.toArray(new String[0]), (d, w) -> acts.get(w).run()).show();
    }

    SharedPreferences prefs() { return prefs; }

    private void askQuit() {
        dialog().setTitle("Cerrar DUAL Editor")
                .setMessage(isSolo() ? "Tu trabajo queda guardado." : "Se cierra en los dos teléfonos. Tu trabajo queda guardado en el principal.")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Cerrar", (d, w) -> quit(true)).show();
    }

    void quit(boolean tell) {
        if (playing && engine != null) engine.stop();
        if (role != null && owner()) { saveNow(); saveFileNow(); }
        if (tell && !isSolo()) send("deQuit");
        LinkService.detach(this);
        if (!isSolo()) ui.postDelayed(() -> LinkService.stop(getApplicationContext()), tell ? 600 : 0);
        finishAndRemoveTask();
    }

    private void about() {
        dialog().setTitle("DUAL Editor " + Updater.clean(Updater.installed(this)))
                .setMessage("Editor de video en dos pantallas.\nArriba: el visor, los medios y las propiedades.\n"
                        + "Abajo: la línea de tiempo.\n\nPapel de este teléfono: " + roleName())
                .setPositiveButton("Listo", null).show();
    }

    private String roleName() { return isView() ? "Principal" : isEdit() ? "Extendido" : "Un solo teléfono"; }

    private void connectionDialog() {
        if (isSolo()) { Ui.toast(this, "Modo un solo teléfono: no usa conexión"); return; }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(Ui.label(this, "Este teléfono: " + roleName() + "\nIP en el WiFi: " + Net.localIp() + "\nEstado: "
                + (connected ? "conectado con " + LinkService.peer() : "sin conexión"), 15, Ui.INK));
        final EditText ip = new EditText(this);
        if (isView()) {
            box.addView(Ui.label(this, "\nSi no se encuentran solos, escribe la IP del extendido:", 13, 0xFF555555));
            ip.setHint("192.168.0.10");
            ip.setInputType(InputType.TYPE_CLASS_PHONE);
            ip.setText(prefs.getString("ip", ""));
            box.addView(ip);
        }
        AlertDialog.Builder b = dialog().setTitle("Conexión").setView(box).setNegativeButton("Cerrar", null);
        if (isView()) b.setPositiveButton("Conectar", (d, w) -> {
            String s = ip.getText().toString().trim();
            prefs.edit().putString("ip", s).apply();
            if (!s.isEmpty()) LinkService.connectTo(s);
        });
        b.show();
    }
}
