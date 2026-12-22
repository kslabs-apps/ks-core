//! Two-device pairing protocol: 6-digit PIN (or QR with pinned key fingerprint),
//! J-PAKE over ristretto255 bound to TLS 1.3 EKM, mutual confirmation of the
//! 20-hex SAS code, then a 256-bit random token (listener stores only SHA-256).
//!
//! Ported from Karya Code's reviewed `crates/ks-code-connected/src/pairing.rs`.
//! Uses a compact strict binary wire encoding so zero extra dependencies are pulled in.
#![forbid(unsafe_code)]

use std::io;
use std::time::Duration;

use ring::digest::{SHA256, digest};
use zeroize::Zeroizing;

use crate::jpake::{Cheated, First, Place, Proof, Round1, Round2};
use crate::tls::{KeyTrouble, SMALL, Session, key_trouble, random};
use crate::types::{Bytes32, PROTOCOL, PairingTrouble, Secret, hex, is_device_name};

/// Per-step timeout when no human interaction is required.
pub const STEP: Duration = Duration::from_secs(10);
/// Time allowed for the person to compare the SAS code and confirm.
pub const AGREE: Duration = Duration::from_secs(120);

const TAG_BEGIN: u8 = 1;
const TAG_ROUND1: u8 = 2;
const TAG_ROUND2: u8 = 3;
const TAG_CONFIRM: u8 = 4;
const TAG_NAME: u8 = 5;
const TAG_AGREE: u8 = 6;
const TAG_TOKEN: u8 = 7;
const TAG_KEPT: u8 = 8;
const TAG_NO: u8 = 9;

enum Word {
    Begin { protocol: u32, round: Round1 },
    Round1 { round: Round1 },
    Round2 { round: Round2 },
    Confirm { code: Bytes32 },
    Name { name: String },
    Agree { yes: bool },
    Token { token: Secret },
    Kept,
    No { why: PairingTrouble, open: bool },
}

fn push_round1(out: &mut Vec<u8>, r: &Round1) {
    out.extend_from_slice(&r.g1.0);
    out.extend_from_slice(&r.g2.0);
    out.extend_from_slice(&r.p1.v.0);
    out.extend_from_slice(&r.p1.r.0);
    out.extend_from_slice(&r.p2.v.0);
    out.extend_from_slice(&r.p2.r.0);
}

fn take_32<'a>(rest: &mut &'a [u8]) -> Option<Bytes32> {
    let (head, tail) = rest.split_first_chunk::<32>()?;
    *rest = tail;
    Some(Bytes32(*head))
}

fn take_round1(rest: &mut &[u8]) -> Option<Round1> {
    Some(Round1 {
        g1: take_32(rest)?,
        g2: take_32(rest)?,
        p1: Proof {
            v: take_32(rest)?,
            r: take_32(rest)?,
        },
        p2: Proof {
            v: take_32(rest)?,
            r: take_32(rest)?,
        },
    })
}

fn encode_word(word: &Word) -> Zeroizing<Vec<u8>> {
    let mut out = Zeroizing::new(Vec::with_capacity(256));
    match word {
        Word::Begin { protocol, round } => {
            out.push(TAG_BEGIN);
            out.extend_from_slice(&protocol.to_be_bytes());
            push_round1(&mut out, round);
        }
        Word::Round1 { round } => {
            out.push(TAG_ROUND1);
            push_round1(&mut out, round);
        }
        Word::Round2 { round } => {
            out.push(TAG_ROUND2);
            out.extend_from_slice(&round.a.0);
            out.extend_from_slice(&round.p.v.0);
            out.extend_from_slice(&round.p.r.0);
        }
        Word::Confirm { code } => {
            out.push(TAG_CONFIRM);
            out.extend_from_slice(&code.0);
        }
        Word::Name { name } => {
            out.push(TAG_NAME);
            let bytes = name.as_bytes();
            out.extend_from_slice(&u16::try_from(bytes.len()).expect("name fits u16").to_be_bytes());
            out.extend_from_slice(bytes);
        }
        Word::Agree { yes } => {
            out.push(TAG_AGREE);
            out.push(u8::from(*yes));
        }
        Word::Token { token } => {
            out.push(TAG_TOKEN);
            let bytes = token.reveal().as_bytes();
            out.extend_from_slice(&u16::try_from(bytes.len()).expect("token fits u16").to_be_bytes());
            out.extend_from_slice(bytes);
        }
        Word::Kept => out.push(TAG_KEPT),
        Word::No { why, open } => {
            out.push(TAG_NO);
            out.push(*why as u8);
            out.push(u8::from(*open));
        }
    }
    out
}

