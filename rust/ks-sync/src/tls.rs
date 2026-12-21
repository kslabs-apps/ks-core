//! TLS 1.3 between two devices that know each other by raw Ed25519 keys (RFC 7250):
//! no X.509 certificate, hostname, date, or CA, so no clock dependency.
//! Both sides always present a raw Ed25519 key and prove possession of its private half.
//!
//! Ported from Karya Code's reviewed `crates/ks-code-connected/src/tls.rs`.
#![forbid(unsafe_code)]

use std::fmt;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Shutdown, TcpStream};
use std::sync::Arc;
use std::time::{Duration, Instant};

use ring::rand::{SecureRandom, SystemRandom};
use ring::signature::{Ed25519KeyPair, KeyPair};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::client::{AlwaysResolvesClientRawPublicKeys, Resumption};
use rustls::crypto::{CryptoProvider, WebPkiSupportedAlgorithms, verify_tls13_signature_with_raw_key};
use rustls::pki_types::{
    CertificateDer, PrivatePkcs8KeyDer, ServerName, SubjectPublicKeyInfoDer, UnixTime,
};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::server::{AlwaysResolvesServerRawPublicKeys, NoServerSessionStorage};
use rustls::sign::CertifiedKey;
use rustls::{
    AlertDescription, CertificateError, ClientConfig, ClientConnection, Connection,
    DigitallySignedStruct, DistinguishedName, Error, ServerConfig, ServerConnection,
    SignatureScheme,
};
use zeroize::Zeroizing;

use crate::frame::{Joiner, frames};
use crate::types::Bytes32;

/// RFC 8410 prefix before the 32 raw bytes of an Ed25519 public key in `SubjectPublicKeyInfo`.
const BEFORE_KEY: [u8; 12] = [
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
];
/// ALPN protocol identifiers for `ks-sync`. Any other ALPN is rejected.
const FOR_LINK: &[u8] = b"ks-sync-link";
const FOR_PAIRING: &[u8] = b"ks-sync-pair";
/// Maximum bytes accepted from an unauthenticated peer during handshake.
const UNKNOWN_BYTES: usize = 64 << 10;
/// Maximum message size during pairing (before both sides are mutually authenticated).
pub const SMALL: usize = 4 << 10;
/// Domain-separated RFC 8446 §7.5 exporter label binding J-PAKE proofs to the TLS session.
const EXPORTER_LABEL: &[u8] = b"EXPORTER-ks-sync-pairing-1";

static ED25519: WebPkiSupportedAlgorithms = WebPkiSupportedAlgorithms {
    all: &[webpki::ring::ED25519],
    mapping: &[(SignatureScheme::ED25519, &[webpki::ring::ED25519])],
};

