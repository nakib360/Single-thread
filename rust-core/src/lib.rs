//! Single Thread decision core.
//!
//! Model: a local VPN "blackholes" every app EXCEPT the foreground app
//! and the user's whitelist. Foreground + whitelist bypass the VPN and
//! reach the internet directly; everything else is routed into the TUN
//! interface and dropped. This core only decides the blocked set; the
//! Kotlin shell owns Android APIs.
//!
//! Input format (newline separated, from Kotlin):
//!   line 0: foreground package, or "-" when none/unknown
//!   line 1: comma-separated whitelist packages (may be empty)
//!   rest:   candidate packages (launchable apps), one per line
//! Output: blocked packages, one per line, sorted, deduplicated.
//! The app itself is never blocked (Kotlin excludes it from candidates,
//! and we also guard here by name).

use std::collections::BTreeSet;
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
// NOTE: Cargo.toml sets panic="abort" for size, so catch_unwind at
// the JNI boundary cannot actually catch: a panic aborts the
// process. The invariant is therefore that parse/JNI code is
// panic-free (all indexing guarded, lengths capped before use);
// catch_unwind stays as documentation of intent if the profile
// ever switches to unwind.

pub const SELF_PACKAGE: &str = "com.nakib.singlethread";
/// Hard caps so a hostile/buggy caller cannot make us allocate unbounded.
const MAX_INPUT_BYTES: usize = 256 * 1024;
const MAX_PACKAGES: usize = 4096;
const MAX_PACKAGE_LEN: usize = 255;

fn valid_package(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= MAX_PACKAGE_LEN
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_')
        && s.contains('.')
}

/// Pure decision function: returns the sorted blocked set.
pub fn blocked_packages(
    foreground: Option<&str>,
    whitelist: &[&str],
    candidates: &[&str],
) -> Vec<String> {
    let mut allowed: BTreeSet<&str> = BTreeSet::new();
    if let Some(fg) = foreground {
        if valid_package(fg) {
            allowed.insert(fg);
        }
    }
    for w in whitelist.iter().take(MAX_PACKAGES) {
        if valid_package(w) {
            allowed.insert(w);
        }
    }
    allowed.insert(SELF_PACKAGE);

    let mut blocked: BTreeSet<String> = BTreeSet::new();
    for c in candidates.iter().take(MAX_PACKAGES) {
        if valid_package(c) && !allowed.contains(c) {
            blocked.insert((*c).to_string());
        }
    }
    blocked.into_iter().collect()
}

/// Whether the VPN interface must be rebuilt: only when the blocked set
/// actually changed. Comparing sorted sets avoids rebuild storms when
/// the foreground app re-reports itself.
pub fn needs_rebuild(previous: &[String], next: &[String]) -> bool {
    previous != next
}

/// Parse the Kotlin wire format and produce the blocked list.
pub fn decide(input: &str) -> String {
    if input.len() > MAX_INPUT_BYTES {
        return String::new();
    }
    let mut lines = input.lines();
    let fg_raw = lines.next().unwrap_or("-").trim();
    let foreground = if fg_raw == "-" || fg_raw.is_empty() {
        None
    } else {
        Some(fg_raw)
    };
    let whitelist_line = lines.next().unwrap_or("");
    let whitelist: Vec<&str> = whitelist_line
        .split(',')
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .collect();
    let candidates: Vec<&str> = lines.map(|s| s.trim()).filter(|s| !s.is_empty()).collect();
    blocked_packages(foreground, &whitelist, &candidates).join("\n")
}

// ---------------------------------------------------------------- JNI --
// Minimal JNI over UTF-16 (GetStringChars) to avoid modified-UTF-8
// mangling. No external crates: the few JNI function-table offsets we
// need are stable ABI (jni.h JNINativeInterface_).

type JNIEnv = *mut *const JNINativeInterface;
type JObject = *mut c_void;
type JString = JObject;
type JChar = u16;
type JSize = i32;

#[repr(C)]
pub struct JNINativeInterface {
    _reserved: [*const c_void; 4],
    // We only index the table by byte offset below; this struct is a
    // placeholder so JNIEnv has the right shape.
    _rest: [usize; 0],
}

const OFF_NEW_STRING: usize = 163; // NewString
const OFF_GET_STRING_LENGTH: usize = 164; // GetStringLength
const OFF_GET_STRING_CHARS: usize = 165; // GetStringChars
const OFF_RELEASE_STRING_CHARS: usize = 166; // ReleaseStringChars

unsafe fn jni_fn<T>(env: JNIEnv, index: usize) -> T {
    let table = *env as *const usize;
    let ptr = *table.add(index);
    std::mem::transmute_copy(&ptr)
}

