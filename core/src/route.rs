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
}
