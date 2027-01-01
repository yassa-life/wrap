//! Two real engines on this machine, talking over the network stack.
use serde_json::{Value, json};
use std::{fs, path::{Path, PathBuf}, time::{Duration, Instant}};
use wrapcore::{Core, Options, random_hex};

struct Dev { core: Option<Core>, dir: PathBuf }
impl Dev {
    fn new(name: &str) -> Dev {
        let dir = std::env::temp_dir().join(format!("wrap-test-{}", random_hex(6)));
        let mut d = Dev { core: None, dir };
        d.start(name);
        d
    }
    fn start(&mut self, name: &str) {
        self.core = Some(Core::start(Options { data_dir: self.dir.join("data"), downloads: self.dir.join("in"), name: name.into(), internet: false }).unwrap());
    }
    fn call(&self, v: Value) -> Value {
        serde_json::from_str(&self.core.as_ref().unwrap().call(&v.to_string())).unwrap()
    }
    fn ok(&self, v: Value) -> Value {
        let r = self.call(v.clone());
        assert!(r["err"].is_null(), "{v} -> {r}");
        r
    }
    fn job(&self, name: &str) -> Value {
        self.ok(json!({"cmd":"jobs"}))["jobs"].as_array().unwrap().iter().find(|j| j["rel"].as_str().unwrap().ends_with(name)).cloned().unwrap_or(Value::Null)
    }
}
impl Drop for Dev {
    fn drop(&mut self) {
        self.core = None;
        let _ = fs::remove_dir_all(&self.dir);
    }
}
fn wait(what: &str, mut f: impl FnMut() -> bool) {
    let t = Instant::now();
    while !f() {
        assert!(t.elapsed() < Duration::from_secs(25), "timed out: {what}");
        std::thread::sleep(Duration::from_millis(15));
    }
}
fn pair(a: &Dev, b: &Dev) {
    let uri = a.ok(json!({"cmd":"pair_start"}))["uri"].clone();
    let code = b.ok(json!({"cmd":"pair_join","uri":uri}))["code"].clone();
    wait("host asks", || a.ok(json!({"cmd":"status"}))["pairing"]["code"] == code);
    a.ok(json!({"cmd":"pair_answer","yes":true}));
    for d in [a, b] {
        wait("online", || d.ok(json!({"cmd":"status"}))["peers"][0]["online"] == true);
    }
}
fn bytes(n: usize) -> Vec<u8> {
    let mut x = 0x9E37_79B9u32;
    (0..n).map(|_| { x ^= x << 13; x ^= x >> 17; x ^= x << 5; x as u8 }).collect()
}
fn put(p: &Path, b: &[u8]) { fs::create_dir_all(p.parent().unwrap()).unwrap(); fs::write(p, b).unwrap(); }

#[test]
fn finds_each_other_again_after_both_restart() {
    let (mut a, mut b) = (Dev::new("Laptop"), Dev::new("Phone"));
    pair(&a, &b);
    a.core = None;
    b.core = None;
    a.start("Laptop");
    b.start("Phone");
    wait("online again", || a.ok(json!({"cmd":"status"}))["peers"][0]["online"] == true);
}

