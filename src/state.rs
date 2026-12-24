use crate::Notes;

/// A release that can replace the running app.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Update {
    /// The name shown to people, such as `1.4.0`.
    pub version: String,
    /// What changed. Show all of it with [`State::Available`]. `None` only for a
    /// release published before notes were required. Offer that one as well.
    pub notes: Option<Notes>,
    /// Size of the download in bytes. That is less than the app if there is a
    /// patch for the installed version. If the patch fails, the release is
    /// reported again with the size of the whole package.
    pub size: u64,
}

/// What the app should show.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub enum State {
    /// Nothing: no release is known, and nobody asked for a check.
    #[default]
    Idle,
    /// Offer the update.
    Available(Update),
    /// Android has to allow installs from this app first. `install` opens the
    /// settings screen, and the update continues when the user comes back.
    Permission(Update),
    /// Receiving the package.
    Downloading {
        /// The release being downloaded.
        update: Update,
        /// Bytes received so far.
        done: u64,
    },
    /// Android is replacing the app, which closes it. This cannot be cancelled.
    Installing(Update),
    /// Android is asking the user to confirm.
    Confirming(Update),
    /// The update stopped. `install` tries again.
    Failed(Update, Reason),
    /// Looking for a release because the app called `check`.
    Checking,
    /// That check found nothing newer.
    Current,
    /// That check got no usable answer.
    Unreachable,
}

/// Why an update stopped.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Reason {
    /// The download did not finish.
    Network,
    /// The device is out of space.
    Storage,
    /// The download differs from what the release promised.
    Damaged,
    /// The package is not a newer version of this app from the same signer.
    Rejected,
    /// Device policy or a security scanner refused it.
    Blocked,
    /// The device cannot run it, or the app lacks the key to open it.
    Incompatible,
    /// Android refused without giving one of the causes above.
    System,
}

impl State {
    /// The release this state concerns.
    pub fn update(&self) -> Option<&Update> {
        match self {
            Self::Idle | Self::Checking | Self::Current | Self::Unreachable => None,
            Self::Available(update)
            | Self::Permission(update)
            | Self::Downloading { update, .. }
            | Self::Installing(update)
            | Self::Confirming(update)
            | Self::Failed(update, _) => Some(update),
        }
    }

    /// Read the ordinals of `State.Kind` and `State.Reason` in the Java half.
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub(crate) fn decode(kind: i32, reason: i32, done: i64, update: Update) -> Self {
        match kind {
            1 => Self::Available(update),
            2 => Self::Permission(update),
            3 => Self::Downloading {
                update,
                done: done.try_into().unwrap_or_default(),
            },
            4 => Self::Installing(update),
            5 => Self::Confirming(update),
            6 => Self::Failed(
                update,
                match reason {
                    1 => Reason::Network,
                    2 => Reason::Storage,
                    3 => Reason::Damaged,
                    4 => Reason::Rejected,
                    5 => Reason::Blocked,
                    6 => Reason::Incompatible,
                    _ => Reason::System,
                },
            ),
            7 => Self::Checking,
            8 => Self::Current,
            9 => Self::Unreachable,
            _ => Self::Idle,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The constants of a Java enum, in order.
    fn constants(name: &str) -> Vec<String> {
        let source = include_str!("../android/java/io/github/alexgorbatchev/updater/State.java");
        let (_, body) = source.split_once(&format!("enum {name} {{")).unwrap();
        let (body, _) = body.split_once('}').unwrap();
        body.lines()
            .map(|line| line.trim().trim_end_matches(','))
            .filter(|line| !line.is_empty() && line.bytes().all(|b| b.is_ascii_uppercase()))
            .map(str::to_lowercase)
            .collect()
    }

    fn name(value: &impl std::fmt::Debug) -> String {
        let text = format!("{value:?}");
        let end = text.find(|c: char| !c.is_alphanumeric());
        text[..end.unwrap_or(text.len())].to_lowercase()
    }

    #[test]
    fn every_java_state_and_reason_has_its_rust_counterpart() {
        let update = Update {
            version: "1.4.0".into(),
            notes: Notes::parse("Faster"),
            size: 9,
        };
        let kinds = constants("Kind");
        assert_eq!(kinds.len(), 10);
        for (i, kind) in kinds.iter().enumerate() {
            let state = State::decode(i as i32, 1, 5, update.clone());
            assert_eq!(&name(&state), kind);
            assert_eq!(state.update(), (1..=6).contains(&i).then_some(&update));
        }
        let reasons = constants("Reason");
        assert_eq!(reasons.len(), 8);
        for (i, reason) in reasons.iter().enumerate().skip(1) {
            let State::Failed(_, found) = State::decode(6, i as i32, 0, update.clone()) else {
                panic!("not a failure");
            };
            assert_eq!(&name(&found), reason);
        }
    }

    #[test]
    fn a_download_reports_its_progress() {
        let State::Downloading { done, .. } = State::decode(3, 0, 5, Update::default()) else {
            panic!("not a download");
        };
        assert_eq!(done, 5);
    }
}
