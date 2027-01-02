use std::path::{Path, PathBuf};
use std::process::Command;

// The resolution rules and every error message live here, free of Cargo directives so
// tests/renderer_resolution.rs can exercise them directly.
#[allow(dead_code)]
mod renderer_dir {
    include!("build/renderer_dir.rs");
}

// Which C runtime a Windows application links with the Kotlin/Native renderer, and the
// rewriting of prebuilt libraries that lets the build choose it. Kept apart, like the
// resolution rules, so tests/windows_crt.rs can exercise it.
#[allow(dead_code)]
mod windows_crt {
    include!("build/windows_crt.rs");
}

mod windows_manifest {
    include!("build/windows_manifest.rs");
}

use windows_crt::{
    WINDOWS_CRT_ENV, WindowsCrt, blank_runtime_directives, find_msvc_library,
    unreconcilable_message, windows_crt,
};

use renderer_dir::{
    CACHE_DIR_ENV, FetchError, RENDERER_DIR_ENV, RENDERER_URL_ENV, RendererKind, RendererLinkage,
    RendererSource, Request, acquire_renderer, artifact_target, default_cache_root,
    renderer_linkage, schema_hash_in_messages,
};

/// Point at a directory holding a static renderer built in a checkout of this repository
/// (`build-macos.sh` and `build-linux.sh` write one). They predate
/// `COMPOSE_RUST_RENDERER_DIR` accepting an archive and keep working, ahead of it.
const MACOS_STATIC_ENV: &str = "DXC_MACOS_NATIVE_LIB";
const LINUX_STATIC_ENV: &str = "DXC_LINUX_NATIVE_LIB";

/// docs.rs builds with the network switched off. Linking a renderer is not what building
/// the documentation needs, so that build skips the whole thing and produces a library
/// with no renderer in it, which is one of the cases the Host is loud about at run time.
const DOCS_RS_ENV: &str = "DOCS_RS";

/// Where an Android application's Gradle project keeps the Kotlin it compiles.
const ANDROID_KOTLIN_DIR_ENV: &str = "COMPOSE_RUST_ANDROID_KOTLIN_DIR";

/// Where the crate carries that Kotlin, relative to the crate root.
const ANDROID_KOTLIN_DIR: &str = "android-kotlin";

/// The package an Android application's generated Activity belongs to.
const ANDROID_PACKAGE_ENV: &str = "COMPOSE_RUST_ANDROID_PACKAGE";

/// Where dx says to put generated Kotlin, and the package it belongs to.
///
/// The names are wry's: dx sets them for every Android build so that wry can generate the
/// Activity that hosts its webview. We draw with Compose and have no webview in us, but
/// the two values say the same thing either way, which is the whole Gradle project this
/// build is part of. Reading them is what makes an APK come out of `dx build` with
/// nothing written in `Dioxus.toml` about us.
const DX_KOTLIN_DIR_ENV: &str = "WRY_ANDROID_KOTLIN_FILES_OUT_DIR";
const DX_PACKAGE_ENV: &str = "WRY_ANDROID_PACKAGE";
const DX_LIBRARY_ENV: &str = "WRY_ANDROID_LIBRARY";

