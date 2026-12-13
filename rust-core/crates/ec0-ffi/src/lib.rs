//! JNI FFI bridge (`libec0_core.so`) linking Kotlin/JVM Desktop & Android
//! directly to the compiled Rust cryptographic and protocol core.
//!
//! Target Kotlin class: `ec0.core.engine.nativebridge.RustCoreBridge`

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::ptr;
use zeroize::Zeroize;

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
