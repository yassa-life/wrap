//! The "Wrap camera" that other programs on this laptop see. Windows' camera service loads this file, so nothing here may panic.
//! It only shows finished pictures that Wrap hands over through a pipe on this computer, and a dark one when there are none.
#![allow(non_snake_case)]
use std::{
    collections::VecDeque, ffi::c_void, fs::OpenOptions, io::Read, os::windows::fs::OpenOptionsExt,
    sync::{Arc, Condvar, Mutex, MutexGuard, atomic::{AtomicBool, Ordering::SeqCst}}, thread, time::{Duration, Instant},
};
use windows::{
    Win32::{
        Foundation::*, Media::{KernelStreaming::*, MediaFoundation::*},
        Storage::FileSystem::SECURITY_IDENTIFICATION, System::Com::{StructuredStorage::PROPVARIANT, *},
    },
    core::*,
};

/// These are also in desktop/src/camera.rs.
const ID: GUID = GUID::from_u128(0x3d8a7e15_6c42_4f0b_8b57_e1f09a6d2c74);
const PIPE: &str = r"\\.\pipe\wrap-camera";
const W: usize = 1280;
const H: usize = 720;
const SIZE: usize = W * H * 3 / 2;
const FRAME: Duration = Duration::from_nanos(33_333_333);

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> { m.lock().unwrap_or_else(|e| e.into_inner()) }

/// Media Foundation objects may be used from any thread.
struct Any<T>(T);
unsafe impl<T> Send for Any<T> {}
impl<T> Any<T> { fn get(&self) -> &T { &self.0 } }

#[derive(Default)]
struct Shared {
    /// Pictures that were asked for, each with the asker's own mark.
    asked: Mutex<(bool, VecDeque<Option<Any<IUnknown>>>)>,
    bell: Condvar,
    picture: Mutex<Option<(Vec<u8>, Instant)>>,
    stop: AtomicBool,
}

// ---------------------------------------------------------------- Loading

#[implement(IClassFactory)]
struct Factory;
impl IClassFactory_Impl for Factory_Impl {
    fn CreateInstance(&self, outer: Ref<IUnknown>, iid: *const GUID, out: *mut *mut c_void) -> Result<()> {
        if out.is_null() || iid.is_null() { return Err(E_POINTER.into()); }
        unsafe { *out = std::ptr::null_mut() };
        if outer.is_some() { return Err(CLASS_E_NOAGGREGATION.into()); }
        let a: IMFActivate = Activate { attrs: attributes()?, source: Mutex::new(None) }.into();
        unsafe { a.query(iid, out).ok() }
    }
    fn LockServer(&self, _: BOOL) -> Result<()> { Ok(()) }
}
#[unsafe(no_mangle)]
unsafe extern "system" fn DllGetClassObject(class: *const GUID, iid: *const GUID, out: *mut *mut c_void) -> HRESULT {
    if class.is_null() || iid.is_null() || out.is_null() { return E_POINTER; }
    unsafe { *out = std::ptr::null_mut() };
    if unsafe { *class } != ID { return CLASS_E_CLASSNOTAVAILABLE; }
    let f: IClassFactory = Factory.into();
    unsafe { f.query(iid, out) }
}
/// Never unloaded: unloading under a running thread would crash the camera service.
#[unsafe(no_mangle)]
extern "system" fn DllCanUnloadNow() -> HRESULT { S_FALSE }

fn attributes() -> Result<IMFAttributes> {
    let mut a = None;
    unsafe { MFCreateAttributes(&mut a, 4)? };
    a.ok_or(E_FAIL.into())
}

