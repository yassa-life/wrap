//! The phone's camera as a camera of this laptop. Pictures are fetched and unpacked here, then handed through a pipe to the part that
//! Windows loads for programs such as Zoom: camera/, which has to be built first.
use serde_json::{Value, json};
use std::{fs::File, io::Write, os::windows::io::FromRawHandle, sync::{Arc, Condvar, Mutex, Once, OnceLock, atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering::SeqCst}}, thread, time::{Duration, Instant}};
use windows::{
    Win32::{
        Foundation::*, Graphics::Imaging::*, Media::MediaFoundation::*, Storage::FileSystem::*,
        Security::{Authorization::*, PSECURITY_DESCRIPTOR, SECURITY_ATTRIBUTES}, System::{Com::*, LibraryLoader::*, Pipes::*}, UI::Shell::SHCreateMemStream,
    },
    core::*,
};
use crate::unlock::{forget, place, set};

/// cargo build --release -p wrap-camera --target x86_64-pc-windows-gnullvm
const DLL: &[u8] = include_bytes!("../../target/x86_64-pc-windows-gnullvm/release/wrap_camera.dll");
/// These are also in camera/src/lib.rs.
const ID: &str = "{3D8A7E15-6C42-4F0B-8B57-E1F09A6D2C74}";
const PIPE: PCWSTR = w!(r"\\.\pipe\wrap-camera");
const W: usize = 1280;
const H: usize = 720;

type Picture = std::result::Result<(Value, Vec<u8>), String>;
/// Fetches the next picture from that phone, set once at start.
pub static LOOK: OnceLock<Box<dyn Fn(&str, bool) -> Picture + Send + Sync>> = OnceLock::new();
/// The newest picture, ready for Windows, and its number.
static SHOWN: (Mutex<(u64, Option<Arc<Vec<u8>>>)>, Condvar) = (Mutex::new((0, None)), Condvar::new());
/// The same picture as it came from the phone, and how far to turn it, for the page.
static CAME: Mutex<Option<(u64, Arc<Vec<u8>>)>> = Mutex::new(None);
/// When the page last asked for a picture.
static PAGE: Mutex<Option<Instant>> = Mutex::new(None);
/// How many programs are watching, through Windows' camera service.
static WATCHING: AtomicUsize = AtomicUsize::new(0);
/// The camera that was started last, and whether it has to stop.
static ON: Mutex<Option<(Arc<AtomicBool>, thread::JoinHandle<()>)>> = Mutex::new(None);

fn live() -> bool { ON.lock().unwrap().as_ref().is_some_and(|(s, _)| !s.load(SeqCst)) }
/// The next picture after number `had` for the page: its number, how far to turn it, and the JPEG. Empty when none came within a second, `None` when the camera is off.
pub fn preview(had: u64) -> Option<(u64, u64, Arc<Vec<u8>>)> {
    if !live() { return None; }
    *PAGE.lock().unwrap() = Some(Instant::now());
    let s = SHOWN.1.wait_timeout_while(SHOWN.0.lock().unwrap(), Duration::from_secs(1), |s| s.0 == had).unwrap().0;
    if s.0 == had { return Some((had, 0, Default::default())); }
    let (turn, jpeg) = CAME.lock().unwrap().clone()?;
    Some((s.0, turn, jpeg))
}

pub fn installed() -> bool { place("wrap_camera.dll").is_ok_and(|d| d.is_file()) }

/// The administrator part. `None` when the program was started normally.
pub fn admin(arg: &str) -> Option<bool> {
    let class = format!(r"SOFTWARE\Classes\CLSID\{ID}");
    let d = place("wrap_camera.dll").ok()?;
    Some(match arg {
        "--install-camera" => (|| {
            std::fs::create_dir_all(d.parent()?).ok()?;
            // Windows may still have the old one open. A file in use can be renamed, not overwritten.
            let old = d.with_extension("old"); let _ = std::fs::remove_file(&old); let _ = std::fs::rename(&d, &old);
            std::fs::write(&d, DLL).ok()?; let _ = std::fs::remove_file(&old);
            (set(&class, None, "Wrap camera") && set(&format!(r"{class}\InprocServer32"), None, d.to_str()?) && set(&format!(r"{class}\InprocServer32"), Some("ThreadingModel"), "Both")).then_some(())
        })().is_some(),
        "--remove-camera" => {
            let gone = forget(&class);
            let _ = std::fs::remove_file(d.with_extension("old"));
            if std::fs::remove_file(&d).is_err() { let _ = std::fs::rename(&d, d.with_extension("old")); }
            if let Some(p) = d.parent() { let _ = std::fs::remove_dir(p); }
            gone
        }
        _ => return None,
    })
}

