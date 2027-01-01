//! Shared engine for phone and laptop. Everything goes through `Core::call(json) -> json`.
pub mod nearby;
pub mod pairing;
pub mod queue;
pub mod route;
pub mod transfer;
pub mod wrap;
#[cfg(target_os = "android")]
mod android;

use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMap, RelayMode, SecretKey, TransportAddr, address_lookup::{AddressLookupBuilder, DnsAddressLookup, PkarrPublisher, PkarrResolver}, endpoint::{Connection, PortmapperConfig, presets}};
use pairing::{Offer, Ticket};
use queue::Db;
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet, VecDeque},
    path::{Path, PathBuf},
    sync::{Arc, Condvar, Mutex, atomic::{AtomicBool, AtomicU64, Ordering::Relaxed}},
    time::{Duration, Instant},
};
use tokio::sync::{Notify, Semaphore, oneshot};
use transfer::{Fail, read_msg, write_msg};

const ALPN: &[u8] = b"wrap/1";

pub fn random_hex(bytes: usize) -> String {
    let mut b = vec![0u8; bytes];
    getrandom::fill(&mut b).expect("system random numbers");
    b.iter().map(|x| format!("{x:02x}")).collect()
}

pub struct Options {
    pub data_dir: PathBuf,
    pub downloads: PathBuf,
    pub name: String,
    /// Off only in tests: allows internet lookup and relays.
    pub internet: bool,
}

/// What the laptop does when a linked phone uses its mouse, keyboard or screen. Returns an answer and, for the screen, a JPEG.
pub type Hand = dyn Fn(&str, &Value) -> Result<(Value, Vec<u8>), String> + Send + Sync;
const MAX_PICTURE: usize = 8 << 20;

struct Pairing {
    code: String,
    name: String,
    role: &'static str,
    state: &'static str,
    answer: Option<oneshot::Sender<bool>>,
}

pub struct Inner {
    ep: Endpoint,
    pub(crate) db: Db,
    pub(crate) downloads: PathBuf,
    pub(crate) receiving: Mutex<HashSet<PathBuf>>,
    conns: Mutex<HashMap<String, Connection>>,
    offer: Mutex<Option<Offer>>,
    pairing: Mutex<Option<Pairing>>,
    events: (Mutex<VecDeque<Value>>, Condvar),
    progress: Mutex<HashMap<i64, Arc<AtomicU64>>>,
    metered: AtomicBool,
    peer_metered: Mutex<HashSet<String>>,
    data_allowed: Mutex<HashSet<String>>,
    wake: Notify,
    hand: std::sync::OnceLock<Box<Hand>>,
    /// Set off to look for missing devices now instead of waiting for the next try.
    dial: Notify,
    /// The networks around this device: where it may send in local mode, and its own addresses there.
    lan: Mutex<(Vec<nearby::Net>, Vec<nearby::Net>)>,
    near: std::sync::OnceLock<Arc<tokio::net::UdpSocket>>,
    /// Whether relays and lookup are on right now. Nothing means they never may be.
    far: Option<tokio::sync::Mutex<bool>>,
    /// Whether sending is limited to nearby networks right now.
    held: AtomicBool,
    /// The phone's camera while it is shared: with whom, pictures so far, and who waits for the next one.
    cam: Mutex<Option<(String, u64, VecDeque<(oneshot::Sender<(Value, Vec<u8>)>, bool)>)>>,
}

pub struct Core {
    rt: Option<tokio::runtime::Runtime>,
    i: Arc<Inner>,
}

type Res = Result<Value, String>;
fn txt<E: std::fmt::Display>(e: E) -> String {
    e.to_string()
}

