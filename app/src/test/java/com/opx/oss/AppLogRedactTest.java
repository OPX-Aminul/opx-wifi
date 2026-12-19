package com.opx.oss;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class AppLogRedactTest {

    @Test
    public void redactsJsonStringSecrets() {
        String out = AppLog.redact("{\"cmd\":\"attack\",\"psk\":\"hunter2\"}");
        assertFalse(out.contains("hunter2"));
        assertEquals("{\"cmd\":\"attack\",\"psk\":\"***\"}", out);
    }

    @Test
    public void redactsJsonNumericPin() {
        String out = AppLog.redact("{\"pin\":12345670}");
        assertFalse(out.contains("12345670"));
        assertEquals("{\"pin\":***}", out);
    }

    @Test
    public void redactsFlatSecrets() {
        String out = AppLog.redact("portal password=hunter2 pin: 12345670 done");
        assertFalse(out.contains("hunter2"));
        assertFalse(out.contains("12345670"));
    }

    @Test
    public void leavesOrdinaryTextAlone() {
        assertEquals("engine started, USB adapter attached",
                AppLog.redact("engine started, USB adapter attached"));
        assertEquals("", AppLog.redact(null));
    }
}
