//! `compose-rust-ios`: see the crate documentation, or `compose-rust-ios --help`.

use compose_rust_ios::args::{self, Command};
use compose_rust_ios::bundle;

fn main() {
    let arguments: Vec<String> = std::env::args().skip(1).collect();
    let code = match args::parse(&arguments) {
        Ok(Command::Help) => {
            print!("{}", args::USAGE);
            0
        }
        Ok(Command::Build(build)) => match bundle::build(&build) {
            Ok(_) => 0,
            Err(failure) => {
                eprintln!("{failure}");
                1
            }
        },
        Ok(Command::Run(_)) => {
            eprintln!("error: run is not part of this build");
            4
        }
        Err(message) => {
            eprintln!("error: {message}");
            eprint!("{}", args::USAGE);
            // For run, a command line it cannot read is the caller's environment, not the
            // application, and the codes of run say so. For build, any failure is 1.
            if arguments.first().map(String::as_str) == Some("run") {
                4
            } else {
                1
            }
        }
    };
    std::process::exit(code);
}