impl Inner {
    fn me(&self) -> String {
        self.ep.id().to_string()
    }
    fn name(&self) -> String {
        self.db.setting("name").ok().flatten().unwrap_or_else(|| "Device".into())
    }
    fn addrs(&self) -> String {
        let a = self.ep.addr();
        a.ip_addrs().map(|x| x.to_string()).chain(a.relay_urls().map(|u| u.to_string())).collect::<Vec<_>>().join(",")
    }
    pub(crate) fn event(&self, v: Value) {
        let mut q = self.events.0.lock().unwrap();
        if q.len() >= 200 {
            q.pop_front();
        }
        q.push_back(v);
        self.events.1.notify_all();
    }
    pub(crate) fn progress(&self, id: i64) -> Arc<AtomicU64> {
        self.progress.lock().unwrap().entry(id).or_default().clone()
    }
    fn conn(&self, peer: &str) -> Option<Connection> {
        self.conns.lock().unwrap().get(peer).filter(|c| c.close_reason().is_none()).cloned()
    }
    fn path(c: &Connection) -> (route::Path, u64) {
        let paths = c.paths();
        let sel = paths.iter().find(|p| p.is_selected());
        match sel {
            Some(p) => (route::classify(match p.remote_addr() { TransportAddr::Ip(a) => Some(a.ip()), _ => None }), p.rtt().as_millis() as u64),
            None => (route::Path::Relay, 0),
        }
    }
    /// True when sending now would spend mobile data that nobody agreed to.
    pub(crate) fn blocked(&self, peer: &str, c: &Connection) -> bool {
        let metered = self.metered.load(Relaxed) || self.peer_metered.lock().unwrap().contains(peer);
        route::costs_data(Self::path(c).0, metered) && !self.data_allowed.lock().unwrap().contains(peer)
    }
    /// Local mode never uses the internet. Phones start in it, because there the internet can be mobile data.
    fn local(&self) -> bool {
        match self.db.setting("mode").ok().flatten().as_deref() { Some(m) => m == "local", None => cfg!(target_os = "android") }
    }
    /// That device is in local mode, so looking for it over the internet only costs data.
    fn peer_local(&self, peer: &str) -> bool {
        self.db.setting(&format!("local:{peer}")).ok().flatten().is_some()
    }
    fn hello(&self) -> Value {
        json!({"t":"hello","name":self.name(),"addrs":self.addrs(),"metered":self.metered.load(Relaxed),"local":self.local()})
    }
    fn greet(&self) -> impl Future<Output = ()> + Send + 'static {
        let (h, to) = (self.hello(), self.online());
        async move { for (_, c) in to { let _ = ask(&c, h.clone(), Duration::from_secs(4)).await; } }
    }
    /// Makes the engine follow the mode and the networks around it.
    async fn settle(&self) {
        let local = self.local();
        let nets = self.lan.lock().unwrap().0.clone();
        if local {
            let mut left = false;
            for (_, c) in self.online() {
                if nets.is_empty() || Self::path(&c).0 == route::Path::Relay { c.close(0u32.into(), b"local only"); left = true; }
            }
            // The goodbye has to be on its way before nothing may be sent any more.
            if left && !self.held.load(Relaxed) { tokio::time::sleep(Duration::from_millis(200)).await; }
        }
        if self.held.swap(local, Relaxed) || local { *iroh::ONLY.write().unwrap_or_else(|e| e.into_inner()) = local.then_some(nets); }
        let Some(far) = &self.far else { return };
        let mut on = far.lock().await;
        let gates = gateways();
        // Online through a phone in local mode: this laptop's relay traffic would be that phone's mobile data.
        let want = !self.local() && !self.db.peers().unwrap_or_default().iter().any(|p| self.peer_local(&p.id) && nearby::through(self, &p.id, &p.addrs, &gates));
        if *on == want { return; }
        let relays = RelayMode::Default.relay_map();
        for r in relays.relays::<Vec<_>>() {
            if want { self.ep.insert_relay(r.url.clone(), r.clone()).await; } else { self.ep.remove_relay(&r.url).await; }
        }
        if let Ok(l) = self.ep.address_lookup() {
            l.clear();
            if want {
                if let Ok(x) = PkarrPublisher::n0_dns().into_address_lookup(&self.ep) { l.add(x); }
                if let Ok(x) = PkarrResolver::n0_dns().into_address_lookup(&self.ep) { l.add(x); }
                if let Ok(x) = DnsAddressLookup::n0_dns().into_address_lookup(&self.ep) { l.add(x); }
            }
        }
        *on = want;
    }
    fn target(id: &str, addrs: &str) -> Result<EndpointAddr, String> {
        let list = addrs.split(',').filter_map(|a| {
            a.parse().map(TransportAddr::Ip).ok().or_else(|| a.parse().map(TransportAddr::Relay).ok())
        });
        Ok(EndpointAddr::from_parts(id.parse::<EndpointId>().map_err(txt)?, list))
    }
    fn online(&self) -> Vec<(String, Connection)> {
        self.conns.lock().unwrap().iter().filter(|(_, c)| c.close_reason().is_none()).map(|(k, c)| (k.clone(), c.clone())).collect()
    }
}

async fn ask(c: &Connection, m: Value, wait: Duration) -> Res {
    tokio::time::timeout(wait, async {
        let (mut s, mut r) = c.open_bi().await.map_err(txt)?;
        write_msg(&mut s, &m).await?;
        let _ = s.finish();
        let v = read_msg(&mut r).await?;
        match v["err"].as_str() {
            Some(e) => Err(e.to_string()),
            None => Ok(v),
        }
    }).await.map_err(|_| "the other device did not answer".to_string())?
}

/// One picture of the other device's screen: a message, then the JPEG it describes.
async fn picture(c: &Connection, m: Value) -> Result<(Value, Vec<u8>), String> {
    tokio::time::timeout(Duration::from_secs(8), async {
        let (mut s, mut r) = c.open_bi().await.map_err(txt)?;
        write_msg(&mut s, &m).await?;
        let _ = s.finish();
        let v = read_msg(&mut r).await?;
        if let Some(e) = v["err"].as_str() {
            return Err(e.to_string());
        }
        Ok((v, r.read_to_end(MAX_PICTURE).await.map_err(txt)?))
    }).await.map_err(|_| "the other device did not answer".to_string())?
}

/// Sends filler for three seconds; the receiver counts it and answers with the speed.
async fn speed(c: &Connection) -> Res {
    tokio::time::timeout(Duration::from_secs(12), async {
        let (mut s, mut r) = c.open_bi().await.map_err(txt)?;
        write_msg(&mut s, &json!({"t":"speed"})).await?;
        let (block, t) = (vec![0u8; 1 << 16], Instant::now());
        while t.elapsed() < Duration::from_secs(3) {
            s.write_all(&block).await.map_err(txt)?;
        }
        let _ = s.finish();
        let v = read_msg(&mut r).await?;
        if v["mbps"].is_number() { Ok(v) } else { Err("update Wrap on the other device first".into()) }
    }).await.map_err(|_| "the speed test took too long".to_string())?
}

fn adopt(i: &Arc<Inner>, peer: String, c: Connection) {
    i.conns.lock().unwrap().insert(peer.clone(), c.clone());
    let hello = i.hello();
    let i = i.clone();
    tokio::spawn(async move {
        let _ = ask(&c, hello, Duration::from_secs(10)).await;
        i.event(json!({"e":"online","peer":peer}));
        i.wake.notify_one();
    });
}

