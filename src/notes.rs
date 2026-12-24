use std::fmt;

const BULLET: char = '•';

/// One paragraph or list item of the release notes, as plain text without line
/// breaks.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Note {
    /// Text that stands on its own.
    Paragraph(String),
    /// An item of a list. Draw its bullet, which the text does not contain.
    Item(String),
}

/// What changed in a release, in order. There is always at least one note, and
/// no note is blank.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Notes(Vec<Note>);

impl Notes {
    /// Read the notes of a release manifest: a line for each note, with `•`
    /// before a list item. Returns `None` if no text is there.
    ///
    /// Apps receive notes in [`Update`](crate::Update), and need this only to
    /// make examples for tests and pictures.
    // `Note.java` reads the same format. The tests of both share `tests/notes`.
    pub fn parse(text: &str) -> Option<Self> {
        // What Java's `trim` removes.
        let trim = |text: &str| text.trim_matches(|c| c <= ' ').to_owned();
        let notes: Vec<_> = text
            .split('\n')
            .map(trim)
            .map(|line| match line.strip_prefix(BULLET) {
                Some(item) => Note::Item(trim(item)),
                None => Note::Paragraph(line),
            })
            .filter(|note| !note.text().is_empty())
            .collect();
        (!notes.is_empty()).then_some(Self(notes))
    }

    /// Each note in order.
    pub fn iter(&self) -> std::slice::Iter<'_, Note> {
        self.0.iter()
    }
}

impl Note {
    /// The words, without the bullet of an item.
    pub fn text(&self) -> &str {
        match self {
            Self::Paragraph(text) | Self::Item(text) => text,
        }
    }
}

impl<'a> IntoIterator for &'a Notes {
    type Item = &'a Note;
    type IntoIter = std::slice::Iter<'a, Note>;

    fn into_iter(self) -> Self::IntoIter {
        self.iter()
    }
}

/// The line as it is in the manifest, with `• ` before an item.
impl fmt::Display for Note {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Paragraph(text) => f.write_str(text),
            Self::Item(text) => write!(f, "{BULLET} {text}"),
        }
    }
}

/// The text as it is in the manifest, a line for each note.
impl fmt::Display for Notes {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        for (i, note) in self.iter().enumerate() {
            if i > 0 {
                f.write_str("\n")?;
            }
            note.fmt(f)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_what_the_release_script_writes() {
        let text = include_str!("../tests/notes/notes.txt");
        let notes = Notes::parse(text).unwrap();
        let all: Vec<_> = notes.into_iter().collect();
        assert_eq!(all.len(), 7);
        assert!(matches!(all[0], Note::Paragraph(_)));
        assert_eq!(all[3], &Note::Item("Reads the guide aloud".into()));
        assert_eq!(notes.to_string(), text.trim());
    }

    #[test]
    fn reads_notes_of_earlier_releases() {
        let notes = Notes::parse("\nBetter:\r\n\r\n•  Faster \n•\n  wrapped").unwrap();
        assert_eq!(notes.to_string(), "Better:\n• Faster\nwrapped");
    }

    #[test]
    fn text_that_says_nothing_is_no_notes() {
        for text in ["", " \n• \n"] {
            assert_eq!(Notes::parse(text), None);
        }
    }
}
