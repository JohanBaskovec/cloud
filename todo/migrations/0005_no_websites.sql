-- The websites, and their notifications (Web Push), were replaced by the
-- Android app, which rings its own alarms. Their subscriptions and signing
-- key go.
DROP TABLE push_subscriptions;
DELETE FROM settings WHERE key = 'vapid_private_key';
