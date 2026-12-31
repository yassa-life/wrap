//! Signs the owner in on the Windows lock screen when Wrap hands over the password that the phone opened.
//! Windows loads this into its sign-in screen as SYSTEM, so nothing here may panic, block or trust its caller.
//! It shows nothing until a password arrives. If Windows cannot start the sign-in screen, Safe Mode leaves this file out.
#![allow(non_snake_case)]
use std::{ffi::c_void, mem::size_of, sync::{Arc, Mutex, MutexGuard, atomic::{AtomicBool, Ordering::SeqCst}}, thread::JoinHandle, time::{Duration, Instant}};
use windows::{
    Win32::{
        Foundation::*, Graphics::Gdi::HBITMAP,
        Security::{Authentication::Identity::*, Authorization::*, Credentials::*, *},
        Storage::{EnhancedStorage::PKEY_Identity_QualifiedUserName, FileSystem::*},
        System::{Com::*, Pipes::*, Registry::*, RemoteDesktop::ProcessIdToSessionId, Threading::*},
        UI::Shell::*,
    },
    core::*,
};

/// The same id is in desktop/src/unlock.rs.
const ID: GUID = GUID::from_u128(0x6b0f1c52_93d4_4e0a_9d1e_57a2c84be3f6);
const KEY: PCWSTR = w!(r"SOFTWARE\Wrap");
const STARTS: PCWSTR = w!("UnlockStarts");

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(|e| e.into_inner()) }

/// A password, wiped when it is dropped. Ends with a zero.
struct Secret(Vec<u16>);
impl Drop for Secret { fn drop(&mut self) { for c in &mut self.0 { unsafe { std::ptr::write_volatile(c, 0) }; } } }

#[derive(Default)]
struct Shared {
    /// Who is on the lock screen: user id and full name.
    users: Mutex<Vec<(String, String)>>,
    ready: Mutex<Option<(String, String, Secret)>>,
    stop: AtomicBool,
}

// ---------------------------------------------------------------- Loading

/// Counts starts that did not last. After three in a row this file stays out of the way, so a fault here cannot keep the owner locked out.
fn starts() -> u32 {
    let (mut n, mut size) = (0u32, 4u32);
    let _ = unsafe { RegGetValueW(HKEY_LOCAL_MACHINE, KEY, STARTS, RRF_RT_REG_DWORD, None, Some((&raw mut n).cast()), Some(&mut size)) };
    n
}
fn set_starts(n: u32) { let _ = unsafe { RegSetKeyValueW(HKEY_LOCAL_MACHINE, KEY, STARTS, REG_DWORD.0, Some((&raw const n).cast()), 4) }; }

#[implement(IClassFactory)]
struct Factory;
impl IClassFactory_Impl for Factory_Impl {
    fn CreateInstance(&self, outer: Ref<IUnknown>, iid: *const GUID, out: *mut *mut c_void) -> Result<()> {
        if out.is_null() || iid.is_null() { return Err(E_POINTER.into()); }
        unsafe { *out = std::ptr::null_mut() };
        if outer.is_some() { return Err(CLASS_E_NOAGGREGATION.into()); }
        let p: ICredentialProvider = Provider::default().into();
        unsafe { p.query(iid, out).ok() }
    }
    fn LockServer(&self, _: BOOL) -> Result<()> { Ok(()) }
}

#[unsafe(no_mangle)]
unsafe extern "system" fn DllGetClassObject(class: *const GUID, iid: *const GUID, out: *mut *mut c_void) -> HRESULT {
    if class.is_null() || iid.is_null() || out.is_null() { return E_POINTER; }
    unsafe { *out = std::ptr::null_mut() };
    let n = starts();
    if unsafe { *class } != ID || n >= 3 { return CLASS_E_CLASSNOTAVAILABLE; }
    set_starts(n + 1);
    let f: IClassFactory = Factory.into();
    unsafe { f.query(iid, out) }
}
/// Never unloaded: the sign-in screen ends soon anyway, and unloading under a running thread would crash it.
#[unsafe(no_mangle)]
extern "system" fn DllCanUnloadNow() -> HRESULT { S_FALSE }

