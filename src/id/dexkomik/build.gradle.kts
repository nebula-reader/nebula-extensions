import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "DexKomik"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://dexkomik.web.id"
    }

    deeplink {
        path("/comic/..*")
        path("/chapter/..*")
    }
}