#[test]
fn only_controls_a_laptop_that_allows_it() {
    let (a, b) = (Dev::new("Laptop"), Dev::new("Phone"));
    let got = std::sync::Arc::new(std::sync::Mutex::new(vec![]));
    let g = got.clone();
    a.core.as_ref().unwrap().on_hand(Box::new(move |op, m| { g.lock().unwrap().push(m.clone()); Ok(if op == "screen" { (json!({"w":2,"hash":"h"}), vec![7u8; 300_000]) } else { (json!({"ok":true}), vec![]) }) }));
    let screen = || b.core.as_ref().unwrap().screen(&json!({"w":1280}));
    pair(&a, &b);
    let tap = json!({"cmd":"input","ev":[{"k":"click","b":"l"}]});
    assert!(b.call(tap.clone())["err"].as_str().unwrap().contains("Control is off"));
    assert!(screen().is_err());
    assert!(got.lock().unwrap().is_empty(), "nothing reaches the mouse while control is off");
    b.ok(json!({"cmd":"unlock","key":"k"}));
    assert_eq!(got.lock().unwrap().pop().unwrap()["key"], "k", "unlocking has its own key, so it works while control is off");
    a.ok(json!({"cmd":"setting","k":"ui_control","v":"1"}));
    b.ok(tap.clone());
    assert_eq!(got.lock().unwrap()[0]["ev"][0]["k"], "click");
    let (v, jpeg) = screen().unwrap();
    assert_eq!((v["w"].as_u64(), jpeg.len()), (Some(2), 300_000));
    assert!(a.call(tap.clone())["err"].is_string(), "the phone cannot be controlled");
    a.ok(json!({"cmd":"setting","k":"ui_control","v":"0"}));
    assert!(b.call(tap)["err"].is_string(), "turning it off works at once");
}

#[test]
fn shows_the_phones_camera_only_while_it_is_shared() {
    let (a, b, x) = (Dev::new("Laptop"), Dev::new("Phone"), Dev::new("Other laptop"));
    for l in [&a, &x] { l.core.as_ref().unwrap().on_hand(Box::new(|op, m| if op == "cam_on" && m["from"].as_str().unwrap().len() < 10 { Err("no sender".into()) } else { Ok((json!({"ok":true}), vec![])) })); }
    pair(&a, &b); pair(&x, &b);
    let id = |of: &Dev, name: &str| of.ok(json!({"cmd":"status"}))["peers"].as_array().unwrap().iter().find(|p| p["name"] == name).unwrap()["id"].as_str().unwrap().to_string();
    let (phone, laptop) = (id(&a, "Phone"), id(&b, "Laptop"));
    let (see, cam) = (|d: &Dev| d.core.as_ref().unwrap().look(&phone, true), b.core.as_ref().unwrap());
    assert!(see(&a).is_err() && cam.wanted() == 0, "off until the phone starts it");
    b.ok(json!({"cmd":"cam","on":true,"peer":laptop}));
    assert!(cam.wanted() == 0, "nobody asked yet");
    std::thread::scope(|s| {
        let got = s.spawn(|| see(&a));
        wait("the laptop to ask", || cam.wanted() == 2);
        cam.show(json!({"turn":90}), vec![5; 200_000]);
        let (v, jpeg) = got.join().unwrap().unwrap();
        assert_eq!((v["turn"].as_u64(), v["n"].as_u64(), jpeg.len()), (Some(90), Some(1), 200_000));
    });
    assert_eq!(see(&a).unwrap().1.len(), 0, "no picture came, and it did not wait forever");
    assert!(cam.wanted() == 0, "a request that ran out is forgotten");
    assert!(see(&x).is_err(), "only the laptop that was chosen");
    b.ok(json!({"cmd":"cam","on":false,"peer":laptop}));
    assert!(see(&a).is_err());
}

