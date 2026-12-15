//! Code shared by all the apps: user accounts and login sessions, the API
//! error type, and server start-up helpers.

pub mod accounts;
pub mod error;
pub mod push;
pub mod server;

pub use accounts::{Accounts, AuthUser};
pub use error::AppError;

/// Browser code shared by all apps; each app serves these at `/e2ee.js` and `/auth.js`.
pub mod assets {
    /// End-to-end encryption (key derivation, encrypt/decrypt, key storage).
    pub const E2EE_JS: &[u8] = include_bytes!("../static/e2ee.js");
    /// Login, registration, unlock and recovery screens.
    pub const AUTH_JS: &[u8] = include_bytes!("../static/auth.js");
    /// Runs Argon2id (key derivation from the password) off the page's thread.
    pub const ARGON2_WORKER_JS: &[u8] = include_bytes!("../static/argon2-worker.js");
    /// Argon2id compiled to WebAssembly, built from `argon2-wasm/`.
    pub const ARGON2_WASM: &[u8] = include_bytes!("../static/argon2.wasm");
    /// Password strength estimator (zxcvbn 4.4.2 by Dropbox, MIT licence, see
    /// zxcvbn.LICENSE.txt), loaded only when choosing a password.
    pub const ZXCVBN_JS: &[u8] = include_bytes!("../static/zxcvbn.js");

    /// Links between the apps, and their style.
    pub const APPS_JS: &[u8] = include_bytes!("../static/apps.js");
    pub const APPS_CSS: &[u8] = include_bytes!("../static/apps.css");

    /// The shared files every app serves at the root: (path, content type, body).
    pub const SHARED: &[(&str, &str, &[u8])] = &[
        ("auth.js", JS, AUTH_JS),
        ("e2ee.js", JS, E2EE_JS),
        ("argon2-worker.js", JS, ARGON2_WORKER_JS),
        ("argon2.wasm", "application/wasm", ARGON2_WASM),
        ("zxcvbn.js", JS, ZXCVBN_JS),
        ("apps.js", JS, APPS_JS),
        ("apps.css", "text/css; charset=utf-8", APPS_CSS),
    ];
    const JS: &str = "text/javascript; charset=utf-8";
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
