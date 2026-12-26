//! Panics before it draws anything.

pub fn launch() {
    panic!("ios-crash-fixture panics at startup on purpose");
}

compose_rust::ios_main!(launch);