fn main() {
    // Set when a renderer is actually linked into this build, which is not the same thing
    // as the feature being on: docs.rs turns the feature on and links nothing.
    println!("cargo:rustc-check-cfg=cfg(renderer_linked)");
    // Set when the Windows static renderer is linked and the application asked for no C
    // runtime of its own. See the DXC_WINDOWS_NATIVE_LIB branch below.
    println!("cargo:rustc-check-cfg=cfg(windows_crt_linked_in)");
    println!("cargo:rustc-check-cfg=cfg(windows_crt_dynamic)");
    println!("cargo:rerun-if-env-changed={RENDERER_DIR_ENV}");
    println!("cargo:rerun-if-env-changed={MACOS_STATIC_ENV}");
    println!("cargo:rerun-if-env-changed={LINUX_STATIC_ENV}");
    println!("cargo:rerun-if-env-changed={CACHE_DIR_ENV}");
    println!("cargo:rerun-if-env-changed={RENDERER_URL_ENV}");
    println!("cargo:rerun-if-env-changed={DOCS_RS_ENV}");
    println!("cargo:rerun-if-changed=build/renderer_dir.rs");
    println!("cargo:rerun-if-changed=build/sha256.rs");
    println!("cargo:rerun-if-changed=build/elf.rs");
    println!("cargo:rerun-if-changed=build/windows_crt.rs");
    println!("cargo:rerun-if-changed=build/windows_manifest.rs");
    println!("cargo:rerun-if-changed=build/application.manifest");

    embed_application_manifest();

    if std::env::var_os("CARGO_FEATURE_NATIVE_RENDERER").is_none() {
        return;
    }

    // `mock-renderer` says this build draws nothing, so there is nothing to link and no
    // reason to spend a download on it. It wins over the default feature rather than
    // forcing anyone who wants the mock to also spell out `default-features = false`.
    if std::env::var_os("CARGO_FEATURE_MOCK_RENDERER").is_some() {
        return;
    }

    let target_family =
        std::env::var("CARGO_CFG_TARGET_FAMILY").expect("Cargo sets CARGO_CFG_TARGET_FAMILY");
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").expect("Cargo sets CARGO_CFG_TARGET_OS");
    match renderer_linkage(&target_os, &target_family, false) {
        // Nobody resolves a declared symbol on these, because there is none to resolve.
        // The browser and Android both run the renderer in a managed runtime beside the
        // Host, and both install their entry points at load time. Declaring the desktop
        // renderer's symbols instead leaves the loader looking for something that does
        // not exist, which on Android stops the library opening at all.
        RendererLinkage::Installed | RendererLinkage::None => {
            // Android is also where the renderer's Kotlin has to reach the application's
            // own Gradle build, because ART compiles it rather than us. Everywhere else
            // the Kotlin was frozen ahead of time into a library.
            if target_os == "android" {
                unpack_android_kotlin();
            }
            return;
        }
        // iOS links the XCFramework through Xcode. Cargo does not link the renderer, but
        // the symbols are there by the time anything runs, so the Host must call them
        // rather than take its no-renderer path.
        RendererLinkage::Provided => {
            println!("cargo:rustc-cfg=renderer_linked");
            // Same reason as macOS below, and the same Mach-O. Xcode links the renderer
            // into the application, so the symbols are real by the time anything runs,
            // but a shared library built here has to be allowed to leave them open.
            // Without this every iOS build of this crate fails at its own cdylib, which
            // is not even the artifact an iOS application uses.
            if target_os == "ios" {
                println!("cargo:rustc-link-arg-cdylib=-Wl,-undefined,dynamic_lookup");
            }
            return;
        }
        RendererLinkage::Linked => {}
    }

    // Mach-O can leave the Renderer's symbols unresolved and bind them from the shared
    // library at load time. PE/COFF cannot, which is why the Windows renderer defines
    // forwarding stubs instead, and ELF resolves them from the library we link below.
    if target_os == "macos" {
        println!("cargo:rustc-link-arg-cdylib=-Wl,-undefined,dynamic_lookup");
    }

    if std::env::var_os(DOCS_RS_ENV).is_some() {
        return;
    }

    // The same thing on Windows, from `build-windows.sh`: no virtual machine, and one
    // executable. The renderer object is MinGW, because that is Kotlin/Native's only Windows
    // target; everything else is MSVC, and the two halves meet in C calls only. What the
    // script leaves in the directory is the whole kit an MSVC link needs.
    if target_os == "windows" {
        if let Some(dir) = std::env::var_os("DXC_WINDOWS_NATIVE_LIB") {
            link_windows_native(&PathBuf::from(dir));
            return;
        }
    }

    let manifest_dir = PathBuf::from(
        std::env::var_os("CARGO_MANIFEST_DIR").expect("Cargo sets CARGO_MANIFEST_DIR"),
    );
    let crate_version = std::env::var("CARGO_PKG_VERSION").expect("Cargo sets CARGO_PKG_VERSION");
    let target_arch =
        std::env::var("CARGO_CFG_TARGET_ARCH").expect("Cargo sets CARGO_CFG_TARGET_ARCH");
    let target = artifact_target(&target_os, &target_arch);
    // Web content is a renderer of its own: the `webview` feature asks for the renderer built
    // with it, and an application without the feature gets one that links no webview.
    let webview = std::env::var_os("CARGO_FEATURE_WEBVIEW").is_some();
    let renderer_target = renderer_dir::variant_target(&target, webview);

    // A static renderer built in a checkout, named by the variable that has always named it.
    let static_override = match target_os.as_str() {
        "macos" => std::env::var_os(MACOS_STATIC_ENV),
        "linux" => std::env::var_os(LINUX_STATIC_ENV),
        _ => None,
    };
    if let Some(dir) = static_override {
        let dir = renderer_dir::absolute(&PathBuf::from(dir));
        if !dir
            .join(renderer_dir::renderer_static_file(&target_os))
            .is_file()
        {
            panic!(
                "\n\n{}\n\n",
                renderer_dir::static_override_missing_message(
                    &dir,
                    renderer_dir::renderer_static_file(&target_os)
                )
            );
        }
        check_schema_agreement(&dir);
        check_webview_agreement(&dir, webview);
        link_static(&target_os, &target, &dir);
        return;
    }

    // Only present in a checkout of this repository, and only once its renderer has been
    // built. A consumer of the published crate has neither, which is why everything below
    // it exists. The static archive comes first, because it is what the release ships for
    // macOS and Linux; the native image is what a checkout built before that.
    let renderer_build = manifest_dir.join("../renderer/build");
    let static_dir = match (target_os.as_str(), target_arch.as_str()) {
        ("macos", _) => Some(renderer_build.join("macos")),
        ("linux", "x86_64") => Some(renderer_build.join("linux")),
        ("linux", "aarch64") => Some(renderer_build.join("linux-arm64")),
        // What build-windows.sh writes: the Kotlin/Native static kit. Windows has no
        // GraalVM DLL to fall back to.
        ("windows", _) => Some(renderer_build.join("windows")),
        _ => None,
    };
    let shared_dir = renderer_build.join("native-image/dist/lib");
    let workspace_dirs: Vec<&Path> = static_dir
        .as_deref()
        .into_iter()
        .chain((target_os != "windows").then_some(shared_dir.as_path()))
        .collect();
    let cache_root = cache_root();
    // The schema this crate was generated from. It is what a renderer has to match, so it is
    // also what the cache is keyed by and what a renderer is looked up by when the release
    // for this version was built from another one.
    let crate_schema_hash = read_hash(&manifest_dir.join("schema-hash.txt"));
    println!(
        "cargo:rerun-if-changed={}",
        manifest_dir.join("schema-hash.txt").display()
    );
    // The renderer/ tree this crate was published with. One schema can carry several
    // renderers (a fix to the renderer leaves the schema as it was), so a renderer is looked
    // up and cached by this as well, and a revision gets the renderer built from its own code.
    let crate_renderer_tree = read_hash(&manifest_dir.join(renderer_dir::RENDERER_TREE_FILE));
    println!(
        "cargo:rerun-if-changed={}",
        manifest_dir
            .join(renderer_dir::RENDERER_TREE_FILE)
            .display()
    );
    let renderer_url = std::env::var(RENDERER_URL_ENV).ok();

    let renderer = match acquire_renderer(&Request {
        env_dir: std::env::var_os(RENDERER_DIR_ENV)
            .map(PathBuf::from)
            .as_deref(),
        workspace_dirs: &workspace_dirs,
        cache_root: cache_root.as_deref(),
        crate_version: &crate_version,
        target: &renderer_target,
        target_os: &target_os,
        crate_schema_hash: crate_schema_hash.as_deref(),
        crate_renderer_tree: crate_renderer_tree.as_deref(),
        release_base_url: renderer_url.as_deref(),
        frame_phases: std::env::var_os("CARGO_FEATURE_FRAME_PHASES").is_some(),
        fetch: Some(&fetch),
    }) {
        Ok(renderer) => renderer,
        // A build script panic is reported as the build failure itself, message and all.
        // That is the point: the consumer reads this instead of an undefined-symbol dump.
        Err(message) => panic!("\n\n{message}\n\n"),
    };

    if matches!(
        renderer.source,
        RendererSource::Download | RendererSource::LocalArtifact
    ) {
        // Cargo gives a build script one channel to the terminal and this is it. Fetching
        // tens of megabytes is worth a line; it is written in the past tense because Cargo
        // replays a cached build script's warnings on later builds, and a line claiming to
        // be downloading something would then be a lie.
        match crate_schema_hash
            .as_deref()
            .filter(|_| renderer.schema_release)
        {
            // The release for this version was built from another schema, so the renderer
            // published for this crate's schema was the one unpacked. Saying so is what
            // tells a surprising build apart from an ordinary one in the log.
            Some(hash) => println!(
                "cargo:warning=compose-rust: unpacked the renderer published for schema {} ({target}) into {}",
                schema_hash_in_messages(hash),
                renderer.lib_dir.display()
            ),
            None => println!(
                "cargo:warning=compose-rust: unpacked the renderer for v{crate_version} ({target}) into {}",
                renderer.lib_dir.display()
            ),
        }
    }

    let lib_dir = renderer.lib_dir;
    check_schema_agreement(&lib_dir);
    check_webview_agreement(&lib_dir, webview);
    match renderer.kind {
        RendererKind::Static if target_os == "windows" => link_windows_native(&lib_dir),
        RendererKind::Static => link_static(&target_os, &target, &lib_dir),
        RendererKind::Shared => link_shared(&target_os, &lib_dir),
    }
}

/// What a static renderer calls into on each platform, beyond what Rust links anyway.
///
/// Kotlin/Native names none of these: they are what Compose and Skia reach through, and
/// the compression the Kotlin runtime uses for its own resources. Every one is part of the
/// system, which is what lets the application be one file.
///
/// A platform missing here has no static renderer yet. Windows is the next one: its
/// archive slots in by adding its system libraries as a row of this table.
struct StaticLink {
    frameworks: &'static [&'static str],
    libraries: &'static [&'static str],
    /// On arm64 only. Skia's arm64 Linux build reaches GL through EGL, where the x86-64
    /// one reaches it through GLX alone.
    arm64_libraries: &'static [&'static str],
    search_paths: &'static [&'static str],
}

fn static_link(target_os: &str) -> Option<StaticLink> {
    match target_os {
        "macos" => Some(StaticLink {
            frameworks: &[
                "AppKit",
                "Foundation",
                "Metal",
                "QuartzCore",
                "CoreGraphics",
                "CoreText",
                "CoreServices",
                "IOKit",
                "Carbon",
                "OpenGL",
                // The notifications an application posts go through the system's own
                // notification centre.
                "UserNotifications",
                // The file open and save sheets name the types a filter lets through.
                "UniformTypeIdentifiers",
                // The media players: AVPlayer decodes, CoreVideo holds the frames it hands
                // over, and MediaPlayer is the system's now playing display and media keys.
                "AVFoundation",
                "CoreMedia",
                "CoreVideo",
                "MediaPlayer",
            ],
            libraries: &["c++", "z"],
            arm64_libraries: &[],
            search_paths: &[],
        }),
        // The window's own libraries, the font configuration Skia asks for a font through,
        // and the compression the Kotlin runtime uses for its resources. `stdc++` where
        // macOS says `c++`: Skia is C++ and names its standard library's symbols, and the
        // archive says nothing about which one. Without it the link fails on eight hundred
        // references to std::string from Skia's text shaping alone.
        //
        // A desktop keeps these where its own convention puts them and the conventions
        // differ, so all of them are searched. One that is not there costs nothing.
        "linux" => Some(StaticLink {
            frameworks: &[],
            libraries: &["X11", "Xext", "GL", "fontconfig", "freetype", "stdc++", "z"],
            arm64_libraries: &["EGL"],
            search_paths: &[
                "/usr/lib/x86_64-linux-gnu",
                "/usr/lib/aarch64-linux-gnu",
                "/usr/lib64",
            ],
        }),
        _ => None,
    }
}

