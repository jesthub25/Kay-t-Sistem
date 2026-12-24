package com.jestron.kayit.alt;

import com.jestron.kayit.KayitPlugin;
import com.jestron.kayit.auth.AuthSession;
import com.jestron.kayit.ban.BanEntry;
import com.jestron.kayit.core.Lang;
import com.jestron.kayit.core.Settings;
import com.jestron.kayit.storage.AltAccount;
import com.jestron.kayit.storage.PlayerAccount;
import com.jestron.kayit.util.Checks;
import com.jestron.kayit.util.Text;
import com.jestron.kayit.webhook.Webhook;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Alt hesap tespiti:
 *  - /hesaplar <oyuncu>: ayni IP(ler)i kullanan tum hesaplar, aktiflik ve ban bilgisi (sadece komutu yazana)
 *  - Giris / kayit aninda banli alt hesap varsa kayit.alert yetkililerine uyari
 */
public final class AltService {

    public static final String ALERT_PERMISSION = "kayit.alert";
    /** Bir oyuncunun taranan en fazla adresi ve bu adreslerden okunan en fazla hesap. */
    private static final int MAX_IPS = 50;
    private static final int SCAN_LIMIT = 500;

    private final KayitPlugin plugin;

    public AltService(KayitPlugin plugin) {
        this.plugin = plugin;
    }

    private Lang lang() {
        return plugin.lang();
    }

    // ================================================================ uyarilar

    /** Oyuncunun banli alt hesabi var mi kontrol eder; oturum basina bir kez uyarir. Ana thread. */
    public void checkPlayer(final Player p) {
        final Settings s = plugin.settings();
        if (!s.alertBannedAlt) {
            return;
        }
        final AuthSession session = plugin.auth().getSession(p.getUniqueId());
        if (session == null || session.isAlerted()) {
            return;
        }
        final UUID self = p.getUniqueId();
        final String name = p.getName();
        final String ip = session.getIp();
        plugin.tasks().async(new Runnable() {
            @Override
            public void run() {
                try {
                    Set<String> ips = new LinkedHashSet<String>();
                    if (Checks.usableIp(ip)) {
                        ips.add(ip);
                    }
                    if (s.altsScanAllIps) {
                        ips.addAll(plugin.database().getIps(self, MAX_IPS));
                    }
                    if (ips.isEmpty()) {
                        return;
                    }
                    plugin.bans().refreshLive(false);
                    List<AltAccount> accounts = plugin.database().getAccountsByIps(ips, SCAN_LIMIT);
                    addBannedStrangers(accounts, ips);
                    final List<String> banned = new ArrayList<String>();
                    for (AltAccount a : accounts) {
                        if (!a.getUuid().equals(self) && !name.equalsIgnoreCase(a.getName())
                                && plugin.bans().findActive(a) != null) {
                            banned.add(a.getName());
                        }
                    }
                    if (banned.isEmpty()) {
                        return;
                    }
                    plugin.tasks().sync(new Runnable() {
                        @Override
                        public void run() {
                            if (!p.isOnline() || session.isAlerted()) {
                                return;
                            }
                            session.setAlerted(true);
                            broadcastAlert(name, banned);
                        }
                    });
                } catch (Exception e) {
                    plugin.getLogger().log(Level.WARNING, "Alt check failed for " + name, e);
                }
            }
        });
    }

