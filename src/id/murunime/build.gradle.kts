import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Murunime"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://murunime.blog"
    }

    deeplink {
        path("/komik/manga/..*")
        path("/baca/..*")
    }
}
