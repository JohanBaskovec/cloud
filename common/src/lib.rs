//! Code shared by all the apps: user accounts and login sessions, the API
//! error type, and server start-up helpers.

pub mod accounts;
pub mod error;
pub mod server;

pub use accounts::{Accounts, AuthUser};
pub use error::AppError;
