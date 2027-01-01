//! The `.wrap` design file: one readable JSON document shared by phone and laptop.
use serde::{Deserialize, Serialize};

pub const CARDS: [&str; 10] = ["link", "data", "screen_time", "battery", "wifi", "storage", "memory", "backup", "transfers", "sensors"];
pub const ACTIONS: [&str; 15] = ["lock", "unlock", "touchpad", "screen", "ring", "send_files", "clipboard", "ping", "usb", "webcam", "tether", "cleaner", "safety", "network", "distance"];

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(default, deny_unknown_fields)]
pub struct Theme {
    pub wrap: u32,
    pub name: String,
    pub mode: String,
    pub accent: String,
    pub background: String,
    pub surface: String,
    pub text: String,
    pub radius: f32,
    pub spacing: f32,
    pub font_scale: f32,
    pub icons: String,
    pub cards: Vec<String>,
    pub actions: Vec<String>,
}

impl Default for Theme {
    fn default() -> Self {
        Theme {
            wrap: 1,
            name: "Default".into(),
            mode: "dark".into(),
            accent: "#F2B544".into(),
            background: "#11161C".into(),
            surface: "#1B232C".into(),
            text: "#EEF1F4".into(),
            radius: 14.0,
            spacing: 12.0,
            font_scale: 1.0,
            icons: "line".into(),
            cards: CARDS.map(String::from).to_vec(),
            actions: ["lock", "unlock", "touchpad", "clipboard", "send_files", "ring"].map(String::from).to_vec(),
        }
    }
}

pub fn parse(text: &str) -> Result<Theme, String> {
    if text.len() > 64 * 1024 {
        return Err("design file is too large".into());
    }
    let t: Theme = serde_json::from_str(text).map_err(|e| format!("not a valid .wrap file: {e}"))?;
    let range = |n: &str, v: f32, lo: f32, hi: f32| {
        if (lo..=hi).contains(&v) { Ok(()) } else { Err(format!("{n} must be between {lo} and {hi}")) }
    };
    if t.wrap != 1 {
        return Err(format!("this design needs a newer app (format {})", t.wrap));
    }
    range("radius", t.radius, 0.0, 40.0)?;
    range("spacing", t.spacing, 4.0, 32.0)?;
    range("font_scale", t.font_scale, 0.8, 1.5)?;
    for (n, c) in [("accent", &t.accent), ("background", &t.background), ("surface", &t.surface), ("text", &t.text)] {
        if c.len() != 7 || !c.starts_with('#') || !c[1..].bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(format!("{n} must be a colour like #F2B544"));
        }
    }
    if !["dark", "light"].contains(&t.mode.as_str()) || !["line", "solid"].contains(&t.icons.as_str()) {
        return Err("mode must be dark or light, icons must be line or solid".into());
    }
    let known = |list: &[String], all: &[&str]| {
        list.iter().enumerate().all(|(i, x)| all.contains(&x.as_str()) && !list[..i].contains(x))
    };
    if !known(&t.cards, &CARDS) || !known(&t.actions, &ACTIONS) {
        return Err("unknown or repeated card or button".into());
    }
    if t.name.is_empty() || t.name.chars().count() > 40 {
        return Err("name must be 1 to 40 characters".into());
    }
    Ok(t)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn round_trips_and_rejects_bad_values() {
        let d = Theme::default();
        assert_eq!(parse(&serde_json::to_string(&d).unwrap()).unwrap(), d);
        assert_eq!(parse("{}").unwrap(), d);
        for bad in [
            r#"{"radius":400}"#, r#"{"accent":"red"}"#, r##"{"accent":"#ééé"}"##, r#"{"wrap":2}"#, r#"{"cards":["nope"]}"#,
            r#"{"cards":["data","data"]}"#, r#"{"mode":"x"}"#, r#"{"evil":1}"#, "not json", r#"{"name":""}"#,
        ] {
            assert!(parse(bad).is_err(), "{bad} should be rejected");
        }
    }
}
