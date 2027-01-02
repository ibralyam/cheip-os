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

/// The phone's own level, as Android says it changed
pub fn seen_brightness(v: f32) {
    *BRIGHTNESS.lock().unwrap_or_else(|e| e.into_inner()) = Some(v.clamp(0.02, 1.0));
}

/// None until the slider was moved: Android's own level stays
pub fn brightness() -> Option<f32> {
    *BRIGHTNESS.lock().unwrap_or_else(|e| e.into_inner())
}

use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;

static ACCEL: Mutex<Option<[f32; 3]>> = Mutex::new(None);
static ROTATION: AtomicU32 = AtomicU32::new(0);
static PREVIEW: Mutex<Option<Arc<Vec<u8>>>> = Mutex::new(None);
static STILL: Mutex<Option<Vec<u8>>> = Mutex::new(None);
/// The phone's cameras: id, front, degrees to stand upright, lens, megapixels
static CAMERAS: Mutex<Vec<(String, bool, u32, String, u32)>> = Mutex::new(Vec::new());

pub fn add_camera(id: &str, front: bool, rotation: u32, lens: &str, mp: u32) {
    let mut c = CAMERAS.lock().unwrap_or_else(|e| e.into_inner());
    c.retain(|x| x.0 != id);
    c.push((id.into(), front, rotation, lens.into(), mp));
}

pub fn cameras() -> Vec<(String, bool, u32, String, u32)> {
    CAMERAS.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

/// Frame rates a camera records at: id, rates, the one chosen
static FPS: Mutex<Vec<(String, Vec<u32>, usize)>> = Mutex::new(Vec::new());
static ZOOM: Mutex<(f32, f32)> = Mutex::new((1.0, 1.0));

pub fn set_fps(id: &str, rates: Vec<u32>) {
    let mut f = FPS.lock().unwrap_or_else(|e| e.into_inner());
    f.retain(|x| x.0 != id);
    f.push((id.into(), rates, 0));
}

fn fps_of(id: &str) -> Option<u32> {
    let f = FPS.lock().unwrap_or_else(|e| e.into_inner());
    f.iter().find(|x| x.0 == id).filter(|x| x.1.len() > 1).map(|x| x.1[x.2])
}

pub fn fps_label(id: &str) -> String {
    fps_of(id).map_or_else(String::new, |f| format!("{f} fps"))
}

pub fn next_fps(id: &str) -> slint::SharedString {
    if let Some(x) = FPS.lock().unwrap_or_else(|e| e.into_inner()).iter_mut().find(|x| x.0 == id) {
        x.2 = (x.2 + 1) % x.1.len();
    }
    fps_label(id).into()
}

/// The camera to record with, and how fast
pub fn record_of(id: &str) -> String {
    format!("{id}:{}", fps_of(id).unwrap_or(30))
}

pub fn set_zoom(z: f32) {
    ZOOM.lock().unwrap_or_else(|e| e.into_inner()).0 = z;
}

/// Free zoom: the camera itself zooms, as far as it can
pub fn pinch(factor: f32, start: bool) {
    let mut z = ZOOM.lock().unwrap_or_else(|e| e.into_inner());
    if start {
        z.1 = z.0;
        return;
    }
    let to = (z.1 * factor).clamp(1.0, 100.0);
    if (to - z.0).abs() >= 0.05 {
        z.0 = to;
        send(&format!("zoom {to:.2}"));
    }
}

static SIM: Mutex<Option<(bool, i32, String)>> = Mutex::new(None);

/// What Android says about the SIM: ready, signal 0..100, operator
pub fn set_sim(present: bool, signal: i32, operator: String) {
    *SIM.lock().unwrap_or_else(|e| e.into_inner()) = Some((present, signal, operator));
}

pub fn sim() -> Option<(bool, i32, String)> {
    SIM.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

pub fn set_accel(v: [f32; 3]) {
    *ACCEL.lock().unwrap_or_else(|e| e.into_inner()) = Some(v);
}

pub fn accel() -> Option<[f32; 3]> {
    *ACCEL.lock().unwrap_or_else(|e| e.into_inner())
}

/// Degrees the interface is turned: the bridge draws it that way
pub fn set_rotation(deg: u32) {
    ROTATION.store(deg, Ordering::Relaxed);
    send(&format!("rotate {deg}"));
}

pub fn rotation() -> u32 {
    ROTATION.load(Ordering::Relaxed)
}

/// A JPEG preview frame from the phone's camera (base64 from the app)
pub fn set_preview(b64: &str) {
    *PREVIEW.lock().unwrap_or_else(|e| e.into_inner()) = decode(b64).map(Arc::new);
}

pub fn take_preview() -> Option<Arc<Vec<u8>>> {
    PREVIEW.lock().unwrap_or_else(|e| e.into_inner()).take()
}

/// The full-size photo; empty when the app could not take it
pub fn set_still(b64: &str) {
    *STILL.lock().unwrap_or_else(|e| e.into_inner()) = Some(decode(b64).unwrap_or_default());
}

pub fn take_still() -> Option<Vec<u8>> {
    STILL.lock().unwrap_or_else(|e| e.into_inner()).take()
}

fn decode(s: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(s.len() / 4 * 3);
    let (mut acc, mut bits) = (0u32, 0);
    for c in s.bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            b'=' => break,
            _ => return None,
        };
        acc = (acc << 6 | u32::from(v)) & 0xff_ffff;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    #[test]
    fn base64_from_the_app() {
        assert_eq!(super::decode("Y2hlaXA="), Some(b"cheip".to_vec()));
        assert_eq!(super::decode("a b"), None);
    }
}
