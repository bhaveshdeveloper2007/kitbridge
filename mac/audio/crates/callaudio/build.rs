//! The phone-side helper is built separately (mac/audio/scripts/build-android-helper.sh,
//! which needs a JDK and the Android SDK) and embedded from its committed jar.

use std::fs;
use std::path::Path;
use std::time::SystemTime;

const JAR: &str = "../../android/helper/phonebridge-helper.jar";
const SOURCES: &str = "../../android/helper/src/dev/abin/phonebridge";

fn main() {
    println!("cargo:rerun-if-changed={JAR}");
    println!("cargo:rerun-if-changed={SOURCES}");
    let Some(jar_time) = modified(Path::new(JAR)) else {
        panic!("{JAR} is missing: run mac/audio/scripts/build-android-helper.sh first");
    };
    let newest_source = fs::read_dir(SOURCES)
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|entry| modified(&entry.path()))
        .max();
    if newest_source.is_some_and(|source| source > jar_time) {
        println!("cargo:warning=android/helper sources are newer than the jar; run mac/audio/scripts/build-android-helper.sh");
    }
}

fn modified(path: &Path) -> Option<SystemTime> {
    fs::metadata(path).and_then(|meta| meta.modified()).ok()
}
