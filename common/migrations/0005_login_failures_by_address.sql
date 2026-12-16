-- Failed logins per connection (IP address; IPv6: its /64), against password
-- guessing: after too many in a short time, that address can't log in for a
-- while. Counted per address rather than per account, so that nobody can lock
-- someone else out by typing wrong passwords for them.
-- users.failed_logins(_since) are no longer used: kept so that the previous
-- version can still be put back.
CREATE TABLE login_failures (
    address  TEXT PRIMARY KEY,
    failures INTEGER NOT NULL,
    since    INTEGER NOT NULL -- unix seconds
);
