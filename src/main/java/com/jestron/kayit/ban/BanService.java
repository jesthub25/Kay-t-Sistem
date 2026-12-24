package com.jestron.kayit.ban;

import com.jestron.kayit.KayitPlugin;
import com.jestron.kayit.storage.AltAccount;
import com.jestron.kayit.util.Checks;
import com.jestron.kayit.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tum ban kaynaklarini birlestiren servis.
 *  - RoseAC ana kaynaktir: /hesaplar ve giris denetimi aninda guncel defterini okur, beklemez.
 *  - Diger kaynaklar her refresh-seconds (varsayilan 60 sn) ve ban/unban komutlarindan ~3 sn sonra okunur.
 *  - Gecici olarak okunamayan kaynagin son bilinen banlari korunur; banli hesap hata yuzunden "temiz" gorunmez.
 *  - /hesaplar icin gecmis banlar ihtiyac aninda (arka planda) okunur.
 */
public final class BanService {

    /** Yururlukteki banlarin tek seferde degistirilen, salt okunur dizini. */
    private static final class Index {
        final Map<String, BanEntry> byUuid = new HashMap<String, BanEntry>();
        final Map<String, BanEntry> byName = new HashMap<String, BanEntry>();
        final Map<String, BanEntry> byIp = new HashMap<String, BanEntry>();
        /** Banlandigi andaki adres -> oyuncular. */
        final Map<String, List<BanEntry>> seen = new HashMap<String, List<BanEntry>>();
        int count;
    }

    private final KayitPlugin plugin;
    private final List<BanProvider> providers = new ArrayList<BanProvider>();
    private final Map<BanProvider, List<BanEntry>> latest = new ConcurrentHashMap<BanProvider, List<BanEntry>>();
    private final Map<BanProvider, Long> readAt = new ConcurrentHashMap<BanProvider, Long>();
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final AtomicBoolean again = new AtomicBoolean(false);
    private final AtomicBoolean soonQueued = new AtomicBoolean(false);

    private volatile Index index = new Index();
    private volatile long lastRefresh;
    private BukkitTask timer;

    public BanService(KayitPlugin plugin) {
        this.plugin = plugin;
        providers.add(new RoseAcProvider(plugin));
        providers.add(new BukkitBanListProvider(plugin));
        providers.add(new LiteBansProvider(plugin));
        providers.add(new AdvancedBanProvider(plugin));
        providers.add(new CommandLogProvider(plugin));
    }

