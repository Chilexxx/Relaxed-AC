package dev.relaxedac.bukkit.history;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.alert.AlertManager;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Flag history: every flag of every zone, searchable by player, time and check, kept for
 * {@code history.retention-days}. SQLite (one file per server) or MySQL/MariaDB (one database for the
 * whole network). Nothing here ever runs on a game or Netty thread: flags are queued, merged
 * (same player + check + type within 3 s becomes one row with a count) and written in batches once a
 * second; a per-day summary table keeps "who flagged in the last N days" instant even with millions of
 * rows; old rows are deleted in small chunks once an hour.
 */
public final class FlagStore {
    public record Row(long time, String server, UUID uuid, String name, String check, String type, String category,
                      double vl, int merged, String details, int ping, boolean bedrock, String client, int clientScore,
                      AlertManager.Place place, Review review) {
    }

    /** A staff member's mark on a flag: {@link #LOOKING} (someone is on it) or {@link #HANDLED}; null = not reviewed yet. */
    public record Review(String status, String staff, long at) {
    }

    public static final String LOOKING = "looking", HANDLED = "handled";

    /** {@code open}: flags nobody has marked yet; {@code looking}: flags someone is looking into. */
    public record PlayerSummary(UUID uuid, String name, int flags, long lastTime, String lastServer, String topCheck,
                                String client, boolean bedrock, int open, int looking) {
    }

    public record CheckSummary(String check, int flags, double maxVl, long lastTime, int open, int looking) {
    }

    private final RelaxedAC plugin;
    private final boolean mysql;
    private final String url, user, password;
    private final int retentionDays;
    private final LinkedBlockingQueue<AlertManager.Flag> queue = new LinkedBlockingQueue<>(200_000);
    private final ScheduledExecutorService writer;
    private final ExecutorService readers;
    private volatile boolean enabled;
    private Connection writeConn;
    private Row pending; // merge window

