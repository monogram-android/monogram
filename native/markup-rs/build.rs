fn main() {
    // Proc-macro scaffolding is emitted from lib.rs via uniffi::setup_scaffolding!.
    println!("cargo:rerun-if-changed=src/lib.rs");
    println!("cargo:rerun-if-changed=src/markdown.rs");
    println!("cargo:rerun-if-changed=src/highlight.rs");
    println!("cargo:rerun-if-changed=src/math.rs");
    println!("cargo:rerun-if-changed=src/utf16.rs");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        println!("cargo:rustc-link-arg-cdylib=-Wl,--pack-dyn-relocs=android");
    }
}
