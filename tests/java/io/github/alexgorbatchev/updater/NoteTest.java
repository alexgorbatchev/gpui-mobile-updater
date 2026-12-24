package io.github.alexgorbatchev.updater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

class NoteTest {
    @Test
    void readsWhatTheReleaseScriptWrites() throws Exception {
        String text = Files.readString(Path.of("tests/notes/notes.txt"));
        List<Note> notes = Note.parse(text);
        assertEquals(7, notes.size());
        assertFalse(notes.get(0).item);
        assertTrue(notes.get(3).item);
        assertEquals("Reads the guide aloud", notes.get(3).text);
        assertEquals(text.trim(), Note.join(notes));
    }

    @Test
    void readsNotesOfEarlierReleases() {
        List<Note> notes = Note.parse("\nBetter:\r\n\r\n•  Faster \n•\n  wrapped");
        assertEquals("Better:\n• Faster\nwrapped", Note.join(notes));
    }

    @Test
    void offersAReleaseWithoutNotes() throws Exception {
        for (Object missing : new Object[] {null, JSONObject.NULL, "", " \n• \n", 7}) {
            String sum = "0".repeat(64);
            JSONObject apk =
                    new JSONObject()
                            .put("url", "https://example.test/app.apk")
                            .put("size", 9)
                            .put("sha256", sum);
            JSONObject manifest =
                    new JSONObject()
                            .put("schema", 1)
                            .put("versionCode", 12)
                            .put("versionName", "1.12")
                            .put("apks", new JSONObject().put("universal", apk))
                            .put("notes", missing);
            Release release = Release.parse(manifest.toString(), 11, 36, new String[0]);
            assertEquals("1.12", release.versionName);
            assertTrue(release.notes.isEmpty());
        }
    }
}