/// Windows leaves its own notes on this object before it asks for the camera, so it has to be a full attribute store.
#[implement(IMFActivate)]
struct Activate { attrs: IMFAttributes, source: Mutex<Option<IMFMediaSourceEx>> }
impl IMFActivate_Impl for Activate_Impl {
    fn ActivateObject(&self, iid: *const GUID, out: *mut *mut c_void) -> Result<()> {
        if out.is_null() || iid.is_null() { return Err(E_POINTER.into()); }
        let mut s = lock(&self.source);
        if s.is_none() { *s = Some(source(PIPE, Some(&self.attrs))?); }
        unsafe { s.as_ref().ok_or(E_FAIL)?.query(iid, out).ok() }
    }
    fn ShutdownObject(&self) -> Result<()> { if let Some(s) = lock(&self.source).take() { let _ = unsafe { s.Shutdown() }; } Ok(()) }
    fn DetachObject(&self) -> Result<()> { *lock(&self.source) = None; Ok(()) }
}
macro_rules! raw { ($s:ident.$f:ident($($a:expr),*)) => { unsafe { (Interface::vtable(&$s.attrs).$f)(Interface::as_raw(&$s.attrs), $($a),*).ok() } } }
impl IMFAttributes_Impl for Activate_Impl {
    fn GetItem(&self, k: *const GUID, v: *mut PROPVARIANT) -> Result<()> { unsafe { self.attrs.GetItem(k, (!v.is_null()).then_some(v)) } }
    fn GetItemType(&self, k: *const GUID) -> Result<MF_ATTRIBUTE_TYPE> { unsafe { self.attrs.GetItemType(k) } }
    fn CompareItem(&self, k: *const GUID, v: *const PROPVARIANT) -> Result<BOOL> { unsafe { self.attrs.CompareItem(k, v) } }
    fn Compare(&self, o: Ref<IMFAttributes>, t: MF_ATTRIBUTES_MATCH_TYPE) -> Result<BOOL> { unsafe { self.attrs.Compare(o.as_ref(), t) } }
    fn GetUINT32(&self, k: *const GUID) -> Result<u32> { unsafe { self.attrs.GetUINT32(k) } }
    fn GetUINT64(&self, k: *const GUID) -> Result<u64> { unsafe { self.attrs.GetUINT64(k) } }
    fn GetDouble(&self, k: *const GUID) -> Result<f64> { unsafe { self.attrs.GetDouble(k) } }
    fn GetGUID(&self, k: *const GUID) -> Result<GUID> { unsafe { self.attrs.GetGUID(k) } }
    fn GetStringLength(&self, k: *const GUID) -> Result<u32> { unsafe { self.attrs.GetStringLength(k) } }
    fn GetString(&self, k: *const GUID, v: PWSTR, n: u32, got: *mut u32) -> Result<()> { raw!(self.GetString(k, v, n, got)) }
    fn GetAllocatedString(&self, k: *const GUID, v: *mut PWSTR, n: *mut u32) -> Result<()> { unsafe { self.attrs.GetAllocatedString(k, v, n) } }
    fn GetBlobSize(&self, k: *const GUID) -> Result<u32> { unsafe { self.attrs.GetBlobSize(k) } }
    fn GetBlob(&self, k: *const GUID, v: *mut u8, n: u32, got: *mut u32) -> Result<()> { raw!(self.GetBlob(k, v, n, got)) }
    fn GetAllocatedBlob(&self, k: *const GUID, v: *mut *mut u8, n: *mut u32) -> Result<()> { unsafe { self.attrs.GetAllocatedBlob(k, v, n) } }
    fn GetUnknown(&self, k: *const GUID, iid: *const GUID, out: *mut *mut c_void) -> Result<()> { raw!(self.GetUnknown(k, iid, out)) }
    fn SetItem(&self, k: *const GUID, v: *const PROPVARIANT) -> Result<()> { unsafe { self.attrs.SetItem(k, v) } }
    fn DeleteItem(&self, k: *const GUID) -> Result<()> { unsafe { self.attrs.DeleteItem(k) } }
    fn DeleteAllItems(&self) -> Result<()> { unsafe { self.attrs.DeleteAllItems() } }
    fn SetUINT32(&self, k: *const GUID, v: u32) -> Result<()> { unsafe { self.attrs.SetUINT32(k, v) } }
    fn SetUINT64(&self, k: *const GUID, v: u64) -> Result<()> { unsafe { self.attrs.SetUINT64(k, v) } }
    fn SetDouble(&self, k: *const GUID, v: f64) -> Result<()> { unsafe { self.attrs.SetDouble(k, v) } }
    fn SetGUID(&self, k: *const GUID, v: *const GUID) -> Result<()> { unsafe { self.attrs.SetGUID(k, v) } }
    fn SetString(&self, k: *const GUID, v: &PCWSTR) -> Result<()> { unsafe { self.attrs.SetString(k, *v) } }
    fn SetBlob(&self, k: *const GUID, v: *const u8, n: u32) -> Result<()> { raw!(self.SetBlob(k, v, n)) }
    fn SetUnknown(&self, k: *const GUID, v: Ref<IUnknown>) -> Result<()> { unsafe { self.attrs.SetUnknown(k, v.as_ref()) } }
    fn LockStore(&self) -> Result<()> { unsafe { self.attrs.LockStore() } }
    fn UnlockStore(&self) -> Result<()> { unsafe { self.attrs.UnlockStore() } }
    fn GetCount(&self) -> Result<u32> { unsafe { self.attrs.GetCount() } }
    fn GetItemByIndex(&self, i: u32, k: *mut GUID, v: *mut PROPVARIANT) -> Result<()> { unsafe { self.attrs.GetItemByIndex(i, k, (!v.is_null()).then_some(v)) } }
    fn CopyAllItems(&self, to: Ref<IMFAttributes>) -> Result<()> { unsafe { self.attrs.CopyAllItems(to.as_ref()) } }
}

