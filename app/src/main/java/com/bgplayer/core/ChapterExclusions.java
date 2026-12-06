package com.bgplayer.core;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * "Исключение глав" for one file: an on/off switch and the set of excluded chapters
 * (identified by their start time, which is stable for a given file).
 *
 * Stored as text, versioned: "v1;<enabled 0|1>;<start1>,<start2>,..."
 * A different version is ignored (treated as "nothing stored").
 */
public final class ChapterExclusions {

    private static final String TAG = "Exclusions";

    /** Bump when the stored format or meaning changes: older entries are then ignored. */
    public static final int VERSION = 1;

    private boolean enabled;
    private final TreeSet<Long> excluded = new TreeSet<>();

    private ChapterExclusions() {}

    public static ChapterExclusions empty() {
        return new ChapterExclusions();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean on) {
        enabled = on;
    }

    public Set<Long> excludedStarts() {
        return Collections.unmodifiableSet(excluded);
    }

    /** Excluded starts to use for navigation: empty while the mode is off. */
    public Set<Long> activeExcludedStarts() {
        return enabled ? excludedStarts() : Collections.<Long>emptySet();
    }

    public boolean isExcluded(Chapter c) {
        return excluded.contains(c.startMs);
    }

    /** Number of excluded chapters among the given ones. */
    public int countIn(List<Chapter> chapters) {
        int n = 0;
        for (Chapter c : chapters) if (excluded.contains(c.startMs)) n++;
        return n;
    }

    /**
     * Remembers that chapter #index was skipped.
     * Not recorded: index outside the list, already excluded, or it would exclude every chapter.
     * @return true if the set changed
     */
    public boolean recordSkip(List<Chapter> chapters, int index) {
        if (index < 0 || index >= chapters.size()) return false;
        Chapter c = chapters.get(index);
        if (excluded.contains(c.startMs)) return false;
        if (countIn(chapters) >= chapters.size() - 1) {
            BgLog.i(TAG, "not excluding '" + c.title + "': it is the last chapter left");
            return false;
        }
        excluded.add(c.startMs);
        BgLog.i(TAG, "excluded chapter #" + index + " '" + c.title + "' at " + c.startMs + "ms");
        return true;
    }

    public boolean unexclude(long startMs) {
        boolean r = excluded.remove(startMs);
        if (r) BgLog.i(TAG, "un-excluded chapter at " + startMs + "ms");
        return r;
    }

    /** @return how many were removed. The on/off switch is kept. */
    public int clear() {
        int n = excluded.size();
        excluded.clear();
        BgLog.i(TAG, "cleared " + n + " exclusion(s)");
        return n;
    }

    public String encode() {
        StringBuilder sb = new StringBuilder();
        sb.append('v').append(VERSION).append(';').append(enabled ? '1' : '0').append(';');
        boolean first = true;
        for (Long s : excluded) {
            if (!first) sb.append(',');
            sb.append(s);
            first = false;
        }
        return sb.toString();
    }

    /** @return null if empty, broken or of another version. */
    public static ChapterExclusions decode(String s) {
        if (s == null || s.isEmpty()) return null;
        String[] p = s.split(";", -1);
        if (p.length != 3 || !p[0].equals("v" + VERSION)) {
            BgLog.w(TAG, "ignored stored exclusions of version '" + (p.length > 0 ? p[0] : "") + "'");
            return null;
        }
        if (!p[1].equals("0") && !p[1].equals("1")) return null;
        ChapterExclusions e = new ChapterExclusions();
        e.enabled = p[1].equals("1");
        if (!p[2].isEmpty()) {
            try {
                for (String x : p[2].split(",")) e.excluded.add(Long.parseLong(x));
            } catch (NumberFormatException ex) {
                BgLog.w(TAG, "ignored broken exclusions '" + s + "'");
                return null;
            }
        }
        return e;
    }

    @Override public String toString() {
        return "Exclusions(enabled=" + enabled + " " + excluded + ")";
    }
}