    public FlagStore(RelaxedAC plugin) {
        this.plugin = plugin;
        var c = plugin.getConfig();
        this.mysql = c.getString("history.type", "sqlite").equalsIgnoreCase("mysql");
        this.retentionDays = Math.max(1, c.getInt("history.retention-days", 30));
        if (mysql) {
            this.url = "jdbc:mysql://" + c.getString("history.mysql.host", "localhost") + ":" + c.getInt("history.mysql.port", 3306)
                    + "/" + c.getString("history.mysql.database", "relaxedac") + "?useSSL=" + c.getBoolean("history.mysql.ssl", false)
                    + "&allowPublicKeyRetrieval=true&rewriteBatchedStatements=true";
            this.user = c.getString("history.mysql.user", "relaxedac");
            this.password = c.getString("history.mysql.password", "");
        } else {
            File f = new File(plugin.getDataFolder(), c.getString("history.sqlite-file", "history.db"));
            this.url = "jdbc:sqlite:" + f.getAbsolutePath();
            this.user = null;
            this.password = null;
        }
        this.writer = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "RelaxedAC-History-Writer"));
        this.readers = Executors.newFixedThreadPool(2, r -> daemon(r, "RelaxedAC-History-Reader"));
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public void start() {
        if (!plugin.getConfig().getBoolean("history.enabled", true)) return;
        writer.execute(() -> {
            try {
                if (mysql) Class.forName("com.mysql.cj.jdbc.Driver");
                else Class.forName("org.sqlite.JDBC");
            } catch (ClassNotFoundException e) {
                plugin.getLogger().warning("Flag history disabled: no " + (mysql ? "MySQL" : "SQLite") + " driver on this server");
                return;
            }
            try {
                writeConn = open();
                createTables(writeConn);
                enabled = true;
                plugin.getLogger().info("Flag history: " + (mysql ? "MySQL" : "SQLite") + ", keeping " + retentionDays + " days");
            } catch (SQLException e) {
                plugin.getLogger().warning("Flag history disabled: " + e.getMessage());
            } catch (Throwable t) {
                // a native SQLite library that does not load on this platform, say
                plugin.getLogger().warning("Flag history disabled: " + t);
            }
        });
        // an exception escaping a periodic task would cancel it for good: history would silently stop
        writer.scheduleWithFixedDelay(() -> guarded("write", this::flush), 1, 1, TimeUnit.SECONDS);
        writer.scheduleWithFixedDelay(() -> guarded("prune", this::prune), 60, 3600, TimeUnit.SECONDS);
    }

    private long lastTaskError;

    private void guarded(String what, Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            long now = System.currentTimeMillis();
            if (now - lastTaskError > 60_000) {
                lastTaskError = now;
                plugin.getLogger().warning("Flag history " + what + " failed (will retry): " + t);
            }
        }
    }

    /** The settings this store was built from: a reload that changes them needs a new store. */
    public static String settingsKey(org.bukkit.configuration.file.FileConfiguration c) {
        var h = c.getConfigurationSection("history");
        return h == null ? "" : String.valueOf(h.getValues(true));
    }

    private Connection open() throws SQLException {
        Connection c = mysql ? DriverManager.getConnection(url, user, password) : DriverManager.getConnection(url);
        if (!mysql) {
            try (Statement s = c.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("PRAGMA busy_timeout=5000");
            }
        }
        return c;
    }

    private void createTables(Connection c) throws SQLException {
        String id = mysql ? "BIGINT AUTO_INCREMENT PRIMARY KEY" : "INTEGER PRIMARY KEY AUTOINCREMENT";
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS rac_flags (id " + id + ", time BIGINT NOT NULL, server VARCHAR(48), uuid CHAR(36) NOT NULL,"
                    + " name VARCHAR(16), check_name VARCHAR(32), type VARCHAR(48), category VARCHAR(16), vl DOUBLE, merged INT,"
                    + " details VARCHAR(512), ping INT, bedrock INT, client VARCHAR(160), client_score INT,"
                    + " world VARCHAR(64), x DOUBLE, y DOUBLE, z DOUBLE)");
            s.execute("CREATE TABLE IF NOT EXISTS rac_daily (day INT NOT NULL, uuid CHAR(36) NOT NULL, check_name VARCHAR(32) NOT NULL,"
                    + " name VARCHAR(16), flags INT, max_vl DOUBLE, last_time BIGINT, last_server VARCHAR(48), client VARCHAR(160),"
                    + " bedrock INT, PRIMARY KEY (day, uuid, check_name))");
            s.execute("CREATE TABLE IF NOT EXISTS rac_verdicts (time BIGINT, uuid CHAR(36), name VARCHAR(16), verdict VARCHAR(16), staff VARCHAR(32))");
            // staff marks on flags, by the flag's player and time (shared by every server of a network on MySQL)
            s.execute("CREATE TABLE IF NOT EXISTS rac_reviews (uuid CHAR(36) NOT NULL, time BIGINT NOT NULL, status VARCHAR(16),"
                    + " staff VARCHAR(32), at BIGINT, PRIMARY KEY (uuid, time))");
            // a database from before flags had a place
            for (String column : new String[]{"world VARCHAR(64)", "x DOUBLE", "y DOUBLE", "z DOUBLE"}) {
                try {
                    s.execute("ALTER TABLE rac_flags ADD COLUMN " + column);
                } catch (SQLException ignored) {
                    // already there
                }
            }
            index(s, "rac_flags_uuid_time", "rac_flags", "uuid, time");
            index(s, "rac_flags_time", "rac_flags", "time");
            index(s, "rac_flags_name", "rac_flags", "name");
            index(s, "rac_daily_uuid", "rac_daily", "uuid, day");
            index(s, "rac_daily_last", "rac_daily", "day, last_time");
        }
    }

    private void index(Statement s, String name, String table, String cols) throws SQLException {
        if (mysql) {
            try {
                s.execute("CREATE INDEX " + name + " ON " + table + " (" + cols + ")");
            } catch (SQLException ignored) {
                // already exists
            }
        } else {
            s.execute("CREATE INDEX IF NOT EXISTS " + name + " ON " + table + " (" + cols + ")");
        }
    }

    /** Queue a flag (any thread, never blocks; drops only if 200k flags are waiting). */
    public void record(AlertManager.Flag f) {
        // only while the store is running: otherwise nothing would ever drain the queue
        if (!enabled || !plugin.historyOn()) return;
        queue.offer(f);
    }

    private void flush() {
        if (!enabled) return;
        if (queue.isEmpty()) {
            // a quiet server: the held row of the last burst still goes out once its merge window has passed
            if (pending == null || System.currentTimeMillis() - pending.time() < 3000) return;
        }
        List<AlertManager.Flag> batch = new ArrayList<>(Math.min(queue.size(), 5000));
        queue.drainTo(batch, 5000);
        List<Row> rows = new ArrayList<>(batch.size());
        String server = plugin.network().zoneName();
        for (AlertManager.Flag f : batch) {
            Row r = new Row(f.time(), server, f.uuid(), f.name(), f.check(), f.type(), f.category(), f.vl(), 1,
                    trim(f.details(), 512), f.ping(), f.bedrock(), trim(f.client(), 160), f.clientScore(), f.place(), null);
            if (pending != null && pending.uuid().equals(r.uuid()) && pending.check().equals(r.check())
                    && pending.type().equals(r.type()) && r.time() - pending.time() < 3000) {
                pending = new Row(pending.time(), pending.server(), pending.uuid(), pending.name(), pending.check(), pending.type(),
                        pending.category(), Math.max(pending.vl(), r.vl()), pending.merged() + 1, r.details(), r.ping(),
                        r.bedrock(), r.client(), r.clientScore(), r.place(), null);
            } else {
                if (pending != null) rows.add(pending);
                pending = r;
            }
        }
        if (pending != null && System.currentTimeMillis() - pending.time() >= 3000) {
            rows.add(pending);
            pending = null;
        }
        if (rows.isEmpty()) return;
        try {
            write(rows);
        } catch (SQLException e) {
            plugin.getLogger().warning("Flag history write failed (" + rows.size() + " rows): " + e.getMessage());
            try {
                writeConn.close();
            } catch (SQLException ignored) {
            }
            try {
                writeConn = open();
            } catch (SQLException ignored) {
            }
        }
    }

    private void write(List<Row> rows) throws SQLException {
        Connection c = writeConn;
        c.setAutoCommit(false);
        try (PreparedStatement ins = c.prepareStatement("INSERT INTO rac_flags (time, server, uuid, name, check_name, type, category, vl,"
                + " merged, details, ping, bedrock, client, client_score, world, x, y, z) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
             PreparedStatement day = c.prepareStatement(mysql
                     ? "INSERT INTO rac_daily (day, uuid, check_name, name, flags, max_vl, last_time, last_server, client, bedrock)"
                     + " VALUES (?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE flags = flags + VALUES(flags),"
                     + " max_vl = GREATEST(max_vl, VALUES(max_vl)), last_time = VALUES(last_time), last_server = VALUES(last_server),"
                     + " name = VALUES(name), client = VALUES(client), bedrock = VALUES(bedrock)"
                     : "INSERT INTO rac_daily (day, uuid, check_name, name, flags, max_vl, last_time, last_server, client, bedrock)"
                     + " VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT(day, uuid, check_name) DO UPDATE SET flags = flags + excluded.flags,"
                     + " max_vl = MAX(max_vl, excluded.max_vl), last_time = excluded.last_time, last_server = excluded.last_server,"
                     + " name = excluded.name, client = excluded.client, bedrock = excluded.bedrock")) {
            for (Row r : rows) {
                ins.setLong(1, r.time());
                ins.setString(2, r.server());
                ins.setString(3, r.uuid().toString());
                ins.setString(4, r.name());
                ins.setString(5, r.check());
                ins.setString(6, r.type());
                ins.setString(7, r.category());
                ins.setDouble(8, r.vl());
                ins.setInt(9, r.merged());
                ins.setString(10, r.details());
                ins.setInt(11, r.ping());
                ins.setInt(12, r.bedrock() ? 1 : 0);
                ins.setString(13, r.client());
                ins.setInt(14, r.clientScore());
                ins.setString(15, trim(r.place().world(), 64));
                ins.setDouble(16, r.place().x());
                ins.setDouble(17, r.place().y());
                ins.setDouble(18, r.place().z());
                ins.addBatch();
                day.setInt(1, (int) (r.time() / 86_400_000L));
                day.setString(2, r.uuid().toString());
                day.setString(3, r.check());
                day.setString(4, r.name());
                day.setInt(5, r.merged());
                day.setDouble(6, r.vl());
                day.setLong(7, r.time());
                day.setString(8, r.server());
                day.setString(9, r.client());
                day.setInt(10, r.bedrock() ? 1 : 0);
                day.addBatch();
            }
            ins.executeBatch();
            day.executeBatch();
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    private void prune() {
        if (!enabled) return;
        long cutoff = System.currentTimeMillis() - retentionDays * 86_400_000L;
        int cutoffDay = (int) (cutoff / 86_400_000L);
        try {
            int deleted;
            do {
                try (PreparedStatement ps = writeConn.prepareStatement(mysql
                        ? "DELETE FROM rac_flags WHERE time < ? LIMIT 5000"
                        : "DELETE FROM rac_flags WHERE id IN (SELECT id FROM rac_flags WHERE time < ? LIMIT 5000)")) {
                    ps.setLong(1, cutoff);
                    deleted = ps.executeUpdate();
                }
                if (deleted > 0) Thread.sleep(50); // let other writers in
            } while (deleted >= 5000);
            try (PreparedStatement ps = writeConn.prepareStatement("DELETE FROM rac_reviews WHERE time < ?")) {
                ps.setLong(1, cutoff);
                ps.executeUpdate();
            }
            // summaries are tiny: keep them four times longer for long-term overviews
            try (PreparedStatement ps = writeConn.prepareStatement("DELETE FROM rac_daily WHERE day < ?")) {
                ps.setInt(1, cutoffDay - retentionDays * 3);
                ps.executeUpdate();
            }
        } catch (SQLException | InterruptedException e) {
            plugin.getLogger().warning("Flag history pruning failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------------------------------
    // queries (async)
    // ------------------------------------------------------------------------------------------

    private <T> CompletableFuture<T> query(SqlFunction<Connection, T> fn) {
        return CompletableFuture.supplyAsync(() -> {
            if (!enabled) throw new IllegalStateException("flag history is not enabled");
            try (Connection c = open()) {
                return fn.apply(c);
            } catch (SQLException e) {
                throw new IllegalStateException(e.getMessage(), e);
            }
        }, readers);
    }

    @FunctionalInterface
    private interface SqlFunction<A, B> {
        B apply(A a) throws SQLException;
    }

    /** Players who flagged in the last {@code days} days, most recent first, optionally filtered by name. */
    public CompletableFuture<List<PlayerSummary>> flaggedPlayers(int days, String nameFilter, int offset, int limit) {
        int since = (int) (System.currentTimeMillis() / 86_400_000L) - days + 1;
        return query(c -> {
            String sql = "SELECT uuid, MAX(name), SUM(flags), MAX(last_time), MAX(bedrock) FROM rac_daily WHERE day >= ?"
                    + (nameFilter == null ? "" : " AND LOWER(name) LIKE ?")
                    + " GROUP BY uuid ORDER BY MAX(last_time) DESC LIMIT ? OFFSET ?";
            List<PlayerSummary> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                int i = 1;
                ps.setInt(i++, since);
                if (nameFilter != null) ps.setString(i++, "%" + nameFilter.toLowerCase() + "%");
                ps.setInt(i++, limit);
                ps.setInt(i, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID id = UUID.fromString(rs.getString(1));
                        out.add(new PlayerSummary(id, rs.getString(2), rs.getInt(3), rs.getLong(4), null, null, null, rs.getInt(5) != 0, 0, 0));
                    }
                }
            }
            // details for each (top check, last server, last client)
            List<PlayerSummary> full = new ArrayList<>(out.size());
            for (PlayerSummary s : out) {
                String top = null, server = null, client = null;
                try (PreparedStatement ps = c.prepareStatement("SELECT check_name, SUM(flags) FROM rac_daily WHERE uuid = ? AND day >= ?"
                        + " GROUP BY check_name ORDER BY SUM(flags) DESC LIMIT 1")) {
                    ps.setString(1, s.uuid().toString());
                    ps.setInt(2, since);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) top = rs.getString(1);
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("SELECT last_server, client FROM rac_daily WHERE uuid = ? AND day >= ?"
                        + " ORDER BY last_time DESC LIMIT 1")) {
                    ps.setString(1, s.uuid().toString());
                    ps.setInt(2, since);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            server = rs.getString(1);
                            client = rs.getString(2);
                        }
                    }
                }
                int open = 0, looking = 0;
                for (int[] n : reviewCounts(c, s.uuid(), since * 86_400_000L).values()) {
                    open += n[0];
                    looking += n[1];
                }
                full.add(new PlayerSummary(s.uuid(), s.name(), s.flags(), s.lastTime(), server, top, client, s.bedrock(), open, looking));
            }
            return full;
        });
    }

    public CompletableFuture<List<CheckSummary>> checksOf(UUID uuid, int days) {
        int since = (int) (System.currentTimeMillis() / 86_400_000L) - days + 1;
        return query(c -> {
            List<CheckSummary> out = new ArrayList<>();
            java.util.Map<String, int[]> reviews = reviewCounts(c, uuid, since * 86_400_000L);
            try (PreparedStatement ps = c.prepareStatement("SELECT check_name, SUM(flags), MAX(max_vl), MAX(last_time) FROM rac_daily"
                    + " WHERE uuid = ? AND day >= ? GROUP BY check_name ORDER BY SUM(flags) DESC")) {
                ps.setString(1, uuid.toString());
                ps.setInt(2, since);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int[] n = reviews.getOrDefault(rs.getString(1), new int[2]);
                        out.add(new CheckSummary(rs.getString(1), rs.getInt(2), rs.getDouble(3), rs.getLong(4), n[0], n[1]));
                    }
                }
            }
            return out;
        });
    }

    /** Individual flags of a player, newest first; {@code check} may be null for all. */
    public CompletableFuture<List<Row>> history(UUID uuid, int days, String check, int offset, int limit) {
        long since = System.currentTimeMillis() - days * 86_400_000L;
        return query(c -> {
            List<Row> out = new ArrayList<>();
            String sql = "SELECT f.time, f.server, f.name, f.check_name, f.type, f.category, f.vl, f.merged, f.details, f.ping, f.bedrock,"
                    + " f.client, f.client_score, f.world, f.x, f.y, f.z, r.status, r.staff, r.at"
                    + " FROM rac_flags f LEFT JOIN rac_reviews r ON r.uuid = f.uuid AND r.time = f.time"
                    + " WHERE f.uuid = ? AND f.time >= ?" + (check == null ? "" : " AND f.check_name = ?")
                    + " ORDER BY f.time DESC LIMIT ? OFFSET ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                int i = 1;
                ps.setString(i++, uuid.toString());
                ps.setLong(i++, since);
                if (check != null) ps.setString(i++, check);
                ps.setInt(i++, limit);
                ps.setInt(i, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Row(rs.getLong(1), rs.getString(2), uuid, rs.getString(3), rs.getString(4), rs.getString(5),
                                rs.getString(6), rs.getDouble(7), rs.getInt(8), rs.getString(9), rs.getInt(10), rs.getInt(11) != 0,
                                rs.getString(12), rs.getInt(13),
                                new AlertManager.Place(rs.getString(14), rs.getDouble(15), rs.getDouble(16), rs.getDouble(17)),
                                rs.getString(18) == null ? null : new Review(rs.getString(18), rs.getString(19), rs.getLong(20))));
                    }
                }
            }
            return out;
        });
    }

    /** Resolves a player name to the UUID it last flagged with. */
    public CompletableFuture<UUID> lookup(String name) {
        return query(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT uuid FROM rac_daily WHERE LOWER(name) = ? ORDER BY last_time DESC LIMIT 1")) {
                ps.setString(1, name.toLowerCase());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? UUID.fromString(rs.getString(1)) : null;
                }
            }
        });
    }

    /** Per check: {flags nobody marked, flags someone is looking into} of {@code uuid} since {@code since}. */
    /** What staff made of the flags of one stretch (a replay): how many nobody marked, are looked into, are handled, and by whom. */
    public record SpanReview(int open, int looking, int handled, String staff) {
        public boolean any() { return open + looking + handled > 0; }
    }

    /** For each stretch {from, to} (inclusive) of {@code uuid}'s flags, what staff made of them. */
    public CompletableFuture<List<SpanReview>> reviewOf(UUID uuid, List<long[]> spans) {
        return query(c -> {
            List<SpanReview> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT r.status, SUM(f.merged), MAX(r.staff) FROM rac_flags f LEFT JOIN rac_reviews r"
                    + " ON r.uuid = f.uuid AND r.time = f.time WHERE f.uuid = ? AND f.time BETWEEN ? AND ? GROUP BY r.status")) {
                for (long[] span : spans) {
                    ps.setString(1, uuid.toString());
                    ps.setLong(2, span[0]);
                    ps.setLong(3, span[1]);
                    int open = 0, looking = 0, handled = 0;
                    String lookBy = null, handBy = null;
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String st = rs.getString(1);
                            int n = rs.getInt(2);
                            if (st == null) open += n;
                            else if (LOOKING.equals(st)) {
                                looking += n;
                                lookBy = rs.getString(3);
                            } else {
                                handled += n;
                                handBy = rs.getString(3);
                            }
                        }
                    }
                    out.add(new SpanReview(open, looking, handled, looking > 0 ? lookBy : handBy));
                }
            }
            return out;
        });
    }

    private static java.util.Map<String, int[]> reviewCounts(Connection c, UUID uuid, long since) throws SQLException {
        java.util.Map<String, int[]> out = new java.util.HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT f.check_name, r.status, SUM(f.merged) FROM rac_flags f LEFT JOIN rac_reviews r"
                + " ON r.uuid = f.uuid AND r.time = f.time WHERE f.uuid = ? AND f.time >= ? GROUP BY f.check_name, r.status")) {
            ps.setString(1, uuid.toString());
            ps.setLong(2, since);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int[] n = out.computeIfAbsent(rs.getString(1), k -> new int[2]);
                    String st = rs.getString(2);
                    if (st == null) n[0] += rs.getInt(3);
                    else if (LOOKING.equals(st)) n[1] += rs.getInt(3);
                }
            }
        }
        return out;
    }

    /**
     * Marks the flags of {@code uuid} between {@code from} and {@code to} (inclusive) as {@code status}
     * ({@link #LOOKING} or {@link #HANDLED}; null clears the mark). {@code onlyOpen}: leave flags someone already
     * marked alone. Runs on the writer thread, after the flags still waiting there are written, so even a flag
     * of the last seconds is marked. Completes with how many flags changed.
     */
    public CompletableFuture<Integer> mark(UUID uuid, long from, long to, String status, String staff, boolean onlyOpen) {
        CompletableFuture<Integer> done = new CompletableFuture<>();
        writer.execute(() -> {
            if (!enabled) {
                done.completeExceptionally(new IllegalStateException("flag history is not enabled"));
                return;
            }
            try {
                flush();
                if (pending != null) {
                    write(List.of(pending));
                    pending = null;
                }
                String sql = status == null
                        ? "DELETE FROM rac_reviews WHERE uuid = ? AND time BETWEEN ? AND ?"
                        : "REPLACE INTO rac_reviews (uuid, time, status, staff, at) SELECT DISTINCT uuid, time, ?, ?, ? FROM rac_flags"
                        + " WHERE uuid = ? AND time BETWEEN ? AND ?"
                        + (onlyOpen ? " AND NOT EXISTS (SELECT 1 FROM rac_reviews r WHERE r.uuid = rac_flags.uuid AND r.time = rac_flags.time)" : "");
                // flags of one moment (the same millisecond) share one mark; the count is of flags, as the menus show them
                String count = "SELECT COALESCE(SUM(f.merged), 0) FROM rac_flags f JOIN rac_reviews r ON r.uuid = f.uuid AND r.time = f.time"
                        + " WHERE f.uuid = ? AND f.time BETWEEN ? AND ?" + (status == null ? "" : " AND r.staff = ? AND r.at = ?");
                long at = System.currentTimeMillis();
                int before = status == null ? count(count, uuid, from, to, null, 0) : 0;
                try (PreparedStatement ps = writeConn.prepareStatement(sql)) {
                    int i = 1;
                    if (status != null) {
                        ps.setString(i++, status);
                        ps.setString(i++, trim(staff, 32));
                        ps.setLong(i++, at);
                    }
                    ps.setString(i++, uuid.toString());
                    ps.setLong(i++, from);
                    ps.setLong(i, to);
                    ps.executeUpdate();
                }
                done.complete(status == null ? before : count(count, uuid, from, to, trim(staff, 32), at));
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        return done;
    }

    private int count(String sql, UUID uuid, long from, long to, String staff, long at) throws SQLException {
        try (PreparedStatement ps = writeConn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setLong(2, from);
            ps.setLong(3, to);
            if (staff != null) {
                ps.setString(4, staff);
                ps.setLong(5, at);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public void recordVerdict(UUID uuid, String name, String verdict, String staff) {
        writer.execute(() -> {
            if (!enabled) return;
            try (PreparedStatement ps = writeConn.prepareStatement("INSERT INTO rac_verdicts VALUES (?,?,?,?,?)")) {
                ps.setLong(1, System.currentTimeMillis());
                ps.setString(2, uuid.toString());
                ps.setString(3, name);
                ps.setString(4, verdict);
                ps.setString(5, staff);
                ps.executeUpdate();
            } catch (SQLException e) {
                plugin.getLogger().warning("Verdict write failed: " + e.getMessage());
            }
        });
    }

    public boolean enabled() { return enabled; }
    public int queued() { return queue.size(); }
    public int retentionDays() { return retentionDays; }

    public void shutdown() {
        try {
            writer.submit(this::flush).get(5, TimeUnit.SECONDS);
            writer.submit(() -> {
                if (pending != null) {
                    try {
                        write(List.of(pending));
                    } catch (SQLException ignored) {
                    }
                    pending = null;
                }
            }).get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        writer.shutdownNow();
        readers.shutdownNow();
        try {
            if (writeConn != null) writeConn.close();
        } catch (SQLException ignored) {
        }
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