// ---------------------------------------------------------------- The camera

fn source(pipe: &str, notes: Option<&IMFAttributes>) -> Result<IMFMediaSourceEx> {
    unsafe {
        let t = MFCreateMediaType()?;
        t.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video)?;
        t.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_NV12)?;
        t.SetUINT64(&MF_MT_FRAME_SIZE, (W as u64) << 32 | H as u64)?;
        t.SetUINT64(&MF_MT_FRAME_RATE, 30 << 32 | 1)?;
        t.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, 1 << 32 | 1)?;
        t.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32)?;
        t.SetUINT32(&MF_MT_ALL_SAMPLES_INDEPENDENT, 1)?;
        t.SetUINT32(&MF_MT_FIXED_SIZE_SAMPLES, 1)?;
        t.SetUINT32(&MF_MT_SAMPLE_SIZE, SIZE as u32)?;
        t.SetUINT32(&MF_MT_DEFAULT_STRIDE, W as u32)?;
        let sd = MFCreateStreamDescriptor(0, &[Some(t.clone())])?;
        sd.GetMediaTypeHandler()?.SetCurrentMediaType(&t)?;
        let about = attributes()?;
        for a in [&about, &sd.cast()?] {
            a.SetGUID(&MF_DEVICESTREAM_STREAM_CATEGORY, &PINNAME_VIDEO_CAPTURE)?;
            a.SetUINT32(&MF_DEVICESTREAM_STREAM_ID, 0)?;
            a.SetUINT32(&MF_DEVICESTREAM_FRAMESERVER_SHARED, 1)?;
            a.SetUINT32(&MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color.0 as u32)?;
        }
        let pd = MFCreatePresentationDescriptor(Some(&[Some(sd.clone())]))?;
        pd.SelectStream(0)?;
        let attrs = attributes()?;
        if let Some(n) = notes { n.CopyAllItems(&attrs)?; }
        let s = Arc::new(Shared::default());
        let stream = ComObject::new(Stream { q: MFCreateEventQueue()?, sd, about, source: Mutex::new(None), s: s.clone() });
        let q = Any(stream.q.clone());
        let src: IMFMediaSourceEx = Source { q: MFCreateEventQueue()?, attrs, pd, stream: stream.clone(), s: s.clone(), begun: AtomicBool::new(false) }.into();
        *lock(&stream.source) = Some(src.cast()?);
        let (a, name) = (s.clone(), pipe.to_string());
        let started = thread::Builder::new().spawn(move || take(&a, &name)).and_then(|_| { let s = s.clone(); thread::Builder::new().spawn(move || give(&s, &q)) });
        if started.is_err() { let _ = src.Shutdown(); return Err(E_OUTOFMEMORY.into()); }
        Ok(src)
    }
}

