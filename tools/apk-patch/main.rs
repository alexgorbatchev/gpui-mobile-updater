//! Makes the patches that installed apps download instead of a whole APK, and
//! encrypts what they download.
//! `scripts/manifest.sh` and `scripts/stored.sh` run it.
//!
//! A patch is a bsdiff stream compressed with zlib. It turns a *base*, which the
//! phone makes from its installed APK, into the next APK. `Patch.java` is the
//! other half and has to build the same base.
use std::{error::Error, fs, io::Read, process::ExitCode};
use zip::{CompressionMethod, ZipArchive, ZipWriter, write::SimpleFileOptions};

mod axml;
mod encryption;

type Result<T> = std::result::Result<T, Box<dyn Error>>;

const USAGE: &str = "Usage:
  apk-patch store APK COPY               copy an APK without compression, unsigned
  apk-patch same APK COPY                fail unless both hold the same release
  apk-patch diff BASE OLD NEW PATCH      make a patch; BASE is contents or apk
  apk-patch encrypt KEY VERSION FILE OUT encrypt an APK or a patch for a version code";

/// What a patch applies to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Base {
    /// The unpacked entries, which are the same however the APK stores them.
    Contents,
    /// The APK itself, followed by its compressed entries, unpacked.
    Apk,
}

struct Entry {
    name: String,
    stored: bool,
    data: Vec<u8>,
}

fn entries(apk: &[u8]) -> Result<Vec<Entry>> {
    let mut archive = ZipArchive::new(std::io::Cursor::new(apk))?;
    (0..archive.len())
        .map(|i| {
            let mut file = archive.by_index(i)?;
            // Java reads every name as UTF-8, whatever the entry's flags say.
            let name = String::from_utf8(file.name_raw().to_vec())?;
            let stored = file.compression() == CompressionMethod::Stored;
            let mut data = Vec::new();
            file.read_to_end(&mut data)?;
            Ok(Entry { name, stored, data })
        })
        .collect()
}

fn base(apk: &[u8], kind: Base) -> Result<Vec<u8>> {
    let mut entries = entries(apk)?;
    // The order of Java's String.compareTo.
    entries.sort_by(|a, b| a.name.encode_utf16().cmp(b.name.encode_utf16()));
    let mut base = match kind {
        Base::Contents => Vec::new(),
        Base::Apk => apk.to_vec(),
    };
    for entry in entries {
        let wanted = match kind {
            // These two differ between an APK and its uncompressed copy.
            Base::Contents => {
                entry.name != "AndroidManifest.xml" && !entry.name.starts_with("META-INF/")
            }
            Base::Apk => !entry.stored,
        };
        if wanted {
            base.extend(entry.data);
        }
    }
    Ok(base)
}

fn store(apk: &[u8]) -> Result<Vec<u8>> {
    let entries = entries(apk)?;
    let native = entries.iter().any(|entry| entry.name.starts_with("lib/"));
    let mut copy = ZipWriter::new(std::io::Cursor::new(Vec::new()));
    for mut entry in entries {
        if native && entry.name == "AndroidManifest.xml" {
            entry.data = axml::keep_libraries_packed(&entry.data)?;
        }
        // Android maps libraries straight from the APK, in pages of up to 16 KB.
        let library = entry.name.starts_with("lib/") && entry.name.ends_with(".so");
        let options = SimpleFileOptions::default()
            .compression_method(CompressionMethod::Stored)
            .with_alignment(if library { 16384 } else { 4 });
        copy.start_file(entry.name, options)?;
        std::io::Write::write_all(&mut copy, &entry.data)?;
    }
    Ok(copy.finish()?.into_inner())
}

fn apply(base: &[u8], patch: &[u8]) -> Result<Vec<u8>> {
    let mut new = Vec::new();
    bsdiff::patch(base, &mut flate2::read::ZlibDecoder::new(patch), &mut new)?;
    Ok(new)
}

fn diff(base: &[u8], new: &[u8]) -> Result<Vec<u8>> {
    let best = flate2::Compression::best();
    let mut patch = flate2::write::ZlibEncoder::new(Vec::new(), best);
    bsdiff::diff(base, new, &mut patch)?;
    let patch = patch.finish()?;
    if apply(base, &patch)? != new {
        return Err("the patch does not reproduce the APK".into());
    }
    Ok(patch)
}

