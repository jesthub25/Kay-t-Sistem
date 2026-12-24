## KayitPlugin v2.1.0

**RoseAC bağlantısı.** `/hesaplar` ve banlı alt hesap uyarısı ban bilgisini artık RoseAC'nin kendi ban sisteminden alır.

### Yeni
- **RoseAC ana ban kaynağı** (RoseAC 1.7.0+). Ban ve af, komuttan, menüden, Discord'dan ya da hile cezasından gelse de `/hesaplar`'da **anında** görünür. Eski banlar RoseAC'nin veritabanından (SQLite ya da MySQL) okunur. RoseAC aynı sunucudaysa **hiçbir ayar gerekmez**.
- `/hesaplar` en üstte durumu söyler: oyuncu **şu an banlı** / kendisi temiz ama **banlı alt hesabı var** / **aktif ban yok**.
- Hiç kayıt olmamış ama banlanmış oyuncular sorgulanabilir; aynı IP'den banlanmış kayıtsız hesaplar da listelenir.
- Taranan IP yasaklıysa `IP yasağı` satırı çıkar. Banlı hesaplar listede öne alınır.
- `security.lockout-minutes` (varsayılan 5): yanlış şifre sınırını aşan, aynı IP'den o hesaba 5 dakika giremez. `/sifresifirla` kilidi kaldırır, `0` kapatır.

### Düzeltilen hatalar
- Ban kaynağı bir an okunamazsa banlı hesaplar "Temiz" görünüyordu → son bilinen banlar korunur.
- RoseAC'de menüden ya da Discord'dan verilen af, komut izleyicinin eski kaydı yüzünden "banlı" görünmeye devam edebiliyordu.
- Çevrimdışı modda adın büyük/küçük harfi değişince ban eşleşmiyordu.
- Uzun listelerde sorgulanan ya da banlı hesap kırpılan kısımda kalabiliyordu.
- Yanlış şifre sayacı yeniden bağlanınca sıfırlanıyordu.
- Aynı IP'den eş zamanlı oturum limiti kayıt olurken ve oturum hatırlamada uygulanmıyordu.
- E-posta kodu beklenirken ya da aynı anda kayıt olunurken IP / e-posta kayıt limiti aşılabiliyordu.
- `/kayitsistemi yenile` sırasında arka plandaki işlemler yarım okunmuş ayar görebiliyordu.

### Test
Gerçek Paper sunucularında 1.16.5 – 1.21.11 arası 10 sürüm; ayrıca RoseAC (SQLite ve MySQL), AdvancedBan ve EssentialsX ile botlarla uçtan uca.

### Güncelleme
JAR'ı değiştirip sunucuyu yeniden başlatın. Eski `config.yml`, dil dosyaları ve veritabanı aynen çalışır.

---

**English:** RoseAC (1.7.0+) is now the primary ban source for `/alts` and the banned-alt alert: active bans are read live, past bans from RoseAC's SQLite/MySQL database, no setup needed. `/alts` now states whether the player is banned, has banned alts, or is clean; it also covers never-registered banned players and IP bans. Adds a wrong-password lockout and fixes several ban-matching and IP-limit bugs.
