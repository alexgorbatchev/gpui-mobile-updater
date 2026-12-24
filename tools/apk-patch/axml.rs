//! Edits a compiled `AndroidManifest.xml`.
//!
//! The file is a list of chunks: a pool of strings, a map from the first of
//! those strings to Android's attribute numbers, then the elements in order.
//! Each chunk starts with its type, the size of its header and its own size.
use super::Result;

const STRINGS: u16 = 0x0001;
const ATTRIBUTE_MAP: u16 = 0x0180;
const ELEMENT: u16 = 0x0102;
const POOL_HEADER: usize = 28;
const UTF8: u32 = 1 << 8;
const SORTED: u32 = 1;
const NOTHING: u32 = u32::MAX;
/// A value of 8 bytes whose type is a boolean.
const BOOLEAN: u32 = 0x1200_0008;
const EXTRACT_NATIVE_LIBS: u32 = 0x0101_04ea;
const ANDROID: &str = "http://schemas.android.com/apk/res/android";

/// Set `android:extractNativeLibs="false"`, without which Android refuses to run
/// libraries from the APK and unpacks a second copy of them.
pub fn keep_libraries_packed(manifest: &[u8]) -> Result<Vec<u8>> {
    edit(manifest).ok_or_else(|| "cannot edit this form of AndroidManifest.xml".into())
}

fn half(bytes: &[u8], at: usize) -> Option<u16> {
    Some(u16::from_le_bytes(bytes.get(at..at + 2)?.try_into().ok()?))
}

fn word(bytes: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(bytes.get(at..at + 4)?.try_into().ok()?))
}

fn put(bytes: &mut [u8], at: usize, value: u32) -> Option<()> {
    bytes
        .get_mut(at..at + 4)?
        .copy_from_slice(&value.to_le_bytes());
    Some(())
}

fn size(bytes: &[u8]) -> Option<u32> {
    bytes.len().try_into().ok()
}

fn chunks(manifest: &[u8]) -> Option<Vec<Vec<u8>>> {
    let mut chunks = Vec::new();
    let mut rest = manifest.get(8..word(manifest, 4)? as usize)?;
    while !rest.is_empty() {
        let size = word(rest, 4)? as usize;
        if size < 8 {
            return None;
        }
        chunks.push(rest.get(..size)?.to_vec());
        rest = &rest[size..];
    }
    Some(chunks)
}

fn strings(pool: &[u8]) -> Option<Vec<String>> {
    // aapt2 writes manifests in UTF-16 and without styles.
    if word(pool, 12)? != 0 || word(pool, 16)? & UTF8 != 0 {
        return None;
    }
    let start = word(pool, 20)? as usize;
    (0..word(pool, 8)? as usize)
        .map(|i| {
            let at = start + word(pool, POOL_HEADER + 4 * i)? as usize;
            let length = half(pool, at)? as usize;
            let units = (0..length).map(|k| half(pool, at + 2 + 2 * k));
            Some(String::from_utf16_lossy(
                &units.collect::<Option<Vec<_>>>()?,
            ))
        })
        .collect()
}

fn add_string(pool: &mut Vec<u8>, text: &str) -> Option<()> {
    let count = word(pool, 8)?;
    let start = word(pool, 20)?;
    let offset = size(pool)? - start;
    pool.extend((text.len() as u16).to_le_bytes());
    pool.extend(text.encode_utf16().chain([0]).flat_map(u16::to_le_bytes));
    pool.resize(pool.len().next_multiple_of(4), 0);
    let end_of_offsets = POOL_HEADER + 4 * count as usize;
    pool.splice(end_of_offsets..end_of_offsets, offset.to_le_bytes());
    let flags = word(pool, 16)?;
    put(pool, 8, count + 1)?;
    put(pool, 16, flags & !SORTED)?;
    put(pool, 20, start + 4)?;
    let size = size(pool)?;
    put(pool, 4, size)
}

