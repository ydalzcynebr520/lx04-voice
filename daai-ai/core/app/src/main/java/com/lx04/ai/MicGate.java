package com.lx04.ai;

/** Cross-thread snapshot. Never accept a voice callback from before a PC session. */
final class MicGate {
    private volatile boolean known, held;
    private volatile int epoch;

    boolean known() { return known; }
    boolean held() { return held; }
    boolean blocked() { return !known || held; }
    int epoch() { return epoch; }
    boolean allows(int ticket) { return !blocked() && ticket == epoch; }

    // Legacy microphone packages have no status provider. A manual mivpm stop or playback meter by itself is insufficient.
    static boolean legacyHeld(String snapshot) {
        return snapshot.contains("MIC=1") && snapshot.contains("VPM=stopped")
                && (snapshot.contains("ADC=1") || snapshot.contains("LX04MicOrb"));
    }

    // A missing package is a definite false. A binder failure is inconclusive.
    synchronized boolean observe(Boolean value) {
        if (value == null) {
            if (!known) return false;
            known = false;
            ++epoch; // Invalidate every outstanding ticket. Keep the last definite held bit.
            return true;
        }
        if (known && value == held) return false;
        epoch++;
        held = value;
        known = true;
        return true;
    }
}
