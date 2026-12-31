package dev.profiler.data;

import dev.profiler.core.Models;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** Your own note on an account (notes.json: uuid to text). Kept apart from the profiles so a re-import can't lose one. */
public final class Notes {
    public static final int MAX_LENGTH = 120;
    private final Map<String, String> notes = new TreeMap<>();
    transient boolean dirty;

    Notes(Path file) {
        try {
            if (!Files.isRegularFile(file)) return;
            String[][] ns = Models.GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), String[][].class);
            if (ns != null) for (String[] n : ns) if (n != null && n.length == 2 && n[0] != null && n[1] != null) notes.put(n[0], n[1]);
        } catch (Exception e) {
            dev.profiler.PlayerProfilerMod.LOG.warn("[Player Profiler] notes.json unreadable, starting empty: {}", e.toString());
        }
    }

    /** The note on this account, or null. */
    public synchronized String of(String uuid) { return notes.get(uuid); }

    /** Sets the note; blank removes it. */
    public synchronized void set(String uuid, String text) {
        String t = text == null ? "" : text.strip();
        if (t.length() > MAX_LENGTH) t = t.substring(0, MAX_LENGTH);
        String old = t.isEmpty() ? notes.remove(uuid) : notes.put(uuid, t);
        if (!t.equals(old == null ? "" : old)) dirty = true;
    }

    synchronized String json() {
        dirty = false;
        return Models.GSON.toJson(notes.entrySet().stream().map(e -> new String[]{e.getKey(), e.getValue()}).toList());
    }
}
