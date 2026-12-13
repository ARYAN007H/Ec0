//! JNI FFI bridge (`libec0_core.so`) linking Kotlin/JVM Desktop & Android
//! directly to the compiled Rust cryptographic and protocol core.
//!
//! Target Kotlin class: `ec0.core.engine.nativebridge.RustCoreBridge`

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyte, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::ptr;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use zeroize::Zeroize;

type SessionHandleMap = Mutex<HashMap<i64, Arc<RwLock<ec0_crypto::CachedAeadSession>>>>;

static AEAD_SESSIONS: OnceLock<SessionHandleMap> = OnceLock::new();
static NEXT_SESSION_HANDLE: AtomicI64 = AtomicI64::new(1);

fn aead_sessions() -> &'static SessionHandleMap {
    AEAD_SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn lookup_aead_session(handle: i64) -> Option<Arc<RwLock<ec0_crypto::CachedAeadSession>>> {
    if handle <= 0 {
        return None;
    }
    aead_sessions().lock().ok()?.get(&handle).cloned()
}

#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeEngineInfo<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let arch = std::env::consts::ARCH;
    let os = std::env::consts::OS;
    let info = format!(
        "ec0-rust-core 1.0.0 ({os}/{arch}, Cryspen libcrux FIPS-203 ML-KEM-768 + RFC-8439 ChaCha20-Poly1305)"
    );
    match env.new_string(info) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Returns `ek[1184] || dk[2400]` (3584 bytes) or `null` on failure.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeMlKem768Keygen<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jbyteArray {
    let Ok(pair) = ec0_crypto::ml_kem_768_keygen() else {
        return ptr::null_mut();
    };
    let mut out = Vec::with_capacity(ec0_crypto::ML_KEM_768_EK_LEN + ec0_crypto::ML_KEM_768_DK_LEN);
    out.extend_from_slice(&pair.ek);
    out.extend_from_slice(&pair.dk);
    let res = match env.byte_array_from_slice(&out) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    out.zeroize();
    res
}

/// Encapsulates against 1184-byte `ek`. Returns `ct[1088] || ss[32]` (1120 bytes) or `null`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeMlKem768Encaps<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    ek_arr: JByteArray<'local>,
) -> jbyteArray {
    let Ok(ek_bytes) = env.convert_byte_array(&ek_arr) else {
        return ptr::null_mut();
    };
    let Ok(enc) = ec0_crypto::ml_kem_768_encaps(&ek_bytes) else {
        return ptr::null_mut();
    };
    let mut out = Vec::with_capacity(ec0_crypto::ML_KEM_768_CT_LEN + ec0_crypto::ML_KEM_768_SS_LEN);
    out.extend_from_slice(&enc.ct);
    out.extend_from_slice(&enc.ss);
    let res = match env.byte_array_from_slice(&out) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    out.zeroize();
    res
}

/// Decapsulates 1088-byte `ct` using 2400-byte `dk`. Returns 32-byte `ss` or `null`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeMlKem768Decaps<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    dk_arr: JByteArray<'local>,
    ct_arr: JByteArray<'local>,
) -> jbyteArray {
    let Ok(mut dk_bytes) = env.convert_byte_array(&dk_arr) else {
        return ptr::null_mut();
    };
    let Ok(ct_bytes) = env.convert_byte_array(&ct_arr) else {
        dk_bytes.zeroize();
        return ptr::null_mut();
    };
    let dec_res = ec0_crypto::ml_kem_768_decaps(&dk_bytes, &ct_bytes);
    dk_bytes.zeroize();
    let Ok(mut ss) = dec_res else {
        return ptr::null_mut();
    };
    let res = match env.byte_array_from_slice(&ss) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    ss.zeroize();
    res
}

