//! Argon2id for the browser, with a plain C-like interface (no JS glue): the
//! worker copies the inputs into this module's memory with `alloc`, calls
//! `argon2id`, reads the output, wipes everything and calls `dealloc`.

use std::slice;

use argon2::{Algorithm, Argon2, Params, Version};

#[unsafe(no_mangle)]
pub extern "C" fn alloc(len: usize) -> *mut u8 {
    let mut buffer = Vec::<u8>::with_capacity(len);
    let ptr = buffer.as_mut_ptr();
    std::mem::forget(buffer);
    ptr
}

/// # Safety
/// `ptr` and `len` must come from one `alloc` call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn dealloc(ptr: *mut u8, len: usize) {
    drop(unsafe { Vec::from_raw_parts(ptr, 0, len) });
}

/// Argon2id (version 0x13) of `password` with `salt` into `out`.
/// `m_kib`: memory in KiB, `t`: passes, `p`: lanes. Returns 0 on success.
///
/// # Safety
/// The pointers must be valid for their lengths (from `alloc`).
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn argon2id(
    password: *const u8,
    password_len: usize,
    salt: *const u8,
    salt_len: usize,
    m_kib: u32,
    t: u32,
    p: u32,
    out: *mut u8,
    out_len: usize,
) -> i32 {
    let (password, salt, out) = unsafe {
        (
            slice::from_raw_parts(password, password_len),
            slice::from_raw_parts(salt, salt_len),
            slice::from_raw_parts_mut(out, out_len),
        )
    };
    let Ok(params) = Params::new(m_kib, t, p, Some(out_len)) else {
        return 1;
    };
    match Argon2::new(Algorithm::Argon2id, Version::V0x13, params).hash_password_into(password, salt, out) {
        Ok(()) => 0,
        Err(_) => 2,
    }
}