unsafe fn read_jstring(env: JNIEnv, s: JString) -> Option<String> {
    if env.is_null() || s.is_null() {
        return None;
    }
    let get_len: unsafe extern "C" fn(JNIEnv, JString) -> JSize =
        jni_fn(env, OFF_GET_STRING_LENGTH);
    let get_chars: unsafe extern "C" fn(JNIEnv, JString, *mut u8) -> *const JChar =
        jni_fn(env, OFF_GET_STRING_CHARS);
    let release: unsafe extern "C" fn(JNIEnv, JString, *const JChar) =
        jni_fn(env, OFF_RELEASE_STRING_CHARS);
    let len = get_len(env, s);
    if len < 0 || len as usize > MAX_INPUT_BYTES {
        return None;
    }
    let chars = get_chars(env, s, std::ptr::null_mut());
    if chars.is_null() {
        return None;
    }
    let slice = std::slice::from_raw_parts(chars, len as usize);
    let out = String::from_utf16_lossy(slice);
    release(env, s, chars);
    Some(out)
}

unsafe fn make_jstring(env: JNIEnv, s: &str) -> JString {
    if env.is_null() {
        return std::ptr::null_mut();
    }
    let new_string: unsafe extern "C" fn(JNIEnv, *const JChar, JSize) -> JString =
        jni_fn(env, OFF_NEW_STRING);
    let utf16: Vec<u16> = s.encode_utf16().collect();
    new_string(env, utf16.as_ptr(), utf16.len() as JSize)
}

