package com.flip4bridge.shared.ui;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Map;

/**
 * iOS 6 building blocks drawn in code (no bitmaps): navigation bar, bar buttons, back button,
 * black tab bar, glossy buttons and simple line icons. Used by the Phone and Messages apps.
 */
public final class Ios6 {
    private Ios6() {}

    /** iOS 6 was laid out for a 320pt-wide screen; the S26+ is ~411dp wide. */
    public static final float IOS_SCALE = 1.285f;

    public static final int SLATE = 0xFF4C566C;
    public static final int DATE_BLUE = 0xFF2D6AC8;
    public static final int GREY_TEXT = 0xFF7F7F7F;
    public static final int DIVIDER = 0xFFD9D9D9;

    private static final Map<String, Typeface> FONTS = new HashMap<>();

    // ---------- dark mode ----------
    // iOS 6 never had a dark mode; these are a tasteful dark palette that follows the system
    // setting. The glossy chrome (nav bar, tab bar, keypad, coloured buttons) already reads well
    // on dark, so only the flat light surfaces (backgrounds, cards, text, dividers) flip.

    /** True when the system is in night (dark) mode. */
    public static boolean night(Context c) {
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    /** App window background. */
    public static int windowBg(Context c)     { return night(c) ? 0xFF000000 : 0xFFFFFFFF; }
    /** List rows, grouped-table cards, avatars. */
    public static int cardBg(Context c)       { return night(c) ? 0xFF1C1C1E : 0xFFFFFFFF; }
    /** A text/search field sitting on a card or bar. */
    public static int fieldBg(Context c)      { return night(c) ? 0xFF2C2C2E : 0xFFFFFFFF; }
    /** Primary (title) text. */
    public static int primaryText(Context c)  { return night(c) ? 0xFFF2F2F7 : 0xFF000000; }
    /** Secondary / caption text. */
    public static int secondaryText(Context c){ return night(c) ? 0xFF98989F : 0xFF8E8E93; }
    /** Hairline divider / card stroke. */
    public static int dividerColor(Context c) { return night(c) ? 0xFF38383A : DIVIDER; }
    public static int cardStroke(Context c)   { return night(c) ? 0xFF3A3A3C : 0xFFABABAB; }
    /** Slate group-title colour, lightened for dark. */
    public static int groupTitle(Context c)   { return night(c) ? 0xFF9BA2AE : SLATE; }
    /** An embossing drop-shadow colour that only shows on light backgrounds. */
    public static int emboss(Context c)       { return night(c) ? 0 : 0xCCFFFFFF; }
    /** Messages conversation background. */
    public static int threadBg(Context c)     { return night(c) ? 0xFF0A0A0C : 0xFFDBE2ED; }

    // ---------- units & fonts ----------

    public static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    /** iOS points, scaled to this screen, in pixels. */
    public static int pt(Context c, float points) {
        return dp(c, points * IOS_SCALE);
    }

    // int overloads so Kotlin callers can pass whole numbers (Kotlin won't widen Int to float).
    public static int dp(Context c, int v) { return dp(c, (float) v); }
    public static int pt(Context c, int points) { return pt(c, (float) points); }
    public static TextView text(Context c, String s, int points, int color, Typeface tf) {
        return text(c, s, (float) points, color, tf);
    }

    /** iOS point size as an Android sp text size. */
    public static float sp(float points) {
        return points * IOS_SCALE;
    }

    private static Typeface font(Context c, String file, Typeface fallback) {
        synchronized (FONTS) {
            Typeface tf = FONTS.get(file);
            if (tf == null) {
                try {
                    tf = Typeface.createFromAsset(c.getAssets(), "fonts/" + file);
                } catch (RuntimeException e) {
                    tf = fallback;
                }
                FONTS.put(file, tf);
            }
            return tf;
        }
    }

    public static Typeface bold(Context c) { return font(c, "HelveticaNeueCyr-Black.otf.ttf", Typeface.DEFAULT_BOLD); }
    public static Typeface medium(Context c) { return font(c, "HelveticaNeueCyr-Medium.otf.ttf", Typeface.DEFAULT); }
    public static Typeface light(Context c) { return font(c, "HelveticaBQ-Light.otf.ttf", Typeface.DEFAULT); }

    public static TextView text(Context c, String s, float points, int color, Typeface tf) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(points));
        t.setTextColor(color);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        return t;
    }

    // ---------- window ----------

    /** Lets the app draw under the system bars; callers pad their own top/bottom bars. */
    public static void edgeToEdge(Activity a, boolean lightNavIcons) {
        a.getWindow().getDecorView(); // the insets controller needs the decor to exist
        a.getWindow().setDecorFitsSystemWindows(false);
        a.getWindow().setStatusBarColor(Color.TRANSPARENT);
        a.getWindow().setNavigationBarColor(Color.TRANSPARENT);
        // In dark mode the content behind the gesture bar is dark, so the nav-bar icons must be
        // light. Forcing this also stops the system from painting a light contrast scrim behind
        // the home/gesture bar, which otherwise shows as a white strip at the bottom.
        if (night(a)) lightNavIcons = false;
        WindowInsetsController ic = a.getWindow().getInsetsController();
        if (ic != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            ic.setSystemBarsAppearance(lightNavIcons ? WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS : 0, mask);
        }
    }

    public static int topInset(WindowInsets ins) {
        return ins.getInsets(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
    }

    public static int bottomInset(WindowInsets ins, boolean includeIme) {
        int types = WindowInsets.Type.navigationBars() | (includeIme ? WindowInsets.Type.ime() : 0);
        return ins.getInsets(types).bottom;
    }

    // ---------- navigation bar ----------

    /** Blue-grey gradient bar with an embossed white title; pad its top by the status-bar inset. */
    public static FrameLayout navBar(Context c, String title) {
        FrameLayout bar = new FrameLayout(c);
        bar.setBackground(navBarBackground());
        bar.setElevation(dp(c, 3));
        bar.setMinimumHeight(pt(c, 44));
        TextView t = text(c, title, 20, Color.WHITE, bold(c));
        t.setMaxLines(1); // not setSingleLine: that disables autosizing
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setShadowLayer(dp(c, 1), 0, -dp(c, 1), 0x99000000);
        t.setGravity(Gravity.CENTER);
        t.setTag("title");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, pt(c, 44), Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        // Clear of a back button on the left / a bar button on the right; long titles shrink.
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        lp.leftMargin = pt(c, 96);
        lp.rightMargin = pt(c, 96);
        t.setAutoSizeTextTypeUniformWithConfiguration(12, Math.round(sp(20)), 1, TypedValue.COMPLEX_UNIT_SP);
        bar.addView(t, lp);
        return bar;
    }

    public static void setNavTitle(FrameLayout bar, String title) {
        View v = bar.findViewWithTag("title");
        if (v instanceof TextView) ((TextView) v).setText(title);
    }

    public static Drawable navBarBackground() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFB0BCCD, 0xFF889BB3, 0xFF6D84A2});
        GradientDrawable line = new GradientDrawable();
        line.setColor(0xFF2D3642);
        LayerDrawable ld = new LayerDrawable(new Drawable[]{line, g});
        ld.setLayerInset(1, 0, 0, 0, 1);
        return ld;
    }

    /** Adds a bordered bar button on the left or right of a nav bar. */
    public static TextView addBarButton(FrameLayout bar, String label, boolean left, View.OnClickListener l) {
        Context c = bar.getContext();
        TextView b = text(c, label, 12, Color.WHITE, bold(c));
        b.setShadowLayer(dp(c, 1), 0, -dp(c, 1), 0x99000000);
        b.setGravity(Gravity.CENTER);
        b.setPadding(pt(c, 9), 0, pt(c, 9), 0);
        b.setMinWidth(pt(c, 46));
        b.setBackground(barButtonBackground(c, false));
        b.setOnClickListener(l);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, pt(c, 30),
                (left ? Gravity.START : Gravity.END) | Gravity.BOTTOM);
        lp.leftMargin = lp.rightMargin = pt(c, 5);
        lp.bottomMargin = pt(c, 7);
        bar.addView(b, lp);
        return b;
    }

    /** Arrow-shaped back button ("‹ Messages"). */
    public static TextView addBackButton(FrameLayout bar, String label, View.OnClickListener l) {
        Context c = bar.getContext();
        TextView b = text(c, label, 12, Color.WHITE, bold(c));
        b.setShadowLayer(dp(c, 1), 0, -dp(c, 1), 0x99000000);
        b.setGravity(Gravity.CENTER);
        b.setPadding(pt(c, 15), 0, pt(c, 8), 0);
        b.setBackground(barButtonBackground(c, true));
        b.setOnClickListener(l);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, pt(c, 30), Gravity.START | Gravity.BOTTOM);
        lp.leftMargin = pt(c, 5);
        lp.bottomMargin = pt(c, 7);
        bar.addView(b, lp);
        return b;
    }

    /** An icon-only bordered bar button (e.g. compose). */
    public static View addBarIconButton(FrameLayout bar, int icon, boolean left, View.OnClickListener l) {
        Context c = bar.getContext();
        View b = new View(c);
        LayerDrawable ld = new LayerDrawable(new Drawable[]{barButtonBackground(c, false), new Icon(icon, Color.WHITE, 0)});
        int in = pt(c, 6);
        ld.setLayerInset(1, pt(c, 10), in, pt(c, 10), in);
        b.setBackground(ld);
        b.setOnClickListener(l);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(pt(c, 40), pt(c, 30), (left ? Gravity.START : Gravity.END) | Gravity.BOTTOM);
        lp.leftMargin = lp.rightMargin = pt(c, 5);
        lp.bottomMargin = pt(c, 7);
        bar.addView(b, lp);
        return b;
    }

    private static Drawable barButtonBackground(Context c, boolean back) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, new BarButtonDrawable(c, back, true));
        s.addState(new int[]{}, new BarButtonDrawable(c, back, false));
        return s;
    }

    /** Rounded (or arrow-pointed) bordered bar button with the iOS 6 inset gradient. */
    private static final class BarButtonDrawable extends Drawable {
        private final boolean back, pressed;
        private final float r;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hi = new Paint(Paint.ANTI_ALIAS_FLAG);

        BarButtonDrawable(Context c, boolean back, boolean pressed) {
            this.back = back;
            this.pressed = pressed;
            this.r = pt(c, 5);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Math.max(1, dp(c, 1)));
            stroke.setColor(0xFF3B4E69);
            hi.setStyle(Paint.Style.STROKE);
            hi.setStrokeWidth(Math.max(1, dp(c, 1)));
            hi.setColor(0x55FFFFFF);
        }

        @Override public void draw(Canvas cv) {
            Rect b = getBounds();
            float s = stroke.getStrokeWidth();
            RectF f = new RectF(b.left + s, b.top + s, b.right - s, b.bottom - s * 2);
            Path p = shape(f);
            int top = pressed ? 0xFF4F6B92 : 0xFF8FA3BE;
            int bot = pressed ? 0xFF324C70 : 0xFF4B6A94;
            fill.setShader(new LinearGradient(0, f.top, 0, f.bottom, top, bot, Shader.TileMode.CLAMP));
            cv.save();
            cv.translate(0, s);
            cv.drawPath(p, hi);  // white bottom highlight (embossed)
            cv.restore();
            cv.drawPath(p, fill);
            cv.drawPath(p, stroke);
        }

        private Path shape(RectF f) {
            Path p = new Path();
            if (!back) {
                p.addRoundRect(f, r, r, Path.Direction.CW);
                return p;
            }
            float tip = f.height() * 0.42f;
            float mid = f.centerY();
            p.moveTo(f.left, mid);
            p.lineTo(f.left + tip, f.top + r * 0.3f);
            p.quadTo(f.left + tip + r * 0.4f, f.top, f.left + tip + r, f.top);
            p.lineTo(f.right - r, f.top);
            p.quadTo(f.right, f.top, f.right, f.top + r);
            p.lineTo(f.right, f.bottom - r);
            p.quadTo(f.right, f.bottom, f.right - r, f.bottom);
            p.lineTo(f.left + tip + r, f.bottom);
            p.quadTo(f.left + tip + r * 0.4f, f.bottom, f.left + tip, f.bottom - r * 0.3f);
            p.close();
            return p;
        }

        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(ColorFilter cf) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    // ---------- tab bar ----------

    public interface TabListener { void onTab(int index); }

    /** Black glossy iOS 6 tab bar. Returns the bar; call {@link #selectTab} to change selection. */
    public static LinearLayout tabBar(Context c, String[] labels, int[] icons, TabListener l) {
        LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackground(new TabBarDrawable());
        int pad = pt(c, 2);
        bar.setPadding(pad, pad, pad, pad);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(c);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            View icon = new View(c);
            icon.setTag("icon");
            item.addView(icon, new LinearLayout.LayoutParams(pt(c, 30), pt(c, 30)));
            TextView t = text(c, labels[i], 10, 0xFF999999, bold(c));
            t.setTag("label");
            t.setPadding(0, pt(c, 2), 0, 0);
            // Centred under the icon across the whole slot; long labels shrink instead of wrapping.
            t.setMaxLines(1); // not setSingleLine: that disables autosizing
            t.setGravity(Gravity.CENTER_HORIZONTAL);
            t.setAutoSizeTextTypeUniformWithConfiguration(7, Math.round(sp(10)), 1, TypedValue.COMPLEX_UNIT_SP);
            item.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, pt(c, 13)));
            item.setTag(icons[i]);
            item.setOnClickListener(v -> l.onTab(idx));
            bar.addView(item, new LinearLayout.LayoutParams(0, pt(c, 45), 1f));
        }
        return bar;
    }

    public static void selectTab(LinearLayout bar, int index) {
        Context c = bar.getContext();
        for (int i = 0; i < bar.getChildCount(); i++) {
            ViewGroup item = (ViewGroup) bar.getChildAt(i);
            boolean sel = i == index;
            int kind = (Integer) item.getTag();
            item.findViewWithTag("icon").setBackground(sel ? new Icon(kind, Icon.TAB_SELECTED, 0) : new Icon(kind, 0xFF8C8C8C, 0));
            ((TextView) item.findViewWithTag("label")).setTextColor(sel ? Color.WHITE : 0xFF999999);
            if (sel) {
                GradientDrawable h = new GradientDrawable();
                h.setColor(0x26FFFFFF);
                h.setCornerRadius(pt(c, 3));
                item.setBackground(h);
            } else {
                item.setBackground(null);
            }
        }
    }

    private static final class TabBarDrawable extends Drawable {
        private final Paint p = new Paint();
        @Override public void draw(Canvas cv) {
            Rect b = getBounds();
            float mid = b.top + b.height() / 2f;
            p.setShader(new LinearGradient(0, b.top, 0, mid, 0xFF3D3D3D, 0xFF262626, Shader.TileMode.CLAMP));
            cv.drawRect(b.left, b.top, b.right, mid, p);
            p.setShader(null);
            p.setColor(0xFF0A0A0A);
            cv.drawRect(b.left, mid, b.right, b.bottom, p);
            p.setColor(0xFF5A5A5A);
            cv.drawRect(b.left, b.top, b.right, b.top + 1, p);
        }
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(ColorFilter cf) {}
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }

    // ---------- glossy buttons ----------

    /** A rounded glossy button (green Call, red End, etc.). */
    public static Drawable glossy(Context c, int top, int bottom, int border, float radiusPt) {
        float r = pt(c, radiusPt);
        GradientDrawable base = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        base.setCornerRadius(r);
        base.setStroke(Math.max(1, dp(c, 1)), border);
        GradientDrawable shine = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0x66FFFFFF, 0x14FFFFFF});
        shine.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        return new HalfShine(base, shine, c);
    }

    /** Draws the base, then the shine over the top half only. */
    private static final class HalfShine extends Drawable {
        private final GradientDrawable base, shine;
        private final int inset;
        HalfShine(GradientDrawable base, GradientDrawable shine, Context c) {
            this.base = base;
            this.shine = shine;
            this.inset = Math.max(1, dp(c, 1));
        }
        @Override protected void onBoundsChange(Rect b) {
            base.setBounds(b);
            shine.setBounds(b.left + inset, b.top + inset, b.right - inset, b.top + b.height() / 2);
        }
        @Override public void draw(Canvas cv) {
            base.draw(cv);
            shine.draw(cv);
        }
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(ColorFilter cf) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    public static Drawable pressable(Drawable normal, Drawable pressed) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, pressed);
        // Disabled: callers dim the whole view (a square overlay would show past rounded corners).
        s.addState(new int[]{}, normal);
        return s;
    }

    private static Drawable translucent(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        return g;
    }

    /** Row background (white in light, dark grey in dark) with the blue iOS 6 pressed highlight. */
    public static Drawable rowBackground(Context c) {
        GradientDrawable sel = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF058CF5, 0xFF015FE6});
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, sel);
        s.addState(new int[]{}, translucent(cardBg(c)));
        return s;
    }

    public static ColorStateList rowText(int normal) {
        return new ColorStateList(new int[][]{{android.R.attr.state_pressed}, {}}, new int[]{Color.WHITE, normal});
    }

    public static View divider(Context c, int leftInsetPt) {
        View d = new View(c);
        d.setBackgroundColor(dividerColor(c));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 1)));
        lp.leftMargin = pt(c, leftInsetPt);
        d.setLayoutParams(lp);
        return d;
    }

    // ---------- icons ----------

    /** Simple vector glyphs standing in for the iOS 6 artwork. */
    public static final class Icon extends Drawable {
        public static final int STAR = 1, CLOCK = 2, PERSON = 3, KEYPAD = 4, VOICEMAIL = 5, HANDSET = 6,
                COMPOSE = 7, BACKSPACE = 8, MIC = 9, SPEAKER = 10, PLUS = 11, VIDEO = 12, BOOK = 13,
                ADD_PERSON = 14, CAMERA = 15, SEARCH = 16, BLUETOOTH = 17;
        /** Sentinel colour: the bright blue gradient of a selected tab. */
        public static final int TAB_SELECTED = 0x00000001;

        private final int kind, color, shadow;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        public Icon(int kind, int color, int shadow) {
            this.kind = kind;
            this.color = color;
            this.shadow = shadow;
        }

        @Override public void draw(Canvas cv) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height());
            cv.save();
            cv.translate(b.centerX() - s / 2f, b.centerY() - s / 2f);
            cv.scale(s, s);
            if (color == TAB_SELECTED) {
                p.setShader(new LinearGradient(0, 0, 0, 1, 0xFF9AD3FF, 0xFF1A7FE8, Shader.TileMode.CLAMP));
            } else {
                p.setShader(null);
                p.setColor(color);
            }
            if (shadow != 0) p.setShadowLayer(0.04f, 0, -0.04f, shadow);
            shape(cv);
            cv.restore();
        }

        private void fill() { p.setStyle(Paint.Style.FILL); }
        private void line(float w) { p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(w); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND); }

        private void shape(Canvas cv) {
            Path path = new Path();
            switch (kind) {
                case STAR: {
                    fill();
                    for (int i = 0; i < 10; i++) {
                        double a = Math.PI / 2 + i * Math.PI / 5;
                        float r = (i % 2 == 0) ? 0.48f : 0.2f;
                        float x = 0.5f + (float) (Math.cos(a) * r), y = 0.53f - (float) (Math.sin(a) * r);
                        if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
                    }
                    path.close();
                    cv.drawPath(path, p);
                    break;
                }
                case CLOCK:
                    line(0.09f);
                    cv.drawCircle(0.5f, 0.5f, 0.4f, p);
                    line(0.08f);
                    cv.drawLine(0.5f, 0.5f, 0.5f, 0.24f, p);
                    cv.drawLine(0.5f, 0.5f, 0.68f, 0.6f, p);
                    break;
                case PERSON:
                    fill();
                    cv.drawCircle(0.5f, 0.3f, 0.19f, p);
                    path.addArc(new RectF(0.12f, 0.52f, 0.88f, 1.2f), 180, 180);
                    path.close();
                    cv.drawPath(path, p);
                    break;
                case ADD_PERSON:
                    fill();
                    cv.drawCircle(0.4f, 0.32f, 0.17f, p);
                    path.addArc(new RectF(0.06f, 0.54f, 0.74f, 1.15f), 180, 180);
                    path.close();
                    cv.drawPath(path, p);
                    line(0.08f);
                    cv.drawLine(0.82f, 0.2f, 0.82f, 0.5f, p);
                    cv.drawLine(0.67f, 0.35f, 0.97f, 0.35f, p);
                    break;
                case KEYPAD:
                    fill();
                    for (int r = 0; r < 4; r++) for (int col = 0; col < 3; col++) {
                        if (r == 3 && col != 1) continue;
                        cv.drawRoundRect(new RectF(0.16f + col * 0.25f, 0.04f + r * 0.24f, 0.36f + col * 0.25f, 0.22f + r * 0.24f), 0.04f, 0.04f, p);
                    }
                    break;
                case VOICEMAIL:
                    line(0.1f);
                    cv.drawCircle(0.27f, 0.52f, 0.17f, p);
                    cv.drawCircle(0.73f, 0.52f, 0.17f, p);
                    cv.drawLine(0.27f, 0.69f, 0.73f, 0.69f, p);
                    break;
                case HANDSET: {
                    // A classic handset: thick curved body with rounded ear/mouth pieces.
                    line(0.17f);
                    cv.save();
                    cv.rotate(-45, 0.5f, 0.5f);
                    path.moveTo(0.18f, 0.42f);
                    path.cubicTo(0.24f, 0.68f, 0.76f, 0.68f, 0.82f, 0.42f);
                    cv.drawPath(path, p);
                    fill();
                    cv.drawRoundRect(new RectF(0.06f, 0.3f, 0.32f, 0.5f), 0.08f, 0.08f, p);
                    cv.drawRoundRect(new RectF(0.68f, 0.3f, 0.94f, 0.5f), 0.08f, 0.08f, p);
                    cv.restore();
                    break;
                }
                case COMPOSE:
                    line(0.08f);
                    path.moveTo(0.55f, 0.18f);
                    path.lineTo(0.15f, 0.18f);
                    path.lineTo(0.15f, 0.85f);
                    path.lineTo(0.82f, 0.85f);
                    path.lineTo(0.82f, 0.45f);
                    cv.drawPath(path, p);
                    line(0.11f);
                    cv.drawLine(0.42f, 0.6f, 0.88f, 0.12f, p);
                    break;
                case BACKSPACE:
                    fill();
                    path.moveTo(0.04f, 0.5f);
                    path.lineTo(0.32f, 0.2f);
                    path.lineTo(0.94f, 0.2f);
                    path.lineTo(0.94f, 0.8f);
                    path.lineTo(0.32f, 0.8f);
                    path.close();
                    cv.drawPath(path, p);
                    p.setShader(null);
                    p.setColor(0xFF2A2A2A);
                    line(0.08f);
                    cv.drawLine(0.48f, 0.36f, 0.74f, 0.64f, p);
                    cv.drawLine(0.74f, 0.36f, 0.48f, 0.64f, p);
                    break;
                case MIC:
                    fill();
                    cv.drawRoundRect(new RectF(0.36f, 0.06f, 0.64f, 0.6f), 0.14f, 0.14f, p);
                    line(0.07f);
                    cv.drawArc(new RectF(0.24f, 0.24f, 0.76f, 0.74f), 0, 180, false, p);
                    cv.drawLine(0.5f, 0.74f, 0.5f, 0.92f, p);
                    cv.drawLine(0.34f, 0.92f, 0.66f, 0.92f, p);
                    break;
                case SPEAKER:
                    fill();
                    path.moveTo(0.08f, 0.38f);
                    path.lineTo(0.26f, 0.38f);
                    path.lineTo(0.5f, 0.16f);
                    path.lineTo(0.5f, 0.84f);
                    path.lineTo(0.26f, 0.62f);
                    path.lineTo(0.08f, 0.62f);
                    path.close();
                    cv.drawPath(path, p);
                    line(0.07f);
                    cv.drawArc(new RectF(0.42f, 0.3f, 0.72f, 0.7f), -50, 100, false, p);
                    cv.drawArc(new RectF(0.4f, 0.16f, 0.9f, 0.84f), -50, 100, false, p);
                    break;
                case PLUS:
                    line(0.12f);
                    cv.drawLine(0.5f, 0.16f, 0.5f, 0.84f, p);
                    cv.drawLine(0.16f, 0.5f, 0.84f, 0.5f, p);
                    break;
                case VIDEO:
                    fill();
                    cv.drawRoundRect(new RectF(0.06f, 0.28f, 0.66f, 0.72f), 0.08f, 0.08f, p);
                    path.moveTo(0.7f, 0.5f);
                    path.lineTo(0.94f, 0.3f);
                    path.lineTo(0.94f, 0.7f);
                    path.close();
                    cv.drawPath(path, p);
                    break;
                case BOOK:
                    fill();
                    cv.drawRoundRect(new RectF(0.2f, 0.08f, 0.82f, 0.92f), 0.06f, 0.06f, p);
                    p.setShader(null);
                    p.setColor(0xFF333333);
                    cv.drawCircle(0.51f, 0.4f, 0.1f, p);
                    path.addArc(new RectF(0.33f, 0.54f, 0.69f, 0.86f), 180, 180);
                    path.close();
                    cv.drawPath(path, p);
                    break;
                case CAMERA:
                    fill();
                    cv.drawRoundRect(new RectF(0.06f, 0.28f, 0.94f, 0.82f), 0.1f, 0.1f, p);
                    cv.drawRect(0.36f, 0.18f, 0.64f, 0.3f, p);
                    p.setShader(null);
                    p.setColor(0xFFDDDDDD);
                    cv.drawCircle(0.5f, 0.55f, 0.15f, p);
                    break;
                case SEARCH:
                    line(0.1f);
                    cv.drawCircle(0.42f, 0.42f, 0.26f, p);
                    cv.drawLine(0.61f, 0.61f, 0.86f, 0.86f, p);
                    break;
                case BLUETOOTH:
                    // The Bluetooth rune: a vertical spine with two wedges, drawn as one stroke.
                    line(0.1f);
                    path.moveTo(0.30f, 0.33f);
                    path.lineTo(0.70f, 0.67f);
                    path.lineTo(0.50f, 0.86f);
                    path.lineTo(0.50f, 0.14f);
                    path.lineTo(0.70f, 0.33f);
                    path.lineTo(0.30f, 0.67f);
                    cv.drawPath(path, p);
                    break;
                default:
                    break;
            }
        }

        @Override public void setAlpha(int a) { p.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter cf) { p.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
