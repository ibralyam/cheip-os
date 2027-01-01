//! cheipOS as an app on an Android phone: what only Android can do (torch,
//! screen brightness, light sensor) goes to the app around the shell. Out on
//! stderr as "cheip-event ..." lines, in on the bridge's stdin.
use std::sync::Mutex;

static LIGHT: Mutex<Option<f32>> = Mutex::new(None);
static BRIGHTNESS: Mutex<Option<f32>> = Mutex::new(None);

pub fn on() -> bool {
    std::env::var_os("CHEIP_ANDROID_HOST").is_some()
}

pub fn send(event: &str) {
    eprintln!("cheip-event {event}");
}

pub fn set_light(lux: f32) {
    *LIGHT.lock().unwrap_or_else(|e| e.into_inner()) = Some(lux);
}

pub fn light() -> Option<f32> {
    *LIGHT.lock().unwrap_or_else(|e| e.into_inner())
}

pub fn set_brightness(v: f32) {
    let v = v.clamp(0.02, 1.0);
    *BRIGHTNESS.lock().unwrap_or_else(|e| e.into_inner()) = Some(v);
    send(&format!("brightness {v:.3}"));
}

/// None until the slider was moved: Android's own level stays
pub fn brightness() -> Option<f32> {
    *BRIGHTNESS.lock().unwrap_or_else(|e| e.into_inner())
}