fn serve(i: Arc<Inner>, c: Connection) {
    tokio::spawn(async move {
        let peer = c.remote_id().to_string();
        while let Ok((mut s, mut r)) = c.accept_bi().await {
            let (i, c, peer) = (i.clone(), c.clone(), peer.clone());
            tokio::spawn(async move {
                let Ok(m) = read_msg(&mut r).await else { return };
                let t = m["t"].as_str().unwrap_or("").to_string();
                if t != "pair" && !i.db.is_paired(&peer) {
                    let _ = write_msg(&mut s, &json!({"err":"not paired"})).await;
                    let _ = s.finish();
                    return;
                }
                if t == "file" {
                    if let Err(e) = transfer::receive_file(&i, &peer, m, &mut s, &mut r).await {
                        let _ = write_msg(&mut s, &json!({"err": e})).await;
                    }
                } else if t == "speed" {
                    let (start, mut n, mut buf) = (Instant::now(), 0, vec![0u8; 1 << 16]);
                    while let Ok(Some(k)) = r.read(&mut buf).await {
                        n += k;
                    }
                    let _ = write_msg(&mut s, &json!({"mbps": n as f64 * 8e-6 / start.elapsed().as_secs_f64()})).await;
                } else if t == "cam" {
                    let (v, jpeg) = if i.blocked(&peer, &c) { (json!({"err":"this would use mobile data"}), vec![]) } else { next_picture(&i, &peer, m["live"] == true).await };
                    if write_msg(&mut s, &v).await.is_ok() {
                        let _ = s.write_all(&jpeg).await;
                    }
                } else if t == "hand" {
                    // The switch is checked for every message, so turning it off stops control at once. Unlocking has its own key instead.
                    let op = m["op"].as_str().unwrap_or("").to_string(); let mut m = m; m["from"] = json!(peer); let files = op.starts_with("files_");
                    let on = op.starts_with("unlock") || op.starts_with("cam_") || i.db.setting(if files { "ui_files" } else { "ui_control" }).ok().flatten().as_deref() == Some("1");
                    let done: Result<(Value, Vec<u8>), String> = if on {
                        tokio::task::spawn_blocking(move || {
                            let (v, jpeg) = i.hand.get().ok_or("this device cannot be controlled".to_string())?(&op, &m)?;
                            if op != "files_get" { return Ok((v, jpeg)); }
                            let l = listed(&v["paths"])?;
                            // First only the size, so the owner can decide. Queued here, where it is certain which phone asked.
                            if m["count"] == true { Ok((json!({"files": l.len(), "bytes": l.iter().map(|f| f.2).sum::<u64>()}), vec![])) } else { Ok((queue_up(&i, &peer, &l, false)?, vec![])) }
                        }).await.unwrap_or_else(|_| Err("that did not work".into()))
                    } else if files { Err("Files are not shared. Turn on \"Let my phone see files on this laptop\" on the laptop's Wrap page.".into())
                    } else { Err("Control is off. Turn on \"Let my phone control this laptop\" on the laptop's Wrap page.".into()) };
                    let (v, jpeg) = done.unwrap_or_else(|e| (json!({"err": e}), vec![]));
                    if write_msg(&mut s, &v).await.is_ok() {
                        let _ = s.write_all(&jpeg).await;
                    }
                } else {
                    let v = answer(&i, &c, &peer, &t, m).await.unwrap_or_else(|e| json!({"err": e}));
                    let _ = write_msg(&mut s, &v).await;
                }
                let _ = s.finish();
                let _ = s.stopped().await;
            });
        }
        i.dial.notify_one();
    });
}

/// A picture is only made once somebody waits for it, so a slow network shows fewer pictures instead of old ones.
async fn next_picture(i: &Inner, peer: &str, live: bool) -> (Value, Vec<u8>) {
    let off = || (json!({"err":"the phone's camera is off"}), vec![]);
    let (tx, rx) = oneshot::channel();
    match i.cam.lock().unwrap().as_mut() { Some((p, _, wait)) if p == peer && wait.len() < 8 => wait.push_back((tx, live)), _ => return off() }
    match tokio::time::timeout(Duration::from_secs(1), rx).await { Ok(Ok(p)) => p, Ok(Err(_)) => off(), Err(_) => (json!({"n": 0}), vec![]) }
}

