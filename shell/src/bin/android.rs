//! cheipOS shell for the Android app (rooted phones, chroot).
//! stdout: b'F', x, y, w, h (u32 LE), then w*h*4 bytes RGBA (changed area).
//! stdin, one command per line: `t <0 down|1 move|2 up> <x> <y>` (pixels),
//! `l <lux>`, `k <back|home|power|volup|voldown>`, `q`. End of stdin quits.
//! Size from CHEIP_ANDROID_SIZE=WxH, scale from SLINT_SCALE_FACTOR.

use slint::platform::software_renderer::RenderingRotation;
use std::io::{BufRead, Write};
use std::os::fd::FromRawFd;
use std::rc::Rc;
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use cheip_shell::{controller, keys::Key, store::Store, AppWindow};
use slint::platform::software_renderer::{MinimalSoftwareWindow, PremultipliedRgbaColor, RepaintBufferType};
use slint::platform::{EventLoopProxy, Platform, PointerEventButton, WindowAdapter, WindowEvent};
use slint::{ComponentHandle, LogicalPosition};

enum Msg {
    Run(Box<dyn FnOnce() + Send>),
    Line(String),
    Quit,
}

struct Proxy(Sender<Msg>);
impl EventLoopProxy for Proxy {
    fn quit_event_loop(&self) -> Result<(), slint::EventLoopError> {
        self.0.send(Msg::Quit).map_err(|_| slint::EventLoopError::EventLoopTerminated)
    }
    fn invoke_from_event_loop(&self, f: Box<dyn FnOnce() + Send>) -> Result<(), slint::EventLoopError> {
        self.0.send(Msg::Run(f)).map_err(|_| slint::EventLoopError::EventLoopTerminated)
    }
}

fn haptic() {
    if let Some(ui) = controller::ui_handle() {
        ui.global::<cheip_shell::Shell>().invoke_haptic();
    }
}

struct Bridge {
    pressed: std::cell::Cell<Option<(f32, f32)>>,
    window: Rc<MinimalSoftwareWindow>,
    start: Instant,
    tx: Sender<Msg>,
    rx: Mutex<Receiver<Msg>>,
    out: Mutex<std::fs::File>,
    w: u32,
    h: u32,
    scale: f32,
}

impl Platform for Bridge {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, slint::PlatformError> {
        Ok(self.window.clone())
    }
    fn duration_since_start(&self) -> Duration {
        self.start.elapsed()
    }
    fn new_event_loop_proxy(&self) -> Option<Box<dyn EventLoopProxy>> {
        Some(Box::new(Proxy(self.tx.clone())))
    }
    fn run_event_loop(&self) -> Result<(), slint::PlatformError> {
        let rx = self.rx.lock().unwrap();
        let mut out = self.out.lock().unwrap();
        let (w, h) = (self.w as usize, self.h as usize);
        let mut buf = vec![PremultipliedRgbaColor::default(); w * h];
        let mut bytes = Vec::with_capacity(w * h * 4 + 17);
        let mut turned = 0;
        let mut at_home = None;
        let mut alive = std::time::Instant::now();
        loop {
            slint::platform::update_timers_and_animations();
            // the app frees Android's gestures if this stops
            if alive.elapsed().as_secs() >= 2 {
                alive = std::time::Instant::now();
                cheip_shell::host::send("alive 1");
            }
            // on cheipOS's home screen Android's gestures work; elsewhere cheipOS's
            if let Some(ui) = controller::ui_handle() {
                let shell = ui.global::<cheip_shell::Shell>();
                let home = shell.get_screen() == cheip_shell::ScreenId::Home
                    && !shell.get_app_open() && !shell.get_controls_open() && !shell.get_power_menu();
                if at_home != Some(home) {
                    at_home = Some(home);
                    cheip_shell::host::send(if home { "home 1" } else { "home 0" });
                }
            }
            // auto-rotate: the window lies down, the frame keeps its size
            let rotation = cheip_shell::host::rotation();
            if rotation != turned {
                turned = rotation;
                let size = if rotation % 180 == 0 { (self.w, self.h) } else { (self.h, self.w) };
                self.window.set_size(slint::PhysicalSize::new(size.0, size.1));
                self.window.request_redraw();
            }
            let mut dirty = None;
            self.window.draw_if_needed(|r| {
                r.set_rendering_rotation(match turned {
                    90 => RenderingRotation::Rotate90,
                    180 => RenderingRotation::Rotate180,
                    270 => RenderingRotation::Rotate270,
                    _ => RenderingRotation::NoRotation,
                });
                let region = r.render(&mut buf, w);
                let (o, s) = (region.bounding_box_origin(), region.bounding_box_size());
                dirty = Some((o.x.max(0) as usize, o.y.max(0) as usize, s.width as usize, s.height as usize));
            });
            if let Some((x, y, rw, rh)) = dirty {
                let (rw, rh) = (rw.min(w.saturating_sub(x)), rh.min(h.saturating_sub(y)));
                if rw > 0 && rh > 0 {
                    bytes.clear();
                    bytes.push(b'F');
                    for v in [x, y, rw, rh] {
                        bytes.extend_from_slice(&(v as u32).to_le_bytes());
                    }
                    for row in y..y + rh {
                        for p in &buf[row * w + x..row * w + x + rw] {
                            bytes.extend_from_slice(&[p.red, p.green, p.blue, 255]);
                        }
                    }
                    if out.write_all(&bytes).and_then(|_| out.flush()).is_err() {
                        return Ok(()); // the app is gone
                    }
                }
            }
            let mut wait = slint::platform::duration_until_next_timer_update().unwrap_or(Duration::from_millis(500));
            if self.window.has_active_animations() {
                wait = wait.min(Duration::from_millis(16));
            }
            let Ok(first) = rx.recv_timeout(wait) else { continue };
            for m in std::iter::once(first).chain(rx.try_iter()) {
                match m {
                    Msg::Run(f) => f(),
                    Msg::Line(l) => {
                        if !self.input(&l) {
                            return Ok(());
                        }
                    }
                    Msg::Quit => return Ok(()),
                }
            }
        }
    }
}

