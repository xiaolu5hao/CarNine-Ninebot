package com.github.carnine.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.View;

/**
 * CarLife 画面的本机小窗预览：按 848×480（或手机协商出的实际画布）等比居中绘制。
 *
 * <p>用 Bitmap 直绘而不是 SurfaceView：切页/布局变化时 Surface 会失效并让 MediaCodec 静默丢帧，
 * 位图路径更稳，也方便把触摸坐标换算回 CarLife 画布。
 */
public final class PreviewView extends View {

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect dst = new Rect();
    private Bitmap frame;
    private int aspectW = 848;
    private int aspectH = 480;

    public PreviewView(Context context) {
        this(context, null);
    }

    public PreviewView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setBackgroundColor(Color.BLACK);
    }

    public void setFrame(Bitmap bitmap) {
        frame = bitmap;
        postInvalidateOnAnimation();
    }

    public void setAspect(int w, int h) {
        if (w > 0 && h > 0 && (w != aspectW || h != aspectH)) {
            aspectW = w;
            aspectH = h;
            requestLayout();
        }
    }

    /** 画面实际绘制区域（等比居中，可能有黑边）。 */
    public Rect drawnRect() {
        int vw = getWidth();
        int vh = getHeight();
        float ratio = (float) aspectW / aspectH;
        int w = vw;
        int h = Math.round(vw / ratio);
        if (h > vh) {
            h = vh;
            w = Math.round(vh * ratio);
        }
        int left = (vw - w) / 2;
        int top = (vh - h) / 2;
        dst.set(left, top, left + w, top + h);
        return dst;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Bitmap b = frame;
        if (b == null || b.isRecycled()) {
            return;
        }
        canvas.drawBitmap(b, null, drawnRect(), paint);
    }
}
