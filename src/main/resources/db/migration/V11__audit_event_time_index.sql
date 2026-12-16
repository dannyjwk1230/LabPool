CREATE INDEX audit_events_by_time ON audit_events (occurred_at DESC, event_id DESC);
