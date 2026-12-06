package com.bgplayer.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/**
 * Bug (2026-12-06): with the screen off, after pausing in background the player could not be
 * resumed a minute later — the service left the foreground right on pause and Android froze/killed it.
 * Required: stay in foreground for 15 minutes after pause, then let go.
 */
public class ForegroundPolicyTest {

    private static final long TIMEOUT = 15 * 60_000L;

    private FakeScheduler clock;
    private List<Boolean> changes;
    private ForegroundPolicy policy;

    @Before public void setUp() {
        clock = new FakeScheduler();
        changes = new ArrayList<>();
        policy = new ForegroundPolicy(clock, (keep, reason) -> changes.add(keep), TIMEOUT);
    }

    @Test public void staysForegroundRightAfterPause() {
        policy.update(true, true);
        policy.update(false, true);
        assertTrue("must stay in foreground right after pause", policy.keepForeground());
        clock.advance(60_000); // the minute after which resume used to fail
        assertTrue("must still be in foreground a minute after pause", policy.keepForeground());
    }

    @Test public void releasesForegroundAfter15MinutesOfPause() {
        policy.update(true, true);
        policy.update(false, true);
        clock.advance(TIMEOUT - 1000);
        assertTrue(policy.keepForeground());
        clock.advance(2000);
        assertFalse(policy.keepForeground());
        assertEquals(Boolean.FALSE, changes.get(changes.size() - 1));
    }

    @Test public void repeatedPausedUpdatesDoNotRestartTimeout() {
        policy.update(true, true);
        policy.update(false, true);
        clock.advance(10 * 60_000);
        policy.update(false, true); // e.g. buffering/state change while still paused
        clock.advance(6 * 60_000);
        assertFalse(policy.keepForeground());
    }

    @Test public void resumingCancelsTimeout() {
        policy.update(true, true);
        policy.update(false, true);
        clock.advance(10 * 60_000);
        policy.update(true, true);
        clock.advance(TIMEOUT * 2);
        assertTrue(policy.keepForeground());
    }

    @Test public void pauseAfterResumeGetsFullTimeoutAgain() {
        policy.update(true, true);
        policy.update(false, true);
        clock.advance(14 * 60_000);
        policy.update(true, true);
        policy.update(false, true);
        clock.advance(14 * 60_000);
        assertTrue(policy.keepForeground());
    }

    @Test public void restoredPausedStateGetsTimeoutToo() {
        // After restart the player is restored paused: headset must work for 15 minutes.
        policy.update(false, true);
        assertTrue(policy.keepForeground());
        clock.advance(TIMEOUT + 1000);
        assertFalse(policy.keepForeground());
    }

    @Test public void noMediaNoForeground() {
        policy.update(true, true);
        policy.update(false, false);
        assertFalse(policy.keepForeground());
    }
}
