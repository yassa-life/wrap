#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
//! Wrap for Windows: tray icon plus a page on 127.0.0.1 that only this user's browser can use.
mod camera;
mod files;
mod hand;
mod unlock;
mod usage;

use axum::{Router, body::Bytes, extract::State, http::{HeaderMap, StatusCode, header}, response::{Html, IntoResponse, Response}, routing::{get, post}};
use serde_json::{Value, json};
use std::{path::PathBuf, sync::{Arc, Mutex}, time::Duration};
use wrapcore::{Core, Options, random_hex};

const PORT: u16 = 47820;
const PAGE: &str = include_str!("../web/index.html");

struct App {
    core: Core,
    token: String,
    last_clip: Mutex<String>,
    notice: Mutex<Value>,
    /// Folders the owner added for the phone, as the JSON list that is also saved.
    shared: Arc<Mutex<String>>,
}

fn core(a: &App, v: Value) -> Value {
    serde_json::from_str(&a.core.call(&v.to_string())).unwrap_or(Value::Null)
}
fn open(target: &str) {
    let _ = std::process::Command::new("rundll32.exe").args(["url.dll,FileProtocolHandler", target]).spawn();
}

/// Reads, or first changes, whether Wrap starts when this user signs in to Windows.
fn at_sign_in(set: Option<bool>) -> bool {
    use std::os::windows::process::CommandExt;
    let reg = |a: &[&str]| std::process::Command::new("reg.exe").args(a).creation_flags(0x0800_0000) // no console window
        .stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).status().is_ok_and(|s| s.success());
    let key = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";
    match (set, std::env::current_exe()) {
        (Some(true), Ok(exe)) => { reg(&["add", key, "/v", "Wrap", "/t", "REG_SZ", "/d", &format!("\"{}\" --quiet", exe.display()), "/f"]); }
        (Some(false), _) => { reg(&["delete", key, "/v", "Wrap", "/f"]); }
        _ => {}
    }
    reg(&["query", key, "/v", "Wrap"])
}

fn shared(a: &App) -> Value {
    let extra = a.shared.lock().unwrap().clone();
    json!({"folders": files::roots(&extra), "extra": files::extra_list(&extra)})
}
fn share(a: &App, l: &[PathBuf]) -> Value {
    let text = json!(l).to_string();
    let r = core(a, json!({"cmd":"setting","k":"ui_files_extra","v":text}));
    if !r["err"].is_null() { return r; }
    *a.shared.lock().unwrap() = text;
    shared(a)
}