pub fn act(op: &str, m: &Value) -> Picture {
    let mut on = ON.lock().unwrap();
    if let Some((s, _)) = on.as_ref() { s.store(true, SeqCst); }
    if op == "cam_on" {
        if !installed() { return Err("First choose \"Set up\" under Phone camera on the laptop's Wrap page.".into()); }
        // Windows knows both as the same camera, so the old one has to be gone first or it would take the new one with it.
        if let Some((_, t)) = on.take() { let _ = t.join(); }
        let (stop, peer) = (Arc::new(AtomicBool::new(false)), m["from"].as_str().unwrap_or("").to_string());
        let (tell, told) = std::sync::mpsc::channel(); let s = stop.clone();
        let t = thread::spawn(move || offer(&s, peer, tell));
        let r = told.recv_timeout(Duration::from_secs(8)).unwrap_or_else(|_| Err("Windows did not start the camera.".into()));
        if r.is_err() { stop.store(true, SeqCst); }
        *on = Some((stop, t));
        r?;
    }
    Ok((json!({"ok": true}), vec![]))
}

/// Keeps the camera in Windows' list until it is stopped or the phone is gone.
fn offer(stop: &Arc<AtomicBool>, peer: String, tell: std::sync::mpsc::Sender<std::result::Result<(), String>>) {
    static SERVE: Once = Once::new();
    SERVE.call_once(|| { thread::spawn(|| { let _ = serve(); }); });
    let camera = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED).ok().and_then(|_| MFStartup(MF_VERSION, MFSTARTUP_FULL)).and_then(|_| create()) };
    let camera = match camera {
        Ok(c) => { let _ = tell.send(Ok(())); c }
        Err(e) => {
            let _ = tell.send(Err(if e.code() == E_ACCESSDENIED { "Windows blocks cameras for desktop apps. Allow it in Settings, Privacy & security, Camera.".into() } else { format!("Windows could not add the camera: {}", e.message()) }));
            return;
        }
    };
    let seen = Arc::new(Mutex::new(Instant::now())); let last = Arc::new(AtomicU64::new(0));
    // Several at once, so the time a request needs to travel does not slow the picture down.
    let all: Vec<_> = (0..4).map(|_| { let (stop, seen, last, peer) = (stop.clone(), seen.clone(), last.clone(), peer.clone()); thread::spawn(move || fetch(&stop, &seen, &last, &peer)) }).collect();
    while !stop.load(SeqCst) && seen.lock().unwrap().elapsed() < Duration::from_secs(20) { thread::sleep(Duration::from_millis(200)); }
    stop.store(true, SeqCst);
    for t in all { let _ = t.join(); }
    unsafe { let _ = camera.Remove(); let _ = camera.Shutdown(); let _ = MFShutdown(); }
}
type Make = unsafe extern "system" fn(i32, i32, i32, PCWSTR, PCWSTR, *const GUID, u32, *mut *mut std::ffi::c_void) -> HRESULT;
/// Looked up while running, because Windows 10 has no such function and Wrap would not start there at all.
fn maker() -> Result<Make> {
    unsafe {
        let l = LoadLibraryExW(w!("mfsensorgroup.dll"), None, LOAD_LIBRARY_SEARCH_SYSTEM32)?;
        Ok(std::mem::transmute::<unsafe extern "system" fn() -> isize, Make>(GetProcAddress(l, s!("MFCreateVirtualCamera")).ok_or(E_NOTIMPL)?))
    }
}
/// Whether this Windows can have a camera like this at all.
pub fn possible() -> bool { maker().is_ok() }
fn create() -> Result<IMFVirtualCamera> {
    let f = maker()?;
    unsafe {
        let (id, mut c) = (HSTRING::from(ID), std::ptr::null_mut());
        f(MFVirtualCameraType_SoftwareCameraSource.0, MFVirtualCameraLifetime_Session.0, MFVirtualCameraAccess_CurrentUser.0, w!("Wrap camera"), PCWSTR(id.as_ptr()), std::ptr::null(), 0, &mut c).ok()?;
        let c = IMFVirtualCamera::from_raw(c);
        c.Start(None)?;
        Ok(c)
    }
}

