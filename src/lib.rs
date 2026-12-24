//! In-app updates for Android apps published on GitHub Releases.
//!
//! The Java half in `android/java` checks for a release when asked, downloads it or a patch
//! that makes it from the installed app, verifies it and hands it to Android. This crate starts it and reports its [`State`],
//! which the app draws however it likes. `State` exists on every platform, so
//! the interface can be built and tested on a desktop.
mod notes;
mod state;
pub use notes::{Note, Notes};
pub use state::{Reason, State, Update};

#[cfg(target_os = "android")]
mod android;
#[cfg(target_os = "android")]
pub use android::{Error, Updater};