// ---------------------------------------------------------------- Provider

#[implement(ICredentialProvider, ICredentialProviderSetUserArray)]
#[derive(Default)]
struct Provider { s: Arc<Shared>, listener: Mutex<Option<JoinHandle<()>>> }

/// Windows' own sign-in sample also calls this from its second thread.
struct Events(ICredentialProviderEvents, usize);
unsafe impl Send for Events {}
impl Events { fn changed(&self) { let _ = unsafe { self.0.CredentialsChanged(self.1) }; } }

impl ICredentialProvider_Impl for Provider_Impl {
    fn SetUsageScenario(&self, cpus: CREDENTIAL_PROVIDER_USAGE_SCENARIO, _: u32) -> Result<()> {
        // Windows 10 and later mostly say "logon" for a locked screen too.
        if cpus == CPUS_LOGON || cpus == CPUS_UNLOCK_WORKSTATION { Ok(()) } else { Err(E_NOTIMPL.into()) }
    }
    fn SetSerialization(&self, _: *const CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION) -> Result<()> { Err(E_NOTIMPL.into()) }
    fn Advise(&self, e: Ref<ICredentialProviderEvents>, context: usize) -> Result<()> {
        self.UnAdvise()?;
        let e = Events(e.ok()?.clone(), context);
        let s = self.s.clone(); s.stop.store(false, SeqCst);
        *lock(&self.listener) = std::thread::Builder::new().spawn(move || listen(&s, &e)).ok();
        Ok(())
    }
    fn UnAdvise(&self) -> Result<()> {
        self.s.stop.store(true, SeqCst);
        if let Some(t) = lock(&self.listener).take() { let _ = t.join(); set_starts(0); }
        Ok(())
    }
    fn GetFieldDescriptorCount(&self) -> Result<u32> { Ok(1) }
    fn GetFieldDescriptorAt(&self, i: u32) -> Result<*mut CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR> {
        if i != 0 { return Err(E_INVALIDARG.into()); }
        let label = unsafe { SHStrDupW(w!("Wrap"))? };
        let d = unsafe { CoTaskMemAlloc(size_of::<CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR>()) } as *mut CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR;
        if d.is_null() { return Err(E_OUTOFMEMORY.into()); }
        unsafe { d.write(CREDENTIAL_PROVIDER_FIELD_DESCRIPTOR { dwFieldID: 0, cpft: CPFT_LARGE_TEXT, pszLabel: label, guidFieldType: GUID::zeroed() }) };
        Ok(d)
    }
    fn GetCredentialCount(&self, count: *mut u32, default: *mut u32, auto: *mut BOOL) -> Result<()> {
        if count.is_null() || default.is_null() || auto.is_null() { return Err(E_POINTER.into()); }
        let has = lock(&self.s.ready).is_some();
        unsafe { *count = has as u32; *default = if has { 0 } else { u32::MAX }; *auto = has.into(); }
        Ok(())
    }
    fn GetCredentialAt(&self, i: u32) -> Result<ICredentialProviderCredential> {
        let sid = lock(&self.s.ready).as_ref().map(|r| r.0.clone());
        match sid { Some(sid) if i == 0 => { let c: ICredentialProviderCredential2 = Login { s: self.s.clone(), sid }.into(); c.cast() } _ => Err(E_INVALIDARG.into()) }
    }
}
impl ICredentialProviderSetUserArray_Impl for Provider_Impl {
    fn SetUserArray(&self, users: Ref<ICredentialProviderUserArray>) -> Result<()> {
        let u = users.ok()?; let mut l = vec![];
        for i in 0..unsafe { u.GetCount()? } {
            let one = unsafe { u.GetAt(i)? };
            if let (Ok(sid), Ok(name)) = unsafe { (one.GetSid(), one.GetStringValue(&PKEY_Identity_QualifiedUserName)) } { l.push((take(sid), take(name))); }
        }
        *lock(&self.s.users) = l;
        Ok(())
    }
}
/// Copies a string that Windows allocated, then frees it.
fn take(p: PWSTR) -> String {
    if p.is_null() { return String::new(); }
    let s = String::from_utf16_lossy(unsafe { p.as_wide() }); unsafe { CoTaskMemFree(Some(p.0.cast())) }; s
}

