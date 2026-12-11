# Eş Dinle

Bir telefonda çalan sesi (TikTok, YouTube, Spotify, oyun…) başka telefonlara **anında** gönderir.
Herkes kendi Bluetooth kulaklığıyla aynı sesi dinler.

## Kurulum

1. Bu repoya her yükleme yapıldığında GitHub, APK'yı kendisi derler (**Actions** sekmesi, yaklaşık 3–5 dakika).
2. Bittiğinde **Releases** bölümüne `EsDinle.apk` düşer. Telefondan oraya girip indir.
3. Açınca "bilinmeyen kaynaklardan yükleme" izni ister, ver ve kur.
4. Uygulamayı iki telefona da kur.

## Kullanım

- **Yayıncı** (sesi paylaşan): *Sesimi paylaş*'a bas, izinleri ver. Android 14+ sorarsa **tüm ekranı paylaş**'ı seç (ekran görüntüsü gönderilmez, sadece ses alınır).
- **Dinleyici**: *Dinle*'ye bas. Yayıncıyı kendisi bulur. Bulamazsa yayıncı ekranındaki IP'yi kutuya yaz.

### En düşük gecikme

Yayıncı telefonda **hotspot** aç, dinleyici ona bağlansın. Ses internete çıkmaz, iki telefon arasında doğrudan gider.

### Eşitleme

- **Eşit mod** (yayıncıda): Yayıncının kendi sesi de uygulamadan geçer ve diğer kulaklıkla aynı ana kadar bekletilir. Video biraz önde oynar ama iki kulaklık tam aynı anda duyar. Bu modda yayıncının sesi ekrandaki ses ayarından açılıp kısılır.

- **Otomatik eşitle** (dinleyicide): Videoyu durdur, iki kulaklığı da dinleyici telefonun mikrofonuna yakın tut. Yayıncı saniyede bir tık çalar, dinleyici aynı tıkı farklı perdeden çalar. Mikrofon ikisini ayırt edip aradaki farkı milisaniye olarak ölçer ve gecikmeyi kendisi ayarlar. Dinleyicinin kulaklığı daha yavaşsa bunu söyler: yavaş kulaklığı yayıncı telefona bağlayın.
- **Tık testi**: Yayıncıda aç. İki kulaklıkta da tıklar duyulur. Dinleyicide *Ek gecikme*'yi tıklar üst üste binene kadar ayarla.
- **Ses dengesi**: Bir kulaklık diğerinden kısık ya da yüksekse dinleyicide ±12 dB ayarla.
- **Ses seviyesi yayıncıyı takip etsin**: Yayıncı sesi açıp kısınca dinleyici de aynı seviyeye gelir.

## Güncelleme

Uygulamanın altındaki **Güncelle** düğmesi GitHub'daki son sürümü indirip üstüne kurar. Android yalnızca bir onay ister.
Bunun çalışması için repoda `KEYSTORE_B64` ve `KEYSTORE_PASS` secret'ları olmalı (her sürüm aynı anahtarla imzalansın diye).

## Bilmen gerekenler

- Yayıncı için **Android 10+** gerekir. Dinleyici Android 7+ olabilir.
- Bazı uygulamalar seslerinin yakalanmasını engeller. Bunların sesi gitmez.
- Ses sıkıştırılmadan gider (yaklaşık 1,5 Mbit/sn). Yerel ağda sorun olmaz.

## Teknik

- 48 kHz stereo 16 bit PCM, 5 ms'lik UDP paketleri (port 47800)
- Yayıncı her saniye anons yapar (UDP 47801), dinleyici kendisi bulur
- Dinleyicide kendini ayarlayan tampon: kesinti olursa büyür, sorunsuz gidince küçülür, birikirse eski paketleri atar
- Wi-Fi düşük gecikme kilidi (Android 10+), düşük gecikmeli AudioTrack
