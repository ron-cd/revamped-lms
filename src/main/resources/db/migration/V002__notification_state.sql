-- V002: notifications that summarise a changing situation (overdue books, books due soon) remember what they
-- described, so they are raised again only when that situation changes.
-- Statements are separated by a line containing only: -- @@

ALTER TABLE notifications ADD COLUMN state_key TEXT;
-- @@
CREATE INDEX ix_notifications_type ON notifications (type, is_archived);
