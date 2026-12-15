// SPDX-License-Identifier: GPL-3.0-only
package com.openrecorder.app;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

/** Host checks for root subprocesses and touch-setting ownership, not a real Android root grant. */
public final class RootChecks {
    private static int checks;

    public static void main(String[] args) throws Exception {
        expect("real UID response", RootAccessProbe.Status.GRANTED, command("printf '0\\n'"));
        expect("whitespace", RootAccessProbe.Status.GRANTED, command("printf ' 0\\n'"));
        expect("ordinary app UID", RootAccessProbe.Status.DENIED, command("printf '10123\\n'"));
        expect("successful command without UID", RootAccessProbe.Status.DENIED, command("exit 0"));
        expect("denied exit despite zero output", RootAccessProbe.Status.DENIED,
                command("printf '0\\n'; exit 1"));
        expect("stderr must not grant root", RootAccessProbe.Status.DENIED,
                command("printf '0\\n' >&2"));
        expect("ambiguous stdout", RootAccessProbe.Status.DENIED,
                command("printf '0\\n10123\\n'"));
        expect("warnings are independent", RootAccessProbe.Status.GRANTED,
                command("printf 'manager warning\\n' >&2; printf '0\\n'"));
        expect("missing su", RootAccessProbe.Status.UNAVAILABLE,
                RootAccessProbe.check(() -> { throw new IOException("not found"); }, 100));
        expect("retry after denial", RootAccessProbe.Status.DENIED, command("exit 1"));
        expect("grant after denial is not cached", RootAccessProbe.Status.GRANTED,
                command("printf '0\\n'"));
        expect("bounded stdout", RootAccessProbe.Status.ERROR,
                command("i=0; while [ $i -lt 10000 ]; do printf x; i=$((i+1)); done"));
        expect("both pipes drained", RootAccessProbe.Status.GRANTED,
                command("i=0; while [ $i -lt 10000 ]; do printf warning >&2; i=$((i+1)); done; printf '0\\n'"));

        AtomicReference<Process> timedProcess = new AtomicReference<>();
        long start = System.nanoTime();
        expect("authorization timeout", RootAccessProbe.Status.TIMEOUT,
                RootAccessProbe.check(() -> {
                    Process process = new ProcessBuilder("/bin/sh", "-c", "exec sleep 10").start();
                    timedProcess.set(process);
                    return process;
                }, 80));
        require("timeout bounded", System.nanoTime() - start < 2_000_000_000L);
        timedProcess.get().waitFor();
        require("timed out process killed", !timedProcess.get().isAlive());

        AtomicReference<RootAccessProbe.Status> cancelled = new AtomicReference<>();
        AtomicReference<Process> cancelledProcess = new AtomicReference<>();
        Thread test = new Thread(() -> {
            cancelled.set(RootAccessProbe.check(() -> {
                Process process = new ProcessBuilder("/bin/sh", "-c", "exec sleep 10").start();
                cancelledProcess.set(process);
                return process;
            }, 10_000));
            if (!Thread.currentThread().isInterrupted()) throw new AssertionError("Interrupt lost");
        });
        test.start();
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (cancelledProcess.get() == null && test.isAlive() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        test.interrupt();
        test.join(2000);
        require("cancellation completes", !test.isAlive());
        expect("cancellation never grants", RootAccessProbe.Status.ERROR, cancelled.get());
        require("cancelled process started", cancelledProcess.get() != null);
        cancelledProcess.get().waitFor();
        require("cancelled process killed", !cancelledProcess.get().isAlive());
        checkTouchSessions();
        System.out.println("PASS: " + checks + " root and Show touches checks");
    }

    private static void checkTouchSessions() throws Exception {
        MemoryStore off = new MemoryStore("0");
        ShowTouchesSession session = new ShowTouchesSession(off);
        require("untouched before recording", "0".equals(off.value) && off.backup == null);
        session.start();
        require("native touches enabled", "1".equals(off.value));
        require("original off value saved", off.backup != null && "0".equals(off.backup.value));
        session.start();
        require("duplicate start preserves original", "0".equals(off.backup.value));
        session.restore();
        require("original off restored", "0".equals(off.value) && off.backup == null);
        int writes = off.writes;
        session.restore();
        require("repeated cleanup is harmless", off.writes == writes);

        MemoryStore on = new MemoryStore("1");
        ShowTouchesSession alreadyOn = new ShowTouchesSession(on);
        alreadyOn.start();
        alreadyOn.restore();
        require("previously enabled stays enabled", "1".equals(on.value) && on.backup == null);

        MemoryStore absent = new MemoryStore(null);
        ShowTouchesSession noSetting = new ShowTouchesSession(absent);
        noSetting.start();
        require("absent value has a distinct backup", absent.backup != null && absent.backup.value == null);
        noSetting.restore();
        require("absent original restored exactly", absent.value == null && absent.backup == null);

        MemoryStore unusual = new MemoryStore("2");
        ShowTouchesSession preserveExactValue = new ShowTouchesSession(unusual);
        preserveExactValue.start();
        preserveExactValue.restore();
        require("nonstandard original preserved", "2".equals(unusual.value));

        MemoryStore readDenied = new MemoryStore("0");
        readDenied.failRead = true;
        expectIo("read failure aborts startup", () -> new ShowTouchesSession(readDenied).start());
        require("read failure cannot alter setting", readDenied.writes == 0 && readDenied.backup == null);

        MemoryStore saveDenied = new MemoryStore("0");
        saveDenied.failSave = true;
        expectIo("checkpoint failure aborts startup", () -> new ShowTouchesSession(saveDenied).start());
        require("no modification without durable backup", saveDenied.writes == 0 && "0".equals(saveDenied.value));

        for (boolean changeFirst : new boolean[] {false, true}) {
            MemoryStore denied = new MemoryStore("0");
            denied.failWrites = 1;
            denied.changeBeforeFailure = changeFirst;
            expectIo("enable failure is reported", () -> new ShowTouchesSession(denied).start());
            require("failed enable restores original", "0".equals(denied.value) && denied.backup == null);
        }

        MemoryStore restoreDenied = new MemoryStore("0");
        ShowTouchesSession pending = new ShowTouchesSession(restoreDenied);
        pending.start();
        restoreDenied.failWrites = 1;
        expectIo("restoration failure is reported", pending::restore);
        require("failed restoration retains backup", restoreDenied.backup != null && "1".equals(restoreDenied.value));
        pending.restore();
        require("restoration can be retried", "0".equals(restoreDenied.value) && restoreDenied.backup == null);

        MemoryStore crashed = new MemoryStore("0");
        new ShowTouchesSession(crashed).start();
        new ShowTouchesSession(crashed).restore();
        require("new helper recovers interrupted session", "0".equals(crashed.value) && crashed.backup == null);

        MemoryStore interrupted = new MemoryStore("0");
        new ShowTouchesSession(interrupted).start();
        ShowTouchesSession nextRecording = new ShowTouchesSession(interrupted);
        nextRecording.start();
        require("new recording does not adopt stale enabled state", "0".equals(interrupted.backup.value));
        nextRecording.restore();
        require("new recording restores real original", "0".equals(interrupted.value));

        MemoryStore deleteDenied = new MemoryStore("0");
        ShowTouchesSession clearFailure = new ShowTouchesSession(deleteDenied);
        clearFailure.start();
        deleteDenied.failClear = true;
        expectIo("journal deletion failure reported", clearFailure::restore);
        require("setting restored before journal deletion", "0".equals(deleteDenied.value) && deleteDenied.backup != null);
        deleteDenied.failClear = false;
        new ShowTouchesSession(deleteDenied).restore();
        require("journal deletion failure is recoverable", deleteDenied.backup == null);

        MemoryStore rollbackDenied = new MemoryStore("0");
        rollbackDenied.failWrites = 2;
        rollbackDenied.changeBeforeFailure = true;
        try {
            new ShowTouchesSession(rollbackDenied).start();
            throw new AssertionError("Enable and rollback must fail");
        } catch (IOException error) {
            require("rollback error retained", error.getSuppressed().length == 1);
        }
        require("failed rollback retains recovery state", rollbackDenied.backup != null);
        new ShowTouchesSession(rollbackDenied).restore();
        require("failed rollback recoverable on reconnect", "0".equals(rollbackDenied.value) && rollbackDenied.backup == null);

        MemoryStore permissionDenied = new MemoryStore("0");
        permissionDenied.failSecurity = true;
        try {
            new ShowTouchesSession(permissionDenied).start();
            throw new AssertionError("Security failure must be reported");
        } catch (SecurityException expected) {
            require("permission failure rolls back", "0".equals(permissionDenied.value) && permissionDenied.backup == null);
        }
    }

    @FunctionalInterface
    private interface IoOperation { void run() throws IOException; }

    private static void expectIo(String name, IoOperation operation) throws Exception {
        try {
            operation.run();
        } catch (IOException expected) {
            checks++;
            return;
        }
        throw new AssertionError(name);
    }

    private static final class MemoryStore implements ShowTouchesSession.Store {
        String value;
        ShowTouchesSession.Backup backup;
        int writes;
        int failWrites;
        boolean changeBeforeFailure;
        boolean failRead;
        boolean failSave;
        boolean failClear;
        boolean failSecurity;

        MemoryStore(String value) { this.value = value; }

        @Override public String readValue() throws IOException {
            if (failRead) throw new IOException("Read denied");
            return value;
        }

        @Override public void writeValue(String next) throws IOException {
            writes++;
            if (failSecurity) {
                failSecurity = false;
                throw new SecurityException("Permission revoked");
            }
            if (failWrites > 0) {
                failWrites--;
                if (changeBeforeFailure) value = next;
                throw new IOException("Write denied");
            }
            value = next;
        }

        @Override public ShowTouchesSession.Backup readBackup() { return backup; }
        @Override public void saveBackup(String previous) throws IOException {
            if (failSave) throw new IOException("Disk full");
            backup = new ShowTouchesSession.Backup(previous);
        }
        @Override public void clearBackup() throws IOException {
            if (failClear) throw new IOException("Delete denied");
            backup = null;
        }
    }

    private static RootAccessProbe.Status command(String script) {
        return RootAccessProbe.check(() -> new ProcessBuilder("/bin/sh", "-c", script).start(), 2_000);
    }

    private static void expect(String name, RootAccessProbe.Status expected, RootAccessProbe.Status actual) {
        if (expected != actual) throw new AssertionError(name + ": " + actual + " != " + expected);
        checks++;
    }

    private static void require(String name, boolean value) {
        if (!value) throw new AssertionError(name);
        checks++;
    }
}
