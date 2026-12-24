//! A native library for the test app, large enough to matter. It is linked
//! without the NDK, so it can use nothing but `core`.
#![no_std]

static PADDING: &[u8] = include_bytes!(env!("PADDING"));

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

/// `Probe.library`: the version this library was built for.
#[unsafe(no_mangle)]
extern "C" fn Java_io_github_alexgorbatchev_updater_probe_Probe_library(
    _env: *mut (),
    _class: *mut (),
    unknown: i32,
) -> i32 {
    // The library has to contain the padding to be able to answer.
    if PADDING.get(unknown as usize).is_none() {
        return -1;
    }
    env!("VERSION").as_bytes().iter().fold(0, |n, digit| n * 10 + i32::from(digit - b'0'))
}
