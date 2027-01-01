ALTER TABLE messages ADD COLUMN reply_quote_html text;

-- [jooq ignore start]
-- Only the mapper created linked reply headers. Without a link, require the explicit reply marker.
DO $migration$
DECLARE
    message record;
    parts text[];
    depth integer;
    quote_length integer;
BEGIN
    FOR message IN
        SELECT m.id, m.body
        FROM messages m
        JOIN channels c ON c.id = m.channel_id
        WHERE c.source_type = 'TELEGRAM' AND m.body_format = 'HTML'
          AND (m.body ~ '^<blockquote cite="(https://t[.]me/[^"]+)"><a href="\1">'
               OR (m.body LIKE '<blockquote>%' AND m.source_data @> '{"hasReplyQuote":true}'))
    LOOP
        -- A selected excerpt may itself contain block quotes. Stop at the matching outer closing tag.
        depth := 0;
        quote_length := 0;
        FOR parts IN SELECT regexp_matches(message.body, '(.*?)(</?blockquote[^>]*>)', 'g') LOOP
            quote_length := quote_length + length(parts[1]) + length(parts[2]);
            depth := depth + CASE WHEN parts[2] = '</blockquote>' THEN -1 ELSE 1 END;
            IF depth = 0 THEN
                UPDATE messages
                SET reply_quote_html = left(body, quote_length),
                    body = substr(body, quote_length + 1),
                    source_data = source_data - 'hasReplyQuote'
                WHERE id = message.id;
                EXIT;
            END IF;
        END LOOP;
    END LOOP;
END
$migration$;

-- Rebuild existing postings once, counting the same members as the delivery snapshot.
UPDATE publications
SET revision = revision + 1,
    attempts = 0,
    last_error = NULL,
    failure_type = NULL,
    failure_started_at = NULL,
    next_attempt_at = now(),
    updated_at = now()
WHERE destination_post_id IS NOT NULL
  AND id IN (
      SELECT s.publication_id
      FROM publication_message_states s
      JOIN messages m ON m.id = s.message_id
      WHERE NOT s.deleted AND m.reply_quote_html IS NOT NULL
      GROUP BY s.publication_id, m.reply_quote_html
      HAVING count(*) > 1
  );
-- [jooq ignore stop]