/// Links the static renderer into whatever this crate ends up in.
///
/// A static archive rather than a library beside the binary, because it is what makes an
/// application one executable, and because what is inside it is most of Compose and all
/// of Skia: what the application does not reach, the linker drops.
///
/// The archive needs nothing from the application's link that a dependency cannot ask
/// for. It reaches the Host's functions by name at link time, so no symbol has to be
/// exported for it and no library has to travel beside the executable.
fn link_static(target_os: &str, target: &str, lib_dir: &Path) {
    let Some(link) = static_link(target_os) else {
        panic!(
            "\n\n{}\n\n",
            renderer_dir::no_static_link_message(target, lib_dir)
        );
    };
    // The archive itself, not only the directory naming it. Rebuilding the renderer and
    // not saying so left Cargo linking yesterday's one and reporting a build that finished
    // in no time at all.
    println!(
        "cargo:rerun-if-changed={}",
        lib_dir
            .join(renderer_dir::renderer_static_file(target_os))
            .display()
    );
    println!("cargo:rustc-link-search=native={}", lib_dir.display());
    println!("cargo:rustc-link-lib=static=compose_rust_renderer");
    for framework in link.frameworks {
        println!("cargo:rustc-link-lib=framework={framework}");
    }
    // WebKit is not linked, even into a renderer with web content: the toolkit opens it with
    // dlopen when the first WKWebView host is made, so an application whose window shows no
    // web content never loads it.
    for path in link.search_paths {
        println!("cargo:rustc-link-search=native={path}");
    }
    let arm64 = target.ends_with("arm64") || target.ends_with("aarch64");
    let extra: &[&str] = if arm64 { link.arm64_libraries } else { &[] };
    for library in link.libraries.iter().chain(extra) {
        println!("cargo:rustc-link-lib=dylib={library}");
    }
    println!("cargo:rustc-cfg=renderer_linked");
}

/// Links a shared renderer: the GraalVM native image, which a checkout can still build for
/// macOS and Linux. Windows has none; its renderer is the static kit.
fn link_shared(target_os: &str, lib_dir: &Path) {
    println!("cargo:rerun-if-changed={}", lib_dir.display());
    println!("cargo:rustc-link-search=native={}", lib_dir.display());
    println!("cargo:rustc-cfg=renderer_linked");

    println!("cargo:rustc-link-lib=dylib=compose_rust_renderer");
    // No rpath. It would not reach an application that merely depends on this crate,
    // because Cargo does not pass a dependency's link arguments on, and emitting one here
    // anyway would leave this repository's own binaries loading the renderer by a route no
    // consumer has. The renderer is named after the absolute path it sits at instead,
    // which every binary that links it records for itself: on macOS that name is the
    // install name, and on Linux it is the SONAME, which acquiring the renderer sets
    // because the linker copies a SONAME into DT_NEEDED as it stands. Without one, GNU ld
    // would record a library it found through `-l` and the search path by its bare file
    // name, and the loader would have to search for it on a path the binary does not
    // have.
    //
    // The Renderer resolves the Host's compose_rust_host_* symbols from this executable.
    // GNU ld spells this `--export-dynamic`. Passing the macOS spelling to it is not a
    // harmless no-op: `-export_dynamic` parses as `-e xport_dynamic`, which sets the
    // entry point to a symbol that does not exist, so the link succeeds with a warning
    // and the program jumps into the middle of its own text and dies on the first
    // instruction.
    let export_dynamic = if target_os == "macos" {
        "-Wl,-export_dynamic"
    } else {
        "-Wl,--export-dynamic"
    };
    println!("cargo:rustc-link-arg={export_dynamic}");
}

