//! Sending and receiving files over one encrypted stream each: offset, bytes, checksum, confirmation.
use crate::{Inner, queue::Job};
use iroh::endpoint::{Connection, RecvStream, SendStream};
use serde_json::{Value, json};
use std::{
    fs,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, atomic::{AtomicU64, Ordering::Relaxed}},
    time::{Duration, SystemTime},
};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};

const CHUNK: usize = 512 * 1024;
const MAX_MSG: usize = 256 * 1024;
static FINALIZE: Mutex<()> = Mutex::new(());

pub enum Fail {
    /// Connection trouble: try again later.
    Net(String),
    /// Retrying cannot help.
    Fatal(String),
    /// Paused, cancelled, or it would have used mobile data.
    Stopped,
}
fn net<E: std::fmt::Display>(e: E) -> Fail {
    Fail::Net(e.to_string())
}

pub async fn write_msg(s: &mut SendStream, v: &Value) -> Result<(), String> {
    let b = serde_json::to_vec(v).map_err(|e| e.to_string())?;
    if b.len() > MAX_MSG {
        return Err("message is too large".into());
    }
    s.write_all(&(b.len() as u32).to_le_bytes()).await.map_err(|e| e.to_string())?;
    s.write_all(&b).await.map_err(|e| e.to_string())
}
pub async fn read_msg(r: &mut RecvStream) -> Result<Value, String> {
    let mut n = [0u8; 4];
    r.read_exact(&mut n).await.map_err(|e| e.to_string())?;
    let n = u32::from_le_bytes(n) as usize;
    if n > MAX_MSG {
        return Err("message is too large".into());
    }
    let mut b = vec![0; n];
    r.read_exact(&mut b).await.map_err(|e| e.to_string())?;
    serde_json::from_slice(&b).map_err(|e| e.to_string())
}

/// Turns a name sent by the other device into a safe path below the download folder.
pub fn safe_rel(rel: &str) -> Result<PathBuf, String> {
    let mut out = PathBuf::new();
    for part in rel.split('/') {
        if part.is_empty() || part == "." || part == ".." {
            return Err(format!("unsafe file name: {rel:?}"));
        }
        let mut s: String = part.chars().map(|c| if c.is_control() || "<>:\"\\|?*".contains(c) { '_' } else { c }).collect();
        while s.ends_with(['.', ' ']) {
            s.pop();
            s.push('_');
        }
        let stem = s.split('.').next().unwrap_or("").trim_end().to_ascii_uppercase();
        let port = stem.len() == 4 && (stem.starts_with("COM") || stem.starts_with("LPT")) && stem.as_bytes()[3].is_ascii_digit();
        if port || ["CON", "PRN", "AUX", "NUL"].contains(&stem.as_str()) || s == ".wrap-part" {
            s.insert(0, '_');
        }
        out.push(s);
    }
    Ok(out)
}

/// Lists a file, or every file in a folder, as (full path, name to use on the other side, size).
pub fn walk(root: &Path) -> Result<Vec<(String, String, u64)>, String> {
    let base = root.parent().unwrap_or(root).to_path_buf();
    let mut todo = vec![root.to_path_buf()];
    let mut out = vec![];
    while let Some(p) = todo.pop() {
        let m = fs::symlink_metadata(&p).map_err(|e| format!("{}: {e}", p.display()))?;
        if m.is_dir() {
            for e in fs::read_dir(&p).map_err(|e| format!("{}: {e}", p.display()))? {
                todo.push(e.map_err(|e| e.to_string())?.path());
            }
        } else if m.is_file() {
            let rel = p.strip_prefix(&base).map_err(|e| e.to_string())?;
            let rel = rel.components().map(|c| c.as_os_str().to_string_lossy()).collect::<Vec<_>>().join("/");
            out.push((p.to_str().ok_or("a file name is not readable text")?.to_string(), rel, m.len()));
        }
    }
    out.sort();
    Ok(out)
}

