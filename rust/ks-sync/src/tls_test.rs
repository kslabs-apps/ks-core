use std::net::TcpListener;
use std::sync::Mutex;
use std::thread;

use super::*;

const TIME: Duration = Duration::from_secs(5);

fn own() -> Own {
    Own::from_pkcs8(&Own::generate_pkcs8()).unwrap()
}

fn sockets() -> (TcpStream, TcpStream) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let out = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
    (listener.accept().unwrap().0, out)
}

fn only(key: Bytes32) -> Door {
    Arc::new(move |k| *k == key)
}

fn meet(
    listens: &Own,
    in_door: Door,
    connects: &Own,
    out_door: Door,
) -> (io::Result<Session>, io::Result<Session>) {
    let (inside, outside) = sockets();
    let config = listens.listening(in_door);
    thread::scope(|s| {
        let one = s.spawn(|| Session::accept(inside, config, TIME));
        let two = Session::connect(outside, connects, Purpose::Link, out_door, TIME);
        (one.join().unwrap(), two)
    })
}

#[test]
fn two_that_know_each_other_meet_and_share_a_binding() {
    let (a, b) = (own(), own());
    let (one, two) = meet(&a, only(b.key), &b, only(a.key));
    let (mut one, mut two) = (one.unwrap(), two.unwrap());
    assert_eq!((one.other, two.other, one.purpose), (b.key, a.key, Purpose::Link));
    assert_eq!(one.binding().unwrap(), two.binding().unwrap());
    let (other, _) = meet(&a, only(b.key), &b, only(a.key));
    assert_ne!(one.binding().unwrap(), other.unwrap().binding().unwrap());
    one.send_bytes("नमस्ते".as_bytes()).unwrap();
    assert_eq!(&*two.receive_bytes(SMALL).unwrap(), "नमस्ते".as_bytes());
    assert!(matches!(
        one.connection.protocol_version(),
        Some(rustls::ProtocolVersion::TLSv1_3)
    ));
}

#[test]
fn another_key_on_the_listening_side_is_refused() {
    let (a, b, c) = (own(), own(), own());
    let (one, two) = meet(&a, only(b.key), &b, only(c.key));
    assert_eq!(key_trouble(&two.err().unwrap()), Some(KeyTrouble::Other));
    assert!(one.is_err());
}

#[test]
fn a_key_that_is_not_known_is_refused_and_told_so() {
    let (a, b, c) = (own(), own(), own());
    let (one, two) = meet(&a, only(c.key), &b, only(a.key));
    assert!(one.is_err());
    let mut two = two.unwrap();
    let _ = two.send_bytes(b"hello");
    assert_eq!(
        key_trouble(&two.receive_bytes(SMALL).unwrap_err()),
        Some(KeyTrouble::NotTaken)
    );
}

fn taken(change: impl FnOnce(&Own) -> ClientConfig) -> bool {
    let (a, b) = (own(), own());
    let (inside, outside) = sockets();
    let config = a.listening(Arc::new(|_| true));
    let client = change(&b);
    thread::scope(|s| {
        let one = s.spawn(|| Session::accept(inside, config, TIME));
        let mut socket = Timed {
            stream: outside,
            until: Instant::now() + TIME,
            left: UNKNOWN_BYTES,
        };
        let mut connection =
            ClientConnection::new(Arc::new(client), ServerName::try_from("ks-sync").unwrap())
                .unwrap();
        while connection.is_handshaking()
            && connection.complete_io(&mut socket).is_ok_and(|d| d != (0, 0))
        {}
        drop(socket);
        one.join().unwrap().is_ok()
    })
}

#[test]
fn a_side_without_key_purpose_or_tls13_is_refused() {
    let good = |own: &Own| Arc::unwrap_or_clone(own.connecting(Purpose::Link, Arc::new(|_| true)));
    assert!(taken(good));
    for purpose in [vec![], vec![b"h2".to_vec()]] {
        let other = |own: &Own| {
            let mut config = good(own);
            config.alpn_protocols = purpose;
            config
        };
        assert!(!taken(other));
    }
    let without_key = |own: &Own| {
        let mut config = ClientConfig::builder_with_provider(own.provider.clone())
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(Keys(Arc::new(|_| true))))
            .with_no_client_auth();
        config.alpn_protocols = vec![FOR_LINK.into()];
        config
    };
    assert!(!taken(without_key));
}

