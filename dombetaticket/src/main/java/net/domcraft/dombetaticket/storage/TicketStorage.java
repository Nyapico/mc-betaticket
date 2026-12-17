package net.domcraft.dombetaticket.storage;

import org.bukkit.plugin.java.JavaPlugin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;

/** 呼び出しは DomBetaTicket-DB の単一スレッドに限定する。 */
public final class TicketStorage implements AutoCloseable {
    private static final String TABLE = "dombetaticket_tickets";
    private static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private final JavaPlugin plugin;
    private final String url;
    private final String username;
    private final String password;
    private final SecureRandom random = new SecureRandom();
    private Connection conn;

    public record MintedCode(UUID serial, String code) {}

    public TicketStorage(JavaPlugin plugin) {
        this.plugin = plugin;
        var config = plugin.getConfig();
        url = "jdbc:mysql://" + config.getString("database.host", "localhost") + ":"
                + config.getInt("database.port", 3306) + "/" + config.getString("database.database", "minecraft")
                + "?useSSL=" + config.getBoolean("database.useSSL", false)
                + "&allowPublicKeyRetrieval=" + config.getBoolean("database.allowPublicKeyRetrieval", true)
                + "&useUnicode=true&characterEncoding=" + config.getString("database.characterEncoding", "UTF-8")
                + "&serverTimezone=" + config.getString("database.serverTimezone", "Asia/Tokyo");
        username = config.getString("database.username", "");
        password = config.getString("database.password", "");
    }

    private Connection connection() throws SQLException {
        if (conn == null || conn.isClosed() || !conn.isValid(2)) {
            close();
            conn = DriverManager.getConnection(url, username, password);
        }
        return conn;
    }