    private void broadcastAlert(String player, List<String> banned) {
        String alts = Text.join(banned, ", ");
        String altsLabel = plugin.commands().label("alts");
        String msg = lang().get("alerts.banned-alt", "player", player, "alts", alts);
        String hover = lang().get("alerts.hover", "player", player, "alts", altsLabel);
        String command = "/" + altsLabel + " " + player;
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (!staff.hasPermission(ALERT_PERMISSION)) {
                continue;
            }
            sendClickable(staff, msg, hover, command, false);
            playSound(staff);
        }
        plugin.getLogger().warning(Text.strip(Text.replace(lang().raw("alerts.console"), "player", player,
                "alts", alts)));
        if (plugin.settings().webhookBannedAlt) {
            plugin.webhook().send("Banli alt hesap / Banned alt", Text.strip(msg), Webhook.COLOR_ALERT);
        }
    }

    private void playSound(Player p) {
        String sound = plugin.settings().alertSound;
        if (sound == null || sound.isEmpty()) {
            return;
        }
        try {
            p.playSound(p.getLocation(), sound, 1.0f, 1.0f);
        } catch (Throwable ignored) {
            // gecersiz ses adi: yok say
        }
    }

    // ================================================================ /hesaplar

    public void showAlts(final CommandSender sender, final String targetName) {
        final Settings s = plugin.settings();
        Player online = Bukkit.getPlayerExact(targetName);
        final UUID onlineUuid = online == null ? null : online.getUniqueId();
        AuthSession onlineSession = onlineUuid == null ? null : plugin.auth().getSession(onlineUuid);
        final String onlineIp = onlineSession == null ? null : onlineSession.getIp();

        lang().send(sender, "alts.searching", "player", targetName);
        plugin.tasks().async(new Runnable() {
            @Override
            public void run() {
                try {
                    final Result result = search(s, targetName, onlineUuid, onlineIp);
                    if (result == null) {
                        message(sender, "alts.not-found", "player", targetName);
                        return;
                    }
                    plugin.tasks().sync(new Runnable() {
                        @Override
                        public void run() {
                            render(sender, result);
                        }
                    });
                } catch (Exception e) {
                    plugin.getLogger().log(Level.SEVERE, "Alt lookup failed for " + targetName, e);
                    message(sender, "general.internal-error");
                }
            }
        });
    }

    /** Arka planda: hesabin kendisi + ayni adresleri kullananlar + ban bilgileri. Hic iz yoksa null. */
    private Result search(Settings s, String targetName, UUID onlineUuid, String onlineIp) throws Exception {
        // RoseAC'nin o anki defteri: az once verilen ban ya da af beklemeden gorunur
        plugin.bans().refreshLive(true);

        PlayerAccount account = onlineUuid != null ? plugin.database().getAccount(onlineUuid) : null;
        if (account == null) {
            account = plugin.database().getAccountByName(targetName);
        }
        AltAccount self;
        BanEntry selfBan;
        if (account != null) {
            self = AltAccount.of(account, 0);
            selfBan = plugin.bans().findActive(self.getUuid(), self.getName());
        } else {
            // Kaydi olmayan ama banlanmis (ya da eskiden banlanmis) oyuncu da sorgulanabilir
            selfBan = plugin.bans().findActive(onlineUuid, targetName);
            UUID id = onlineUuid != null ? onlineUuid : uuidOf(selfBan, targetName);
            self = new AltAccount(id, selfBan != null && selfBan.getName() != null ? selfBan.getName() : targetName,
                    false, 0L, 0L, 0L, 0, null);
        }

        Set<String> ips = new LinkedHashSet<String>();
        if (Checks.usableIp(onlineIp)) {
            ips.add(onlineIp);
        }
        if (account != null) {
            if (s.altsScanAllIps) {
                ips.addAll(plugin.database().getIps(self.getUuid(), MAX_IPS));
            }
            if (ips.isEmpty() && Checks.usableIp(self.getLastIp())) {
                ips.add(self.getLastIp());
            }
        }
        if (selfBan != null && selfBan.getSeenIp() != null && (s.altsScanAllIps || ips.isEmpty())) {
            ips.add(selfBan.getSeenIp());
        }

        List<AltAccount> others = new ArrayList<AltAccount>();
        if (!ips.isEmpty()) {
            others.addAll(plugin.database().getAccountsByIps(ips, SCAN_LIMIT));
            addBannedStrangers(others, ips);
        }
        for (Iterator<AltAccount> it = others.iterator(); it.hasNext(); ) {
            AltAccount a = it.next();
            if (a.getUuid().equals(self.getUuid())) {
                self = a;
                it.remove();
            } else if (account == null && self.getName().equalsIgnoreCase(a.getName())) {
                it.remove();
            }
        }

        // Banlilar one alinir: uzun listede kirpilan kisimda banli hesap kalmasin
        final Map<UUID, BanEntry> active = new HashMap<UUID, BanEntry>();
        List<AltAccount> ordered = new ArrayList<AltAccount>(others.size() + 1);
        List<AltAccount> clean = new ArrayList<AltAccount>();
        ordered.add(self);
        for (AltAccount a : others) {
            BanEntry e = plugin.bans().findActive(a);
            if (e != null) {
                active.put(a.getUuid(), e);
                ordered.add(a);
            } else {
                clean.add(a);
            }
        }
        BanEntry own = plugin.bans().findActive(self);
        if (own != null) {
            active.put(self.getUuid(), own);
        }
        ordered.addAll(clean);
        int total = ordered.size();
        if (total > s.altsMaxResults) {
            ordered = new ArrayList<AltAccount>(ordered.subList(0, s.altsMaxResults));
        }

        List<AltAccount> ask = new ArrayList<AltAccount>();
        for (AltAccount a : ordered) {
            if (!active.containsKey(a.getUuid())) {
                ask.add(a);
            }
        }
        Map<UUID, BanEntry> past = plugin.bans().lookupHistory(ask);
        for (Iterator<Map.Entry<UUID, BanEntry>> it = past.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, BanEntry> e = it.next();
            if (plugin.bans().stillActive(e.getValue())) {
                // Periyodik okunan kaynakta henuz listeye girmemis yeni ban
                active.put(e.getKey(), e.getValue());
                it.remove();
            }
        }
        if (account == null && onlineUuid == null && ordered.size() == 1 && active.isEmpty() && past.isEmpty()) {
            return null;
        }
        return new Result(self, account != null, new ArrayList<String>(ips), ordered, total, active, past,
                plugin.bans().ipBans(ips));
    }

    private static UUID uuidOf(BanEntry e, String name) {
        UUID id = e == null ? null : Checks.parseUuid(e.getUuidKey());
        return id == null ? Checks.offlineUuid(name) : id;
    }

    /**
     * Bu adreslerdeyken banlanmis ama hesap listesinde olmayanlar: hic kayit olmadan banlananlar ya da KayitPlugin
     * kurulmadan once banlanmis hesaplar. Adresi ban kaydi (RoseAC) saklar.
     */
    private void addBannedStrangers(List<AltAccount> accounts, Collection<String> ips) throws Exception {
        Set<UUID> ids = new HashSet<UUID>();
        Set<String> names = new HashSet<String>();
        for (AltAccount a : accounts) {
            ids.add(a.getUuid());
            names.add(Checks.lower(a.getName()));
        }
        for (BanEntry e : plugin.bans().bannedFrom(ips)) {
            if (e.getName() == null || accounts.size() >= SCAN_LIMIT) {
                continue;
            }
            UUID id = uuidOf(e, e.getName());
            if (names.add(Checks.lower(e.getName())) && ids.add(id)) {
                PlayerAccount known = e.getUuidKey() == null ? plugin.database().getAccountByName(e.getName())
                        : plugin.database().getAccount(id);
                accounts.add(known != null ? AltAccount.of(known, 1)
                        : new AltAccount(id, e.getName(), false, 0L, 0L, 0L, 1, null));
            }
        }
    }

    private static final class Result {
        final AltAccount target;
        /** Hesabin KayitPlugin'de kaydi var mi? */
        final boolean known;
        final List<String> ips;
        /** Ilk sirada sorgulanan hesap, sonra banlilar. */
        final List<AltAccount> accounts;
        final int total;
        final Map<UUID, BanEntry> active;
        final Map<UUID, BanEntry> past;
        final Map<String, BanEntry> ipBans;

        Result(AltAccount target, boolean known, List<String> ips, List<AltAccount> accounts, int total,
               Map<UUID, BanEntry> active, Map<UUID, BanEntry> past, Map<String, BanEntry> ipBans) {
            this.target = target;
            this.known = known;
            this.ips = ips;
            this.accounts = accounts;
            this.total = total;
            this.active = active;
            this.past = past;
            this.ipBans = ipBans;
        }
    }

    /** Ana thread: sonucu YALNIZCA komutu yazana gonderir. */
    private void render(CommandSender sender, Result r) {
        if (sender instanceof Player && !((Player) sender).isOnline()) {
            return;
        }
        Settings s = plugin.settings();
        String altsLabel = plugin.commands().label("alts");
        String name = r.target.getName();
        boolean selfBanned = r.active.containsKey(r.target.getUuid());
        int banned = r.active.size();

        sender.sendMessage(lang().get("alts.header", "player", name));
        sender.sendMessage(lang().get("alts.summary", "total", r.total, "banned", banned, "ips", r.ips.size()));
        String status = selfBanned ? "alts.status-banned" : banned > 0 ? "alts.status-alt" : "alts.status-clean";
        if (!lang().isEmpty(status)) {
            sender.sendMessage(lang().get(status, "player", name, "count", selfBanned ? banned - 1 : banned));
        }
        if (r.ips.isEmpty()) {
            lang().send(sender, "alts.no-ip");
        } else if (s.altsShowIps) {
            sender.sendMessage(lang().get("alts.ips-line", "ips", Text.join(r.ips, ", ")));
        }
        if (!lang().isEmpty("alts.ip-ban")) {
            for (Map.Entry<String, BanEntry> e : r.ipBans.entrySet()) {
                BanEntry b = e.getValue();
                sender.sendMessage(lang().get("alts.ip-ban", "ip", s.altsShowIps ? e.getKey() : Text.maskIp(e.getKey()),
                        "ban", banText(s, b, true), "staff", staffText(b)));
            }
        }
        if (!lang().isEmpty("alts.columns")) {
            sender.sendMessage(lang().get("alts.columns"));
        }

        for (AltAccount a : r.accounts) {
            BanEntry active = r.active.get(a.getUuid());
            BanEntry shown = active != null ? active : r.past.get(a.getUuid());

            boolean isTarget = a.getUuid().equals(r.target.getUuid());
            String self = isTarget ? lang().raw("alts.self-tag") : "";
            if (!a.isRegistered()) {
                boolean reset = a.getRegisteredAt() > 0 || a.getLastLogin() > 0;
                self = self + lang().raw(reset ? "alts.unregistered-tag" : "alts.never-registered-tag");
            }

            String line = lang().get("alts.entry", "name", a.getName(), "self", self, "activity", activity(a),
                    "ban", banText(s, shown, active != null), "staff", staffText(shown), "shared", a.getSharedIps());
            String hover = lang().format(Text.join(lang().rawList("alts.hover"), "\n"),
                    "name", a.getName(),
                    "uuid", a.getUuid(),
                    "registered", lang().date(s, a.getRegisteredAt()),
                    "last_login", lang().date(s, a.getLastLogin()),
                    "shared", a.getSharedIps(),
                    "source", shown == null ? "-" : Text.strip(shown.getSource()),
                    "alts", altsLabel);
            sendClickable(sender, line, hover, "/" + altsLabel + " " + a.getName(), true);
        }
        if (r.total > r.accounts.size()) {
            sender.sendMessage(lang().get("alts.truncated", "max", s.altsMaxResults));
        }
        if (!lang().isEmpty("alts.footer")) {
            sender.sendMessage(lang().get("alts.footer"));
        }
    }

    private String banText(Settings s, BanEntry e, boolean active) {
        if (e == null) {
            return lang().raw("alts.ban-none");
        }
        String reason = e.getReason() == null ? lang().raw("alts.no-reason")
                : Text.strip(e.getReason()).replace('\n', ' ');
        String date = lang().date(s, e.getCreated());
        if (!active) {
            return Text.replace(lang().raw("alts.ban-past"), "reason", reason, "date", date);
        }
        String expiry = e.isPermanent() ? lang().raw("alts.ban-expiry-permanent")
                : Text.replace(lang().raw("alts.ban-expiry-until"), "until", lang().date(s, e.getExpires()));
        return Text.replace(lang().raw("alts.ban-active"), "reason", reason, "date", date, "expiry",
                e.isIpBan() ? expiry + lang().raw("alts.ban-ip-tag") : expiry);
    }

    private String staffText(BanEntry e) {
        return e == null || e.getIssuer() == null ? lang().raw("alts.staff-none") : Text.strip(e.getIssuer());
    }

    private String activity(AltAccount a) {
        Player p = Bukkit.getPlayer(a.getUuid());
        if (p != null && p.isOnline()) {
            return plugin.auth().isLoggedIn(a.getUuid())
                    ? lang().raw("alts.activity-online")
                    : lang().raw("alts.activity-unauthed");
        }
        long last = a.getLastActive();
        if (last <= 0) {
            return lang().raw("alts.activity-never");
        }
        return Text.replace(lang().raw("alts.activity-ago"), "time",
                lang().duration(System.currentTimeMillis() - last));
    }

    // ================================================================ yardimcilar

    /** Oyunculara tiklanabilir/ustune gelince bilgi veren mesaj; konsola duz metin. */
    @SuppressWarnings("deprecation")
    private void sendClickable(CommandSender to, String text, String hover, String command, boolean suggest) {
        if (!(to instanceof Player)) {
            to.sendMessage(text);
            return;
        }
        try {
            BaseComponent[] parts = TextComponent.fromLegacyText(text);
            BaseComponent[] hoverParts = TextComponent.fromLegacyText(hover);
            HoverEvent hoverEvent = new HoverEvent(HoverEvent.Action.SHOW_TEXT, hoverParts);
            ClickEvent click = new ClickEvent(suggest ? ClickEvent.Action.SUGGEST_COMMAND : ClickEvent.Action.RUN_COMMAND,
                    command);
            for (BaseComponent c : parts) {
                c.setHoverEvent(hoverEvent);
                c.setClickEvent(click);
            }
            ((Player) to).spigot().sendMessage(parts);
        } catch (Throwable t) {
            to.sendMessage(text);
        }
    }

    private void message(final CommandSender to, final String key, final Object... kv) {
        plugin.tasks().sync(new Runnable() {
            @Override
            public void run() {
                lang().send(to, key, kv);
            }
        });
    }
}
