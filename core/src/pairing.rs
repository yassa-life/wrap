//! Pairing: the laptop shows a one-time ticket (QR), the phone redeems it, a person confirms the code.
use std::time::{Duration, Instant};

pub const VALID: Duration = Duration::from_secs(180);

#[derive(Debug, Clone, PartialEq)]
pub struct Ticket {
    pub id: String,
    pub token: String,
    pub addrs: String,
}

impl Ticket {
    pub fn to_uri(&self) -> String {
        format!("wrap://pair/{}/{}/{}", self.id, self.token, self.addrs.replace('/', "|"))
    }
    pub fn parse(uri: &str) -> Result<Ticket, String> {
        let bad = || "this is not a Wrap pairing code".to_string();
        let p: Vec<&str> = uri.trim().strip_prefix("wrap://pair/").ok_or_else(bad)?.splitn(3, '/').collect();
        let [id, token, addrs] = p[..] else { return Err(bad()) };
        if id.parse::<iroh::EndpointId>().is_err() || token.len() != 32 || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(bad());
        }
        Ok(Ticket { id: id.into(), token: token.into(), addrs: addrs.replace('|', "/") })
    }
}

/// Six digits both screens show. Bound to both device keys and the one-time token.
pub fn code(host: &str, guest: &str, token: &str) -> String {
    let h = blake3::hash(format!("wrap-pair\n{host}\n{guest}\n{token}").as_bytes());
    let n = u32::from_le_bytes(h.as_bytes()[..4].try_into().unwrap());
    format!("{:06}", n % 1_000_000)
}

pub struct Offer {
    token: blake3::Hash,
    made: Instant,
}

impl Offer {
    pub fn new(token: &str) -> Self {
        Offer { token: blake3::hash(token.as_bytes()), made: Instant::now() }
    }
    /// blake3::Hash compares in constant time.
    pub fn matches(&self, token: &str) -> bool {
        self.made.elapsed() < VALID && self.token == blake3::hash(token.as_bytes())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ticket_round_trip_and_token_check() {
        let id = iroh::SecretKey::generate().public().to_string();
        let token = crate::random_hex(16);
        let t = Ticket { id: id.clone(), token: token.clone(), addrs: "1.2.3.4:5,https://relay.example/".into() };
        assert_eq!(Ticket::parse(&t.to_uri()).unwrap(), t);
        assert!(Ticket::parse("https://evil.example").is_err());
        assert!(Ticket::parse(&format!("wrap://pair/{id}/short/")).is_err());
        assert!(Offer::new(&token).matches(&token));
        assert!(!Offer::new(&token).matches(&crate::random_hex(16)));
        assert_eq!(code("a", "b", "c").len(), 6);
        assert_ne!(code("a", "b", "c"), code("a", "b", "d"));
    }
}
