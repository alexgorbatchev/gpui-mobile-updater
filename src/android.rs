//! Starts the Java half and forwards what it reports.
use crate::{Notes, State, Update};
use jni::{
    Env, JavaVM, jni_sig, jni_str, native_method,
    objects::{JClass, JObject, JString},
    refs::Global,
    sys::{jint, jlong},
};
use std::{ffi::c_void, sync::OnceLock, time::Duration};

/// Starting or driving the Java half failed.
#[derive(Debug)]
pub enum Error {
    /// The process already has an updater.
    AlreadyStarted,
    /// Java threw. Check that the APK contains the updater classes and that its
    /// manifest names the release manifest.
    Java(jni::errors::Error),
}
impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::AlreadyStarted => write!(f, "the updater is already running"),
            Self::Java(error) => write!(f, "the updater's Java half failed: {error}"),
        }
    }
}
impl std::error::Error for Error {}
impl From<jni::errors::Error> for Error {
    fn from(error: jni::errors::Error) -> Self {
        Self::Java(error)
    }
}

type Listener = Box<dyn Fn(State) + Send + Sync>;
static LISTENER: OnceLock<Listener> = OnceLock::new();

const CHANGED: jni::NativeMethod = native_method! {
    static fn changed(
        kind: jint, reason: jint, done: jlong, size: jlong, version: JString, notes: JString
    ),
    fn = changed,
};

#[allow(clippy::too_many_arguments)]
fn changed<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    kind: jint,
    reason: jint,
    done: jlong,
    size: jlong,
    version: JString<'local>,
    notes: JString<'local>,
) -> jni::errors::Result<()> {
    let update = Update {
        version: version.try_to_string(env)?,
        notes: Notes::parse(&notes.try_to_string(env)?),
        size: size.try_into().unwrap_or_default(),
    };
    if let Some(listener) = LISTENER.get() {
        listener(State::decode(kind, reason, done, update));
    }
    Ok(())
}

/// A running updater. It uses the network only after [`Updater::check`],
/// [`Updater::check_every`] or [`Updater::install`].
pub struct Updater {
    vm: JavaVM,
    java: Global<JObject<'static>>,
}

impl Updater {
    /// Start without checking for updates. A release that an earlier check
    /// found is offered again.
    ///
    /// `listener` receives each change in order, on whichever thread caused it.
    /// It must return quickly and must not call back into the updater.
    ///
    /// # Errors
    ///
    /// Fails if this process has started one before, or if the APK lacks the
    /// Java classes or the `<meta-data>` entry with the manifest address.
    ///
    /// # Safety
    ///
    /// `vm` must be the process's `JavaVM*`, and `activity` a JNI reference to
    /// the app's `Activity` that is valid on this thread for the whole call.
    pub unsafe fn start(
        vm: *mut c_void,
        activity: *mut c_void,
        listener: impl Fn(State) + Send + Sync + 'static,
    ) -> Result<Self, Error> {
        LISTENER
            .set(Box::new(listener))
            .map_err(|_| Error::AlreadyStarted)?;
        // SAFETY: the caller vouches for the pointer.
        let vm = unsafe { JavaVM::from_raw(vm.cast()) };
        let java = vm.attach_current_thread(|env| {
            // SAFETY: the caller vouches for the reference. JObject does not
            // delete it when dropped.
            let activity = unsafe { JObject::from_raw(env, activity.cast()) };
            // A native thread's own class loader cannot see app classes.
            let loader = env
                .call_method(
                    &activity,
                    jni_str!("getClassLoader"),
                    jni_sig!("()Ljava/lang/ClassLoader;"),
                    &[],
                )?
                .l()?;
            let name = env.new_string("io.github.alexgorbatchev.updater.NativeBridge")?;
            let class = env
                .call_method(
                    &loader,
                    jni_str!("loadClass"),
                    jni_sig!("(Ljava/lang/String;)Ljava/lang/Class;"),
                    &[(&name).into()],
                )?
                .l()?;
            let class = env.cast_local::<JClass>(class)?;
            // SAFETY: `changed` is static in Java and takes a class here.
            unsafe { env.register_native_methods(&class, &[CHANGED])? };
            let java = env
                .call_static_method(
                    &class,
                    jni_str!("start"),
                    jni_sig!("(Landroid/app/Activity;)Lio/github/alexgorbatchev/updater/Updater;"),
                    &[(&activity).into()],
                )?
                .l()?;
            env.new_global_ref(java)
        })?;
        Ok(Self { vm, java })
    }

    /// Check once, now. Reports `Checking`, then `Available`, `Current` or
    /// `Unreachable`. An update already on offer is reported as `Available`
    /// again, even if the check fails, unless it was withdrawn. Does nothing
    /// during an update.
    pub fn check(&self) {
        self.call(jni_str!("check"));
    }

    /// Check no more often than this. The last check is remembered between
    /// runs of the app. If it is old enough, the next one happens now or when
    /// the app returns to the foreground. Nothing runs in the background.
    /// [`Duration::ZERO`] turns the schedule off.
    pub fn check_every(&self, interval: Duration) {
        let interval = jlong::try_from(interval.as_millis()).unwrap_or(jlong::MAX);
        self.call_with(jni_str!("checkEvery"), jni_sig!("(J)V"), &[interval.into()]);
    }

    /// Take the next step towards installing the offered release: ask for
    /// permission, open the settings screen, download and install, or try again
    /// after a failure.
    pub fn install(&self) {
        self.call(jni_str!("install"));
    }

    /// Stop and offer the update again. Has no effect while Android installs.
    pub fn cancel(&self) {
        self.call(jni_str!("cancel"));
    }

    fn call(&self, method: &jni::strings::JNIStr) {
        self.call_with(method, jni_sig!("()V"), &[]);
    }

    fn call_with(
        &self,
        method: &jni::strings::JNIStr,
        signature: jni::signature::MethodSignature,
        arguments: &[jni::JValue],
    ) {
        let result: jni::errors::Result<()> = self.vm.attach_current_thread(|env| {
            env.call_method(&self.java, method, signature, arguments)?;
            Ok(())
        });
        if let Err(error) = result {
            log::error!("Updater call failed: {error}");
        }
    }
}
