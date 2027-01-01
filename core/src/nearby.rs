//! Finds linked devices on the same network without the internet: one small broadcast, answered only by a linked device.
use crate::{Inner, route};
use iroh::TransportAddr;
use std::{net::{IpAddr, Ipv4Addr, SocketAddr}, sync::Arc};
use tokio::net::UdpSocket;

const PORT: u16 = 47821;
const SIZE: usize = 23;

/// An address and how many bits of it name the network, such as 192.168.1.5/24.
pub type Net = (IpAddr, u8);
pub fn net(s: &str) -> Option<Net> {
    let (a, n) = s.split_once('/')?;
    let (a, n): Net = (a.split('%').next()?.parse().ok()?, n.parse().ok()?);
    (n <= if a.is_ipv4() { 32 } else { 128 }).then_some((a, n))
}
/// Where one packet reaches everyone on this network. Large networks are left alone.
fn everyone((a, n): Net) -> Option<Ipv4Addr> {
    let IpAddr::V4(a) = a else { return None };
    ((16..=30).contains(&n) && route::classify(Some(a.into())) == route::Path::Local && !a.is_loopback()).then(|| Ipv4Addr::from(u32::from(a) | (u32::MAX >> n)))
}

/// Only the two linked devices can tell who this is from.
fn tag(from: &str, to: &str) -> [u8; 16] {
    blake3::hash(format!("{from}>{to}").as_bytes()).as_bytes()[..16].try_into().unwrap()
}
fn pack(from: &str, to: &str, port: u16, answer: bool) -> Vec<u8> {
    let mut b = b"wrap".to_vec();
    b.push(answer as u8);
    b.extend(port.to_be_bytes());
    b.extend(tag(from, to));
    b
}
fn read(b: &[u8], me: &str, peers: &[String]) -> Option<(String, u16, bool)> {
    if b.len() != SIZE || &b[..4] != b"wrap" {
        return None;
    }
    let who = peers.iter().find(|p| tag(p, me) == b[7..])?;
    Some((who.clone(), u16::from_be_bytes([b[5], b[6]]), b[4] == 1))
}

fn port(i: &Inner) -> u16 {
    i.ep.bound_sockets().iter().find(|a| a.is_ipv4()).map_or(0, |a| a.port())
}
/// Asks the networks around this device where its missing devices are.
pub async fn ask(i: &Inner, missing: &[String], nets: &[Net]) {
    let Some(s) = i.near.get() else { return };
    for to in nets.iter().filter_map(|n| everyone(*n)) {
        for p in missing {
            let _ = s.send_to(&pack(&i.me(), p, port(i), false), (to, PORT)).await;
        }
    }
}
pub async fn listen(i: Arc<Inner>) {
    let Ok(s) = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, PORT)).await else { return };
    let _ = s.set_broadcast(true);
    let s = Arc::new(s);
    let _ = i.near.set(s.clone());
    i.dial.notify_one();
    let mut b = [0u8; 64];
    loop {
        let Ok((n, from)) = s.recv_from(&mut b).await else {
            tokio::time::sleep(std::time::Duration::from_secs(1)).await; // Windows reports an unreachable receiver here
            continue;
        };
        if route::classify(Some(from.ip())) != route::Path::Local { continue; }
        let peers = i.db.peers().unwrap_or_default();
        let ids: Vec<String> = peers.iter().map(|p| p.id.clone()).collect();
        let Some((who, at, answer)) = read(&b[..n], &i.me(), &ids) else { continue };
        if !answer {
            // A firewall lets this through on the other side, because it was asked for.
            let _ = s.send_to(&pack(&i.me(), &who, port(&i), true), from).await;
        }
        if i.conn(&who).is_none() {
            // Only a hint: the connection itself proves who is there.
            let name = peers.iter().find(|p| p.id == who).map_or("", |p| &p.name);
            let _ = i.db.add_peer(&who, name, &SocketAddr::new(from.ip(), at).to_string());
            i.dial.notify_one();
        }
    }
}

/// This computer's own addresses. A phone is told by its app instead.
#[cfg(windows)]
pub fn own() -> Vec<Net> {
    netdev::get_interfaces().into_iter().filter(|n| n.is_up()).flat_map(|n| n.ipv4).map(|a| (a.addr().into(), a.prefix_len())).collect()
}

/// True when this computer is online through that phone, by hotspot or cable: then its internet data is the phone's.
pub fn through(i: &Inner, peer: &str, addrs: &str, gateways: &[Ipv4Addr]) -> bool {
    let now = i.conn(peer).and_then(|c| c.paths().iter().find(|p| p.is_selected()).and_then(|p| match p.remote_addr() { TransportAddr::Ip(a) => Some(a.ip()), _ => None }));
    gateways.iter().any(|g| now == Some(IpAddr::V4(*g)) || addrs.split(',').any(|a| a.parse::<SocketAddr>().is_ok_and(|a| a.ip() == IpAddr::V4(*g))))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_a_linked_device_understands_the_question() {
        let (a, b, x) = ("aaa".to_string(), "bbb".to_string(), "xxx".to_string());
        let q = pack(&a, &b, 4711, false);
        assert_eq!(q.len(), SIZE);
        assert_eq!(read(&q, &b, &[x.clone(), a.clone()]), Some((a.clone(), 4711, false)));
        assert_eq!(read(&pack(&a, &b, 1, true), &b, &[a.clone()]), Some((a.clone(), 1, true)));
        assert!(read(&q, &x, &[a.clone(), b.clone()]).is_none(), "meant for someone else");
        assert!(read(&q, &b, &[x]).is_none(), "from a stranger");
        assert!(read(&q[..22], &b, &[a]).is_none() && read(b"", &b, &[]).is_none());
    }
    #[test]
    fn asks_small_private_networks_only() {
        let e = |s: &str| everyone(net(s).unwrap()).map(|a| a.to_string());
        assert_eq!(e("192.168.43.7/24").as_deref(), Some("192.168.43.255"));
        assert_eq!(e("172.28.10.67/19").as_deref(), Some("172.28.31.255"));
        for no in ["10.0.0.1/8", "8.8.8.8/24", "127.0.0.1/8", "192.168.1.1/32", "fe80::1/64"] { assert!(e(no).is_none(), "{no}"); }
        assert_eq!(net("fe80::1%wlan0/64"), Some(("fe80::1".parse().unwrap(), 64)));
        assert!(net("1.2.3.4/33").is_none() && net("x/8").is_none() && net("1.2.3.4").is_none());
    }
}