    public void start() {
        stopTimer();
        long period = Math.max(15, plugin.settings().banRefreshSeconds) * 20L;
        timer = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::refreshNow, 40L, period);
    }

    public void restart() {
        for (BanProvider p : providers) {
            p.resetAnnounced();
            p.setLastError(null);
        }
        start();
    }

    private void stopTimer() {
        if (timer != null) {
            timer.cancel();
            timer = null;
        }
    }

    public void shutdown() {
        stopTimer();
        for (BanProvider p : providers) {
            try {
                p.shutdown();
            } catch (Throwable ignored) {
                // yok say
            }
        }
    }

    // ================================================================ okuma

    /** Ban/unban komutundan sonra kisa sure icinde yenile. */
    public void refreshSoon() {
        if (!plugin.isEnabled() || !soonQueued.compareAndSet(false, true)) {
            return;
        }
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
            soonQueued.set(false);
            refreshNow();
        }, 60L);
    }

    /** Butun kaynaklari okur. Arka plan thread'inde cagrilir. */
    public void refreshNow() {
        // Suren okuma, bu istekten once baslamis olabilir: bitince bir kez daha okunur
        again.set(true);
        while (again.get() && refreshing.compareAndSet(false, true)) {
            try {
                again.set(false);
                for (BanProvider p : providers) {
                    if (!plugin.isEnabled()) {
                        return;
                    }
                    read(p);
                }
                rebuild();
                lastRefresh = System.currentTimeMillis();
            } finally {
                refreshing.set(false);
            }
        }
    }

    /**
     * Aninda okunabilen kaynaklari (RoseAC) gunceller. Arka plan thread'inde cagrilir.
     *
     * @param force az once okunmus olsa da yeniden oku
     */
    public void refreshLive(boolean force) {
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (BanProvider p : providers) {
            long every = p.liveInterval();
            if (every < 0 || !p.isAvailable()) {
                continue;
            }
            if (!force && p.getLastError() != null) {
                // Veritabani kapaliysa her giris onu beklemesin; periyodik okuma yeniden dener
                continue;
            }
            Long last = readAt.get(p);
            if (force || last == null || now - last >= every) {
                read(p);
                changed = true;
            }
        }
        if (changed) {
            rebuild();
        }
    }

    private void read(BanProvider p) {
        // Kaynak basina tek okuma: gec biten eski bir okuma yenisinin ustune yazamaz
        synchronized (p) {
            fetch(p);
        }
    }

    private void fetch(BanProvider p) {
        if (!p.isAvailable()) {
            p.resetAnnounced();
            p.setLastError(null);
            latest.remove(p);
            return;
        }
        readAt.put(p, System.currentTimeMillis());
        try {
            List<BanEntry> list = p.mainThread() ? plugin.tasks().callSync(p::fetchActive) : p.fetchActive();
            latest.put(p, list == null ? Collections.<BanEntry>emptyList() : list);
            p.setLastError(null);
            if (p.markAnnounced()) {
                plugin.getLogger().info(Text.strip(Text.replace(plugin.lang().raw("console.provider-ok"),
                        "provider", p.name())));
            }
        } catch (Throwable t) {
            failed(p, t);
        }
    }

    private void failed(BanProvider p, Throwable t) {
        if (!plugin.isEnabled()) {
            return;
        }
        String err = rootMessage(t);
        if (!err.equals(p.getLastError())) {
            plugin.getLogger().warning(Text.strip(Text.replace(plugin.lang().raw("console.provider-error"),
                    "provider", p.name(), "error", err)));
        }
        p.setLastError(err);
    }

    private synchronized void rebuild() {
        Index x = new Index();
        for (BanProvider p : providers) {
            List<BanEntry> list = latest.get(p);
            if (list == null) {
                continue;
            }
            for (BanEntry e : list) {
                if (e == null || !e.isActiveNow()) {
                    continue;
                }
                if (e.isIpBan()) {
                    put(x.byIp, e.getBannedIp(), e);
                    continue;
                }
                if (e.getUuidKey() != null) {
                    put(x.byUuid, e.getUuidKey(), e);
                }
                if (e.getName() != null) {
                    put(x.byName, Checks.lower(e.getName()), e);
                }
                if (e.getSeenIp() != null) {
                    x.seen.computeIfAbsent(e.getSeenIp(), k -> new ArrayList<BanEntry>()).add(e);
                }
            }
        }
        Set<BanEntry> distinct = Collections.newSetFromMap(new IdentityHashMap<BanEntry, Boolean>());
        distinct.addAll(x.byUuid.values());
        distinct.addAll(x.byName.values());
        distinct.addAll(x.byIp.values());
        x.count = distinct.size();
        index = x;
    }

    private static void put(Map<String, BanEntry> map, String key, BanEntry e) {
        if (BanEntry.better(e, map.get(key))) {
            map.put(key, e);
        }
    }

    // ================================================================ sorgu

    private static BanEntry active(BanEntry e) {
        return e != null && e.isActiveNow() ? e : null;
    }

    /** Oyuncunun yururlukteki bani; yoksa null. uuid bilinmiyorsa null verilebilir. */
    public BanEntry findActive(UUID uuid, String name) {
        Index x = index;
        String key = Checks.uuidKey(uuid);
        BanEntry e = key == null ? null : active(x.byUuid.get(key));
        if (e == null && name != null) {
            BanEntry named = active(x.byName.get(Checks.lower(name)));
            if (named != null && Checks.compatible(named.getUuidKey(), key)) {
                e = named;
            }
        }
        return e;
    }

    /** Hesabin yururlukteki bani; kendisi banli degilse son adresine verilmis IP bani. */
    public BanEntry findActive(AltAccount a) {
        BanEntry e = findActive(a.getUuid(), a.getName());
        return e != null || a.getLastIp() == null ? e : active(index.byIp.get(a.getLastIp()));
    }

    /** Verilen adreslerden yasakli olanlar. */
    public Map<String, BanEntry> ipBans(Collection<String> ips) {
        Index x = index;
        Map<String, BanEntry> out = new LinkedHashMap<String, BanEntry>();
        for (String ip : ips) {
            BanEntry e = active(x.byIp.get(ip));
            if (e != null) {
                out.put(ip, e);
            }
        }
        return out;
    }

    /**
     * Gecmisten gelen "yururlukte" bir kayda guvenilir mi? Aninda okunan kaynakta (RoseAC) defter esastir: af az once
     * verildiyse veritabani satiri bir an geriden gelebilir.
     */
    public boolean stillActive(BanEntry e) {
        if (e == null || !e.isActiveNow()) {
            return false;
        }
        for (BanProvider p : providers) {
            if (p.liveInterval() >= 0 && p.owns(e) && latest.containsKey(p) && p.getLastError() == null) {
                return false;
            }
        }
        return true;
    }

    /** Bu adreslerden birindeyken banlanmis ve bani suren oyuncular. */
    public List<BanEntry> bannedFrom(Collection<String> ips) {
        Index x = index;
        List<BanEntry> out = new ArrayList<BanEntry>();
        for (String ip : ips) {
            List<BanEntry> l = x.seen.get(ip);
            if (l != null) {
                for (BanEntry e : l) {
                    if (e.isActiveNow()) {
                        out.add(e);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Verilen hesaplarin en son ban kaydini (gecmis dahil) bulur. ANA THREAD'DEN CAGRILMAMALI.
     */
    public Map<UUID, BanEntry> lookupHistory(Collection<AltAccount> accounts) {
        Map<UUID, BanEntry> out = new HashMap<UUID, BanEntry>();
        if (accounts == null || accounts.isEmpty()) {
            return out;
        }
        Map<String, AltAccount> keys = new HashMap<String, AltAccount>();
        Map<String, AltAccount> names = new HashMap<String, AltAccount>();
        for (AltAccount a : accounts) {
            keys.put(Checks.uuidKey(a.getUuid()), a);
            if (a.getName() != null) {
                names.put(Checks.lower(a.getName()), a);
            }
        }
        for (BanProvider p : providers) {
            if (p.mainThread() || !p.isAvailable()) {
                continue;
            }
            List<BanEntry> list;
            try {
                list = p.fetchHistory(accounts);
            } catch (Throwable t) {
                failed(p, t);
                continue;
            }
            if (list == null) {
                continue;
            }
            for (BanEntry e : list) {
                if (e.isIpBan()) {
                    continue;
                }
                AltAccount acc = e.getUuidKey() == null ? null : keys.get(e.getUuidKey());
                if (acc == null && e.getName() != null) {
                    AltAccount named = names.get(Checks.lower(e.getName()));
                    if (named != null && Checks.compatible(e.getUuidKey(), Checks.uuidKey(named.getUuid()))) {
                        acc = named;
                    }
                }
                if (acc == null) {
                    continue;
                }
                BanEntry old = out.get(acc.getUuid());
                if (old == null || e.getCreated() > old.getCreated()
                        || (e.getCreated() == old.getCreated() && e.getPriority() > old.getPriority())) {
                    out.put(acc.getUuid(), e);
                }
            }
        }
        return out;
    }

    /** Verilen eklentinin banlari dogrudan okunabiliyor mu? */
    public boolean covers(String pluginName) {
        for (BanProvider p : providers) {
            if (p.covers(pluginName) && p.isAvailable()) {
                return true;
            }
        }
        return false;
    }

    public List<BanProvider> providers() {
        return Collections.unmodifiableList(providers);
    }

    public long getLastRefresh() {
        return lastRefresh;
    }

    public int getActiveCount() {
        return index.count;
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String m = cur.getMessage();
        if (m == null || m.trim().isEmpty()) {
            m = cur.getClass().getSimpleName();
        }
        m = m.replace('\n', ' ').trim();
        return m.length() > 180 ? m.substring(0, 180) + "..." : m;
    }
}
