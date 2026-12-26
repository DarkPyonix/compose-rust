//! The command line.

use std::path::PathBuf;

pub const USAGE: &str = "\
usage: compose-rust-ios [build] [options]
       compose-rust-ios run <App.app> [options]

build: bundles the application crate for iOS
  --manifest-path <Cargo.toml>  the application crate (default: ./Cargo.toml)
  --target sim|device           the simulator (aarch64-apple-ios-sim, default) or a device
                                (aarch64-apple-ios)
  --release                     build with the release profile
  --ipa                         also write <name>.ipa from the signed bundle
  --renderer <path>             use this renderer (an .xcframework, or a directory holding
                                libcompose_rust_renderer.a and schema-hash.txt) instead of
                                downloading one
  --sign-command <command>      sign by running <command> <path to .app> instead

run: installs a bundle on a simulator, launches it and waits for its first frame
  --device <name>               the simulator (default: the first iPhone of the newest iOS
                                runtime); made if no device has that name
  --runtime <version>           the iOS runtime, such as 18.2 (default: the newest)
  --env KEY=VALUE               passed to the application, repeatable
  --arg <value>                 a launch argument, repeatable
  --screenshot <path>           a screenshot once the first frame is drawn
  --screenshot-every <ms>       with --frames, several screenshots this far apart
  --frames <n>                  how many screenshots
  --timeout <seconds>           how long to wait for the first frame (default 180)
  --expect-mark <name>          a mark the application must print, repeatable
  --allow-protocol-error        do not fail on a protocol error
  --keep-running                leave the application and the simulator running
  --erase                       erase the simulator before installing
  --out <dir>                   where the logs, screenshots and result.json go
                                (default: target/compose-rust-ios/run/<time>/)

exit codes of run: 0 passed, 1 an assertion failed, 2 timed out, 3 the application died,
4 the environment is missing something (Xcode, a runtime, a device)
";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Target {
    Simulator,
    Device,
}