fn edit(manifest: &[u8]) -> Option<Vec<u8>> {
    let mut chunks = chunks(manifest)?;
    let find = |kind| chunks.iter().position(|chunk| half(chunk, 0) == Some(kind));
    let (pool, map) = (find(STRINGS)?, find(ATTRIBUTE_MAP)?);
    let strings = strings(&chunks[pool])?;
    let named = |text: &str| Some(strings.iter().position(|s| s == text)? as u32);
    let (application, android) = (named("application")?, named(ANDROID)?);
    let mut numbers: Vec<u32> = (8..chunks[map].len())
        .step_by(4)
        .map(|at| word(&chunks[map], at))
        .collect::<Option<_>>()?;
    let element = chunks.iter().position(|chunk| {
        half(chunk, 0) == Some(ELEMENT) && word(chunk, 20) == Some(application)
    })?;
    let first = 16 + half(&chunks[element], 24)? as usize;
    let count = half(&chunks[element], 28)?;
    if half(&chunks[element], 26)? != 20 {
        return None;
    }
    let number = |i: usize| -> Option<u32> {
        let name = word(&chunks[element], first + 20 * i + 4)? as usize;
        Some(numbers.get(name).copied().unwrap_or(0))
    };
    let attributes = (0..count.into()).map(number).collect::<Option<Vec<_>>>()?;

    if let Some(i) = attributes.iter().position(|n| *n == EXTRACT_NATIVE_LIBS) {
        let at = first + 20 * i;
        put(&mut chunks[element], at + 8, NOTHING)?;
        put(&mut chunks[element], at + 12, BOOLEAN)?;
        put(&mut chunks[element], at + 16, 0)?;
    } else {
        // Android looks attributes up in ascending order and expects them sorted.
        let position = attributes
            .iter()
            .position(|n| *n == 0 || *n > EXTRACT_NATIVE_LIBS)
            .unwrap_or(attributes.len());
        // The map covers the first strings only. Pad it up to the new last one.
        let name = strings.len();
        numbers.resize(name, 0);
        numbers.push(EXTRACT_NATIVE_LIBS);
        chunks[map].truncate(8);
        chunks[map].extend(numbers.iter().flat_map(|n| n.to_le_bytes()));
        let length = size(&chunks[map])?;
        put(&mut chunks[map], 4, length)?;
        add_string(&mut chunks[pool], "extractNativeLibs")?;

        let attribute = [android, name as u32, NOTHING, BOOLEAN, 0];
        let at = first + 20 * position;
        chunks[element].splice(at..at, attribute.iter().flat_map(|n| n.to_le_bytes()));
        chunks[element][28..30].copy_from_slice(&(count + 1).to_le_bytes());
        // The positions of an id, class and style attribute, counted from 1.
        for index in [30, 32, 34] {
            let place = half(&chunks[element], index)?;
            if usize::from(place) > position {
                chunks[element][index..index + 2].copy_from_slice(&(place + 1).to_le_bytes());
            }
        }
        let length = size(&chunks[element])?;
        put(&mut chunks[element], 4, length)?;
    }

    let mut edited = manifest[..8].to_vec();
    edited.extend(chunks.concat());
    let length = size(&edited)?;
    put(&mut edited, 4, length)?;
    Some(edited)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Written by aapt2, without the attribute.
    const MANIFEST: &[u8] = include_bytes!("../../tests/patch/manifest.bin");
    /// The same source with the attribute set to false.
    const PACKED: &[u8] = include_bytes!("../../tests/patch/manifest-packed.bin");

    /// The name, number, type and value.
    type Attribute = (String, u32, u32, u32);

    /// Every element with its attributes.
    fn read(manifest: &[u8]) -> Vec<(String, Vec<Attribute>)> {
        let chunks = chunks(manifest).unwrap();
        let strings = strings(&chunks[0]).unwrap();
        chunks
            .iter()
            .filter(|chunk| half(chunk, 0) == Some(ELEMENT))
            .map(|chunk| {
                let text = |at| strings[word(chunk, at).unwrap() as usize].clone();
                let attributes = (0..half(chunk, 28).unwrap() as usize).map(|i| {
                    let at = 36 + 20 * i;
                    let name = word(chunk, at + 4).unwrap() as usize;
                    let number =
                        word(&chunks[1], 8 + 4 * name).filter(|_| 8 + 4 * name < chunks[1].len());
                    let kind = word(chunk, at + 12).unwrap();
                    let value = word(chunk, at + 16).unwrap();
                    // Positions of strings may differ between two files.
                    let value = if kind >> 24 == 3 { 0 } else { value };
                    (text(at + 4), number.unwrap_or(0), kind, value)
                });
                (text(20), attributes.collect())
            })
            .collect()
    }

    #[test]
    fn adds_the_attribute_where_aapt2_puts_it() {
        assert_ne!(read(MANIFEST), read(PACKED));
        assert_eq!(
            read(&keep_libraries_packed(MANIFEST).unwrap()),
            read(PACKED)
        );
    }

    #[test]
    fn changes_the_attribute_if_it_is_there() {
        assert_eq!(keep_libraries_packed(PACKED).unwrap(), PACKED);
        let mut unpacked = PACKED.to_vec();
        let attribute = [BOOLEAN.to_le_bytes(), [0; 4]].concat();
        let at = PACKED
            .windows(8)
            .position(|bytes| bytes == attribute)
            .unwrap();
        unpacked[at + 4..at + 8].fill(0xff);
        assert_ne!(read(&unpacked), read(PACKED));
        assert_eq!(keep_libraries_packed(&unpacked).unwrap(), PACKED);
    }

    #[test]
    fn refuses_what_it_cannot_read() {
        for end in (0..MANIFEST.len()).step_by(7) {
            assert!(keep_libraries_packed(&MANIFEST[..end]).is_err());
        }
        assert!(keep_libraries_packed(b"<manifest xmlns:android=...").is_err());
        let mut utf8 = MANIFEST.to_vec();
        utf8[8 + 17] |= 1;
        assert!(keep_libraries_packed(&utf8).is_err());
    }
}