// ---------------------------------------------------------------- Waiting for Wrap

fn pipe_name() -> Option<HSTRING> { let mut n = 0; unsafe { ProcessIdToSessionId(GetCurrentProcessId(), &mut n) }.ok()?; Some(format!(r"\\.\pipe\wrap-unlock-{n}").into()) }

fn listen(s: &Shared, e: &Events) {
    let Some(name) = pipe_name() else { return };
    // Owned by SYSTEM, which Wrap checks before it sends anything. Only people signed in at this computer may connect.
    let rights = if cfg!(test) { w!("D:P(A;;GRGW;;;IU)") } else { w!("O:SYD:P(A;;GA;;;SY)(A;;GRGW;;;IU)") };
    let mut sd = PSECURITY_DESCRIPTOR::default();
    if unsafe { ConvertStringSecurityDescriptorToSecurityDescriptorW(rights, SDDL_REVISION_1, &mut sd, None) }.is_err() { return; }
    let sa = SECURITY_ATTRIBUTES { nLength: size_of::<SECURITY_ATTRIBUTES>() as u32, lpSecurityDescriptor: sd.0, bInheritHandle: FALSE };
    let started = Instant::now(); let mut settled = false;
    // Never waits inside Windows, so stopping is always quick.
    let pipe = unsafe { CreateNamedPipeW(&name, PIPE_ACCESS_DUPLEX | FILE_FLAG_FIRST_PIPE_INSTANCE, PIPE_TYPE_MESSAGE | PIPE_READMODE_MESSAGE | PIPE_NOWAIT | PIPE_REJECT_REMOTE_CLIENTS, 1, 16, 1024, 0, Some(&sa)) };
    unsafe { LocalFree(Some(HLOCAL(sd.0))) };
    if pipe == INVALID_HANDLE_VALUE { return; }
    while !s.stop.load(SeqCst) {
        if !settled && started.elapsed() > Duration::from_secs(5) { settled = true; set_starts(0); }
        let _ = unsafe { ConnectNamedPipe(pipe, None) };
        if unsafe { GetLastError() } == ERROR_PIPE_CONNECTED {
            let got = receive(s, pipe);
            let _ = unsafe { WriteFile(pipe, Some(if got.is_some() { b"ok" } else { b"no" }), None, None) };
            std::thread::sleep(Duration::from_millis(200)); // lets Wrap read the answer before the connection closes
            let _ = unsafe { DisconnectNamedPipe(pipe) };
            if let Some(r) = got { *lock(&s.ready) = Some(r); e.changed(); }
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    let _ = unsafe { CloseHandle(pipe) };
}
/// Only accepts a password from a program run by one of the people shown on this lock screen, and only for that person.
fn receive(s: &Shared, pipe: HANDLE) -> Option<(String, String, Secret)> {
    let end = Instant::now() + Duration::from_secs(2); let mut b = Secret(vec![0; 512]); let mut n = 0;
    loop {
        let bytes = unsafe { std::slice::from_raw_parts_mut(b.0.as_mut_ptr().cast::<u8>(), 1022) }; // the last character stays zero
        if unsafe { ReadFile(pipe, Some(bytes), Some(&mut n), None) }.is_ok() && n > 0 { break; }
        if unsafe { GetLastError() } != ERROR_NO_DATA || Instant::now() > end || s.stop.load(SeqCst) { return None; }
        std::thread::sleep(Duration::from_millis(20));
    }
    let mut pid = 0; unsafe { GetNamedPipeClientProcessId(pipe, &mut pid) }.ok()?;
    let sid = user_of(pid)?;
    let name = lock(&s.users).iter().find(|u| u.0 == sid)?.1.clone();
    Some((sid, name, b))
}
fn user_of(pid: u32) -> Option<String> {
    unsafe {
        let p = Owned::new(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid).ok()?);
        let mut t = HANDLE::default(); OpenProcessToken(*p, TOKEN_QUERY, &mut t).ok()?; let t = Owned::new(t);
        let (mut b, mut n) = ([0u64; 32], 0); GetTokenInformation(*t, TokenUser, Some(b.as_mut_ptr().cast()), size_of_val(&b) as u32, &mut n).ok()?;
        let mut s = PWSTR::null(); ConvertSidToStringSidW((*b.as_ptr().cast::<TOKEN_USER>()).User.Sid, &mut s).ok()?;
        let r = s.to_string().ok(); LocalFree(Some(HLOCAL(s.0.cast()))); r
    }
}

// ---------------------------------------------------------------- The sign-in itself

#[implement(ICredentialProviderCredential2)]
struct Login { s: Arc<Shared>, sid: String }

impl ICredentialProviderCredential2_Impl for Login_Impl { fn GetUserSid(&self) -> Result<PWSTR> { unsafe { SHStrDupW(&HSTRING::from(&self.sid)) } } }
impl ICredentialProviderCredential_Impl for Login_Impl {
    fn GetSerialization(&self, answer: *mut CREDENTIAL_PROVIDER_GET_SERIALIZATION_RESPONSE, out: *mut CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION, _: *mut PWSTR, _: *mut CREDENTIAL_PROVIDER_STATUS_ICON) -> Result<()> {
        if answer.is_null() || out.is_null() { return Err(E_POINTER.into()); }
        unsafe { *answer = CPGSR_NO_CREDENTIAL_NOT_FINISHED };
        // Taken, not copied: a wrong password is tried once, never in a loop.
        let Some((_, name, secret)) = lock(&self.s.ready).take() else { return Err(E_UNEXPECTED.into()) };
        let package = negotiate()?; let name = HSTRING::from(name);
        // shortcut: these flags are for Microsoft accounts only, local accounts need KERB_INTERACTIVE_UNLOCK_LOGON; setup refuses them until then.
        let flags = CRED_PACK_PROTECTED_CREDENTIALS | CRED_PACK_ID_PROVIDER_CREDENTIALS; let pw = PCWSTR(secret.0.as_ptr()); let mut n = 0;
        let _ = unsafe { CredPackAuthenticationBufferW(flags, &name, pw, None, &mut n) };
        if n == 0 { return Err(Error::from_thread()); }
        let b = unsafe { CoTaskMemAlloc(n as usize) } as *mut u8; if b.is_null() { return Err(E_OUTOFMEMORY.into()); }
        if let Err(e) = unsafe { CredPackAuthenticationBufferW(flags, &name, pw, Some(b), &mut n) } { unsafe { CoTaskMemFree(Some(b.cast())) }; return Err(e); }
        unsafe { *out = CREDENTIAL_PROVIDER_CREDENTIAL_SERIALIZATION { ulAuthenticationPackage: package, clsidCredentialProvider: ID, cbSerialization: n, rgbSerialization: b }; *answer = CPGSR_RETURN_CREDENTIAL_FINISHED; }
        Ok(())
    }
    fn SetSelected(&self) -> Result<BOOL> { Ok(TRUE) }
    fn GetFieldState(&self, i: u32, state: *mut CREDENTIAL_PROVIDER_FIELD_STATE, active: *mut CREDENTIAL_PROVIDER_FIELD_INTERACTIVE_STATE) -> Result<()> {
        if i != 0 || state.is_null() || active.is_null() { return Err(E_INVALIDARG.into()); }
        unsafe { *state = CPFS_DISPLAY_IN_BOTH; *active = CPFIS_NONE; } Ok(())
    }
    fn GetStringValue(&self, i: u32) -> Result<PWSTR> { if i == 0 { unsafe { SHStrDupW(w!("Unlocking with your phone")) } } else { Err(E_INVALIDARG.into()) } }
    fn Advise(&self, _: Ref<ICredentialProviderCredentialEvents>) -> Result<()> { Ok(()) }
    fn UnAdvise(&self) -> Result<()> { Ok(()) }
    fn SetDeselected(&self) -> Result<()> { Ok(()) }
    fn ReportResult(&self, _: NTSTATUS, _: NTSTATUS, _: *mut PWSTR, _: *mut CREDENTIAL_PROVIDER_STATUS_ICON) -> Result<()> { Ok(()) }
    fn GetBitmapValue(&self, _: u32) -> Result<HBITMAP> { Err(E_NOTIMPL.into()) }
    fn GetCheckboxValue(&self, _: u32, _: *mut BOOL, _: *mut PWSTR) -> Result<()> { Err(E_NOTIMPL.into()) }
    fn GetSubmitButtonValue(&self, _: u32) -> Result<u32> { Err(E_NOTIMPL.into()) }
    fn GetComboBoxValueCount(&self, _: u32, _: *mut u32, _: *mut u32) -> Result<()> { Err(E_NOTIMPL.into()) }
    fn GetComboBoxValueAt(&self, _: u32, _: u32) -> Result<PWSTR> { Err(E_NOTIMPL.into()) }
    fn SetStringValue(&self, _: u32, _: &PCWSTR) -> Result<()> { Err(E_NOTIMPL.into()) }
    fn SetCheckboxValue(&self, _: u32, _: BOOL) -> Result<()> { Err(E_NOTIMPL.into()) }
    fn SetComboBoxSelectedValue(&self, _: u32, _: u32) -> Result<()> { Err(E_NOTIMPL.into()) }
    fn CommandLinkClicked(&self, _: u32) -> Result<()> { Err(E_NOTIMPL.into()) }
}
fn negotiate() -> Result<u32> {
    let mut h = HANDLE::default(); unsafe { LsaConnectUntrusted(&mut h) }.ok()?;
    let mut n = *b"Negotiate\0"; let name = LSA_STRING { Length: 9, MaximumLength: 10, Buffer: PSTR(n.as_mut_ptr()) }; let mut id = 0;
    let r = unsafe { LsaLookupAuthenticationPackage(h, &name, &mut id) }; let _ = unsafe { LsaDeregisterLogonProcess(h) };
    r.ok()?; Ok(id)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::{Read, Write}, sync::mpsc};
    use windows::Win32::System::Com::StructuredStorage::PROPVARIANT;

    #[implement(ICredentialProviderEvents)] struct Told(mpsc::Sender<usize>);
    impl ICredentialProviderEvents_Impl for Told_Impl { fn CredentialsChanged(&self, c: usize) -> Result<()> { let _ = self.0.send(c); Ok(()) } }
    #[implement(ICredentialProviderUser)] struct User(String);
    impl ICredentialProviderUser_Impl for User_Impl {
        fn GetSid(&self) -> Result<PWSTR> { unsafe { SHStrDupW(&HSTRING::from(&self.0)) } }
        fn GetProviderID(&self) -> Result<GUID> { Err(E_NOTIMPL.into()) }
        fn GetStringValue(&self, _: *const PROPERTYKEY) -> Result<PWSTR> { unsafe { SHStrDupW(w!(r"MicrosoftAccount\someone@example.com")) } }
        fn GetValue(&self, _: *const PROPERTYKEY) -> Result<PROPVARIANT> { Err(E_NOTIMPL.into()) }
    }
    #[implement(ICredentialProviderUserArray)] struct Users(String);
    impl ICredentialProviderUserArray_Impl for Users_Impl {
        fn SetProviderFilter(&self, _: *const GUID) -> Result<()> { Ok(()) }
        fn GetAccountOptions(&self) -> Result<CREDENTIAL_PROVIDER_ACCOUNT_OPTIONS> { Err(E_NOTIMPL.into()) }
        fn GetCount(&self) -> Result<u32> { Ok(1) }
        fn GetAt(&self, _: u32) -> Result<ICredentialProviderUser> { Ok(User(self.0.clone()).into()) }
    }
    fn send(text: &str) -> String {
        let name = pipe_name().unwrap().to_string(); let end = Instant::now() + Duration::from_secs(5);
        let mut f = loop { match std::fs::OpenOptions::new().read(true).write(true).open(&name) { Ok(f) => break f, Err(e) => assert!(Instant::now() < end, "{e}") } std::thread::sleep(Duration::from_millis(50)); };
        let b: Vec<u8> = text.encode_utf16().flat_map(u16::to_le_bytes).collect(); f.write_all(&b).unwrap();
        let mut a = [0; 2]; f.read_exact(&mut a).unwrap(); String::from_utf8_lossy(&a).into()
    }
    fn counts(p: &ICredentialProvider) -> (u32, bool) { let (mut n, mut d, mut a) = (9, 0, FALSE); unsafe { p.GetCredentialCount(&mut n, &mut d, &mut a) }.unwrap(); (n, a.as_bool()) }

    /// Plays the part of the Windows lock screen, from loading this file to getting the sign-in data.
    #[test] fn signs_in_once_for_the_right_person() {
        let _ = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
        let mut f: *mut c_void = std::ptr::null_mut();
        assert_eq!(unsafe { DllGetClassObject(&GUID::zeroed(), &IClassFactory::IID, &mut f) }, CLASS_E_CLASSNOTAVAILABLE);
        unsafe { DllGetClassObject(&ID, &IClassFactory::IID, &mut f) }.ok().unwrap();
        let p: ICredentialProvider = unsafe { IClassFactory::from_raw(f).CreateInstance(None) }.unwrap();
        assert!(unsafe { p.SetUsageScenario(CPUS_CREDUI, 0) }.is_err(), "stays out of other password windows");
        unsafe { p.SetUsageScenario(CPUS_LOGON, 0) }.unwrap();
        let (tx, rx) = mpsc::channel(); let told: ICredentialProviderEvents = Told(tx).into();
        let people = |sid: &str| { let u: ICredentialProviderUserArray = Users(sid.into()).into(); unsafe { p.cast::<ICredentialProviderSetUserArray>().unwrap().SetUserArray(&u) }.unwrap() };

        people("S-1-5-21-1-2-3-1001"); unsafe { p.Advise(&told, 7) }.unwrap();
        assert_eq!(send("pässword"), "no", "another person's lock screen"); assert_eq!(counts(&p), (0, false));
        people(&user_of(std::process::id()).unwrap());
        assert_eq!(send("pässword"), "ok"); assert_eq!(rx.recv_timeout(Duration::from_secs(3)), Ok(7)); assert_eq!(counts(&p), (1, true));

        let c = unsafe { p.GetCredentialAt(0) }.unwrap(); let (mut a, mut o) = Default::default();
        unsafe { c.GetSerialization(&mut a, &mut o, &mut PWSTR::null(), &mut Default::default()) }.unwrap();
        assert_eq!(a, CPGSR_RETURN_CREDENTIAL_FINISHED); assert_eq!(o.clsidCredentialProvider, ID);
        let b = unsafe { std::slice::from_raw_parts(o.rgbSerialization, o.cbSerialization as usize) };
        let has = |t: &str| { let t: Vec<u8> = t.encode_utf16().flat_map(u16::to_le_bytes).collect(); b.windows(t.len()).any(|w| w == t) };
        assert_eq!(b[..4], [1, 2, 0, 0], "the form Windows wants for Microsoft accounts"); assert!(has("someone@example.com") && has("MicrosoftAccount") && !has("pässword"));
        assert_eq!(counts(&p), (0, false), "used up"); assert!(unsafe { c.GetSerialization(&mut a, &mut o, &mut PWSTR::null(), &mut Default::default()) }.is_err());

        // A program that connects and says nothing must not hold up the lock screen.
        let _quiet = std::fs::OpenOptions::new().read(true).write(true).open(pipe_name().unwrap().to_string());
        let t = Instant::now(); unsafe { p.UnAdvise() }.unwrap(); assert!(t.elapsed() < Duration::from_secs(1), "{:?}", t.elapsed());
    }
}
