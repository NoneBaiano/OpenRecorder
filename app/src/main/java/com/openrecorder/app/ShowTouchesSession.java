// SPDX-License-Identifier: GPL-3.0-only
package com.openrecorder.app;

import java.io.IOException;

/** Session ownership of Android's show_touches setting, with a durable recovery journal. */
final class ShowTouchesSession {
    static final class Backup {
        final String value;
        Backup(String value) { this.value = value; }
    }

    interface Store {
        String readValue() throws IOException;
        void writeValue(String value) throws IOException;
        Backup readBackup() throws IOException;
        void saveBackup(String value) throws IOException;
        void clearBackup() throws IOException;
    }

    private final Store store;
    private boolean active;

    ShowTouchesSession(Store store) { this.store = store; }

    synchronized void start() throws IOException {
        if (active) return;
        // A previous process may have died after saving or changing the setting.
        restore();
        String previous = store.readValue();
        store.saveBackup(previous);
        try {
            store.writeValue("1");
            active = true;
        } catch (IOException | RuntimeException error) {
            try { restore(); } catch (IOException | RuntimeException rollback) {
                error.addSuppressed(rollback);
            }
            throw error;
        }
    }

    synchronized void restore() throws IOException {
        active = false;
        Backup backup = store.readBackup();
        if (backup == null) return;
        store.writeValue(backup.value);
        // Never discard the recovery journal until restoration succeeds.
        store.clearBackup();
    }
}