/// Laptop-only commands; everything else goes to the shared engine.
fn run(a: &App, m: Value) -> Value {
    let picked = |p: Option<Vec<PathBuf>>| json!({"paths": p.unwrap_or_default()});
    let fail = |e: windows::core::Error| json!({"err": e.message()});
    match m["cmd"].as_str().unwrap_or("") {
        "pick_files" => picked(rfd::FileDialog::new().set_title("Choose files to send").pick_files()),
        "pick_folders" => picked(rfd::FileDialog::new().set_title("Choose folders to send").pick_folders()),
        "open_downloads" => {
            let dir = core(a, json!({"cmd":"status"}))["downloads"].as_str().unwrap_or("").to_string();
            let _ = std::fs::create_dir_all(&dir);
            let _ = std::process::Command::new("explorer.exe").arg(dir).spawn();
            json!({"ok": true})
        }
        "networks" => usage::networks().map(|n| json!({"networks": n})).unwrap_or_else(fail),
        "usage" => usage::by_program(m["network"].as_str().unwrap_or(""), m["days"].as_u64().unwrap_or(1).clamp(1, 60)).map(|u| json!({"apps": u})).unwrap_or_else(fail),
        "pair_start" => {
            let mut r = core(a, m);
            let svg = r["uri"].as_str().and_then(|u| qrcode::QrCode::new(u).ok()).map(|q| q.render::<qrcode::render::svg::Color>().min_dimensions(260, 260).build());
            r["svg"] = json!(svg);
            r
        }
        "clip_now" => match arboard::Clipboard::new().and_then(|mut c| c.get_text()) {
            Ok(t) => core(a, json!({"cmd":"clip","text":t,"secret":clipboard_is_private()})),
            Err(_) => json!({"err":"the clipboard has no text"}),
        },
        "camera_info" => json!({"on": camera::installed(), "can": camera::possible()}),
        "camera_setup" => unlock::elevated("--install-camera").map_or_else(|e| json!({"err": e}), |_| json!({"on": true})),
        "camera_off" => unlock::elevated("--remove-camera").map_or_else(|e| json!({"err": e}), |_| json!({"on": false})),
        "unlock_info" => json!({"on": unlock::is_on()}),
        "unlock_setup" => unlock::set_up().map_or_else(|e| json!({"err": e}), |_| json!({"on": true})),
        "unlock_off" => unlock::turn_off().map_or_else(|e| json!({"err": e}), |_| json!({"on": false})),
        "files_shared" => shared(a),
        "files_add" => {
            let mut l = files::extra_list(&a.shared.lock().unwrap());
            for p in rfd::FileDialog::new().set_title("Choose folders your phone may see").pick_folders().unwrap_or_default() {
                if let Some(why) = files::refuse(&p) { return json!({"err": why}); }
                if !l.contains(&p) { l.push(p); }
            }
            share(a, &l)
        }
        "files_remove" => { let mut l = files::extra_list(&a.shared.lock().unwrap()); l.retain(|p| p.to_str() != m["path"].as_str()); share(a, &l) }
        "notice" => std::mem::take(&mut *a.notice.lock().unwrap()),
        "next_event" => json!({"err":"not available here"}), // the program itself reads events
        _ => core(a, m),
    }
}