fn decode_word(bytes: &[u8]) -> Option<Word> {
    let (&tag, mut rest) = bytes.split_first()?;
    let word = match tag {
        TAG_BEGIN => {
            let (p, tail) = rest.split_first_chunk::<4>()?;
            rest = tail;
            Word::Begin {
                protocol: u32::from_be_bytes(*p),
                round: take_round1(&mut rest)?,
            }
        }
        TAG_ROUND1 => Word::Round1 {
            round: take_round1(&mut rest)?,
        },
        TAG_ROUND2 => Word::Round2 {
            round: Round2 {
                a: take_32(&mut rest)?,
                p: Proof {
                    v: take_32(&mut rest)?,
                    r: take_32(&mut rest)?,
                },
            },
        },
        TAG_CONFIRM => Word::Confirm {
            code: take_32(&mut rest)?,
        },
        TAG_NAME => {
            let (len, tail) = rest.split_first_chunk::<2>()?;
            let len = usize::from(u16::from_be_bytes(*len));
            let name_bytes = tail.get(..len)?;
            rest = &tail[len..];
            let name = std::str::from_utf8(name_bytes).ok()?.to_owned();
            Word::Name { name }
        }
        TAG_AGREE => {
            let (&flag, tail) = rest.split_first()?;
            rest = tail;
            match flag {
                0 => Word::Agree { yes: false },
                1 => Word::Agree { yes: true },
                _ => return None,
            }
        }
        TAG_TOKEN => {
            let (len, tail) = rest.split_first_chunk::<2>()?;
            let len = usize::from(u16::from_be_bytes(*len));
            let token_bytes = tail.get(..len)?;
            rest = &tail[len..];
            let token = std::str::from_utf8(token_bytes).ok()?.to_owned();
            Word::Token {
                token: Secret::new(token),
            }
        }
        TAG_KEPT => Word::Kept,
        TAG_NO => {
            let (&why, tail) = rest.split_first()?;
            let (&open, tail) = tail.split_first()?;
            rest = tail;
            let open = match open {
                0 => false,
                1 => true,
                _ => return None,
            };
            Word::No {
                why: PairingTrouble::from_code(why)?,
                open,
            }
        }
        _ => return None,
    };
    if rest.is_empty() { Some(word) } else { None }
}

/// Outcome of a failed pairing run.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Ended {
    pub why: PairingTrouble,
    /// Whether the same PIN remains valid.
    pub open: bool,
    /// True when the reason came from an unauthenticated peer.
    pub claimed: bool,
}

impl From<PairingTrouble> for Ended {
    fn from(why: PairingTrouble) -> Ended {
        Ended {
            why,
            open: false,
            claimed: false,
        }
    }
}

/// Result returned when the listening side completes pairing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ListenResult {
    pub peer_key: Bytes32,
    pub peer_name: String,
    pub token_hash: Bytes32,
    pub signs: String,
}

/// Result returned when the joining side completes pairing.
#[derive(Clone, PartialEq, Eq)]
pub struct JoinResult {
    pub peer_key: Bytes32,
    pub peer_name: String,
    pub token: Secret,
    pub signs: String,
}

/// Hooks shared by both sides.
pub trait Desk {
    /// Shows the peer name and 20-hex SAS code to the person and waits for confirmation.
    fn agree(&self, name: &str, signs: &str) -> Result<(), PairingTrouble>;
    /// Counts one guess BEFORE round 2 leaves this side. `false` aborts immediately.
    fn spend(&self) -> bool;
    /// Called once the peer proved knowledge of the same PIN.
    fn right(&self) -> Result<(), PairingTrouble>;
}

/// Additional hooks for the listening side.
pub trait Guard: Desk {
    fn pin(&self) -> Result<Secret, PairingTrouble>;
    fn open(&self) -> bool;
    fn room(&self, key: Bytes32) -> Result<(), PairingTrouble>;
    fn keep(&self, key: Bytes32, name: &str, token_hash: Bytes32) -> Result<(), PairingTrouble>;
}

fn io_trouble(error: &io::Error) -> PairingTrouble {
    match (key_trouble(error), error.kind()) {
        (Some(KeyTrouble::NotTaken), _) => PairingTrouble::NotOpen,
        (_, io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock) => PairingTrouble::TimeOver,
        (_, io::ErrorKind::InvalidData) => PairingTrouble::Broken,
        _ => PairingTrouble::NotReached,
    }
}

