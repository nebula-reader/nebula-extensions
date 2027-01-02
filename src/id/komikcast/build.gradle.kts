import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Komikcast"
    // pkgName id.komikcast sudah dipakai modul voratoon, jadi dibedakan.
    pkgName = "id.komikcastgg"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://komikcast.gg"
    }

    deeplink {
        path("/series/..*")
    }
}
