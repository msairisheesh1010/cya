package db.migration;

import com.cya.adapters.SourceType;
import com.cya.pipeline.LocationConfidenceBackfill;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Backfills jobs.location_confidence (added in V3) by re-running the location parser on location_raw,
 * then makes the column NOT NULL. Java rather than SQL because the parser's rules live in Java.
 * Runs in Flyway's transaction: either every row is filled and the constraint added, or nothing changes.
 */
public class V4__backfill_location_confidence extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        Connection conn = context.getConnection();
        var backfill = new LocationConfidenceBackfill();

        try (Statement select = conn.createStatement();
             ResultSet rs = select.executeQuery("""
                     SELECT j.id, j.location_raw, s.source_type
                     FROM jobs j JOIN company_sources s ON s.id = j.source_id
                     WHERE j.location_confidence IS NULL
                     """);
             PreparedStatement update = conn.prepareStatement(
                     "UPDATE jobs SET location_confidence = ? WHERE id = ?")) {
            int pending = 0;
            while (rs.next()) {
                SourceType type = SourceType.valueOf(rs.getString(3));
                update.setString(1, backfill.infer(rs.getString(2), type).name());
                update.setLong(2, rs.getLong(1));
                update.addBatch();
                if (++pending % 500 == 0) update.executeBatch();
            }
            update.executeBatch();
        }

        try (Statement ddl = conn.createStatement()) {
            ddl.execute("ALTER TABLE jobs ALTER COLUMN location_confidence SET NOT NULL");
        }
    }
}
