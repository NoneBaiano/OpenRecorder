// SPDX-License-Identifier: GPL-3.0-only
package com.openrecorder.app;

import java.io.IOException;

final class RootCaptureException extends IOException {
    RootCaptureException(String message) { super(message); }
    RootCaptureException(String message, Throwable cause) { super(message, cause); }
}
