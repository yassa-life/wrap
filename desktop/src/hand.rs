//! A linked phone as this laptop's mouse, keyboard and screen. The engine only calls this while the owner's switch is on.
//! Windows itself keeps the sign-in screen, administrator prompts and programs run as administrator out of reach.
use serde_json::{Value, json};
use std::{hash::{DefaultHasher, Hash, Hasher}, sync::atomic::{AtomicU64, Ordering::Relaxed}, time::{Duration, Instant}};
use windows::Win32::{Graphics::Gdi::*, Foundation::POINT, UI::{Input::KeyboardAndMouse::*, WindowsAndMessaging::*}};

type Answer = Result<(Value, Vec<u8>), String>;

pub fn act(op: &str, m: &Value) -> Answer {
    match op {
        "input" => {
            for e in m["ev"].as_array().ok_or("bad request")?.iter().take(200) {
                if e["k"] == "lock" { unsafe { windows::Win32::System::Shutdown::LockWorkStation() }.map_err(|e| e.message())?; continue; } // Windows ignores a sent Win+L
                if e["k"] == "move" {
                    // Set directly: Windows would speed up a sent movement, and more so the more the network bundled together.
                    let d = |k: &str| e[k].as_f64().map(|v| v.clamp(-10_000.0, 10_000.0) as i32); let (dx, dy) = d("x").zip(d("y")).ok_or("bad request")?;
                    let mut p = POINT::default();
                    unsafe { GetCursorPos(&mut p).and_then(|_| SetCursorPos(p.x + dx, p.y + dy)) }.map_err(|e| e.message())?;
                    hold(e); continue;
                }
                let list = inputs(e).ok_or("bad request")?;
                hold(e);
                if unsafe { SendInput(&list, size_of::<INPUT>() as i32) } as usize != list.len() {
                    return Err("Windows does not allow control of the window that is open now.".into());
                }
            }
            Ok((json!({"at": pointer()}), vec![]))
        }
        "screen" => screen(m["w"].as_u64().unwrap_or(1280).clamp(320, 2560) as i32, m["seen"].as_str().unwrap_or("")),
        _ => Err("this needs a newer version of the app".into()),
    }
}

/// Counts button presses, so a button is let go if the phone disappears in the middle of a drag.
static PRESS: AtomicU64 = AtomicU64::new(0);
fn hold(e: &Value) {
    let n = PRESS.fetch_add(1, Relaxed) + 1;
    if e["k"] == "down" {
        let b = e["b"].clone();
        std::thread::spawn(move || {
            let mut last = n;
            // shortcut: a drag held perfectly still for 10 seconds is let go too; send a heartbeat from the phone if that annoys.
            loop {
                std::thread::sleep(Duration::from_secs(10));
                let now = PRESS.load(Relaxed);
                if now == last { break; }
                last = now;
            }
            if let Some(up) = inputs(&json!({"k":"up","b":b})) { unsafe { SendInput(&up, size_of::<INPUT>() as i32) }; }
        });
    }
}

