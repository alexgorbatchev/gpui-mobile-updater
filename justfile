set positional-arguments

default:
    @just --list

# Prepare development dependencies
setup:
    rustup target add aarch64-linux-android
    cargo fetch --locked
    bash -c 'source scripts/sdk.sh; fetch'

# Run the Rust tests; an optional filter narrows them
test-rust *filter:
    cargo test --locked --all-features -- "$@"

# Run the desktop Java tests and their coverage gate; JUnit options narrow them
test-java *options:
    scripts/test-java.sh "$@"

# Check how release notes become the text of a manifest
test-notes:
    scripts/test-notes.sh

# Install, update and remove a small test app on an emulator or test phone
test-device serial:
    scripts/test-device.sh {{ quote(serial) }}

# Run every test that needs no device
[parallel]
test: test-rust test-java test-notes

# Run only tests whose inputs differ from a base revision
test-affected base="":
    bash scripts/test-affected.sh {{ quote(base) }}

# Require 90% line and function coverage of the portable Rust and the release tool
coverage:
    cargo llvm-cov --locked --all-features --fail-under-lines 90 --fail-under-functions 90

# Apply formatting
fmt:
    cargo fmt --all
    bash scripts/format-java.sh --replace

# Fail on unformatted files without rewriting them
fmt-check:
    cargo fmt --all -- --check
    bash scripts/format-java.sh --dry-run --set-exit-if-changed

# Check the Rust for desktop and Android with warnings as errors
lint:
    cargo clippy --locked --all-targets --all-features -- -D warnings
    cargo clippy --locked --target aarch64-linux-android -- -D warnings
    RUSTDOCFLAGS="-D warnings" cargo doc --locked --no-deps --target aarch64-linux-android

# Validate without modifying files
check: fmt-check lint test

# Remove ignored, reinstallable outputs and expired scratch files
clean:
    #!/bin/sh
    set -eu
    git config --no-includes --file .cleanup --list >/dev/null
    targets=$(git config --no-includes --file .cleanup --get-all clean.path) || test "$?" -eq 1
    printf '%s\n' "$targets" | while IFS= read -r target; do
        case "$target" in
            '') continue ;;
            /*|../*|*/../*|*/..|..|.|./*|*/./*) exit 1 ;;
            */) [ -d "$target" ] && [ ! -L "${target%/}" ] || continue ;;
            *) [ -f "$target" ] && [ ! -L "$target" ] || continue ;;
        esac
        git --literal-pathspecs clean -fdX -- "$target"
    done
    if [ -d .tmp ] && [ ! -L .tmp ] && git check-ignore -q -- .tmp/; then
        find .tmp -xdev -mindepth 1 -maxdepth 1 -type f -mtime +0 -ctime +0 \
            -exec git --literal-pathspecs clean -fX -- {} +
    fi
