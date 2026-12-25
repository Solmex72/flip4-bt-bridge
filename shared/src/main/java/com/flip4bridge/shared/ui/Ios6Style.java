package com.flip4bridge.shared.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.AbsListView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Map;

/**
 * Retro6 (iOS 6) look for the bridge apps, matching /root/retro6's SettingsActivity:
 * blue-grey gradient navigation bar with an embossed white title, pinstripe background,
 * white rounded "grouped table" rows, Helvetica Neue.
 *
 * Call {@link #apply(Activity)} once, right after setContentView(). It wraps the content
 * under its own navigation bar and handles the system-bar insets itself (the app draws
 * edge-to-edge), then restyles the widgets the activity built.
 */
public final class Ios6Style {
    private Ios6Style() {}

    /** iOS 6 was laid out for a 320pt-wide screen; the S26+ is ~411dp wide. */
    private static final float IOS_SCALE = 1.285f;

    private static final int LABEL = 0xFF4C566C;      // grouped-table header/footnote slate
    private static final int STROKE = 0xFFABABAB;
    private static final int DIVIDER = 0xFFE0E0E0;
    private static final int HINT = 0xFFA0A4AB;

    private static final Map<String, Typeface> FONTS = new HashMap<>();

    public static void apply(Activity a) {
        ViewGroup content = a.findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0) return;
        View body = content.getChildAt(0);
        content.removeView(body);

        a.getWindow().setDecorFitsSystemWindows(false);
        a.getWindow().setStatusBarColor(Color.TRANSPARENT);
        a.getWindow().setNavigationBarColor(Color.TRANSPARENT);

        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(pinstripes(a));

