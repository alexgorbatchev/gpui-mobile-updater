//! The format of encrypted packages and patches. `Encryption.java` opens them
//! and describes the format.
use crate::Result;
use aes_gcm::{
    Aes256Gcm, KeyInit,
    aead::{Aead, Payload},
};

const MAGIC: &[u8; 8] = b"ANDAPK1\n";
const RECORD: usize = 1 << 20;
const MAX_BYTES: usize = 128 << 20;

pub fn encrypt(key: &[u8], version: i32, content: &[u8]) -> Result<Vec<u8>> {
    let mut random = [0; 8];
    getrandom::fill(&mut random)?;
    encrypt_with(key, version, content, random)
}

/// Never use the same random bytes twice with a key.
fn encrypt_with(key: &[u8], version: i32, content: &[u8], random: [u8; 8]) -> Result<Vec<u8>> {
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| "the key is not 32 bytes long")?;
    if version <= 0 {
        return Err("the version code is not positive".into());
    }
    if content.is_empty() || content.len() > MAX_BYTES {
        return Err("only files of up to 128 MiB can be encrypted".into());
    }
    let mut out = MAGIC.to_vec();
    out.extend(random);
    out.extend(version.to_be_bytes());
    out.extend(u32::try_from(content.len())?.to_be_bytes());
    let header = out.clone();
    for (number, record) in (0u32..).zip(content.chunks(RECORD)) {
        let mut nonce = [0; 12];
        nonce[..8].copy_from_slice(&random);
        nonce[8..].copy_from_slice(&number.to_be_bytes());
        let record = Payload {
            msg: record,
            aad: &header,
        };
        let sealed = cipher.encrypt(&nonce.into(), record);
        out.extend(sealed.map_err(|_| "cannot encrypt")?);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    const KEY: &[u8] = include_bytes!("../../tests/encryption/update.key");

    /// Longer than one record, and not a multiple of its size.
    fn content() -> Vec<u8> {
        (0..RECORD + 1000).map(|i| (i * 31) as u8).collect()
    }

    /// Installed apps open files published at any later time, so the format must
    /// never change. The Java tests open the same file.
    #[test]
    fn the_format_stays_the_same() {
        let sealed = encrypt_with(KEY, 12, &content(), *b"fixture1").unwrap();
        assert!(sealed == include_bytes!("../../tests/encryption/content.enc"));
    }

    #[test]
    fn every_file_gets_its_own_nonces() {
        let (one, two) = (encrypt(KEY, 12, b"a"), encrypt(KEY, 12, b"a"));
        assert_ne!(one.unwrap()[8..16], two.unwrap()[8..16]);
    }

    #[test]
    fn refuses_what_an_app_could_not_open() {
        assert!(encrypt(&KEY[1..], 12, b"a").is_err());
        assert!(encrypt(KEY, 0, b"a").is_err());
        assert!(encrypt(KEY, 12, b"").is_err());
        assert!(encrypt(KEY, 12, &vec![0; MAX_BYTES + 1]).is_err());
    }
}
