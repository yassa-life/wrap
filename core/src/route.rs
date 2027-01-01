//! Decides whether sending over the current path would spend mobile data.
use std::net::IpAddr;

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Path {
    Local,
    Internet,
    Relay,
}

pub fn classify(ip: Option<IpAddr>) -> Path {
    match ip {
        None => Path::Relay,
        Some(IpAddr::V4(a)) if a.is_private() || a.is_link_local() || a.is_loopback() => Path::Local,
        Some(IpAddr::V6(a)) if a.is_loopback() || a.is_unique_local() || a.is_unicast_link_local() => Path::Local,
        Some(_) => Path::Internet,
    }
}

/// A local path is free even on a metered phone: that is the hotspot / cable case.
pub fn costs_data(path: Path, metered: bool) -> bool {
    metered && path != Path::Local
}

/// Over a USB cable or a phone's own hotspot the phone gets a new address, but it is always the gateway, on the port it already uses.
pub fn at_gateways(known: &str, gateways: &[std::net::Ipv4Addr]) -> String {
    let mut ports: Vec<u16> = known.split(',').filter_map(|a| a.parse::<std::net::SocketAddrV4>().ok()).map(|a| a.port()).collect();
    ports.sort(); ports.dedup();
    gateways.iter().flat_map(|g| ports.iter().map(move |p| format!("{g}:{p}"))).collect::<Vec<_>>().join(",")
}

/// Leaves out what is only reachable over the internet.
pub fn only_local(addrs: &str) -> String {
    addrs.split(',').filter(|a| a.parse::<std::net::SocketAddr>().is_ok_and(|a| classify(Some(a.ip())) == Path::Local)).collect::<Vec<_>>().join(",")
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_non_local_metered_paths_cost_data() {
        let p = |s: &str| classify(Some(s.parse().unwrap()));
        assert_eq!(p("192.168.137.94"), Path::Local);
        assert_eq!(p("172.28.10.67"), Path::Local);
        assert_eq!(p("fe80::1"), Path::Local);
        assert_eq!(p("100.64.0.1"), Path::Internet); // carrier NAT is still mobile data
        assert_eq!(p("8.8.8.8"), Path::Internet);
        assert!(!costs_data(Path::Local, true));
        assert!(costs_data(Path::Relay, true));
        assert!(costs_data(Path::Internet, true));
        assert!(!costs_data(Path::Relay, false));
    }
    #[test]
    fn a_phone_that_shares_its_connection_is_the_gateway() {
        let known = "172.28.10.67:60771,https://relay.example/,[fe80::1]:9,10.0.0.5:60771";
        assert_eq!(at_gateways(known, &["10.1.2.3".parse().unwrap()]), "10.1.2.3:60771");
        assert_eq!(at_gateways(known, &[]), "");
        assert_eq!(at_gateways("", &["10.1.2.3".parse().unwrap()]), "");
    }
}