/// Links the Windows renderer that Kotlin/Native built, and everything beside it.
///
/// Every library here is named with `rustc-link-lib` and none with a link argument, because
/// a library a build script names travels in the rlib to every application built on this
/// crate, and a link argument stops at this package's own targets.
///
/// The Host's functions need nothing here. The renderer finds them with GetProcAddress on
/// the executable, which reads its export table, and the `.drectve` directives in
/// src/boundary.rs put them there in every application's link.
fn link_windows_native(dir: &Path) {
    println!("cargo:rerun-if-env-changed=DXC_WINDOWS_NATIVE_LIB");
    println!("cargo:rerun-if-env-changed={WINDOWS_CRT_ENV}");
    println!("cargo:rerun-if-env-changed=LIB");
    // The archive itself, not only the variable naming it: a rebuilt renderer that Cargo was
    // not told about is yesterday's renderer, linked in no time at all.
    println!(
        "cargo:rerun-if-changed={}",
        dir.join("libcompose_rust_renderer.a").display()
    );
    for (piece, what) in [
        ("libcompose_rust_renderer.a", "the renderer"),
        (
            "native/dxc-windows-native.lib",
            "the window and the MSVC bridge",
        ),
        (
            "native/dxc-windows-static-ucrt.lib",
            "the bridge for a statically linked UCRT",
        ),
        ("gcc/libstdc++.a", "the GCC runtime the renderer carries"),
        ("skiko/skiko-bridges.lib", "skiko's C++ half"),
        ("skiko/skia.lib", "Skia"),
    ] {
        if !dir.join(piece).is_file() {
            panic!(
                "\n\n{}\n\n",
                renderer_dir::windows_kit_incomplete_message(dir, piece, what)
            );
        }
    }

    // Which C runtime. Nothing the application has to say: it gets the one that needs no
    // DLL beside the executable, and build/windows_crt.rs says how that is put together.
    let features = std::env::var("CARGO_CFG_TARGET_FEATURE").unwrap_or_default();
    let requested = std::env::var(WINDOWS_CRT_ENV).ok();
    let crt = match windows_crt(&features, requested.as_deref()) {
        Ok(crt) => crt,
        Err(message) => panic!("\n\ncompose-rust: {message}\n\n"),
    };
    let out_dir = PathBuf::from(std::env::var_os("OUT_DIR").expect("Cargo sets OUT_DIR"));
    let rewritten = out_dir.join("windows-crt");
    if let Err(error) = std::fs::create_dir_all(&rewritten) {
        panic!(
            "\n\ncompose-rust: could not make {}: {error}\n\n",
            rewritten.display()
        );
    }

    for sub in ["", "gcc", "native"] {
        println!("cargo:rustc-link-search=native={}", dir.join(sub).display());
    }
    // Skia and skiko's C++ half come from the copies made below, so the kit's own directory
    // is not searched: two libraries of one name would leave the choice to the linker.
    println!("cargo:rustc-link-search=native={}", rewritten.display());

    // The renderer, MinGW, rewritten by the build so an MSVC link keeps its constructors and
    // its unwind data. Named exactly, because MSVC would look for `.lib`.
    println!("cargo:rustc-link-lib=static:+verbatim=libcompose_rust_renderer.a");
    // The Win32 window, its toasts, the bridge to MSVC's runtime and the embedded ICU loader,
    // linked whole: nothing calls the ICU loader or the initialiser the bridge registers by
    // name, and a member nothing calls is one the linker leaves out.
    println!("cargo:rustc-link-lib=static:+whole-archive,+verbatim=dxc-windows-native.lib");
    // A renderer with web content carries the WebView2 SDK's static loader beside it, so no
    // WebView2Loader.dll ships; the runtime itself is found when the first view is made.
    if dir.join("native/WebView2LoaderStatic.lib").is_file() {
        println!("cargo:rustc-link-lib=static:+verbatim=WebView2LoaderStatic.lib");
        for library in ["shlwapi", "advapi32", "ole32", "oleaut32"] {
            println!("cargo:rustc-link-lib=dylib={library}");
        }
    }
    // The GCC runtime the renderer object carries, as Kotlin/Native links it into a MinGW
    // executable of its own: statically.
    for library in ["libstdc++.a", "libgcc.a", "libgcc_eh.a", "libwinpthread.a"] {
        println!("cargo:rustc-link-lib=static:+verbatim={library}");
    }
    // skiko's C++ half and Skia, MSVC, from copies whose runtime directives are blanked so
    // that this build and not the order the linker reads them in decides the C runtime.
    // The libraries of Skia that the renderer reaches, and no others: Skia's Lottie player, its
    // scene graph and its JSON reader are not among them. Which parts of these a given application
    // takes is the linker's business.
    for library in [
        "skiko-bridges",
        "skresources",
        "skparagraph",
        "skia",
        // Ganesh, the GPU backend skiko's DirectContext and render targets are made with, is
        // its own library beside skia.lib in the m156 Skia.
        "skia_ganesh_ext",
        // Since m151 Skia's shader compiler holds raw_ptr<T>, which on Windows is Chromium's
        // BackupRefPtr: skia.lib calls into these three for it.
        "raw_ptr",
        "allocator_core",
        "allocator_base",
        "icu",
        "svg",
        "skshaper",
        "skunicode_core",
        "skunicode_icu",
        "harfbuzz",
        "skcms",
        "libpng",
        "zlib",
        "libjpeg",
        "libwebp",
        "libwebp_sse41",
        "wuffs",
        "expat",
        "d3d12allocator",
        "spirv_cross",
        "bentleyottmann",
    ] {
        let file = format!("{library}.lib");
        let source = dir.join("skiko").join(&file);
        rewrite_runtime_directives(&source, &rewritten.join(&file), Some(dir));
        println!("cargo:rustc-link-lib=static={library}");
    }

    // The C++ standard library, linked in from this machine's own MSVC installation, with its
    // guard blanked like Skia's. Skia names it as a default library, which the copies above no
    // longer do, so it is named here. Every runtime choice links it, the dynamic one included:
    // Skia is built for the static runtime, so its objects name the library's data (the
    // locale ids, std::_Raise_handler) the way static code does, and msvcprt.lib, the import
    // library for MSVCP140.dll, defines those only under the __imp_ spelling a DLL caller uses
    // (LNK2001, 160 times, for a link that named msvcprt.lib instead).
    let source = msvc_library("libcpmt.lib");
    println!("cargo:rerun-if-changed={}", source.display());
    rewrite_runtime_directives(&source, &rewritten.join("dxc-libcpmt.lib"), None);
    println!("cargo:rustc-link-lib=static:+verbatim=dxc-libcpmt.lib");
    match crt {
        WindowsCrt::LinkedIn | WindowsCrt::FullyStatic => {
            if crt == WindowsCrt::LinkedIn {
                // The rest is said by the directives in src/boundary.rs: vcruntime from its
                // static library, and none of the default libraries that would bring a second
                // copy of anything.
                println!("cargo:rustc-cfg=windows_crt_linked_in");
            } else {
                // winpthread, in the renderer's GCC runtime, starts its threads through the
                // UCRT's import pointers, which a statically linked UCRT does not have.
                println!(
                    "cargo:rustc-link-lib=static:+whole-archive,+verbatim=dxc-windows-static-ucrt.lib"
                );
            }
        }
        WindowsCrt::Dynamic => {
            // vcruntime from VCRUNTIME140.dll, and no stock static runtime beside it: see the
            // directives in src/boundary.rs.
            println!("cargo:rustc-cfg=windows_crt_dynamic");
        }
    }

    // What Skia, the window, the toasts and the Kotlin runtime call into. All of them are
    // part of Windows; nothing here is a DLL an application would have to carry.
    for library in [
        "user32",
        "gdi32",
        "ole32",
        "oleaut32",
        "imm32",
        "uiautomationcore",
        "d3d12",
        "dxgi",
        "d3dcompiler",
        "dxguid",
        "dwrite",
        "usp10",
        "fontsub",
        "windowscodecs",
        "opengl32",
        "advapi32",
        "shell32",
        "bcrypt",
        "runtimeobject",
        // timeGetTime, which partition_alloc's clock (allocator_base) reads.
        "winmm",
    ] {
        println!("cargo:rustc-link-lib=dylib={library}");
    }
    // The MSVC runtime's spellings of what MinGW code asks for: POSIX names such as `write`,
    // and the printf family, which the UCRT defines only inline in its headers.
    println!("cargo:rustc-link-lib=oldnames");
    println!("cargo:rustc-link-lib=legacy_stdio_definitions");
    println!("cargo:rustc-cfg=renderer_linked");
}

/// Copies a prebuilt MSVC library with its runtime directives blanked
/// (`build/windows_crt.rs`), or stops the build naming it when it was built against a
/// runtime that cannot share an executable with the others.
fn rewrite_runtime_directives(source: &Path, destination: &Path, kit: Option<&Path>) {
    let mut bytes = match std::fs::read(source) {
        Ok(bytes) => bytes,
        Err(error) => panic!(
            "\n\n{}\n\n",
            renderer_dir::windows_library_unreadable_message(source, &error.to_string(), kit)
        ),
    };
    let found = blank_runtime_directives(&mut bytes);
    if !found.unreconcilable.is_empty() {
        panic!(
            "\n\n{}\n\n",
            unreconcilable_message(source, &found.unreconcilable)
        );
    }
    if let Err(error) = std::fs::write(destination, &bytes) {
        panic!(
            "\n\ncompose-rust: could not write {}: {error}\n\n",
            destination.display()
        );
    }
}

/// A library from the MSVC installation the application is being built with.
fn msvc_library(name: &str) -> PathBuf {
    let mut tools = Vec::new();
    if let Some(dir) = std::env::var_os("VCToolsInstallDir") {
        tools.push(PathBuf::from(dir));
    }
    tools.extend(visual_studio_tools());
    let mut xwin = Vec::new();
    if let Some(dir) = std::env::var_os("XWIN_DIR") {
        xwin.push(PathBuf::from(dir));
    }
    if let Some(home) = std::env::var_os("HOME").or_else(|| std::env::var_os("USERPROFILE")) {
        let home = PathBuf::from(home);
        xwin.push(home.join(".cache/cargo-xwin/xwin"));
        xwin.push(home.join("Library/Caches/cargo-xwin/xwin"));
    }
    let lib = std::env::var("LIB").ok();
    find_msvc_library(name, lib.as_deref(), &tools, &xwin).unwrap_or_else(|| {
        panic!(
            "\n\ncompose-rust: could not find {name}, the MSVC library the Windows renderer \
             links the C++ standard library from.\n\n\
             It is part of Visual Studio's C++ build tools (\"Desktop development with C++\"), \
             which linking any Rust program for Windows already needs. It was looked for on \
             LIB, under VCToolsInstallDir, in the newest Visual Studio vswhere reports, and \
             where cargo-xwin keeps the MSVC libraries.\n\n"
        )
    })
}

