import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MovieBox"
    versionCode = 1
    // Full catalog includes adult-animation rows, so not SAFE.
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        // Mirror rotation observed themoviebox.xyz -> movieboxwatch.com (Phase 1).
        baseUrl {
            mirrors(
                "https://themoviebox.xyz",
                "https://movieboxwatch.com",
            )
        }
    }
}
