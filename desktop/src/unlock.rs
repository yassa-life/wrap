//! Unlocking Windows with a linked phone. The password is encrypted by Windows for this user, mixed with a random key that only the phone
//! keeps, behind a fingerprint. The part that signs in is unlock/ (a file Windows loads into its lock screen); it has to be built first.
use serde_json::{Value, json};
use std::{io::{Read, Write}, os::windows::{fs::OpenOptionsExt, io::AsRawHandle}, path::PathBuf, sync::{Mutex, OnceLock}, time::{Duration, Instant}};
use windows::{Win32::{Foundation::*, Security::{*, Authorization::*, Credentials::*, Cryptography::*}, System::{Com::CoTaskMemFree, Registry::*, RemoteDesktop::ProcessIdToSessionId, Threading::*}, UI::{Shell::*, WindowsAndMessaging::SW_HIDE}}, core::*};

type Answer = std::result::Result<(Value, Vec<u8>), String>;
type Res<T> = std::result::Result<T, String>;
fn txt(e: Error) -> String { e.message() }

/// cargo build --release -p wrap-unlock --target x86_64-pc-windows-gnullvm
const DLL: &[u8] = include_bytes!("../../target/x86_64-pc-windows-gnullvm/release/wrap_unlock.dll");
/// The same id is in unlock/src/lib.rs.
const ID: &str = "{6B0F1C52-93D4-4E0A-9D1E-57A2C84BE3F6}";
const PROVIDERS: &str = r"SOFTWARE\Microsoft\Windows\CurrentVersion\Authentication\Credential Providers";

/// Where the encrypted password is, set once at start.
pub static FILE: OnceLock<PathBuf> = OnceLock::new();
/// A new key, waiting for the phone to fetch it.
static KEY: Mutex<Option<(String, Instant)>> = Mutex::new(None);
fn file() -> Res<&'static PathBuf> { FILE.get().ok_or("Wrap is still starting".into()) }

/// What a linked phone may ask for. None of it needs the "Phone control" switch, because unlocking needs the key.
pub fn act(op: &str, m: &Value) -> Answer {
    Ok((match op {
        "unlock_key" => {
            let k = KEY.lock().unwrap().take().filter(|k| k.1.elapsed() < Duration::from_secs(600));
            json!({"key": k.ok_or("Choose \"Set up phone unlock\" on the laptop's Wrap page first.")?.0})
        }
        "unlock" => {
            let sealed = std::fs::read(file()?).map_err(|_| "Phone unlock is not set up on this laptop.")?;
            // A key from an earlier setup: the phone then fetches the new one.
            match guard(&sealed, m["key"].as_str().unwrap_or("").as_bytes(), false) { Ok(pw) => { send(&pw)?; json!({"ok": true}) } Err(_) => json!({"stale": true}) }
        }
        _ => return Err("this needs a newer version of Wrap on the laptop".into()),
    }, vec![]))
}

/// Bytes that are wiped when dropped.
pub struct Secret(Vec<u8>);
impl Drop for Secret { fn drop(&mut self) { for c in &mut self.0 { unsafe { std::ptr::write_volatile(c, 0) }; } } }

/// Encrypts or decrypts for this Windows user, together with the phone's key.
fn guard(data: &[u8], key: &[u8], seal: bool) -> Result<Secret> {
    let blob = |b: &[u8]| CRYPT_INTEGER_BLOB { cbData: b.len() as u32, pbData: b.as_ptr() as *mut u8 };
    let (d, k, mut o) = (blob(data), blob(key), CRYPT_INTEGER_BLOB::default());
    unsafe {
        if seal { CryptProtectData(&d, None, Some(&k), None, None, CRYPTPROTECT_UI_FORBIDDEN, &mut o)? } else { CryptUnprotectData(&d, None, Some(&k), None, None, CRYPTPROTECT_UI_FORBIDDEN, &mut o)? }
        let b = std::slice::from_raw_parts_mut(o.pbData, o.cbData as usize); let r = Secret(b.to_vec());
        for c in b { std::ptr::write_volatile(c, 0); }
        LocalFree(Some(HLOCAL(o.pbData.cast()))); Ok(r)
    }
}