fn gone(error: io::Error) -> Ended {
    Ended {
        claimed: key_trouble(&error) == Some(KeyTrouble::NotTaken),
        ..io_trouble(&error).into()
    }
}

fn cheated(_: Cheated) -> Ended {
    PairingTrouble::Broken.into()
}

fn strange<T>() -> Result<T, Ended> {
    Err(PairingTrouble::Broken.into())
}

fn hear(session: &mut Session, known: bool) -> Result<Word, Ended> {
    let raw = session.receive_bytes(SMALL).map_err(gone)?;
    let word = decode_word(&raw).ok_or_else(|| Ended::from(PairingTrouble::Broken))?;
    goes_on(word, known)
}

fn goes_on(word: Word, known: bool) -> Result<Word, Ended> {
    match word {
        Word::No { why, open } => Err(Ended {
            why,
            open,
            claimed: !known,
        }),
        word => Ok(word),
    }
}

fn say(session: &mut Session, word: &Word) -> Result<(), Ended> {
    let bytes = encode_word(word);
    session.send_bytes(&bytes).map_err(gone)
}

fn identity(listens: bool, key: &Bytes32) -> Vec<u8> {
    [if listens { b"listens".as_slice() } else { b"connects" }, &key.0].concat()
}

fn place(session: &Session, own: &Bytes32, listens: bool) -> Result<Place, Ended> {
    if session.other == *own {
        return strange();
    }
    Ok(Place {
        me: identity(listens, own),
        other: identity(!listens, &session.other),
        session: session.binding().map_err(gone)?,
    })
}

/// 20 uppercase-free hex digits grouped by 4, bound to both keys and the TLS EKM.
pub fn signs(listens: &Bytes32, connects: &Bytes32, session: &[u8; 32]) -> String {
    let hash = digest(
        &SHA256,
        &[b"ks-sync signs 1".as_slice(), &listens.0, &connects.0, session].concat(),
    );
    hash.as_ref()[..10]
        .chunks(2)
        .map(hex)
        .collect::<Vec<_>>()
        .join(" ")
}

/// SHA-256 fingerprint of a raw 32-byte Ed25519 public key (used by QR pinning).
pub fn key_fingerprint(key: &Bytes32) -> Bytes32 {
    Bytes32(
        digest(&SHA256, &key.0)
            .as_ref()
            .try_into()
            .expect("SHA-256 has 32 bytes"),
    )
}

/// SHA-256 hash of a pairing token (the listener stores only this hash).
pub fn token_hash(token: &Secret) -> Bytes32 {
    Bytes32(
        digest(&SHA256, token.reveal().as_bytes())
            .as_ref()
            .try_into()
            .expect("SHA-256 has 32 bytes"),
    )
}

fn numbers(bytes: &mut [u8; 64]) {
    *bytes = *random();
}

/// Unbiased 6-digit PIN from OS CSPRNG.
pub fn new_pin() -> Secret {
    loop {
        let number = u32::from_be_bytes(*random());
        if number < 4_294_000_000 {
            return Secret::new(format!("{:06}", number % 1_000_000));
        }
    }
}

/// Runs the listener half of pairing over an established `Purpose::Pairing` TLS session.
pub fn listen(
    session: &mut Session,
    own: &Bytes32,
    name: &str,
    desk: &dyn Guard,
) -> Result<ListenResult, Ended> {
    let ended = listening(session, own, name, desk).map_err(|ended| Ended {
        open: desk.open(),
        ..ended
    });
    if let Err(Ended { why, open, .. }) = ended {
        let _ = say(session, &Word::No { why, open });
    }
    ended
}

