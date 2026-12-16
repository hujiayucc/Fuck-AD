package com.hujiayucc.hook.autoskip;

import androidx.annotation.NonNull;
import androidx.room.*;
import java.util.List;

/** Stored only in the app's private directory. No accessibility text or screenshots. */
@Database(entities = {ActivityLedger.Event.class, ActivityLedger.Day.class}, version = 1, exportSchema = false)
public abstract class ActivityLedger extends RoomDatabase {
    @Entity(tableName = "events", indices = @Index("time"))
    public static class Event {
        @PrimaryKey @NonNull public String key = "";
        public long time;
        @NonNull public String body = "";
    }

    @Entity(tableName = "totals", primaryKeys = {"day", "app", "kind"})
    public static class Day {
        public long day;
        @NonNull public String app = "";
        public int kind;
        public long count;
    }

    @Dao
    public interface Queries {
        @Insert(onConflict = OnConflictStrategy.IGNORE) long add(Event row);
        @Query("SELECT body FROM events WHERE time >= :since ORDER BY time DESC, rowid DESC LIMIT :limit")
        List<String> recent(long since, int limit);
        @Query("DELETE FROM events WHERE time < :since") void purge(long since);
        @Query("DELETE FROM events") void clearLogs();
        @Query("DELETE FROM totals") void clearCounts();
        @Insert(onConflict = OnConflictStrategy.IGNORE) long seed(Day row);
        @Query("UPDATE totals SET count=count+1 WHERE day=:day AND app=:app AND kind=:kind")
        void increment(long day, String app, int kind);
        @Query("SELECT COALESCE(SUM(count),0) FROM totals WHERE kind=:kind") long total(int kind);
        @Query("SELECT day, '' AS app, kind, SUM(count) AS count FROM totals WHERE day>=:since GROUP BY day,kind")
        List<Day> series(long since);
        @Query("SELECT 0 AS day,app,kind,SUM(count) AS count FROM totals WHERE day>=:since AND kind=:kind GROUP BY app ORDER BY count DESC LIMIT 10")
        List<Day> ranking(long since, int kind);
    }
    public abstract Queries queries();
}