/// Hands the password to the lock screen.
fn send(pw: &Secret) -> Res<()> {
    let mut n = 0; unsafe { ProcessIdToSessionId(GetCurrentProcessId(), &mut n) }.map_err(txt)?;
    let end = Instant::now() + Duration::from_secs(4);
    let mut pipe = loop {
        // The other side may only learn who we are, not act as us.
        match std::fs::OpenOptions::new().read(true).write(true).security_qos_flags(0x0001_0000).open(format!(r"\\.\pipe\wrap-unlock-{n}")) {
            Ok(p) => break p,
            Err(_) if Instant::now() < end => std::thread::sleep(Duration::from_millis(150)),
            Err(_) => return Err("The laptop is not locked, or phone unlock is not installed on it.".into()),
        }
    };
    if !owned_by_windows(HANDLE(pipe.as_raw_handle())) { return Err("Something else is pretending to be the lock screen, so nothing was sent.".into()); }
    let mut a = [0; 2];
    pipe.write_all(&pw.0).and_then(|_| pipe.read_exact(&mut a)).map_err(|_| "The lock screen did not answer.")?;
    if &a == b"ok" { Ok(()) } else { Err("The lock screen is not showing your account.".into()) }
}
/// Only Windows itself can make something that belongs to SYSTEM, so another program cannot collect the password.
fn owned_by_windows(h: HANDLE) -> bool {
    let (mut who, mut sd) = (PSID::default(), PSECURITY_DESCRIPTOR::default());
    unsafe {
        let ok = GetSecurityInfo(h, SE_KERNEL_OBJECT, OWNER_SECURITY_INFORMATION, Some(&mut who), None, None, None, Some(&mut sd)).is_ok() && IsWellKnownSid(who, WinLocalSystemSid).as_bool();
        LocalFree(Some(HLOCAL(sd.0))); ok
    }
}

// ---------------------------------------------------------------- Setting up, on the laptop

pub fn is_on() -> bool { file().is_ok_and(|f| f.exists()) }

/// Asks for the password in Windows' own window, checks it, installs the lock screen part and keeps the password encrypted.
pub fn set_up() -> Res<()> {
    let pw = ask()?;
    if !installed() { elevated("--install-unlock")?; }
    let mut key = wrapcore::random_hex(32);
    let sealed = guard(&pw.0, key.as_bytes(), true).map_err(txt)?;
    std::fs::write(file()?, &sealed.0).map_err(|e| e.to_string())?;
    *KEY.lock().unwrap() = Some((std::mem::take(&mut key), Instant::now()));
    Ok(())
}
pub fn turn_off() -> Res<()> {
    *KEY.lock().unwrap() = None;
    if is_on() { std::fs::remove_file(file()?).map_err(|e| e.to_string())?; }
    if installed() { elevated("--remove-unlock")?; }
    Ok(())
}

