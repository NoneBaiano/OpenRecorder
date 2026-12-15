// SPDX-License-Identifier: GPL-3.0-only
package com.openrecorder.app;

import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.AtomicFile;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import com.topjohnwu.superuser.ipc.RootService;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Session-bound root helper. Not an exported Android service or a persistent daemon. */
public final class RootCaptureService extends RootService {
    private static final String TAG = "RootCaptureService";
    private final Object lock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private VirtualDisplay display;
    private Surface inputSurface;
    private int ownerUid;
    private long generation;
    private ShowTouchesSession touchesSession;
    private boolean destroyed;

    private final IRootCapture.Stub binder = new IRootCapture.Stub() {
        @Override public int getUid() {
            enforceOwner();
            return Process.myUid();
        }

        @Override public String startCapture(Surface surface, int width, int height, int densityDpi) {
            enforceOwner();
            // A Binder call arrives with the APK's identity. System operations below belong
            // to THIS privileged process, never to the caller's unprivileged identity.
            long identity = Binder.clearCallingIdentity();
            synchronized (lock) {
                try {
                    if (destroyed) throw new IllegalStateException("Root session already closed");
                    releaseDisplayLocked();
                    inputSurface = surface;
                    long captureGeneration = ++generation;
                    if (Process.myUid() != 0) throw new SecurityException("Helper UID is not 0");
                    if (surface == null || !surface.isValid() || width <= 0 || height <= 0
                            || densityDpi <= 0 || width > 16384 || height > 16384) {
                        throw new IllegalArgumentException("Invalid encoder surface or dimensions");
                    }
                    DisplayManager manager = getSystemService(DisplayManager.class);
                    if (manager == null) throw new IllegalStateException("Display service unavailable");
                    // DMS enforces CAPTURE_SECURE_VIDEO_OUTPUT for this request. The APK
                    // cannot acquire that signature permission with a manifest entry or pm grant.
                    // Root makes the request; no flag is removed from any other app's window.
                    display = manager.createVirtualDisplay(
                            "Open Recorder — root",
                            width, height, densityDpi, surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE
                                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            new VirtualDisplay.Callback() {
                                @Override public void onStopped() {
                                    // Unexpected removal must stop recording, not silently freeze it.
                                    synchronized (lock) {
                                        if (display != null && generation == captureGeneration) {
                                            stopSelf();
                                        }
                                    }
                                }
                            }, mainHandler);
                    if (display == null || (display.getDisplay().getFlags() & Display.FLAG_SECURE) == 0) {
                        throw new SecurityException("System did not create a secure virtual display");
                    }
                    return "";
                } catch (RuntimeException | LinkageError error) {
                    Log.e(TAG, "Secure capture could not start", error);
                    releaseLocked();
                    String reason = error.getClass().getSimpleName() + ": " + error.getMessage();
                    return reason.substring(0, Math.min(reason.length(), 500));
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
            }
        }

        @Override public String enableShowTouches() {
            enforceOwner();
            long identity = Binder.clearCallingIdentity();
            try {
                synchronized (lock) {
                    if (destroyed) throw new IllegalStateException("Root session already closed");
                    if (Process.myUid() != 0) throw new SecurityException("Helper UID is not 0");
                    touchesSession.start();
                }
                return "";
            } catch (IOException | RuntimeException error) {
                Log.e(TAG, "Unable to enable native touch indicators", error);
                String reason = error.getClass().getSimpleName() + ": " + error.getMessage();
                return reason.substring(0, Math.min(reason.length(), 500));
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }

        @Override public void stopCapture() {
            enforceOwner();
            long identity = Binder.clearCallingIdentity();
            try {
                synchronized (lock) { releaseLocked(); }
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    };

    @Override public void onCreate() {
        ownerUid = getApplicationInfo().uid;
        touchesSession = new ShowTouchesSession(new AndroidTouchesStore(
                ownerUid,
                new File(getNoBackupFilesDir(), "root_show_touches_state")));
        synchronized (lock) { restoreTouchesLocked(); }
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public void onDestroy() {
        long identity = Binder.clearCallingIdentity();
        try {
            synchronized (lock) {
                destroyed = true;
                releaseLocked();
            }
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void enforceOwner() {
        if (Binder.getCallingUid() != ownerUid) {
            throw new SecurityException("Caller is not the owning APK");
        }
    }

    private void releaseLocked() {
        try {
            releaseDisplayLocked();
        } finally {
            restoreTouchesLocked();
        }
    }

    private void restoreTouchesLocked() {
        if (touchesSession == null) return;
        try {
            touchesSession.restore();
        } catch (IOException | RuntimeException error) {
            // Keep the journal for a retry when the helper next starts or closes.
            Log.e(TAG, "Could not restore show_touches; recovery remains pending", error);
        }
    }

    private void releaseDisplayLocked() {
        generation++;
        VirtualDisplay previous = display;
        display = null;
        if (previous != null) {
            try { previous.release(); } catch (RuntimeException error) {
                Log.w(TAG, "Virtual display release failed", error);
            }
        }
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
    }

    private static final class AndroidTouchesStore implements ShowTouchesSession.Store {
        private static final int JOURNAL_MAGIC = 0x4f525431;
        private final int userId;
        private final AtomicFile journal;

        AndroidTouchesStore(int appUid, File backup) {
            // Android allocates 100,000 UIDs per user. Use the APK's user, not root's UID 0.
            userId = appUid / 100_000;
            journal = new AtomicFile(backup);
        }

        @Override public String readValue() throws IOException {
            return SettingsCommand.parseValue(SettingsCommand.execute(userId, "get", null));
        }

        @Override public void writeValue(String value) throws IOException {
            SettingsCommand.execute(userId, value == null ? "delete" : "put", value);
            if (!Objects.equals(value, readValue())) {
                throw new IOException("Android rejected the show_touches setting");
            }
        }

        @Override public ShowTouchesSession.Backup readBackup() throws IOException {
            try (DataInputStream input = new DataInputStream(journal.openRead())) {
                if (input.readInt() != JOURNAL_MAGIC) {
                    throw new IOException("Invalid show_touches recovery journal");
                }
                return new ShowTouchesSession.Backup(input.readBoolean() ? input.readUTF() : null);
            } catch (FileNotFoundException missing) {
                if (journal.getBaseFile().exists()
                        || new File(journal.getBaseFile().getPath() + ".bak").exists()) {
                    throw missing;
                }
                return null;
            }
        }

        @Override public void saveBackup(String value) throws IOException {
            FileOutputStream stream = journal.startWrite();
            try {
                DataOutputStream output = new DataOutputStream(stream);
                output.writeInt(JOURNAL_MAGIC);
                output.writeBoolean(value != null);
                if (value != null) output.writeUTF(value);
                output.flush();
                journal.finishWrite(stream);
                stream = null;
                ShowTouchesSession.Backup saved = readBackup();
                if (saved == null || !Objects.equals(saved.value, value)) {
                    throw new IOException("Could not persist show_touches recovery state");
                }
            } finally {
                if (stream != null) journal.failWrite(stream);
            }
        }

        @Override public void clearBackup() throws IOException {
            journal.delete();
            if (readBackup() != null) throw new IOException("Could not clear show_touches journal");
        }
    }

    /** The settings shell command runs in the provider, without acquiring an app ContentResolver. */
    private static final class SettingsCommand {
        // Startup performs get + put + get within the client's five-second IPC timeout.
        private static final long TIMEOUT_MS = 1_000L;

        static String[] arguments(int userId, String operation, String value) {
            List<String> command = new ArrayList<>(Arrays.asList(
                    "/system/bin/cmd", "settings", "--user", Integer.toString(userId),
                    operation, "system", "show_touches"));
            if (value != null) command.add(value);
            return command.toArray(new String[0]);
        }

        static String execute(int userId, String operation, String value) throws IOException {
            // This process already has UID 0. No additional su request or shell interpolation.
            return run(arguments(userId, operation, value));
        }

        static String parseValue(String output) throws IOException {
            String value = output.trim();
            if ("null".equals(value)) return null;
            if (!value.matches("[0-9]+")) {
                throw new IOException("Unexpected show_touches response: " + value);
            }
            return value;
        }

        static String run(String[] command) throws IOException {
            java.lang.Process process = null;
            try {
                process = new ProcessBuilder(command).start();
                process.getOutputStream().close();
                CommandOutput stdout = new CommandOutput(process.getInputStream());
                CommandOutput stderr = new CommandOutput(process.getErrorStream());
                stdout.start();
                stderr.start();
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
                if (!process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    throw new IOException("settings command timed out");
                }
                joinOutput(stdout, deadline);
                joinOutput(stderr, deadline);
                if (stdout.failed || stderr.failed) {
                    throw new IOException("Could not read settings command output");
                }
                String diagnostic = stderr.text().trim();
                if (process.exitValue() != 0 || !diagnostic.isEmpty()) {
                    throw new IOException("settings command failed (exit " + process.exitValue()
                            + "): " + diagnostic);
                }
                return stdout.text().trim();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("settings command interrupted", error);
            } finally {
                if (process != null) {
                    if (process.isAlive()) process.destroyForcibly();
                    closeQuietly(process.getInputStream());
                    closeQuietly(process.getErrorStream());
                }
            }
        }

        private static void joinOutput(Thread output, long deadline)
                throws IOException, InterruptedException {
            if (!output.isAlive()) return;
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                output.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
            }
            if (output.isAlive()) throw new IOException("settings command output timed out");
        }

        private static void closeQuietly(InputStream stream) {
            try { stream.close(); } catch (IOException ignored) { }
        }

        private static final class CommandOutput extends Thread {
            private final InputStream input;
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            private volatile boolean failed;

            CommandOutput(InputStream input) {
                super("RootSettingsOutput");
                setDaemon(true);
                this.input = input;
            }

            @Override public void run() {
                byte[] buffer = new byte[512];
                try {
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        int remaining = 4096 - bytes.size();
                        if (remaining > 0) bytes.write(buffer, 0, Math.min(remaining, count));
                        if (count > remaining) failed = true;
                    }
                } catch (IOException error) {
                    failed = true;
                }
            }

            String text() { return new String(bytes.toByteArray(), StandardCharsets.UTF_8); }
        }
    }
}
