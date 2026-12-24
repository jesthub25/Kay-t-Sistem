package com.jestron.kayit.ban;

import com.jestron.kayit.KayitPlugin;
import com.jestron.kayit.core.Settings;
import com.jestron.kayit.storage.AltAccount;
import com.jestron.kayit.storage.MySQLDatabase;
import com.jestron.kayit.util.Checks;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * RoseAC'nin kendi ban sistemi: ana ban kaynagi.
 *  - Yururlukteki banlar RoseAC'nin bellegindeki defterden okunur; ban ve af (komut, menu, Discord, sure bitimi, hile
 *    cezasi) aninda gorunur, veritabanina yuk binmez.
 *  - Eski banlar RoseAC'nin veritabanindan (yasaklar.db ya da MySQL, RoseAC'nin config.yml'sine gore) okunur.
 *  - RoseAC'nin ic yapisi degisirse yururluktekiler de veritabanindan okunur.
 *  - RoseAC baska bir sunucudaysa ban-sources.roseac.sql ile ortak MySQL'e baglanilir.
 */
public final class RoseAcProvider extends BanProvider {

    private static final String PLUGIN = "RoseAC";
    private static final int PRIORITY = 20;
    private static final String TABLE = "roseac_yasak";
    private static final String COLUMNS =
            "SELECT id, zaman, uuid, oyuncu, ip, sebep, yetkili, kaynak, bitis, kaldiran FROM " + TABLE + " WHERE ";
    /** RoseAC'de IP banlarinin kimlik alani. */
    private static final String ADDRESS = "ip";

    private final KayitPlugin plugin;
    private volatile Api api;
    /** Ic yapisi taninmayan RoseAC; ayni eklenti icin bir daha denenmez. */
    private volatile ClassLoader unknown;