/// Raw RFC 8439 ChaCha20-Poly1305 AEAD encrypt (`ciphertext || 16B tag`).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadEncryptRaw<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_arr: JByteArray<'local>,
    nonce_arr: JByteArray<'local>,
    aad_arr: JByteArray<'local>,
    pt_arr: JByteArray<'local>,
) -> jbyteArray {
    let (Ok(mut key), Ok(nonce), Ok(aad), Ok(pt)) = (
        env.convert_byte_array(&key_arr),
        env.convert_byte_array(&nonce_arr),
        env.convert_byte_array(&aad_arr),
        env.convert_byte_array(&pt_arr),
    ) else {
        return ptr::null_mut();
    };
    let enc_res = ec0_crypto::aead_encrypt_raw(&key, &nonce, &aad, &pt);
    key.zeroize();
    let Ok(ct) = enc_res else {
        return ptr::null_mut();
    };
    match env.byte_array_from_slice(&ct) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Raw RFC 8439 ChaCha20-Poly1305 AEAD decrypt. Returns `null` on Poly1305 tag mismatch.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadDecryptRaw<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_arr: JByteArray<'local>,
    nonce_arr: JByteArray<'local>,
    aad_arr: JByteArray<'local>,
    ct_arr: JByteArray<'local>,
) -> jbyteArray {
    let (Ok(mut key), Ok(nonce), Ok(aad), Ok(ct)) = (
        env.convert_byte_array(&key_arr),
        env.convert_byte_array(&nonce_arr),
        env.convert_byte_array(&aad_arr),
        env.convert_byte_array(&ct_arr),
    ) else {
        return ptr::null_mut();
    };
    let dec_res = ec0_crypto::aead_decrypt_raw(&key, &nonce, &aad, &ct);
    key.zeroize();
    let Ok(pt) = dec_res else {
        return ptr::null_mut();
    };
    match env.byte_array_from_slice(&pt) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// FIPS 180-4 SHA-256 digest (32 bytes).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeSha256<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_arr: JByteArray<'local>,
) -> jbyteArray {
    let Ok(data) = env.convert_byte_array(&data_arr) else {
        return ptr::null_mut();
    };
    let digest = ec0_crypto::sha256_digest(&data);
    match env.byte_array_from_slice(&digest) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Zero-regex 2FA OTP sniffer matching Kotlin `OtpCodeExtractor.extractOtpCode`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeExtractOtp<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    title_j: JString<'local>,
    body_j: JString<'local>,
) -> jstring {
    let Ok(title) = env.get_string(&title_j) else {
        return ptr::null_mut();
    };
    let Ok(body) = env.get_string(&body_j) else {
        return ptr::null_mut();
    };
    let title_s: String = title.into();
    let body_s: String = body.into();
    let Some(code) = ec0_protocol::extract_otp_code(&title_s, &body_s) else {
        return ptr::null_mut();
    };
    match env.new_string(code) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// POSIX path containment matching Kotlin `VfsPathGuard.isInsideRoot`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeVfsIsInsideRoot<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    root_j: JString<'local>,
    candidate_j: JString<'local>,
) -> jboolean {
    let Ok(root) = env.get_string(&root_j) else {
        return JNI_FALSE;
    };
    let Ok(candidate) = env.get_string(&candidate_j) else {
        return JNI_FALSE;
    };
    let root_s: String = root.into();
    let cand_s: String = candidate.into();
    if ec0_protocol::vfs_is_inside_root(&root_s, &cand_s) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Role-symmetric 16-digit Safety Number (`ec0-sas-v1`).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeComputeSafetyNumber<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    local_pub_arr: JByteArray<'local>,
    peer_pub_arr: JByteArray<'local>,
    session_id_arr: JByteArray<'local>,
    post_quantum: jboolean,
) -> jstring {
    let (Ok(local_pub), Ok(peer_pub), Ok(session_id)) = (
        env.convert_byte_array(&local_pub_arr),
        env.convert_byte_array(&peer_pub_arr),
        env.convert_byte_array(&session_id_arr),
    ) else {
        return ptr::null_mut();
    };
    let Ok(sas) = ec0_crypto::compute_safety_number(
        &local_pub,
        &peer_pub,
        &session_id,
        post_quantum != JNI_FALSE,
    ) else {
        return ptr::null_mut();
    };
    match env.new_string(sas) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Generates an Ed25519 keypair: returns `seed[32] || pub[32]` (64 bytes) or `null`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeEd25519Keygen<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jbyteArray {
    let (mut seed, pub_key) = ec0_crypto::ed25519_keygen_raw();
    let mut out = [0u8; 64];
    out[..32].copy_from_slice(&seed);
    out[32..].copy_from_slice(&pub_key);
    seed.zeroize();
    let res = match env.byte_array_from_slice(&out) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    out.zeroize();
    res
}

/// Derives 32-byte Ed25519 public key from 32-byte seed.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeEd25519PublicFromSeed<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    seed_arr: JByteArray<'local>,
) -> jbyteArray {
    let Ok(mut seed_vec) = env.convert_byte_array(&seed_arr) else {
        return ptr::null_mut();
    };
    let Ok(mut seed32): Result<[u8; 32], _> = seed_vec.as_slice().try_into() else {
        seed_vec.zeroize();
        return ptr::null_mut();
    };
    seed_vec.zeroize();
    let pub32 = ec0_crypto::ed25519_public_from_seed(&seed32);
    seed32.zeroize();
    match env.byte_array_from_slice(&pub32) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Signs `msg` using 32-byte Ed25519 seed. Returns 64-byte signature or `null`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeEd25519Sign<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    seed_arr: JByteArray<'local>,
    msg_arr: JByteArray<'local>,
) -> jbyteArray {
    let Ok(mut seed_vec) = env.convert_byte_array(&seed_arr) else {
        return ptr::null_mut();
    };
    let Ok(msg) = env.convert_byte_array(&msg_arr) else {
        seed_vec.zeroize();
        return ptr::null_mut();
    };
    let Ok(mut seed32): Result<[u8; 32], _> = seed_vec.as_slice().try_into() else {
        seed_vec.zeroize();
        return ptr::null_mut();
    };
    seed_vec.zeroize();
    let sig = ec0_crypto::ed25519_sign_raw(&seed32, &msg);
    seed32.zeroize();
    match env.byte_array_from_slice(&sig) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Verifies a 64-byte Ed25519 signature against `pub32` and `msg`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeEd25519Verify<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    pub_arr: JByteArray<'local>,
    msg_arr: JByteArray<'local>,
    sig_arr: JByteArray<'local>,
) -> jboolean {
    let (Ok(pub_vec), Ok(msg), Ok(sig_vec)) = (
        env.convert_byte_array(&pub_arr),
        env.convert_byte_array(&msg_arr),
        env.convert_byte_array(&sig_arr),
    ) else {
        return JNI_FALSE;
    };
    let (Ok(pub32), Ok(sig64)): (Result<[u8; 32], _>, Result<[u8; 64], _>) = (
        pub_vec.as_slice().try_into(),
        sig_vec.as_slice().try_into(),
    ) else {
        return JNI_FALSE;
    };
    if ec0_crypto::verify_ed25519_signature(&pub32, &msg, &sig64).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Generates an ephemeral X25519 keypair: returns `scalar[32] || pub[32]` (64 bytes) or `null`.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeX25519Keygen<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jbyteArray {
    let (mut scalar, pub_key) = ec0_crypto::x25519_keygen_raw();
    let mut out = [0u8; 64];
    out[..32].copy_from_slice(&scalar);
    out[32..].copy_from_slice(&pub_key);
    scalar.zeroize();
    let res = match env.byte_array_from_slice(&out) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    out.zeroize();
    res
}

/// Performs RFC 7748 X25519 Diffie-Hellman. Returns 32-byte shared secret or `null` on low-order point.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeX25519DiffieHellman<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    scalar_arr: JByteArray<'local>,
    peer_pub_arr: JByteArray<'local>,
) -> jbyteArray {
    let Ok(mut scalar_vec) = env.convert_byte_array(&scalar_arr) else {
        return ptr::null_mut();
    };
    let Ok(peer_vec) = env.convert_byte_array(&peer_pub_arr) else {
        scalar_vec.zeroize();
        return ptr::null_mut();
    };
    let (Ok(mut scalar32), Ok(peer32)): (Result<[u8; 32], _>, Result<[u8; 32], _>) = (
        scalar_vec.as_slice().try_into(),
        peer_vec.as_slice().try_into(),
    ) else {
        scalar_vec.zeroize();
        return ptr::null_mut();
    };
    scalar_vec.zeroize();
    let dh_res = ec0_crypto::x25519_diffie_hellman_raw(&scalar32, &peer32);
    scalar32.zeroize();
    let Ok(mut shared) = dh_res else {
        return ptr::null_mut();
    };
    let res = match env.byte_array_from_slice(&shared) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    shared.zeroize();
    res
}

