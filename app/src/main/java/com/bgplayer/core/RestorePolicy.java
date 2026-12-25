package com.bgplayer.core;

import java.util.List;

/**
 * Where playback starts when the app (re)opens. Requirement: the last file and position are ALWAYS
 * reopened, however the player was closed or killed.
 *
 *  - An "open with" intent is executed only when it is a fresh request. After a process death Android
 *    re-delivers the old intent when the activity is recreated or relaunched from recents; executing it
 *    would start the file from 0 on top of the restored position.
 *  - When a new list is chosen (folder, file, "open with") and it contains the last played file,
 *    playback starts at that file and its saved position.
 */
public final class RestorePolicy {

    private static final String TAG = "Restore";

    public static final class StartPoint {
        public final int index;
        public final long positionMs;

        public StartPoint(int index, long positionMs) {
            this.index = index;
            this.positionMs = positionMs;
        }

        @Override public boolean equals(Object o) {
            return o instanceof StartPoint && ((StartPoint) o).index == index && ((StartPoint) o).positionMs == positionMs;
        }

        @Override public int hashCode() { return index * 31 + (int) positionMs; }

        @Override public String toString() { return "StartPoint(" + index + ", " + positionMs + "ms)"; }
    }

    private RestorePolicy() {}

    public static boolean isFreshOpenRequest(boolean isViewAction, boolean hasData,
                                             boolean activityRecreated, boolean launchedFromHistory) {
        boolean fresh = isViewAction && hasData && !activityRecreated && !launchedFromHistory;
        if (isViewAction && hasData && !fresh) {
            BgLog.i(TAG, "old 'open with' intent ignored (recreated=" + activityRecreated
                    + " fromRecents=" + launchedFromHistory + "): keeping restored file/position");
        }
        return fresh;
    }

    public static StartPoint startFor(List<String> uris, int requestedIndex, PlaybackSnapshot last) {
        if (last != null && last.index >= 0 && last.index < last.items.size()) {
            String lastUri = last.items.get(last.index).uri;
            int i = uris.indexOf(lastUri);
            if (i >= 0) {
                BgLog.i(TAG, "chosen list contains the last played file -> resume #" + i + " at " + last.positionMs + "ms");
                return new StartPoint(i, last.positionMs);
            }
        }
        return new StartPoint(requestedIndex, 0);
    }
}