    public void init() throws SQLException {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException ex) {
            plugin.getLogger().info("MySQL ドライバの読み込みは ServiceLoader に任せます。");
        }
        try (Statement st = connection().createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS dombetaticket_tickets (
                      serial CHAR(36) NOT NULL PRIMARY KEY,
                      label VARCHAR(32) NOT NULL,
                      status VARCHAR(16) NOT NULL DEFAULT 'ISSUED',
                      materialized TINYINT(1) NOT NULL DEFAULT 0,
                      code_hash CHAR(64) NULL UNIQUE,
                      claimed_by_uuid CHAR(36) NULL,
                      claimed_by_name VARCHAR(16) NULL,
                      claimed_at DATETIME NULL,
                      redeemed_by_uuid CHAR(36) NULL UNIQUE,
                      redeemed_by_name VARCHAR(16) NULL,
                      redeemed_at DATETIME NULL,
                      redeemed_server VARCHAR(32) NULL,
                      last_holder_uuid CHAR(36) NULL,
                      last_seen_at DATETIME NULL,
                      issued_by VARCHAR(16) NOT NULL,
                      issued_at DATETIME NOT NULL
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS dombetaticket_state (
                      k VARCHAR(32) NOT NULL PRIMARY KEY,
                      v VARCHAR(64) NOT NULL,
                      updated_by VARCHAR(16) NULL,
                      updated_at DATETIME NOT NULL
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
        }
    }

    public UUID mint(String label, String issuer) throws SQLException {
        UUID serial = UUID.randomUUID();
        insert(serial, label, issuer, true, null);
        return serial;
    }

    public MintedCode createCode(String label, String issuer) throws SQLException {
        for (int attempt = 0; attempt < 10; attempt++) {
            StringBuilder code = new StringBuilder(12);
            for (int i = 0; i < 12; i++) code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
            UUID serial = UUID.randomUUID();
            try {
                insert(serial, label, issuer, false, hash(code.toString()));
                return new MintedCode(serial, code.substring(0, 4) + "-" + code.substring(4, 8) + "-" + code.substring(8));
            } catch (SQLException ex) {
                if (!duplicate(ex)) throw ex;
            }
        }
        throw new SQLException("コードの発行に失敗しました");
    }

    private void insert(UUID serial, String label, String issuer, boolean materialized, String hash) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("INSERT INTO " + TABLE
                + " (serial,label,materialized,code_hash,issued_by,issued_at) VALUES (?,?,?,?,?,NOW())")) {
            ps.setString(1, serial.toString());
            ps.setString(2, label);
            ps.setBoolean(3, materialized);
            ps.setString(4, hash);
            ps.setString(5, issuer);
            ps.executeUpdate();
        }
    }

    public Optional<UUID> claimCode(String code, UUID player, String name) throws SQLException {
        String hash = hash(code);
        Connection c = connection();
        try (PreparedStatement ps = c.prepareStatement("UPDATE " + TABLE
                + " SET materialized=1,claimed_by_uuid=?,claimed_by_name=?,claimed_at=NOW()"
                + " WHERE code_hash=? AND materialized=0 AND status='ISSUED'")) {
            ps.setString(1, player.toString());
            ps.setString(2, name);
            ps.setString(3, hash);
            if (ps.executeUpdate() != 1) return Optional.empty();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT serial FROM " + TABLE + " WHERE code_hash=?")) {
            ps.setString(1, hash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(UUID.fromString(rs.getString(1))) : Optional.empty();
            }
        }
    }

    static String hash(String code) {
        String normalized = code.toUpperCase(Locale.ROOT).replace("-", "").replaceAll("(?U)\\s", "");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 がありません", ex);
        }
    }

    public RedeemResult redeem(UUID serial, UUID player, String name, String server) {
        try {
            try (PreparedStatement ps = connection().prepareStatement("UPDATE " + TABLE
                    + " SET status='REDEEMED',redeemed_by_uuid=?,redeemed_by_name=?,redeemed_at=NOW(),redeemed_server=?"
                    + " WHERE serial=? AND status='ISSUED' AND materialized=1")) {
                ps.setString(1, player.toString());
                ps.setString(2, name);
                ps.setString(3, server);
                ps.setString(4, serial.toString());
                if (ps.executeUpdate() == 1) return RedeemResult.OK;
            }
            return isRegistered(player) ? RedeemResult.ALREADY_REGISTERED : RedeemResult.NOT_USABLE;
        } catch (SQLException ex) {
            if (duplicate(ex)) return RedeemResult.ALREADY_REGISTERED;
            plugin.getLogger().warning("参加登録の DB 処理に失敗しました（SQLState=" + ex.getSQLState() + "）");
            return RedeemResult.ERROR;
        }
    }

    private static boolean duplicate(SQLException ex) {
        return "23000".equals(ex.getSQLState()) || ex.getErrorCode() == 1062;
    }

    public boolean isRegistered(UUID player) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("SELECT serial FROM " + TABLE + " WHERE redeemed_by_uuid=?")) {
            ps.setString(1, player.toString());
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    public Map<UUID, TicketRow> lookup(Collection<UUID> serials) throws SQLException {
        Map<UUID, TicketRow> rows = new LinkedHashMap<>();
        if (serials.isEmpty()) return rows;
        List<UUID> ids = new ArrayList<>(new LinkedHashSet<>(serials));
        try (PreparedStatement ps = connection().prepareStatement("SELECT * FROM " + TABLE
                + " WHERE serial IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")")) {
            for (int i = 0; i < ids.size(); i++) ps.setString(i + 1, ids.get(i).toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TicketRow row = row(rs);
                    rows.put(row.serial(), row);
                }
            }
        }
        return rows;
    }

    public void touchHolder(UUID serial, UUID player) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("UPDATE " + TABLE
                + " SET last_holder_uuid=?,last_seen_at=NOW() WHERE serial=? AND status='ISSUED' AND materialized=1")) {
            ps.setString(1, player.toString());
            ps.setString(2, serial.toString());
            ps.executeUpdate();
        }
    }

    public List<TicketRow> listParticipants() throws SQLException {
        List<TicketRow> rows = new ArrayList<>();
        try (Statement st = connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + TABLE + " WHERE status='REDEEMED' ORDER BY redeemed_at,serial")) {
            while (rs.next()) rows.add(row(rs));
        }
        return rows;
    }

    public Optional<TicketRow> find(String serialOrPrefix) throws SQLException {
        boolean prefix = serialOrPrefix.matches("(?i)[0-9a-f]{8}");
        if (!prefix) {
            try {
                if (!UUID.fromString(serialOrPrefix).toString().equalsIgnoreCase(serialOrPrefix)) return Optional.empty();
            } catch (IllegalArgumentException ex) { return Optional.empty(); }
        }
        try (PreparedStatement ps = connection().prepareStatement("SELECT * FROM " + TABLE
                + (prefix ? " WHERE serial LIKE ? LIMIT 2" : " WHERE serial=?"))) {
            ps.setString(1, serialOrPrefix.toLowerCase(Locale.ROOT) + (prefix ? "%" : ""));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                TicketRow row = row(rs);
                return rs.next() ? Optional.empty() : Optional.of(row);
            }
        }
    }

    public boolean revoke(UUID serial) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("UPDATE " + TABLE + " SET status='REVOKED' WHERE serial=? AND status='ISSUED'")) {
            ps.setString(1, serial.toString());
            return ps.executeUpdate() == 1;
        }
    }

    public boolean readOpen() throws SQLException {
        try (Statement st = connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT v FROM dombetaticket_state WHERE k='open'")) {
            return rs.next() && "true".equals(rs.getString(1));
        }
    }

    public void writeOpen(boolean open, String by) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("INSERT INTO dombetaticket_state (k,v,updated_by,updated_at)"
                + " VALUES ('open',?,?,NOW()) ON DUPLICATE KEY UPDATE v=VALUES(v),updated_by=VALUES(updated_by),updated_at=NOW()")) {
            ps.setString(1, Boolean.toString(open));
            ps.setString(2, by);
            ps.executeUpdate();
        }
    }

    private static TicketRow row(ResultSet rs) throws SQLException {
        return new TicketRow(UUID.fromString(rs.getString("serial")), rs.getString("label"), rs.getString("status"),
                rs.getBoolean("materialized"), rs.getString("code_hash"), uuid(rs, "claimed_by_uuid"),
                rs.getString("claimed_by_name"), time(rs, "claimed_at"), uuid(rs, "redeemed_by_uuid"),
                rs.getString("redeemed_by_name"), time(rs, "redeemed_at"), rs.getString("redeemed_server"),
                uuid(rs, "last_holder_uuid"), time(rs, "last_seen_at"), rs.getString("issued_by"), time(rs, "issued_at"));
    }

    private static UUID uuid(ResultSet rs, String key) throws SQLException {
        String value = rs.getString(key);
        return value == null ? null : UUID.fromString(value);
    }

    private static LocalDateTime time(ResultSet rs, String key) throws SQLException {
        Timestamp value = rs.getTimestamp(key);
        return value == null ? null : value.toLocalDateTime();
    }

    @Override
    public void close() {
        if (conn != null) {
            try { conn.close(); } catch (SQLException ignored) {}
            conn = null;
        }
    }
}