/// Zero-allocation Annex-B H.264/HEVC keyframe & parameter-set detector.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeIsAnnexBKeyOrConfig<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_arr: JByteArray<'local>,
) -> jboolean {
    let Ok(data) = env.convert_byte_array(&data_arr) else {
        return JNI_FALSE;
    };
    if ec0_protocol::is_annexb_key_or_config(&data) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Finds the first complete JPEG (`FF D8 .. FF D9`) frame bounds packed into a `jlong`:
/// `(start << 32) | (end & 0xFFFFFFFF)`, or `-1` if no complete frame is present.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeFindJpegFrameBounds<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_arr: JByteArray<'local>,
) -> jlong {
    let Ok(data) = env.convert_byte_array(&data_arr) else {
        return -1;
    };
    match ec0_protocol::find_jpeg_frame_bounds(&data) {
        Some((start, end)) => ((start as jlong) << 32) | ((end as jlong) & 0xFFFF_FFFF),
        None => -1,
    }
}

/// Returns the opposite Universal Control screen edge (0=LEFT, 1=RIGHT, 2=TOP, 3=BOTTOM).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeUniversalControlOppositeEdge<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    edge_ordinal: jint,
) -> jint {
    ec0_protocol::universal_control_opposite_edge(edge_ordinal.clamp(0, 3) as u8) as jint
}

