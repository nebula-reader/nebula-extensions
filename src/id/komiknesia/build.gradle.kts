import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "KomikNesia"
    versionCode = 9
    contentWarning = ContentWarning.MIXED

    source {
        lang = "id"
        baseUrl = "https://komiknesia.web.id"
    }

    deeplink {
        host("komiknesia.web.id")
        host("komiknesia.cc")
        host("komiknesiaku.com")
        host("v1.komiknesiaku.com")
        host("v2.komiknesiaku.com")
        path("/komik/..*")
    }
}
