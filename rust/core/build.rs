fn main() {
    let path = "../../common/src/main/java/dev/manhattan/fleet/wire/FleetWire.java";
    println!("cargo:rerun-if-changed={path}");
    let java = std::fs::read_to_string(path).unwrap();
    for key in [
        "RELEASE",
        "POLICY",
        "SCHEMA",
        "CHANNEL_NAMESPACE",
        "CHANNEL_PATH",
        "HELLO",
        "WELCOME",
        "CLIENT_ENGINE",
    ] {
        let rhs = java
            .split_once(&format!("public static final String {key} = "))
            .unwrap()
            .1
            .split(';')
            .next()
            .unwrap();
        let value: String = rhs.split('"').skip(1).step_by(2).collect();
        assert!(!value.is_empty());
        println!("cargo:rustc-env=FLEET_{key}={value}");
    }
    assert!(
        java.contains("int PROTOCOL_VERSION = 5;"),
        "Review Fleet protocol changes"
    );
}
