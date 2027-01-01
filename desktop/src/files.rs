//! This laptop's files for a linked phone: look and copy, never change. The engine only calls this while the owner's switch is on.
use serde_json::{Value, json};
use std::{fs, os::windows::fs::MetadataExt, path::{Component, Path, PathBuf}, sync::OnceLock, time::UNIX_EPOCH};
use windows::{Win32::{Foundation::SIZE, Graphics::Gdi::*, System::Com::{COINIT_MULTITHREADED, CoInitializeEx, CoTaskMemFree, CoUninitialize, IBindCtx}, UI::Shell::*}, core::HSTRING};

type Answer = Result<(Value, Vec<u8>), String>;
const HIDDEN: u32 = 2;
const SYSTEM: u32 = 4;
/// Only in the cloud: reading it makes OneDrive download it.
const ONLINE: u32 = 0x40_0000;
const PICTURES: [&str; 20] = ["jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "tif", "tiff", "mp4", "mkv", "mov", "webm", "avi", "m4v", "pdf", "docx", "pptx"];

/// Wrap's own data, with the keys of this laptop.
pub static DATA: OnceLock<PathBuf> = OnceLock::new();

fn known(id: &windows::core::GUID) -> Option<PathBuf> {
    unsafe { let p = SHGetKnownFolderPath(id, KF_FLAG_DEFAULT, None).ok()?; let s = p.to_string().ok(); CoTaskMemFree(Some(p.0.cast())); s.map(PathBuf::from) }
}
/// Keys and saved passwords live here.
fn secret() -> Vec<PathBuf> {
    let app = known(&FOLDERID_RoamingAppData).and_then(|p| p.parent().map(Path::to_path_buf));
    [app, known(&FOLDERID_ProgramData), DATA.get().cloned()].into_iter().flatten().filter_map(|p| p.canonicalize().ok()).collect()
}
/// A folder can be shown if no secret is in it, and it is in none.
fn harmless(real: &Path, secret: &[PathBuf]) -> bool {
    !secret.iter().any(|s| s.starts_with(real) || real.starts_with(s))
}
/// What the phone may see. Asked from Windows each time: OneDrive can move these folders.
pub fn roots(extra: &str) -> Vec<PathBuf> {
    let own = [FOLDERID_Desktop, FOLDERID_Documents, FOLDERID_Downloads, FOLDERID_Pictures, FOLDERID_Videos, FOLDERID_Music];
    let secret = secret(); let mut out: Vec<PathBuf> = vec![];
    for p in own.iter().filter_map(known).chain(extra_list(extra)) {
        if !out.contains(&p) && p.canonicalize().is_ok_and(|r| harmless(&r, &secret)) { out.push(p); }
    }
    out
}
pub fn extra_list(extra: &str) -> Vec<PathBuf> { serde_json::from_str(extra).unwrap_or_default() }
/// Why a folder cannot be added, if it cannot.
pub fn refuse(p: &Path) -> Option<&'static str> {
    match p.canonicalize() { Ok(r) if harmless(&r, &secret()) => None, Ok(_) => Some("That folder also holds saved passwords and keys. Choose a folder inside it instead."), Err(_) => Some("That folder cannot be opened.") }
}

/// The path, if it is really inside an allowed folder. The text is checked first, so a name like \\server never reaches the network.
fn allowed(p: &str, roots: &[PathBuf]) -> Result<PathBuf, String> {
    let no = "That folder is not shared with this phone."; let p = Path::new(p);
    let root = roots.iter().find(|r| p.starts_with(r)).ok_or(no)?;
    if p.components().any(|c| matches!(c, Component::ParentDir | Component::CurDir)) { return Err(no.into()); }
    let real = p.canonicalize().map_err(|_| "That is no longer there, or Windows does not allow opening it.")?;
    if real.starts_with(root.canonicalize().map_err(|_| no)?) { Ok(p.to_path_buf()) } else { Err(no.into()) }
}