        TextView bar = new TextView(a);
        CharSequence title = a.getTitle();
        bar.setText(title == null ? "" : title);
        bar.setGravity(Gravity.CENTER);
        bar.setSingleLine(true);
        bar.setTextColor(Color.WHITE);
        bar.setTypeface(boldFont(a));
        bar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20 * IOS_SCALE);
        bar.setShadowLayer(dp(a, 1), 0, -dp(a, 1), 0x99000000);
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFB0BCCD, 0xFF889BB3, 0xFF6D84A2}));
        bar.setElevation(dp(a, 3));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        body.setBackground(null);
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final int bl = body.getPaddingLeft(), bt = body.getPaddingTop(),
                br = body.getPaddingRight(), bb = body.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            int top = ins.getInsets(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
            int bottom = ins.getInsets(WindowInsets.Type.navigationBars() | WindowInsets.Type.ime()).bottom;
            bar.setPadding(pt(a, 10), top + pt(a, 10), pt(a, 10), pt(a, 10));
            body.setPadding(bl, bt, br, bb + bottom);
            return WindowInsets.CONSUMED;
        });
        WindowInsetsController ic = a.getWindow().getInsetsController();
        if (ic != null) {
            // Status-bar icons are always white (on the blue bar). Nav-bar icons: dark on the
            // light pinstripes by day, light on the dark pinstripes at night.
            int navAppearance = Ios6.night(a) ? 0 : WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            ic.setSystemBarsAppearance(navAppearance,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }

        style(a, body);
    }

    /** Restyles a view tree: buttons become grouped rows, fields white rounded boxes. */
    private static void style(Context c, View v) {
        if (v instanceof ListView) {
            styleList(c, (ListView) v);
            return;
        }
        if (v instanceof Spinner) {
            v.setBackground(field(c));
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) style(c, g.getChildAt(i));
            if (g instanceof LinearLayout) groupButtons(c, (LinearLayout) g);
            return;
        }
        if (v instanceof Button) {
            Button b = (Button) v;
            b.setAllCaps(false);
            b.setStateListAnimator(null);
            b.setElevation(0);
            b.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                    new int[]{Ios6.night(c) ? Ios6.secondaryText(c) : LABEL,
                            Ios6.night(c) ? Ios6.primaryText(c) : Color.BLACK}));
            b.setTypeface(boldFont(c));
            b.setLineSpacing(dp(c, 4), 1f);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15 * IOS_SCALE);
            b.setMinHeight(pt(c, 44));
            b.setMinimumHeight(pt(c, 44));
            b.setPadding(pt(c, 12), pt(c, 4), pt(c, 12), pt(c, 4));
            b.setBackground(row(c, true, true));
        } else if (v instanceof EditText) {
            EditText e = (EditText) v;
            e.setTextColor(Ios6.night(c) ? Ios6.primaryText(c) : Color.BLACK);
            e.setHintTextColor(HINT);
            e.setTypeface(labelFont(c));
            e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15 * IOS_SCALE);
            e.setBackground(field(c));
            e.setPadding(pt(c, 10), pt(c, 9), pt(c, 10), pt(c, 9));
            margins(e, pt(c, 4), pt(c, 4));
        } else if (v instanceof TextView) {
            TextView t = (TextView) v;
            t.setTextColor(Ios6.night(c) ? Ios6.groupTitle(c) : LABEL);
            t.setTypeface(boldFont(c));
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14 * IOS_SCALE);
            t.setShadowLayer(dp(c, 1), 0, dp(c, 1), Ios6.emboss(c));
            t.setPadding(pt(c, 8), pt(c, 8), pt(c, 8), pt(c, 6));
            t.setLineSpacing(dp(c, 5), 1f);
        }
    }

    /** Runs of buttons stacked in a vertical layout share one rounded group, iOS 6 style. */
    private static void groupButtons(Context c, LinearLayout g) {
        boolean vertical = g.getOrientation() == LinearLayout.VERTICAL;
        int n = g.getChildCount();
        for (int i = 0; i < n; i++) {
            View v = g.getChildAt(i);
            if (!(v instanceof Button)) continue;
            if (!vertical) {
                margins(v, pt(c, 4), pt(c, 4));
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) lp).leftMargin = pt(c, 6);
                }
                continue;
            }
            boolean first = i == 0 || !isButton(g.getChildAt(i - 1));
            boolean last = i == n - 1 || !isButton(g.getChildAt(i + 1));
            v.setBackground(row(c, first, last));
            // Overlap neighbours by the 1dp stroke so rows share a single divider line.
            margins(v, first ? pt(c, 8) : -dp(c, 1), last ? pt(c, 8) : 0);
        }
    }

    private static boolean isButton(View v) {
        return v instanceof Button && v.getVisibility() != View.GONE;
    }

    private static void styleList(Context c, ListView l) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ios6.cardBg(c));
        bg.setCornerRadius(pt(c, 10));
        bg.setStroke(dp(c, 1), Ios6.cardStroke(c));
        l.setBackground(bg);
        l.setClipToOutline(true);
        l.setDivider(new android.graphics.drawable.ColorDrawable(Ios6.dividerColor(c)));
        l.setDividerHeight(Math.max(1, dp(c, 1)));
        l.setCacheColorHint(Ios6.cardBg(c));
        margins(l, pt(c, 8), pt(c, 4));
        // Rows are created later by the adapter; style each as it is attached.
        l.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
            @Override public void onChildViewAdded(View parent, View child) { styleRow(c, child); }
            @Override public void onChildViewRemoved(View parent, View child) {}
        });
        l.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {}
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                for (int i = 0; i < view.getChildCount(); i++) styleRow(c, view.getChildAt(i));
            }
        });
    }

    private static void styleRow(Context c, View child) {
        if (child instanceof TextView) {
            TextView t = (TextView) child;
            if (t.getTag(TAG_KEY) != null) return;
            t.setTag(TAG_KEY, Boolean.TRUE);
            t.setTextColor(Ios6.night(c) ? Ios6.primaryText(c) : Color.BLACK);
            t.setTypeface(boldFont(c));
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15 * IOS_SCALE);
            t.setMinHeight(pt(c, 44));
            t.setPadding(pt(c, 12), pt(c, 6), pt(c, 12), pt(c, 6));
        } else if (child instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) child;
            for (int i = 0; i < g.getChildCount(); i++) styleRow(c, g.getChildAt(i));
        }
    }

    private static final int TAG_KEY = 0x7f0f4b06;

    /** A white grouped-table row; corners rounded only at the ends of its group. */
    private static Drawable row(Context c, boolean first, boolean last) {
        float r = pt(c, 10);
        float[] radii = {first ? r : 0, first ? r : 0, first ? r : 0, first ? r : 0,
                last ? r : 0, last ? r : 0, last ? r : 0, last ? r : 0};
        int fill = Ios6.cardBg(c);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadii(radii);
        bg.setStroke(dp(c, 1), Ios6.cardStroke(c));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(fill);
        mask.setCornerRadii(radii);
        // iOS 6 tap highlight was blue; a soft blue ripple reads as the same thing in both modes.
        return new RippleDrawable(ColorStateList.valueOf(0x552F6FD6), bg, mask);
    }

    private static Drawable field(Context c) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ios6.fieldBg(c));
        bg.setCornerRadius(pt(c, 8));
        bg.setStroke(dp(c, 1), Ios6.cardStroke(c));
        return new InsetDrawable(bg, 0);
    }

    /** The iOS 6 grouped-table background: fine vertical pinstripes. */
    private static Drawable pinstripes(Context c) {
        boolean night = Ios6.night(c);
        int s1 = night ? 0xFF161618 : 0xFFC5CCD4;
        int s2 = night ? 0xFF1C1C1E : 0xFFCBD2D8;
        int a = dp(c, 3), b = dp(c, 2);
        Bitmap bm = Bitmap.createBitmap(a + b, 1, Bitmap.Config.ARGB_8888);
        for (int x = 0; x < a + b; x++) bm.setPixel(x, 0, x < a ? s1 : s2);
        BitmapDrawable d = new BitmapDrawable(c.getResources(), bm);
        d.setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
        return d;
    }

    private static void margins(View v, int top, int bottom) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
            m.topMargin = top;
            m.bottomMargin = bottom;
            v.setLayoutParams(m);
        }
    }

    private static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    private static int pt(Context c, float points) {
        return dp(c, points * IOS_SCALE);
    }

    private static Typeface font(Context c, String file) {
        synchronized (FONTS) {
            Typeface tf = FONTS.get(file);
            if (tf == null) {
                try {
                    tf = Typeface.createFromAsset(c.getAssets(), "fonts/" + file);
                } catch (RuntimeException e) {
                    tf = Typeface.DEFAULT_BOLD;
                }
                FONTS.put(file, tf);
            }
            return tf;
        }
    }

    private static Typeface labelFont(Context c) { return font(c, "HelveticaNeueCyr-Medium.otf.ttf"); }
    private static Typeface boldFont(Context c) { return font(c, "HelveticaNeueCyr-Black.otf.ttf"); }
}
