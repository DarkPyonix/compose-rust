fn main() {
    // The default style is Fluent and follows the system's colours; the comparison is light.
    let config = slint_build::CompilerConfiguration::new().with_style("fluent-light".into());
    slint_build::compile_with_config("ui/app.slint", config).expect("Slint build failed");
}
