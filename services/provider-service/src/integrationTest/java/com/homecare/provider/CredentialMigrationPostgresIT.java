package com.homecare.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
class CredentialMigrationPostgresIT {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Test
    void migratesLegacyEvidenceJsonObjectsAndLegacyStringsIntoRealCredentialDocuments() throws Exception {
        UUID providerMulti = UUID.randomUUID();
        UUID providerLegacyStr = UUID.randomUUID();
        UUID providerEmpty = UUID.randomUUID();
        UUID mediaId1 = UUID.randomUUID();
        UUID mediaId2 = UUID.randomUUID();
        UUID mediaId3 = UUID.randomUUID();

        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;");
                st.execute("""
                        CREATE TABLE provider_category_qualifications (
                            id UUID PRIMARY KEY,
                            provider_id UUID NOT NULL,
                            category VARCHAR(50) NOT NULL,
                            status VARCHAR(30) NOT NULL,
                            evidence_refs TEXT NOT NULL DEFAULT '[]',
                            reason VARCHAR(1000),
                            verified_by VARCHAR(255),
                            verified_at TIMESTAMPTZ,
                            created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                        )
                        """);
            }

            ScriptUtils.executeSqlScript(
                    conn, new ClassPathResource("db/migration/V20261203_01__service_categories.sql"));

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO provider_category_qualifications (
                        id, provider_id, category, status, evidence_refs, reason
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """)) {
                // 1. Multi-file JSON array with full media metadata
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, providerMulti);
                ps.setString(3, "ELECTRICAL_REPAIR");
                ps.setString(4, "VERIFIED");
                ps.setString(5, """
                        [
                          {"mediaId":"%s","objectKey":"orgs/p1/elec-front.pdf","bucket":"private-docs","fileName":"elec-front.pdf","contentType":"application/pdf","sizeBytes":20480},
                          {"uploadId":"%s","objectKey":"orgs/p1/elec-back.png","bucket":"private-docs","fileName":"elec-back.png","mimeType":"image/png","fileSize":10240}
                        ]
                        """.formatted(mediaId1, mediaId2));
                ps.setString(6, null);
                ps.executeUpdate();

                // 2. Single JSON object & plain legacy objectKey string (REJECTED keeps status & reason)
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, providerLegacyStr);
                ps.setString(3, "AC_REPAIR_INSTALL");
                ps.setString(4, "REJECTED");
                ps.setString(5, "organizations/p2/old-license.pdf");
                ps.setString(6, "Ảnh mờ");
                ps.executeUpdate();

                // 3. Single JSON object with uploadId
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, providerLegacyStr);
                ps.setString(3, "WATER_HEATER_GAS");
                ps.setString(4, "REVOKED");
                ps.setString(5, """
                        {"uploadId":"%s","objectKey":"orgs/p2/gas.pdf","bucket":"private-docs","fileName":"gas.pdf","contentType":"application/pdf","sizeBytes":5120}
                        """.formatted(mediaId3));
                ps.setString(6, "Hết hiệu lực");
                ps.executeUpdate();

                // 4. Empty evidence_refs must NOT create credentials
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, providerEmpty);
                ps.setString(3, "ELECTRICAL_REPAIR");
                ps.setString(4, "VERIFIED");
                ps.setString(5, "[]");
                ps.setString(6, null);
                ps.executeUpdate();
            }

            Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration")
                    .baselineOnMigrate(true)
                    .baselineVersion("20261203.01")
                    .target("20261204.03")
                    .load()
                    .migrate();

            try (Statement st = conn.createStatement()) {
                ResultSet emptyCreds = st.executeQuery(
                        "SELECT COUNT(*) FROM credentials WHERE owner_id = '" + providerEmpty + "'");
                assertThat(emptyCreds.next()).isTrue();
                assertThat(emptyCreds.getInt(1)).isZero();

                List<String> multiDocs = new ArrayList<>();
                ResultSet rsMulti = st.executeQuery("""
                        SELECT cd.media_id, cd.object_key, cd.bucket, cd.file_name, cd.content_type, cd.file_size, c.status
                        FROM credential_documents cd
                        JOIN credentials c ON c.id = cd.credential_id
                        WHERE c.owner_id = '%s'
                        ORDER BY cd.file_name ASC
                        """.formatted(providerMulti));
                while (rsMulti.next()) {
                    assertThat(rsMulti.getString("status")).isEqualTo("PENDING");
                    assertThat(rsMulti.getString("object_key")).doesNotContain("[");
                    multiDocs.add(rsMulti.getObject("media_id") + "|" + rsMulti.getString("object_key")
                            + "|" + rsMulti.getString("bucket") + "|" + rsMulti.getString("file_name")
                            + "|" + rsMulti.getString("content_type") + "|" + rsMulti.getLong("file_size"));
                }
                assertThat(multiDocs).containsExactly(
                        mediaId2 + "|orgs/p1/elec-back.png|private-docs|elec-back.png|image/png|10240",
                        mediaId1 + "|orgs/p1/elec-front.pdf|private-docs|elec-front.pdf|application/pdf|20480");

                ResultSet rsLegacy = st.executeQuery("""
                        SELECT cd.object_key, cd.bucket, cd.file_name, c.status, c.rejection_reason
                        FROM credential_documents cd
                        JOIN credentials c ON c.id = cd.credential_id
                        WHERE c.owner_id = '%s' AND c.status = 'REJECTED'
                        """.formatted(providerLegacyStr));
                assertThat(rsLegacy.next()).isTrue();
                assertThat(rsLegacy.getString("object_key")).isEqualTo("organizations/p2/old-license.pdf");
                assertThat(rsLegacy.getString("bucket")).isEqualTo("organization-evidence");
                assertThat(rsLegacy.getString("file_name")).isEqualTo("old-license.pdf");
                assertThat(rsLegacy.getString("rejection_reason")).isEqualTo("Ảnh mờ");

                ResultSet rsSingleJson = st.executeQuery("""
                        SELECT cd.media_id, cd.object_key, cd.file_name, cd.file_size, c.status
                        FROM credential_documents cd
                        JOIN credentials c ON c.id = cd.credential_id
                        WHERE c.owner_id = '%s' AND c.status = 'REVOKED'
                        """.formatted(providerLegacyStr));
                assertThat(rsSingleJson.next()).isTrue();
                assertThat(rsSingleJson.getObject("media_id")).isEqualTo(mediaId3);
                assertThat(rsSingleJson.getString("object_key")).isEqualTo("orgs/p2/gas.pdf");
                assertThat(rsSingleJson.getString("file_name")).isEqualTo("gas.pdf");
                assertThat(rsSingleJson.getLong("file_size")).isEqualTo(5120L);

                ResultSet rsHistory = st.executeQuery(
                        "SELECT COUNT(*) FROM credential_history WHERE owner_id = '" + providerMulti + "'");
                assertThat(rsHistory.next()).isTrue();
                assertThat(rsHistory.getInt(1)).isEqualTo(1);
            }
        }
    }

    @Test
    void upgradesFromExactAppliedV20261204_01WithoutChecksumMismatchAndBackfillsHistory() throws Exception {
        UUID providerMulti = UUID.randomUUID();
        UUID providerComma = UUID.randomUUID();
        UUID mediaId1 = UUID.randomUUID();
        UUID mediaId2 = UUID.randomUUID();

        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;");
                st.execute("""
                        CREATE TABLE provider_category_qualifications (
                            id UUID PRIMARY KEY,
                            provider_id UUID NOT NULL,
                            category VARCHAR(50) NOT NULL,
                            status VARCHAR(30) NOT NULL,
                            evidence_refs TEXT NOT NULL DEFAULT '[]',
                            reason VARCHAR(1000),
                            verified_by VARCHAR(255),
                            verified_at TIMESTAMPTZ,
                            created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                            updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                        )
                        """);
            }

            ScriptUtils.executeSqlScript(
                    conn, new ClassPathResource("db/migration/V20261203_01__service_categories.sql"));

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO provider_category_qualifications (
                        id, provider_id, category, status, evidence_refs, reason
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """)) {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, providerMulti);
                ps.setString(3, "ELECTRICAL_REPAIR");
                ps.setString(4, "VERIFIED");
                ps.setString(5, """
                        [
                          {"mediaId":"%s","objectKey":"orgs/up1/a.pdf","bucket":"private-docs","fileName":"a.pdf","contentType":"application/pdf","sizeBytes":1111},
                          {"mediaId":"%s","objectKey":"orgs/up1/b.png","bucket":"private-docs","fileName":"b.png","contentType":"image/png","sizeBytes":2222}
                        ]
                        """.formatted(mediaId1, mediaId2));
                ps.setString(6, null);
                ps.executeUpdate();

                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, providerComma);
                ps.setString(3, "AC_REPAIR_INSTALL");
                ps.setString(4, "REJECTED");
                ps.setString(5, "organizations/up2/doc1.pdf, organizations/up2/doc2.pdf");
                ps.setString(6, "Thiếu trang");
                ps.executeUpdate();
            }

            // Step 1: Simulate existing DB stopping at previously applied 20261204.01
            Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration")
                    .baselineOnMigrate(true)
                    .baselineVersion("20261203.01")
                    .target("20261204.01")
                    .load()
                    .migrate();

            try (Statement st = conn.createStatement()) {
                ResultSet rsChecksum = st.executeQuery(
                        "SELECT checksum FROM flyway_schema_history WHERE version = '20261204.01'");
                assertThat(rsChecksum.next()).isTrue();
                assertThat(rsChecksum.getInt("checksum")).isEqualTo(-1433048348);

                ResultSet rsPlaceholder = st.executeQuery(
                        "SELECT COUNT(*) FROM credential_documents WHERE file_name = 'migrated-legacy-evidence'");
                assertThat(rsPlaceholder.next()).isTrue();
                assertThat(rsPlaceholder.getInt(1)).isEqualTo(2);
            }

            // Step 2: Upgrade cleanly through credential migrations (V20261204_02..03) with Flyway validation active (NO repair)
            Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .locations("classpath:db/migration")
                    .target("20261204.03")
                    .load()
                    .migrate();

            try (Statement st = conn.createStatement()) {
                ResultSet rsPlaceholderAfter = st.executeQuery(
                        "SELECT COUNT(*) FROM credential_documents WHERE file_name = 'migrated-legacy-evidence'");
                assertThat(rsPlaceholderAfter.next()).isTrue();
                assertThat(rsPlaceholderAfter.getInt(1)).isZero();

                ResultSet rsDocs = st.executeQuery("""
                        SELECT cd.media_id, cd.object_key, cd.bucket, cd.file_name
                        FROM credential_documents cd
                        JOIN credentials c ON c.id = cd.credential_id
                        WHERE c.owner_id = '%s'
                        ORDER BY cd.file_name ASC
                        """.formatted(providerMulti));
                List<String> actual = new ArrayList<>();
                while (rsDocs.next()) {
                    actual.add(rsDocs.getObject("media_id") + "|" + rsDocs.getString("object_key")
                            + "|" + rsDocs.getString("bucket") + "|" + rsDocs.getString("file_name"));
                }
                assertThat(actual).containsExactly(
                        mediaId1 + "|orgs/up1/a.pdf|private-docs|a.pdf",
                        mediaId2 + "|orgs/up1/b.png|private-docs|b.png");

                ResultSet rsComma = st.executeQuery("""
                        SELECT cd.object_key, cd.bucket
                        FROM credential_documents cd
                        JOIN credentials c ON c.id = cd.credential_id
                        WHERE c.owner_id = '%s'
                        ORDER BY cd.object_key ASC
                        """.formatted(providerComma));
                List<String> commaKeys = new ArrayList<>();
                while (rsComma.next()) {
                    commaKeys.add(rsComma.getString("object_key") + "|" + rsComma.getString("bucket"));
                }
                assertThat(commaKeys).containsExactly(
                        "organizations/up2/doc1.pdf|organization-evidence",
                        "organizations/up2/doc2.pdf|organization-evidence");

                ResultSet rsHistory = st.executeQuery(
                        "SELECT COUNT(*) FROM credential_history WHERE owner_id IN ('" + providerMulti + "', '" + providerComma + "')");
                assertThat(rsHistory.next()).isTrue();
                assertThat(rsHistory.getInt(1)).isEqualTo(2);

                ResultSet rsPolicyVersion = st.executeQuery(
                        "SELECT COUNT(*) FROM service_categories WHERE policy_version >= 1 AND version >= 0");
                assertThat(rsPolicyVersion.next()).isTrue();
                assertThat(rsPolicyVersion.getInt(1)).isGreaterThanOrEqualTo(6);

                ResultSet rsCredColumns = st.executeQuery(
                        "SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'credentials' "
                                + "AND column_name IN ('renewal_reminder_stage', 'expired_notified_at')");
                assertThat(rsCredColumns.next()).isTrue();
                assertThat(rsCredColumns.getInt(1)).isEqualTo(2);
            }
        }
    }
}