fn ask() -> Res<Secret> {
    let info = CREDUI_INFOW { cbSize: size_of::<CREDUI_INFOW>() as u32, pszCaptionText: w!("Phone unlock for Wrap"),
        pszMessageText: w!("Type the email address and password of the Microsoft account you use on this laptop, not your PIN. Wrap keeps the password encrypted, and only your phone can open it."), ..Default::default() };
    let (mut package, mut b, mut n) = (0, std::ptr::null_mut(), 0);
    let r = unsafe { CredUIPromptForWindowsCredentialsW(Some(&info), 0, &mut package, None, 0, &mut b, &mut n, None, CREDUIWIN_GENERIC) };
    if r != 0 { return Err("Phone unlock was not set up.".into()); }
    let (mut user, mut pw) = (vec![0u16; 514], Secret(vec![0; 1024])); let (mut un, mut pn) = (514, 511);
    let got = unsafe { CredUnPackAuthenticationBufferW(CRED_PACK_FLAGS(0), b, n, Some(PWSTR(user.as_mut_ptr())), &mut un, None, None, Some(PWSTR(pw.0.as_mut_ptr().cast())), &mut pn) };
    unsafe { for i in 0..n as usize { std::ptr::write_volatile(b.cast::<u8>().add(i), 0); } CoTaskMemFree(Some(b)); }
    got.map_err(txt)?;
    let user = String::from_utf16_lossy(&user); let user = user.split('\0').next().unwrap_or("").trim(); let user = user.rsplit('\\').next().unwrap_or("");
    let mut t = HANDLE::default();
    // Also shows whether Windows takes a password at all: it can be set to accept only Windows Hello.
    unsafe { LogonUserW(&HSTRING::from(user), w!("MicrosoftAccount"), PCWSTR(pw.0.as_ptr().cast()), LOGON32_LOGON_INTERACTIVE, LOGON32_PROVIDER_DEFAULT, &mut t) }.map_err(|e| refused(hello_only(), &e.message()))?;
    let t = unsafe { Owned::new(t) }; let mut me = HANDLE::default(); unsafe { OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut me) }.map_err(txt)?; let me = unsafe { Owned::new(me) };
    let who = |t: HANDLE| { let (mut b, mut n) = ([0u64; 32], 0); unsafe { GetTokenInformation(t, TokenUser, Some(b.as_mut_ptr().cast()), size_of_val(&b) as u32, &mut n) }.map(|_| b) };
    let (x, y) = (who(*t).map_err(txt)?, who(*me).map_err(txt)?);
    if unsafe { EqualSid((*x.as_ptr().cast::<TOKEN_USER>()).User.Sid, (*y.as_ptr().cast::<TOKEN_USER>()).User.Sid) }.is_err() { return Err("That is not the account you are signed in with.".into()); }
    let len = pw.0.chunks(2).position(|c| c == [0, 0]).unwrap_or(0) * 2;
    Ok(Secret(pw.0[..len].to_vec()))
}

/// Windows' own switch "only allow Windows Hello sign-in for Microsoft accounts on this device".
fn hello_only() -> bool {
    let (mut v, mut n) = (0u32, 4);
    unsafe { RegGetValueW(HKEY_LOCAL_MACHINE, w!(r"SOFTWARE\Microsoft\Windows NT\CurrentVersion\PasswordLess\Device"), w!("DevicePasswordLessBuildVersion"), RRF_RT_REG_DWORD, None, Some((&raw mut v).cast()), Some(&mut n)) }.is_ok() && v == 2
}
fn refused(hello_only: bool, why: &str) -> String {
    if !hello_only { return format!("Windows did not accept that: {why}"); }
    "Windows refused it, but your password may be right: this laptop only allows Windows Hello. In Windows Settings, Accounts, Sign-in options, turn off \"only allow Windows Hello sign-in for Microsoft accounts on this device\". Then sign in once with your password and try again.".into()
}