/// The MSVC tool directory of the newest Visual Studio with the C++ tools, as vswhere finds
/// it. Empty where there is no vswhere, which is every machine but a Windows one.
fn visual_studio_tools() -> Vec<PathBuf> {
    let vswhere = PathBuf::from(
        std::env::var_os("ProgramFiles(x86)").unwrap_or_else(|| "C:\\Program Files (x86)".into()),
    )
    .join("Microsoft Visual Studio")
    .join("Installer")
    .join("vswhere.exe");
    if !vswhere.is_file() {
        return Vec::new();
    }
    let Ok(output) = Command::new(&vswhere)
        .args([
            "-latest",
            "-products",
            "*",
            "-requires",
            "Microsoft.VisualStudio.Component.VC.Tools.x86.x64",
            "-property",
            "installationPath",
        ])
        .output()
    else {
        return Vec::new();
    };
    let installation = String::from_utf8_lossy(&output.stdout).trim().to_string();
    if installation.is_empty() {
        return Vec::new();
    }
    let installation = PathBuf::from(installation);
    let version_file = installation
        .join("VC")
        .join("Auxiliary")
        .join("Build")
        .join("Microsoft.VCToolsVersion.default.txt");
    match std::fs::read_to_string(version_file) {
        Ok(version) => vec![
            installation
                .join("VC")
                .join("Tools")
                .join("MSVC")
                .join(version.trim()),
        ],
        Err(_) => Vec::new(),
    }
}

/// Gives every Windows executable that links this crate the application manifest in
/// `build/application.manifest` (per-monitor v2 DPI awareness, `asInvoker`).
///
/// A build script's link arguments stop at its own package, which is why this is not a
/// `/MANIFESTINPUT:` argument: it would reach this crate's examples and no application.
/// A native library does travel, to the final link of everything that depends on the
/// crate. So the manifest is written as a compiled resource file and named as one. The
/// file is called `.lib` because that is the name the link line asks for, and the MSVC
/// linker identifies its inputs by their contents, so it takes the file as the resource
/// it is and always includes it, where an object inside a real library would be dropped
/// for defining no symbol anyone asked for.
///
/// An application that embeds a manifest of its own (with `/MANIFEST:EMBED`, or a
/// resource script through embed-resource or winres) would then have two, and the link
/// fails with CVT1100, duplicate resource MANIFEST. It turns this off by leaving the
/// `windows-manifest` feature out:
/// `compose-rust = { version = "...", default-features = false, features = ["native-renderer"] }`.
/// Its own manifest should then declare per-monitor v2 awareness itself.
fn embed_application_manifest() {
    if std::env::var_os("CARGO_FEATURE_WINDOWS_MANIFEST").is_none() {
        return;
    }
    let windows = std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows");
    let msvc = std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc");
    if !(windows && msvc) {
        return;
    }
    let out_dir = PathBuf::from(std::env::var_os("OUT_DIR").expect("Cargo sets OUT_DIR"));
    let resource =
        windows_manifest::manifest_resource(windows_manifest::APPLICATION_MANIFEST.as_bytes());
    let path = out_dir.join("compose_rust_manifest.lib");
    std::fs::write(&path, resource)
        .unwrap_or_else(|e| panic!("compose-rust: cannot write {}: {e}", path.display()));
    println!("cargo:rustc-link-search=native={}", out_dir.display());
    println!("cargo:rustc-link-lib=dylib=compose_rust_manifest");
}

/// Where downloads are cached. This is a property of the machine running the build, not
/// of the target being built for, so it reads the host's own environment.
fn cache_root() -> Option<PathBuf> {
    if let Some(dir) = std::env::var_os(CACHE_DIR_ENV) {
        return Some(PathBuf::from(dir));
    }
    default_cache_root(
        std::env::var_os("HOME").map(PathBuf::from).as_deref(),
        std::env::var_os("LOCALAPPDATA")
            .map(PathBuf::from)
            .as_deref(),
        cfg!(windows),
    )
}

/// One GET, with whatever this machine already has to make it with.
///
/// No HTTP client in `build-dependencies`: that would put a TLS stack and its tree into
/// every consumer's build for two downloads that happen once per version. `curl` ships
/// with macOS, with Windows since 10 1803, and with nearly every Linux image; `wget`
/// covers the images that leave curl out.
fn fetch(url: &str, destination: &Path) -> Result<(), FetchError> {
    match which("curl") {
        true => curl(url, destination),
        false if which("wget") => wget(url, destination),
        false => Err(FetchError::Unreachable(
            "neither curl nor wget is on PATH".to_string(),
        )),
    }
}

fn which(program: &str) -> bool {
    let finder = if cfg!(windows) { "where" } else { "which" };
    Command::new(finder)
        .arg(program)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .is_ok_and(|status| status.success())
}

fn curl(url: &str, destination: &Path) -> Result<(), FetchError> {
    // --location because a release download is a redirect to object storage, and
    // --write-out because the status code is the difference between "this platform has no
    // artifact" and "something is wrong", and curl otherwise reports both as exit 22.
    let output = Command::new("curl")
        .args(["--silent", "--show-error", "--location"])
        .args(["--connect-timeout", "30", "--retry", "2"])
        .arg("--output")
        .arg(destination)
        .args(["--write-out", "%{http_code}"])
        .arg(url)
        .output()
        .map_err(|error| FetchError::Unreachable(format!("could not run curl: {error}")))?;

    if !output.status.success() {
        let detail = String::from_utf8_lossy(&output.stderr).trim().to_string();
        let code = output.status.code().unwrap_or(-1);
        // 6 is an unresolved host, 7 a refused connection, 28 a timeout: all of them mean
        // the request never got an answer, which is the case worth telling someone how to
        // work around without a network.
        return Err(if matches!(code, 6 | 7 | 28) {
            FetchError::Unreachable(if detail.is_empty() {
                format!("curl exited {code}")
            } else {
                detail
            })
        } else {
            FetchError::Failed(format!("curl exited {code}: {detail}"))
        });
    }

    match String::from_utf8_lossy(&output.stdout).trim() {
        "200" => Ok(()),
        "404" => Err(FetchError::NotFound),
        code => Err(FetchError::Failed(format!("the server answered {code}"))),
    }
}

fn wget(url: &str, destination: &Path) -> Result<(), FetchError> {
    let output = Command::new("wget")
        .args(["--quiet", "--timeout=30", "--tries=2"])
        .arg("--output-document")
        .arg(destination)
        .arg(url)
        .output()
        .map_err(|error| FetchError::Unreachable(format!("could not run wget: {error}")))?;

    if output.status.success() {
        return Ok(());
    }
    let detail = String::from_utf8_lossy(&output.stderr).trim().to_string();
    let code = output.status.code().unwrap_or(-1);
    // wget's exit codes stop at "server error response" and never say which one, so a
    // missing artifact cannot be told from a failing server here. The failure message
    // prints the address for that reason: opening it answers the question in one click.
    Err(match code {
        4 => FetchError::Unreachable(format!("wget could not reach the network: {detail}")),
        _ => FetchError::Failed(format!("wget exited {code}: {detail}")),
    })
}

