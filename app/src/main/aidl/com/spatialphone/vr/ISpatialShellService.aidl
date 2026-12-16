package com.spatialphone.vr;

import android.view.Surface;

interface ISpatialShellService {
    int createAppDisplay(String tag, int width, int height, int dpi, in Surface surface);
    boolean launchAppOnDisplay(int displayId, String packageName, String activityName);
    void resizeDisplay(int displayId, int width, int height, int dpi);
    void injectTouch(int displayId, int action, float x, float y, long downTime, long eventTime);
    void injectScroll(int displayId, float x, float y, float vScroll);
    void injectKey(int displayId, int keyCode);
    void injectText(int displayId, String text);
    void destroyDisplay(int displayId);
    String getDiagnostics();
    void destroy();
}
