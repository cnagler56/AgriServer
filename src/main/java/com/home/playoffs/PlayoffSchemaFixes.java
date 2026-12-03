package com.home.playoffs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Schema changes that Hibernate's ddl-auto=update can't make by itself. Each
 * step checks first, so it's safe to run on every start.
 */
@Component
public class PlayoffSchemaFixes implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PlayoffSchemaFixes.class);

    private final JdbcTemplate jdbc;

    public PlayoffSchemaFixes(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            // Positions used to be one row per player and team. With options a player
            // can hold shares and several contracts in the same team, so the old unique
            // index (player, team) has to go; the new one includes the instrument.
            dropIndexIfPresent("playoff_positions", "idx_playoff_positions_player_team");
            // Hibernate made the notification event a MySQL enum, which it never widens,
            // so new kinds of notification would fail to save. Make it plain text.
            enumToVarchar("playoff_notifications", "event", 10);
            // Rows from before options were added are all shares.
            for (String table : new String[] { "playoff_orders", "playoff_trades", "playoff_positions", "playoff_settlements" }) {
                int n = jdbc.update("UPDATE " + table + " SET instrument = 'S' WHERE instrument IS NULL OR instrument = ''");
                if (n > 0) log.info("[PLAYOFFS] Marked {} old rows in {} as shares", n, table);
            }
        } catch (Exception e) {
            log.warn("[PLAYOFFS] Schema fix-up failed: {}", e.getMessage());
        }
    }

    private void enumToVarchar(String table, String column, int length) {
        String type = jdbc.query(
            "SELECT data_type FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?",
            rs -> rs.next() ? rs.getString(1) : null, table, column);
        if ("enum".equalsIgnoreCase(type)) {
            jdbc.execute("ALTER TABLE " + table + " MODIFY " + column + " varchar(" + length + ") not null");
            log.info("[PLAYOFFS] Changed {}.{} from enum to varchar", table, column);
        }
    }

    private void dropIndexIfPresent(String table, String index) {
        Integer n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?",
            Integer.class, table, index);
        if (n != null && n > 0) {
            jdbc.execute("DROP INDEX " + index + " ON " + table);
            log.info("[PLAYOFFS] Dropped old index {} on {}", index, table);
        }
    }
}