/// Fused stateless AEAD frame seal (`[frameType:1B][counter_be:8B][ct || tag16]`).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadSealFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_arr: JByteArray<'local>,
    session_id_arr: JByteArray<'local>,
    frame_type: jbyte,
    counter: jlong,
    plaintext_arr: JByteArray<'local>,
) -> jbyteArray {
    if counter < 0 {
        return ptr::null_mut();
    }
    let (Ok(mut key), Ok(sid), Ok(pt)) = (
        env.convert_byte_array(&key_arr),
        env.convert_byte_array(&session_id_arr),
        env.convert_byte_array(&plaintext_arr),
    ) else {
        return ptr::null_mut();
    };
    let res = ec0_crypto::aead_seal_frame(&key, &sid, frame_type as u8, counter as u64, &pt);
    key.zeroize();
    let Ok(packet) = res else {
        return ptr::null_mut();
    };
    match env.byte_array_from_slice(&packet) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Fused stateless AEAD frame open. Returns `[frameType:1B || plaintext]` or `null` on auth/counter error.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadOpenFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    key_arr: JByteArray<'local>,
    session_id_arr: JByteArray<'local>,
    expected_counter: jlong,
    packet_arr: JByteArray<'local>,
) -> jbyteArray {
    if expected_counter < 0 {
        return ptr::null_mut();
    }
    let (Ok(mut key), Ok(sid), Ok(packet)) = (
        env.convert_byte_array(&key_arr),
        env.convert_byte_array(&session_id_arr),
        env.convert_byte_array(&packet_arr),
    ) else {
        return ptr::null_mut();
    };
    let res = ec0_crypto::aead_open_frame(&key, &sid, expected_counter as u64, &packet);
    key.zeroize();
    let Ok((ft, mut pt)) = res else {
        return ptr::null_mut();
    };
    let mut out = Vec::with_capacity(1 + pt.len());
    out.push(ft);
    out.extend_from_slice(&pt);
    pt.zeroize();
    let arr = match env.byte_array_from_slice(&out) {
        Ok(a) => a.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    out.zeroize();
    arr
}

/// Creates a memory-safe cached-cipher native AEAD session handle (>0), or 0 on error.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadSessionCreate<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    send_key_arr: JByteArray<'local>,
    recv_key_arr: JByteArray<'local>,
    session_id_arr: JByteArray<'local>,
) -> jlong {
    let (Ok(mut sk_vec), Ok(mut rk_vec), Ok(sid_vec)) = (
        env.convert_byte_array(&send_key_arr),
        env.convert_byte_array(&recv_key_arr),
        env.convert_byte_array(&session_id_arr),
    ) else {
        return 0;
    };
    let (Ok(mut sk), Ok(mut rk), Ok(sid)): (
        Result<[u8; 32], _>,
        Result<[u8; 32], _>,
        Result<[u8; 32], _>,
    ) = (
        sk_vec.as_slice().try_into(),
        rk_vec.as_slice().try_into(),
        sid_vec.as_slice().try_into(),
    ) else {
        sk_vec.zeroize();
        rk_vec.zeroize();
        return 0;
    };
    sk_vec.zeroize();
    rk_vec.zeroize();

    let session_res = ec0_crypto::CachedAeadSession::new(&sk, &rk, &sid);
    sk.zeroize();
    rk.zeroize();
    let Ok(session) = session_res else {
        return 0;
    };
    let handle = NEXT_SESSION_HANDLE.fetch_add(1, Ordering::Relaxed);
    if handle <= 0 {
        return 0;
    }
    if let Ok(mut map) = aead_sessions().lock() {
        map.insert(handle, Arc::new(RwLock::new(session)));
        handle
    } else {
        0
    }
}

