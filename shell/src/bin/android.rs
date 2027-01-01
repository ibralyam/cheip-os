//! cheipOS shell for the Android app (rooted phones, chroot).
//! stdout: b'F', x, y, w, h (u32 LE), then w*h*4 bytes RGBA (changed area).
//! stdin, one command per line: `t <0 down|1 move|2 up> <x> <y>` (pixels),
//! `l <lux>`, `k <back|home|power|volup|voldown>`, `q`. End of stdin quits.
//! Size from CHEIP_ANDROID_SIZE=WxH, scale from SLINT_SCALE_FACTOR.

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

struct Bridge {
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
        loop {
            slint::platform::update_timers_and_animations();
            let mut dirty = None;
            self.window.draw_if_needed(|r| {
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
                let position = LogicalPosition::new(x / self.scale, y / self.scale);
                let button = PointerEventButton::Left;
                let ev = match *kind {
                    "0" => WindowEvent::PointerPressed { position, button },
                    "1" => WindowEvent::PointerMoved { position },
                    _ => WindowEvent::PointerReleased { position, button },
                };
                cheip_shell::keys::touch_activity();
                self.window.dispatch_event(ev);
                if *kind == "2" {
                    self.window.dispatch_event(WindowEvent::PointerExited);
                }
            }
            ["k", name] => {
                let key = match *name {
                    "back" => Key::Back,
                    "home" => Key::Home,
                    "power" => Key::Power,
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
    let store = Store::open(Store::data_dir());
    let state = controller::wire(&ui, store, chrono::Local::now().naive_local(), true);
    let _timers = controller::start_timers(&ui, &state);
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines() {
            let Ok(line) = line else { break };
            if tx.send(Msg::Line(line)).is_err() {
                return;
            }
        }
        let _ = tx.send(Msg::Quit);
    });
    ui.run()
}