    public RoseAcProvider(KayitPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String name() {
        return PLUGIN;
    }

    private static Plugin roseAc() {
        Plugin p = Bukkit.getPluginManager().getPlugin(PLUGIN);
        return p != null && p.isEnabled() ? p : null;
    }

    @Override
    public boolean isAvailable() {
        Settings s = plugin.settings();
        return s.roseAcEnabled && (roseAc() != null || s.roseAcSql.enabled);
    }

    @Override
    public boolean covers(String pluginName) {
        return PLUGIN.equalsIgnoreCase(pluginName) && isAvailable();
    }

    @Override
    public boolean owns(BanEntry e) {
        return e.getPriority() == PRIORITY;
    }

    @Override
    public long liveInterval() {
        Plugin p = roseAc();
        return p != null && useApi(p) ? 1000L : 15000L;
    }

    private boolean useApi(Plugin p) {
        return !plugin.settings().roseAcDatabaseOnly && p.getClass().getClassLoader() != unknown;
    }

    // ================================================================ yururluktekiler

    @Override
    public List<BanEntry> fetchActive() throws Exception {
        Plugin p = roseAc();
        if (p != null && useApi(p)) {
            try {
                return fromMemory(p);
            } catch (ReflectiveOperationException e) {
                if (e instanceof InvocationTargetException) {
                    throw e;
                }
                unknown = p.getClass().getClassLoader();
                plugin.getLogger().info("RoseAC " + p.getDescription().getVersion()
                        + ": bans will be read from its database (" + e.getMessage() + ")");
            }
        }
        List<BanEntry> out = new ArrayList<BanEntry>();
        try (Connection c = open(p)) {
            if (c == null) {
                throw new IllegalStateException("RoseAC 1.7.0+ required (no ban database found)");
            }
            try (PreparedStatement ps = c.prepareStatement(COLUMNS + "kaldiran IS NULL AND (bitis = 0 OR bitis > ?)")) {
                ps.setLong(1, System.currentTimeMillis());
                read(ps, out);
            }
        }
        return out;
    }

    /** RoseAC siniflarina derleme bagimliligi olmasin diye yansima; yalnizca public uyeler kullanilir. */
    private static final class Api {
        final ClassLoader loader;
        final Method bans;
        final Method list;
        final Method number;
        final Field uuid;
        final Field name;
        final Field ip;
        final Field reason;
        final Field by;
        final Field source;
        final Field time;
        final Field until;
        final Field removedBy;

        Api(Plugin p) throws ReflectiveOperationException {
            loader = p.getClass().getClassLoader();
            bans = p.getClass().getMethod("bans");
            list = bans.getReturnType().getMethod("list");
            list.setAccessible(true);
            Class<?> ban = Class.forName("org.jestron.roseac.violation.Ban", true, loader);
            number = ban.getMethod("number");
            uuid = ban.getField("uuid");
            name = ban.getField("name");
            ip = ban.getField("ip");
            reason = ban.getField("reason");
            by = ban.getField("by");
            source = ban.getField("source");
            time = ban.getField("time");
            until = ban.getField("until");
            removedBy = ban.getField("removedBy");
        }
    }

    private List<BanEntry> fromMemory(Plugin p) throws ReflectiveOperationException {
        Api a = api;
        if (a == null || a.loader != p.getClass().getClassLoader()) {
            a = new Api(p);
            api = a;
        }
        Object service = a.bans.invoke(p);
        if (service == null) {
            throw new IllegalStateException("RoseAC is still starting");
        }
        Collection<?> all = (Collection<?>) a.list.invoke(service);
        List<BanEntry> out = new ArrayList<BanEntry>(all.size());
        for (Object b : all) {
            out.add(entry(((Number) a.number.invoke(b)).longValue(), a.time.getLong(b), text(a.uuid.get(b)),
                    text(a.name.get(b)), text(a.ip.get(b)), text(a.reason.get(b)), text(a.by.get(b)),
                    text(a.source.get(b)), a.until.getLong(b), a.removedBy.get(b) == null));
        }
        return out;
    }

    private static String text(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static BanEntry entry(long id, long time, String uuid, String name, String ip, String reason, String by,
                                  String from, long until, boolean active) {
        boolean address = ADDRESS.equals(uuid);
        String source = PLUGIN + (id > 0 ? " #" + id : "") + (from.isEmpty() ? "" : " (" + from + ")");
        return new BanEntry(name, address ? null : uuid, reason, by, time, until <= 0 ? -1L : until, active, source,
                PRIORITY, address ? ip : null, address ? null : ip);
    }

    // ================================================================ veritabani

    @Override
    public List<BanEntry> fetchHistory(Collection<AltAccount> accounts) throws Exception {
        Set<String> ids = new LinkedHashSet<String>();
        Set<String> names = new LinkedHashSet<String>();
        for (AltAccount a : accounts) {
            ids.add(a.getUuid().toString());
            if (a.getName() != null) {
                names.add(a.getName().toLowerCase(Locale.ROOT));
            }
        }
        if (ids.isEmpty()) {
            return Collections.emptyList();
        }
        List<BanEntry> out = new ArrayList<BanEntry>();
        try (Connection c = open(roseAc())) {
            if (c == null) {
                return out;
            }
            // Iki ayri sorgu: ikisi de kendi dizinini kullanir
            byColumn(c, "uuid", ids, out);
            byColumn(c, "ad", names, out);
        }
        return out;
    }

    private static void byColumn(Connection c, String column, Set<String> values, List<BanEntry> out)
            throws SQLException {
        for (List<String> chunk : SqlRows.chunks(new ArrayList<String>(values), 100)) {
            try (PreparedStatement ps = c.prepareStatement(COLUMNS + column + " IN ("
                    + SqlRows.placeholders(chunk.size()) + ") AND uuid <> '" + ADDRESS + "'")) {
                SqlRows.bindStrings(ps, chunk, 0);
                read(ps, out);
            }
        }
    }

    private static void read(PreparedStatement ps, List<BanEntry> out) throws SQLException {
        try (ResultSet r = ps.executeQuery()) {
            while (r.next()) {
                out.add(entry(r.getLong("id"), r.getLong("zaman"), text(r.getString("uuid")),
                        text(r.getString("oyuncu")), text(r.getString("ip")), text(r.getString("sebep")),
                        text(r.getString("yetkili")), text(r.getString("kaynak")), r.getLong("bitis"),
                        r.getString("kaldiran") == null));
            }
        }
    }

    /**
     * RoseAC'nin ban veritabanina baglanir. SQLite yalnizca okuma kipinde acilir: RoseAC'nin dosyasina hicbir zaman yazilmaz.
     *
     * @return veritabani yoksa null
     */
    private Connection open(Plugin p) throws Exception {
        Settings s = plugin.settings();
        if (p == null) {
            return s.roseAcSql.enabled ? MySQLDatabase.connect(false, s.roseAcSql.host, s.roseAcSql.port,
                    s.roseAcSql.database, s.roseAcSql.username, s.roseAcSql.password, false) : null;
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(new File(p.getDataFolder(), "config.yml"));
        if ("mysql".equalsIgnoreCase(y.getString("kayit.veritabani", "sqlite"))) {
            return MySQLDatabase.connect(false, y.getString("kayit.mysql.adres", "localhost"),
                    y.getInt("kayit.mysql.port", 3306), y.getString("kayit.mysql.veritabani", "roseac"),
                    y.getString("kayit.mysql.kullanici", "root"), y.getString("kayit.mysql.sifre", ""), false);
        }
        File file = new File(p.getDataFolder(), "yasaklar.db");
        if (!file.isFile()) {
            return null;
        }
        Properties props = new Properties();
        props.setProperty("open_mode", "1");
        Driver driver = (Driver) Class.forName("org.sqlite.JDBC").getDeclaredConstructor().newInstance();
        return driver.connect("jdbc:sqlite:" + file.getAbsolutePath(), props);
    }
}