/// Keeps the newest picture from Wrap. Wrap repeats the last one when nothing changes, so a read never hangs for long.
fn take(s: &Shared, pipe: &str) {
    while !s.stop.load(SeqCst) {
        // Lets the other end know who this is, but not act as this service.
        if let Ok(mut f) = OpenOptions::new().read(true).security_qos_flags(SECURITY_IDENTIFICATION.0).open(pipe) {
            let mut b = vec![0; SIZE];
            while !s.stop.load(SeqCst) && f.read_exact(&mut b).is_ok() {
                let old = lock(&s.picture).replace((b, Instant::now()));
                b = old.map_or_else(|| vec![0; SIZE], |o| o.0);
            }
        }
        thread::sleep(Duration::from_millis(300));
    }
}
/// Answers each request with a picture, 30 times a second at most.
fn give(s: &Shared, q: &Any<IMFMediaEventQueue>) {
    let mut due = Instant::now();
    loop {
        let mark = {
            let mut a = lock(&s.asked);
            loop {
                if s.stop.load(SeqCst) { return; }
                if a.0 && let Some(m) = a.1.pop_front() { break m; }
                a = s.bell.wait(a).unwrap_or_else(|e| e.into_inner());
            }
        };
        let now = Instant::now();
        if due > now { thread::sleep(due - now); }
        due = due.max(now) + FRAME;
        let _ = (|| unsafe {
            let p = sample(s)?;
            if let Some(m) = &mark { p.SetUnknown(&MFSampleExtension_Token, m.get())?; }
            q.get().QueueEventParamUnk(MEMediaSample.0 as u32, &GUID::zeroed(), S_OK, &p)
        })();
    }
}
fn sample(s: &Shared) -> Result<IMFSample> {
    unsafe {
        let b = MFCreateMemoryBuffer(SIZE as u32)?;
        let mut to = std::ptr::null_mut();
        b.Lock(&mut to, None, None)?;
        match &*lock(&s.picture) {
            Some((p, at)) if p.len() == SIZE && at.elapsed() < Duration::from_secs(3) => std::ptr::copy_nonoverlapping(p.as_ptr(), to, SIZE),
            _ => { to.write_bytes(24, W * H); to.add(W * H).write_bytes(128, SIZE - W * H); }
        }
        b.Unlock()?;
        b.SetCurrentLength(SIZE as u32)?;
        let p = MFCreateSample()?;
        p.AddBuffer(&b)?;
        p.SetSampleTime(MFGetSystemTime())?;
        p.SetSampleDuration(FRAME.as_nanos() as i64 / 100)?;
        Ok(p)
    }
}

macro_rules! events { ($t:ident) => {
    impl IMFMediaEventGenerator_Impl for $t {
        fn GetEvent(&self, f: MEDIA_EVENT_GENERATOR_GET_EVENT_FLAGS) -> Result<IMFMediaEvent> { unsafe { self.q.GetEvent(f.0) } }
        fn BeginGetEvent(&self, c: Ref<IMFAsyncCallback>, s: Ref<IUnknown>) -> Result<()> { unsafe { self.q.BeginGetEvent(c.as_ref(), s.as_ref()) } }
        fn EndGetEvent(&self, r: Ref<IMFAsyncResult>) -> Result<IMFMediaEvent> { unsafe { self.q.EndGetEvent(r.as_ref()) } }
        fn QueueEvent(&self, t: u32, x: *const GUID, h: HRESULT, v: *const PROPVARIANT) -> Result<()> { unsafe { self.q.QueueEventParamVar(t, x, h, v) } }
    }
    /// There is nothing to adjust: no zoom, no exposure.
    impl IKsControl_Impl for $t {
        fn KsProperty(&self, _: *const KSIDENTIFIER, _: u32, _: *mut c_void, _: u32, _: *mut u32) -> Result<()> { Err(ERROR_SET_NOT_FOUND.to_hresult().into()) }
        fn KsMethod(&self, _: *const KSIDENTIFIER, _: u32, _: *mut c_void, _: u32, _: *mut u32) -> Result<()> { Err(ERROR_SET_NOT_FOUND.to_hresult().into()) }
        fn KsEvent(&self, _: *const KSIDENTIFIER, _: u32, _: *mut c_void, _: u32, _: *mut u32) -> Result<()> { Err(ERROR_SET_NOT_FOUND.to_hresult().into()) }
    }
} }