async fn answer(i: &Arc<Inner>, c: &Connection, peer: &str, t: &str, m: Value) -> Res {
    let ok = Ok(json!({"ok": true}));
    match t {
        "pair" => {
            let (name, token) = (clean_name(m["name"].as_str().unwrap_or("")), m["token"].as_str().unwrap_or("").to_string());
            // The ticket is used up by the first attempt, right or wrong, so it cannot be guessed at.
            let offer = i.offer.lock().unwrap().take();
            if !offer.is_some_and(|o| o.matches(&token)) {
                return Err("this pairing code is no longer valid".into());
            }
            let (tx, rx) = oneshot::channel();
            *i.pairing.lock().unwrap() = Some(Pairing { code: pairing::code(&i.me(), peer, &token), name: name.clone(), role: "host", state: "confirm", answer: Some(tx) });
            i.event(json!({"e":"pairing"}));
            let yes = tokio::select! {
                a = tokio::time::timeout(pairing::VALID, rx) => matches!(a, Ok(Ok(true))),
                _ = c.closed() => false,
            };
            if !yes {
                *i.pairing.lock().unwrap() = None;
                return Err("pairing was refused".into());
            }
            i.db.add_peer(peer, &name, m["addrs"].as_str().unwrap_or("")).map_err(txt)?;
            *i.pairing.lock().unwrap() = None;
            adopt(i, peer.into(), c.clone());
            i.event(json!({"e":"paired","name":name}));
            Ok(json!({"ok":true,"name":i.name(),"addrs":i.addrs()}))
        }
        "hello" => {
            i.db.add_peer(peer, &clean_name(m["name"].as_str().unwrap_or("")), m["addrs"].as_str().unwrap_or("")).map_err(txt)?;
            let key = format!("local:{peer}");
            if (m["local"] == true) != i.peer_local(peer) {
                if m["local"] == true { i.db.set_setting(&key, "1") } else { i.db.drop_setting(&key) }.map_err(txt)?;
                i.dial.notify_one();
            }
            let mut set = i.peer_metered.lock().unwrap();
            if m["metered"] == true { set.insert(peer.into()); } else { set.remove(peer); }
            i.wake.notify_one();
            ok
        }
        "ping" => ok,
        "speed_back" => speed(c).await,
        "ring" => { i.event(json!({"e":"ring","peer":peer,"on":m["on"] != false})); ok }
        "clip" => {
            i.event(json!({"e":"clip","text":m["text"].as_str().ok_or("bad request")?,"secret":m["secret"] == true}));
            ok
        }
        "theme" => {
            let text = m["text"].as_str().unwrap_or("");
            wrap::parse(text)?;
            i.db.set_setting("theme", text).map_err(txt)?;
            i.event(json!({"e":"theme"}));
            ok
        }
        "ctl" => {
            let (uid, op) = (m["uid"].as_str().unwrap_or(""), m["op"].as_str().unwrap_or(""));
            if let Some(j) = i.db.jobs(i64::MAX).map_err(txt)?.into_iter().find(|j| j.peer == peer && j.uid == uid) {
                set_job(i, &j, op)?;
                if j.dir == "in" && op == "cancel" {
                    transfer::discard_part(i, peer, uid);
                }
            }
            ok
        }
        _ => Err("this needs a newer version of the app".into()),
    }
}

/// Every file behind a list of paths.
fn listed(paths: &Value) -> Result<Vec<(String, String, u64)>, String> {
    let mut files = vec![];
    for p in paths.as_array().ok_or("nothing to send")? {
        files.extend(transfer::walk(Path::new(p.as_str().ok_or("bad path")?))?);
    }
    if files.is_empty() { Err("there are no files in that selection".into()) } else { Ok(files) }
}
fn queue_up(i: &Inner, peer: &str, files: &[(String, String, u64)], mv: bool) -> Res {
    let n = i.db.enqueue(peer, files, mv).map_err(txt)?;
    i.wake.notify_one();
    Ok(json!({"queued": n}))
}

fn clean_name(s: &str) -> String {
    let s: String = s.chars().filter(|c| !c.is_control()).take(40).collect();
    if s.trim().is_empty() { "Device".into() } else { s.trim().into() }
}

fn set_job(i: &Inner, j: &queue::Job, op: &str) -> Result<bool, String> {
    let r = match op {
        "pause" => i.db.transition(j.id, &["queued", "active", "waiting"], "paused", ""),
        "resume" => i.db.transition(j.id, &["paused", "failed"], if j.dir == "out" { "queued" } else { "waiting" }, ""),
        "cancel" => i.db.transition(j.id, &["queued", "active", "waiting", "paused", "failed"], "cancelled", ""),
        _ => return Err("unknown action".into()),
    };
    i.wake.notify_one();
    r.map_err(txt)
}

/// Keeps every paired device connected; both sides try, whichever can reach the other wins.
async fn keep_connected(i: Arc<Inner>) {
    let busy: Arc<Mutex<HashSet<String>>> = Default::default();
    // Every try wakes a phone's radio, so a phone tries less and less often. The laptop keeps trying, and opening the app tries at once.
    let slowest = Duration::from_secs(if cfg!(target_os = "android") { 120 } else { 10 });
    let mut gap = Duration::from_secs(4);
    let mut asked: Option<Instant> = None;
    loop {
        i.settle().await;
        let mut missing = false;
        #[cfg(windows)]
        let own = nearby::own();
        #[cfg(not(windows))]
        let own = i.lan.lock().unwrap().1.clone();
        // In local mode with no network around there is nobody to reach.
        let peers = if i.local() && i.lan.lock().unwrap().0.is_empty() { vec![] } else { i.db.peers().unwrap_or_default() };
        let gone: Vec<String> = peers.iter().filter(|p| i.conn(&p.id).is_none()).map(|p| p.id.clone()).collect();
        if !gone.is_empty() && asked.is_none_or(|t| t.elapsed() > Duration::from_secs(20)) {
            asked = Some(Instant::now());
            nearby::ask(&i, &gone, &own).await;
        }
        for p in peers {
            if i.conn(&p.id).is_some() {
                continue;
            }
            missing = true;
            if !busy.lock().unwrap().insert(p.id.clone()) {
                continue;
            }
            let (i, busy) = (i.clone(), busy.clone());
            tokio::spawn(async move {
                let mut addrs = format!("{},{}", p.addrs, route::at_gateways(&p.addrs, &gateways()));
                if i.peer_local(&p.id) { addrs = route::only_local(&addrs); }
                if let Ok(to) = Inner::target(&p.id, &addrs) {
                    if let Ok(Ok(c)) = tokio::time::timeout(Duration::from_secs(15), i.ep.connect(to, ALPN)).await {
                        serve(i.clone(), c.clone());
                        adopt(&i, p.id.clone(), c);
                    }
                }
                busy.lock().unwrap().remove(&p.id);
            });
        }
        let nap = if missing { gap } else { Duration::from_secs(60) };
        gap = if missing { (gap * 2).min(slowest) } else { Duration::from_secs(4) };
        if tokio::time::timeout(nap, i.dial.notified()).await.is_ok() {
            gap = Duration::from_secs(4);
            tokio::time::sleep(Duration::from_secs(1)).await; // a device that connects and drops at once must not spin this
        }
    }
}

