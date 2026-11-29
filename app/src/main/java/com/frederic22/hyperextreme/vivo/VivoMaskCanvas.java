package com.frederic22.hyperextreme.vivo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import java.util.ArrayDeque;

/**
 * 闪卡与液态壁纸共用的蒙版涂抹/擦除画布（支持最多 6 步撤销、原图对比与笔刷尺寸调节）。
 */
public final class VivoMaskCanvas extends View implements AutoCloseable {
    public final Bitmap photo;
    public final Bitmap mask;
    public final RectF rect = new RectF();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint overlay = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final ArrayDeque<int[]> history = new ArrayDeque<>();

    public boolean erase = false;
    public boolean showMask = true;
    public float brush = 0.04f;
    public Runnable onHistoryChanged;

    private float lastX;
    private float lastY;
    private boolean closed;
    private boolean touching;

    public VivoMaskCanvas(Context context, Bitmap source, Bitmap initial) {
        super(context);
        setContentDescription("照片蒙版编辑画布");
        float scale = Math.min(1f, 1280f / Math.max(1, Math.max(source.getWidth(), source.getHeight())));
        int w = Math.max(1, Math.round(source.getWidth() * scale));
        int h = Math.max(1, Math.round(source.getHeight() * scale));
        photo = Bitmap.createScaledBitmap(source, w, h, true);
        if (photo != source) source.recycle();
        mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        mask.eraseColor(Color.BLACK);
        if (initial != null) {
            new Canvas(mask).drawBitmap(initial, null, new Rect(0, 0, w, h), paint);
            initial.recycle();
        }
        overlay.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
            0, 0, 0, 0, 40,
            0, 0, 0, 0, 180,
            0, 0, 0, 0, 255,
            0.44f, 0, 0, 0, 0
        })));
    }

    @Override
    protected void onDraw(Canvas c) {
        if (closed || getWidth() <= 0 || getHeight() <= 0) return;
        float scale = Math.min((float) getWidth() / photo.getWidth(), (float) getHeight() / photo.getHeight());
        float w = photo.getWidth() * scale;
        float h = photo.getHeight() * scale;
        rect.set((getWidth() - w) / 2f, (getHeight() - h) / 2f, (getWidth() + w) / 2f, (getHeight() + h) / 2f);
        c.drawBitmap(photo, null, rect, paint);
        if (showMask) {
            c.drawBitmap(mask, null, rect, overlay);
        }
        if (touching && showMask) {
            paint.setColor(0xccffffff);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(getResources().getDisplayMetrics().density * 1.5f);
            c.drawCircle(
                    rect.left + lastX * rect.width(),
                    rect.top + lastY * rect.height(),
                    brush * Math.max(rect.width(), rect.height()) / 2f,
                    paint
            );
            paint.setStyle(Paint.Style.FILL);
        }
    }

    private void snapshot() {
        int[] pixels = new int[mask.getWidth() * mask.getHeight()];
        mask.getPixels(pixels, 0, mask.getWidth(), 0, 0, mask.getWidth(), mask.getHeight());
        if (history.size() >= 6) history.removeFirst();
        history.addLast(pixels);
        if (onHistoryChanged != null) onHistoryChanged.run();
    }

    public boolean canUndo() {
        return !closed && !history.isEmpty();
    }

    public void undo() {
        if (history.isEmpty() || closed) return;
        mask.setPixels(history.removeLast(), 0, mask.getWidth(), 0, 0, mask.getWidth(), mask.getHeight());
        if (onHistoryChanged != null) onHistoryChanged.run();
        invalidate();
    }

    public void clearMask() {
        if (closed) return;
        snapshot();
        mask.eraseColor(Color.BLACK);
        invalidate();
    }

    public void fillAll() {
        if (closed) return;
        snapshot();
        mask.eraseColor(Color.WHITE);
        invalidate();
    }

    public void replaceMask(Bitmap bitmap) {
        if (closed || bitmap == null) return;
        snapshot();
        mask.eraseColor(Color.BLACK);
        new Canvas(mask).drawBitmap(bitmap, null, new Rect(0, 0, mask.getWidth(), mask.getHeight()), null);
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled() || !showMask || closed || rect.width() <= 0f) return true;
        float x = Math.max(0f, Math.min(1f, (e.getX() - rect.left) / rect.width()));
        float y = Math.max(0f, Math.min(1f, (e.getY() - rect.top) / rect.height()));
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!rect.contains(e.getX(), e.getY())) return false;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            lastX = x;
            lastY = y;
            snapshot();
            touching = true;
        }
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            paint.setColor(erase ? Color.BLACK : Color.WHITE);
            paint.setStrokeWidth(brush * Math.max(mask.getWidth(), mask.getHeight()));
            paint.setStrokeCap(Paint.Cap.ROUND);
            Canvas c = new Canvas(mask);
            c.drawLine(lastX * mask.getWidth(), lastY * mask.getHeight(), x * mask.getWidth(), y * mask.getHeight(), paint);
            c.drawCircle(x * mask.getWidth(), y * mask.getHeight(), paint.getStrokeWidth() / 2f, paint);
            lastX = x;
            lastY = y;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touching = false;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        }
        if (action == MotionEvent.ACTION_UP) performClick();
        invalidate();
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        onHistoryChanged = null;
        photo.recycle();
        mask.recycle();
        history.clear();
    }
}
