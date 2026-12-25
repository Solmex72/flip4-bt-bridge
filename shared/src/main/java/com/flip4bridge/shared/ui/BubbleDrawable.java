package com.flip4bridge.shared.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * iOS 6 Messages speech bubble: glossy rounded body with a curled tail at the bottom corner.
 * Outgoing SMS is green on the right, incoming is grey on the left.
 * The tail takes {@link #tailWidth} on its side; pad the text by that much.
 */
public final class BubbleDrawable extends Drawable {
    private final boolean outgoing;
    private final boolean night;
    private final float r;
    public final int tailWidth;
    private final float strokeW;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);

    public BubbleDrawable(Context c, boolean outgoing) {
        this.outgoing = outgoing;
        this.night = Ios6.night(c);
        this.r = Ios6.pt(c, 15);
        this.tailWidth = Ios6.pt(c, 7);
        this.strokeW = Math.max(1, Ios6.dp(c, 1));
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(strokeW);
        stroke.setColor(outgoing ? 0xFF4C9E2A : (night ? 0xFF48484A : 0xFFA9ADB3));
        shadow.setColor(night ? 0x55000000 : 0x33000000);
    }

    private Path shape(RectF b) {
        float tw = tailWidth;
        // Body occupies the bounds minus the tail strip.
        RectF body = outgoing
                ? new RectF(b.left, b.top, b.right - tw, b.bottom)
                : new RectF(b.left + tw, b.top, b.right, b.bottom);
        float rr = Math.min(r, body.height() / 2f);
        Path p = new Path();
        p.addRoundRect(body, rr, rr, Path.Direction.CW);
        Path tail = new Path();
        if (outgoing) {
            float x = body.right;
            tail.moveTo(x - rr, b.bottom - rr * 1.4f);
            tail.quadTo(x, b.bottom - rr * 0.2f, b.right, b.bottom);
            tail.quadTo(x - rr * 0.5f, b.bottom, x - rr * 1.2f, b.bottom - rr * 0.25f);
            tail.close();
        } else {
            float x = body.left;
            tail.moveTo(x + rr, b.bottom - rr * 1.4f);
            tail.quadTo(x, b.bottom - rr * 0.2f, b.left, b.bottom);
            tail.quadTo(x + rr * 0.5f, b.bottom, x + rr * 1.2f, b.bottom - rr * 0.25f);
            tail.close();
        }
        p.op(tail, Path.Op.UNION);
        return p;
    }

    @Override public void draw(Canvas cv) {
        Rect bb = getBounds();
        float s = strokeW / 2f;
        RectF b = new RectF(bb.left + s, bb.top + s, bb.right - s, bb.bottom - s - strokeW);
        Path p = shape(b);

        cv.save();
        cv.translate(0, strokeW);
        cv.drawPath(p, shadow);
        cv.restore();

        int top = outgoing ? 0xFFB6EE84 : (night ? 0xFF3A3A3C : 0xFFF4F4F5);
        int bot = outgoing ? 0xFF6BCB3D : (night ? 0xFF2C2C2E : 0xFFD9DADD);
        fill.setShader(new LinearGradient(0, b.top, 0, b.bottom, top, bot, Shader.TileMode.CLAMP));
        cv.drawPath(p, fill);

        // Glassy highlight over the top half of the body (softer on a dark incoming bubble).
        cv.save();
        cv.clipPath(p);
        float mid = b.top + Math.min(b.height() / 2f, r * 1.1f);
        int shineTop = (night && !outgoing) ? 0x33FFFFFF : 0x99FFFFFF;
        int shineBot = (night && !outgoing) ? 0x08FFFFFF : 0x1AFFFFFF;
        shine.setShader(new LinearGradient(0, b.top, 0, mid, shineTop, shineBot, Shader.TileMode.CLAMP));
        RectF gl = outgoing
                ? new RectF(b.left + strokeW * 2, b.top + strokeW, b.right - tailWidth - strokeW * 2, mid)
                : new RectF(b.left + tailWidth + strokeW * 2, b.top + strokeW, b.right - strokeW * 2, mid);
        float gr = Math.min(r, gl.height());
        cv.drawRoundRect(gl, gr, gr, shine);
        cv.restore();

        cv.drawPath(p, stroke);
    }

    @Override public void setAlpha(int a) {}
    @Override public void setColorFilter(ColorFilter cf) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
