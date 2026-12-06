package com.bgplayer.core;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Decides what "next chapter" / "previous chapter" mean at a given position,
 * optionally skipping excluded chapters (identified by start time).
 *
 * Next:
 *   - there is a non-excluded chapter after the current position -> seek to it
 *   - otherwise (last allowed chapter, or no chapters) -> next file if there is one
 *   - otherwise -> back to the first allowed chapter (start of the video)
 * Previous:
 *   - more than RESTART_THRESHOLD_MS into the current (allowed) chapter -> its start
 *   - otherwise the closest earlier non-excluded chapter
 *   - none -> previous file if there is one, otherwise the first allowed chapter
 * Auto skip (during playback):
 *   - position inside an excluded chapter -> next allowed chapter; none after it ->
 *     loop: first allowed chapter; no loop: next file, or end of playback
 */
public final class ChapterNavigator {

    private static final String TAG = "ChapterNav";

    public static final long RESTART_THRESHOLD_MS = 3000;
    /** A chapter starting within this distance after the position counts as "current" (just seeked there). */
    public static final long TOLERANCE_MS = 500;

    public enum Kind { SEEK, NEXT_ITEM, PREVIOUS_ITEM, END }

    public static final class Action {
        public final Kind kind;
        public final long positionMs;

        private Action(Kind kind, long positionMs) {
            this.kind = kind;
            this.positionMs = positionMs;
        }

        public static Action seek(long ms) { return new Action(Kind.SEEK, ms); }
        public static Action nextItem() { return new Action(Kind.NEXT_ITEM, 0); }
        public static Action previousItem() { return new Action(Kind.PREVIOUS_ITEM, 0); }
        public static Action end() { return new Action(Kind.END, 0); }

        @Override public String toString() {
            return kind == Kind.SEEK ? "SEEK(" + positionMs + "ms)" : kind.name();
        }

        @Override public boolean equals(Object o) {
            return o instanceof Action && ((Action) o).kind == kind && ((Action) o).positionMs == positionMs;
        }

        @Override public int hashCode() { return kind.hashCode() * 31 + (int) positionMs; }
    }

    private ChapterNavigator() {}

    public static Action next(List<Chapter> chapters, long positionMs, boolean hasNextItem) {
        return next(chapters, positionMs, hasNextItem, Collections.<Long>emptySet());
    }

    public static Action previous(List<Chapter> chapters, long positionMs, boolean hasPreviousItem) {
        return previous(chapters, positionMs, hasPreviousItem, Collections.<Long>emptySet());
    }

    public static Action next(List<Chapter> chapters, long positionMs, boolean hasNextItem, Set<Long> excluded) {
        Action a = null;
        for (Chapter c : chapters) {
            if (c.startMs > positionMs + TOLERANCE_MS && !excluded.contains(c.startMs)) {
                a = Action.seek(c.startMs);
                break;
            }
        }
        if (a == null) a = hasNextItem ? Action.nextItem() : Action.seek(firstAllowedStart(chapters, excluded));
        BgLog.d(TAG, "next: pos=" + positionMs + " chapters=" + chapters.size() + " excluded=" + excluded.size()
                + " hasNext=" + hasNextItem + " -> " + a);
        return a;
    }

    public static Action previous(List<Chapter> chapters, long positionMs, boolean hasPreviousItem, Set<Long> excluded) {
        Action a = null;
        int idx = Chapter.indexAt(chapters, positionMs + TOLERANCE_MS);
        long curStart = idx >= 0 ? chapters.get(idx).startMs : 0;
        boolean curAllowed = idx < 0 || !excluded.contains(curStart);
        if (curAllowed && positionMs - curStart > RESTART_THRESHOLD_MS) {
            a = Action.seek(curStart);
        } else {
            for (int i = idx - 1; i >= 0; i--) {
                if (!excluded.contains(chapters.get(i).startMs)) {
                    a = Action.seek(chapters.get(i).startMs);
                    break;
                }
            }
            if (a == null && idx == 0 && curStart > 0 && positionMs > TOLERANCE_MS) {
                // Area before the first chapter counts as a chapter starting at 0.
                a = Action.seek(0);
            }
            if (a == null) a = hasPreviousItem ? Action.previousItem() : Action.seek(firstAllowedStart(chapters, excluded));
        }
        BgLog.d(TAG, "previous: pos=" + positionMs + " chapters=" + chapters.size() + " idx=" + idx
                + " excluded=" + excluded.size() + " hasPrev=" + hasPreviousItem + " -> " + a);
        return a;
    }

    /** @return what to do if the position is inside an excluded chapter, or null to keep playing. */
    public static Action autoSkip(List<Chapter> chapters, long positionMs, Set<Long> excluded,
                                  boolean loop, boolean hasNextItem) {
        if (excluded.isEmpty()) return null;
        int idx = Chapter.indexAt(chapters, positionMs);
        if (idx < 0 || !excluded.contains(chapters.get(idx).startMs)) return null;
        int allowed = 0;
        for (Chapter c : chapters) if (!excluded.contains(c.startMs)) allowed++;
        if (allowed == 0) {
            BgLog.w(TAG, "autoSkip: every chapter is excluded, playing normally");
            return null;
        }
        Action a = null;
        for (int i = idx + 1; i < chapters.size(); i++) {
            if (!excluded.contains(chapters.get(i).startMs)) {
                a = Action.seek(chapters.get(i).startMs);
                break;
            }
        }
        if (a == null) {
            if (loop) a = Action.seek(firstAllowedStart(chapters, excluded));
            else if (hasNextItem) a = Action.nextItem();
            else a = Action.end();
        }
        BgLog.i(TAG, "autoSkip: in excluded chapter #" + idx + " '" + chapters.get(idx).title + "' pos=" + positionMs
                + " loop=" + loop + " hasNext=" + hasNextItem + " -> " + a);
        return a;
    }

    /** Start of the first non-excluded chapter; 0 when there are no chapters or none is allowed. */
    static long firstAllowedStart(List<Chapter> chapters, Set<Long> excluded) {
        for (Chapter c : chapters) if (!excluded.contains(c.startMs)) return c.startMs;
        return 0;
    }
}
