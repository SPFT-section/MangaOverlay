pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "MangaOverlay"
include(":core", ":lang", ":scan", ":track", ":app")
