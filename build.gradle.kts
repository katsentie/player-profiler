plugins {
    alias(libs.plugins.fabric.loom)
}

base {
    archivesName = properties["archives_base_name"] as String
    version = libs.versions.mod.version.get()
    group = properties["maven_group"] as String
}

repositories {
    maven("https://maven.terraformersmc.com/") { content { includeGroup("com.terraformersmc") } }
}

dependencies {
    minecraft(libs.minecraft)
    // Mod Menu: optional, only compiled against (its entrypoint is only loaded when Mod Menu is installed)
    compileOnly("com.terraformersmc:modmenu:18.1.0-beta.2")
    implementation(libs.fabric.loader)
    implementation(libs.fabric.api)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(libs.versions.jdk.get().toInt()))
    }
}

// ---------------------------------------------------------------------------------------------
// Offline trainer. Plain Java in src/trainer, compiled against the mod's own classes so the
// feature extraction it trains on is the exact code the mod runs live (dev.profiler.core).
// Run:  ./gradlew train            (writes src/main/resources/assets/player-profiler/models/)
// Paths can be overridden with -Pv2=... -Plogs=... -Preplays=...
// ---------------------------------------------------------------------------------------------
val trainer: SourceSet = sourceSets.create("trainer") {
    compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().runtimeClasspath + sourceSets.main.get().output
}

val profile = System.getenv("APPDATA") + "/ModrinthApp/profiles/Fabulously Optimized"

tasks.register<JavaExec>("train") {
    group = "profiler"
    description = "Trains the identity, chat-style, personality and prior models from the recorded corpus."
    dependsOn(tasks.named("trainerClasses"))
    classpath = trainer.runtimeClasspath
    mainClass.set("dev.profiler.trainer.Train")
    maxHeapSize = "4g"
    val v2 = (findProperty("v2") as String?) ?: rootProject.file("../dfc/games/features/v2").absolutePath
    val logs = (findProperty("logs") as String?) ?: "$profile/logs"
    val replays = (findProperty("replays") as String?) ?: "$profile/flashback/replays"
    val extra = (findProperty("extra") as String?) ?: ""
    args(v2, logs, replays, file("src/main/resources/assets/player-profiler/models").absolutePath,
        file("TRAINING-REPORT.md").absolutePath, extra)
}

tasks.register<JavaExec>("sensDiag") {
    group = "profiler"
    description = "Diagnoses mouse-sensitivity fits on the Flashback recordings."
    dependsOn(tasks.named("trainerClasses"))
    classpath = trainer.runtimeClasspath
    mainClass.set("dev.profiler.trainer.SensDiag")
    maxHeapSize = "4g"
    args((findProperty("replays") as String?) ?: "$profile/flashback/replays", (findProperty("extra") as String?) ?: "")
}

tasks.register<JavaExec>("altsDiag") {
    group = "profiler"
    description = "Prints each regular's best alt candidates from a profile folder (read-only; pass a copy)."
    dependsOn(tasks.named("trainerClasses"))
    classpath = trainer.runtimeClasspath
    mainClass.set("dev.profiler.trainer.AltsDiag")
    maxHeapSize = "4g"
    args((findProperty("dir") as String?) ?: "$profile/config/player-profiler", (findProperty("show") as String?) ?: "25")
}

loom {
    runs {
        named("client") {
            vmArg("-Dplayerprofiler.selftest=" + ((findProperty("selftest") as String?) ?: "false"))
        }
    }
}

tasks {
    processResources {
        val propertyMap = mapOf(
            "version" to project.version,
            "mc_version" to libs.versions.minecraft.range.get(),
            "jdk_version" to libs.versions.jdk.get()
        )
        inputs.properties(propertyMap)
        filteringCharset = "UTF-8"
        filesMatching("fabric.mod.json") {
            expand(propertyMap)
        }
    }

    withType<JavaCompile> {
        options.encoding = "UTF-8"
    }
}

tasks.register<JavaExec>("replayProbe") {
    group = "profiler"
    description = "Prints what the history import reads from Flashback replays (-Pfiles=a.zip;b.zip)."
    dependsOn(tasks.named("trainerClasses"))
    classpath = trainer.runtimeClasspath
    mainClass.set("dev.profiler.trainer.ReplayReader")
    maxHeapSize = "4g"
    args((findProperty("files") as String?) ?: "")
}

// One-off history import into the live profile store (run with the game closed). Inputs default to every
// real Minecraft profile on this PC; override with -Pdir= -Pv2= -Preplays=a;b -Plogs=a;b, -Pforce=true to rerun.
tasks.register<JavaExec>("importHistory") {
    group = "profiler"
    description = "Imports Murder Game rounds, real Flashback replays and all game logs into the profile store."
    dependsOn(tasks.named("trainerClasses"))
    classpath = trainer.runtimeClasspath
    mainClass.set("dev.profiler.trainer.HistoryImport")
    maxHeapSize = "6g"
    val appdata = System.getenv("APPDATA") ?: ""
    val profiles = file("$appdata/ModrinthApp/profiles")
    val archived = file("$appdata/ModrinthApp/_ARCHIVED_PROFILES")
    val gameDirs = listOfNotNull(profiles.listFiles()?.toList(), archived.listFiles()?.toList()).flatten()
        .filter { it.isDirectory } + listOf(file("$appdata/.minecraft"))
    val defReplays = gameDirs.map { File(it, "flashback") }.filter { it.isDirectory }.joinToString(";")
    val defLogs = gameDirs.map { File(it, "logs") }.filter { it.isDirectory }.joinToString(";")
    args((findProperty("dir") as String?) ?: "$profile/config/player-profiler",
        (findProperty("v2") as String?) ?: rootProject.file("../dfc/games/features/v2").absolutePath,
        (findProperty("replays") as String?) ?: defReplays,
        (findProperty("logs") as String?) ?: defLogs,
        if (findProperty("force") == "true") "force" else "",
        (findProperty("self") as String?) ?: "",
        (findProperty("only") as String?) ?: "",
        (findProperty("alias") as String?) ?: "",
        if (findProperty("inbox") == "true") "inbox" else "",
        if (findProperty("keepself") == "true") "keepself" else "")
}

tasks.register<JavaExec>("chatDiag") {
    group = "profiler"
    description = "Chat evidence between random pairs of a profile folder (-Pdir=...)."
    dependsOn(tasks.named("trainerClasses"))
    classpath = trainer.runtimeClasspath
    mainClass.set("dev.profiler.trainer.ChatDiag")
    maxHeapSize = "4g"
    args((findProperty("dir") as String?) ?: "$profile/config/player-profiler")
}