fn fetch(stop: &AtomicBool, seen: &Mutex<Instant>, last: &AtomicU64, peer: &str) {
    let _ = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
    let Some(look) = LOOK.get() else { return };
    while !stop.load(SeqCst) {
        // Nobody is watching: one picture a second is enough to know that the phone is still there.
        let live = WATCHING.load(SeqCst) > 0 || PAGE.lock().unwrap().is_some_and(|t| t.elapsed() < Duration::from_secs(3));
        if !live { thread::sleep(Duration::from_secs(1)); }
        let Ok((v, jpeg)) = look(peer, live) else { thread::sleep(Duration::from_secs(1)); continue };
        *seen.lock().unwrap() = Instant::now();
        let n = v["n"].as_u64().unwrap_or(0);
        if jpeg.is_empty() || n <= last.load(SeqCst) { continue; }
        let Ok((w, h, bgr)) = unpack(&jpeg) else { continue };
        let turn = v["turn"].as_u64().unwrap_or(0);
        let p = nv12(&bgr, w, h, turn as usize, W, H);
        let mut s = SHOWN.0.lock().unwrap();
        if last.fetch_max(n, SeqCst) < n { *s = (s.0 + 1, Some(Arc::new(p))); *CAME.lock().unwrap() = Some((turn, Arc::new(jpeg))); SHOWN.1.notify_all(); }
    }
}
fn unpack(jpeg: &[u8]) -> Result<(usize, usize, Vec<u8>)> {
    unsafe {
        let f: IWICImagingFactory = CoCreateInstance(&CLSID_WICImagingFactory, None, CLSCTX_INPROC_SERVER)?;
        let s = SHCreateMemStream(Some(jpeg)).ok_or(E_OUTOFMEMORY)?;
        // Only the JPEG reader: a phone has no reason to send anything else.
        let d = f.CreateDecoder(&GUID_ContainerFormatJpeg, std::ptr::null())?;
        d.Initialize(&s, WICDecodeMetadataCacheOnDemand)?;
        let p = WICConvertBitmapSource(&GUID_WICPixelFormat24bppBGR, &d.GetFrame(0)?)?;
        let (mut w, mut h) = (0, 0);
        p.GetSize(&mut w, &mut h)?;
        if w < 2 || h < 2 || w > 4096 || h > 4096 { return Err(E_INVALIDARG.into()); }
        let mut b = vec![0; (w * h * 3) as usize];
        p.CopyPixels(std::ptr::null(), w * 3, &mut b)?;
        Ok((w as usize, h as usize, b))
    }
}
/// Turns a picture clockwise by 0, 90, 180 or 270 degrees and fits it into a black frame, in the form cameras use: brightness, then colour at half size.
fn nv12(bgr: &[u8], w: usize, h: usize, turn: usize, to_w: usize, to_h: usize) -> Vec<u8> {
    let (tw, th) = if turn % 180 == 90 { (h, w) } else { (w, h) };
    let (fw, fh) = if tw * to_h > th * to_w { (to_w, (th * to_w / tw) & !1) } else { ((tw * to_h / th) & !1, to_h) };
    let (x0, y0) = (((to_w - fw) / 2) & !1, ((to_h - fh) / 2) & !1);
    let mut out = vec![16; to_w * to_h * 3 / 2];
    out[to_w * to_h..].fill(128);
    let (light, colour) = out.split_at_mut(to_w * to_h);
    // Where one step to the right leads in the original. Worked out once, because this runs for every dot of every picture.
    let step = match turn { 90 => -(w as isize), 180 => -1, 270 => w as isize, _ => 1 };
    let across: Vec<isize> = (0..fw).map(|x| (x * tw / fw) as isize * step).collect();
    for y in 0..fh {
        let b = y * th / fh;
        let row = match turn { 90 => (h - 1) * w + b, 180 => (h - b) * w - 1, 270 => w - 1 - b, _ => b * w } as isize;
        for (x, a) in across.iter().enumerate() {
            let p = &bgr[(row + a) as usize * 3..][..3];
            let (b, g, r) = (p[0] as i32, p[1] as i32, p[2] as i32);
            light[(y + y0) * to_w + x + x0] = ((66 * r + 129 * g + 25 * b + 4224) >> 8) as u8;
            if x % 2 == 0 && y % 2 == 0 {
                let at = (y + y0) / 2 * to_w + x + x0;
                colour[at] = ((-38 * r - 74 * g + 112 * b + 32896) >> 8) as u8;
                colour[at + 1] = ((112 * r - 94 * g - 18 * b + 32896) >> 8) as u8;
            }
        }
    }
    out
}