#[implement(IMFMediaStream2, IKsControl)]
struct Stream { q: IMFMediaEventQueue, sd: IMFStreamDescriptor, about: IMFAttributes, source: Mutex<Option<IMFMediaSource>>, s: Arc<Shared> }
events!(Stream_Impl);
impl Stream {
    fn run(&self, on: bool) { let mut a = lock(&self.s.asked); a.0 = on; if !on { a.1.clear(); } drop(a); self.s.bell.notify_all(); }
    fn tell(&self, e: MF_EVENT_TYPE) -> Result<()> { unsafe { self.q.QueueEventParamVar(e.0 as u32, &GUID::zeroed(), S_OK, &PROPVARIANT::default()) } }
}
impl IMFMediaStream_Impl for Stream_Impl {
    fn GetMediaSource(&self) -> Result<IMFMediaSource> { lock(&self.source).clone().ok_or(MF_E_SHUTDOWN.into()) }
    fn GetStreamDescriptor(&self) -> Result<IMFStreamDescriptor> { Ok(self.sd.clone()) }
    fn RequestSample(&self, mark: Ref<IUnknown>) -> Result<()> {
        if self.s.stop.load(SeqCst) { return Err(MF_E_SHUTDOWN.into()); }
        let mut a = lock(&self.s.asked);
        if !a.0 { return Err(MF_E_INVALIDREQUEST.into()); }
        a.1.push_back(mark.cloned().map(Any));
        drop(a);
        self.s.bell.notify_all();
        Ok(())
    }
}
impl IMFMediaStream2_Impl for Stream_Impl {
    fn SetStreamState(&self, v: MF_STREAM_STATE) -> Result<()> { self.run(v == MF_STREAM_STATE_RUNNING); Ok(()) }
    fn GetStreamState(&self) -> Result<MF_STREAM_STATE> { Ok(if lock(&self.s.asked).0 { MF_STREAM_STATE_RUNNING } else { MF_STREAM_STATE_STOPPED }) }
}

#[implement(IMFMediaSourceEx, IMFGetService, IKsControl)]
struct Source { q: IMFMediaEventQueue, attrs: IMFAttributes, pd: IMFPresentationDescriptor, stream: ComObject<Stream>, s: Arc<Shared>, begun: AtomicBool }
events!(Source_Impl);
impl Source { fn open(&self) -> Result<()> { if self.s.stop.load(SeqCst) { Err(MF_E_SHUTDOWN.into()) } else { Ok(()) } } }
impl IMFMediaSource_Impl for Source_Impl {
    fn GetCharacteristics(&self) -> Result<u32> { self.open()?; Ok(MFMEDIASOURCE_IS_LIVE.0 as u32) }
    fn CreatePresentationDescriptor(&self) -> Result<IMFPresentationDescriptor> { self.open()?; unsafe { self.pd.Clone() } }
    fn Start(&self, pd: Ref<IMFPresentationDescriptor>, _: *const GUID, _: *const PROPVARIANT) -> Result<()> {
        self.open()?;
        if pd.is_none() { return Err(E_INVALIDARG.into()); }
        let first = !self.begun.swap(true, SeqCst);
        let st: IMFMediaStream2 = self.stream.to_interface();
        unsafe { self.q.QueueEventParamUnk(if first { MENewStream } else { MEUpdatedStream }.0 as u32, &GUID::zeroed(), S_OK, &st)? };
        self.stream.run(true);
        self.stream.tell(MEStreamStarted)?;
        unsafe { self.q.QueueEventParamVar(MESourceStarted.0 as u32, &GUID::zeroed(), S_OK, &PROPVARIANT::from(MFGetSystemTime())) }
    }
    fn Stop(&self) -> Result<()> {
        self.open()?;
        self.stream.run(false);
        self.stream.tell(MEStreamStopped)?;
        unsafe { self.q.QueueEventParamVar(MESourceStopped.0 as u32, &GUID::zeroed(), S_OK, &PROPVARIANT::default()) }
    }
    fn Pause(&self) -> Result<()> { Err(MF_E_INVALID_STATE_TRANSITION.into()) }
    fn Shutdown(&self) -> Result<()> {
        if self.s.stop.swap(true, SeqCst) { return Err(MF_E_SHUTDOWN.into()); }
        self.stream.run(false);
        *lock(&self.stream.source) = None; // the two hold each other until here
        unsafe { let _ = self.stream.q.Shutdown(); self.q.Shutdown() }
    }
}
impl IMFMediaSourceEx_Impl for Source_Impl {
    fn GetSourceAttributes(&self) -> Result<IMFAttributes> { self.open()?; Ok(self.attrs.clone()) }
    fn GetStreamAttributes(&self, id: u32) -> Result<IMFAttributes> { self.open()?; if id == 0 { Ok(self.stream.about.clone()) } else { Err(MF_E_INVALIDSTREAMNUMBER.into()) } }
    fn SetD3DManager(&self, _: Ref<IUnknown>) -> Result<()> { Ok(()) } // pictures stay in normal memory
}
impl IMFGetService_Impl for Source_Impl {
    fn GetService(&self, _: *const GUID, _: *const GUID, _: *mut *mut c_void) -> Result<()> { Err(MF_E_UNSUPPORTED_SERVICE.into()) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::Write, os::windows::io::FromRawHandle};
    use windows::Win32::{Storage::FileSystem::PIPE_ACCESS_OUTBOUND, System::Pipes::*};

