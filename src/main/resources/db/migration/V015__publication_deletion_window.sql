ALTER TABLE publications ADD COLUMN destination_created_at timestamptz;
ALTER TABLE publications ADD COLUMN legacy_protection_cutoff timestamptz;
ALTER TABLE publication_messages ADD COLUMN deletion_cutoff timestamptz;

-- An outstanding republish may already have created stories that the importer has yet to discover.
-- [jooq ignore start]
UPDATE publications p
SET legacy_protection_cutoff = now()
WHERE p.destination_post_id IS NOT NULL
   OR p.republish_requested_at IS NOT NULL
   OR EXISTS (SELECT 1 FROM publication_stories s WHERE s.publication_id = p.id);
-- [jooq ignore stop]

CREATE VIEW publication_message_states AS
SELECT pm.publication_id, pm.message_id, pm.position, delivery.id AS delivery_id,
       m.deleted AND (pm.deletion_cutoff IS NULL OR CASE
           WHEN delivery.destination_created_at IS NULL THEN delivery.legacy_protection_cutoff IS NULL
           ELSE delivery.destination_created_at > greatest(pm.deletion_cutoff, delivery.legacy_protection_cutoff)
       END) AS deleted
FROM publication_messages pm
JOIN messages m ON m.id = pm.message_id
JOIN publications p ON p.id = pm.publication_id
JOIN publications delivery ON delivery.id = coalesce(p.republish_owner_id, p.id);
