fn main() {
    println!("cargo:rerun-if-changed=src/lib.rs");
    println!("cargo:rerun-if-changed=src/vpx.rs");
    println!("cargo:rustc-check-cfg=cfg(has_libvpx)");
    let target = std::env::var("TARGET").unwrap_or_default();
    if !target.contains("android") {
        return;
    }
    println!("cargo:rustc-link-arg-cdylib=-Wl,--pack-dyn-relocs=android");
    println!("cargo:rerun-if-env-changed=CXXSTDLIB");
    println!("cargo:rerun-if-env-changed=CARGO_NDK_SYSROOT_LIBS_PATH");
    if std::env::var("CXXSTDLIB").as_deref() == Ok("c++_static") {
        let sysroot_libs = std::path::PathBuf::from(
            std::env::var_os("CARGO_NDK_SYSROOT_LIBS_PATH")
                .expect("cargo-ndk must provide the Android sysroot library path"),
        );
        println!("cargo:rustc-link-arg-cdylib=-Wl,--exclude-libs,libc++_static.a:libc++abi.a");
        // Keep the system C library dynamic by passing only the C++ archives by path.
        for archive in ["libc++_static.a", "libc++abi.a"] {
            let archive = sysroot_libs.join(archive);
            println!("cargo:rerun-if-changed={}", archive.display());
            println!("cargo:rustc-link-arg-cdylib={}", archive.display());
        }
    }
    let abi = if target.contains("x86_64") {
        "x86_64"
    } else if target.contains("aarch64") {
        "arm64-v8a"
    } else if target.contains("arm") {
        "armeabi-v7a"
    } else {
        return;
    };
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../vpx/prebuilt")
        .join(abi)
        .join("lib");
    let lib = dir.join("libvpx.a");
    println!("cargo:rerun-if-changed={}", lib.display());
    if lib.is_file() {
        println!("cargo:rustc-link-search=native={}", dir.display());
        println!("cargo:rustc-link-lib=static=vpx");
        println!("cargo:rustc-cfg=has_libvpx");
    }
}
