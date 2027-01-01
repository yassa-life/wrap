//! Paired devices, settings and the transfer queue, kept in SQLite so they survive restarts.
use rusqlite::{Connection, OptionalExtension, Row, params};
use serde::Serialize;
use std::{path::Path, sync::Mutex, time::SystemTime};

type R<T> = rusqlite::Result<T>;

#[derive(Serialize, Clone, Debug)]
pub struct Job {
    pub id: i64,
    pub uid: String,
    pub peer: String,
    pub dir: String,
    pub path: String,
    pub rel: String,
    pub size: u64,
    pub mv: bool,
    pub state: String,
    pub error: String,
    pub created: i64,
    pub updated: i64,
}

#[derive(Serialize, Clone, Debug)]
pub struct Peer {
    pub id: String,
    pub name: String,
    pub addrs: String,
    pub seen: i64,
}

pub fn now() -> i64 {
    SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0)
}

pub struct Db(Mutex<Connection>);

const COLS: &str = "id,uid,peer,dir,path,rel,size,mv,state,error,created,updated";
fn job(r: &Row) -> R<Job> {
    Ok(Job {
        id: r.get(0)?, uid: r.get(1)?, peer: r.get(2)?, dir: r.get(3)?, path: r.get(4)?, rel: r.get(5)?,
        size: r.get::<_, i64>(6)? as u64, mv: r.get(7)?, state: r.get(8)?, error: r.get(9)?,
        created: r.get(10)?, updated: r.get(11)?,
    })
}

impl Db {
    pub fn open(file: &Path) -> R<Db> {
        let c = Connection::open(file)?;
        c.pragma_update(None, "journal_mode", "WAL")?;
        c.execute_batch(
            "CREATE TABLE IF NOT EXISTS peers(id TEXT PRIMARY KEY, name TEXT NOT NULL, addrs TEXT NOT NULL, seen INTEGER NOT NULL);
             CREATE TABLE IF NOT EXISTS settings(k TEXT PRIMARY KEY, v TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS jobs(id INTEGER PRIMARY KEY, uid TEXT NOT NULL, peer TEXT NOT NULL, dir TEXT NOT NULL,
               path TEXT NOT NULL, rel TEXT NOT NULL, size INTEGER NOT NULL, mv INTEGER NOT NULL, state TEXT NOT NULL,
               error TEXT NOT NULL DEFAULT '', hash TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL, updated INTEGER NOT NULL,
               UNIQUE(peer, dir, uid));
             UPDATE jobs SET state='queued' WHERE dir='out' AND state='active';
             UPDATE jobs SET state='waiting' WHERE dir='in' AND state='active';",
        )?;
        Ok(Db(Mutex::new(c)))
    }
    fn c(&self) -> std::sync::MutexGuard<'_, Connection> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn setting(&self, k: &str) -> R<Option<String>> {
        self.c().query_row("SELECT v FROM settings WHERE k=?", [k], |r| r.get(0)).optional()
    }
    pub fn set_setting(&self, k: &str, v: &str) -> R<()> {
        self.c().execute("INSERT INTO settings VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v", [k, v]).map(|_| ())
    }

    pub fn drop_setting(&self, k: &str) -> R<()> {
        self.c().execute("DELETE FROM settings WHERE k=?", [k]).map(|_| ())
    }
    pub fn peers(&self) -> R<Vec<Peer>> {
        self.c().prepare("SELECT id,name,addrs,seen FROM peers ORDER BY name")?
            .query_map([], |r| Ok(Peer { id: r.get(0)?, name: r.get(1)?, addrs: r.get(2)?, seen: r.get(3)? }))?.collect()
    }
    pub fn is_paired(&self, id: &str) -> bool {
        self.c().query_row("SELECT 1 FROM peers WHERE id=?", [id], |_| Ok(())).is_ok()
    }
    pub fn add_peer(&self, id: &str, name: &str, addrs: &str) -> R<()> {
        // Older addresses stay, newest first, so coming back to a known network works without the internet.
        let old: String = self.c().query_row("SELECT addrs FROM peers WHERE id=?", [id], |r| r.get(0)).optional()?.unwrap_or_default();
        let mut all: Vec<&str> = vec![];
        for a in addrs.split(',').chain(old.split(',')) {
            if !a.is_empty() && !all.contains(&a) && all.len() < 16 {
                all.push(a);
            }
        }
        let addrs = all.join(",");
        self.c().execute(
            "INSERT INTO peers VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name, addrs=excluded.addrs, seen=excluded.seen",
            params![id, name, addrs, now()],
        ).map(|_| ())
    }
    pub fn remove_peer(&self, id: &str) -> R<()> {
        let c = self.c();
        c.execute("UPDATE jobs SET state='cancelled', updated=?2 WHERE peer=?1 AND state NOT IN('done','failed','cancelled')", params![id, now()])?;
        c.execute("DELETE FROM peers WHERE id=?", [id]).map(|_| ())
    }

