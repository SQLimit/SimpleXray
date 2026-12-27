package com.simplexray.an.service;

import static com.simplexray.an.service.WifiVpnPolicy.Recovery.*;
import static com.simplexray.an.service.WifiVpnPolicy.Step.*;

/*
 * Run from the repository root with a JDK:
 * out=$(mktemp -d)
 * javac -d "$out" app/src/main/java/com/simplexray/an/service/WifiVpnPolicy.java scripts/tests/WifiVpnPolicyTest.java
 * java -cp "$out" com.simplexray.an.service.WifiVpnPolicyTest
 */
public final class WifiVpnPolicyTest {
    private static int checks;
    private static void check(Object actual, Object expected) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
        checks++;
    }

    public static void main(String[] args) {
        check(WifiVpnPolicy.vpnDisabled(false, false), false);
        check(WifiVpnPolicy.vpnDisabled(false, true), true);
        check(WifiVpnPolicy.vpnDisabled(true, false), false);
        check(WifiVpnPolicy.vpnDisabled(true, true), false);
        for (boolean automatic : new boolean[] {false, true}) {
            for (boolean coreOnly : new boolean[] {false, true}) {
                for (boolean ready : new boolean[] {false, true}) {
                    check(WifiVpnPolicy.shouldResume(false, automatic, coreOnly, ready), false);
                    // Resume a live connection unless the new monitor can determine trust.
                    boolean monitorInControl = automatic && !coreOnly && ready;
                    check(WifiVpnPolicy.shouldResume(true, automatic, coreOnly, ready), !monitorInControl);
                }
            }
        }

        for (int mask = 0; mask < 32; mask++) {
            boolean enabled = (mask & 1) != 0;
            boolean coreOnly = (mask & 2) != 0;
            boolean alive = (mask & 4) != 0;
            boolean location = (mask & 8) != 0;
            boolean background = (mask & 16) != 0;
            WifiVpnPolicy.Recovery outcome = WifiVpnPolicy.recovery(enabled, coreOnly, alive, location, background);
            check(outcome, (mask & 3) != 1 ? IGNORE : alive ? RECHECK :
                !location ? NEED_LOCATION : !background ? NEED_BACKGROUND_LOCATION : START);
        }
        // Start on a trusted WLAN, switch to mobile, then return to a trusted WLAN.
        WifiVpnPolicy p = new WifiVpnPolicy();
        check(p.next(false, false, 0), IDLE);
        check(p.next(true, false, 2000), CONNECT);
        check(p.next(true, true, 2400), WAIT);
        check(p.next(true, true, 3600), IDLE);
        check(p.next(false, true, 6400), DISCONNECT);
        check(p.next(false, false, 7200), IDLE);
        // A rapid reversal must wait until the native process finishes closing.
        p = new WifiVpnPolicy();
        check(p.next(false, true, 0), DISCONNECT);
        check(p.next(true, true, 600), WAIT);
        check(p.next(true, false, 800), WAIT);
        check(p.next(true, false, 1200), CONNECT);
        check(p.next(false, true, 1500), WAIT);
        check(p.next(false, true, 3000), DISCONNECT);
        // Foreground start denied or never acknowledged. No unbounded timer loop.
        p = new WifiVpnPolicy();
        check(p.next(true, false, 0), CONNECT);
        check(p.next(true, false, 4999), WAIT);
        check(p.next(true, false, 5000), CONNECT);
        check(p.next(true, false, 10000), CONNECT);
        check(p.next(true, false, 15000), EXHAUSTED);
        check(p.next(true, false, 60000), IDLE);
        p.retryIfExhausted();
        check(p.next(true, false, 61000), CONNECT);
        check(p.next(true, true, 65000), IDLE);
        check(p.next(true, false, 67000), CONNECT);
        p.cancelRequest();
        check(p.next(true, false, 67100), CONNECT);
        // Explicit manual command wins, including cold-start and in-flight actions.
        p.manualChange(true);
        check(p.next(true, false, 70000), IDLE);
        check(p.next(false, false, 72000), IDLE);
        check(p.next(true, false, 75000), CONNECT);
        p.manualChange(false);
        check(p.next(false, true, 78000), IDLE);
        p.rulesChanged();
        check(p.next(false, true, 81000), DISCONNECT);
        p = new WifiVpnPolicy();
        p.manualChange(null);
        check(p.next(false, true, 2000), IDLE);
        check(p.next(false, true, 10000), IDLE);
        check(p.next(true, false, 12000), CONNECT);
        check(p.refreshUnknown(), true);
        check(p.refreshUnknown(), true);
        check(p.refreshUnknown(), false);
        check(p.next(true, true, 14000), IDLE);
        check(p.refreshUnknown(), true);

        // Rules edits preserve a pending operation. Backend changes discard it immediately.
        p = new WifiVpnPolicy();
        check(p.next(true, false, 0), CONNECT);
        p.rulesChanged();
        check(p.next(true, false, 100), WAIT);
        p.modeChanged();
        check(p.next(false, true, 200), DISCONNECT);
        p.modeChanged();
        check(p.next(true, false, 300), CONNECT);
        p.manualChange(true);
        check(p.next(true, false, 400), IDLE);
        p.modeChanged();
        check(p.next(true, false, 500), CONNECT);
        // A fresh mode gets the complete retry and unknown-SSID refresh budgets.
        check(p.next(true, false, 5500), CONNECT);
        check(p.next(true, false, 10500), CONNECT);
        check(p.next(true, false, 15500), EXHAUSTED);
        check(p.refreshUnknown(), true);
        check(p.refreshUnknown(), true);
        check(p.refreshUnknown(), false);
        p.modeChanged();
        check(p.refreshUnknown(), true);
        check(p.refreshUnknown(), true);
        check(p.refreshUnknown(), false);
        check(p.next(true, false, 15600), CONNECT);
        System.out.println("WifiVpnPolicy: " + checks + " checks passed");
    }
}
