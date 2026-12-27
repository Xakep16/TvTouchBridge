package com.tvtouchbridge.shizuku;

interface IInputInjector {
    void destroy() = 16777114; // Shizuku UserService destroy transaction

    boolean injectMotion(int action, int pointerCount, in int[] pointerIds, in float[] xs, in float[] ys, long downTime, long eventTime);
    boolean injectTap(float x, float y);
    boolean injectSwipe(float x1, float y1, float x2, float y2, int durationMs);
    boolean injectKeyEvent(int keyCode);
    boolean injectText(String text);
    boolean isInputManagerAvailable();
}