/// The Android renderer's Kotlin, copied into the Gradle project that is building this.
///
/// Android is the one platform where the Kotlin cannot travel as a compiled artifact. The
/// desktop ships a native-image shared library and iOS a Kotlin/Native archive; Android
/// runs on ART, so the Kotlin is compiled by the application's own Gradle build and has
/// to be there in source form when it runs. dx's template accepts Maven coordinates and
/// nothing else for dependencies, so handing it a compiled library is not possible even
/// if one existed.
///
/// `COMPOSE_RUST_ANDROID_KOTLIN_DIR` says where the Gradle project's Kotlin source
/// directory is. dx sets it, or a person building by hand does. Without it this does
/// nothing and says so once: a cargo build of the crate on its own is a perfectly
/// ordinary thing to do and is not the moment to fail.
fn unpack_android_kotlin() {
    println!("cargo:rerun-if-env-changed={ANDROID_KOTLIN_DIR_ENV}");
    println!("cargo:rerun-if-env-changed={DX_KOTLIN_DIR_ENV}");
    let Some((destination, package)) = android_gradle_kotlin() else {
        println!(
            "cargo:warning=compose-rust: neither {ANDROID_KOTLIN_DIR_ENV} nor \
             {DX_KOTLIN_DIR_ENV} is set, so the renderer's Kotlin was not unpacked. An \
             Android application needs it in its own source directory, because ART \
             compiles it rather than us."
        );
        return;
    };
    let staged = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join(ANDROID_KOTLIN_DIR);
    if !staged.is_dir() {
        panic!(
            "\n\ncompose-rust: the Android Kotlin is missing from this copy of the \
             crate.\n\nIt should be at {}. A checkout regenerates it with \
             scripts/stage-android-kotlin.sh; a published crate carries it.\n\n",
            staged.display()
        );
    }
    println!("cargo:rerun-if-changed={}", staged.display());
    if let Err(error) = copy_tree(&staged, &destination) {
        panic!(
            "\n\ncompose-rust: could not put the renderer's Kotlin into {}: {error}\n\n",
            destination.display()
        );
    }
    place_android_webview(&destination, &staged);
    place_android_web_screen(&destination);
    write_android_activity(&destination, package);
    add_compose_to_gradle(&destination);
    add_notification_permission(&destination);
}

/// Declares the web screen's Activity in the application's manifest when the `webview` feature
/// is on, and takes it out when it is off. The same pass lets the page of a web screen come
/// over plain HTTP from every name this device has for itself: Android refuses plain HTTP
/// otherwise, and the CLI's network rules allow it for `127.0.0.1` alone.
///
/// The files are the ones the CLI generates beside the Kotlin source root. Rules that are not in
/// the CLI's form are the application's own and are left as they are.
fn place_android_web_screen(destination: &Path) {
    let Some(main_dir) = destination.parent() else {
        return;
    };
    let on = std::env::var_os("CARGO_FEATURE_WEBVIEW").is_some();
    type Edit = fn(&str, bool) -> Option<String>;
    let edits: [(&str, Edit); 2] = [
        (
            "AndroidManifest.xml",
            renderer_dir::with_web_screen_activity,
        ),
        (
            "res/xml/network_security_config.xml",
            renderer_dir::with_loopback_cleartext,
        ),
    ];
    for (file, edit) in edits {
        let path = main_dir.join(file);
        println!("cargo:rerun-if-changed={}", path.display());
        let Ok(text) = std::fs::read_to_string(&path) else {
            continue;
        };
        let Some(text) = edit(&text, on) else {
            continue;
        };
        if let Err(error) = std::fs::write(&path, text) {
            panic!(
                "\n\ncompose-rust: could not update {}: {error}\n\n",
                path.display()
            );
        }
    }
}

/// Puts the renderer's web content into the application's sources when the `webview` feature
/// is on, and takes it out when it is off: the files staged beside the Kotlin
/// (`android-kotlin-webview`) go over it, the webview's `WebViewInstall.kt` in place of the one
/// that installs nothing, and the toolkit's Android webview goes into the Gradle build. Without
/// the feature the application's sources and build name no webview, and a `WebView` node draws
/// its fallback and reports WebViewUnavailable.
fn place_android_webview(destination: &Path, staged: &Path) {
    let webview_staged = staged.with_file_name(format!("{ANDROID_KOTLIN_DIR}-webview"));
    println!("cargo:rerun-if-changed={}", webview_staged.display());
    let on = std::env::var_os("CARGO_FEATURE_WEBVIEW").is_some();
    if on {
        if let Err(error) = copy_tree(&webview_staged, destination) {
            panic!(
                "\n\ncompose-rust: could not put the renderer's web content into {}: {error}\n\n",
                destination.display()
            );
        }
    } else if let Ok(entries) = std::fs::read_dir(webview_staged.join("bridge")) {
        // A build with the feature before this one left its files; the no-webview
        // WebViewInstall.kt was already copied back over its own.
        for entry in entries.flatten() {
            if entry.file_name() != "WebViewInstall.kt" {
                let _ = std::fs::remove_file(destination.join("bridge").join(entry.file_name()));
            }
        }
    }
    let Some(module_dir) = destination
        .parent()
        .and_then(Path::parent)
        .and_then(Path::parent)
    else {
        return;
    };
    let module_path = module_dir.join("build.gradle.kts");
    let Ok(module) = std::fs::read_to_string(&module_path) else {
        return;
    };
    let text = if on {
        renderer_dir::with_android_dependencies(
            &module,
            &renderer_dir::ANDROID_WEBVIEW_DEPENDENCIES,
        )
    } else {
        renderer_dir::without_android_dependencies(
            &module,
            &renderer_dir::ANDROID_WEBVIEW_DEPENDENCIES,
        )
    };
    let Some(text) = text else {
        return;
    };
    if let Err(error) = std::fs::write(&module_path, text) {
        panic!(
            "\n\ncompose-rust: could not update {}: {error}\n\n",
            module_path.display()
        );
    }
}

/// Declares the notification permission in the application's generated manifest.
///
/// Android 13 and later show a notification only for an application that both declares
/// `POST_NOTIFICATIONS` and was granted it at run time. The renderer asks at run time; the
/// declaration has to be in the manifest, and the renderer travels as source with no
/// manifest of its own to merge, so it goes into the application's. The manifest sits beside
/// the Kotlin source root, `<module>/src/main/AndroidManifest.xml`.
///
/// The same pass tells the generated Activity to resize for the keyboard rather than pan
/// (`windowSoftInputMode="adjustResize"`), for the same reason: there is no manifest of the
/// renderer's own to carry it.
///
/// With the `android-multi-instance` feature the same pass declares that the system UI may
/// start the Activity as another instance, which is what lets a window torn off a
/// multi-window application open in split screen or a desktop window. It is a feature
/// because the build cannot see whether the application calls `LaunchBuilder::windows()`,
/// and a one-window application should not be started twice by the system.
///
/// A manifest that already says all of it, or that is not where the CLI puts one, is left
/// as it is.
fn add_notification_permission(destination: &Path) {
    let Some(main_dir) = destination.parent() else {
        return;
    };
    let manifest_path = main_dir.join("AndroidManifest.xml");
    println!("cargo:rerun-if-changed={}", manifest_path.display());
    let Ok(manifest) = std::fs::read_to_string(&manifest_path) else {
        return;
    };
    let multi_instance = std::env::var_os("CARGO_FEATURE_ANDROID_MULTI_INSTANCE").is_some();
    let mut text = manifest.clone();
    if let Some(permitted) = renderer_dir::with_notification_permission(&text) {
        text = permitted;
    }
    // The window resizes for the keyboard rather than sliding up under it, so the page
    // can stop above the keyboard and the bars keep their place.
    if let Some(resized) = renderer_dir::with_keyboard_resize(&text) {
        text = resized;
    }
    if multi_instance {
        if let Some(declared) = renderer_dir::with_multi_instance(&text) {
            text = declared;
        }
    }
    if text == manifest {
        return;
    }
    if let Err(error) = std::fs::write(&manifest_path, text) {
        panic!(
            "\n\ncompose-rust: could not update the application's manifest at {}: \
             {error}\n\n",
            manifest_path.display()
        );
    }
}

