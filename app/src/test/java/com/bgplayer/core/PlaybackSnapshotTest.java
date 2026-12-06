package com.bgplayer.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

/**
 * Bug (2026-12-06): after the process was killed on pause, playlist and position were lost.
 * Required: the state survives as a versioned string; foreign/old versions are ignored.
 */
public class PlaybackSnapshotTest {

    private static PlaybackSnapshot sample() {
        return new PlaybackSnapshot(Arrays.asList(
                new PlaybackSnapshot.Item("content://tree/doc%3Avideo%2F1.mp4", "mille-mots-8-глаголов.mp4"),
                new PlaybackSnapshot.Item("content://x/2", "tab\there\nnew line \\ backslash"),
                new PlaybackSnapshot.Item("content://x/3", "")),
                1, 95_123L, 1_700_000_000_000L);
    }

    @Test public void roundTrip() {
        PlaybackSnapshot s = PlaybackSnapshot.decode(sample().encode());
        assertTrue("decoded snapshot must not be null", s != null);
        assertEquals(3, s.items.size());
        assertEquals("content://tree/doc%3Avideo%2F1.mp4", s.items.get(0).uri);
        assertEquals("mille-mots-8-глаголов.mp4", s.items.get(0).title);
        assertEquals("tab\there\nnew line \\ backslash", s.items.get(1).title);
        assertEquals("", s.items.get(2).title);
        assertEquals(1, s.index);
        assertEquals(95_123L, s.positionMs);
        assertEquals(1_700_000_000_000L, s.savedAtMs);
    }

    @Test public void otherVersionIsIgnored() {
        String enc = sample().encode();
        String other = enc.replaceFirst("^v" + PlaybackSnapshot.VERSION + "\n", "v" + (PlaybackSnapshot.VERSION + 1) + "\n");
        assertTrue(!other.equals(enc));
        assertEquals(null, PlaybackSnapshot.decode(other));
    }

    @Test public void garbageAndEmptyAreIgnored() {
        assertEquals(null, PlaybackSnapshot.decode(null));
        assertEquals(null, PlaybackSnapshot.decode(""));
        assertEquals(null, PlaybackSnapshot.decode("v1\nnot-a-number\n"));
        assertEquals(null, PlaybackSnapshot.decode("v1\n5\n0\n0\n")); // index outside empty list
    }
}
