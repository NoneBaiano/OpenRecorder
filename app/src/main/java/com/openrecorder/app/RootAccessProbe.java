// SPDX-License-Identifier: GPL-3.0-only
package com.openrecorder.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** A fresh su request, never a package/path heuristic or a cached non-root shell. */
public final class RootAccessProbe {
    public enum Status { UNCHECKED, CHECKING, GRANTED, DENIED, UNAVAILABLE, TIMEOUT, ERROR }

    @FunctionalInterface
    interface ProcessStarter { Process start() throws IOException; }

    private RootAccessProbe() {}

    public static Status check() {
        return check(() -> new ProcessBuilder("su", "-c", "/system/bin/id -u").start(), 30_000L);
    }

    static Status check(ProcessStarter starter, long timeoutMillis) {
        Process process = null;
        StreamCollector stdout = null;
        StreamCollector stderr = null;
        try {
            process = starter.start();
            process.getOutputStream().close();
            stdout = new StreamCollector(process.getInputStream());
            stderr = new StreamCollector(process.getErrorStream());
            stdout.start();
            stderr.start();
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                return Status.TIMEOUT;
            }
            stdout.join(500L);
            stderr.join(500L);
            if (stdout.isAlive() || stdout.failed) return Status.ERROR;
            // stderr cannot grant access. Exit status alone cannot grant access either.
            return process.exitValue() == 0 && "0".equals(stdout.output().trim())
                    ? Status.GRANTED : Status.DENIED;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Status.ERROR;
        } catch (IOException unavailable) {
            return process == null ? Status.UNAVAILABLE : Status.ERROR;
        } catch (SecurityException denied) {
            return Status.DENIED;
        } finally {
            if (process != null) {
                if (process.isAlive()) process.destroyForcibly();
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            }
        }
    }

    private static void closeQuietly(InputStream stream) {
        try { stream.close(); } catch (IOException ignored) { }
    }

    /** Drain both pipes to avoid deadlocks, but retain at most 4 KiB. */
    private static final class StreamCollector extends Thread {
        private final InputStream stream;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private volatile boolean failed;

        StreamCollector(InputStream stream) {
            super("RootProbeOutput");
            setDaemon(true);
            this.stream = stream;
        }

        @Override public void run() {
            byte[] buffer = new byte[512];
            try {
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    int remaining = 4096 - bytes.size();
                    if (remaining > 0) bytes.write(buffer, 0, Math.min(remaining, count));
                    if (count > remaining) failed = true;
                }
            } catch (IOException error) {
                failed = true;
            }
        }

        String output() { return new String(bytes.toByteArray(), StandardCharsets.UTF_8); }
    }
}
