package cl.dualeditor;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

/** Estética común: cristal blanco con verde, panel naranja, botones con un símbolo grande. */
public final class Ui {
    private Ui() { }

    public static final int ORANGE = 0xFFF57C1F, GREEN = 0xFF2FA866, WORK = 0xFF8C8C8C, INK = 0xFF263238,
            BLUE = 0xFF2F7BE0, RED = 0xFFE53935;

    public static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    /** Panel de cristal blanco con borde verde. */
    public static GradientDrawable glass(Context c) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xEEFFFFFF);
        g.setCornerRadius(dp(c, 16));
        g.setStroke(dp(c, 1.5f), 0x992FA866);
        return g;
    }

    /** Panel naranja (lo principal: las herramientas). */
    public static GradientDrawable orange(Context c) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xF5FF9440, 0xF5F06A10});
        g.setCornerRadius(dp(c, 16));
        g.setStroke(dp(c, 1.5f), 0x88FFFFFF);
        return g;
    }

    public static void panel(View v, GradientDrawable bg) {
        v.setBackground(bg);
        v.setElevation(dp(v.getContext(), 6));
        v.setClipToOutline(true);
    }

    /** Botón con un símbolo grande; el nombre aparece al mantenerlo presionado. */
    public static TextView sym(Context c, String symbol, final String name, final Runnable r) {
        final TextView t = new TextView(c);
        t.setText(symbol);
        t.setTextSize(20);
        t.setTextColor(INK);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x14000000);
        g.setCornerRadius(dp(c, 10));
        t.setBackground(g);
        t.setOnClickListener(v -> { if (r != null) r.run(); });
        t.setOnLongClickListener(v -> { toast(c, name); return true; });
        t.setContentDescription(name);
        return t;
    }

    public static TextView label(Context c, String s, float size, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    public static void toast(Context c, String s) { Toast.makeText(c, s, Toast.LENGTH_SHORT).show(); }

    // ---------------------------------------------------------------- botón cerrar (estilo Frutiger Aero)
    /** Cuadrado rojo brillante con una X blanca, dibujado (no depende de la letra del teléfono). */
    public static final class AeroClose extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private boolean down;

        public AeroClose(Context c, Runnable onTap) {
            super(c);
            setContentDescription("Cerrar DUAL Editor");
            setOnClickListener(v -> onTap.run());
            setOnLongClickListener(v -> { toast(c, "Cerrar DUAL Editor"); return true; });
        }

        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            int a = e.getActionMasked();
            if (a == android.view.MotionEvent.ACTION_DOWN) { down = true; invalidate(); }
            else if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) { down = false; invalidate(); }
            return super.onTouchEvent(e);
        }

        @Override protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            float s = Math.min(getWidth(), getHeight()) - 4 * d;
            float x0 = (getWidth() - s) / 2f, y0 = (getHeight() - s) / 2f, rad = s * 0.24f;
            r.set(x0, y0, x0 + s, y0 + s);
            // sombra suave
            p.setStyle(Paint.Style.FILL);
            p.setShader(null);
            p.setColor(0x33000000);
            c.drawRoundRect(r.left, r.top + 1.5f * d, r.right, r.bottom + 1.5f * d, rad, rad, p);
            // cuerpo: rojo brillante con degradado
            p.setShader(new android.graphics.LinearGradient(0, r.top, 0, r.bottom,
                    down ? new int[]{0xFFE04848, 0xFFB00000, 0xFF8A0000} : new int[]{0xFFFF7A6E, 0xFFE31B12, 0xFFB80A05},
                    new float[]{0, 0.55f, 1}, android.graphics.Shader.TileMode.CLAMP));
            c.drawRoundRect(r, rad, rad, p);
            // brillo de vidrio en la mitad de arriba
            RectF g = new RectF(r.left + s * 0.08f, r.top + s * 0.05f, r.right - s * 0.08f, r.top + s * 0.5f);
            p.setShader(new android.graphics.LinearGradient(0, g.top, 0, g.bottom, 0xCCFFFFFF, 0x10FFFFFF,
                    android.graphics.Shader.TileMode.CLAMP));
            c.drawRoundRect(g, rad * 0.8f, rad * 0.8f, p);
            p.setShader(null);
            // borde
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.2f * d);
            p.setColor(0xFF7A0000);
            c.drawRoundRect(r, rad, rad, p);
            // X blanca con una sombrita
            float m = s * 0.3f;
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(s * 0.11f);
            p.setColor(0x55600000);
            c.drawLine(r.left + m, r.top + m + d, r.right - m, r.bottom - m + d, p);
            c.drawLine(r.right - m, r.top + m + d, r.left + m, r.bottom - m + d, p);
            p.setColor(0xFFFFFFFF);
            c.drawLine(r.left + m, r.top + m, r.right - m, r.bottom - m, p);
            c.drawLine(r.right - m, r.top + m, r.left + m, r.bottom - m, p);
            p.setStyle(Paint.Style.FILL);
        }
    }
}
