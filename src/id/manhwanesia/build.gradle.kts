import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Manhwanesia"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "id"
        baseUrl = "https://read.manhwanesia.id"
    }

    deeplink {
        path("/manga/..*")
        path("/baca/..*")
    }
}