    /// Adds everything in one transaction: a folder is queued completely or not at all.
    pub fn enqueue(&self, peer: &str, files: &[(String, String, u64)], mv: bool) -> R<usize> {
        let mut c = self.c();
        let t = c.transaction()?;
        for (path, rel, size) in files {
            t.execute(
                "INSERT INTO jobs(uid,peer,dir,path,rel,size,mv,state,created,updated) VALUES(?,?,'out',?,?,?,?,'queued',?,?)",
                params![crate::random_hex(12), peer, path, rel, *size as i64, mv, now(), now()],
            )?;
        }
        t.commit()?;
        Ok(files.len())
    }
    pub fn jobs(&self, limit: i64) -> R<Vec<Job>> {
        self.c().prepare(&format!(
            "SELECT {COLS} FROM jobs ORDER BY CASE state WHEN 'active' THEN 0 WHEN 'queued' THEN 1 WHEN 'waiting' THEN 1 WHEN 'paused' THEN 2 ELSE 3 END, CASE WHEN state IN('queued','paused') THEN id ELSE -updated END LIMIT ?"
        ))?.query_map([limit], job)?.collect()
    }
    pub fn counts(&self) -> R<Vec<(String, i64)>> {
        self.c().prepare("SELECT state, count(*) FROM jobs GROUP BY state")?.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?.collect()
    }
    pub fn next_out(&self, peer: &str) -> R<Option<Job>> {
        let c = self.c();
        let j = c.query_row(&format!("SELECT {COLS} FROM jobs WHERE peer=? AND dir='out' AND state='queued' ORDER BY id LIMIT 1"), [peer], job).optional()?;
        if let Some(j) = &j {
            c.execute("UPDATE jobs SET state='active', error='', updated=? WHERE id=?", params![now(), j.id])?;
        }
        Ok(j)
    }
    pub fn state_of(&self, id: i64) -> Option<String> {
        self.c().query_row("SELECT state FROM jobs WHERE id=?", [id], |r| r.get(0)).ok()
    }
    /// Moves a job to `to` only if it is currently in one of `from`, so a late worker cannot undo a cancel.
    pub fn transition(&self, id: i64, from: &[&str], to: &str, error: &str) -> R<bool> {
        let list = from.iter().map(|s| format!("'{s}'")).collect::<Vec<_>>().join(",");
        Ok(self.c().execute(
            &format!("UPDATE jobs SET state=?, error=?, updated=? WHERE id=? AND state IN({list})"),
            params![to, error, now(), id],
        )? > 0)
    }
    pub fn clear_finished(&self) -> R<usize> {
        self.c().execute("DELETE FROM jobs WHERE state IN('done','failed','cancelled')", [])
    }

    pub fn incoming(&self, peer: &str, uid: &str, rel: &str, size: u64, mv: bool) -> R<i64> {
        self.c().query_row(
            "INSERT INTO jobs(uid,peer,dir,path,rel,size,mv,state,created,updated) VALUES(?1,?2,'in','',?3,?4,?5,'active',?6,?6)
             ON CONFLICT(peer,dir,uid) DO UPDATE SET state='active', error='', size=excluded.size, updated=excluded.updated RETURNING id",
            params![uid, peer, rel, size as i64, mv, now()], |r| r.get(0),
        )
    }
    pub fn received(&self, id: i64, path: &str, hash: &str) -> R<()> {
        self.c().execute("UPDATE jobs SET state='done', path=?, hash=?, updated=? WHERE id=?", params![path, hash, now(), id]).map(|_| ())
    }
    /// Checksum of a file already fully received, for when the sender missed our confirmation.
    pub fn finished_hash(&self, peer: &str, uid: &str, size: u64) -> Option<String> {
        self.c().query_row(
            "SELECT hash FROM jobs WHERE peer=? AND uid=? AND dir='in' AND state='done' AND size=?",
            params![peer, uid, size as i64], |r| r.get(0),
        ).ok()
    }
}
