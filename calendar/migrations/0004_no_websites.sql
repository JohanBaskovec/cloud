-- The websites, and their notifications (Web Push), were replaced by the
-- Android app, which rings its own alarms. Their subscriptions, signing key
-- and the reminder times of repeating events go.
DROP TABLE occurrence_reminders;
DROP TABLE push_subscriptions;
DELETE FROM settings WHERE key = 'vapid_private_key';