/// Gateways of small networks only: a phone that shares its connection has a /24, a campus or office network is larger.
#[cfg(windows)]
fn gateways() -> Vec<std::net::Ipv4Addr> {
    netdev::get_interfaces().into_iter().filter(|n| n.ipv4.iter().any(|a| a.prefix_len() >= 24)).filter_map(|n| n.gateway).flat_map(|g| g.ipv4).collect()
}
#[cfg(not(windows))]
fn gateways() -> Vec<std::net::Ipv4Addr> { vec![] }

async fn run_queue(i: Arc<Inner>) {
    // shortcut: 3 files at once across all devices, raise if many small files feel slow
    let slots = Arc::new(Semaphore::new(3));
    loop {
        // Everything that adds or frees work rings `wake`. Only waiting for a cheaper route has to be polled.
        let mut nap = Duration::from_secs(60);
        for (peer, c) in i.online() {
            if i.blocked(&peer, &c) {
                nap = Duration::from_secs(5);
            }
            while !i.blocked(&peer, &c) {
                let Ok(slot) = slots.clone().try_acquire_owned() else { break };
                let Ok(Some(j)) = i.db.next_out(&peer) else { break };
                let (i, c) = (i.clone(), c.clone());
                tokio::spawn(async move {
                    let p = i.progress(j.id);
                    let r = transfer::send_file(&i, &c, &j, &p).await;
                    let _ = match r {
                        Ok(()) => { let r = i.db.transition(j.id, &["active", "paused"], "done", ""); i.event(json!({"e":"sent","path":j.path})); r }
                        Err(Fail::Stopped) => i.db.transition(j.id, &["active"], "queued", ""),
                        Err(Fail::Fatal(e)) => i.db.transition(j.id, &["active"], "failed", &e),
                        Err(Fail::Net(e)) => {
                            tokio::time::sleep(Duration::from_secs(2)).await;
                            i.db.transition(j.id, &["active"], "queued", &e)
                        }
                    };
                    drop(slot);
                    i.wake.notify_one();
                });
            }
        }
        let _ = tokio::time::timeout(nap, i.wake.notified()).await;
    }
}

impl Core {
    pub fn start(o: Options) -> Result<Core, String> {
        std::fs::create_dir_all(&o.data_dir).map_err(txt)?;
        let db = Db::open(&o.data_dir.join("wrap.db")).map_err(txt)?;
        let key = match db.setting("key").map_err(txt)? {
            Some(k) => {
                let b: Vec<u8> = (0..k.len() / 2).filter_map(|n| u8::from_str_radix(&k[n * 2..n * 2 + 2], 16).ok()).collect();
                SecretKey::from_bytes(b.as_slice().try_into().map_err(|_| "the saved device key is damaged")?)
            }
            None => {
                let k = SecretKey::generate();
                db.set_setting("key", &k.to_bytes().iter().map(|x| format!("{x:02x}")).collect::<String>()).map_err(txt)?;
                k
            }
        };
        if db.setting("name").map_err(txt)?.is_none() {
            db.set_setting("name", &clean_name(&o.name)).map_err(txt)?;
        }
        let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(3).enable_all().build().map_err(txt)?;
        let ep = rt.block_on(async {
            let bind = async |port: u16| {
                let b = if o.internet {
                    // Starts without relays and lookup; `settle` adds them when the mode allows it.
                    let b = Endpoint::builder(presets::Minimal).relay_mode(RelayMode::Custom(RelayMap::empty()));
                    if cfg!(target_os = "android") { b.portmapper_config(PortmapperConfig::Disabled) } else { b }
                } else {
                    Endpoint::builder(presets::Minimal).relay_mode(RelayMode::Disabled)
                };
                b.secret_key(key.clone()).alpns(vec![ALPN.to_vec()]).bind_addr((std::net::Ipv4Addr::UNSPECIFIED, port)).map_err(txt)?.bind().await.map_err(txt)
            };
            // The same port every time, so the address the other device saved still works where the relay is blocked.
            let last = db.setting("port").ok().flatten().and_then(|p| p.parse().ok()).unwrap_or(0);
            match bind(last).await {
                Err(_) if last != 0 => bind(0).await,
                r => r,
            }
        })?;
        if let Some(a) = ep.bound_sockets().iter().find(|a| a.is_ipv4()) {
            db.set_setting("port", &a.port().to_string()).map_err(txt)?;
        }
        let i = Arc::new(Inner {
            ep, db, downloads: o.downloads, receiving: Default::default(), conns: Default::default(), offer: Default::default(),
            pairing: Default::default(), events: Default::default(), progress: Default::default(), metered: AtomicBool::new(false),
            peer_metered: Default::default(), data_allowed: Default::default(), wake: Notify::new(), hand: Default::default(), dial: Notify::new(), lan: Default::default(), near: Default::default(), far: o.internet.then(Default::default), held: Default::default(), cam: Default::default(),
        });
        let a = i.clone();
        rt.spawn(async move {
            while let Some(inc) = a.ep.accept().await {
                let i = a.clone();
                tokio::spawn(async move {
                    let Ok(c) = inc.await else { return };
                    let peer = c.remote_id().to_string();
                    serve(i.clone(), c.clone());
                    if i.db.is_paired(&peer) {
                        adopt(&i, peer, c);
                    }
                });
            }
        });
        if o.internet { rt.spawn(nearby::listen(i.clone())); }
        rt.spawn(keep_connected(i.clone()));
        rt.spawn(run_queue(i.clone()));
        Ok(Core { rt: Some(rt), i })
    }