#[test]
fn shows_files_only_when_allowed_and_sends_them_back() {
    let (a, b, c) = (Dev::new("Laptop"), Dev::new("Phone"), Dev::new("Other phone"));
    let doc = a.dir.join("Docs"); put(&doc.join("x/a.txt"), b"hello"); put(&doc.join("b.txt"), b"hi");
    let d = doc.clone();
    a.core.as_ref().unwrap().on_hand(Box::new(move |op, _| Ok(match op { "files_get" => (json!({"paths":[d]}), vec![]), "files_thumb" => (json!({}), vec![9; 10]), _ => (json!({"items":[]}), vec![]) })));
    pair(&a, &b); pair(&a, &c);
    a.ok(json!({"cmd":"setting","k":"ui_control","v":"1"}));
    let get = json!({"cmd":"files_get","paths":["Docs"]});
    assert!(b.call(get.clone())["err"].as_str().unwrap().contains("Files are not shared"), "control does not open the files");
    assert!(b.core.as_ref().unwrap().thumb(&json!({"thumb":"x"})).is_err());
    a.ok(json!({"cmd":"setting","k":"ui_files","v":"1"}));
    b.ok(json!({"cmd":"files_list","path":""}));
    assert_eq!(b.core.as_ref().unwrap().thumb(&json!({"thumb":"x"})).unwrap().1.len(), 10);
    let mut count = get.clone(); count["count"] = json!(true);
    assert_eq!(b.ok(count), json!({"files":2,"bytes":7}));
    assert_eq!(a.ok(json!({"cmd":"jobs"}))["jobs"], json!([]), "counting sends nothing");
    b.ok(get);
    wait("downloaded", || b.ok(json!({"cmd":"status"}))["counts"]["done"] == 2);
    assert_eq!(fs::read(b.dir.join("in/Docs/x/a.txt")).unwrap(), b"hello");
    assert!(doc.join("b.txt").exists(), "a download never removes the original");
    assert_eq!(c.ok(json!({"cmd":"jobs"}))["jobs"], json!([]), "only the phone that asked gets them");
}

#[test]
fn pairs_moves_a_folder_and_shares_clipboard() {
    let (a, b) = (Dev::new("Laptop"), Dev::new("Phone"));
    assert!(b.call(json!({"cmd":"send","paths":["x"]}))["err"].is_string(), "nothing is sent before pairing");
    pair(&a, &b);
    let big = bytes(3_000_000);
    put(&b.dir.join("Trip/a/pic.jpg"), &big);
    put(&b.dir.join("Trip/note.txt"), b"hi");
    put(&b.dir.join("Trip/.hidden"), b"");
    put(&a.dir.join("in/Trip/note.txt"), b"already here");
    b.ok(json!({"cmd":"send","paths":[b.dir.join("Trip")],"move":true}));
    wait("moved", || b.ok(json!({"cmd":"status"}))["counts"]["done"] == 3);
    assert_eq!(fs::read(a.dir.join("in/Trip/a/pic.jpg")).unwrap(), big);
    assert_eq!(fs::read(a.dir.join("in/Trip/note.txt")).unwrap(), b"already here", "existing files are never overwritten");
    assert_eq!(fs::read(a.dir.join("in/Trip/note (1).txt")).unwrap(), b"hi");
    assert!(a.dir.join("in/Trip/.hidden").exists());
    assert!(!b.dir.join("Trip").exists(), "move removes the originals after confirmation, and the folders they leave empty");

    put(&b.dir.join("one.jpg"), b"1");
    for bad in [json!({"into":"../x"}), json!({"into":"x","move":true})] {
        let mut m = json!({"cmd":"send","paths":[b.dir.join("one.jpg")]}); m.as_object_mut().unwrap().extend(bad.as_object().unwrap().clone());
        assert!(b.call(m)["err"].is_string(), "{bad}");
    }
    b.ok(json!({"cmd":"send","paths":[b.dir.join("one.jpg")],"into":"Photo backup/2027-01"}));
    wait("told it was sent", || { let e = b.ok(json!({"cmd":"next_event","ms":200})); e["e"] == "sent" && e["path"].as_str().unwrap().ends_with("one.jpg") });
    assert_eq!(fs::read(a.dir.join("in/Photo backup/2027-01/one.jpg")).unwrap(), b"1");
    assert!(b.dir.join("one.jpg").exists(), "a copy keeps the original");
    // The same picture again is kept once, another one with that name is kept next to it, and that one again is kept once too.
    for (text, files) in [(b"1", 1), (b"2", 2), (b"2", 2), (b"1", 2)] {
        let before = b.ok(json!({"cmd":"status"}))["counts"]["done"].as_u64().unwrap();
        put(&b.dir.join("one.jpg"), text);
        b.ok(json!({"cmd":"send","paths":[b.dir.join("one.jpg")],"into":"Photo backup/2027-01"}));
        wait("sent again", || b.ok(json!({"cmd":"status"}))["counts"]["done"].as_u64().unwrap() > before);
        assert_eq!(fs::read_dir(a.dir.join("in/Photo backup/2027-01")).unwrap().count(), files);
    }
    assert_eq!(fs::read(a.dir.join("in/Photo backup/2027-01/one.jpg")).unwrap(), b"1");
    assert_eq!(fs::read(a.dir.join("in/Photo backup/2027-01/one (1).jpg")).unwrap(), b"2");

    a.ok(json!({"cmd":"clip","text":"héllo"}));
    wait("clip", || b.ok(json!({"cmd":"next_event","ms":200}))["text"] == "héllo");
    a.ok(json!({"cmd":"clip","text":"pw","secret":true}));
    wait("secret stays marked", || b.ok(json!({"cmd":"next_event","ms":200}))["secret"] == true);
    assert!(b.ok(json!({"cmd":"ping"}))["ms"].as_f64().unwrap() < 2000.0);
    let v = b.ok(json!({"cmd":"speed"}));
    assert!(v["up"].as_f64().unwrap() > 1.0 && v["down"].as_f64().unwrap() > 1.0, "{v}");
    assert!(b.ok(json!({"cmd":"status"}))["port"].as_u64().unwrap() > 0);
}