/// Rotates keys on an active cached-cipher native AEAD session handle.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadSessionUpdateKeys<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    send_key_arr: JByteArray<'local>,
    recv_key_arr: JByteArray<'local>,
) -> jboolean {
    let Some(session) = lookup_aead_session(handle) else {
        return JNI_FALSE;
    };
    let (Ok(mut sk_vec), Ok(mut rk_vec)) = (
        env.convert_byte_array(&send_key_arr),
        env.convert_byte_array(&recv_key_arr),
    ) else {
        return JNI_FALSE;
    };
    let (Ok(mut sk), Ok(mut rk)): (Result<[u8; 32], _>, Result<[u8; 32], _>) = (
        sk_vec.as_slice().try_into(),
        rk_vec.as_slice().try_into(),
    ) else {
        sk_vec.zeroize();
        rk_vec.zeroize();
        return JNI_FALSE;
    };
    sk_vec.zeroize();
    rk_vec.zeroize();

    let ok = match session.write() {
        Ok(mut guard) => guard.update_keys(&sk, &rk).is_ok(),
        Err(_) => false,
    };
    sk.zeroize();
    rk.zeroize();
    if ok {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Seals a frame using the pre-initialized cached ChaCha20-Poly1305 send cipher.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadSessionSealFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    frame_type: jbyte,
    counter: jlong,
    plaintext_arr: JByteArray<'local>,
) -> jbyteArray {
    if counter < 0 {
        return ptr::null_mut();
    }
    let Some(session) = lookup_aead_session(handle) else {
        return ptr::null_mut();
    };
    let Ok(pt) = env.convert_byte_array(&plaintext_arr) else {
        return ptr::null_mut();
    };
    let Ok(guard) = session.read() else {
        return ptr::null_mut();
    };
    let Ok(packet) = guard.seal_frame(frame_type as u8, counter as u64, &pt) else {
        return ptr::null_mut();
    };
    match env.byte_array_from_slice(&packet) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Opens a frame using the pre-initialized cached ChaCha20-Poly1305 recv cipher.
/// Returns `[frameType:1B || plaintext]` or `null` on auth/counter failure.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadSessionOpenFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    expected_counter: jlong,
    packet_arr: JByteArray<'local>,
) -> jbyteArray {
    if expected_counter < 0 {
        return ptr::null_mut();
    }
    let Some(session) = lookup_aead_session(handle) else {
        return ptr::null_mut();
    };
    let Ok(packet) = env.convert_byte_array(&packet_arr) else {
        return ptr::null_mut();
    };
    let Ok(guard) = session.read() else {
        return ptr::null_mut();
    };
    let Ok((ft, mut pt)) = guard.open_frame(expected_counter as u64, &packet) else {
        return ptr::null_mut();
    };
    let mut out = Vec::with_capacity(1 + pt.len());
    out.push(ft);
    out.extend_from_slice(&pt);
    pt.zeroize();
    let arr = match env.byte_array_from_slice(&out) {
        Ok(a) => a.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    out.zeroize();
    arr
}

/// Destroys and zeroizes a cached native AEAD session handle.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeAeadSessionDestroy<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if handle > 0 {
        if let Ok(mut map) = aead_sessions().lock() {
            map.remove(&handle);
        }
    }
}