impl Bridge {
    /// false: quit
    fn input(&self, line: &str) -> bool {
        let p: Vec<&str> = line.split_whitespace().collect();
        match p.as_slice() {
            ["t", kind, x, y] => {
                let (Ok(x), Ok(y)) = (x.parse::<f32>(), y.parse::<f32>()) else { return true };
                let (x, y) = (x / self.scale, y / self.scale);
                let (sw, sh) = (self.w as f32 / self.scale, self.h as f32 / self.scale);
                let position = match cheip_shell::host::rotation() {
                    90 => LogicalPosition::new(y, sw - x),
                    180 => LogicalPosition::new(sw - x, sh - y),
                    270 => LogicalPosition::new(sh - y, x),
                    _ => LogicalPosition::new(x, y),
                };
                let button = PointerEventButton::Left;
                let ev = match *kind {
                    "0" => WindowEvent::PointerPressed { position, button },
                    "1" => WindowEvent::PointerMoved { position },
                    _ => WindowEvent::PointerReleased { position, button },
                };
                cheip_shell::keys::touch_activity();
                self.window.dispatch_event(ev);
                // every tap is felt, not only the controls that ask for it
                match *kind {
                    "0" => self.pressed.set(Some((x, y))),
                    "2" => {
                        if self.pressed.take().is_some_and(|(px, py)| (px - x).abs() < 12.0 && (py - y).abs() < 12.0) {
                            haptic();
                        }
                    }
                    _ => {}
                }
                if *kind == "2" {
                    self.window.dispatch_event(WindowEvent::PointerExited);
                }
            }
            // the app used before, from the gesture bar under an Android app
            ["k", "prev"] => {
                if let Some(ui) = controller::ui_handle() {
                    let shell = ui.global::<cheip_shell::Shell>();
                    if let Some(app) = slint::Model::row_data(&shell.get_recents(), 0) {
                        let size = ui.window().size().to_logical(self.scale);
                        shell.invoke_open_app(app.id, size.width / 2.0 - 28.0, size.height / 2.0, 56.0);
                    }
                }
            }
            ["k", name] => {
                let key = match *name {
                    "back" => Key::Back,
                    "home" => Key::Home,
                    "power" => Key::Power,
                    "powerlong" => Key::PowerLong,
                    "volup" => Key::VolumeUp,
                    "voldown" => Key::VolumeDown,
                    "recents" => Key::Recents,
                    _ => return true,
                };
                controller::on_key(key);
            }
            ["l", lux] => {
                if let Ok(v) = lux.parse() {
                    cheip_shell::host::set_light(v);
                }
            }
            ["h"] => haptic(),
            ["a", x, y, z] => {
                if let (Ok(x), Ok(y), Ok(z)) = (x.parse(), y.parse(), z.parse()) {
                    cheip_shell::host::set_accel([x, y, z]);
                }
            }
            ["j", frame] => cheip_shell::host::set_preview(frame),
            ["J", photo] => cheip_shell::host::set_still(photo),
            ["J"] => cheip_shell::host::set_still(""),
            ["r", mb] => {
                if let (Ok(mb), Some(ui)) = (mb.parse(), controller::ui_handle()) {
                    ui.global::<cheip_shell::Sys>().set_mem_android(mb);
                }
            }
            ["c", id, front, rotation, lens, mp] => {
                cheip_shell::host::add_camera(id, *front == "1", rotation.parse().unwrap_or(0), lens, mp.parse().unwrap_or(0));
                if let Some(ui) = controller::ui_handle() {
                    cheip_shell::ctl_camera::host_cameras(&ui);
                }
            }
            ["f", id, rates @ ..] => {
                cheip_shell::host::set_fps(id, rates.iter().filter_map(|r| r.parse().ok()).collect());
                if let Some(ui) = controller::ui_handle() {
                    cheip_shell::ctl_camera::host_cameras(&ui);
                }
            }
            ["b", v] => {
                if let (Ok(v), Some(ui)) = (v.parse::<f32>(), controller::ui_handle()) {
                    cheip_shell::host::seen_brightness(v);
                    ui.global::<cheip_shell::Sys>().set_brightness(v);
                }
            }
            // Android's screen went off
            ["lock"] => {
                if let Some(ui) = controller::ui_handle() {
                    let shell = ui.global::<cheip_shell::Shell>();
                    shell.set_controls_open(false);
                    shell.set_screen(cheip_shell::ScreenId::Lock);
                }
            }
            ["o", deg] => {
                if let (Ok(deg), Some(ui)) = (deg.parse(), controller::ui_handle()) {
                    cheip_shell::ctl_rotate::host_orientation(&ui, deg);
                }
            }
            ["s", present, signal, operator @ ..] => {
                cheip_shell::host::set_sim(*present == "1", signal.parse().unwrap_or(0), operator.join(" "));
            }
            // the phone's own navigation: gestures or three buttons
            ["n", buttons] => {
                if let Some(ui) = controller::ui_handle() {
                    ui.global::<cheip_shell::Sys>().invoke_pref("nav_buttons".into(), i32::from(*buttons == "1"));
                }
            }
            ["q"] => return false,
            _ => {}
        }
        true
    }
}

