package com.bgplayer.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.bgplayer.core.RestorePolicy.StartPoint;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * Bug 2026-12-25: after the player was killed it must ALWAYS reopen the last file at the last position,
 * whatever way it was closed. Found in code:
 *  - reopening from "recents" after a kill re-delivered the old "open with" intent -> file started from 0;
 *  - choosing the same file/folder again started from 0 instead of the saved position.
 */
public class RestorePolicyTest {

    private static final String A = "content://tree/doc/A.mp4";
    private static final String B = "content://tree/doc/B.mp4";
    private static final String C = "content://tree/doc/C.mp4";

    private static PlaybackSnapshot lastWas(String uri, long pos) {
        return new PlaybackSnapshot(Collections.singletonList(new PlaybackSnapshot.Item(uri, "t")), 0, pos, 0);
    }

    // ---------------------------------------------------------------- old intents must not override the restore

    @Test public void freshOpenWithIsExecuted() {
        assertTrue(RestorePolicy.isFreshOpenRequest(true, true, false, false));
    }

    @Test public void openWithReplayedAfterKillIsIgnored() {
        assertFalse("activity recreated after process death: old intent",
                RestorePolicy.isFreshOpenRequest(true, true, true, false));
        assertFalse("launched from recents: old intent",
                RestorePolicy.isFreshOpenRequest(true, true, false, true));
    }

    @Test public void launcherStartIsNotAnOpenRequest() {
        assertFalse(RestorePolicy.isFreshOpenRequest(false, false, false, false));
        assertFalse(RestorePolicy.isFreshOpenRequest(true, false, false, false));
    }

    // ---------------------------------------------------------------- choosing the same file/folder again

    @Test public void sameSingleFileResumesAtSavedPosition() {
        assertEquals(new StartPoint(0, 95_000), RestorePolicy.startFor(Collections.singletonList(A), 0, lastWas(A, 95_000)));
    }

    @Test public void sameFolderResumesLastFileAtSavedPosition() {
        List<String> folder = Arrays.asList(A, B, C);
        assertEquals(new StartPoint(1, 42_000), RestorePolicy.startFor(folder, 0, lastWas(B, 42_000)));
    }

    @Test public void otherFileStartsFromBeginning() {
        assertEquals(new StartPoint(0, 0), RestorePolicy.startFor(Collections.singletonList(C), 0, lastWas(A, 95_000)));
    }

    @Test public void nothingSavedStartsWhereRequested() {
        assertEquals(new StartPoint(2, 0), RestorePolicy.startFor(Arrays.asList(A, B, C), 2, null));
    }
}
