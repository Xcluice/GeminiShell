package com.xcluice.geminishell;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.View;

/** Black and white loading motion: a breathing star with an orbiting dot. */
final class LoadingView extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path star = new Path();
    private final long start = SystemClock.uptimeMillis();
    private final float dp;
    private boolean stopped;

    LoadingView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        setBackgroundColor(0xFF131314);
        float r = 26 * dp;
        star.moveTo(0, -r);
        star.quadTo(0, 0, r, 0);
        star.quadTo(0, 0, 0, r);
        star.quadTo(0, 0, -r, 0);
        star.quadTo(0, 0, 0, -r);
        star.close();
    }

    void stop() {
        stopped = true;
    }

    @Override
    protected void onDraw(Canvas c) {
        long t = SystemClock.uptimeMillis() - start;
        float breathe = 0.86f + 0.14f * (float) Math.sin(t / 260.0);
        double angle = t / 220.0;

        int cx = getWidth() / 2;
        int cy = getHeight() / 2;
        c.translate(cx, cy);

        paint.setColor(0xFFF2F2F2);
        c.save();
        c.scale(breathe, breathe);
        c.drawPath(star, paint);
        c.restore();

        for (int i = 0; i < 5; i++) {
            double a = angle - i * 0.22;
            paint.setColor(0xFFF2F2F2);
            paint.setAlpha(220 - i * 45);
            c.drawCircle((float) Math.cos(a) * 46 * dp, (float) Math.sin(a) * 46 * dp,
                    (3.2f - i * 0.4f) * dp, paint);
        }
        paint.setAlpha(255);

        // Only dirty the small center bounding box to minimize GPU overdraw during page load
        if (!stopped) {
            int box = (int) (56 * dp);
            postInvalidateDelayed(33, cx - box, cy - box, cx + box, cy + box);
        }
    }
}
