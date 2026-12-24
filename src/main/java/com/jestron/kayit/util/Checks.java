package com.jestron.kayit.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Dogrulama yardimcilari (e-posta, kullanici adi, UUID anahtari, kod).
 */
public final class Checks {

    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_.*]{1,32}$");
    private static final Pattern HEX32 = Pattern.compile("^[0-9a-f]{32}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private Checks() {
    }

    public static boolean isEmail(String s) {
        return s != null && s.length() <= 254 && EMAIL.matcher(s).matches();
    }

    public static boolean isPlayerName(String s) {
        return s != null && NAME.matcher(s).matches();
    }

    /** UUID'yi tiresiz kucuk harf 32 karakterli anahtara cevirir; gecersizse null. */
    public static String uuidKey(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim().replace("-", "").toLowerCase(Locale.ROOT);
        return HEX32.matcher(s).matches() ? s : null;
    }

    public static String uuidKey(UUID uuid) {
        return uuid == null ? null : uuidKey(uuid.toString());
    }

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:.]*:[0-9a-fA-F:.]*:[0-9a-fA-F:.%\\w]*$");

    /** Metin bir IPv4/IPv6 adresi mi? (alan adi sorgusu yapmaz) */
    public static boolean isIp(String s) {
        return s != null && (IPV4.matcher(s).matches() || IPV6.matcher(s).matches());
    }

    /** Kaydedilip karsilastirilabilecek bir adres mi? */
    public static boolean usableIp(String s) {
        return s != null && !s.isEmpty() && !"unknown".equals(s);
    }

    /**
     * Adi ayni olan iki kaydin kimlikleri ayni kisiyi gosterebilir mi? Iki farkli Mojang (v4) kimligi ayni kisi
     * degildir (adi devralmistir); cevrimdisi kimlikler ise adin buyuk/kucuk harfiyle degisir.
     */
    public static boolean compatible(String keyA, String keyB) {
        return keyA == null || keyB == null || keyA.equals(keyB)
                || !(keyA.charAt(12) == '4' && keyB.charAt(12) == '4');
    }

    /** Cevrimdisi modda sunucunun bu ada verdigi kimlik. */
    public static UUID offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    public static UUID parseUuid(String raw) {
        String key = uuidKey(raw);
        if (key == null) {
            return null;
        }
        String dashed = key.substring(0, 8) + "-" + key.substring(8, 12) + "-" + key.substring(12, 16)
                + "-" + key.substring(16, 20) + "-" + key.substring(20);
        try {
            return UUID.fromString(dashed);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    public static String randomDigits(int length) {
        int len = Math.max(4, Math.min(10, length));
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(RANDOM.nextInt(10));
        }
        return sb.toString();
    }

    /** Zamanlama saldirilarina karsi sabit sureli karsilastirma. */
    public static boolean safeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
