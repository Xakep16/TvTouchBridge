package com.tvtouchbridge.shizuku;

interface IInputInjector {
    void destroy() = 16777114; // Shizuku UserService destroy transaction

    boolean injectMotion(int action, int pointerCount, in int[] pointerIds, in float[] xs, in float[] ys, long downTime, long eventTime) = 1;
    boolean injectTap(float x, float y) = 2;
    boolean injectSwipe(float x1, float y1, float x2, float y2, int durationMs) = 3;
    boolean injectKeyEvent(int keyCode) = 4;
    boolean injectText(String text) = 5;
    boolean isInputManagerAvailable() = 6;
    boolean grantProjectMediaPermission(String packageName) = 7;
}