/// Hands pictures to Windows' camera service. Only this user may write; only Windows' own services may read.
fn serve() -> Result<()> {
    unsafe {
        let mut d = PSECURITY_DESCRIPTOR::default();
        ConvertStringSecurityDescriptorToSecurityDescriptorW(w!("D:P(A;;GA;;;OW)(A;;GR;;;LS)(A;;GR;;;SY)"), SDDL_REVISION_1, &mut d, None)?; // kept for as long as Wrap runs
        let a = SECURITY_ATTRIBUTES { nLength: size_of::<SECURITY_ATTRIBUTES>() as u32, lpSecurityDescriptor: d.0, bInheritHandle: false.into() };
        let mut first = FILE_FLAG_FIRST_PIPE_INSTANCE; // nobody else may already be posing as Wrap
        loop {
            let h = CreateNamedPipeW(PIPE, PIPE_ACCESS_OUTBOUND | first, PIPE_TYPE_BYTE | PIPE_REJECT_REMOTE_CLIENTS, PIPE_UNLIMITED_INSTANCES, (W * H * 3 / 2) as u32, 0, 0, Some(&a));
            if h.is_invalid() { return Err(Error::from_thread()); }
            first = FILE_FLAGS_AND_ATTRIBUTES(0);
            let _ = ConnectNamedPipe(h, None); // an error here also means: already connected
            let f = File::from_raw_handle(h.0);
            thread::spawn(move || { WATCHING.fetch_add(1, SeqCst); hand_over(f); WATCHING.fetch_sub(1, SeqCst); });
        }
    }
}
fn hand_over(mut f: File) {
    let mut had = 0;
    loop {
        let p = {
            // Repeated twice a second when nothing is new, so a reader that left is noticed and one that waits is never stuck.
            let s = SHOWN.1.wait_timeout_while(SHOWN.0.lock().unwrap(), Duration::from_millis(500), |s| s.0 == had).unwrap().0;
            had = s.0; s.1.clone()
        };
        let live = live();
        if f.write_all(p.as_deref().filter(|_| live).map_or(dark(), |p| p)).is_err() { return; }
    }
}
fn dark() -> &'static [u8] {
    static D: OnceLock<Vec<u8>> = OnceLock::new();
    D.get_or_init(|| { let mut v = vec![24; W * H]; v.resize(W * H * 3 / 2, 128); v })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn turns_and_fits_the_picture() {
        // White in the top left corner of a 4x2 picture, black elsewhere.
        let mut b = vec![0; 4 * 2 * 3]; b[..3].fill(255);
        let bright = |turn, w, h| { let p = nv12(&b, 4, 2, turn, w, h); assert_eq!(p.len(), w * h * 3 / 2); (0..w * h).filter(|i| p[*i] > 200).map(|i| (i % w, i / w)).collect::<Vec<_>>() };
        assert_eq!(bright(0, 4, 2), [(0, 0)]);
        assert_eq!(bright(90, 2, 4), [(1, 0)], "clockwise, so top left becomes top right");
        assert_eq!(bright(180, 4, 2), [(3, 1)]);
        assert_eq!(bright(270, 2, 4), [(0, 3)]);
        assert_eq!(bright(90, 8, 4), [(3, 0)], "upright pictures stand in the middle");
        let red = nv12(&[0, 0, 255].repeat(4), 2, 2, 0, 2, 2);
        assert_eq!((red[0], red[4], red[5]), (82, 90, 240));
    }
    #[test]
    fn reads_what_a_phone_sends_and_nothing_else() {
        let _ = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
        let mut j = vec![];
        jpeg_encoder::Encoder::new(&mut j, 90).encode(&[200u8; 16 * 8 * 3], 16, 8, jpeg_encoder::ColorType::Rgb).unwrap();
        let (w, h, b) = unpack(&j).unwrap();
        assert_eq!((w, h, b.len()), (16, 8, 16 * 8 * 3)); assert!(b.iter().all(|v| (195..=205).contains(v)));
        assert!(unpack(b"not a picture").is_err() && unpack(&j[..20]).is_err() && unpack(&[]).is_err());
    }
}