/// Cryptographically secure random bytes from the OS.
pub fn random<const N: usize>() -> Zeroizing<[u8; N]> {
    let mut bytes = Zeroizing::new([0; N]);
    SystemRandom::new()
        .fill(&mut *bytes)
        .expect("the system gives random numbers");
    bytes
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Purpose {
    Link,
    Pairing,
}

/// Decides whether a presented Ed25519 public key is allowed to complete the handshake.
pub type Door = Arc<dyn Fn(&Bytes32) -> bool + Send + Sync>;

/// This device's Ed25519 identity key.
pub struct Own {
    pub key: Bytes32,
    certified: Arc<CertifiedKey>,
    provider: Arc<CryptoProvider>,
}

impl Own {
    /// Generates a new Ed25519 PKCS#8 private key (DER bytes).
    pub fn generate_pkcs8() -> Zeroizing<Vec<u8>> {
        let pkcs8 = Ed25519KeyPair::generate_pkcs8(&SystemRandom::new())
            .expect("the system gives random numbers");
        Zeroizing::new(pkcs8.as_ref().to_vec())
    }

    /// Loads and validates an Ed25519 PKCS#8 private key (verifying public/private consistency).
    pub fn from_pkcs8(pkcs8: &[u8]) -> Option<Own> {
        let key = Bytes32(
            Ed25519KeyPair::from_pkcs8(pkcs8)
                .ok()?
                .public_key()
                .as_ref()
                .try_into()
                .ok()?,
        );
        let signs =
            rustls::crypto::ring::sign::any_eddsa_type(&PrivatePkcs8KeyDer::from(pkcs8)).ok()?;
        let shown = CertificateDer::from([&BEFORE_KEY[..], &key.0].concat());
        let provider = CryptoProvider {
            signature_verification_algorithms: ED25519,
            ..rustls::crypto::ring::default_provider()
        };
        Some(Own {
            key,
            certified: Arc::new(CertifiedKey::new(vec![shown], signs)),
            provider: Arc::new(provider),
        })
    }

    /// Server configuration for listening sockets. `door` checks every peer key.
    pub fn listening(&self, door: Door) -> Arc<ServerConfig> {
        let mut config = ServerConfig::builder_with_provider(self.provider.clone())
            .with_protocol_versions(&[&rustls::version::TLS13])
            .expect("ring has TLS 1.3")
            .with_client_cert_verifier(Arc::new(Keys(door)))
            .with_cert_resolver(Arc::new(AlwaysResolvesServerRawPublicKeys::new(
                self.certified.clone(),
            )));
        config.alpn_protocols = vec![FOR_LINK.into(), FOR_PAIRING.into()];
        config.session_storage = Arc::new(NoServerSessionStorage {});
        config.send_tls13_tickets = 0;
        config.max_early_data_size = 0;
        Arc::new(config)
    }

    /// Client configuration for outgoing sockets. `door` pins the expected peer key.
    fn connecting(&self, purpose: Purpose, door: Door) -> Arc<ClientConfig> {
        let mut config = ClientConfig::builder_with_provider(self.provider.clone())
            .with_protocol_versions(&[&rustls::version::TLS13])
            .expect("ring has TLS 1.3")
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(Keys(door)))
            .with_client_cert_resolver(Arc::new(AlwaysResolvesClientRawPublicKeys::new(
                self.certified.clone(),
            )));
        config.alpn_protocols = vec![
            if purpose == Purpose::Link {
                FOR_LINK
            } else {
                FOR_PAIRING
            }
            .into(),
        ];
        config.resumption = Resumption::disabled();
        config.enable_early_data = false;
        config.enable_sni = false;
        Arc::new(config)
    }
}

struct Keys(Door);

impl fmt::Debug for Keys {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Keys")
    }
}

impl Keys {
    fn look(&self, shown: &CertificateDer<'_>, more: &[CertificateDer<'_>]) -> Result<(), Error> {
        let key = key_of(shown)
            .filter(|_| more.is_empty())
            .ok_or(Error::InvalidCertificate(CertificateError::BadEncoding))?;
        if (self.0)(&key) {
            Ok(())
        } else {
            Err(Error::InvalidCertificate(
                CertificateError::ApplicationVerificationFailure,
            ))
        }
    }
}

/// Only Ed25519 in its single canonical RFC 8410 SPKI encoding.
fn key_of(shown: &CertificateDer<'_>) -> Option<Bytes32> {
    shown.strip_prefix(&BEFORE_KEY)?.try_into().ok().map(Bytes32)
}

fn signed(
    message: &[u8],
    shown: &CertificateDer<'_>,
    signature: &DigitallySignedStruct,
) -> Result<HandshakeSignatureValid, Error> {
    verify_tls13_signature_with_raw_key(
        message,
        &SubjectPublicKeyInfoDer::from(shown.as_ref()),
        signature,
        &ED25519,
    )
}

fn no_tls12() -> Result<HandshakeSignatureValid, Error> {
    Err(Error::General("only TLS 1.3".into()))
}

impl ServerCertVerifier for Keys {
    fn verify_server_cert(
        &self,
        shown: &CertificateDer<'_>,
        more: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        self.look(shown, more)
            .map(|()| ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        no_tls12()
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        shown: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        signed(message, shown, signature)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        ED25519.supported_schemes()
    }

    fn requires_raw_public_keys(&self) -> bool {
        true
    }
}

impl ClientCertVerifier for Keys {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }

    fn verify_client_cert(
        &self,
        shown: &CertificateDer<'_>,
        more: &[CertificateDer<'_>],
        _: UnixTime,
    ) -> Result<ClientCertVerified, Error> {
        self.look(shown, more)
            .map(|()| ClientCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        no_tls12()
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        shown: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        signed(message, shown, signature)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        ED25519.supported_schemes()
    }

    fn requires_raw_public_keys(&self) -> bool {
        true
    }
}

/// Checks whether an IP address belongs to a private, loopback, or link-local network.
pub fn is_private(address: IpAddr) -> bool {
    match address.to_canonical() {
        IpAddr::V4(a) => a.is_private() || a.is_link_local() || a.is_loopback(),
        IpAddr::V6(a) => a.is_loopback() || a.is_unique_local() || a.is_unicast_link_local(),
    }
}

/// Stream wrapper bounding total elapsed time and bytes read before authentication.
struct Timed {
    stream: TcpStream,
    until: Instant,
    left: usize,
}

impl Timed {
    fn rest(&self) -> io::Result<Option<Duration>> {
        match self.until.checked_duration_since(Instant::now()) {
            Some(rest) if !rest.is_zero() => Ok(Some(rest)),
            _ => Err(io::ErrorKind::TimedOut.into()),
        }
    }
}

impl Read for Timed {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.stream.set_read_timeout(self.rest()?)?;
        if self.left == 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "too much before authentication",
            ));
        }
        let most = buffer.len().min(self.left);
        let n = self.stream.read(&mut buffer[..most])?;
        self.left -= n;
        Ok(n)
    }
}

impl Write for Timed {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.stream.set_write_timeout(self.rest()?)?;
        self.stream.write(bytes)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.stream.flush()
    }
}

/// An authenticated (or pairing-in-progress) TLS 1.3 session carrying framed messages.
pub struct Session {
    connection: Connection,
    socket: Timed,
    joiner: Joiner,
    pub other: Bytes32,
    pub purpose: Purpose,
}

impl Session {
    pub fn accept(
        stream: TcpStream,
        config: Arc<ServerConfig>,
        time: Duration,
    ) -> io::Result<Session> {
        let connection = ServerConnection::new(config).map_err(io::Error::other)?;
        Session::begin(stream, connection.into(), time)
    }

    pub fn connect(
        stream: TcpStream,
        own: &Own,
        purpose: Purpose,
        door: Door,
        time: Duration,
    ) -> io::Result<Session> {
        // Never transmitted or checked (SNI disabled); rustls requires a placeholder name.
        let name = ServerName::try_from("ks-sync").expect("valid placeholder name");
        let connection =
            ClientConnection::new(own.connecting(purpose, door), name).map_err(io::Error::other)?;
        Session::begin(stream, connection.into(), time)
    }

    fn begin(stream: TcpStream, mut connection: Connection, time: Duration) -> io::Result<Session> {
        stream.set_nodelay(true)?;
        let mut socket = Timed {
            stream,
            until: Instant::now() + time,
            left: UNKNOWN_BYTES,
        };
        while connection.is_handshaking() {
            let done = connection.complete_io(&mut socket);
            if let Err(e) = done {
                leave(&socket.stream);
                return Err(e);
            }
            if done? == (0, 0) {
                return Err(io::ErrorKind::UnexpectedEof.into());
            }
        }
        let strange = || io::Error::new(io::ErrorKind::InvalidData, "no key or no purpose");
        let other = connection
            .peer_certificates()
            .and_then(|c| key_of(c.first()?))
            .ok_or_else(strange)?;
        let purpose = match connection.alpn_protocol() {
            Some(FOR_LINK) => Purpose::Link,
            Some(FOR_PAIRING) => Purpose::Pairing,
            _ => return Err(strange()),
        };
        Ok(Session {
            connection,
            socket,
            joiner: Joiner::default(),
            other,
            purpose,
        })
    }