fn dll() -> Res<PathBuf> { place("wrap_unlock.dll") }
/// Files that Windows loads by itself stand where only an administrator can change them.
pub fn place(name: &str) -> Res<PathBuf> {
    // Asked from Windows, not from the environment: this is also used with administrator rights.
    let p = unsafe { SHGetKnownFolderPath(&FOLDERID_ProgramFiles, KF_FLAG_DEFAULT, None) }.map_err(txt)?;
    let d = PathBuf::from(unsafe { p.to_string() }.unwrap_or_default()); unsafe { CoTaskMemFree(Some(p.0.cast())) };
    Ok(d.join("Wrap").join(name))
}
/// Any build counts: two builds of the same code differ. Give the file a new name when what it expects changes.
fn installed() -> bool {
    let mut n = 0;
    dll().is_ok_and(|d| d.is_file()) && unsafe { RegGetValueW(HKEY_LOCAL_MACHINE, &HSTRING::from(format!(r"{PROVIDERS}\{ID}")), None, RRF_RT_REG_SZ, None, None, Some(&mut n)) }.is_ok()
}
/// Runs this program once as administrator, after Windows asked the owner.
pub fn elevated(what: &str) -> Res<()> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?; let (exe, what) = (HSTRING::from(exe.as_path()), HSTRING::from(what));
    let mut i = SHELLEXECUTEINFOW { cbSize: size_of::<SHELLEXECUTEINFOW>() as u32, fMask: SEE_MASK_NOCLOSEPROCESS, lpVerb: w!("runas"), lpFile: PCWSTR(exe.as_ptr()), lpParameters: PCWSTR(what.as_ptr()), nShow: SW_HIDE.0, ..Default::default() };
    unsafe {
        ShellExecuteExW(&mut i).map_err(|_| "Windows needs your permission for this, and it was not given.")?;
        let p = Owned::new(i.hProcess); WaitForSingleObject(*p, 60_000); let mut code = 1;
        GetExitCodeProcess(*p, &mut code).map_err(txt)?;
        if code == 0 { Ok(()) } else { Err("Windows could not change that part. Restart the laptop and try again.".into()) }
    }
}
pub fn set(key: &str, name: Option<&str>, v: &str) -> bool {
    let v: Vec<u16> = v.encode_utf16().chain([0]).collect(); let name = name.map(HSTRING::from);
    unsafe { RegSetKeyValueW(HKEY_LOCAL_MACHINE, &HSTRING::from(key), name.as_ref().map_or(PCWSTR::null(), |n| PCWSTR(n.as_ptr())), REG_SZ.0, Some(v.as_ptr().cast()), v.len() as u32 * 2) }.is_ok()
}
pub fn forget(key: &str) -> bool { matches!(unsafe { RegDeleteTreeW(HKEY_LOCAL_MACHINE, &HSTRING::from(key)) }, ERROR_SUCCESS | ERROR_FILE_NOT_FOUND) }
/// The administrator part. `None` when the program was started normally.
pub fn admin(arg: &str) -> Option<bool> {
    let class = format!(r"SOFTWARE\Classes\CLSID\{ID}"); let provider = format!(r"{PROVIDERS}\{ID}");
    Some(match arg {
        "--install-unlock" => (|| {
            let d = dll().ok()?; std::fs::create_dir_all(d.parent()?).ok()?; std::fs::write(&d, DLL).ok()?;
            // Told to Windows last, so it never points at a file that is not there. Clearing the start count also undoes the safety stop.
            (forget(r"SOFTWARE\Wrap") && set(&format!(r"{class}\InprocServer32"), None, d.to_str()?) && set(&format!(r"{class}\InprocServer32"), Some("ThreadingModel"), "Apartment") && set(&provider, None, "Wrap")).then_some(())
        })().is_some(),
        "--remove-unlock" => {
            let gone = forget(&provider) & forget(&class) & forget(r"SOFTWARE\Wrap");
            if let Ok(d) = dll() { let _ = std::fs::remove_file(&d); if let Some(p) = d.parent() { let _ = std::fs::remove_dir(p); } }
            gone
        }
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn only_the_right_key_opens_the_password() {
        let sealed = guard("pässword".as_bytes(), b"key one", true).unwrap();
        assert!(!sealed.0.windows(4).any(|w| w == b"word"));
        assert_eq!(guard(&sealed.0, b"key one", false).unwrap().0, "pässword".as_bytes());
        assert!(guard(&sealed.0, b"key two", false).is_err()); assert!(guard(&sealed.0, b"", false).is_err());
    }
    #[test] fn says_when_only_hello_is_allowed() { assert!(refused(true, "x").contains("only allows Windows Hello")); assert_eq!(refused(false, "x"), "Windows did not accept that: x"); }
    #[test] fn a_key_is_given_out_once() {
        *KEY.lock().unwrap() = Some(("k".into(), Instant::now()));
        assert_eq!(act("unlock_key", &json!({})).unwrap().0["key"], "k"); assert!(act("unlock_key", &json!({})).is_err()); assert!(act("unlock_other", &json!({})).is_err());
    }
    #[test] fn notices_a_fake_lock_screen() {
        let f = std::env::temp_dir().join(format!("wrap-owner-{}", std::process::id())); let h = std::fs::File::create(&f).unwrap();
        assert!(!owned_by_windows(HANDLE(h.as_raw_handle()))); drop(h); let _ = std::fs::remove_file(f);
    }
    #[test] fn the_ids_match() { assert!(include_str!("../../unlock/src/lib.rs").contains(&format!("0x{}", ID.trim_matches(['{', '}']).to_lowercase().replacen('-', "_", 4)))); }
}
