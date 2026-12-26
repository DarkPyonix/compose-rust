//! What `xcrun simctl list -j` says, and which simulator a run uses.

use serde_json::Value;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Runtime {
    pub identifier: String,
    pub name: String,
    pub version: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Device {
    pub udid: String,
    pub name: String,
    pub state: String,
    pub runtime: String,
}

impl Device {
    pub fn booted(&self) -> bool {
        self.state == "Booted"
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeviceType {
    pub identifier: String,
    pub name: String,
}

fn version_key(version: &str) -> Vec<u64> {
    version.split('.').map(|p| p.parse().unwrap_or(0)).collect()
}

/// The available iOS runtimes, from `simctl list -j runtimes available`.
pub fn runtimes(json: &str) -> Result<Vec<Runtime>, String> {
    let value: Value = serde_json::from_str(json)
        .map_err(|e| format!("simctl's runtime list is not JSON: {e}"))?;
    let list = value["runtimes"]
        .as_array()
        .ok_or("simctl's runtime list has no runtimes")?;
    Ok(list
        .iter()
        .filter(|r| r["isAvailable"].as_bool().unwrap_or(true))
        .filter(|r| {
            r["platform"].as_str() == Some("iOS")
                || r["identifier"]
                    .as_str()
                    .is_some_and(|i| i.contains(".iOS-"))
        })
        .filter_map(|r| {
            Some(Runtime {
                identifier: r["identifier"].as_str()?.to_owned(),
                name: r["name"].as_str().unwrap_or("").to_owned(),
                version: r["version"].as_str()?.to_owned(),
            })
        })
        .collect())
}

/// The available devices of every runtime, from `simctl list -j devices available`.
pub fn devices(json: &str) -> Result<Vec<Device>, String> {
    let value: Value =
        serde_json::from_str(json).map_err(|e| format!("simctl's device list is not JSON: {e}"))?;
    let map = value["devices"]
        .as_object()
        .ok_or("simctl's device list has no devices")?;
    let mut out = Vec::new();
    for (runtime, list) in map {
        for d in list.as_array().into_iter().flatten() {
            if d["isAvailable"].as_bool() == Some(false) {
                continue;
            }
            let (Some(udid), Some(name)) = (d["udid"].as_str(), d["name"].as_str()) else {
                continue;
            };
            out.push(Device {
                udid: udid.to_owned(),
                name: name.to_owned(),
                state: d["state"].as_str().unwrap_or("Shutdown").to_owned(),
                runtime: runtime.clone(),
            });
        }
    }
    Ok(out)
}

/// The device types, from `simctl list -j devicetypes`.
pub fn device_types(json: &str) -> Result<Vec<DeviceType>, String> {
    let value: Value = serde_json::from_str(json)
        .map_err(|e| format!("simctl's device type list is not JSON: {e}"))?;
    let list = value["devicetypes"]
        .as_array()
        .ok_or("simctl's device type list has no devicetypes")?;
    Ok(list
        .iter()
        .filter_map(|t| {
            Some(DeviceType {
                identifier: t["identifier"].as_str()?.to_owned(),
                name: t["name"].as_str()?.to_owned(),
            })
        })
        .collect())
}

/// The runtime a run uses: the one `--runtime` names (its version, or the start of it),
/// or else the newest.
pub fn pick_runtime<'a>(runtimes: &'a [Runtime], wanted: Option<&str>) -> Option<&'a Runtime> {
    let matching = runtimes.iter().filter(|r| match wanted {
        None => true,
        Some(w) => {
            r.version == w
                || r.version.starts_with(&format!("{w}."))
                || r.name == w
                || r.name == format!("iOS {w}")
        }
    });
    matching.max_by(|a, b| version_key(&a.version).cmp(&version_key(&b.version)))
}

/// What to do for a device.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DeviceChoice {
    Existing(Device),
    /// Nothing of that name: make one of this type with this name.
    Create {
        name: String,
        device_type: String,
    },
}

/// The device of `runtime` a run uses: the one named `wanted`, or the first iPhone. When
/// there is none, the device to make: `wanted` of the type of that name, or the last
/// iPhone type simctl lists, which is the newest.
pub fn pick_device(
    devices: &[Device],
    types: &[DeviceType],
    runtime: &Runtime,
    wanted: Option<&str>,
) -> Result<DeviceChoice, String> {
    let mut of_runtime: Vec<&Device> = devices
        .iter()
        .filter(|d| d.runtime == runtime.identifier)
        .collect();
    // A booted device first: using it costs no boot and leaves it as it was found.
    of_runtime.sort_by_key(|d| !d.booted());
    let found = match wanted {
        Some(name) => of_runtime.iter().find(|d| d.name == name),
        None => of_runtime.iter().find(|d| d.name.starts_with("iPhone")),
    };
    if let Some(device) = found {
        return Ok(DeviceChoice::Existing((*device).clone()));
    }
    let device_type = match wanted {
        Some(name) => types.iter().find(|t| t.name == name).ok_or_else(|| {
            format!(
                "no simulator named {name:?} on {} and no device type of that name to make one from",
                runtime.name
            )
        })?,
        None => types
            .iter()
            .rev()
            .find(|t| t.name.starts_with("iPhone"))
            .ok_or_else(|| format!("no iPhone simulator on {} and no iPhone device type", runtime.name))?,
    };
    Ok(DeviceChoice::Create {
        name: device_type.name.clone(),
        device_type: device_type.identifier.clone(),
    })
}