pub fn act(op: &str, m: &Value, roots: &[PathBuf]) -> Answer {
    match op {
        "files_list" => list(m["path"].as_str().unwrap_or(""), m["from"].as_u64().unwrap_or(0) as usize, roots),
        "files_thumb" => {
            let p = allowed(m["path"].as_str().unwrap_or(""), roots)?;
            let look = fs::metadata(&p).is_ok_and(|d| d.is_file() && d.file_attributes() & ONLINE == 0) && p.extension().is_some_and(|e| PICTURES.contains(&e.to_string_lossy().to_lowercase().as_str()));
            Ok((json!({}), if look { thumb(&p, m["px"].as_u64().unwrap_or(160).clamp(32, 1600) as i32).unwrap_or_default() } else { vec![] }))
        }
        // The engine puts these in the queue, for the phone that asked.
        "files_get" => {
            let l = m["paths"].as_array().filter(|l| !l.is_empty() && l.len() <= 2000).ok_or("bad request")?;
            Ok((json!({"paths": l.iter().map(|p| allowed(p.as_str().unwrap_or(""), roots)).collect::<Result<Vec<_>, _>>()?}), vec![]))
        }
        _ => Err("this needs a newer version of the app".into()),
    }
}

/// One part of a folder: folders first, then by name. `more` is where the next part starts. Links to other places are left out.
fn list(path: &str, from: usize, roots: &[PathBuf]) -> Answer {
    let found: Vec<(PathBuf, fs::Metadata)> = if path.is_empty() {
        roots.iter().filter_map(|p| Some((p.clone(), fs::metadata(p).ok()?))).collect()
    } else {
        let mut l: Vec<_> = fs::read_dir(allowed(path, roots)?).map_err(|_| "Windows does not allow opening that folder.")?.flatten().filter_map(|e| Some((e.path(), e.metadata().ok()?)))
            .filter(|(p, d)| !d.is_symlink() && d.file_attributes() & (HIDDEN | SYSTEM) == 0 && p.to_str().is_some()).collect();
        l.sort_by_cached_key(|(p, d)| (!d.is_dir(), p.file_name().unwrap_or_default().to_string_lossy().to_lowercase()));
        l
    };
    // One message holds 256 KB.
    let (mut out, mut bytes, all) = (vec![], 0, found.len());
    for (p, d) in found.into_iter().skip(from) {
        let name = p.file_name().unwrap_or(p.as_os_str()).to_string_lossy().into_owned();
        bytes += 2 * p.as_os_str().len() + name.len() + 100;
        if bytes > 200_000 && !out.is_empty() { break; }
        let ms = |t: std::io::Result<std::time::SystemTime>| t.ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map_or(0, |t| t.as_millis() as u64);
        out.push(json!({"name": name, "path": p, "dir": d.is_dir(), "size": if d.is_dir() { 0 } else { d.len() }, "time": ms(d.modified()), "made": ms(d.created()), "online": d.file_attributes() & ONLINE != 0}));
    }
    let next = from + out.len();
    Ok((json!({"items": out, "more": (next < all).then_some(next)}), vec![]))
}