    pub fn call(&self, text: &str) -> String {
        let r = serde_json::from_str(text).map_err(txt).and_then(|v| self.run(&v));
        match r { Ok(v) => v, Err(e) => json!({"err": e}) }.to_string()
    }

    fn peer(&self, m: &Value) -> Result<String, String> {
        let peers = self.i.db.peers().map_err(txt)?;
        match m["peer"].as_str() {
            Some(p) => peers.into_iter().find(|x| x.id == p).map(|x| x.id).ok_or("that device is not paired".into()),
            None if peers.len() == 1 => Ok(peers[0].id.clone()),
            None if peers.is_empty() => Err("pair a device first".into()),
            None => Err("choose a device".into()),
        }
    }
    fn live(&self, m: &Value) -> Result<(String, Connection), String> {
        let p = self.peer(m)?;
        let c = self.i.conn(&p).ok_or("that device is offline")?;
        Ok((p, c))
    }
    fn block<F: Future>(&self, f: F) -> F::Output {
        self.rt.as_ref().unwrap().block_on(f)
    }

    /// Lets linked devices use this one's mouse, keyboard and screen, once its owner turns `ui_control` on.
    pub fn on_hand(&self, f: Box<Hand>) {
        let _ = self.i.hand.set(f);
    }
    /// A picture of one of the other device's files, empty if it has none. On mobile data only when its owner `asked` for this one.
    pub fn thumb(&self, m: &Value) -> Result<(Value, Vec<u8>), String> {
        let (p, c) = self.live(m)?;
        if m["asked"] != true && self.i.blocked(&p, &c) { return Ok((json!({}), vec![])); }
        self.block(picture(&c, json!({"t":"hand","op":"files_thumb","path":m["thumb"],"px":m["px"]})))
    }
    /// The other device's screen. `seen` is the `hash` of the last picture, so an unchanged screen costs almost nothing.
    /// Whether the other device waits for a picture of this phone's camera: 0 no, 1 only to stay in touch, 2 because somebody is watching.
    pub fn wanted(&self) -> i32 {
        self.i.cam.lock().unwrap().as_mut().map_or(0, |c| { c.2.retain(|s| !s.0.is_closed()); c.2.front().map_or(0, |s| 1 + s.1 as i32) })
    }
    /// Hands one picture of this phone's camera to whoever waits longest.
    pub fn show(&self, mut v: Value, jpeg: Vec<u8>) {
        let mut cam = self.i.cam.lock().unwrap();
        let Some((_, n, wait)) = cam.as_mut() else { return };
        *n += 1;
        v["n"] = json!(*n);
        let mut p = (v, jpeg);
        while let Some(s) = wait.pop_front() { match s.0.send(p) { Ok(()) => return, Err(back) => p = back } }
    }
    /// The next picture from that phone's camera. Waits up to a second for one.
    pub fn look(&self, peer: &str, live: bool) -> Result<(Value, Vec<u8>), String> {
        let c = self.i.conn(peer).ok_or("that device is offline")?;
        if self.i.blocked(peer, &c) { return Err("this would use mobile data".into()); }
        self.block(picture(&c, json!({"t":"cam","live":live})))
    }

    pub fn screen(&self, m: &Value) -> Result<(Value, Vec<u8>), String> {
        let (p, c) = self.live(m)?;
        if self.i.blocked(&p, &c) {
            return Err("Showing the screen would use mobile data, so it was not started.".into());
        }
        self.block(picture(&c, json!({"t":"hand","op":"screen","w":m["w"],"seen":m["seen"]})))
    }