impl Target {
    pub fn triple(self) -> &'static str {
        match self {
            Target::Simulator => "aarch64-apple-ios-sim",
            Target::Device => "aarch64-apple-ios",
        }
    }

    /// The SDK name `xcrun --sdk` and `actool --platform` take.
    pub fn sdk(self) -> &'static str {
        match self {
            Target::Simulator => "iphonesimulator",
            Target::Device => "iphoneos",
        }
    }

    /// `CFBundleSupportedPlatforms`.
    pub fn plist_platform(self) -> &'static str {
        match self {
            Target::Simulator => "iPhoneSimulator",
            Target::Device => "iPhoneOS",
        }
    }

    /// The suffix of clang's `-target arm64-apple-ios<version><suffix>`.
    pub fn clang_suffix(self) -> &'static str {
        match self {
            Target::Simulator => "-simulator",
            Target::Device => "",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BuildArgs {
    pub manifest_path: PathBuf,
    pub target: Target,
    pub release: bool,
    pub ipa: bool,
    pub renderer: Option<PathBuf>,
    pub sign_command: Option<String>,
}

impl Default for BuildArgs {
    fn default() -> Self {
        BuildArgs {
            manifest_path: PathBuf::from("Cargo.toml"),
            target: Target::Simulator,
            release: false,
            ipa: false,
            renderer: None,
            sign_command: None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RunArgs {
    pub app: PathBuf,
    pub device: Option<String>,
    pub runtime: Option<String>,
    pub env: Vec<(String, String)>,
    pub args: Vec<String>,
    pub screenshot: Option<PathBuf>,
    pub screenshot_every_ms: Option<u64>,
    pub frames: u32,
    pub timeout_seconds: u64,
    pub expect_marks: Vec<String>,
    pub allow_protocol_error: bool,
    pub keep_running: bool,
    pub erase: bool,
    pub out: Option<PathBuf>,
}

impl RunArgs {
    fn new(app: PathBuf) -> Self {
        RunArgs {
            app,
            device: None,
            runtime: None,
            env: Vec::new(),
            args: Vec::new(),
            screenshot: None,
            screenshot_every_ms: None,
            frames: 1,
            timeout_seconds: 180,
            expect_marks: Vec::new(),
            allow_protocol_error: false,
            keep_running: false,
            erase: false,
            out: None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Command {
    Build(BuildArgs),
    Run(RunArgs),
    Help,
}

/// Parses the arguments after the program name.
pub fn parse(arguments: &[String]) -> Result<Command, String> {
    let mut rest = arguments;
    match rest.first().map(String::as_str) {
        Some("-h") | Some("--help") | Some("help") => return Ok(Command::Help),
        Some("run") => return parse_run(&rest[1..]),
        Some("build") => rest = &rest[1..],
        _ => {}
    }
    parse_build(rest)
}

fn value<'a>(
    flag: &str,
    iter: &mut impl Iterator<Item = &'a String>,
) -> Result<&'a String, String> {
    iter.next().ok_or_else(|| format!("{flag} needs a value"))
}

fn number<T: std::str::FromStr>(flag: &str, text: &str) -> Result<T, String> {
    text.parse()
        .map_err(|_| format!("{flag} wants a whole number, not {text:?}"))
}

fn parse_build(arguments: &[String]) -> Result<Command, String> {
    let mut build = BuildArgs::default();
    let mut iter = arguments.iter();
    while let Some(argument) = iter.next() {
        match argument.as_str() {
            "--manifest-path" => build.manifest_path = PathBuf::from(value(argument, &mut iter)?),
            "--target" => {
                build.target = match value(argument, &mut iter)?.as_str() {
                    "sim" | "simulator" | "aarch64-apple-ios-sim" => Target::Simulator,
                    "device" | "aarch64-apple-ios" => Target::Device,
                    other => {
                        return Err(format!("--target is sim or device, not {other:?}"));
                    }
                }
            }
            "--release" => build.release = true,
            "--ipa" => build.ipa = true,
            "--renderer" => build.renderer = Some(PathBuf::from(value(argument, &mut iter)?)),
            "--sign-command" => build.sign_command = Some(value(argument, &mut iter)?.clone()),
            "-h" | "--help" => return Ok(Command::Help),
            other => return Err(format!("unknown argument {other:?} for build")),
        }
    }
    Ok(Command::Build(build))
}

fn parse_run(arguments: &[String]) -> Result<Command, String> {
    let mut app = None;
    let mut run = RunArgs::new(PathBuf::new());
    let mut iter = arguments.iter();
    while let Some(argument) = iter.next() {
        match argument.as_str() {
            "--device" => run.device = Some(value(argument, &mut iter)?.clone()),
            "--runtime" => run.runtime = Some(value(argument, &mut iter)?.clone()),
            "--env" => {
                let pair = value(argument, &mut iter)?;
                let (key, val) = pair
                    .split_once('=')
                    .ok_or_else(|| format!("--env wants KEY=VALUE, not {pair:?}"))?;
                if key.is_empty() {
                    return Err(format!("--env wants KEY=VALUE, not {pair:?}"));
                }
                run.env.push((key.to_owned(), val.to_owned()));
            }
            "--arg" => run.args.push(value(argument, &mut iter)?.clone()),
            "--screenshot" => run.screenshot = Some(PathBuf::from(value(argument, &mut iter)?)),
            "--screenshot-every" => {
                run.screenshot_every_ms = Some(number(argument, value(argument, &mut iter)?)?)
            }
            "--frames" => run.frames = number(argument, value(argument, &mut iter)?)?,
            "--timeout" => run.timeout_seconds = number(argument, value(argument, &mut iter)?)?,
            "--expect-mark" => run.expect_marks.push(value(argument, &mut iter)?.clone()),
            "--allow-protocol-error" => run.allow_protocol_error = true,
            "--keep-running" => run.keep_running = true,
            "--erase" => run.erase = true,
            "--out" => run.out = Some(PathBuf::from(value(argument, &mut iter)?)),
            "-h" | "--help" => return Ok(Command::Help),
            other if other.starts_with('-') => {
                return Err(format!("unknown argument {other:?} for run"));
            }
            other => {
                if app.is_some() {
                    return Err(format!("run takes one .app, and {other:?} is a second"));
                }
                app = Some(PathBuf::from(other));
            }
        }
    }
    run.app = app.ok_or("run needs the path of an .app")?;
    if run.frames == 0 {
        return Err("--frames is at least 1".into());
    }
    if run.frames > 1 && run.screenshot_every_ms.is_none() {
        return Err("--frames above 1 needs --screenshot-every <ms>".into());
    }
    if (run.frames > 1 || run.screenshot_every_ms.is_some()) && run.screenshot.is_none() {
        return Err("--frames and --screenshot-every need --screenshot <path>".into());
    }
    if run.timeout_seconds == 0 {
        return Err("--timeout is at least 1 second".into());
    }
    Ok(Command::Run(run))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn strings(list: &[&str]) -> Vec<String> {
        list.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn fr94_build_is_the_default_and_reads_every_option() {
        assert_eq!(parse(&[]).unwrap(), Command::Build(BuildArgs::default()));
        let parsed = parse(&strings(&[
            "build",
            "--manifest-path",
            "app/Cargo.toml",
            "--target",
            "device",
            "--release",
            "--ipa",
            "--renderer",
            "r.xcframework",
            "--sign-command",
            "fastlane sign",
        ]))
        .unwrap();
        assert_eq!(
            parsed,
            Command::Build(BuildArgs {
                manifest_path: "app/Cargo.toml".into(),
                target: Target::Device,
                release: true,
                ipa: true,
                renderer: Some("r.xcframework".into()),
                sign_command: Some("fastlane sign".into()),
            })
        );
        assert!(parse(&strings(&["--target", "mac"])).is_err());
        assert!(parse(&strings(&["--frobnicate"])).is_err());
    }

    #[test]
    fn fr95_run_reads_every_option() {
        let parsed = parse(&strings(&[
            "run",
            "A.app",
            "--device",
            "iPhone 16",
            "--runtime",
            "18.2",
            "--env",
            "A=1=2",
            "--arg",
            "-x",
            "--screenshot",
            "s.png",
            "--screenshot-every",
            "250",
            "--frames",
            "4",
            "--timeout",
            "30",
            "--expect-mark",
            "ready",
            "--allow-protocol-error",
            "--keep-running",
            "--erase",
            "--out",
            "o",
        ]))
        .unwrap();
        let Command::Run(run) = parsed else {
            panic!("not a run")
        };
        assert_eq!(run.app, PathBuf::from("A.app"));
        assert_eq!(run.device.as_deref(), Some("iPhone 16"));
        assert_eq!(run.runtime.as_deref(), Some("18.2"));
        assert_eq!(run.env, vec![("A".into(), "1=2".into())]);
        assert_eq!(run.args, vec!["-x".to_string()]);
        assert_eq!(run.screenshot_every_ms, Some(250));
        assert_eq!(run.frames, 4);
        assert_eq!(run.timeout_seconds, 30);
        assert_eq!(run.expect_marks, vec!["ready".to_string()]);
        assert!(run.allow_protocol_error && run.keep_running && run.erase);
        assert_eq!(run.out, Some(PathBuf::from("o")));
    }

    #[test]
    fn fr95_run_refuses_what_it_cannot_do() {
        assert!(parse(&strings(&["run"])).is_err());
        assert!(parse(&strings(&["run", "A.app", "B.app"])).is_err());
        assert!(parse(&strings(&["run", "A.app", "--env", "=x"])).is_err());
        assert!(parse(&strings(&["run", "A.app", "--env", "novalue"])).is_err());
        assert!(
            parse(&strings(&[
                "run",
                "A.app",
                "--frames",
                "3",
                "--screenshot",
                "s"
            ]))
            .is_err()
        );
        assert!(
            parse(&strings(&[
                "run",
                "A.app",
                "--frames",
                "2",
                "--screenshot-every",
                "9"
            ]))
            .is_err()
        );
        assert!(parse(&strings(&["run", "A.app", "--timeout", "0"])).is_err());
        assert!(parse(&strings(&["run", "A.app", "--timeout", "soon"])).is_err());
    }
}
