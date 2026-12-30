//! What each program on this laptop used, per network. Choosing the phone's hotspot shows who used the phone's data.
use serde_json::{Value, json};
use std::collections::BTreeMap;
use windows::{Foundation::DateTime, Networking::Connectivity::{NetworkInformation, NetworkUsageStates, TriStates}, core::Result};

fn at(days_ago: u64) -> DateTime {
    let unix = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    DateTime { UniversalTime: ((unix.saturating_sub(days_ago * 86_400) + 11_644_473_600) * 10_000_000) as i64 }
}

pub fn networks() -> Result<Vec<String>> {
    let current = NetworkInformation::GetInternetConnectionProfile().and_then(|p| p.ProfileName()).map(|n| n.to_string()).unwrap_or_default();
    let mut v: Vec<String> = NetworkInformation::GetConnectionProfiles()?.into_iter().filter_map(|p| p.ProfileName().ok()).map(|n| n.to_string()).filter(|n| !n.is_empty()).collect();
    v.sort_by_key(|n| (*n != current, n.to_lowercase()));
    v.dedup();
    Ok(v)
}

fn program(id: &str) -> String {
    let last = id.trim_end_matches('\\').rsplit('\\').next().unwrap_or("");
    if last.is_empty() { "Unknown".into() } else { last.split('!').next().unwrap_or(last).split('_').next().unwrap_or(last).to_string() }
}

pub fn by_program(network: &str, days: u64) -> Result<Vec<Value>> {
    let mut sum: BTreeMap<String, (u64, u64)> = BTreeMap::new();
    for p in NetworkInformation::GetConnectionProfiles()? {
        if p.ProfileName()?.to_string() != network {
            continue;
        }
        let any = NetworkUsageStates { Roaming: TriStates::DoNotCare, Shared: TriStates::DoNotCare };
        for u in p.GetAttributedNetworkUsageAsync(at(days), at(0), any)?.join()? {
            let e = sum.entry(program(&u.AttributionId()?.to_string())).or_default();
            e.0 += u.BytesReceived()?;
            e.1 += u.BytesSent()?;
        }
        break;
    }
    let mut v: Vec<_> = sum.into_iter().filter(|(_, (r, s))| r + s > 0).collect();
    v.sort_by_key(|(_, (r, s))| std::cmp::Reverse(r + s));
    Ok(v.into_iter().map(|(n, (r, s))| json!({"app": n, "down": r, "up": s})).collect())
}

#[cfg(test)]
mod tests {
    #[test]
    fn program_names() {
        assert_eq!(super::program(r"\Device\HarddiskVolume3\Apps\msedge.exe"), "msedge.exe");
        assert_eq!(super::program(""), "Unknown");
    }
}