fn mtime(m: &fs::Metadata) -> u64 {
    m.modified().ok().and_then(|t| t.duration_since(SystemTime::UNIX_EPOCH).ok()).map(|d| d.as_secs()).unwrap_or(0)
}

async fn hash_prefix(path: PathBuf, len: u64) -> Result<blake3::Hasher, String> {
    tokio::task::spawn_blocking(move || {
        let mut h = blake3::Hasher::new();
        let f = fs::File::open(&path).map_err(|e| e.to_string())?;
        let n = std::io::copy(&mut std::io::Read::take(f, len), &mut h).map_err(|e| e.to_string())?;
        if n == len { Ok(h) } else { Err("file is shorter than expected".to_string()) }
    }).await.map_err(|e| e.to_string())?
}

pub async fn send_file(i: &Arc<Inner>, c: &Connection, j: &Job, progress: &AtomicU64) -> Result<(), Fail> {
    let path = PathBuf::from(&j.path);
    let local = |e: std::io::Error| Fail::Fatal(format!("{}: {e}", j.path));
    let before = fs::metadata(&path).map_err(local)?;
    let (size, modified) = (before.len(), mtime(&before));
    let (mut s, mut r) = c.open_bi().await.map_err(net)?;
    write_msg(&mut s, &json!({"t":"file","uid":j.uid,"rel":j.rel,"size":size,"mtime":modified,"mv":j.mv})).await.map_err(Fail::Net)?;
    let reply = read_msg(&mut r).await.map_err(Fail::Net)?;
    if let Some(e) = reply["err"].as_str() {
        return Err(Fail::Fatal(e.into()));
    }
    let mut at = reply["offset"].as_u64().unwrap_or(0);
    if at > size {
        return Err(Fail::Fatal("the other device gave a wrong resume point".into()));
    }
    let mut h = hash_prefix(path.clone(), at).await.map_err(Fail::Fatal)?;
    progress.store(at, Relaxed);

    if let Some(have) = reply["have"].as_str() {
        // The other side finished earlier but we never heard back. Trust it only if the contents match.
        if at != size || h.finalize().to_hex().as_str() != have {
            return Err(Fail::Fatal("file changed after it was sent".into()));
        }
    } else {
        let mut f = tokio::fs::File::open(&path).await.map_err(local)?;
        f.seek(std::io::SeekFrom::Start(at)).await.map_err(local)?;
        let mut buf = vec![0u8; CHUNK];
        while at < size {
            if i.db.state_of(j.id).as_deref() != Some("active") || i.blocked(&j.peer, c) {
                let _ = s.reset(1u32.into());
                return Err(Fail::Stopped);
            }
            let want = CHUNK.min((size - at) as usize);
            let n = f.read(&mut buf[..want]).await.map_err(local)?;
            if n == 0 {
                return Err(Fail::Fatal("file got shorter while sending".into()));
            }
            h.update(&buf[..n]);
            s.write_all(&buf[..n]).await.map_err(net)?;
            at += n as u64;
            progress.store(at, Relaxed);
        }
        s.write_all(h.finalize().as_bytes()).await.map_err(net)?;
        let _ = s.finish();
        let done = read_msg(&mut r).await.map_err(Fail::Net)?;
        match done["err"].as_str() {
            // One automatic retry from zero; a second mismatch in a row is reported.
            Some("checksum") if !j.error.starts_with("checksum") => return Err(Fail::Net("checksum did not match, sending again".into())),
            Some(e) => return Err(Fail::Fatal(e.into())),
            None if done["ok"] == true => {}
            None => return Err(Fail::Net("no confirmation".into())),
        }
    }
    if j.mv {
        // Only now is the copy confirmed. Keep the original if it changed meanwhile.
        let after = fs::metadata(&path).map_err(local)?;
        if after.len() != size || mtime(&after) != modified {
            return Err(Fail::Fatal("copied, but the original changed, so it was kept".into()));
        }
        fs::remove_file(&path).map_err(|e| Fail::Fatal(format!("copied, but the original could not be deleted: {e}")))?;
        // A moved folder goes too once it is empty; remove_dir refuses anything that is not.
        let mut dir = path.parent();
        for _ in 1..j.rel.split('/').count() {
            dir = dir.filter(|d| fs::remove_dir(d).is_ok()).and_then(|d| d.parent());
        }
    }
    Ok(())
}

