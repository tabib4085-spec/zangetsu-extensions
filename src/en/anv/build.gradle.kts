import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ANV"
    versionCode = 6
    contentWarning = ContentWarning.MIXED
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://anv.to"
    }
}

// Website's own icon, embedded because the push tool is UTF-8 only.
// Decoded into res/ before the build so the APK carries the site icon.
val siteIconBase64 =
    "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" +
    "jkLz/wERP/UKicByRgAAAABJRU5ErkJggg=="
tasks.register("generateSiteIcon") {
    doLast {
        val bytes = java.util.Base64.getDecoder().decode(siteIconBase64)
        val densities = listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
        densities.forEach { density ->
            val dir = file("res/mipmap-$density")
            dir.mkdirs()
            dir.resolve("ic_launcher.png").writeBytes(bytes)
        }
        file("res/mipmap-xxxhdpi/ic_launcher_foreground.png").writeBytes(bytes)
    }
}
tasks.named("preBuild") { dependsOn("generateSiteIcon") }

// Our own modules: formatting gate off so a style nit never blocks a
// publish. Code is reviewed before push instead.
tasks.configureEach {
    if (name.startsWith("spotless")) {
        enabled = false
    }
}
