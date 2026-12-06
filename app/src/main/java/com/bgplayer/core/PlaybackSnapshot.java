package com.bgplayer.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What is needed to continue playback after the process was killed:
 * playlist (uri + title), current index and position.
 *
 * Text format (versioned; a different version is ignored, never misread):
 *   v1
 *   index
 *   positionMs
 *   savedAtMs
 *   uri \t title      (one line per item, \ \t \n escaped)
 */
public final class PlaybackSnapshot {

    private static final String TAG = "Snapshot";

    /** Bump when the format or meaning changes: old snapshots are then ignored. */
    public static final int VERSION = 1;

    public static final class Item {
        public final String uri;
        public final String title;

        public Item(String uri, String title) {
            this.uri = uri;
            this.title = title == null ? "" : title;
        }
    }

    public final List<Item> items;
    public final int index;
    public final long positionMs;
    public final long savedAtMs;

    public PlaybackSnapshot(List<Item> items, int index, long positionMs, long savedAtMs) {
        this.items = Collections.unmodifiableList(new ArrayList<>(items));
        this.index = index;
        this.positionMs = positionMs;
        this.savedAtMs = savedAtMs;
    }

    public String encode() {
        StringBuilder sb = new StringBuilder();
        sb.append('v').append(VERSION).append('\n')
          .append(index).append('\n')
          .append(positionMs).append('\n')
          .append(savedAtMs).append('\n');
        for (Item it : items) {
            sb.append(escape(it.uri)).append('\t').append(escape(it.title)).append('\n');
        }
        return sb.toString();
    }

    /** @return null if empty, broken or written by another version. */
    public static PlaybackSnapshot decode(String s) {
        if (s == null || s.isEmpty()) return null;
        String[] lines = s.split("\n", -1);
        if (lines.length < 4 || !lines[0].equals("v" + VERSION)) {
            BgLog.w(TAG, "ignored: version '" + (lines.length > 0 ? lines[0] : "") + "', expected v" + VERSION);
            return null;
        }
        try {
            int index = Integer.parseInt(lines[1]);
            long pos = Long.parseLong(lines[2]);
            long saved = Long.parseLong(lines[3]);
            List<Item> items = new ArrayList<>();
            for (int i = 4; i < lines.length; i++) {
                if (lines[i].isEmpty()) continue;
                int tab = lines[i].indexOf('\t');
                if (tab < 0) {
                    BgLog.w(TAG, "ignored: broken item line " + i);
                    return null;
                }
                items.add(new Item(unescape(lines[i].substring(0, tab)), unescape(lines[i].substring(tab + 1))));
            }
            if (items.isEmpty() || index < 0 || index >= items.size() || pos < 0) {
                BgLog.w(TAG, "ignored: items=" + items.size() + " index=" + index + " pos=" + pos);
                return null;
            }
            return new PlaybackSnapshot(items, index, pos, saved);
        } catch (NumberFormatException e) {
            BgLog.w(TAG, "ignored: broken numbers", e);
            return null;
        }
    }

    @Override public String toString() {
        return "Snapshot(items=" + items.size() + " index=" + index + " pos=" + positionMs + "ms)";
    }

    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (c == '\\') sb.append("\\\\");
            else if (c == '\t') sb.append("\\t");
            else if (c == '\n') sb.append("\\n");
            else sb.append(c);
        }
        return sb.toString();
    }

    static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                sb.append(n == 't' ? '\t' : n == 'n' ? '\n' : n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