fn main() -> Result<(), slint::PlatformError> {
    // Keep the real stdout for frames; anything else that prints goes to stderr
    let out = unsafe {
        let fd = libc::fcntl(1, libc::F_DUPFD_CLOEXEC, 3);
        assert!(fd >= 0 && libc::dup2(2, 1) >= 0, "cannot set up stdout");
        std::fs::File::from_raw_fd(fd)
    };
    let (w, h) = std::env::var("CHEIP_ANDROID_SIZE")
        .ok()
        .and_then(|v| v.split_once('x').and_then(|(a, b)| Some((a.parse().ok()?, b.parse().ok()?))))
        .unwrap_or((720u32, 1280u32));
    cheip_shell::controller::display_size_env();
    let scale = std::env::var("SLINT_SCALE_FACTOR").ok().and_then(|v| v.parse().ok()).unwrap_or(w as f32 / 360.0);
    let (tx, rx) = channel();
    let window = MinimalSoftwareWindow::new(RepaintBufferType::ReusedBuffer);
    slint::platform::set_platform(Box::new(Bridge {
        pressed: Default::default(),
        window: window.clone(),
        start: Instant::now(),
        tx: tx.clone(),
        rx: Mutex::new(rx),
        out: Mutex::new(out),
        w,
        h,
        scale,
    }))
    .expect("platform");
    let ui = AppWindow::new()?;
    window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: scale });
    window.set_size(slint::PhysicalSize::new(w, h));
    ui.global::<cheip_shell::Theme>().set_lite(true);
    ui.global::<cheip_shell::Sys>().set_mem_app_name("cheipOS".into());
    let store = Store::open(Store::data_dir());
    let state = controller::wire(&ui, store, chrono::Local::now().naive_local(), true);
    let _timers = controller::start_timers(&ui, &state);
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines() {
            let Ok(line) = line else { break };
            // preview frames skip the queue, so that touches never wait behind them
            if let Some(frame) = line.strip_prefix("j ") {
                cheip_shell::host::set_preview(frame);
                continue;
            }
            if tx.send(Msg::Line(line)).is_err() {
                return;
            }
        }
        let _ = tx.send(Msg::Quit);
    });
    ui.run()
}
