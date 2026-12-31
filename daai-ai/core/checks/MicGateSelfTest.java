package com.lx04.ai;

/** JDK only, including when the SDK or the signing key is unavailable. */
public final class MicGateSelfTest {
    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    public static void main(String[] args) {
        MicGate gate = new MicGate();
        require(gate.blocked() && gate.observe(false), "unknown at startup");
        int first = gate.epoch();
        require(gate.allows(first) && gate.observe(true) && gate.blocked(), "PC takeover");
        require(!gate.observe(true) && gate.observe(null) && gate.held(), "preserve last known hold");
        require(!gate.observe(null) && !gate.observe(null) && !gate.known() && gate.blocked(), "unknown stays blocked");
        require(gate.observe(false) && !gate.allows(first) && gate.allows(gate.epoch()), "confirmed release");
        require(gate.observe(null) && gate.blocked() && gate.observe(false), "uncertain idle");
        require(!MicGate.legacyHeld("VPM=stopped\nMIC=1"), "manual VPM stop");
        require(!MicGate.legacyHeld("VPM=running\nMIC=1\nADC=1"), "meter without PC");
        require(!MicGate.legacyHeld("VPM=stopped\nADC=1"), "other recorder");
        require(MicGate.legacyHeld("VPM=stopped\nMIC=1\nADC=1"), "legacy active without overlay");
        require(MicGate.legacyHeld("VPM=stopped\nMIC=1\nWindow{LX04MicOrb}"), "legacy starting");
        System.out.println("MicGateSelfTest passed");
    }
}
