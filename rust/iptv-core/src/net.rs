use crate::lang::t;
use std::time::Duration;

use ureq::Agent;
use url::Url;

use crate::m3u;
use crate::sanitize::{redact_url, validate_logo_url};
use crate::{CoreError, Playlist};

#[derive(Debug, Clone, Copy)]
pub struct FetchLimits {
    pub max_bytes: u64,
    pub max_redirects: u8,
    pub connect_timeout: Duration,
    pub total_timeout: Duration,
    pub idle_timeout: Option<Duration>,

    pub block_local: bool,

    pub user_agent: Option<&'static str>,
}

impl Default for FetchLimits {
    fn default() -> Self {
        Self {
            max_bytes: 1024 * 1024 * 1024,
            max_redirects: 5,
            connect_timeout: Duration::from_secs(15),

            total_timeout: Duration::from_secs(600),
            idle_timeout: None,
            block_local: false,
            user_agent: None,
        }
    }
}

pub const ALT_USER_AGENT: &str = "okhttp/4.12.0";

const USER_AGENT: &str = concat!("IPTVPlayer/", env!("CARGO_PKG_VERSION"));

pub fn parse_playlist_url(raw: &str) -> Result<Url, CoreError> {
    let checked = validate_logo_url(raw).ok_or(CoreError::InvalidUrl)?;
    Url::parse(&checked).map_err(|_| CoreError::InvalidUrl)
}

pub fn fetch(raw_url: &str, limits: &FetchLimits) -> Result<Vec<u8>, CoreError> {
    fetch_with(&make_agent(limits), raw_url, limits)
}

pub fn make_agent(limits: &FetchLimits) -> Agent {
    agent_with_resolver(limits, ureq::unversioned::resolver::DefaultResolver::default())
}

pub(crate) fn agent_with_resolver(limits: &FetchLimits, resolver: impl ureq::unversioned::resolver::Resolver) -> Agent {
    let config = Agent::config_builder()
        .max_redirects(0)
        .proxy(None)
        .http_status_as_error(false)
        .timeout_connect(Some(limits.connect_timeout))
        .timeout_global(Some(limits.total_timeout))
        .timeout_per_read(limits.idle_timeout)
        .user_agent(limits.user_agent.unwrap_or(USER_AGENT))
        .build();
    let connector = ureq::unversioned::transport::DefaultConnector::default();
    if limits.block_local {
        Agent::with_parts(config, connector, NoLocalResolver(resolver))
    } else {
        Agent::with_parts(config, connector, resolver)
    }
}

#[derive(Debug)]
struct LocalAddressBlocked;

impl std::fmt::Display for LocalAddressBlocked {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("local address blocked")
    }
}

impl std::error::Error for LocalAddressBlocked {}

#[derive(Debug)]
struct NoLocalResolver<R>(R);

impl<R: ureq::unversioned::resolver::Resolver> ureq::unversioned::resolver::Resolver for NoLocalResolver<R> {
    fn resolve(
        &self,
        uri: &ureq::http::Uri,
        config: &ureq::config::Config,
        timeout: ureq::unversioned::transport::NextTimeout,
    ) -> Result<ureq::unversioned::resolver::ResolvedSocketAddrs, ureq::Error> {
        let addrs = self.0.resolve(uri, config, timeout)?;
        if addrs.iter().any(|a| is_local_ip(a.ip())) {
            return Err(ureq::Error::Other(Box::new(LocalAddressBlocked)));
        }
        Ok(addrs)
    }
}

fn is_blocked_error(e: &ureq::Error) -> bool {
    matches!(e, ureq::Error::Other(inner) if inner.is::<LocalAddressBlocked>())
}

pub fn fetch_with(agent: &Agent, raw_url: &str, limits: &FetchLimits) -> Result<Vec<u8>, CoreError> {
    let (mut reader, url) = open(agent, raw_url, limits)?;
    let mut data = Vec::new();
    std::io::Read::read_to_end(&mut reader, &mut data).map_err(|e| io_error(e, &url, limits))?;
    Ok(data)
}

pub fn load_playlist_with(
    agent: &Agent,
    raw_url: &str,
    limits: &FetchLimits,
    parse_limits: &m3u::Limits,
) -> Result<Playlist, CoreError> {
    let (reader, url) = open(agent, raw_url, limits)?;
    m3u::parse_reader(std::io::BufReader::with_capacity(64 * 1024, reader), parse_limits).map_err(|e| match e {
        m3u::StreamError::Parse(p) => p.into(),
        m3u::StreamError::Io(io) => io_error(io, &url, limits),
    })
}

