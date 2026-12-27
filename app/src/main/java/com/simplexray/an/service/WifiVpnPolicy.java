package com.simplexray.an.service;

/** Decisions on the main thread. No Android dependencies so handovers can be replayed on a JVM. */
final class WifiVpnPolicy {
    enum Recovery { IGNORE, RECHECK, NEED_LOCATION, NEED_BACKGROUND_LOCATION, START }

    static boolean vpnDisabled(boolean ipsec, boolean coreOnly) {
        return !ipsec && coreOnly;
    }

    // When automation manages the new VPN, let it evaluate the current network first.
    static boolean shouldResume(boolean wasRunning, boolean automationEnabled, boolean targetDisabled,
                                boolean monitorReady) {
        return wasRunning && (!automationEnabled || targetDisabled || !monitorReady);
    }

    static Recovery recovery(boolean enabled, boolean vpnDisabled, boolean monitoring,
                             boolean canReadWifi, boolean canReadInBackground) {
        if (!enabled || vpnDisabled) return Recovery.IGNORE;
        if (monitoring) return Recovery.RECHECK;
        if (!canReadWifi) return Recovery.NEED_LOCATION;
        if (!canReadInBackground) return Recovery.NEED_BACKGROUND_LOCATION;
        return Recovery.START;
    }

    enum Step { IDLE, WAIT, CONNECT, DISCONNECT, EXHAUSTED }
    private static final int MAX_ATTEMPTS = 3;
    private Boolean target;
    private Boolean pending;
    private boolean manual;
    private int attempts;
    private int refreshes;
    private long requestedAt;

    void rulesChanged() {
        target = null;
        manual = false;
        attempts = 0;
        refreshes = 0;
    }

    // A different backend cannot acknowledge a request made to the previous one.
    void modeChanged() {
        rulesChanged();
        pending = null;
        requestedAt = 0;
    }

    // Re-register only twice per unresolved handover. Never guess that an unknown SSID is trusted.
    boolean refreshUnknown() {
        if (refreshes >= 2) return false;
        refreshes++;
        return true;
    }

    // A manual switch takes precedence until the next change of trust, even on a cold tile start.
    void manualChange(Boolean currentTarget) {
        target = currentTarget;
        manual = true;
        pending = null;
        attempts = 0;
    }

    void retryIfExhausted() {
        if (attempts > MAX_ATTEMPTS) attempts = 0;
    }

    Step next(boolean desired, boolean running, long now) {
        refreshes = 0;
        if (target == null || target != desired) {
            if (target != null) manual = false;
            target = desired;
            attempts = 0;
        }
        if (manual) return Step.IDLE;

        if (pending != null) {
            long elapsed = now - requestedAt;
            // A service record appears before TUN setup and can disappear before native teardown.
            if (elapsed < (pending ? 1500L : 500L)) return Step.WAIT;
            if (running != pending && elapsed < 5000L) return Step.WAIT;
            boolean stopped = !pending && !running;
            pending = null;
            if (stopped && desired) return Step.WAIT;
        }
        if (running == desired) {
            attempts = 0;
            return Step.IDLE;
        }
        if (attempts > MAX_ATTEMPTS) return Step.IDLE;
        if (++attempts > MAX_ATTEMPTS) return Step.EXHAUSTED;
        pending = desired;
        requestedAt = now;
        return desired ? Step.CONNECT : Step.DISCONNECT;
    }

    // Permission/configuration errors need user action. Never retry them on a timer.
    void cancelRequest() {
        pending = null;
        attempts = 0;
    }
}
