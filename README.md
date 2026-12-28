# Nebula Extensions

Repo extension resmi Nebula — Manhwa Reader. Semua extension Indonesia yang hidup (79) + MangaDex + Webtoons.com
(Kiryuu, Natsu, Shinigami, Komiku.com, Komikindo, BacaKomik, Manhwa Indo,
Luvyaa, Rosyscans, Roseveil, Ainz Scans, MangaDex), fork dari
[keiyoushi/extensions-source](https://github.com/keiyoushi/extensions-source)
(Apache-2.0, lihat LICENSE).

## Pasang repo (opt-in)

Di Nebula: Pengaturan → Extension stores → tambah URL:

```
https://raw.githubusercontent.com/nebula-reader/nebula-extensions/repo/index.json
```

Atau deeplink: `nebula://extension-store?url=https://raw.githubusercontent.com/nebula-reader/nebula-extensions/repo/index.json`

Catatan: extension yang sudah terpasang dari repo Keiyoushi harus di-uninstall
dulu sebelum versi Nebula (signing key berbeda) bisa dipasang. Switch default
+ migrasi signer menyusul di update APK Nebula berikutnya.

## Build

CI GitHub Actions (`.github/workflows/build.yml`) meng-compile semua extension.
APK hasil CI ditandatangani lokal dengan keystore extension Nebula
(tidak disimpan di repo), lalu `index.json`/`repo.json`/`index.min.json`
+ `apk/` + `icon/` diterbitkan ke branch `repo`.

Signing key fingerprint (SHA-256):
`c5ac2c2e33b4b86ad099aebc43ad5b2a51c79a7f0443f91b8605bf9da111dfb0`

© zalldev