fn too_large(limits: &FetchLimits) -> CoreError {
    CoreError::TooLarge { limit_mb: limits.max_bytes.div_ceil(1024 * 1024) }
}

pub(crate) fn io_error(e: std::io::Error, url: &Url, limits: &FetchLimits) -> CoreError {
    match ureq::Error::from(e) {
        ureq::Error::BodyExceedsLimit(_) => too_large(limits),
        other => net_error(&other, url),
    }
}

pub(crate) fn open(agent: &Agent, raw_url: &str, limits: &FetchLimits) -> Result<(ureq::BodyReader<'static>, Url), CoreError> {
    open_with(agent, raw_url, limits, &[])
}

pub(crate) fn open_with(
    agent: &Agent,
    raw_url: &str,
    limits: &FetchLimits,
    headers: &[(&str, &str)],
) -> Result<(ureq::BodyReader<'static>, Url), CoreError> {
    let mut url = parse_playlist_url(raw_url)?;
    for _ in 0..=limits.max_redirects {
        if limits.block_local && is_local_target(&url) {
            return Err(CoreError::BlockedHost);
        }
        let resp = headers
            .iter()
            .fold(agent.get(url.as_str()), |r, (name, value)| r.header(*name, *value))
            .call()
            .map_err(|e| if is_blocked_error(&e) { CoreError::BlockedHost } else { net_error(&e, &url) })?;
        let status = resp.status().as_u16();
        if (300..400).contains(&status) {
            let location = resp
                .headers()
                .get("location")
                .and_then(|v| v.to_str().ok())
                .ok_or(CoreError::Http { status })?;
            url = redirect_target(&url, location)?;
            continue;
        }
        if !(200..300).contains(&status) {
            return Err(CoreError::Http { status });
        }
        if let Some(len) = resp
            .headers()
            .get("content-length")
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.parse::<u64>().ok())
        {
            if len > limits.max_bytes {
                return Err(too_large(limits));
            }
        }
        let reader = resp.into_body().into_with_config().limit(limits.max_bytes).reader();
        return Ok((reader, url));
    }
    Err(CoreError::TooManyRedirects)
}

pub fn is_local_target(url: &Url) -> bool {
    use std::net::IpAddr;
    match url.host() {
        Some(url::Host::Domain(d)) => {
            let d = d.trim_end_matches('.').to_ascii_lowercase();
            d == "localhost" || d.ends_with(".localhost")
        }
        Some(url::Host::Ipv4(ip)) => is_local_ip(IpAddr::V4(ip)),
        Some(url::Host::Ipv6(ip)) => is_local_ip(IpAddr::V6(ip)),
        None => true,
    }
}

pub fn is_local_ip(ip: std::net::IpAddr) -> bool {
    use std::net::IpAddr;
    match ip {
        IpAddr::V4(v4) => {
            v4.is_loopback() || v4.is_link_local() || v4.octets()[0] == 0 || v4.is_multicast() || v4.is_broadcast()
        }
        IpAddr::V6(v6) => {
            if v6.is_loopback() || v6.is_unspecified() || v6.is_multicast() || (v6.segments()[0] & 0xffc0) == 0xfe80 {
                return true;
            }
            match v6.to_ipv4() {
                Some(v4) => is_local_ip(IpAddr::V4(v4)),
                None => false,
            }
        }
    }
}

fn is_tls_error(io: &std::io::Error) -> bool {
    io.get_ref().is_some_and(|inner| inner.downcast_ref::<rustls::Error>().is_some())
}

pub fn redirect_target(current: &Url, location: &str) -> Result<Url, CoreError> {
    let next = current.join(location).map_err(|_| CoreError::InvalidUrl)?;
    let ok_scheme = next.scheme() == "http" || next.scheme() == "https";
    let downgrade = current.scheme() == "https" && next.scheme() == "http";
    if !ok_scheme || downgrade {
        return Err(CoreError::InsecureRedirect);
    }
    Ok(next)
}

