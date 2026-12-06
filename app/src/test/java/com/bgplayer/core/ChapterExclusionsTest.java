package com.bgplayer.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.bgplayer.core.ChapterNavigator.Action;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** "Исключение глав": every "next chapter" press in a chapter remembers it; excluded chapters are skipped. */
public class ChapterExclusionsTest {

    private static final List<Chapter> CH = Arrays.asList(
            new Chapter(0, "a"), new Chapter(60_000, "b"), new Chapter(120_000, "c"), new Chapter(180_000, "d"));

    private static Set<Long> set(long... v) {
        Set<Long> s = new HashSet<>();
        for (long x : v) s.add(x);
        return s;
    }

    // ---------------------------------------------------------------- storage

    @Test public void newFileHasModeOffAndNothingExcluded() {
        ChapterExclusions e = ChapterExclusions.empty();
        assertFalse(e.isEnabled());
        assertTrue(e.excludedStarts().isEmpty());
    }

    @Test public void recordSkipRemembersCurrentChapter() {
        ChapterExclusions e = ChapterExclusions.empty();
        e.setEnabled(true);
        assertTrue(e.recordSkip(CH, 1));
        assertEquals(set(60_000), e.excludedStarts());
        assertFalse("second time is not a change", e.recordSkip(CH, 1));
    }

    @Test public void areaBeforeFirstChapterIsNotRecorded() {
        ChapterExclusions e = ChapterExclusions.empty();
        e.setEnabled(true);
        assertFalse(e.recordSkip(CH, -1));
    }

    @Test public void lastRemainingChapterIsNeverExcluded() {
        ChapterExclusions e = ChapterExclusions.empty();
        e.setEnabled(true);
        e.recordSkip(CH, 0);
        e.recordSkip(CH, 1);
        e.recordSkip(CH, 2);
        assertFalse(e.recordSkip(CH, 3));
        assertEquals(3, e.countIn(CH));
    }

    @Test public void survivesEncodeDecode() {
        ChapterExclusions e = ChapterExclusions.empty();
        e.setEnabled(true);
        e.recordSkip(CH, 1);
        e.recordSkip(CH, 3);
        ChapterExclusions d = ChapterExclusions.decode(e.encode());
        assertTrue(d != null);
        assertTrue(d.isEnabled());
        assertEquals(set(60_000, 180_000), d.excludedStarts());
        // Mode off, list kept
        e.setEnabled(false);
        d = ChapterExclusions.decode(e.encode());
        assertFalse(d.isEnabled());
        assertEquals(2, d.countIn(CH));
    }

    @Test public void otherVersionOrGarbageIgnored() {
        String enc = ChapterExclusions.empty().encode();
        assertEquals(null, ChapterExclusions.decode(enc.replaceFirst("^v" + ChapterExclusions.VERSION, "v99")));
        assertEquals(null, ChapterExclusions.decode("v1;x;y"));
        assertEquals(null, ChapterExclusions.decode(null));
    }

    @Test public void unexcludeAndClear() {
        ChapterExclusions e = ChapterExclusions.empty();
        e.setEnabled(true);
        e.recordSkip(CH, 1);
        e.recordSkip(CH, 2);
        assertTrue(e.unexclude(60_000));
        assertEquals(set(120_000), e.excludedStarts());
        assertEquals(1, e.clear());
        assertTrue(e.excludedStarts().isEmpty());
        assertTrue("clear keeps the mode", e.isEnabled());
    }

    // ---------------------------------------------------------------- navigation

    @Test public void nextJumpsOverExcluded() {
        assertEquals(Action.seek(120_000), ChapterNavigator.next(CH, 10_000, true, set(60_000)));
    }

    @Test public void nextWhenOnlyExcludedRemainGoesToNextFile() {
        assertEquals(Action.nextItem(), ChapterNavigator.next(CH, 130_000, true, set(180_000)));
    }

    @Test public void nextWhenOnlyExcludedRemainAndNoNextFileRestartsAtFirstAllowed() {
        assertEquals(Action.seek(60_000), ChapterNavigator.next(CH, 130_000, false, set(0, 180_000)));
    }

    @Test public void previousJumpsOverExcluded() {
        assertEquals(Action.seek(0), ChapterNavigator.previous(CH, 121_000, true, set(60_000)));
    }

    @Test public void previousWhenAllEarlierExcludedGoesToPreviousFile() {
        assertEquals(Action.previousItem(), ChapterNavigator.previous(CH, 121_000, true, set(0, 60_000)));
    }

    @Test public void withoutExclusionsBehaviourUnchanged() {
        Set<Long> none = Collections.emptySet();
        assertEquals(ChapterNavigator.next(CH, 10_000, true), ChapterNavigator.next(CH, 10_000, true, none));
        assertEquals(ChapterNavigator.previous(CH, 70_000, true), ChapterNavigator.previous(CH, 70_000, true, none));
    }

    // ---------------------------------------------------------------- automatic skip during playback

    @Test public void autoSkipLeavesAllowedChapterAlone() {
        assertEquals(null, ChapterNavigator.autoSkip(CH, 30_000, set(60_000), false, true));
    }

    @Test public void autoSkipJumpsOutOfExcludedChapter() {
        assertEquals(Action.seek(180_000), ChapterNavigator.autoSkip(CH, 60_200, set(60_000, 120_000), false, true));
    }

    @Test public void autoSkipAtFileStart() {
        assertEquals(Action.seek(60_000), ChapterNavigator.autoSkip(CH, 0, set(0), false, false));
    }

    @Test public void autoSkipExcludedTailWithLoopGoesToFirstAllowed() {
        assertEquals(Action.seek(60_000), ChapterNavigator.autoSkip(CH, 180_100, set(0, 180_000), true, true));
    }

    @Test public void autoSkipExcludedTailWithoutLoopGoesToNextFile() {
        assertEquals(Action.nextItem(), ChapterNavigator.autoSkip(CH, 180_100, set(180_000), false, true));
    }

    @Test public void autoSkipExcludedTailWithoutLoopAndFilesEnds() {
        assertEquals(Action.end(), ChapterNavigator.autoSkip(CH, 180_100, set(180_000), false, false));
    }

    @Test public void autoSkipDoesNothingIfEverythingExcluded() {
        assertEquals(null, ChapterNavigator.autoSkip(CH, 60_100, set(0, 60_000, 120_000, 180_000), true, true));
    }
}
