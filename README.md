# ItemLog

Yetkililer için item takip eklentisi. Takip edilen itemlerin **yere atılmasını, yerden alınmasını ve ölümde düşmesini** loglar; kimin kime ne verdiğini zincir halinde gösterir.

**Uyumluluk:** Spigot / Paper / Purpur **1.16.5 – 1.21.x** · Java 8+ · tek JAR

## Özellikler

- Atma → alma zinciri (item yerde birleşse bile bağlantı korunur)
- Ölüm düşüşü ve ölüden alma kaydı
- İki oyuncu arası takas geçmişi (`/itemlog a takas b`)
- GUI: sayfalama, tür filtresi, detay ekranı, bağlı kayda geçiş
- Detaydan konuma ışınlanma ve itemin birebir kopyasını alma
- Shulker içeriği görüntüleme
- Materyal joker karakteri (`NETHERITE_*`), dünya/koordinat bölge filtresi
- SQLite (varsayılan) veya MySQL/MariaDB
- Otomatik eski kayıt temizleme (`retention-days`)
- Tüm veritabanı işleri ana thread dışında; yazmalar tek sıralı kuyrukta

## Komutlar

| Komut | Açıklama | Yetki |
|---|---|---|
| `/itemlog` | Kendi logların | `itemlog.use` |
| `/itemlog <oyuncu>` | Oyuncunun logları | `itemlog.others` |
| `/itemlog <oyuncu> takas` | Sen ↔ oyuncu transferleri | `itemlog.takas` |
| `/itemlog <a> takas <b>` | a ↔ b transferleri | `itemlog.takas` + `itemlog.others` |
| `/itemlog reload`, `/itemlogreload` | Konfigürasyonu yenile | `itemlog.reload` |

Diğer yetkiler: `itemlog.teleport` (ışınlanma), `itemlog.give` (kopya alma), `itemlog.*` (hepsi). Hepsi varsayılan olarak OP.

## Kurulum

1. [Releases](https://github.com/jesthub25/ItemLog/releases) sayfasından `ItemLog-x.y.z.jar` indir.
2. `plugins/` klasörüne at, sunucuyu başlat.
3. `plugins/ItemLog/config.yml` dosyasını düzenle, `/itemlog reload`.

> `database` bölümündeki değişiklikler için sunucu yeniden başlatılmalıdır.

## Derleme

```bash
mvn clean package
# çıktı: target/ItemLog-<sürüm>.jar
```

Her değişiklikte Spigot / Paper / Purpur sunucuları gerçekten başlatılıp botlarla denenir ("Sunucu testleri").

Her `v*` etiketi GitHub Actions ile derlenip otomatik olarak release'e eklenir.

## Sürüm notları

### 1.2.0
- **Düzeltme:** Envanter dolduğu için yığının bir kısmı alınınca miktar yanlış yazılıyor, kalanı alan kişi atana bağlanmıyordu. Artık her parça ayrı izlenir.
- **Düzeltme:** Farklı oyuncuların attığı itemler yerde birleşince alış yalnız ilk atana yazılıyordu. Artık her atan için ayrı kayıt oluşur.
- **Düzeltme:** 1.16–1.17'de `/give` komutu sahte "yere atma" kaydı üretiyordu.
- **Düzeltme:** Paper'da başka bir eklentinin iptal ettiği ölümler de loglanıyordu.
- **Düzeltme:** Ölüm düşüşleri yerdeki itemle doğduğu anda eşleşir (yakın taramasında kaçan/karışan olabiliyordu).
- **Düzeltme:** `config.yml` bozukken reload sessizce varsayılan ayarlara dönüyordu. Artık hata gösterilir, eski ayarlar korunur.
- **Düzeltme:** Veritabanı kısa süre erişilemezse loglar kayboluyordu. Artık bellekte bekler, bağlantı gelince yazılır.
- **Düzeltme:** MySQL bağlantı zaman aşımı tüm sunucuyu (diğer eklentileri) etkiliyordu.
- **Hız:** Loglar toplu transaction ile yazılır; liste sorgusu 500 bin kayıtta ~186 ms → ~0,1 ms; isim önbelleği tabloyu düzenli taramaz; sandık tıklamalarında gereksiz blok kopyası alınmaz; eski kayıt temizliği parça parça yapılır.
- `settings.name-cache-refresh-seconds` kaldırıldı (artık gerekmiyor, eski config'te kalması sorun değil).
- 1.16.5 – 1.21.11 arası 17 gerçek sunucuda botlarla otomatik test eklendi (`test/integration`).

### 1.1.0
- 1.16.5 – 1.21.x arası tüm Spigot tabanlı sunucularda çalışacak şekilde yeniden yazıldı (Adventure / InventoryView / Enchantment bağımlılığı kaldırıldı, Java 8 bytecode).
- **Düzeltme:** SQLite bağlantısı ilk sorgudan sonra kapanıyordu.
- **Düzeltme:** `getOrDefault` derleme hatası, `Location#getNearbyEntities` (Paper'a özel) kullanımı.
- **Düzeltme:** Sayfada tıklanan satır, araya yeni log girince yanlış kaydı açabiliyordu.
- **Düzeltme:** Son sayfada "ileri" tıklanınca boş sayfaya geçiliyordu.
- **Düzeltme:** Takas listesinden detaya girip geri dönünce normal listeye düşüyordu.
- **Düzeltme:** Çevrimdışı oyuncu adı ana thread'de Mojang'a soruluyordu (lag).
- **Düzeltme:** Reload sırasında async thread'ler yarım yüklenmiş config görebiliyordu.
- **Düzeltme:** Envanter doluyken kopya alınan item kayboluyordu.
- **Yeni:** item birleşme takibi, bağlı kayda geçiş, `/itemlog a takas b`, joker materyaller, olay türü aç/kapa, kayıt saklama süresi, tarih biçimi/saat dilimi ayarı, yenile butonu.
- Kapanışta bekleyen tüm loglar yazılır.