/// Puts Compose into the application module's generated build file.
///
/// `destination` is the Gradle source root, so the module's own directory is three levels
/// above it: `<module>/src/main/kotlin`. The CLI regenerates both files on every build, so
/// this runs every time rather than once, and it runs before Gradle does because the
/// project is written before this crate is compiled.
///
/// A project that does not look like the one the CLI generates is left alone. Someone
/// building by hand has their own build file and it is not this crate's to rewrite.
fn add_compose_to_gradle(destination: &Path) {
    let Some(module_dir) = destination
        .parent()
        .and_then(Path::parent)
        .and_then(Path::parent)
    else {
        return;
    };
    let module_path = module_dir.join("build.gradle.kts");
    let Some(root_dir) = module_dir.parent() else {
        return;
    };
    let root_path = root_dir.join("build.gradle.kts");
    // The application's tooling regenerates both files on every build, so the build has
    // to run again whenever they change or a rebuild would leave them as the template
    // wrote them and nothing would compile against Compose.
    println!("cargo:rerun-if-changed={}", module_path.display());
    println!("cargo:rerun-if-changed={}", root_path.display());
    let (Ok(module), Ok(root)) = (
        std::fs::read_to_string(&module_path),
        std::fs::read_to_string(&root_path),
    ) else {
        return;
    };
    let Some((module_text, root_text)) = renderer_dir::with_compose(&module, &root) else {
        return;
    };
    for (path, text) in [(module_path, Some(module_text)), (root_path, root_text)] {
        let Some(text) = text else { continue };
        if let Err(error) = std::fs::write(&path, text) {
            panic!(
                "\n\ncompose-rust: could not put Compose into {}: {error}\n\n",
                path.display()
            );
        }
    }
}

fn android_gradle_kotlin() -> Option<(PathBuf, Option<String>)> {
    println!("cargo:rerun-if-env-changed={ANDROID_PACKAGE_ENV}");
    println!("cargo:rerun-if-env-changed={DX_PACKAGE_ENV}");
    let read = |name: &str| std::env::var(name).ok();
    renderer_dir::android_gradle_kotlin(
        read(ANDROID_KOTLIN_DIR_ENV).as_deref(),
        read(ANDROID_PACKAGE_ENV).as_deref(),
        read(DX_KOTLIN_DIR_ENV).as_deref(),
        read(DX_PACKAGE_ENV).as_deref(),
    )
}

/// The Activity the application starts at, in the package its own tooling expects.
///
/// Generated rather than shipped. The tooling fixes the package a generated project uses
/// and writes the application id into a build config alias, so an Activity handed over as
/// a static file would sit in the wrong package and never be found. The one the renderer
/// carries is in this crate's own package, which is right for this repository's own
/// application and wrong for everyone else's.
///
/// `COMPOSE_RUST_ANDROID_PACKAGE` names the package. Without it nothing is written,
/// which is what a project supplying its own Activity wants: it has one already, and a
/// second in the same package would not compile.
fn write_android_activity(destination: &Path, package: Option<String>) {
    let Some(package) = package else {
        return;
    };
    // Into the package's own directory, which is where the Kotlin compiler looks for it
    // and where dx put the one it generates. Ours replaces that one: dx writes an Activity
    // that extends wry's, and there is no webview in this application to extend it with.
    let mut path = destination.to_path_buf();
    for component in package.split('.') {
        path = path.join(component);
    }
    if let Err(error) = std::fs::create_dir_all(&path) {
        panic!(
            "\n\ncompose-rust: could not make {} for the generated Activity: \
             {error}\n\n",
            path.display()
        );
    }
    let path = path.join("MainActivity.kt");
    // The file name of the application's own cdylib, without the `lib` prefix and the
    // extension. It is the application's to choose and its tooling knows it, so the
    // Activity carries the answer rather than the runtime guessing at one.
    println!("cargo:rerun-if-env-changed={DX_LIBRARY_ENV}");
    let library = std::env::var(DX_LIBRARY_ENV).unwrap_or_else(|_| "main".to_owned());
    let source = format!(
        r#"// Generated by compose-rust. DO NOT EDIT.
//
// The Android host. Kotlin owns the process and the frame loop: this Activity puts a
// ComposeView on screen and the interpreter draws the Host's tree inside it. Rust runs as
// a cdylib in the same process and never starts a loop of its own.
//
// The Host outlives the Activity, so a configuration change recomposes and nothing else.
package {package}

import android.content.Intent
import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import dev.darkpyonix.composerust.foundation.LocalNativeViewWindow
import dev.darkpyonix.composerust.foundation.LocalOsMenuPresenter
import dev.darkpyonix.composerust.runtime.AndroidFramePhases
import dev.darkpyonix.composerust.runtime.ComposeRustContent
import dev.darkpyonix.composerust.ui.platform.AndroidActivityWindow
import dev.darkpyonix.composerust.ui.platform.AndroidFrameClockReport
import dev.darkpyonix.composerust.ui.platform.AndroidNativeViewWindow
import dev.darkpyonix.composerust.ui.platform.AndroidMedia
import dev.darkpyonix.composerust.ui.platform.AndroidNotifications
import dev.darkpyonix.composerust.ui.platform.AndroidOsMenuPresenter
import dev.darkpyonix.composerust.ui.platform.AndroidWindowBackend
import dev.darkpyonix.composerust.ui.platform.ComposeRustRuntime
import dev.darkpyonix.composerust.ui.platform.ServeWindowFrames
import dev.darkpyonix.composerust.ui.platform.installStorageLocation
import dev.darkpyonix.composerust.ui.platform.installSystemChrome
import dev.darkpyonix.composerust.ui.platform.installZoomLevelStore

class MainActivity : ComponentActivity() {{
    // Registered before the Activity starts, which is the only time the platform allows.
    // The prompt is shown when the application first posts or asks.
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {{
            AndroidNotifications.permissionAnswered()
        }}

    private var nativeViews: AndroidNativeViewWindow? = null
    private var activityWindow: AndroidActivityWindow? = null
    private var windowNodeId: Int = 0
    private var osMenus: AndroidOsMenuPresenter? = null

    override fun onCreate(savedInstanceState: Bundle?) {{
        // The window draws under the system's strips with nothing of the system's own
        // over them, and the renderer decides whether the clock and the gesture bar are
        // dark or light against what it drew.
        installSystemChrome(this)
        // Where the application's zoom level is kept between runs: its own preferences.
        installZoomLevelStore(this)
        // Where the application's storage lives: its own files directory, which only a
        // Context knows, so the Host hears it from here.
        installStorageLocation(this)
        // The media players: MediaPlayer and the media session.
        AndroidMedia.install(this)
        super.onCreate(savedInstanceState)
        ComposeRustRuntime.load("{library}")
        // Before the Host: a press on a notification that started this process is in the
        // intent, and it is the Host's first event once the Host exists.
        AndroidNotifications.install(this) {{
            notificationPermission.launch("android.permission.POST_NOTIFICATIONS")
        }}
        AndroidNotifications.handle(intent)
        // A launch that asks for the frame clock check tells the Host before the Host exists.
        AndroidFrameClockReport.prepare(intent)
        // And one that asks for a frame-phase trace names its file before the Host starts,
        // which is when the Host reads it.
        AndroidFramePhases.prepare(this)
        ComposeRustRuntime.created(this)
        val host = ComposeRustRuntime.host()
        val requestedNodeId = savedInstanceState?.getInt(AndroidWindowBackend.EXTRA_WINDOW_NODE_ID, 0)
            ?: intent.getIntExtra(AndroidWindowBackend.EXTRA_WINDOW_NODE_ID, 0)
        // The process that issued that id. One that died left ids this process never issued.
        val carriedProcess = savedInstanceState?.getLong(AndroidWindowBackend.EXTRA_WINDOW_PROCESS, 0L)
            ?: intent.getLongExtra(AndroidWindowBackend.EXTRA_WINDOW_PROCESS, 0L)
        val restoreKey = intent.getStringExtra(AndroidWindowBackend.EXTRA_WINDOW_RESTORE_KEY) ?: ""
        val boundWindow = ComposeRustRuntime.attachActivity(this, requestedNodeId, restoreKey, carriedProcess)
        activityWindow = boundWindow
        windowNodeId = boundWindow?.nodeId ?: requestedNodeId
        // Back closes a window of its own (one the renderer opened, a torn-off one, or one
        // revived from recents) by asking the application. Such a window is the root of its
        // own document task, so the task root cannot tell it apart from the first window;
        // the intent can, because only the renderer's own launches carry these extras, and
        // the intent survives recreation and process death.
        val launchedAsWindow = intent.hasExtra(AndroidWindowBackend.EXTRA_WINDOW_NODE_ID) ||
            intent.hasExtra(AndroidWindowBackend.EXTRA_WINDOW_RESTORE_KEY)
        if (windowNodeId != 0 && launchedAsWindow) {{
            onBackPressedDispatcher.addCallback(
                this,
                object : OnBackPressedCallback(true) {{
                    override fun handleOnBackPressed() {{
                        activityWindow?.backPressed()
                    }}
                }},
            )
        }}
        ComposeRustRuntime.attached()
        val root = FrameLayout(this)
        val view = ComposeView(this)
        val slotWindow = AndroidNativeViewWindow(root)
        val menuPresenter = AndroidOsMenuPresenter(root)
        nativeViews = slotWindow
        osMenus = menuPresenter
        val renderedNodeId = windowNodeId
        val windowFrames = boundWindow?.frames
        view.setContent {{
            // The whole window. Where the system bars are is the renderer's to decide:
            // a bar that opens the tree grows up into the status bar and a navigation
            // grows down into the gesture bar, and whatever is left over is kept off the
            // page there.
            CompositionLocalProvider(
                LocalNativeViewWindow provides slotWindow,
                LocalOsMenuPresenter provides menuPresenter,
            ) {{
                // One window of several serves no frames itself: its clock answers the
                // process's one driver from this content's frames.
                ServeWindowFrames(windowFrames)
                ComposeRustContent(host, Modifier.fillMaxSize(), windowNodeId = renderedNodeId)
            }}
        }}
        root.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)
    }}

    override fun onSaveInstanceState(outState: Bundle) {{
        super.onSaveInstanceState(outState)
        if (windowNodeId != 0) {{
            outState.putInt(AndroidWindowBackend.EXTRA_WINDOW_NODE_ID, windowNodeId)
            outState.putLong(AndroidWindowBackend.EXTRA_WINDOW_PROCESS, ComposeRustRuntime.processToken)
        }}
    }}

    override fun onWindowFocusChanged(hasFocus: Boolean) {{
        super.onWindowFocusChanged(hasFocus)
        activityWindow?.focusChanged(hasFocus)
        nativeViews?.windowFocusChanged(hasFocus)
    }}

    override fun onStart() {{
        super.onStart()
        ComposeRustRuntime.start()
    }}

    override fun onStop() {{
        ComposeRustRuntime.stop()
        super.onStop()
    }}

    // A press on a notification while this Activity is already running.
    override fun onNewIntent(intent: Intent) {{
        super.onNewIntent(intent)
        AndroidNotifications.handle(intent)
    }}

    override fun onDestroy() {{
        if (isFinishing && !isChangingConfigurations) {{
            activityWindow?.closedBySystem()
        }}
        activityWindow = null
        osMenus?.close()
        osMenus = null
        // Its web views go with it, before the slot lets go of its handle.
        ComposeRustRuntime.windowClosing(nativeViews)
        nativeViews?.close()
        nativeViews = null
        // The process may stay without an Activity, and a worker's notification still has
        // to go out from it.
        ComposeRustRuntime.detached()
        super.onDestroy()
    }}
}}
"#
    );
    if let Err(error) = std::fs::write(&path, source) {
        panic!(
            "\n\ncompose-rust: could not write the Activity to {}: {error}\n\n",
            path.display()
        );
    }
}