/// The small picture that Explorer shows, as a JPEG.
fn thumb(p: &Path, px: i32) -> Option<Vec<u8>> {
    unsafe {
        let com = CoInitializeEx(None, COINIT_MULTITHREADED).is_ok();
        let jpeg = (|| {
            let f: IShellItemImageFactory = SHCreateItemFromParsingName(&HSTRING::from(p), None::<&IBindCtx>).ok()?;
            let bmp = f.GetImage(SIZE { cx: px, cy: px }, SIIGBF_THUMBNAILONLY).ok()?;
            let mut b = BITMAP::default(); GetObjectW(bmp.into(), size_of::<BITMAP>() as i32, Some((&raw mut b).cast()));
            let (w, h) = (b.bmWidth, b.bmHeight);
            let mut bits = vec![0u8; (w.max(0) * h.max(0) * 4) as usize];
            let mut info = BITMAPINFO { bmiHeader: BITMAPINFOHEADER { biSize: size_of::<BITMAPINFOHEADER>() as u32, biWidth: w, biHeight: -h, biPlanes: 1, biBitCount: 32, ..Default::default() }, ..Default::default() };
            let dc = CreateCompatibleDC(None);
            let ok = w > 0 && GetDIBits(dc, bmp, 0, h as u32, Some(bits.as_mut_ptr().cast()), &mut info, DIB_RGB_COLORS) == h;
            let _ = DeleteDC(dc); let _ = DeleteObject(bmp.into());
            if !ok { return None; }
            let mut out = vec![];
            jpeg_encoder::Encoder::new(&mut out, 75).encode(&bits, w as u16, h as u16, jpeg_encoder::ColorType::Bgra).ok()?;
            Some(out)
        })();
        if com { CoUninitialize(); }
        jpeg
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn temp(n: &str) -> PathBuf { let d = std::env::temp_dir().join(format!("wrap-files-{n}-{}", std::process::id())); let _ = fs::remove_dir_all(&d); fs::create_dir_all(&d).unwrap(); d }

    #[test] fn nothing_outside_the_shared_folder() {
        let d = temp("out"); let (open, closed) = (d.join("open"), d.join("closed")); fs::create_dir_all(open.join("sub")).unwrap(); fs::create_dir_all(&closed).unwrap(); fs::write(closed.join("key.txt"), "k").unwrap(); fs::write(open.join("a.txt"), "a").unwrap();
        // A junction needs no administrator rights, so it is the likely way out.
        assert!(std::process::Command::new("cmd").args(["/c", "mklink", "/J"]).arg(open.join("way")).arg(&closed).output().unwrap().status.success());
        let roots = [open.clone()]; let t = |p: PathBuf| p.to_str().unwrap().to_string();
        assert!(allowed(&t(open.join("a.txt")), &roots).is_ok() && allowed(&t(open.clone()), &roots).is_ok());
        for bad in [t(closed.join("key.txt")), t(open.join("..").join("closed").join("key.txt")), t(open.join("way").join("key.txt")), t(open.join("way")), t(d.join("open2")), r"\\server\share\x".into(), r"\\.\C:\x".into(), "C:".into(), "".into(), "a.txt".into()] {
            assert!(allowed(&bad, &roots).is_err(), "{bad}");
            assert!(act("files_get", &json!({"paths": [bad]}), &roots).is_err());
        }
        let l = act("files_list", &json!({"path": t(open.clone())}), &roots).unwrap().0;
        assert_eq!(l["items"].as_array().unwrap().iter().map(|i| i["name"].as_str().unwrap()).collect::<Vec<_>>(), ["sub", "a.txt"], "the junction is not shown");
        fs::remove_dir(open.join("way")).unwrap(); let _ = fs::remove_dir_all(d);
    }
    #[test] fn folders_with_secrets_are_refused() {
        let s = [PathBuf::from(r"C:\Users\me\AppData")];
        for bad in [r"C:\", r"C:\Users\me", r"C:\Users\me\AppData", r"C:\Users\me\AppData\Local\x"] { assert!(!harmless(Path::new(bad), &s), "{bad}"); }
        assert!(harmless(Path::new(r"C:\Users\me\Documents"), &s) && harmless(Path::new(r"D:\"), &s));
        assert!(refuse(known(&FOLDERID_Profile).unwrap().as_path()).is_some());
    }
    #[test] fn a_huge_folder_comes_in_parts() {
        let d = temp("big"); let name = "ප".repeat(60);
        for i in 0..1200 { fs::write(d.join(format!("{name}{i}")), "").unwrap(); }
        let roots = [d.clone()]; let (mut from, mut n, mut parts) = (0, 0, 0);
        loop {
            let v = act("files_list", &json!({"path": d, "from": from}), &roots).unwrap().0;
            assert!(v.to_string().len() < 256 * 1024, "fits in one message"); n += v["items"].as_array().unwrap().len(); parts += 1;
            match v["more"].as_u64() { Some(x) => from = x, None => break }
        }
        assert!(n == 1200 && parts > 1); let _ = fs::remove_dir_all(d);
    }
    #[test] fn makes_a_small_picture() {
        let d = temp("pic"); let p = d.join("a.jpg");
        jpeg_encoder::Encoder::new_file(&p, 90).unwrap().encode(&vec![200u8; 800 * 600 * 3], 800, 600, jpeg_encoder::ColorType::Rgb).unwrap();
        let (_, b) = act("files_thumb", &json!({"path": p, "px": 160}), &[d.clone()]).unwrap();
        assert_eq!(b.get(..2), Some(&[0xFF, 0xD8][..]));
        let (_, large) = act("files_thumb", &json!({"path": p, "px": 1280}), &[d.clone()]).unwrap();
        assert!(large.len() > b.len(), "a preview has more detail"); let _ = fs::remove_dir_all(d);
    }
}