    /// 32 bytes exported from TLS 1.3 (RFC 8446 §7.5) known only to the two ends of this session.
    pub fn binding(&self) -> io::Result<[u8; 32]> {
        self.connection
            .export_keying_material([0; 32], EXPORTER_LABEL, None)
            .map_err(io::Error::other)
    }

    /// Resets the per-step deadline from now.
    pub fn extend(&mut self, time: Duration) {
        self.socket.until = Instant::now() + time;
    }

    /// Lifts the pre-authentication byte cap after both sides are mutually pinned.
    pub fn unlock_link_budget(&mut self) {
        self.socket.left = usize::MAX;
    }

    /// Sends one framed binary payload over TLS, flushing in chunks so rustls keeps memory bounded.
    pub fn send_bytes(&mut self, payload: &[u8]) -> io::Result<()> {
        for frame in frames(payload) {
            let frame = Zeroizing::new(frame);
            let mut rest = &frame[..];
            while !rest.is_empty() {
                let n = self.connection.writer().write(rest)?;
                if n == 0 {
                    return Err(io::ErrorKind::WriteZero.into());
                }
                rest = &rest[n..];
                while self.connection.wants_write() {
                    self.connection.write_tls(&mut self.socket)?;
                }
            }
        }
        while self.connection.wants_write() {
            self.connection.write_tls(&mut self.socket)?;
        }
        Ok(())
    }

    /// Receives one framed binary payload up to `limit` bytes.
    pub fn receive_bytes(&mut self, limit: usize) -> io::Result<Zeroizing<Vec<u8>>> {
        loop {
            let message = self
                .joiner
                .next(limit)
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
            if let Some(message) = message {
                return Ok(Zeroizing::new(message));
            }
            let mut bytes = Zeroizing::new([0; SMALL]);
            match self.connection.reader().read(&mut *bytes) {
                Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
                Ok(n) => self.joiner.add(&bytes[..n]),
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                    if self.connection.read_tls(&mut self.socket)? == 0 {
                        return Err(io::ErrorKind::UnexpectedEof.into());
                    }
                    self.connection
                        .process_new_packets()
                        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
                }
                Err(e) => return Err(e),
            }
        }
    }

    /// Reads an already-arrived framed message without blocking, or `None` if none is ready.
    pub fn receive_bytes_now(&mut self, limit: usize) -> io::Result<Option<Zeroizing<Vec<u8>>>> {
        self.socket.stream.set_nonblocking(true)?;
        let come = self.receive_bytes(limit);
        let _ = self.socket.stream.set_nonblocking(false);
        match come {
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => Ok(None),
            come => come.map(Some),
        }
    }

    /// Gracefully closes the TLS session so the peer still reads the last message.
    pub fn close(mut self) {
        self.connection.send_close_notify();
        let _ = self.connection.write_tls(&mut self.socket);
        leave(&self.socket.stream);
    }
}

fn leave(stream: &TcpStream) {
    let _ = stream.shutdown(Shutdown::Write);
    let mut socket = Timed {
        stream: match stream.try_clone() {
            Ok(s) => s,
            Err(_) => return,
        },
        until: Instant::now() + Duration::from_secs(1),
        left: UNKNOWN_BYTES,
    };
    let mut bytes = [0; 4096];
    while matches!(socket.read(&mut bytes), Ok(1..)) {}
}

/// TLS key verification errors mapped to `ks-sync` semantics.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyTrouble {
    /// The peer presented a different key than pinned.
    Other,
    /// The peer rejected our key.
    NotTaken,
}

pub fn key_trouble(error: &io::Error) -> Option<KeyTrouble> {
    match error.get_ref()?.downcast_ref::<Error>()? {
        Error::InvalidCertificate(_) => Some(KeyTrouble::Other),
        Error::AlertReceived(AlertDescription::AccessDenied) => Some(KeyTrouble::NotTaken),
        _ => None,
    }
}

#[cfg(test)]
#[path = "tls_test.rs"]
mod tests;
