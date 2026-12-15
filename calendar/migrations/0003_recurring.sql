-- Repeating events.
--
-- The repeat rule and the list of skipped dates live in the encrypted `data`
-- of the series' event; the server can't read them. Two things it does see:

-- A changed occurrence ("this event" edits) is a normal event linked to its
-- series, so deleting the series deletes it too, even when it was made on a
-- device that was offline at the time.
ALTER TABLE events ADD COLUMN series_id TEXT;
CREATE INDEX events_series ON events(series_id) WHERE series_id IS NOT NULL;

-- Reminder times of a series' upcoming occurrences. The server can't expand
-- the rule (it doesn't know the rule, nor the user's time zone, so it can't
-- keep 10:00 at 10:00 across summer/winter time), so devices compute the next
-- weeks of reminders and upload them; see calendar/README.md.
CREATE TABLE occurrence_reminders (
    event_id  TEXT NOT NULL,                -- the series
    user_id   INTEGER NOT NULL,
    remind_at INTEGER NOT NULL,             -- unix seconds
    start_at  TEXT NOT NULL,                -- this occurrence's times, shown in the notification
    end_at    TEXT NOT NULL,
    sent      INTEGER NOT NULL DEFAULT 0,   -- each reminder time is sent once
    PRIMARY KEY (event_id, remind_at)
);
CREATE INDEX occurrence_reminders_due ON occurrence_reminders(remind_at) WHERE sent = 0;