/// Single-allocation RFC 6455 WebSocket frame encoder with 64-bit word-wide masking.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeWsEncodeFrame<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    opcode: jint,
    fin: jboolean,
    mask_arr: JByteArray<'local>,
    payload_arr: JByteArray<'local>,
) -> jbyteArray {
    let Ok(payload) = env.convert_byte_array(&payload_arr) else {
        return ptr::null_mut();
    };
    let mask = if mask_arr.is_null() {
        None
    } else {
        let Ok(m_vec) = env.convert_byte_array(&mask_arr) else {
            return ptr::null_mut();
        };
        let Ok(m4): Result<[u8; 4], _> = m_vec.as_slice().try_into() else {
            return ptr::null_mut();
        };
        Some(m4)
    };
    let frame = ec0_protocol::ws_encode_frame(
        (opcode & 0x0F) as u8,
        fin != JNI_FALSE,
        mask,
        &payload,
    );
    match env.byte_array_from_slice(&frame) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// 64-bit word-wide WebSocket XOR mask/unmask transform.
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeWsXorMask<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_arr: JByteArray<'local>,
    mask_arr: JByteArray<'local>,
) -> jbyteArray {
    let (Ok(mut data), Ok(m_vec)) = (
        env.convert_byte_array(&data_arr),
        env.convert_byte_array(&mask_arr),
    ) else {
        return ptr::null_mut();
    };
    let Ok(m4): Result<[u8; 4], _> = m_vec.as_slice().try_into() else {
        return ptr::null_mut();
    };
    ec0_protocol::ws_xor_mask_in_place(&mut data, m4);
    match env.byte_array_from_slice(&data) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// RFC 5869 HKDF-SHA256 Extract (32-byte PRK).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeHkdfSha256Extract<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    salt_arr: JByteArray<'local>,
    ikm_arr: JByteArray<'local>,
) -> jbyteArray {
    let (Ok(salt), Ok(mut ikm)) = (
        env.convert_byte_array(&salt_arr),
        env.convert_byte_array(&ikm_arr),
    ) else {
        return ptr::null_mut();
    };
    let mut prk = ec0_crypto::hkdf_sha256_extract(&salt, &ikm);
    ikm.zeroize();
    let res = match env.byte_array_from_slice(&prk) {
        Ok(arr) => arr.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    prk.zeroize();
    res
}

/// RFC 5869 HKDF-SHA256 Expand (`out_len` bytes).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeHkdfSha256Expand<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    prk_arr: JByteArray<'local>,
    info_arr: JByteArray<'local>,
    out_len: jint,
) -> jbyteArray {
    if out_len <= 0 || out_len > 255 * 32 {
        return ptr::null_mut();
    }
    let (Ok(mut prk), Ok(info)) = (
        env.convert_byte_array(&prk_arr),
        env.convert_byte_array(&info_arr),
    ) else {
        return ptr::null_mut();
    };
    let res = ec0_crypto::hkdf_sha256_expand(&prk, &info, out_len as usize);
    prk.zeroize();
    let Ok(mut okm) = res else {
        return ptr::null_mut();
    };
    let arr = match env.byte_array_from_slice(&okm) {
        Ok(a) => a.into_raw(),
        Err(_) => ptr::null_mut(),
    };
    okm.zeroize();
    arr
}