fn mouse(data: i32, f: MOUSE_EVENT_FLAGS) -> INPUT {
    INPUT { r#type: INPUT_MOUSE, Anonymous: INPUT_0 { mi: MOUSEINPUT { mouseData: data as u32, dwFlags: f, ..Default::default() } } }
}
fn key(vk: u16, unit: u16, f: KEYBD_EVENT_FLAGS) -> INPUT {
    INPUT { r#type: INPUT_KEYBOARD, Anonymous: INPUT_0 { ki: KEYBDINPUT { wVk: VIRTUAL_KEY(vk), wScan: unit, dwFlags: f, ..Default::default() } } }
}

/// One message from the phone as Windows input. `None` for anything unknown.
fn inputs(e: &Value) -> Option<Vec<INPUT>> {
    let n = |k: &str| e[k].as_f64().map(|v| v.clamp(-10_000.0, 10_000.0) as i32);
    let button = || Some(match e["b"].as_str()? {
        "l" => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
        "r" => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
        "m" => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
        _ => return None,
    });
    Some(match e["k"].as_str()? {
        "down" => vec![mouse(0, button()?.0)],
        "up" => vec![mouse(0, button()?.1)],
        "click" => { let (d, u) = button()?; vec![mouse(0, d), mouse(0, u)] }
        "wheel" => vec![mouse(n("y")?, MOUSEEVENTF_WHEEL), mouse(n("x")?, MOUSEEVENTF_HWHEEL)],
        "text" => e["s"].as_str()?.encode_utf16().take(2000).flat_map(|u| if u == 10 { [key(13, 0, KEYBD_EVENT_FLAGS(0)), key(13, 0, KEYEVENTF_KEYUP)] } else { [key(0, u, KEYEVENTF_UNICODE), key(0, u, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP)] }).collect(),
        "key" => {
            let keys = e["s"].as_str()?.split('+').map(|k| Some(match k {
                "back" => 0x08, "tab" => 0x09, "enter" => 0x0D, "shift" => 0x10, "ctrl" => 0x11, "alt" => 0x12, "esc" => 0x1B, "space" => 0x20, "pgup" => 0x21, "pgdn" => 0x22, "end" => 0x23, "home" => 0x24,
                "left" => 0x25, "up" => 0x26, "right" => 0x27, "down" => 0x28, "del" => 0x2E, "win" => 0x5B, "f4" => 0x73, "f5" => 0x74, "mute" => 0xAD, "quieter" => 0xAE, "louder" => 0xAF, "play" => 0xB3,
                k if k.len() == 1 && k.as_bytes()[0].is_ascii_lowercase() => k.as_bytes()[0].to_ascii_uppercase() as u16,
                _ => return None,
            })).collect::<Option<Vec<u16>>>()?;
            // Without the "extended" mark, Windows takes the arrows and their neighbours for number pad keys.
            let f = |k: u16| if matches!(k, 0x21..=0x2E | 0x5B) { KEYEVENTF_EXTENDEDKEY } else { KEYBD_EVENT_FLAGS(0) };
            keys.iter().map(|&k| key(k, 0, f(k))).chain(keys.iter().rev().map(|&k| key(k, 0, f(k) | KEYEVENTF_KEYUP))).collect()
        }
        _ => return None,
    })
}

/// The main screen with its pointer, `w` pixels wide, as top-down BGRA.
fn grab(w: i32) -> Option<(i32, i32, Vec<u8>)> {
    unsafe {
        let (sw, sh) = (GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN));
        let w = w.min(sw); let h = sh * w / sw.max(1);
        let scr = GetDC(None); let dc = CreateCompatibleDC(Some(scr)); let bmp = CreateCompatibleBitmap(scr, w, h);
        let old = SelectObject(dc, bmp.into());
        // Full size is three times quicker than shrinking smoothly.
        let mut ok = if w == sw { BitBlt(dc, 0, 0, w, h, Some(scr), 0, 0, SRCCOPY).is_ok() } else { SetStretchBltMode(dc, HALFTONE); StretchBlt(dc, 0, 0, w, h, Some(scr), 0, 0, sw, sh, SRCCOPY).as_bool() };
        SelectObject(dc, old);
        let mut px = vec![0u8; (w * h * 4) as usize];
        let mut info = BITMAPINFO { bmiHeader: BITMAPINFOHEADER { biSize: size_of::<BITMAPINFOHEADER>() as u32, biWidth: w, biHeight: -h, biPlanes: 1, biBitCount: 32, ..Default::default() }, ..Default::default() };
        ok = ok && GetDIBits(dc, bmp, 0, h as u32, Some(px.as_mut_ptr().cast()), &mut info, DIB_RGB_COLORS) == h;
        let _ = DeleteObject(bmp.into()); let _ = DeleteDC(dc); ReleaseDC(None, scr);
        ok.then_some((w, h, px))
    }
}

/// Waits up to a second for the screen to change, so a still screen sends no pictures.
/// shortcut: whole JPEG pictures, about 1 to 3 MB a second while things move; use H.264 if this must work on slow links.
/// Where the pointer is, from 0 to 1 across the main screen. The phone draws it itself, so it does not wait for the next picture.
fn pointer() -> [f64; 2] {
    let mut p = POINT::default();
    unsafe { let _ = GetCursorPos(&mut p); [p.x as f64 / GetSystemMetrics(SM_CXSCREEN).max(1) as f64, p.y as f64 / GetSystemMetrics(SM_CYSCREEN).max(1) as f64] }
}

fn screen(w: i32, seen: &str) -> Answer {
    let (t, at) = (Instant::now(), pointer());
    loop {
        let (w, h, px) = grab(w).ok_or("The screen cannot be read now. It may be locked.")?;
        let mut s = DefaultHasher::new(); px.hash(&mut s); let hash = format!("{:x}", s.finish());
        if hash != seen {
            let mut jpeg = vec![];
            jpeg_encoder::Encoder::new(&mut jpeg, 65).encode(&px, w as u16, h as u16, jpeg_encoder::ColorType::Bgra).map_err(|e| e.to_string())?;
            return Ok((json!({"w": w, "h": h, "hash": hash, "at": pointer()}), jpeg));
        }
        if pointer() != at || t.elapsed() > Duration::from_secs(1) { return Ok((json!({"hash": hash, "at": pointer()}), vec![])); }
        std::thread::sleep(Duration::from_millis(30));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn count(e: Value) -> Option<usize> { inputs(&e).map(|v| v.len()) }
    #[test]
    fn understands_the_phone_and_refuses_the_rest() {
        assert_eq!(count(json!({"k":"click","b":"l"})), Some(2));
        assert_eq!(count(json!({"k":"key","s":"ctrl+c"})), Some(4));
        assert_eq!(count(json!({"k":"text","s":"aé😀"})), Some(8), "an emoji is two units, each pressed and released");
        for bad in [json!({}), json!({"k":"click","b":"x"}), json!({"k":"key","s":"ctrl+nope"}), json!({"k":"key","s":""}), json!({"k":"move","x":1})] { assert_eq!(count(bad.clone()), None, "{bad}"); }
    }
}