#[allow(clippy::not_unsafe_ptr_arg_deref)]
/// Java_com_nakib_singlethread_RustCore_decide
#[no_mangle]
pub extern "C" fn Java_com_nakib_singlethread_RustCore_decide(
    env: JNIEnv,
    _this: JObject,
    input: JString,
) -> JString {
    let result = catch_unwind(AssertUnwindSafe(|| unsafe {
        match read_jstring(env, input) {
            Some(text) => make_jstring(env, &decide(&text)),
            None => std::ptr::null_mut(),
        }
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn foreground_and_whitelist_bypass_others_blocked() {
        let blocked = blocked_packages(
            Some("com.facebook.katana"),
            &["com.whatsapp"],
            &[
                "com.facebook.katana",
                "com.whatsapp",
                "com.chrome",
                "org.telegram",
            ],
        );
        assert_eq!(blocked, vec!["com.chrome", "org.telegram"]);
    }

    #[test]
    fn no_foreground_blocks_all_except_whitelist() {
        let blocked = blocked_packages(None, &["com.whatsapp"], &["com.whatsapp", "com.chrome"]);
        assert_eq!(blocked, vec!["com.chrome"]);
    }

    #[test]
    fn self_never_blocked() {
        let blocked = blocked_packages(None, &[], &[SELF_PACKAGE, "com.chrome"]);
        assert_eq!(blocked, vec!["com.chrome"]);
    }

    #[test]
    fn duplicates_and_invalid_dropped_sorted() {
        let blocked = blocked_packages(
            Some("com.a"),
            &[],
            &[
                "com.z",
                "com.z",
                "bad",
                "com.b",
                "",
                "com.a",
                "no dots here",
            ],
        );
        assert_eq!(blocked, vec!["com.b", "com.z"]);
    }

    #[test]
    fn wire_format_round_trip() {
        let out =
            decide("com.fg\ncom.whatsapp, com.mail\ncom.fg\ncom.whatsapp\ncom.mail\ncom.other\n");
        assert_eq!(out, "com.other");
        let out_none = decide("-\n\ncom.a\ncom.b\n");
        assert_eq!(out_none, "com.a\ncom.b");
        assert_eq!(decide(""), "");
    }

    #[test]
    fn rebuild_only_on_change() {
        let a = vec!["com.a".to_string()];
        assert!(!needs_rebuild(&a, &a.clone()));
        assert!(needs_rebuild(&a, &[]));
        assert!(needs_rebuild(&[], &a));
    }

    #[test]
    fn foreground_switch_moves_block() {
        let cands = ["com.a", "com.b", "com.c"];
        assert_eq!(
            blocked_packages(Some("com.a"), &[], &cands),
            vec!["com.b", "com.c"]
        );
        assert_eq!(
            blocked_packages(Some("com.b"), &[], &cands),
            vec!["com.a", "com.c"]
        );
    }
}

// ------------------------------------------------------------- packets --
// Packet/DNS classification and reply crafting live in Rust; Kotlin is
// only the Android shell (TUN fd, sockets, threads). Policy:
//  - DNS never blocked: UDP/TCP port 53 or 853 -> forward unchanged.
//  - Other TCP -> RST, other UDP -> ICMP port-unreachable (fail fast).
//  - Everything else -> drop. Fragments are dropped, never reassembled.

pub const KIND_DROP: u8 = 0;
pub const KIND_TCP_RST: u8 = 1;
pub const KIND_UDP_ICMP: u8 = 2;
pub const KIND_DNS_UDP: u8 = 3;
pub const KIND_DNS_TCP: u8 = 4;

pub const FLAG_FIN: u8 = 0x01;
pub const FLAG_SYN: u8 = 0x02;
pub const FLAG_RST: u8 = 0x04;
pub const FLAG_PSH: u8 = 0x08;
pub const FLAG_ACK: u8 = 0x10;

#[derive(Debug, Clone, PartialEq)]
pub struct Parsed {
    pub version: u8,
    pub src: Vec<u8>,
    pub dst: Vec<u8>,
    pub protocol: u8,
    pub header_len: usize,
    pub total_len: usize,
    pub src_port: u16,
    pub dst_port: u16,
    pub tcp_seq: u32,
    pub tcp_ack: u32,
    pub tcp_flags: u8,
    pub payload: Vec<u8>,
    pub raw: Vec<u8>,
}

fn u16be(b: &[u8], off: usize) -> u16 {
    ((b[off] as u16) << 8) | b[off + 1] as u16
}
fn u32be(b: &[u8], off: usize) -> u32 {
    ((b[off] as u32) << 24)
        | ((b[off + 1] as u32) << 16)
        | ((b[off + 2] as u32) << 8)
        | b[off + 3] as u32
}
fn put16(b: &mut [u8], off: usize, v: u16) {
    b[off] = (v >> 8) as u8;
    b[off + 1] = v as u8;
}
fn put32(b: &mut [u8], off: usize, v: u32) {
    b[off] = (v >> 24) as u8;
    b[off + 1] = (v >> 16) as u8;
    b[off + 2] = (v >> 8) as u8;
    b[off + 3] = v as u8;
}

pub fn parse_packet(buf: &[u8]) -> Option<Parsed> {
    if buf.len() < 20 {
        return None;
    }
    match buf[0] >> 4 {
        4 => {
            let ihl = ((buf[0] & 0x0F) as usize) * 4;
            if ihl < 20 || buf.len() < ihl {
                return None;
            }
            let total = u16be(buf, 2) as usize;
            if total < ihl || total > buf.len() {
                return None;
            }
            if u16be(buf, 6) & 0x3FFF != 0 {
                return None; // fragmented
            }
            finish(4, buf[12..16].to_vec(), buf[16..20].to_vec(), buf[9], ihl, total, buf)
        }
        6 => {
            if buf.len() < 40 {
                return None;
            }
            let payload_len = u16be(buf, 4) as usize;
            let total = 40 + payload_len;
            if payload_len == 0 || total > buf.len() {
                return None;
            }
            let mut next = buf[6];
            let mut off = 40usize;
            let mut hops = 0;
            while matches!(next, 0 | 43 | 60 | 44) {
                if next == 44 {
                    // Fragment header: only an atomic fragment
                    // (offset 0, M=0, RFC 6946) is unfragmented;
                    // anything else is dropped, never reassembled.
                    if off + 8 > total {
                        return None;
                    }
                    let frag = u16be(buf, off + 2);
                    if frag & 0xFFF9 != 0 {
                        return None;
                    }
                    hops += 1;
                    if hops > 8 {
                        return None;
                    }
                    next = buf[off];
                    off += 8;
                    continue;
                }
                if next == 43 && off + 4 <= total && buf[off + 3] > 0 {
                    // Routing header with segments left: header dst
                    // is not the final destination, so a swapped
                    // reply would carry the wrong source. Fail closed.
                    return None;
                }
                hops += 1;
                if hops > 8 || off + 2 > total {
                    return None;
                }
                let ext_len = ((buf[off + 1] as usize) + 1) * 8;
                next = buf[off];
                off += ext_len;
                if off > total {
                    return None;
                }
            }
            finish(6, buf[8..24].to_vec(), buf[24..40].to_vec(), next, off, total, buf)
        }
        _ => None,
    }
}

fn finish(
    version: u8,
    src: Vec<u8>,
    dst: Vec<u8>,
    proto: u8,
    ip_header_len: usize,
    total: usize,
    buf: &[u8],
) -> Option<Parsed> {
    let base = Parsed {
        version,
        src,
        dst,
        protocol: proto,
        header_len: ip_header_len,
        total_len: total,
        src_port: 0,
        dst_port: 0,
        tcp_seq: 0,
        tcp_ack: 0,
        tcp_flags: 0,
        payload: Vec::new(),
        raw: buf[..total].to_vec(),
    };
    if proto != 6 && proto != 17 {
        return Some(base);
    }
    if total < ip_header_len + 8 {
        return None;
    }
    let t = ip_header_len;
    let mut p = base;
    p.src_port = u16be(buf, t);
    p.dst_port = u16be(buf, t + 2);
    if proto == 17 {
        let udp_len = u16be(buf, t + 4) as usize;
        if udp_len < 8 || t + udp_len > total {
            return None;
        }
        p.payload = buf[t + 8..t + udp_len].to_vec();
        return Some(p);
    }
    if total < t + 20 {
        return None;
    }
    let data_off = (((buf[t + 12] >> 4) & 0x0F) as usize) * 4;
    if data_off < 20 || t + data_off > total {
        return None;
    }
    p.tcp_seq = u32be(buf, t + 4);
    p.tcp_ack = u32be(buf, t + 8);
    p.tcp_flags = buf[t + 13] & 0x3F;
    p.payload = buf[t + data_off..total].to_vec();
    Some(p)
}

pub fn is_dns_port(port: u16) -> bool {
    port == 53 || port == 853
}

pub fn classify(p: &Parsed) -> u8 {
    match p.protocol {
        17 if is_dns_port(p.dst_port) => KIND_DNS_UDP,
        6 if is_dns_port(p.dst_port) => KIND_DNS_TCP,
        6 => {
            if p.tcp_flags & FLAG_RST != 0 {
                KIND_DROP
            } else {
                KIND_TCP_RST
            }
        }
        17 => KIND_UDP_ICMP,
        _ => KIND_DROP,
    }
}

fn checksum(b: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    let mut i = 0;
    while i + 1 < b.len() {
        sum += u16be(b, i) as u32;
        i += 2;
    }
    if i < b.len() {
        sum += (b[i] as u32) << 8;
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    !(sum as u16)
}

fn pseudo_checksum(src: &[u8], dst: &[u8], proto: u8, seg: &[u8]) -> u16 {
    let mut pseudo = Vec::with_capacity(src.len() + dst.len() + 8 + seg.len());
    pseudo.extend_from_slice(src);
    pseudo.extend_from_slice(dst);
    if src.len() == 4 {
        pseudo.extend_from_slice(&[0, proto]);
        pseudo.extend_from_slice(&(seg.len() as u16).to_be_bytes());
    } else {
        pseudo.extend_from_slice(&(seg.len() as u32).to_be_bytes());
        pseudo.extend_from_slice(&[0, 0, 0, proto]);
    }
    pseudo.extend_from_slice(seg);
    checksum(&pseudo)
}

fn ip_packet(p: &Parsed, proto: u8, payload: &[u8]) -> Vec<u8> {
    if p.version == 4 {
        let mut out = vec![0u8; 20 + payload.len()];
        out[0] = 0x45;
        let total = out.len() as u16;
        put16(&mut out, 2, total);
        out[8] = 64;
        out[9] = proto;
        out[12..16].copy_from_slice(&p.dst);
        out[16..20].copy_from_slice(&p.src);
        let sum = checksum(&out[..20].to_vec());
        put16(&mut out, 10, sum);
        out[20..].copy_from_slice(payload);
        out
    } else {
        let mut out = vec![0u8; 40 + payload.len()];
        out[0] = 0x60;
        put16(&mut out, 4, payload.len() as u16);
        out[6] = proto;
        out[7] = 64;
        out[8..24].copy_from_slice(&p.dst);
        out[24..40].copy_from_slice(&p.src);
        out[40..].copy_from_slice(payload);
        out
    }
}

pub fn tcp_segment(p: &Parsed, seq: u32, ack: u32, flags: u8, payload: &[u8]) -> Vec<u8> {
    if payload.len() > 65507 {
        return Vec::new(); // would wrap length fields; caller falls back
    }
    let mut tcp = vec![0u8; 20 + payload.len()];
    put16(&mut tcp, 0, p.dst_port);
    put16(&mut tcp, 2, p.src_port);
    put32(&mut tcp, 4, seq);
    put32(&mut tcp, 8, ack);
    tcp[12] = 5 << 4;
    tcp[13] = flags;
    put16(&mut tcp, 14, 65535);
    tcp[20..].copy_from_slice(payload);
    let sum = pseudo_checksum(&p.dst, &p.src, 6, &tcp);
    put16(&mut tcp, 16, sum);
    ip_packet(p, 6, &tcp)
}

pub fn tcp_rst(p: &Parsed) -> Vec<u8> {
    let seg_len = p.payload.len() as u32
        + u32::from(p.tcp_flags & FLAG_SYN != 0)
        + u32::from(p.tcp_flags & FLAG_FIN != 0);
    if p.tcp_flags & FLAG_ACK != 0 {
        tcp_segment(p, p.tcp_ack, 0, FLAG_RST, &[])
    } else {
        tcp_segment(
            p,
            0,
            p.tcp_seq.wrapping_add(seg_len),
            FLAG_RST | FLAG_ACK,
            &[],
        )
    }
}

pub fn icmp_unreachable(p: &Parsed) -> Vec<u8> {
    if p.version == 4 {
        let quote_len = p.total_len.min(p.header_len + 8);
        let mut icmp = vec![0u8; 8 + quote_len];
        icmp[0] = 3;
        icmp[1] = 3;
        icmp[8..].copy_from_slice(&p.raw[..quote_len]);
        let sum = checksum(&icmp.clone());
        put16(&mut icmp, 2, sum);
        ip_packet(p, 1, &icmp)
    } else {
        let quote_len = p.total_len.min(1280 - 40 - 8);
        let mut icmp = vec![0u8; 8 + quote_len];
        icmp[0] = 1;
        icmp[1] = 4;
        icmp[8..].copy_from_slice(&p.raw[..quote_len]);
        let sum = pseudo_checksum(&p.dst, &p.src, 58, &icmp);
        put16(&mut icmp, 2, sum);
        ip_packet(p, 58, &icmp)
    }
}

pub fn udp_reply(p: &Parsed, payload: &[u8]) -> Vec<u8> {
    if payload.len() > 65507 {
        return Vec::new();
    }
    let mut udp = vec![0u8; 8 + payload.len()];
    put16(&mut udp, 0, p.dst_port);
    put16(&mut udp, 2, p.src_port);
    let udp_len = udp.len() as u16;
    put16(&mut udp, 4, udp_len);
    udp[8..].copy_from_slice(payload);
    let mut sum = pseudo_checksum(&p.dst, &p.src, 17, &udp);
    if sum == 0 {
        sum = 0xFFFF;
    }
    put16(&mut udp, 6, sum);
    ip_packet(p, 17, &udp)
}

/// Full decision for one TUN packet, encoded for the Kotlin shell:
/// kind, version, proto, src_port, dst_port, seq, ack, flags,
/// src_len+src, dst_len+dst, payload_len+payload,
/// reply_len+reply (RST/ICMP only), raw_len+raw.
/// Malformed packets encode as a single KIND_DROP byte.
pub fn process_packet(buf: &[u8]) -> Vec<u8> {
    let p = match parse_packet(buf) {
        Some(p) => p,
        None => return vec![KIND_DROP],
    };
    let kind = classify(&p);
    let reply = match kind {
        KIND_TCP_RST => tcp_rst(&p),
        KIND_UDP_ICMP => icmp_unreachable(&p),
        _ => Vec::new(),
    };
    // RST/ICMP replies need no payload/raw in the encoding: keeping
    // them out saves allocations on the hot blocked-traffic path.
    let lean = matches!(kind, KIND_TCP_RST | KIND_UDP_ICMP | KIND_DROP);
    let mut out = Vec::with_capacity(64 + reply.len()
        + if lean { 0 } else { p.payload.len() + p.raw.len() });
    out.push(kind);
    out.push(p.version);
    out.push(p.protocol);
    out.extend_from_slice(&p.src_port.to_be_bytes());
    out.extend_from_slice(&p.dst_port.to_be_bytes());
    out.extend_from_slice(&p.tcp_seq.to_be_bytes());
    out.extend_from_slice(&p.tcp_ack.to_be_bytes());
    out.push(p.tcp_flags);
    out.push(p.src.len() as u8);
    out.extend_from_slice(&p.src);
    out.push(p.dst.len() as u8);
    out.extend_from_slice(&p.dst);
    if lean {
        out.extend_from_slice(&0u16.to_be_bytes());
    } else {
        out.extend_from_slice(&(p.payload.len() as u16).to_be_bytes());
        out.extend_from_slice(&p.payload);
    }
    out.extend_from_slice(&(reply.len() as u16).to_be_bytes());
    out.extend_from_slice(&reply);
    if lean {
        out.extend_from_slice(&0u16.to_be_bytes());
    } else {
        out.extend_from_slice(&(p.raw.len() as u16).to_be_bytes());
        out.extend_from_slice(&p.raw);
    }
    out
}

// ---------------------------------------------------------- JNI bytes --
// Offsets verified against the NDK jni.h JNINativeInterface table.
const OFF_GET_ARRAY_LENGTH: usize = 171;
const OFF_NEW_BYTE_ARRAY: usize = 176;
const OFF_GET_BYTE_ARRAY_REGION: usize = 200;
const OFF_SET_BYTE_ARRAY_REGION: usize = 208;

type JByteArray = JObject;

unsafe fn read_jbytes(env: JNIEnv, arr: JByteArray, len: i32) -> Option<Vec<u8>> {
    if env.is_null() || arr.is_null() || len < 0 || len as usize > 65535 {
        return None;
    }
    let get_len: unsafe extern "C" fn(JNIEnv, JByteArray) -> JSize =
        jni_fn(env, OFF_GET_ARRAY_LENGTH);
    let get_region: unsafe extern "C" fn(JNIEnv, JByteArray, JSize, JSize, *mut u8) =
        jni_fn(env, OFF_GET_BYTE_ARRAY_REGION);
    let arr_len = get_len(env, arr);
    if len > arr_len {
        return None; // never silently truncate (Kotlin parse rejects too)
    }
    let n = len;
    if n < 0 {
        return None;
    }
    let mut out = vec![0u8; n as usize];
    if n > 0 {
        get_region(env, arr, 0, n, out.as_mut_ptr());
    }
    Some(out)
}

unsafe fn make_jbytes(env: JNIEnv, data: &[u8]) -> JByteArray {
    if env.is_null() {
        return std::ptr::null_mut();
    }
    let new_arr: unsafe extern "C" fn(JNIEnv, JSize) -> JByteArray =
        jni_fn(env, OFF_NEW_BYTE_ARRAY);
    let set_region: unsafe extern "C" fn(JNIEnv, JByteArray, JSize, JSize, *const u8) =
        jni_fn(env, OFF_SET_BYTE_ARRAY_REGION);
    let arr = new_arr(env, data.len() as JSize);
    if arr.is_null() {
        return arr;
    }
    if !data.is_empty() {
        set_region(env, arr, 0, data.len() as JSize, data.as_ptr());
    }
    arr
}

#[allow(clippy::not_unsafe_ptr_arg_deref)]
/// Java_com_nakib_singlethread_RustCore_packetProcess
#[no_mangle]
pub extern "C" fn Java_com_nakib_singlethread_RustCore_packetProcess(
    env: JNIEnv,
    _this: JObject,
    packet: JByteArray,
    len: i32,
) -> JByteArray {
    let result = catch_unwind(AssertUnwindSafe(|| unsafe {
        match read_jbytes(env, packet, len) {
            Some(bytes) => make_jbytes(env, &process_packet(&bytes)),
            None => std::ptr::null_mut(),
        }
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[allow(clippy::not_unsafe_ptr_arg_deref)]
/// Java_com_nakib_singlethread_RustCore_udpReply
#[no_mangle]
pub extern "C" fn Java_com_nakib_singlethread_RustCore_udpReply(
    env: JNIEnv,
    _this: JObject,
    template: JByteArray,
    payload: JByteArray,
) -> JByteArray {
    let result = catch_unwind(AssertUnwindSafe(|| unsafe {
        let t = read_jbytes(env, template, 65535);
        let pl = read_jbytes(env, payload, 65535);
        match (t, pl) {
            (Some(t), Some(pl)) => match parse_packet(&t) {
                Some(p) => make_jbytes(env, &udp_reply(&p, &pl)),
                None => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[allow(clippy::not_unsafe_ptr_arg_deref)]
/// Java_com_nakib_singlethread_RustCore_tcpSegment
#[no_mangle]
pub extern "C" fn Java_com_nakib_singlethread_RustCore_tcpSegment(
    env: JNIEnv,
    _this: JObject,
    template: JByteArray,
    seq: i64,
    ack: i64,
    flags: i32,
    payload: JByteArray,
) -> JByteArray {
    let result = catch_unwind(AssertUnwindSafe(|| unsafe {
        let t = read_jbytes(env, template, 65535);
        let pl = read_jbytes(env, payload, 65535);
        match (t, pl) {
            (Some(t), Some(pl)) => match parse_packet(&t) {
                Some(p) => make_jbytes(
                    env,
                    &tcp_segment(&p, seq as u32, ack as u32, flags as u8, &pl),
                ),
                None => std::ptr::null_mut(),
            },
            _ => std::ptr::null_mut(),
        }
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod packet_tests {
    use super::*;

    fn ip4(proto: u8, src: [u8; 4], dst: [u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut out = vec![0u8; 20 + payload.len()];
        out[0] = 0x45;
        let total = out.len() as u16;
        put16(&mut out, 2, total);
        out[8] = 64;
        out[9] = proto;
        out[12..16].copy_from_slice(&src);
        out[16..20].copy_from_slice(&dst);
        let sum = checksum(&out[..20].to_vec());
        put16(&mut out, 10, sum);
        out[20..].copy_from_slice(payload);
        out
    }
    fn udp(sp: u16, dp: u16, payload: &[u8]) -> Vec<u8> {
        let mut out = vec![0u8; 8 + payload.len()];
        put16(&mut out, 0, sp);
        put16(&mut out, 2, dp);
        let total = out.len() as u16; put16(&mut out, 4, total);
        out[8..].copy_from_slice(payload);
        out
    }
    fn tcp(sp: u16, dp: u16, seq: u32, ack: u32, flags: u8, payload: &[u8]) -> Vec<u8> {
        let mut out = vec![0u8; 20 + payload.len()];
        put16(&mut out, 0, sp);
        put16(&mut out, 2, dp);
        put32(&mut out, 4, seq);
        put32(&mut out, 8, ack);
        out[12] = 5 << 4;
        out[13] = flags;
        put16(&mut out, 14, 65535);
        out[20..].copy_from_slice(payload);
        out
    }

    const APP: [u8; 4] = [10, 111, 0, 2];
    const DNS: [u8; 4] = [94, 140, 14, 14];
    const WEB: [u8; 4] = [142, 250, 0, 1];

    #[test]
    fn dns_never_blocked_udp_and_tcp() {
        for port in [53u16, 853] {
            let pkt = ip4(17, APP, DNS, &udp(53000, port, &[1, 2, 3, 4]));
            let p = parse_packet(&pkt).unwrap();
            assert_eq!(classify(&p), KIND_DNS_UDP);
            assert_eq!(p.payload, vec![1, 2, 3, 4]);
            assert_eq!(process_packet(&pkt)[0], KIND_DNS_UDP);

            let pkt = ip4(6, APP, DNS, &tcp(40000, port, 1000, 0, FLAG_SYN, &[]));
            let p = parse_packet(&pkt).unwrap();
            assert_eq!(classify(&p), KIND_DNS_TCP);
        }
    }

    #[test]
    fn udp_reply_swapped_and_checksum_valid() {
        let pkt = ip4(17, APP, DNS, &udp(53000, 53, &[1]));
        let p = parse_packet(&pkt).unwrap();
        let reply = udp_reply(&p, &[9, 9]);
        let r = parse_packet(&reply).unwrap();
        assert_eq!(r.src, p.dst);
        assert_eq!(r.dst, p.src);
        assert_eq!((r.src_port, r.dst_port), (53, 53000));
        assert_eq!(r.payload, vec![9, 9]);
        assert_eq!(pseudo_checksum(&r.src, &r.dst, 17, &reply[20..]), 0);
        assert_eq!(checksum(&reply[..20]), 0);
    }

    #[test]
    fn blocked_tcp_syn_gets_rst_ack() {
        let pkt = ip4(6, APP, WEB, &tcp(40001, 443, 5000, 0, FLAG_SYN, &[]));
        let p = parse_packet(&pkt).unwrap();
        assert_eq!(classify(&p), KIND_TCP_RST);
        let r = parse_packet(&tcp_rst(&p)).unwrap();
        assert!(r.tcp_flags & FLAG_RST != 0 && r.tcp_flags & FLAG_ACK != 0);
        assert_eq!(r.tcp_ack, 5001);
        assert_eq!((r.src_port, r.dst_port), (443, 40001));
        let rst = tcp_rst(&p);
        assert_eq!(pseudo_checksum(&r.src, &r.dst, 6, &rst[20..]), 0);
    }

    #[test]
    fn blocked_tcp_data_rst_seq_is_their_ack() {
        let pkt = ip4(
            6,
            APP,
            WEB,
            &tcp(40001, 443, 5001, 9000, FLAG_ACK | FLAG_PSH, &[1, 2, 3]),
        );
        let p = parse_packet(&pkt).unwrap();
        let r = parse_packet(&tcp_rst(&p)).unwrap();
        assert!(r.tcp_flags & FLAG_RST != 0 && r.tcp_flags & FLAG_ACK == 0);
        assert_eq!(r.tcp_seq, 9000);
    }

    #[test]
    fn blocked_udp_gets_icmp_unreachable() {
        let pkt = ip4(17, APP, WEB, &udp(50000, 443, &[7, 7, 7]));
        let p = parse_packet(&pkt).unwrap();
        assert_eq!(classify(&p), KIND_UDP_ICMP);
        let icmp = icmp_unreachable(&p);
        assert_eq!((icmp[20], icmp[21]), (3, 3));
        assert_eq!(checksum(&icmp[20..]), 0);
        let r = parse_packet(&icmp).unwrap();
        assert_eq!(r.protocol, 1);
        assert_eq!(r.src, p.dst);
    }

    #[test]
    fn ipv6_dns_and_icmpv6() {
        let payload = udp(53001, 53, &[5, 6]);
        let mut pkt = vec![0u8; 40 + payload.len()];
        pkt[0] = 0x60;
        put16(&mut pkt, 4, payload.len() as u16);
        pkt[6] = 17;
        pkt[7] = 64;
        pkt[8] = 0xFD;
        pkt[23] = 2;
        pkt[24] = 0x26;
        pkt[25] = 0x06;
        pkt[39] = 0x11;
        pkt[40..].copy_from_slice(&payload);
        let p = parse_packet(&pkt).unwrap();
        assert_eq!(p.version, 6);
        assert_eq!(classify(&p), KIND_DNS_UDP);
        let reply = udp_reply(&p, &[8]);
        let r = parse_packet(&reply).unwrap();
        assert_eq!(pseudo_checksum(&r.src, &r.dst, 17, &reply[40..]), 0);

        let mut blocked = pkt.clone();
        put16(&mut blocked, 42, 443);
        let bp = parse_packet(&blocked).unwrap();
        let icmp6 = icmp_unreachable(&bp);
        assert_eq!((icmp6[40], icmp6[41]), (1, 4));
        assert_eq!(
            pseudo_checksum(&icmp6[8..24], &icmp6[24..40], 58, &icmp6[40..]),
            0
        );
    }

    #[test]
    fn malformed_and_fragments_dropped() {
        assert!(parse_packet(&[0u8; 10]).is_none());
        assert_eq!(process_packet(&[0u8; 10]), vec![KIND_DROP]);
        let mut pkt = ip4(17, APP, WEB, &udp(1, 443, &[]));
        put16(&mut pkt, 6, 0x2000); // MF fragment
        assert!(parse_packet(&pkt).is_none());
        let icmp_pkt = ip4(1, APP, WEB, &[0u8; 8]);
        assert_eq!(classify(&parse_packet(&icmp_pkt).unwrap()), KIND_DROP);
    }

    #[test]
    fn process_encoding_round_trips_fields() {
        let pkt = ip4(6, APP, DNS, &tcp(40000, 853, 111, 222, FLAG_SYN, &[3, 4]));
        let enc = process_packet(&pkt);
        assert_eq!(enc[0], KIND_DNS_TCP);
        assert_eq!(enc[1], 4);
        assert_eq!(enc[2], 6);
        assert_eq!(u16be(&enc, 3), 40000);
        assert_eq!(u16be(&enc, 5), 853);
        assert_eq!(u32be(&enc, 7), 111);
        assert_eq!(u32be(&enc, 11), 222);
        assert_eq!(enc[15], FLAG_SYN);
    }
    #[test]
    fn malformed_variants_never_panic() {
        // Garbage, truncated, bad lengths, bad IHL/data-offset.
        assert!(parse_packet(&[0xFFu8; 60]).is_none());
        let pkt = ip4(6, APP, DNS, &tcp(1, 53, 1, 0, FLAG_SYN, &[]));
        assert!(parse_packet(&pkt[..30]).is_none());
        let mut bad_udp = ip4(17, APP, DNS, &udp(1, 53, &[1]));
        put16(&mut bad_udp, 24, 9999);
        assert!(parse_packet(&bad_udp).is_none());
        let mut bad_ihl = ip4(17, APP, DNS, &udp(1, 53, &[1]));
        bad_ihl[0] = 0x44; // IHL 16 < 20
        assert!(parse_packet(&bad_ihl).is_none());
        let mut bad_off = ip4(6, APP, DNS, &tcp(1, 53, 1, 0, FLAG_SYN, &[]));
        bad_off[20 + 12] = 0x40; // data offset 16 < 20
        assert!(parse_packet(&bad_off).is_none());
        // IPv6 fragment header dropped; extension chain bounded.
        let mut v6 = vec![0u8; 48];
        v6[0] = 0x60;
        put16(&mut v6, 4, 8);
        v6[6] = 44; // fragment header
        assert!(parse_packet(&v6).is_none());
        // Oversized / empty inputs.
        assert!(parse_packet(&[]).is_none());
        assert_eq!(process_packet(&vec![0x45u8; 65535]), vec![KIND_DROP]);
    }
}
