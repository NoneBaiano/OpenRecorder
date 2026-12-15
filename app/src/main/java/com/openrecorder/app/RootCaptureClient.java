// SPDX-License-Identifier: GPL-3.0-only
package com.openrecorder.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import com.topjohnwu.superuser.Shell;
import com.topjohnwu.superuser.ipc.RootService;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** All waits and IPC run off the UI thread; libsu bind/unbind runs on the main thread. */
final class RootCaptureClient implements AutoCloseable {
    private static final String TAG = "RootCaptureClient";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "RootCaptureIPC");
        thread.setDaemon(true);
        return thread;
    });
    private final CountDownLatch connected = new CountDownLatch(1);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Runnable onDisconnected;
    private volatile IRootCapture remote;
    private volatile Exception connectionError;
    private volatile java.lang.Process launchProcess;
    private boolean bindingRequested; // Main-thread confined.

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (closed.get()) {
                unbindOnMain();
                return;
            }
            remote = IRootCapture.Stub.asInterface(binder);
            connected.countDown();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            remote = null;
            connectionError = new RootCaptureException("Root capture service disconnected");
            connected.countDown();
            if (!closed.get()) onDisconnected.run();
        }

        @Override public void onNullBinding(ComponentName name) { onServiceDisconnected(name); }
        @Override public void onBindingDied(ComponentName name) { onServiceDisconnected(name); }
    };

    RootCaptureClient(Runnable onDisconnected) { this.onDisconnected = onDisconnected; }

    void connect(Context context) throws RootCaptureException {
        requireWorkerThread();
        // Do not create a pending libsu binding until authorization succeeds.
        // A denied launch can otherwise leave the shared bind task pending on retry.
        RootAccessProbe.Status access;
        try {
            access = RootAccessProbe.check(() -> {
                java.lang.Process process = new ProcessBuilder(
                        "su", "-c", "/system/bin/id -u").start();
                launchProcess = process;
                if (closed.get()) process.destroyForcibly();
                return process;
            }, 30_000L);
        } finally {
            launchProcess = null;
        }
        if (access != RootAccessProbe.Status.GRANTED) {
            close();
            throw new RootCaptureException("Root access is " + access);
        }
        if (closed.get()) throw new RootCaptureException("Root session already closed");
        Intent intent = new Intent(context.getApplicationContext(), RootCaptureService.class);
        main.post(() -> {
            if (closed.get()) return;
            try {
                bindingRequested = true;
                Shell.Task launchTask = RootService.bindOrTask(intent, main::post, connection);
                if (launchTask != null) {
                    worker.execute(() -> launch(launchTask));
                }
            } catch (RuntimeException error) {
                connectionError = error;
                connected.countDown();
            }
        });
        try {
            if (!connected.await(35, TimeUnit.SECONDS)) {
                throw new RootCaptureException("Root authorization or service startup timed out");
            }
            if (connectionError != null || remote == null || closed.get()) {
                throw new RootCaptureException("Root service unavailable; authorize the app and retry",
                        connectionError);
            }
            call(() -> {
                if (remote.getUid() != 0) throw new SecurityException("Helper does not have UID 0");
                return null;
            }, 5);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            close();
            throw new RootCaptureException("Root connection interrupted", error);
        } catch (RootCaptureException error) {
            close();
            throw error;
        }
    }

    private void launch(Shell.Task task) {
        // A NEW su shell on every session allows a successful retry after an earlier denial.
        // Do not use libsu's cached main shell, which may have fallen back to an ordinary sh.
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder("su").start();
            launchProcess = process;
            if (closed.get()) return;
            try (Shell shell = Shell.Builder.create().setTimeout(30).build(process)) {
                if (closed.get()) return;
                if (!shell.isRoot()) throw new SecurityException("Root access denied");
                shell.execTask(task);
            }
        } catch (Exception error) {
            connectionError = error;
            connected.countDown();
        } finally {
            launchProcess = null;
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    void start(Surface surface, int width, int height, int densityDpi) throws RootCaptureException {
        requireWorkerThread();
        call(() -> {
            IRootCapture service = remote;
            if (service == null) throw new IllegalStateException("Root service disconnected");
            String diagnostic = service.startCapture(surface, width, height, densityDpi);
            if (diagnostic == null || !diagnostic.isEmpty()) {
                throw new RootCaptureException("Secure display rejected: " + diagnostic);
            }
            return null;
        }, 10);
    }

    void enableShowTouches() throws RootCaptureException {
        requireWorkerThread();
        call(() -> {
            IRootCapture service = remote;
            if (service == null) throw new IllegalStateException("Root service disconnected");
            String diagnostic = service.enableShowTouches();
            if (diagnostic == null || !diagnostic.isEmpty()) {
                throw new RootCaptureException("Unable to enable Show touches: " + diagnostic);
            }
            return null;
        }, 5);
    }

    private <T> T call(java.util.concurrent.Callable<T> operation, long timeoutSeconds)
            throws RootCaptureException {
        Future<T> future = worker.submit(operation);
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new RootCaptureException("Root operation interrupted", error);
        } catch (Exception error) {
            future.cancel(true);
            throw new RootCaptureException("Root capture operation failed", error);
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        connected.countDown();
        IRootCapture service = remote;
        remote = null;
        // Detach the producer before draining its encoder whenever the root service responds.
        // UI-thread cleanup does not wait; last-client unbinding also destroys the helper.
        if (service != null && !worker.isShutdown()) {
            Future<?> stop = worker.submit(() -> {
                try { service.stopCapture(); } catch (Exception error) {
                    Log.w(TAG, "Root session already stopped", error);
                }
            });
            if (Looper.myLooper() != Looper.getMainLooper()) {
                try { stop.get(2, TimeUnit.SECONDS); } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    stop.cancel(true);
                } catch (Exception error) {
                    stop.cancel(true);
                    Log.w(TAG, "Root cleanup timed out; unbinding", error);
                }
            }
        }
        main.post(this::unbindOnMain);
        java.lang.Process process = launchProcess;
        if (process != null && process.isAlive()) process.destroyForcibly();
        worker.shutdown();
    }

    private void unbindOnMain() {
        if (!bindingRequested) return;
        bindingRequested = false;
        try { RootService.unbind(connection); } catch (RuntimeException error) {
            Log.w(TAG, "Root service unbind failed", error);
        }
    }

    private static void requireWorkerThread() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("Root capture must run off the main thread");
        }
    }
}
