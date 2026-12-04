-- MVP-03.1 follow-up: credential audit history & structured legacy evidence document backfill
-- Runs forward-only after the exact previously applied V20261204_01 migration.

ALTER TABLE service_categories
    ALTER COLUMN risk_level SET DEFAULT 'LOW';

CREATE TABLE IF NOT EXISTS credential_history (
    id UUID PRIMARY KEY,
    credential_id UUID NOT NULL REFERENCES credentials(id) ON DELETE CASCADE,
    owner_type VARCHAR(20) NOT NULL DEFAULT 'ORGANIZATION',
    owner_id UUID NOT NULL,
    credential_type_id UUID NOT NULL,
    event_type VARCHAR(40) NOT NULL,
    status VARCHAR(30) NOT NULL,
    certificate_number VARCHAR(100),
    issued_by VARCHAR(150),
    issued_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ,
    reason VARCHAR(500),
    actor_id VARCHAR(255),
    documents_json TEXT NOT NULL DEFAULT '[]',
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_credential_history_cred
    ON credential_history (credential_id, occurred_at DESC);

CREATE INDEX IF NOT EXISTS idx_credential_history_owner
    ON credential_history (owner_type, owner_id, occurred_at DESC);

-- Remove raw-JSON placeholder rows created by V20261204_01 so each legacy document can be normalized into real rows.
DELETE FROM credential_documents
WHERE uploaded_by = 'migration-v20261204'
  AND file_name = 'migrated-legacy-evidence'
  AND media_id IS NULL;

-- Parse each legacy evidence_refs JSON element (or legacy comma-separated string) into real credential_documents rows,
-- preserving media_id, object_key, bucket, file_name, content_type, and file_size.
DO $$
DECLARE
    rec RECORD;
    v_parsed JSONB;
    v_elem JSONB;
    v_raw TEXT;
    v_raw_media TEXT;
    v_media_id UUID;
    v_object_key VARCHAR(500);
    v_bucket VARCHAR(120);
    v_file_name VARCHAR(255);
    v_content_type VARCHAR(120);
    v_raw_size TEXT;
    v_file_size BIGINT;
    v_created_at TIMESTAMPTZ;
    v_ref TEXT;
BEGIN
    FOR rec IN
        SELECT DISTINCT ON (c.id)
            c.id AS credential_id,
            pcq.evidence_refs,
            COALESCE(pcq.updated_at, pcq.created_at, NOW()) AS doc_created_at
        FROM provider_category_qualifications pcq
        JOIN service_categories sc ON UPPER(sc.code) = UPPER(pcq.category)
        JOIN category_requirements cr ON cr.category_id = sc.id AND cr.target_scope = 'ORGANIZATION'
        JOIN credentials c
          ON c.owner_type = 'ORGANIZATION'
         AND c.owner_id = pcq.provider_id
         AND c.credential_type_id = cr.credential_type_id
        WHERE BTRIM(COALESCE(pcq.evidence_refs, '')) NOT IN ('', '[]')
          AND NOT EXISTS (
              SELECT 1 FROM credential_documents cd WHERE cd.credential_id = c.id
          )
        ORDER BY c.id, pcq.updated_at DESC NULLS LAST, pcq.created_at DESC NULLS LAST
    LOOP
        v_raw := BTRIM(rec.evidence_refs);
        v_created_at := rec.doc_created_at;
        v_parsed := NULL;

        IF LEFT(v_raw, 1) IN ('[', '{') THEN
            BEGIN
                v_parsed := v_raw::jsonb;
            EXCEPTION WHEN OTHERS THEN
                v_parsed := NULL;
            END;
        END IF;

        IF v_parsed IS NOT NULL AND jsonb_typeof(v_parsed) IN ('array', 'object') THEN
            IF jsonb_typeof(v_parsed) = 'object' THEN
                v_parsed := jsonb_build_array(v_parsed);
            END IF;

            FOR v_elem IN SELECT value FROM jsonb_array_elements(v_parsed)
            LOOP
                CONTINUE WHEN jsonb_typeof(v_elem) <> 'object';

                v_raw_media := COALESCE(
                    NULLIF(BTRIM(v_elem->>'mediaId'), ''),
                    NULLIF(BTRIM(v_elem->>'uploadId'), '')
                );
                v_media_id := NULL;
                IF v_raw_media IS NOT NULL THEN
                    BEGIN
                        v_media_id := v_raw_media::uuid;
                    EXCEPTION WHEN OTHERS THEN
                        v_media_id := NULL;
                    END;
                END IF;

                v_object_key := LEFT(NULLIF(BTRIM(v_elem->>'objectKey'), ''), 500);
                CONTINUE WHEN v_media_id IS NULL AND v_object_key IS NULL;

                v_bucket := LEFT(NULLIF(BTRIM(v_elem->>'bucket'), ''), 120);
                v_file_name := LEFT(
                    COALESCE(
                        NULLIF(BTRIM(v_elem->>'fileName'), ''),
                        NULLIF(regexp_replace(COALESCE(v_object_key, ''), '^.*/', ''), ''),
                        'legacy-evidence'
                    ),
                    255
                );
                v_content_type := LEFT(
                    COALESCE(
                        NULLIF(BTRIM(v_elem->>'contentType'), ''),
                        NULLIF(BTRIM(v_elem->>'mimeType'), '')
                    ),
                    120
                );
                v_raw_size := COALESCE(
                    NULLIF(BTRIM(v_elem->>'sizeBytes'), ''),
                    NULLIF(BTRIM(v_elem->>'fileSize'), '')
                );
                v_file_size := NULL;
                IF v_raw_size IS NOT NULL THEN
                    BEGIN
                        v_file_size := v_raw_size::bigint;
                    EXCEPTION WHEN OTHERS THEN
                        v_file_size := NULL;
                    END;
                END IF;

                INSERT INTO credential_documents (
                    id, credential_id, media_id, object_key, bucket, file_name,
                    content_type, file_size, uploaded_by, created_at
                ) VALUES (
                    gen_random_uuid(), rec.credential_id, v_media_id, v_object_key,
                    v_bucket, v_file_name, v_content_type, v_file_size,
                    'migration-v20261204', v_created_at
                );
            END LOOP;
        ELSE
            FOR v_ref IN
                SELECT BTRIM(val)
                FROM regexp_split_to_table(v_raw, '\s*,\s*') AS val
                WHERE BTRIM(val) <> ''
            LOOP
                v_object_key := LEFT(v_ref, 500);
                v_file_name := LEFT(
                    COALESCE(
                        NULLIF(regexp_replace(v_object_key, '^.*/', ''), ''),
                        'legacy-evidence'
                    ),
                    255
                );
                INSERT INTO credential_documents (
                    id, credential_id, object_key, bucket, file_name, uploaded_by, created_at
                ) VALUES (
                    gen_random_uuid(), rec.credential_id, v_object_key,
                    'organization-evidence', v_file_name, 'migration-v20261204', v_created_at
                );
            END LOOP;
        END IF;
    END LOOP;
END $$;

INSERT INTO credential_history (
    id, credential_id, owner_type, owner_id, credential_type_id, event_type, status,
    certificate_number, issued_by, issued_at, expires_at, reason, actor_id, documents_json, occurred_at
)
SELECT
    c.id,
    c.id,
    c.owner_type,
    c.owner_id,
    c.credential_type_id,
    CASE WHEN c.status IN ('VERIFIED', 'REJECTED', 'REVOKED') THEN c.status ELSE 'SUBMITTED' END,
    c.status,
    c.certificate_number,
    c.issued_by,
    c.issued_at,
    c.expires_at,
    c.rejection_reason,
    COALESCE(NULLIF(BTRIM(c.verified_by), ''), NULLIF(BTRIM(c.updated_by), ''), 'migration-v20261204'),
    COALESCE((
        SELECT jsonb_agg(jsonb_build_object(
            'id', cd.id,
            'mediaId', cd.media_id,
            'objectKey', cd.object_key,
            'bucket', cd.bucket,
            'fileName', cd.file_name,
            'contentType', cd.content_type,
            'fileSize', cd.file_size
        ) ORDER BY cd.created_at ASC, cd.id ASC)::text
        FROM credential_documents cd
        WHERE cd.credential_id = c.id
    ), '[]'),
    COALESCE(c.verified_at, c.updated_at, c.created_at, NOW())
FROM credentials c
WHERE NOT EXISTS (
    SELECT 1 FROM credential_history ch WHERE ch.credential_id = c.id
)
ON CONFLICT DO NOTHING;