/// Role-symmetric 16-digit persistent Identity Safety Number (`ec0-identity-safety-number-v1`).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeComputeIdentitySafetyNumber<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    local_pub_arr: JByteArray<'local>,
    peer_pub_arr: JByteArray<'local>,
) -> jstring {
    let (Ok(local_pub), Ok(peer_pub)) = (
        env.convert_byte_array(&local_pub_arr),
        env.convert_byte_array(&peer_pub_arr),
    ) else {
        return ptr::null_mut();
    };
    let Ok(sas) = ec0_crypto::compute_identity_safety_number(&local_pub, &peer_pub) else {
        return ptr::null_mut();
    };
    match env.new_string(sas) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// Safe Continuity Handoff URL normalizer (`http://` / `https://` only).
#[no_mangle]
pub extern "system" fn Java_ec0_core_engine_nativebridge_RustCoreBridge_nativeNormalizeHandoffUrl<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_j: JString<'local>,
) -> jstring {
    let Ok(raw) = env.get_string(&raw_j) else {
        return ptr::null_mut();
    };
    let raw_s: String = raw.into();
    let Some(norm) = ec0_protocol::normalize_handoff_url(&raw_s) else {
        return ptr::null_mut();
    };
    match env.new_string(norm) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

// ---------------------------------------------------------------------------
// Full Rust Ec0Runtime JNI Bridge for the thin native Android Kotlin shell
// (Zero unsafe blocks; manages background Tokio runtime + PQ Continuity engine)
// ---------------------------------------------------------------------------

struct EmbeddedAndroidRuntime {
    _tokio: tokio::runtime::Runtime,
    engine: Arc<ec0_runtime::Ec0Runtime>,
}

fn android_runtime_slot() -> &'static Mutex<Option<EmbeddedAndroidRuntime>> {
    static SLOT: OnceLock<Mutex<Option<EmbeddedAndroidRuntime>>> = OnceLock::new();
    SLOT.get_or_init(|| Mutex::new(None))
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativeEngineBanner<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let info = format!(
        "ec0-rust-runtime {} ({}/{}, Cryspen libcrux FIPS-203 ML-KEM-768 + Cached ChaCha20-Poly1305 + Tokio)",
        env!("CARGO_PKG_VERSION"),
        std::env::consts::OS,
        std::env::consts::ARCH
    );
    match env.new_string(info) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativeStartRuntime<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_dir_j: JString<'local>,
    vfs_root_j: JString<'local>,
    alias_j: JString<'local>,
    seed_hex_j: JString<'local>,
) -> jstring {
    let Ok(data_dir) = env.get_string(&data_dir_j) else {
        return ptr::null_mut();
    };
    let Ok(vfs_root) = env.get_string(&vfs_root_j) else {
        return ptr::null_mut();
    };
    let Ok(alias) = env.get_string(&alias_j) else {
        return ptr::null_mut();
    };
    let override_seed_hex: Option<String> = if seed_hex_j.is_null() {
        None
    } else {
        env.get_string(&seed_hex_j)
            .ok()
            .map(String::from)
            .filter(|s| s.len() == 64)
    };

    let Ok(mut guard) = android_runtime_slot().lock() else {
        return ptr::null_mut();
    };
    if let Some(existing) = guard.as_ref() {
        let json = serde_json::to_string(&existing.engine.snapshot()).unwrap_or_default();
        return env
            .new_string(json)
            .map(|s| s.into_raw())
            .unwrap_or(ptr::null_mut());
    }

    let Ok(rt) = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
    else {
        return ptr::null_mut();
    };

    let cfg = ec0_runtime::RuntimeConfig {
        data_dir: std::path::PathBuf::from(String::from(data_dir)),
        vfs_root: std::path::PathBuf::from(String::from(vfs_root)),
        alias: String::from(alias),
        platform: "android-rust".to_string(),
        tcp_port: ec0_runtime::DEFAULT_TCP_PORT,
        enable_udp_beacon: true,
        enable_linux_services: false,
        override_seed_hex,
    };

    let engine = match rt.block_on(ec0_runtime::Ec0Runtime::start(cfg)) {
        Ok(e) => e,
        Err(_) => return ptr::null_mut(),
    };
    let snap_json = serde_json::to_string(&engine.snapshot()).unwrap_or_default();
    *guard = Some(EmbeddedAndroidRuntime {
        _tokio: rt,
        engine,
    });
    env.new_string(snap_json)
        .map(|s| s.into_raw())
        .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativeStopRuntime<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    if let Ok(mut guard) = android_runtime_slot().lock() {
        *guard = None;
    }
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativeGetStateJson<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let Ok(guard) = android_runtime_slot().lock() else {
        return ptr::null_mut();
    };
    let Some(rt) = guard.as_ref() else {
        return ptr::null_mut();
    };
    let json = serde_json::to_string(&rt.engine.snapshot()).unwrap_or_default();
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativeDispatchActionJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    action_json_j: JString<'local>,
) -> jstring {
    let Ok(action_str) = env.get_string(&action_json_j) else {
        return ptr::null_mut();
    };
    let action_s: String = action_str.into();
    let Ok(cmd) = serde_json::from_str::<ec0_runtime::RuntimeCommand>(&action_s) else {
        return ptr::null_mut();
    };
    let engine = {
        let Ok(guard) = android_runtime_slot().lock() else {
            return ptr::null_mut();
        };
        let Some(rt) = guard.as_ref() else {
            return ptr::null_mut();
        };
        Arc::clone(&rt.engine)
    };
    let snap = engine.dispatch(cmd);
    let json = serde_json::to_string(&snap).unwrap_or_default();
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativePollEventsJson<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let engine = {
        let Ok(guard) = android_runtime_slot().lock() else {
            return ptr::null_mut();
        };
        let Some(rt) = guard.as_ref() else {
            return ptr::null_mut();
        };
        Arc::clone(&rt.engine)
    };
    let events = engine.poll_events();
    let json = serde_json::to_string(&events).unwrap_or_else(|_| "[]".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativeExtractOtp<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    title_j: JString<'local>,
    body_j: JString<'local>,
) -> jstring {
    let Ok(title) = env.get_string(&title_j) else {
        return ptr::null_mut();
    };
    let Ok(body) = env.get_string(&body_j) else {
        return ptr::null_mut();
    };
    let title_s: String = title.into();
    let body_s: String = body.into();
    match ec0_protocol::extract_otp_code(&title_s, &body_s) {
        Some(code) => env
            .new_string(code)
            .map(|s| s.into_raw())
            .unwrap_or(ptr::null_mut()),
        None => ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_ec0_android_Ec0NativeBridge_nativeVfsIsInsideRoot<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    root_j: JString<'local>,
    candidate_j: JString<'local>,
) -> jboolean {
    let Ok(root) = env.get_string(&root_j) else {
        return 0;
    };
    let Ok(cand) = env.get_string(&candidate_j) else {
        return 0;
    };
    let root_s: String = root.into();
    let cand_s: String = cand.into();
    if ec0_protocol::vfs_is_inside_root(&root_s, &cand_s) {
        1
    } else {
        0
    }
}
