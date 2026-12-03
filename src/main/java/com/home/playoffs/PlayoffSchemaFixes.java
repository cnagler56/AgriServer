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
            // Rows from before options were added are all shares.
            for (String table : new String[] { "playoff_orders", "playoff_trades", "playoff_positions", "playoff_settlements" }) {
                int n = jdbc.update("UPDATE " + table + " SET instrument = 'S' WHERE instrument IS NULL OR instrument = ''");
                if (n > 0) log.info("[PLAYOFFS] Marked {} old rows in {} as shares", n, table);
            }
        } catch (Exception e) {
            log.warn("[PLAYOFFS] Schema fix-up failed: {}", e.getMessage());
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
