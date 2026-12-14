//! Code shared by all the apps: user accounts and login sessions, the API
//! error type, and server start-up helpers.

pub mod accounts;
pub mod error;
pub mod server;

pub use accounts::{Accounts, AuthUser};
pub use error::AppError;

/// Browser code shared by all apps; each app serves these at `/e2ee.js` and `/auth.js`.
pub mod assets {
    /// End-to-end encryption (key derivation, encrypt/decrypt, key storage).
    pub const E2EE_JS: &[u8] = include_bytes!("../static/e2ee.js");
    /// Login, registration, unlock and recovery screens.
    pub const AUTH_JS: &[u8] = include_bytes!("../static/auth.js");
}

/// Checks that `value` looks like data encrypted by `e2ee.js`
/// ("v1." + base64url) and is at most `max_len` characters. The server can't
/// read it; this only keeps garbage and oversized values out of the database.
pub fn check_encrypted(field: &str, value: &str, max_len: usize) -> Result<(), AppError> {
    let ok = value.len() <= max_len
        && value.strip_prefix("v1.").is_some_and(|b64| {
            // At least a 12-byte IV and a 16-byte tag.
            b64.len() >= 38 && b64.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        });
    if ok { Ok(()) } else { Err(AppError::BadRequest(format!("{field} is not valid encrypted data"))) }
}
