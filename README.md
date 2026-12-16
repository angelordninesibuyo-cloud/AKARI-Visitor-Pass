# Akari Visitor Pass – Android App

Android app (WebView kiosk) na nagbubukas ng Akari Visitor Pass System mula sa local Ubuntu server.
Ang GitHub Actions ang gumagawa ng APK, kaya hindi kailangan ng Android Studio.

## Ano ang laman ng app

- Fullscreen kiosk: walang status bar o nav bar, laging bukas ang screen, at hindi lumalabas ang app kapag pinindot ang Back
- Ise-set ang server URL sa loob ng app (unang bukas), kaya hindi kailangang i-rebuild kapag nagpalit ng IP
- Admin settings: **i-tap nang 5 beses ang kanang-itaas na sulok**, tapos ilagay ang PIN (default **1234**)
- Gumagana ang camera / photo upload / QR (`<input type="file">` at `getUserMedia`)
- Kapag offline ang server, may "Hindi makakonekta" screen na awtomatikong nagre-retry kada 10 segundo
- Gumagana sa `http://` (local, walang SSL)
- **Local bridge para sa camera:** binubuksan ng app ang page sa `http://127.0.0.1:8765`, at ipinapasa ang traffic sa server. Kaya gumagana ang live camera (`getUserMedia`) kahit walang HTTPS ang server

---

## 1. Ihanda ang server

1. **Static IP para sa Ubuntu server.** Mag-set ng DHCP reservation sa router (hal. `192.168.1.50`).
2. **Buksan ang port sa firewall** kung naka-on ang ufw:
   ```bash
   sudo ufw allow 8080/tcp     # palitan ng port ng Docker container mo
   ```
3. Subukan muna sa browser ng tablet: `http://192.168.1.50:8080`. Kapag bumukas doon, gagana rin sa app.

## 2. I-upload sa GitHub

1. Sa github.com, gumawa ng bagong repo (puwedeng **Private**), hal. `akari-visitor-android`.
2. I-push ang folder na ito:
   ```bash
   cd AkariVisitorPass
   git init
   git add .
   git commit -m "Akari Visitor Pass Android app"
   git branch -M main
   git remote add origin https://github.com/USERNAME/akari-visitor-android.git
   git push -u origin main
   ```
   (O sa website: **Add file → Upload files**. Siguraduhing kasama ang folder na `.github`.)

## 3. Kunin ang APK

1. Sa repo, pumunta sa tab na **Actions**, tapos sa **Build APK** (mga 3–5 minuto bago matapos).
2. Kapag berde na ✅, buksan ang run at i-download ang **AkariVisitorPass-APK** sa ilalim ng *Artifacts* (zip ito, nasa loob ang `.apk`).
3. Para mag-build ulit nang manu-mano: **Actions → Build APK → Run workflow**.

## 4. I-install sa tablet

1. Ilipat ang `.apk` sa tablet (USB, Google Drive, o i-download nang direkta).
2. Payagan ang **Install unknown apps** para sa file manager o browser na gagamitin.
3. Buksan ang app → ilagay ang **Server URL** (hal. `http://192.168.1.50:8080`) at ang PIN → **I-save**.
4. Payagan ang Camera kapag hiningi.

## 5. (Inirerekomenda) Kiosk lock

- **Settings → Security → Screen pinning (App pinning)**: i-on ito, tapos i-pin ang Akari Visitor Pass para hindi makalabas ang bisita.
- Para lumabas: 5 tap sa kanang-itaas → PIN → **Isara ang app** (o i-unpin).

---

## Mga update nang hindi nag-uuninstall (signed release)

Bawat GitHub build ay may bagong *debug key*, kaya kapag nag-update ka, kailangang i-uninstall muna ang luma.
Para tuloy-tuloy ang update, gumawa ng sariling keystore **nang isang beses lang**. Puwede ito sa Ubuntu server:

```bash
keytool -genkeypair -v -keystore akari-release.jks -alias akari \
  -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 akari-release.jks > akari-release.b64
```

Sa GitHub repo: **Settings → Secrets and variables → Actions → New repository secret**:

| Secret | Laman |
|---|---|
| `KEYSTORE_BASE64` | laman ng `akari-release.b64` |
| `KEYSTORE_PASSWORD` | password ng keystore |
| `KEY_ALIAS` | `akari` |
| `KEY_PASSWORD` | password ng key (kadalasan pareho sa keystore) |

Pagkatapos nito, *signed release APK* na ang gagawin ng Actions. I-uninstall nang isang beses ang debug version, tapos i-install ang release. Mula noon, tuloy-tuloy na ang update.
⚠️ Itago nang maayos ang `akari-release.jks`. Huwag itong i-commit sa repo.

---

## Troubleshooting

| Problema | Solusyon |
|---|---|
| "Hindi makakonekta sa server" | Pareho ba ang Wi-Fi ng tablet at server? Tama ba ang IP at port? Bukas ba ang firewall? |
| Gumagana sa browser pero hindi sa app | Siguraduhing may `http://` at port sa URL sa Settings |
| Hindi bumubukas ang camera | Settings ng Android → Apps → Akari Visitor Pass → Permissions → Camera: Allow. Ang address ng page sa app ay dapat `127.0.0.1:8765` (awtomatiko ito kapag `http://` ang server URL) |
| Natatakpan ng keyboard ang form | I-scroll pataas. Sa Android 10 pababa, limitasyon ito ng fullscreen mode |
| Nakalimutan ang PIN | Settings ng Android → Apps → Akari Visitor Pass → Storage → Clear data (babalik sa 1234 at hihingin ulit ang URL) |
| Gustong gamitin sa labas ng opisina | Kailangan ng VPN (hal. Tailscale) o i-expose ang server online, at mas mainam kung may HTTPS |

## Mga file

```
.github/workflows/build.yml   GitHub Actions: build ng APK
app/src/main/java/.../MainActivity.java   ang buong app (WebView, settings, camera, offline)
app/src/main/AndroidManifest.xml          permissions, cleartext HTTP
app/src/main/res/mipmap-*/              app icon (magenta badge + check), lahat ng sukat
icon-512.png                              512 px na kopya ng icon
```