fn listening(
    session: &mut Session,
    own: &Bytes32,
    name: &str,
    desk: &dyn Guard,
) -> Result<ListenResult, Ended> {
    let place = place(session, own, true)?;
    let binding = place.session;
    let Word::Begin { protocol, round } = hear(session, false)? else {
        return strange();
    };
    if protocol != PROTOCOL {
        return Err(PairingTrouble::OtherVersion.into());
    }
    let pin = desk.pin()?;
    let (first, mine) = First::new(pin.reveal(), place, &mut numbers).map_err(cheated)?;
    let (second, round2) = first.hear(&round, &mut numbers).map_err(cheated)?;
    say(session, &Word::Round1 { round: mine })?;
    let Word::Round2 { round } = hear(session, false)? else {
        return strange();
    };
    let confirmations = second.hear(&round).map_err(cheated)?;
    // Count the try BEFORE sending round 2 so an abort cannot yield a free guess.
    let open = desk.spend();
    say(session, &Word::Round2 { round: round2 })?;
    let Word::Confirm { code } = hear(session, false)? else {
        return strange();
    };
    if !confirmations.is_theirs(&code) {
        return Err(if open {
            PairingTrouble::WrongPin
        } else {
            PairingTrouble::TooManyTries
        }
        .into());
    }
    desk.right()?;
    say(
        session,
        &Word::Confirm {
            code: confirmations.mine,
        },
    )?;

    let other = session.other;
    let sas = signs(own, &other, &binding);
    let peer_name = both_agree(session, name, &sas, desk)?;
    let token = Secret::new(hex(&*random::<32>()));
    let hash = token_hash(&token);
    desk.room(other)?;
    say(session, &Word::Token { token })?;
    let Word::Kept = hear(session, true)? else {
        return strange();
    };
    desk.keep(other, &peer_name, hash)?;
    Ok(ListenResult {
        peer_key: other,
        peer_name,
        token_hash: hash,
        signs: sas,
    })
}

/// Runs the joining half of pairing over an established `Purpose::Pairing` TLS session.
pub fn join(
    session: &mut Session,
    own: &Bytes32,
    name: &str,
    pin: &Secret,
    desk: &dyn Desk,
) -> Result<JoinResult, Ended> {
    let ended = joining(session, own, name, pin, desk);
    if let Err(Ended { why, open, .. }) = ended {
        let _ = say(session, &Word::No { why, open });
    }
    ended
}

fn joining(
    session: &mut Session,
    own: &Bytes32,
    name: &str,
    pin: &Secret,
    desk: &dyn Desk,
) -> Result<JoinResult, Ended> {
    let place = place(session, own, false)?;
    let binding = place.session;
    let (first, mine) = First::new(pin.reveal(), place, &mut numbers).map_err(cheated)?;
    say(
        session,
        &Word::Begin {
            protocol: PROTOCOL,
            round: mine,
        },
    )?;
    let Word::Round1 { round } = hear(session, false)? else {
        return strange();
    };
    let (second, mine) = first.hear(&round, &mut numbers).map_err(cheated)?;
    if !desk.spend() {
        return Err(PairingTrouble::ClosedForAnHour.into());
    }
    say(session, &Word::Round2 { round: mine })?;
    let Word::Round2 { round } = hear(session, false)? else {
        return strange();
    };
    let confirmations = second.hear(&round).map_err(cheated)?;
    say(
        session,
        &Word::Confirm {
            code: confirmations.mine,
        },
    )?;
    let Word::Confirm { code } = hear(session, false)? else {
        return strange();
    };
    if !confirmations.is_theirs(&code) {
        return Err(PairingTrouble::WrongPin.into());
    }
    desk.right()?;
    let sas = signs(&session.other, own, &binding);
    let peer_name = both_agree(session, name, &sas, desk)?;
    let Word::Token { token } = hear(session, true)? else {
        return strange();
    };
    if token.reveal().len() != 64 {
        return strange();
    }
    say(session, &Word::Kept)?;
    Ok(JoinResult {
        peer_key: session.other,
        peer_name,
        token,
        signs: sas,
    })
}

fn both_agree(
    session: &mut Session,
    name: &str,
    signs: &str,
    desk: &dyn Desk,
) -> Result<String, Ended> {
    session.extend(STEP);
    say(session, &Word::Name { name: name.into() })?;
    let Word::Name { name } = hear(session, true)? else {
        return strange();
    };
    if !is_device_name(&name) {
        return strange();
    }
    desk.agree(&name, signs)?;
    session.extend(AGREE + STEP);
    let come = session
        .receive_bytes_now(SMALL)
        .map_err(gone)?
        .map(|raw| {
            let word = decode_word(&raw).ok_or_else(|| Ended::from(PairingTrouble::Broken))?;
            goes_on(word, true)
        })
        .transpose()?;
    say(session, &Word::Agree { yes: true })?;
    match come.map_or_else(|| hear(session, true), Ok)? {
        Word::Agree { yes: true } => {}
        Word::Agree { yes: false } => return Err(PairingTrouble::NotAgreed.into()),
        _ => return strange(),
    }
    session.extend(STEP);
    Ok(name)
}

#[cfg(test)]
#[path = "pairing_test.rs"]
mod tests;
