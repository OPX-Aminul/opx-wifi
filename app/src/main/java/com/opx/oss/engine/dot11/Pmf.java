package com.opx.oss.engine.dot11;

/**
 * Protected Management Frames (802.11w) posture from the RSN capability bits: MFPC (bit 7)
 * = PMF capable, MFPR (bit 6) = PMF required.
 */
public enum Pmf {
    /** MFPC=0, MFPR=0: management frames unprotected. */
    DISABLED("disabled"),
    /** MFPC=1, MFPR=0: protected only for PMF-capable clients. */
    OPTIONAL("capable"),
    /** MFPC=1, MFPR=1: every client must use PMF. */
    REQUIRED("required"),
    /** MFPC=0, MFPR=1: malformed (required without capable). */
    INVALID("invalid");

    public final String label;

    Pmf(String label) {
        this.label = label;
    }

    public static Pmf fromCapabilities(boolean capable, boolean required) {
        if (required && !capable) return INVALID;
        if (required) return REQUIRED;
        if (capable) return OPTIONAL;
        return DISABLED;
    }
}
