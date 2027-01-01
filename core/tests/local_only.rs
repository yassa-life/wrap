//! Local mode is process-wide, so it has its own test program.
use serde_json::{Value, json};
use std::{fs, time::{Duration, Instant}};
use wrapcore::{Core, Options, random_hex};

fn call(c: &Core, v: Value) -> Value { serde_json::from_str(&c.call(&v.to_string())).unwrap() }
fn wait(what: &str, mut f: impl FnMut() -> bool) {
    let t = Instant::now();
    while !f() {
        assert!(t.elapsed() < Duration::from_secs(25), "timed out: {what}");
        std::thread::sleep(Duration::from_millis(20));
    }
}

#[test]
fn local_mode_reaches_nearby_networks_only() {
    let dir = std::env::temp_dir().join(format!("wrap-test-{}", random_hex(6)));
    let start = |n: &str| Core::start(Options { data_dir: dir.join(n), downloads: dir.join(n).join("in"), name: n.into(), internet: false }).unwrap();
    let (laptop, phone) = (start("laptop"), start("phone"));
    let uri = call(&laptop, json!({"cmd":"pair_start"}))["uri"].clone();
    call(&phone, json!({"cmd":"pair_join","uri":uri}));
    wait("the question", || call(&laptop, json!({"cmd":"status"}))["pairing"]["state"] == "confirm");
    call(&laptop, json!({"cmd":"pair_answer","yes":true}));
    let peer = |c: &Core| call(c, json!({"cmd":"status"}))["peers"][0].clone();
    wait("linked", || peer(&laptop)["online"] == true && peer(&phone)["online"] == true);
    assert_eq!(peer(&laptop)["local_only"], false);

    // Nothing around the phone, as on mobile data: the link ends and cannot come back.
    assert!(call(&phone, json!({"cmd":"mode","to":"local"}))["err"].is_null());
    wait("the phone to hang up", || peer(&phone)["online"] == false && peer(&laptop)["online"] == false);
    assert_eq!(peer(&laptop)["local_only"], true, "the laptop was told");
    std::thread::sleep(Duration::from_secs(6)); // longer than the first try to connect again
    assert!(peer(&phone)["online"] == false && peer(&laptop)["online"] == false);

    // Back on a nearby network it links again by itself, still without the internet.
    call(&phone, json!({"cmd":"lan","nets":["10.0.0.0/8","172.16.0.0/12","192.168.0.0/16","127.0.0.0/8"],"own":[]}));
    wait("linked nearby", || peer(&phone)["online"] == true);
    assert_eq!(peer(&phone)["route"], "local");
    call(&phone, json!({"cmd":"mode","to":"data"}));
    wait("the laptop to hear of it", || peer(&laptop)["local_only"] == false);
    assert!(call(&phone, json!({"cmd":"mode","to":"everything"}))["err"].is_string());
    drop((laptop, phone));
    let _ = fs::remove_dir_all(dir);
}