async fn api(State(a): State<Arc<App>>, h: HeaderMap, body: Bytes) -> Response {
    if !from_page(&a, &h) { return (StatusCode::FORBIDDEN, r#"{"err":"open Wrap from its tray icon"}"#).into_response(); }
    let Ok(m) = serde_json::from_slice::<Value>(&body) else { return StatusCode::BAD_REQUEST.into_response() };
    match tokio::task::spawn_blocking(move || run(&a, m)).await {
        Ok(v) => ([(header::CONTENT_TYPE, "application/json")], v.to_string()).into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}
fn from_page(a: &App, h: &HeaderMap) -> bool {
    // Host check stops DNS rebinding; the token stops other pages and other users of this laptop.
    let get = |k: &str| h.get(k).and_then(|v| v.to_str().ok()).unwrap_or("").to_string();
    get("host") == format!("127.0.0.1:{PORT}") && get("x-wrap-token") == a.token
}
/// The phone's camera for the page. The body is the number of the picture it already has.
async fn camera_picture(State(a): State<Arc<App>>, h: HeaderMap, had: String) -> Response {
    if !from_page(&a, &h) { return StatusCode::FORBIDDEN.into_response(); }
    match tokio::task::spawn_blocking(move || camera::preview(had.parse().unwrap_or(0))).await {
        Ok(Some((n, turn, jpeg))) => ([("x-n", n.to_string()), ("x-turn", turn.to_string()), ("content-type", "image/jpeg".into())], jpeg.to_vec()).into_response(),
        _ => StatusCode::NO_CONTENT.into_response(),
    }
}

/// Password managers mark copied secrets with these formats. They are never sent by themselves, and stay marked when sent by hand.
fn clipboard_is_private() -> bool {
    use windows::{Win32::System::DataExchange::{IsClipboardFormatAvailable, RegisterClipboardFormatW}, core::w};
    unsafe {
        [w!("ExcludeClipboardContentFromMonitorProcessing"), w!("Clipboard Viewer Ignore"), w!("CanIncludeInClipboardHistory")].into_iter()
            .any(|n| IsClipboardFormatAvailable(RegisterClipboardFormatW(n)).is_ok())
    }
}

fn watch_clipboard(a: Arc<App>) {
    let seq = || unsafe { windows::Win32::System::DataExchange::GetClipboardSequenceNumber() };
    let mut last = seq();
    loop {
        std::thread::sleep(Duration::from_millis(600));
        let now = seq();
        if now == last {
            continue;
        }
        last = now;
        if clipboard_is_private() || core(&a, json!({"cmd":"setting","k":"ui_clip_auto"}))["v"] == "0" {
            continue;
        }
        let Ok(t) = arboard::Clipboard::new().and_then(|mut c| c.get_text()) else { continue };
        if t.is_empty() || t.len() > 100_000 || *a.last_clip.lock().unwrap() == t {
            continue;
        }
        *a.last_clip.lock().unwrap() = t.clone();
        core(&a, json!({"cmd":"clip","text":t}));
    }
}

fn watch_events(a: Arc<App>) {
    let ringing = Arc::new(Mutex::new(0u32));
    loop {
        let e = core(&a, json!({"cmd":"next_event","ms":30000}));
        match e["e"].as_str().unwrap_or("") {
            "clip" => {
                let t = e["text"].as_str().unwrap_or("").to_string();
                *a.last_clip.lock().unwrap() = t.clone();
                if let Ok(mut c) = arboard::Clipboard::new() {
                    let _ = c.set_text(t);
                }
                *a.notice.lock().unwrap() = json!({"text":"Clipboard received"});
            }
            "ring" => {
                let on = e["on"] == true;
                *ringing.lock().unwrap() = if on { 12 } else { 0 };
                if on {
                    let r = ringing.clone();
                    std::thread::spawn(move || while { let mut n = r.lock().unwrap(); let go = *n > 0; *n = n.saturating_sub(1); go } {
                        unsafe { let _ = windows::Win32::System::Diagnostics::Debug::Beep(1200, 350); }
                        std::thread::sleep(Duration::from_millis(250));
                    });
                }
            }
            "pairing" => open(&format!("http://127.0.0.1:{PORT}/#{}", a.token)),
            "paired" => {
                *a.notice.lock().unwrap() = json!({"text": format!("Linked with {}. Wrap now starts with Windows; the tray icon can turn that off.", e["name"].as_str().unwrap_or("device"))});
                // A test copy with its own data folder must not become the one Windows starts.
                if std::env::var_os("WRAP_DATA").is_none() { at_sign_in(Some(true)); }
            }
            _ => {}
        }
    }
}

fn icon() -> tray_icon::Icon {
    let n = 32i32;
    let px = (0..n * n).flat_map(|p| {
        let (x, y) = (p % n, p / n);
        let inside = (2..30).contains(&x) && (2..30).contains(&y);
        let mark = (7..25).contains(&x) && ((9..13).contains(&y) || (19..23).contains(&y));
        if !inside { [0, 0, 0, 0] } else if mark { [17, 22, 28, 255] } else { [242, 181, 68, 255] }
    }).collect();
    tray_icon::Icon::from_rgba(px, n as u32, n as u32).expect("32x32 icon")
}

fn main() {
    // Without this, Windows reports a scaled-down screen and the phone would get a blurry picture.
    unsafe { let _ = windows::Win32::UI::HiDpi::SetProcessDpiAwarenessContext(windows::Win32::UI::HiDpi::DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2); }
    if let Some(done) = std::env::args().nth(1).and_then(|a| unlock::admin(&a).or_else(|| camera::admin(&a))) { std::process::exit(!done as i32); }
    let home = PathBuf::from(std::env::var_os("USERPROFILE").expect("USERPROFILE"));
    let data = std::env::var_os("WRAP_DATA").map(PathBuf::from).unwrap_or_else(|| home.join(".wrap"));
    let token_file = data.join("page-token");
    let page = |t: &str| format!("http://127.0.0.1:{PORT}/#{t}");
    let rt = tokio::runtime::Runtime::new().expect("runtime");
    let Ok(listener) = rt.block_on(tokio::net::TcpListener::bind(("127.0.0.1", PORT))) else {
        // Already running: just show its page.
        if let Ok(t) = std::fs::read_to_string(&token_file) { open(&page(&t)); }
        return;
    };
    let name = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Laptop".into());
    let _ = unlock::FILE.set(data.join("unlock.bin"));
    let _ = files::DATA.set(data.clone());
    let started = Core::start(Options { data_dir: data, downloads: home.join("Downloads").join("Wrap"), name, internet: true });
    let core = match started {
        Ok(c) => c,
        Err(e) => {
            rfd::MessageDialog::new().set_title("Wrap could not start").set_description(e).show();
            return;
        }
    };
    let saved: Value = serde_json::from_str(&core.call(r#"{"cmd":"setting","k":"ui_files_extra"}"#)).unwrap_or_default();
    let shared = Arc::new(Mutex::new(saved["v"].as_str().unwrap_or("").to_string())); let now = shared.clone();
    core.on_hand(Box::new(move |op, m| if op.starts_with("unlock") { unlock::act(op, m) } else if op.starts_with("cam_") { camera::act(op, m) } else if op.starts_with("files_") { let l = now.lock().unwrap().clone(); files::act(op, m, &files::roots(&l)) } else { hand::act(op, m) }));
    let token = random_hex(24);
    let _ = std::fs::write(&token_file, &token);
    let app = Arc::new(App { core, token: token.clone(), last_clip: Default::default(), notice: Default::default(), shared });
    let eye = app.clone();
    let _ = camera::LOOK.set(Box::new(move |p, live| eye.core.look(p, live)));
    let (a, b) = (app.clone(), app.clone());
    std::thread::spawn(move || watch_events(a));
    std::thread::spawn(move || watch_clipboard(b));
    let csp = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src data:; frame-ancestors 'none'; base-uri 'none'";
    let web = Router::new()
        .route("/", get(move || async move { ([(header::CONTENT_SECURITY_POLICY, csp)], Html(PAGE)) }))
        .route("/api", post(api)).route("/camera", post(camera_picture)).with_state(app);
    rt.spawn(async move { axum::serve(listener, web).await });

    use tray_icon::{TrayIconBuilder, TrayIconEvent, menu::{CheckMenuItem, Menu, MenuEvent, MenuItem}};
    use windows::Win32::UI::WindowsAndMessaging::{DispatchMessageW, GetMessageW, MSG, TranslateMessage};
    let (show, quit) = (MenuItem::new("Open Wrap", true, None), MenuItem::new("Quit", true, None));
    // Also points Windows at the right file again if the program was moved.
    let auto = CheckMenuItem::new("Start with Windows", true, at_sign_in(at_sign_in(None).then_some(true)), None);
    let menu = Menu::with_items(&[&show, &auto, &quit]).expect("menu");
    let _tray = TrayIconBuilder::new().with_tooltip("Wrap").with_icon(icon()).with_menu(Box::new(menu)).build();
    if !std::env::args().any(|a| a == "--quiet") {
        open(&page(&token));
    }
    let mut msg = MSG::default();
    while unsafe { GetMessageW(&mut msg, None, 0, 0) }.as_bool() {
        unsafe {
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        while let Ok(e) = MenuEvent::receiver().try_recv() {
            if e.id == *quit.id() { std::process::exit(0); }
            if e.id == *show.id() { open(&page(&token)); }
            if e.id == *auto.id() { auto.set_checked(at_sign_in(Some(auto.is_checked()))); }
        }
        while let Ok(e) = TrayIconEvent::receiver().try_recv() {
            if matches!(e, TrayIconEvent::DoubleClick { .. }) { open(&page(&token)); }
            if matches!(e, TrayIconEvent::Enter { .. }) { auto.set_checked(at_sign_in(None)); } // linking may have turned it on
        }
    }
}