#[test]
fn only_an_ed25519_key_in_its_one_form_is_a_key() {
    let key = own();
    let shown = key.certified.cert[0].to_vec();
    assert_eq!(key_of(&shown.clone().into()), Some(key.key));
    for bad in [
        vec![],
        shown[..43].to_vec(),
        [&shown[..], &[0]].concat(),
        [&[0x31], &shown[1..]].concat(),
        vec![0; 44],
    ] {
        assert_eq!(key_of(&bad.into()), None);
    }
    let (a, b, c) = (own(), own(), own());
    let thief = Own {
        certified: Arc::new(CertifiedKey::new(
            b.certified.cert.clone(),
            c.certified.key.clone(),
        )),
        ..own()
    };
    let (one, _) = meet(&a, only(b.key), &thief, only(a.key));
    assert!(one.is_err());
    let (_, two) = meet(
        &Own {
            certified: Arc::new(CertifiedKey::new(
                a.certified.cert.clone(),
                c.certified.key.clone(),
            )),
            ..own()
        },
        Arc::new(|_| true),
        &b,
        only(a.key),
    );
    assert!(two.is_err());
}

#[test]
fn a_private_key_reads_back_and_a_broken_one_does_not() {
    let secret = Own::generate_pkcs8();
    assert_eq!(
        Own::from_pkcs8(&secret).unwrap().key,
        Own::from_pkcs8(&secret).unwrap().key
    );
    let mut bad = secret.to_vec();
    let last = bad.len() - 1;
    bad[last] ^= 1;
    assert!(Own::from_pkcs8(&[]).is_none());
    assert!(Own::from_pkcs8(&[0; 10]).is_none());
    assert!(Own::from_pkcs8(&bad).is_none());
}

#[test]
fn somebody_unknown_has_little_time_and_room() {
    let config = own().listening(Arc::new(|_| true));
    let (inside, mut outside) = sockets();
    let begun = Instant::now();
    let ended = Arc::new(Mutex::new(false));
    let drip = {
        let ended = ended.clone();
        thread::spawn(move || {
            while !*ended.lock().unwrap() && outside.write_all(&[0x16]).is_ok() {
                thread::sleep(Duration::from_millis(20));
            }
        })
    };
    assert!(Session::accept(inside, config.clone(), Duration::from_millis(300)).is_err());
    *ended.lock().unwrap() = true;
    drip.join().unwrap();
    assert!(begun.elapsed() < Duration::from_secs(3));
    for bytes in [
        b"GET / HTTP/1.1\r\n\r\n".to_vec(),
        vec![0xff; 200_000],
        [&[0x16, 3, 1, 0x40, 0], &vec![0; 300_000][..]].concat(),
    ] {
        let (inside, mut outside) = sockets();
        let sends = thread::spawn(move || {
            let _ = outside.write_all(&bytes);
        });
        assert!(Session::accept(inside, config.clone(), TIME).is_err());
        sends.join().unwrap();
    }
}

#[test]
fn a_small_message_is_all_there_is_before_the_link() {
    let (a, b) = (own(), own());
    let (one, two) = meet(&a, only(b.key), &b, only(a.key));
    let (mut one, mut two) = (one.unwrap(), two.unwrap());
    two.send_bytes(&vec![b'x'; SMALL]).unwrap();
    assert_eq!(one.receive_bytes(SMALL).unwrap().len(), SMALL);
    two.send_bytes(&vec![b'x'; SMALL + 1]).unwrap();
    assert_eq!(
        one.receive_bytes(SMALL).unwrap_err().kind(),
        io::ErrorKind::InvalidData
    );
}

#[test]
fn large_multi_frame_messages_stream_cleanly() {
    let (a, b) = (own(), own());
    let (one, two) = meet(&a, only(b.key), &b, only(a.key));
    let (mut one, mut two) = (one.unwrap(), two.unwrap());
    one.unlock_link_budget();
    two.unlock_link_budget();
    let payload: Vec<u8> = (0..((1 << 20) + 1234)).map(|i| (i * 31) as u8).collect();
    let expected = payload.clone();
    let received = thread::scope(|s| {
        let sender = s.spawn(move || one.send_bytes(&payload));
        let got = two.receive_bytes(crate::types::LARGEST_MESSAGE).unwrap();
        sender.join().unwrap().unwrap();
        got
    });
    assert_eq!(&*received, &expected[..]);
}

#[test]
fn only_addresses_of_ones_own_networks() {
    for (address, private) in [
        ("127.0.0.1", true),
        ("10.1.2.3", true),
        ("172.16.0.1", true),
        ("172.32.0.1", false),
        ("192.168.1.9", true),
        ("169.254.3.4", true),
        ("100.64.0.1", false),
        ("8.8.8.8", false),
        ("0.0.0.0", false),
        ("255.255.255.255", false),
        ("::1", true),
        ("fe80::1", true),
        ("fd00::1", true),
        ("2001:4860::1", false),
        ("::ffff:8.8.8.8", false),
        ("::ffff:192.168.1.9", true),
        ("::", false),
    ] {
        assert_eq!(
            is_private(address.parse().unwrap()),
            private,
            "{address}"
        );
    }
}