fn run(arguments: &[&str]) -> Result<()> {
    match arguments {
        ["store", apk, copy] => fs::write(copy, store(&fs::read(apk)?)?)?,
        ["same", apk, copy] => {
            if base(&fs::read(apk)?, Base::Contents)? != base(&fs::read(copy)?, Base::Contents)? {
                return Err(format!("{copy} is not a copy of {apk}").into());
            }
        }
        ["diff", kind, old, new, patch] => {
            let kind = match *kind {
                "contents" => Base::Contents,
                "apk" => Base::Apk,
                _ => return Err(USAGE.into()),
            };
            fs::write(patch, diff(&base(&fs::read(old)?, kind)?, &fs::read(new)?)?)?;
        }
        ["encrypt", key, version, file, out] => {
            let key = fs::read(key)?;
            let sealed = encryption::encrypt(&key, version.parse()?, &fs::read(file)?)?;
            fs::write(out, sealed)?;
        }
        _ => return Err(USAGE.into()),
    }
    Ok(())
}

fn main() -> ExitCode {
    let arguments: Vec<String> = std::env::args().skip(1).collect();
    let arguments: Vec<&str> = arguments.iter().map(String::as_str).collect();
    match run(&arguments) {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("apk-patch: {error}");
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const OLD: &[u8] = include_bytes!("../../tests/patch/old.zip");
    const NEW: &[u8] = include_bytes!("../../tests/patch/new.zip");

    /// Installed apps apply patches published at any later time, so what this
    /// format means must never change. The Java tests read the same files.
    #[test]
    fn published_patches_stay_valid() {
        let contents = include_bytes!("../../tests/patch/contents.patch");
        let apk = include_bytes!("../../tests/patch/apk.patch");
        assert_eq!(
            apply(&base(OLD, Base::Contents).unwrap(), contents).unwrap(),
            NEW
        );
        assert_eq!(apply(&base(OLD, Base::Apk).unwrap(), apk).unwrap(), NEW);
    }

    #[test]
    fn a_copy_has_the_same_base_and_packed_libraries() {
        let copy = store(OLD).unwrap();
        assert_eq!(
            base(&copy, Base::Contents).unwrap(),
            base(OLD, Base::Contents).unwrap()
        );
        assert_ne!(
            base(&copy, Base::Apk).unwrap(),
            base(OLD, Base::Apk).unwrap()
        );
        let mut archive = ZipArchive::new(std::io::Cursor::new(&copy)).unwrap();
        for i in 0..archive.len() {
            let file = archive.by_index(i).unwrap();
            assert_eq!(file.compression(), CompressionMethod::Stored);
            let name = file.name().unwrap();
            let page = if name.ends_with(".so") { 16384 } else { 4 };
            assert_eq!(file.data_start().unwrap() % page, 0, "{name}");
        }
    }

    #[test]
    fn the_commands_work_on_files() {
        let folder = std::env::temp_dir().join(format!("apk-patch-{}", std::process::id()));
        fs::create_dir(&folder).unwrap();
        let path = |name: &str| folder.join(name).to_str().unwrap().to_owned();
        let (old, new, copy, patch) = (path("old"), path("new"), path("copy"), path("patch"));
        let result = std::panic::catch_unwind(|| {
            fs::write(&old, OLD).unwrap();
            fs::write(&new, NEW).unwrap();
            run(&["store", &old, &copy]).unwrap();
            run(&["same", &old, &copy]).unwrap();
            assert!(run(&["same", &new, &copy]).is_err());
            for (name, kind) in [("contents", Base::Contents), ("apk", Base::Apk)] {
                run(&["diff", name, &old, &new, &patch]).unwrap();
                let patch = fs::read(&patch).unwrap();
                assert_eq!(apply(&base(OLD, kind).unwrap(), &patch).unwrap(), NEW);
            }
            assert!(run(&["diff", "neither", &old, &new, &patch]).is_err());
            assert!(run(&["store", &old]).is_err());
            assert!(run(&["store", &path("missing"), &copy]).is_err());
        });
        fs::remove_dir_all(&folder).unwrap();
        result.unwrap();
    }
}
