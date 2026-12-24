//! Code shared by all the apps: user accounts and login sessions, the API
//! error type, server start-up helpers, and the page every app shows at its
//! address (the websites were replaced by the Android app).

pub mod accounts;
pub mod error;
pub mod server;

pub use accounts::{Accounts, AuthUser, FreshUser};
pub use error::AppError;

/// The page every app serves outside `/api`: a link to the Android app.
pub mod landing {
    const HTML: &str = "text/html; charset=utf-8";
    const JS: &str = "text/javascript; charset=utf-8";

    /// (path, content type, body). `sw.js` replaces the websites' old service
    /// workers in the browsers that still have one, and removes them.
    pub const FILES: &[(&str, &str, &[u8])] = &[
        ("", HTML, include_bytes!("../static/index.html")),
        ("landing.css", "text/css; charset=utf-8", include_bytes!("../static/landing.css")),
        ("landing.js", JS, include_bytes!("../static/landing.js")),
        ("sw.js", JS, include_bytes!("../static/sw.js")),
    ];

    /// The page of the dev servers (`DEV_APP=1`): its links go to "Organizer
    /// dev", which GitHub publishes with each dev build, not to the real app.
    pub fn dev_page() -> Vec<u8> {
        let page = std::str::from_utf8(FILES[0].2).expect("index.html is UTF-8");
        let dev = page
            .replace("releases/latest/download/organizer.apk", "releases/download/dev-build/organizer-dev.apk")
            .replace("releases/latest", "releases/tag/dev-build")
            .replace("<title>Organizer</title>", "<title>Organizer dev</title>")
            .replace("<h1>Organizer</h1>", "<h1>Organizer dev</h1>");
        assert!(dev.contains("organizer-dev.apk") && dev.contains("Organizer dev</h1>"), "index.html changed: update dev_page");
        dev.into_bytes()
    }
}

/// Checks that `value` looks like data encrypted by the app (`E2ee.kt`)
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
