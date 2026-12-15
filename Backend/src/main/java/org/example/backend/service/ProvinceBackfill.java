package org.example.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/**
 * Fills loan_applications.province (V24) for rows saved before it existed, by
 * decrypting their answers. Owner, 2026-12-15. Runs at every startup but only
 * touches rows where province is still NULL, so once done it costs one query.
 * Rows that give no province (or can't be read) stay NULL: "no province".
 * Logs counts only, never a person's data.
 */
@Service
public class ProvinceBackfill {

    private static final Logger log = LoggerFactory.getLogger(ProvinceBackfill.class);
    static final int BATCH = 500;
    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {
    };

    private final JdbcTemplate db;
    private final EncryptionService encryption;
    private final ObjectMapper objectMapper;

    public ProvinceBackfill(JdbcTemplate db, EncryptionService encryption, ObjectMapper objectMapper) {
        this.db = db;
        this.encryption = encryption;
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        try {
            int[] result = fill();
            if (result[0] > 0 || result[1] > 0) {
                log.info("Province backfill: {} filled, {} left with no province", result[0], result[1]);
            }
        } catch (RuntimeException e) {
            // Never stop the server for this: the lists still work, old rows just show as "no province".
            log.error("Province backfill stopped: {}", e.getClass().getSimpleName());
        }
    }

    /** @return {filled, left with no province} */
    public int[] fill() {
        int filled = 0;
        int empty = 0;
        long after = 0;
        while (true) {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT id, answers FROM loan_applications WHERE province IS NULL AND id > ? ORDER BY id LIMIT ?",
                    after, BATCH);
            if (rows.isEmpty()) break;
            for (Map<String, Object> row : rows) {
                long id = ((Number) row.get("id")).longValue();
                after = id;
                String code = provinceIn((String) row.get("answers"));
                if (code == null) {
                    empty++;
                    continue;
                }
                // "province IS NULL" again: a step 1 saved meanwhile wins.
                filled += db.update("UPDATE loan_applications SET province = ? WHERE id = ? AND province IS NULL", code, id);
            }
        }
        return new int[] {filled, empty};
    }

    private String provinceIn(String answers) {
        try {
            Map<String, Object> stored = objectMapper.readValue(encryption.decrypt(answers), JSON_OBJECT);
            return stored.get("data") instanceof Map<?, ?> data ? Provinces.of(data.get("province")) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