/// Every file under `from`, into the same shape under `to`.
/// Stops the build when the renderer was generated from a different schema than this
/// crate.
///
/// The two sides check this at the first boundary call and that check works, but it runs
/// at run time: the program builds, starts, opens a window and draws nothing, and the
/// report comes back as a white window rather than as two artifacts that do not match.
/// Both numbers are already on disk while there is still a build to stop.
/// Stops the build when the renderer found was not built the way the `webview` feature asks.
fn check_webview_agreement(lib_dir: &Path, webview: bool) {
    println!(
        "cargo:rerun-if-changed={}",
        lib_dir
            .join("..")
            .join(renderer_dir::RENDERER_FEATURES_FILE)
            .display()
    );
    if let Some(message) = renderer_dir::webview_mismatch_message(lib_dir, webview) {
        panic!("\n\n{message}\n\n");
    }
}

fn check_schema_agreement(lib_dir: &Path) {
    let renderer_hash = read_hash(&lib_dir.join("..").join("schema-hash.txt"))
        .or_else(|| read_hash(&lib_dir.join("schema-hash.txt")));
    let ours = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("schema-hash.txt");
    println!("cargo:rerun-if-changed={}", ours.display());
    let crate_hash = read_hash(&ours);
    match renderer_dir::schema_agreement(renderer_hash.as_deref(), crate_hash.as_deref()) {
        renderer_dir::SchemaAgreement::Same => {}
        // A distribution published before renderers began carrying their schema hash. It
        // may match and it may not, and the first anyone knows either way is a window that
        // opens and stays empty, which has been reported as several other things. Saying
        // so here costs a line and saves that.
        renderer_dir::SchemaAgreement::Unknown => println!(
            "cargo:warning=compose-rust: the renderer at {} does not say which schema it \
             was built from, so this build cannot tell whether the two agree. If the \
             window comes up empty, that is why: use a renderer built from this source \
             tree, or set COMPOSE_RUST_RENDERER_DIR to one.",
            lib_dir.display()
        ),
        renderer_dir::SchemaAgreement::Different {
            renderer,
            crate_hash,
        } => panic!(
            "\n\ncompose-rust: this renderer was generated from a different schema than \
             this crate.\n\n  renderer: {renderer}\n  crate:    {crate_hash}\n\nA program \
             built from the two would compile, start, open a window and draw nothing, \
             because the first call across the boundary is refused.\n\nThe renderer at \
             {} is the one to replace. A renderer named by COMPOSE_RUST_RENDERER_DIR, \
             DXC_MACOS_NATIVE_LIB or DXC_LINUX_NATIVE_LIB, or built in this checkout, is \
             used as it is: build it again from this tree, or unset the variable (or remove \
             the checkout's renderer build) and the build looks up the renderer published \
             for this crate's schema by itself.\n\n",
            lib_dir.display()
        ),
    }
}

fn read_hash(path: &Path) -> Option<String> {
    std::fs::read_to_string(path)
        .ok()
        .map(|value| value.trim().to_owned())
        .filter(|value| !value.is_empty())
}

fn copy_tree(from: &Path, to: &Path) -> std::io::Result<()> {
    std::fs::create_dir_all(to)?;
    for entry in std::fs::read_dir(from)? {
        let entry = entry?;
        let target = to.join(entry.file_name());
        if entry.file_type()?.is_dir() {
            copy_tree(&entry.path(), &target)?;
        } else {
            std::fs::copy(entry.path(), &target)?;
        }
    }
    Ok(())
}
