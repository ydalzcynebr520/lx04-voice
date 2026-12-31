package com.lx04.mic;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

/** One bounded, non-focusable capsule. All window work runs on the main looper. */
final class Overlay {
    private static final String TAG = "lx04-mic";
    private static VoiceOrb view;
    private static WindowManager wm;
    private static OrbBounds current;
    private static int lastX = -1, lastY = -1;

    private Overlay() {}

    static boolean canDraw(Context context) {
        try { return Settings.canDrawOverlays(context); }
        catch (RuntimeException e) { return false; }
    }

    static void refresh(Context context, String focus) {
        try {
            Context app = context.getApplicationContext();
            PowerManager power = app.getSystemService(PowerManager.class);
            KeyguardManager keyguard = app.getSystemService(KeyguardManager.class);
            if (!MicService.state.on || MicService.visible || !canDraw(app)
                    || (power != null && !power.isInteractive())) {
                hideNow();
                return;
            }
            boolean lock = OrbBounds.lockScreen(focus) || keyguard != null && keyguard.isKeyguardLocked();
            WindowManager manager = app.getSystemService(WindowManager.class);
            if (manager == null) { hideNow(); return; }
            Point size = new Point();
            manager.getDefaultDisplay().getSize(size);
            if (current != null && current.matches(size.x, size.y, lock)) return;
            hideNow();
            if (size.x > 0 && size.y > 0) add(app, manager, size, lock);
        } catch (RuntimeException e) {
            Log.w(TAG, "overlay unavailable", e);
            hideNow();
        }
    }

    private static void add(Context app, WindowManager manager, Point size, boolean lock) {
        OrbBounds bounds = new OrbBounds(size.x, size.y, lock);
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if (lock) flags |= WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(bounds.width, bounds.height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        p.x = lock ? bounds.right : bounds.x(lastX < 0 ? (size.x - bounds.width) / 2 : lastX);
        p.y = lock ? bounds.top : bounds.y(lastY);
        p.setTitle("LX04MicOrb");
        VoiceOrb bar = new VoiceOrb(app);
        bar.setOnTouchListener(new View.OnTouchListener() {
            private float dx, dy;

            @Override public boolean onTouch(View v, MotionEvent event) {
                if (v != view) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dx = event.getRawX() - p.x;
                        dy = event.getRawY() - p.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        p.x = bounds.x(Math.round(event.getRawX() - dx));
                        p.y = bounds.y(Math.round(event.getRawY() - dy));
                        if (!lock) { lastX = p.x; lastY = p.y; }
                        try { manager.updateViewLayout(v, p); }
                        catch (RuntimeException e) { Log.w(TAG, "overlay drag", e); hideNow(); }
                        return true;
                    default:
                        return true;
                }
            }
        });
        manager.addView(bar, p);
        view = bar;
        wm = manager;
        current = bounds;
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        bar.setAlpha(0f);
        bar.setScaleX(.91f);
        bar.setScaleY(.91f);
        bar.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start();
    }

    static void hideNow() {
        View old = view;
        WindowManager manager = wm;
        view = null;
        wm = null;
        current = null;
        if (old == null || manager == null) return;
        try {
            old.animate().cancel();
            manager.removeViewImmediate(old);
        } catch (RuntimeException e) { Log.w(TAG, "overlay remove", e); }
    }
}