/// The environment `simctl launch` passes on: it hands the application every variable
/// prefixed `SIMCTL_CHILD_`, without the prefix. The renderer's test markers are always on.
pub fn child_env(env: &[(String, String)]) -> Vec<(String, String)> {
    let mut out = vec![(
        "SIMCTL_CHILD_COMPOSE_RUST_TEST_MARKERS".to_owned(),
        "1".to_owned(),
    )];
    for (key, value) in env {
        out.push((format!("SIMCTL_CHILD_{key}"), value.clone()));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const RUNTIMES: &str = r#"{"runtimes": [
        {"identifier": "com.apple.CoreSimulator.SimRuntime.iOS-17-5", "name": "iOS 17.5", "version": "17.5", "platform": "iOS", "isAvailable": true},
        {"identifier": "com.apple.CoreSimulator.SimRuntime.iOS-18-2", "name": "iOS 18.2", "version": "18.2", "platform": "iOS", "isAvailable": true},
        {"identifier": "com.apple.CoreSimulator.SimRuntime.iOS-18-10", "name": "iOS 18.10", "version": "18.10", "platform": "iOS", "isAvailable": false},
        {"identifier": "com.apple.CoreSimulator.SimRuntime.watchOS-11-2", "name": "watchOS 11.2", "version": "11.2", "platform": "watchOS", "isAvailable": true}
    ]}"#;

    const DEVICES: &str = r#"{"devices": {
        "com.apple.CoreSimulator.SimRuntime.iOS-17-5": [
            {"udid": "OLD-IPHONE", "name": "iPhone 15", "state": "Shutdown", "isAvailable": true}
        ],
        "com.apple.CoreSimulator.SimRuntime.iOS-18-2": [
            {"udid": "IPAD", "name": "iPad Air 11-inch (M2)", "state": "Shutdown", "isAvailable": true},
            {"udid": "NEW-IPHONE", "name": "iPhone 16", "state": "Shutdown", "isAvailable": true},
            {"udid": "PRO", "name": "iPhone 16 Pro", "state": "Shutdown", "isAvailable": true}
        ]
    }}"#;

    const TYPES: &str = r#"{"devicetypes": [
        {"identifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-15", "name": "iPhone 15"},
        {"identifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-16", "name": "iPhone 16"},
        {"identifier": "com.apple.CoreSimulator.SimDeviceType.iPad-Air", "name": "iPad Air"}
    ]}"#;

    #[test]
    fn fr95_default_device_is_the_newest_iphone() {
        let runtimes = runtimes(RUNTIMES).unwrap();
        assert_eq!(
            runtimes.len(),
            2,
            "unavailable and non-iOS runtimes are left out"
        );
        let newest = pick_runtime(&runtimes, None).unwrap();
        assert_eq!(newest.version, "18.2");
        let devices = devices(DEVICES).unwrap();
        let types = device_types(TYPES).unwrap();
        match pick_device(&devices, &types, newest, None).unwrap() {
            DeviceChoice::Existing(d) => assert_eq!(d.udid, "NEW-IPHONE"),
            other => panic!("{other:?}"),
        }
        match pick_device(&devices, &types, newest, Some("iPhone 16 Pro")).unwrap() {
            DeviceChoice::Existing(d) => assert_eq!(d.udid, "PRO"),
            other => panic!("{other:?}"),
        }
        let older = pick_runtime(&runtimes, Some("17.5")).unwrap();
        match pick_device(&devices, &types, older, Some("iPhone 16")).unwrap() {
            DeviceChoice::Create { name, device_type } => {
                assert_eq!(name, "iPhone 16");
                assert_eq!(
                    device_type,
                    "com.apple.CoreSimulator.SimDeviceType.iPhone-16"
                );
            }
            other => panic!("{other:?}"),
        }
        assert!(pick_device(&devices, &types, older, Some("Galaxy")).is_err());
        let empty = Runtime {
            identifier: "none".into(),
            name: "iOS 26.0".into(),
            version: "26.0".into(),
        };
        match pick_device(&devices, &types, &empty, None).unwrap() {
            DeviceChoice::Create { name, .. } => assert_eq!(name, "iPhone 16"),
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn fr95_a_booted_device_is_preferred() {
        let json = DEVICES.replace(
            r#""udid": "PRO", "name": "iPhone 16 Pro", "state": "Shutdown""#,
            r#""udid": "PRO", "name": "iPhone 16 Pro", "state": "Booted""#,
        );
        let runtimes = runtimes(RUNTIMES).unwrap();
        let devices = devices(&json).unwrap();
        let choice =
            pick_device(&devices, &[], pick_runtime(&runtimes, None).unwrap(), None).unwrap();
        assert_eq!(
            choice,
            DeviceChoice::Existing(devices.iter().find(|d| d.udid == "PRO").unwrap().clone())
        );
    }

    #[test]
    fn fr95_env_is_passed_with_the_simctl_child_prefix() {
        let env = child_env(&[
            ("API_URL".into(), "http://x".into()),
            ("EMPTY".into(), String::new()),
        ]);
        assert_eq!(
            env,
            vec![
                (
                    "SIMCTL_CHILD_COMPOSE_RUST_TEST_MARKERS".to_owned(),
                    "1".to_owned()
                ),
                ("SIMCTL_CHILD_API_URL".to_owned(), "http://x".to_owned()),
                ("SIMCTL_CHILD_EMPTY".to_owned(), String::new()),
            ]
        );
    }
}