fn part_prefix(peer: &str, uid: &str) -> String {
    blake3::hash(format!("{peer}\n{uid}").as_bytes()).to_hex()[..24].to_string()
}
pub fn discard_part(i: &Inner, peer: &str, uid: &str) {
    let pre = part_prefix(peer, uid);
    for e in fs::read_dir(i.downloads.join(".wrap-part")).into_iter().flatten().flatten() {
        if e.file_name().to_string_lossy().starts_with(&pre) {
            let _ = fs::remove_file(e.path());
        }
    }
}

pub async fn receive_file(i: &Arc<Inner>, peer: &str, m: Value, s: &mut SendStream, r: &mut RecvStream) -> Result<(), String> {
    let uid = m["uid"].as_str().filter(|u| u.len() <= 64).ok_or("bad request")?.to_string();
    let rel = m["rel"].as_str().ok_or("bad request")?.to_string();
    let (size, modified) = (m["size"].as_u64().ok_or("bad request")?, m["mtime"].as_u64().unwrap_or(0));
    let target = match safe_rel(&rel) {
        Ok(p) => i.downloads.join(p),
        Err(e) => return write_msg(s, &json!({"err": e})).await,
    };
    if let Some(h) = i.db.finished_hash(peer, &uid, size) {
        return write_msg(s, &json!({"offset": size, "have": h})).await;
    }
    let dir = i.downloads.join(".wrap-part");
    let part = dir.join(format!("{}-{size}-{modified}.part", part_prefix(peer, &uid)));
    if !i.receiving.lock().unwrap().insert(part.clone()) {
        return write_msg(s, &json!({"err": "already receiving this file"})).await;
    }
    let id = i.db.incoming(peer, &uid, &rel, size, m["mv"] == true).map_err(|e| e.to_string());
    let res = match id {
        Ok(id) => {
            let res = receive_into(i, id, &dir, &part, &target, size, modified, s, r).await;
            match &res {
                Ok(p) => i.event(json!({"e":"received","path":p,"name":rel,"peer":peer})),
                Err(e) => { let _ = i.db.transition(id, &["active"], "waiting", e); }
            }
            res.map(|_| ())
        }
        Err(e) => Err(e),
    };
    i.receiving.lock().unwrap().remove(&part);
    res
}