#[test]
fn pauses_resumes_and_repairs_damage_without_losing_the_original() {
    let (mut a, b) = (Dev::new("Laptop"), Dev::new("Phone"));
    pair(&a, &b);
    let data = bytes(60_000_000);
    let src = b.dir.join("film.mp4");
    put(&src, &data);
    let part = |a: &Dev| fs::read_dir(a.dir.join("in/.wrap-part")).into_iter().flatten().flatten().next().map(|e| e.path());
    let pause_midway = |a: &Dev| {
        wait("some bytes", || b.job("film.mp4")["done"].as_u64().unwrap_or(0) > 2_000_000);
        b.ok(json!({"cmd":"pause"}));
        assert_eq!(b.job("film.mp4")["state"], "paused");
        wait("receiver stops", || a.job("film.mp4")["state"] == "waiting");
        assert!(src.exists(), "a paused move keeps the original");
    };
    b.ok(json!({"cmd":"send","paths":[src],"move":true}));
    pause_midway(&a);

    // Damage what arrived and restart the receiver: the checksum must catch it and the file must still arrive intact.
    let p = part(&a).expect("partial file");
    a.core = None;
    let mut half = fs::read(&p).unwrap();
    assert!(!half.is_empty() && half.len() < data.len());
    half[1000] ^= 0xFF;
    fs::write(&p, half).unwrap();
    a.start("Laptop");
    b.ok(json!({"cmd":"resume"}));
    wait("finished", || b.job("film.mp4")["state"] == "done");
    assert!(fs::read(a.dir.join("in/film.mp4")).unwrap() == data);
    assert!(!src.exists());
    assert!(part(&a).is_none(), "no leftovers");
}

#[test]
fn strangers_and_used_codes_are_refused() {
    let (a, b, c) = (Dev::new("Laptop"), Dev::new("Phone"), Dev::new("Stranger"));
    let uri = a.ok(json!({"cmd":"pair_start"}))["uri"].as_str().unwrap().to_string();
    b.ok(json!({"cmd":"pair_join","uri":uri}));
    wait("host asks", || !a.ok(json!({"cmd":"status"}))["pairing"].is_null());
    c.ok(json!({"cmd":"pair_join","uri":uri}));
    wait("second use refused", || c.ok(json!({"cmd":"next_event","ms":200}))["e"] == "pair_failed");
    a.ok(json!({"cmd":"pair_answer","yes":false}));
    wait("refusal arrives", || b.ok(json!({"cmd":"next_event","ms":200}))["e"] == "pair_failed");
    for d in [&a, &b, &c] {
        assert_eq!(d.ok(json!({"cmd":"status"}))["peers"], json!([]));
    }
}