    fn run(&self, m: &Value) -> Res {
        let i = &self.i;
        let ok = Ok(json!({"ok": true}));
        let short = Duration::from_secs(8);
        match m["cmd"].as_str().unwrap_or("") {
            "status" => {
                let peers: Vec<Value> = i.db.peers().map_err(txt)?.into_iter().map(|p| {
                    let c = i.conn(&p.id);
                    let (path, rtt) = c.as_ref().map(Inner::path).unwrap_or((route::Path::Relay, 0));
                    json!({"id":p.id,"name":p.name,"seen":p.seen,"online":c.is_some(),"local_only":i.local() || i.peer_local(&p.id),"rtt":rtt,
                        "route": match path { route::Path::Local => "local", route::Path::Internet => "internet", _ => "relay" },
                        "blocked": c.as_ref().is_some_and(|c| i.blocked(&p.id, c)),
                        "data_allowed": i.data_allowed.lock().unwrap().contains(&p.id)})
                }).collect();
                let pairing = i.pairing.lock().unwrap().as_ref().map(|p| json!({"code":p.code,"name":p.name,"role":p.role,"state":p.state}));
                Ok(json!({"id":i.me(),"mode":if i.local() { "local" } else { "data" },"name":i.name(),"peers":peers,"port":i.ep.bound_sockets().iter().find(|a| a.is_ipv4()).map(|a| a.port()),"pairing":pairing,"downloads":i.downloads,
                    "counts": i.db.counts().map_err(txt)?.into_iter().collect::<HashMap<_, _>>()}))
            }
            "jobs" => {
                let prog = i.progress.lock().unwrap();
                let list: Vec<Value> = i.db.jobs(m["limit"].as_i64().unwrap_or(200)).map_err(txt)?.into_iter().map(|j| {
                    let done = if j.state == "done" { j.size } else { prog.get(&j.id).map(|p| p.load(Relaxed)).unwrap_or(0) };
                    let mut v = json!(j);
                    v["done"] = json!(done);
                    v
                }).collect();
                Ok(json!({"jobs": list}))
            }
            "send" => {
                let mut files = listed(&m["paths"])?;
                if let Some(into) = m["into"].as_str() {
                    // A move clears the folders it leaves empty, counted by the name used here, so it cannot have a made-up one.
                    if m["move"] == true { return Err("choose copy to send into a folder".into()); }
                    transfer::safe_rel(into)?;
                    files.iter_mut().for_each(|f| f.1 = format!("{into}/{}", f.1));
                }
                queue_up(i, &self.peer(m)?, &files, m["move"] == true)
            }
            op @ ("pause" | "resume" | "cancel") => {
                let id = m["id"].as_i64();
                for j in i.db.jobs(i64::MAX).map_err(txt)?.into_iter().filter(|j| id.is_none_or(|x| x == j.id)) {
                    // "for all" acts on live work only, never re-sends old failures
                    if (id.is_none() && ["done", "cancelled", "failed"].contains(&j.state.as_str())) || !set_job(i, &j, op)? {
                        continue;
                    }
                    if j.dir == "in" && op == "cancel" {
                        transfer::discard_part(i, &j.peer, &j.uid);
                    }
                    if let Some(c) = i.conn(&j.peer).filter(|_| j.dir == "in" || op == "cancel") {
                        let msg = json!({"t":"ctl","uid":j.uid,"op":op});
                        self.rt.as_ref().unwrap().spawn(async move { ask(&c, msg, Duration::from_secs(8)).await });
                    }
                }
                ok
            }
            "clear" => Ok(json!({"removed": i.db.clear_finished().map_err(txt)?})),
            "pair_start" => {
                let token = random_hex(16);
                *i.offer.lock().unwrap() = Some(Offer::new(&token));
                Ok(json!({"uri": Ticket { id: i.me(), token, addrs: i.addrs() }.to_uri(), "seconds": pairing::VALID.as_secs()}))
            }
            "pair_join" => {
                let t = Ticket::parse(m["uri"].as_str().unwrap_or(""))?;
                let to = Inner::target(&t.id, &t.addrs)?;
                let c = self.block(async { tokio::time::timeout(Duration::from_secs(20), i.ep.connect(to, ALPN)).await })
                    .map_err(|_| "could not reach that device")?.map_err(txt)?;
                serve_guest(i, c.clone(), self.rt.as_ref().unwrap());
                let code = pairing::code(&t.id, &i.me(), &t.token);
                *i.pairing.lock().unwrap() = Some(Pairing { code: code.clone(), name: "".into(), role: "guest", state: "confirm", answer: None });
                let i = i.clone();
                self.rt.as_ref().unwrap().spawn(async move {
                    let r = ask(&c, json!({"t":"pair","token":t.token,"name":i.name(),"addrs":i.addrs()}), pairing::VALID + Duration::from_secs(10)).await;
                    let still = i.pairing.lock().unwrap().take().is_some();
                    match r {
                        Ok(v) if still => {
                            let name = clean_name(v["name"].as_str().unwrap_or(""));
                            if i.db.add_peer(&t.id, &name, v["addrs"].as_str().unwrap_or(&t.addrs)).is_ok() {
                                adopt(&i, t.id, c);
                                i.event(json!({"e":"paired","name":name}));
                            }
                        }
                        Ok(_) => {}
                        Err(e) => i.event(json!({"e":"pair_failed","why":e})),
                    }
                });
                Ok(json!({"code": code}))
            }
            "pair_answer" => {
                let mut p = i.pairing.lock().unwrap();
                match p.as_mut().and_then(|p| p.answer.take()) {
                    Some(tx) => { let _ = tx.send(m["yes"] == true); }
                    None => *p = None,
                }
                ok
            }
            "unpair" => {
                let p = self.peer(m)?;
                i.db.remove_peer(&p).map_err(txt)?;
                if let Some(c) = i.conns.lock().unwrap().remove(&p) {
                    c.close(0u32.into(), b"unpaired");
                }
                ok
            }
            "clip" => {
                let text = m["text"].as_str().filter(|t| !t.is_empty()).ok_or("the clipboard has no text")?;
                let to = if m["peer"].is_string() { vec![self.live(m)?] } else { i.online() };
                if to.is_empty() {
                    return Err("no paired device is online".into());
                }
                for (_, c) in to {
                    self.block(ask(&c, json!({"t":"clip","text":text,"secret":m["secret"] == true}), short))?;
                }
                ok
            }
            "ping" => {
                let (_, c) = self.live(m)?;
                let t = Instant::now();
                self.block(ask(&c, json!({"t":"ping"}), short))?;
                Ok(json!({"ms": t.elapsed().as_secs_f64() * 1000.0}))
            }
            // A folder with very many files takes a while to add up.
            "files_list" | "files_get" => self.block(ask(&self.live(m)?.1, json!({"t":"hand","op":m["cmd"],"path":m["path"],"from":m["from"],"paths":m["paths"],"count":m["count"]}), Duration::from_secs(30))),
            "input" => self.block(ask(&self.live(m)?.1, json!({"t":"hand","op":"input","ev":m["ev"]}), short)),
            "unlock" | "unlock_key" => self.block(ask(&self.live(m)?.1, json!({"t":"hand","op":m["cmd"],"key":m["key"]}), short)),
            "speed" => {
                let (p, c) = self.live(m)?;
                if i.blocked(&p, &c) {
                    return Err("this would use mobile data, so it was not started".into());
                }
                let up = self.block(speed(&c))?;
                let down = self.block(ask(&c, json!({"t":"speed_back"}), Duration::from_secs(15)))?;
                Ok(json!({"up": up["mbps"], "down": down["mbps"]}))
            }
            "ring" => self.block(ask(&self.live(m)?.1, json!({"t":"ring","on":m["on"] != false}), short)),
            "net" => {
                i.metered.store(m["metered"] == true, Relaxed);
                self.block(i.ep.network_change());
                i.dial.notify_one();
                self.rt.as_ref().unwrap().spawn(i.greet());
                ok
            }
            // Where local mode may send ("nets"), and this device's own addresses there ("own").
            "lan" => {
                let list = |k: &str| m[k].as_array().into_iter().flatten().filter_map(|v| nearby::net(v.as_str()?)).collect::<Vec<_>>();
                let now = (list("nets"), list("own"));
                let mut lan = i.lan.lock().unwrap();
                if *lan != now { *lan = now; drop(lan); self.block(i.settle()); i.dial.notify_one(); }
                ok
            }
            "mode" => {
                let to = m["to"].as_str().filter(|t| ["local", "data"].contains(t)).ok_or("unknown mode")?;
                i.db.set_setting("mode", to).map_err(txt)?;
                self.block(i.greet()); // first, while the other device can still be reached
                self.block(i.settle());
                i.dial.notify_one();
                i.wake.notify_one();
                ok
            }
            "allow_data" => {
                let p = self.peer(m)?;
                let mut set = i.data_allowed.lock().unwrap();
                if m["yes"] == true { set.insert(p); } else { set.remove(&p); }
                i.wake.notify_one();
                ok
            }
            "cam" => {
                *i.cam.lock().unwrap() = None;
                let live = self.live(m);
                if m["on"] != true {
                    if let Ok((_, c)) = live { let _ = self.block(ask(&c, json!({"t":"hand","op":"cam_off"}), short)); }
                    return ok;
                }
                let (p, c) = live?;
                if i.blocked(&p, &c) { return Err("this would use mobile data".into()); }
                *i.cam.lock().unwrap() = Some((p, 0, Default::default()));
                let r = self.block(ask(&c, json!({"t":"hand","op":"cam_on"}), Duration::from_secs(12)));
                if r.is_err() { *i.cam.lock().unwrap() = None; }
                r
            }
            "dial" => { i.dial.notify_one(); ok }
            "next_event" => {
                let wait = Duration::from_millis(m["ms"].as_u64().unwrap_or(20_000).min(60_000));
                let (q, _) = i.events.1.wait_timeout_while(i.events.0.lock().unwrap(), wait, |q| q.is_empty()).unwrap();
                let mut q = q;
                Ok(q.pop_front().unwrap_or(Value::Null))
            }
            "theme_get" => {
                let t = i.db.setting("theme").map_err(txt)?.and_then(|t| wrap::parse(&t).ok()).unwrap_or_default();
                Ok(json!(t))
            }
            "theme_set" => {
                let t = wrap::parse(m["text"].as_str().unwrap_or(""))?;
                i.db.set_setting("theme", &serde_json::to_string_pretty(&t).map_err(txt)?).map_err(txt)?;
                Ok(json!(t))
            }
            "theme_send" => {
                let t = i.db.setting("theme").map_err(txt)?.unwrap_or_else(|| json!(wrap::Theme::default()).to_string());
                self.block(ask(&self.live(m)?.1, json!({"t":"theme","text":t}), short))
            }
            // small screen preferences; engine settings such as the device key are out of reach
            "setting" => {
                let k = m["k"].as_str().filter(|k| k.starts_with("ui_")).ok_or("unknown setting")?;
                if let Some(v) = m["v"].as_str() {
                    i.db.set_setting(k, v).map_err(txt)?;
                }
                Ok(json!({"v": i.db.setting(k).map_err(txt)?}))
            }
            "rename" => { i.db.set_setting("name", &clean_name(m["name"].as_str().unwrap_or(""))).map_err(txt)?; ok }
            other => Err(format!("unknown command {other:?}")),
        }
    }
}

fn serve_guest(i: &Arc<Inner>, c: Connection, rt: &tokio::runtime::Runtime) {
    let _in = rt.enter();
    serve(i.clone(), c);
}

impl Drop for Core {
    fn drop(&mut self) {
        if let Some(rt) = self.rt.take() {
            let ep = self.i.ep.clone();
            rt.block_on(async { let _ = tokio::time::timeout(Duration::from_secs(2), ep.close()).await; });
            rt.shutdown_timeout(Duration::from_secs(1));
        }
    }
}