    /// Reads pictures the way a camera program does, through Windows' own reader.
    fn picture(r: &IMFSourceReader) -> Vec<u8> {
        unsafe {
            loop {
                let (mut flags, mut s) = (0, None);
                r.ReadSample(MF_SOURCE_READER_FIRST_VIDEO_STREAM.0 as u32, 0, None, Some(&mut flags), None, Some(&mut s)).unwrap();
                assert_eq!(flags & (MF_SOURCE_READERF_ERROR.0 | MF_SOURCE_READERF_ENDOFSTREAM.0) as u32, 0);
                let Some(s) = s else { continue };
                assert!(s.GetSampleTime().unwrap() > 0);
                let b = s.ConvertToContiguousBuffer().unwrap();
                let (mut p, mut n) = (std::ptr::null_mut(), 0);
                b.Lock(&mut p, None, Some(&mut n)).unwrap();
                let v = std::slice::from_raw_parts(p, n as usize).to_vec();
                b.Unlock().unwrap();
                return v;
            }
        }
    }

    #[test]
    fn works_as_a_camera_from_loading_to_closing() {
        unsafe {
            CoInitializeEx(None, COINIT_MULTITHREADED).ok().unwrap();
            MFStartup(MF_VERSION, MFSTARTUP_FULL).unwrap();
            let mut f = std::ptr::null_mut();
            assert_eq!(DllGetClassObject(&GUID::zeroed(), &IClassFactory::IID, &mut f), CLASS_E_CLASSNOTAVAILABLE);
            DllGetClassObject(&ID, &IClassFactory::IID, &mut f).ok().unwrap();
            let a: IMFActivate = IClassFactory::from_raw(f).CreateInstance(None).unwrap();
            a.SetUINT32(&MF_MT_SAMPLE_SIZE, 7).unwrap();
            assert_eq!(a.GetUINT32(&MF_MT_SAMPLE_SIZE).unwrap(), 7);
            a.SetString(&MF_MT_SUBTYPE, w!("note")).unwrap();
            let mut text = [0u16; 8];
            a.GetString(&MF_MT_SUBTYPE, &mut text, None).unwrap();
            assert_eq!(String::from_utf16_lossy(&text[..4]), "note");
            let m: IMFMediaSource = a.ActivateObject().unwrap();
            assert_eq!(m.cast::<IMFMediaSourceEx>().unwrap().GetSourceAttributes().unwrap().GetUINT32(&MF_MT_SAMPLE_SIZE).unwrap(), 7);
            a.ShutdownObject().unwrap();
            assert_eq!(m.GetCharacteristics().unwrap_err().code(), MF_E_SHUTDOWN);

            let name = format!(r"\\.\pipe\wrap-camera-test-{}", std::process::id());
            let s = source(&name, None).unwrap();
            let r = MFCreateSourceReaderFromMediaSource(&s, None).unwrap();
            let t = Instant::now();
            for _ in 0..10 { let p = picture(&r); assert_eq!((p.len(), p[0], p[SIZE - 1]), (SIZE, 24, 128), "dark until Wrap sends something"); }
            assert!((250..1500).contains(&t.elapsed().as_millis()), "about 30 a second, took {:?}", t.elapsed());

            let h = CreateNamedPipeW(&HSTRING::from(&name), PIPE_ACCESS_OUTBOUND, PIPE_TYPE_BYTE, 1, SIZE as u32, 0, 0, None);
            assert!(!h.is_invalid());
            let _ = ConnectNamedPipe(h, None);
            let mut pipe = std::fs::File::from_raw_handle(h.0);
            pipe.write_all(&vec![200; SIZE]).unwrap();
            let t = Instant::now();
            while picture(&r)[0] != 200 { assert!(t.elapsed() < Duration::from_secs(5), "the picture never arrived"); }
            s.Shutdown().unwrap();
            assert!(s.Shutdown().is_err());
            drop(r);
            MFShutdown().unwrap();
        }
    }
}