fn net_error(e: &ureq::Error, url: &Url) -> CoreError {
    let kind = match e {
        ureq::Error::Timeout(_) => t("Zeitüberschreitung", "Timed out"),
        ureq::Error::HostNotFound => t("Server nicht gefunden", "Server not found"),
        ureq::Error::ConnectionFailed => t("Verbindung fehlgeschlagen", "Connection failed"),
        ureq::Error::Tls(_) | ureq::Error::Rustls(_) => t("TLS-Fehler (Zertifikat ungültig?)", "TLS error (invalid certificate?)"),
        ureq::Error::Io(io) if is_tls_error(io) => t("TLS-Fehler (Zertifikat ungültig?)", "TLS error (invalid certificate?)"),
        ureq::Error::Io(_) => t("Verbindungsfehler", "Connection error"),
        _ => t("Netzwerkfehler", "Network error"),
    };
    CoreError::Network { message: format!("{kind}: {}", redact_url(url.as_str())) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redirect_rules() {
        let https = Url::parse("https://a.example/x").unwrap();
        let http = Url::parse("http://a.example/x").unwrap();
        assert_eq!(redirect_target(&https, "http://b.example/"), Err(CoreError::InsecureRedirect));
        assert_eq!(redirect_target(&https, "file:///etc/passwd"), Err(CoreError::InsecureRedirect));
        assert_eq!(redirect_target(&http, "content://x"), Err(CoreError::InsecureRedirect));
        assert_eq!(redirect_target(&https, "/neu").unwrap().as_str(), "https://a.example/neu");
        assert_eq!(redirect_target(&http, "https://b.example/").unwrap().as_str(), "https://b.example/");
        assert_eq!(redirect_target(&https, "//c.example/p").unwrap().as_str(), "https://c.example/p");
    }

    #[test]
    fn local_targets() {
        for u in ["http://127.0.0.1/x", "http://localhost/x", "http://LOCALHOST./x", "http://169.254.169.254/latest",
                  "http://[::1]/x", "http://[::ffff:127.0.0.1]/x", "http://0.0.0.0/x", "http://2130706433/x", "http://0x7f.1/x"] {
            assert!(is_local_target(&Url::parse(u).unwrap()), "{u}");
        }
        for u in ["http://192.168.1.10/logo.png", "https://cdn.example/x.png", "http://10.0.0.5/x"] {
            assert!(!is_local_target(&Url::parse(u).unwrap()), "{u}");
        }
        for u in ["http://[::7f00:1]/x", "http://[::a9fe:a9fe]/x", "http://0.1.2.3/x", "http://[::ffff:169.254.169.254]/x"] {
            assert!(is_local_target(&Url::parse(u).unwrap()), "{u}");
        }
        assert!(!is_local_ip("::808:808".parse().unwrap()));
        assert!(!is_local_ip("2001:4860::8888".parse().unwrap()));
    }

    #[derive(Debug)]
    struct FixedResolver(std::net::SocketAddr);

    impl ureq::unversioned::resolver::Resolver for FixedResolver {
        fn resolve(
            &self,
            _uri: &ureq::http::Uri,
            _config: &ureq::config::Config,
            _timeout: ureq::unversioned::transport::NextTimeout,
        ) -> Result<ureq::unversioned::resolver::ResolvedSocketAddrs, ureq::Error> {
            let mut v = self.empty();
            v.push(self.0);
            Ok(v)
        }
    }

    fn one_shot_server() -> (std::net::SocketAddr, std::sync::Arc<std::sync::atomic::AtomicBool>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let hit = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let flag = hit.clone();
        std::thread::spawn(move || {
            if let Ok((mut s, _)) = listener.accept() {
                flag.store(true, std::sync::atomic::Ordering::SeqCst);
                let mut buf = [0u8; 1024];
                let _ = s.read(&mut buf);
                let _ = s.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok");
            }
        });
        (addr, hit)
    }

    #[test]
    fn hostname_resolving_to_device_is_blocked_before_connect() {
        let (addr, hit) = one_shot_server();
        let blocked = FetchLimits { block_local: true, connect_timeout: Duration::from_secs(2), total_timeout: Duration::from_secs(5), ..FetchLimits::default() };
        let agent = agent_with_resolver(&blocked, FixedResolver(addr));
        let url = format!("http://logo.evil.example:{}/x.png", addr.port());
        assert_eq!(open(&agent, &url, &blocked).err(), Some(CoreError::BlockedHost));
        std::thread::sleep(Duration::from_millis(200));
        assert!(!hit.load(std::sync::atomic::Ordering::SeqCst));

        let open_limits = FetchLimits { block_local: false, ..blocked };
        let agent = agent_with_resolver(&open_limits, FixedResolver(addr));
        let body = fetch_with(&agent, &url, &open_limits).unwrap();
        assert_eq!(body, b"ok");
    }
}
