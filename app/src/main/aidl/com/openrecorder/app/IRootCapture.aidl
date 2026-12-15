// SPDX-License-Identifier: GPL-3.0-only
package com.openrecorder.app;

import android.view.Surface;

/** Only the owning APK may call this session-scoped service. */
interface IRootCapture {
    int getUid();
    // Returns an empty string on success, or a diagnostic on failure.
    String startCapture(in Surface surface, int width, int height, int densityDpi);
    // Saves the previous Android setting before enabling its native touch indicators.
    String enableShowTouches();
    void stopCapture();
}