#[allow(clippy::too_many_arguments)]
async fn receive_into(i: &Arc<Inner>, id: i64, dir: &Path, part: &Path, target: &Path, size: u64, modified: u64, s: &mut SendStream, r: &mut RecvStream) -> Result<String, String> {
    let io = |e: std::io::Error| format!("cannot write here: {e}");
    let opened = async {
        fs::create_dir_all(dir).map_err(io)?;
        let f = tokio::fs::OpenOptions::new().create(true).append(true).open(part).await.map_err(io)?;
        let mut at = f.metadata().await.map_err(io)?.len();
        if at > size {
            f.set_len(0).await.map_err(io)?;
            at = 0;
        }
        Ok::<_, String>((f, at, hash_prefix(part.to_path_buf(), at).await?))
    }.await;
    let (mut f, mut at, mut h) = match opened {
        Ok(x) => x,
        Err(e) => {
            write_msg(s, &json!({"err": e})).await?;
            return Err(e);
        }
    };
    let progress = i.progress(id);
    progress.store(at, Relaxed);
    write_msg(s, &json!({"offset": at})).await?;
    let mut buf = vec![0u8; CHUNK];
    while at < size {
        let want = CHUNK.min((size - at) as usize);
        let n = match r.read(&mut buf[..want]).await {
            Ok(Some(n)) => n,
            Ok(None) => { let _ = f.flush().await; return Err("the other device stopped".into()); }
            Err(e) => { let _ = f.flush().await; return Err(e.to_string()); }
        };
        h.update(&buf[..n]);
        if let Err(e) = f.write_all(&buf[..n]).await {
            let e = io(e);
            write_msg(s, &json!({"err": e})).await?;
            return Err(e);
        }
        at += n as u64;
        progress.store(at, Relaxed);
    }
    let mut want = [0u8; 32];
    r.read_exact(&mut want).await.map_err(|e| e.to_string())?;
    let saved = async { f.flush().await?; f.sync_all().await }.await;
    let f = f.into_std().await;
    let hash = h.finalize();
    // shortcut: noticed only after it arrived, let the sender name its checksum first if repeated large files cost too much time
    let mut twin = None;
    if hash == blake3::Hash::from_bytes(want) {
        for p in names(target) {
            let Ok(m) = fs::symlink_metadata(&p) else { break };
            if m.is_file() && m.len() == size && hash_prefix(p.clone(), size).await.is_ok_and(|h| h.finalize() == hash) { twin = Some(p); break; }
        }
    }
    let done = saved.map_err(io).and_then(|_| {
        if hash != blake3::Hash::from_bytes(want) {
            drop(f);
            let _ = fs::remove_file(part);
            return Err("checksum".to_string());
        }
        if modified > 0 {
            let _ = f.set_modified(SystemTime::UNIX_EPOCH + Duration::from_secs(modified));
        }
        drop(f);
        let _one = FINALIZE.lock().unwrap_or_else(|e| e.into_inner());
        fs::create_dir_all(target.parent().unwrap_or(target)).map_err(io)?;
        let to = match twin {
            Some(same) => { fs::remove_file(part).map_err(io)?; same }
            None => { let to = free_name(target); fs::rename(part, &to).map_err(io)?; to }
        };
        let to = to.to_string_lossy().into_owned();
        i.db.received(id, &to, hash.to_hex().as_str()).map_err(|e| e.to_string())?;
        Ok(to)
    });
    let reply = match &done {
        Ok(_) => json!({"ok": true}),
        Err(e) => json!({"err": e}),
    };
    write_msg(s, &reply).await?;
    done
}

/// Never overwrites: "a.txt" becomes "a (1).txt" when taken.
fn free_name(p: &Path) -> PathBuf {
    names(p).find(|c| fs::symlink_metadata(c).is_err()).unwrap()
}
fn names(p: &Path) -> impl Iterator<Item = PathBuf> {
    let stem = p.file_stem().unwrap_or_default().to_string_lossy().into_owned();
    let ext = p.extension().map(|e| format!(".{}", e.to_string_lossy())).unwrap_or_default();
    (0..).map(move |n| if n == 0 { p.to_path_buf() } else { p.with_file_name(format!("{stem} ({n}){ext}")) })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn names_cannot_escape_the_download_folder() {
        for bad in ["../../x", "a/../b", "/etc/passwd", "a//b", "", ".", ".."] {
            assert!(safe_rel(bad).is_err(), "{bad:?}");
        }
        let f = |s: &str| safe_rel(s).unwrap().to_string_lossy().replace('\\', "/");
        assert_eq!(f("Trip/photo 1.jpg"), "Trip/photo 1.jpg");
        assert_eq!(f("C:\\Windows\\x"), "C__Windows_x");
        assert_eq!(f("nul.txt"), "_nul.txt");
        assert_eq!(f("COM1"), "_COM1");
        assert_eq!(f("name."), "name_");
        assert_eq!(f(".wrap-part/x"), "_.wrap-part/x");
        assert_eq!(f(".hidden"), ".hidden");
    }
}
