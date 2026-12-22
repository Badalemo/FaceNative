use std::{env, fs, path::Path};

fn main() {
    let root = Path::new("../../third_party/evs");
    assert!(
        root.join("26443-j00").is_file(),
        "Run scripts/prepare-evs.ps1 first"
    );
    println!("cargo:rerun-if-changed=evs.c");
    println!("cargo:rerun-if-changed=guard.h");
    println!("cargo:rerun-if-changed={}", root.display());
    let mut c = cc::Build::new();
    c.include(".")
        .file("evs.c")
        .warnings(false)
        .opt_level(2)
        .define("NDEBUG", None);
    for dir in ["lib_com", "lib_dec", "lib_enc"] {
        c.include(root.join(dir));
    }
    for dir in ["lib_com", "lib_dec"] {
        for file in fs::read_dir(root.join(dir)).unwrap() {
            let path = file.unwrap().path();
            if path.extension().is_some_and(|s| s == "c")
                && !matches!(
                    path.file_name().unwrap().to_str(),
                    Some("decoder.c" | "io_dec.c" | "voip_client.c")
                )
            {
                c.file(path);
            }
        }
    }
    // Both native libraries contain tables with these external names.
    for name in [
        "exp2_tab_long",
        "exp2w_tab_long",
        "exp2x_tab_long",
        "t_qua_gain7b",
    ] {
        c.define(name, format!("fn_evs_{name}").as_str());
    }
    if c.get_compiler().is_like_msvc() {
        c.flag("/FIguard.h").flag("/std:c11");
        println!("cargo:rustc-link-lib=ws2_32");
    } else {
        c.flag("-include").flag("guard.h");
    }
    c.compile("facenative_evs");
    if env::var("CARGO_CFG_TARGET_OS").unwrap() == "android" {
        println!("cargo:rustc-link-lib=m");
        println!("cargo:rustc-link-lib=log");
        println!("cargo:rustc-link-lib=c++_static");
        println!("cargo:rustc-link-lib=c++abi");
    }
}
