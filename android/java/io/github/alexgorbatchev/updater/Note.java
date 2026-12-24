package io.github.alexgorbatchev.updater;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** One paragraph or list item of the release notes, as plain text without line breaks. */
public final class Note {
    private static final String BULLET = "•";

    /** Whether this is a list item. Draw its bullet, which the text does not contain. */
    public final boolean item;

    public final String text;

    private Note(boolean item, String text) {
        this.item = item;
        this.text = text;
    }

    /**
     * Reads the notes of a manifest. {@code src/notes.rs} reads the same format, and the tests of
     * both share {@code tests/notes}.
     */
    static List<Note> parse(Object manifest) {
        List<Note> notes = new ArrayList<>();
        if (manifest instanceof String) {
            for (String line : ((String) manifest).split("\n")) {
                line = line.trim();
                boolean item = line.startsWith(BULLET);
                String text = item ? line.substring(BULLET.length()).trim() : line;
                if (!text.isEmpty()) notes.add(new Note(item, text));
            }
        }
        return Collections.unmodifiableList(notes);
    }

    static String join(List<Note> notes) {
        StringBuilder all = new StringBuilder();
        for (Note note : notes) all.append(all.length() == 0 ? "" : "\n").append(note);
        return all.toString();
    }

    /** The line as it is in the manifest. */
    @Override
    public String toString() {
        return item ? BULLET + " " + text : text;
    }
}
