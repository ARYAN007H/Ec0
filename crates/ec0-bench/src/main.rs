use ec0_crypto::{
    respond_hybrid_handshake, AeadSessionChannel, DeviceIdentity, HybridHandshakeInitiator,
};
use ec0_protocol::{
    extract_2fa_otp, sanitize_vfs_path, sha256_hex, ClipboardEntry, WireEnvelope, WirePayload,
};
use serde::Serialize;
use std::hint::black_box;
use std::path::Path;
use std::time::Instant;

#[derive(Serialize)]
struct BenchReport {
    runtime: &'static str,
    pq_handshake_us_per_op: f64,
    aead_seal_open_mb_per_sec: f64,
    envelope_serde_ops_per_sec: f64,
    otp_sniffer_ns_per_op: f64,
    vfs_guard_ns_per_op: f64,
    sha256_stream_mb_per_sec: f64,
    rss_kb: u64,
}

fn read_rss_kb() -> u64 {
    if let Ok(status) = std::fs::read_to_string("/proc/self/status") {
        for line in status.lines() {
            if let Some(rest) = line.strip_prefix("VmRSS:") {
                if let Some(num) = rest.split_whitespace().next() {
                    return num.parse::<u64>().unwrap_or(0);
                }
            }
        }
    }
    0
}

fn main() {
    let linux_id = DeviceIdentity::generate("Linux");
    let phone_id = DeviceIdentity::generate("Android");
    let linux_pub = linux_id.public_key_bytes();
    let phone_pub = phone_id.public_key_bytes();

    const HS_ITERS: usize = 300;
    let t0 = Instant::now();
    let mut last_secret = None;
    for _ in 0..HS_ITERS {
        let (init, cli_hello) = HybridHandshakeInitiator::start(&linux_id).unwrap();
        let (srv_hello, srv_sec) =
            respond_hybrid_handshake(&phone_id, &cli_hello, Some(&linux_pub)).unwrap();
        let cli_sec = init.finish(&srv_hello, Some(&phone_pub)).unwrap();
        last_secret = Some((cli_sec, srv_sec));
    }
    let hs_us = t0.elapsed().as_secs_f64() * 1_000_000.0 / HS_ITERS as f64;
    let (cli_sec, srv_sec) = last_secret.unwrap();

    let mut tx = AeadSessionChannel::new(&cli_sec);
    let mut rx = AeadSessionChannel::new(&srv_sec);
    let chunk = vec![0xA5u8; 256 * 1024];
    const CHUNKS: usize = 256; // 64 MiB
    let t1 = Instant::now();
    for _ in 0..CHUNKS {
        let sealed = tx.seal_frame(black_box(&chunk), b"ec0-bulk").unwrap();
        let opened = rx.open_frame(black_box(&sealed), b"ec0-bulk").unwrap();
        black_box(opened.len());
    }
    let aead_mb_s = (CHUNKS * chunk.len()) as f64 / (1024.0 * 1024.0) / t1.elapsed().as_secs_f64();

    let env = WireEnvelope {
        version: 2,
        id: "env-42".into(),
        sender_id: linux_id.device_id.clone(),
        timestamp_ms: 1_765_000_000_000,
        payload: WirePayload::ClipboardSync {
            item: ClipboardEntry {
                id: "c1".into(),
                text: "Your verification code is 918273".into(),
                source_device: "Pixel 9 Pro".into(),
                timestamp_ms: 1_765_000_000_000,
                sensitive: false,
                mime: "text/plain".into(),
            },
        },
    };
    const SERDE_ITERS: usize = 50_000;
    let t2 = Instant::now();
    for _ in 0..SERDE_ITERS {
        let bytes = serde_json::to_vec(black_box(&env)).unwrap();
        let dec: WireEnvelope = serde_json::from_slice(black_box(&bytes)).unwrap();
        black_box(dec);
    }
    let serde_ops = SERDE_ITERS as f64 / t2.elapsed().as_secs_f64();

    const OTP_ITERS: usize = 200_000;
    let sample_sms = "Google: Your G-592814 verification code expires in 10 minutes.";
    let t3 = Instant::now();
    for _ in 0..OTP_ITERS {
        black_box(extract_2fa_otp(black_box(sample_sms)));
    }
    let otp_ns = t3.elapsed().as_secs_f64() * 1e9 / OTP_ITERS as f64;

    const VFS_ITERS: usize = 200_000;
    let root = Path::new("/home/user/Ec0-Phone");
    let t4 = Instant::now();
    for _ in 0..VFS_ITERS {
        let _ = black_box(sanitize_vfs_path(root, black_box("DCIM/Camera/IMG_2026.jpg")));
    }
    let vfs_ns = t4.elapsed().as_secs_f64() * 1e9 / VFS_ITERS as f64;

    let big = vec![0x42u8; 64 * 1024 * 1024];
    let t5 = Instant::now();
    let hash = sha256_hex(black_box(&big));
    black_box(hash);
    let sha_mb_s = 64.0 / t5.elapsed().as_secs_f64();

    let report = BenchReport {
        runtime: "Rust native (LLVM opt-level=3, LTO=fat)",
        pq_handshake_us_per_op: (hs_us * 10.0).round() / 10.0,
        aead_seal_open_mb_per_sec: (aead_mb_s * 10.0).round() / 10.0,
        envelope_serde_ops_per_sec: serde_ops.round(),
        otp_sniffer_ns_per_op: (otp_ns * 10.0).round() / 10.0,
        vfs_guard_ns_per_op: (vfs_ns * 10.0).round() / 10.0,
        sha256_stream_mb_per_sec: (sha_mb_s * 10.0).round() / 10.0,
        rss_kb: read_rss_kb(),
    };

    println!("{}", serde_json::to_string_pretty(&report).unwrap());
}
