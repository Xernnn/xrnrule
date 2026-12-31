import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The laptop half of xrnrule: the same engine (:domain) enforcing the same shared blocks on
// websites (through extension/) and desktop apps (through the KWin script in desktop/kwin, or
// Hyprland's sockets).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Java 17 bytecode and API, built by whatever JDK runs Gradle (17 or newer): no toolchain to find.
kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

// The local server's answers leave at once. The JDK's sends the headers and the body one after the
// other, and without this the body waits for the browser to say it has the headers: 40 ms, at every
// question the extension and the pages ask. The JDK reads it once, so the tests are run with it too.
val answerAtOnce = "-Dsun.net.httpserver.nodelay=true"

application {
    applicationName = "xrnrule-desktop"
    mainClass.set("com.xern.xrnrule.desktop.MainKt")
    // A small, always-on daemon: keep the heap and the JIT modest.
    // The heap starts small and grows to what is used: started at the JVM's own guess (a 64th of the
    // machine's memory, so the whole 96 MB here) it kept all of it.
    // Once a minute what the JVM freed of its native memory goes back to the machine: glibc kept it.
    // (Not every Java 17 knows that one, and a JVM stops at an option it doesn't know.)
    applicationDefaultJvmArgs = listOf(
        "-Xmx96m", "-Xms16m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xss512k",
        "-XX:+IgnoreUnrecognizedVMOptions", "-XX:TrimNativeHeapInterval=60000", answerAtOnce,
    )
}

// The laptop's own version: the page's Settings and the sync servers (X-Version) get it. The repo's
// tags are the phone's releases, so `git describe` called this daemon by the phone's number.
version = "0.18.0"

// The checkout it was built from (install.sh builds from one), in the start's log line and over the
// version in Settings, so whether the installed daemon is behind main can be told.
val daemonBuild: Provider<String> = providers.exec {
    commandLine("git", "describe", "--tags", "--always", "--dirty")
    workingDir = rootProject.projectDir
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim() }

val versionFile = tasks.register("daemonVersion") {
    val version = project.version.toString()
    val build = daemonBuild
    val out = layout.buildDirectory.file("generated/version/xrnrule-desktop.version")
    inputs.property("version", version)
    inputs.property("build", build)
    outputs.file(out)
    doLast { out.get().asFile.apply { parentFile.mkdirs() }.writeText("$version\n${build.get()}\n") }
}

// The extension this build was made with, to tell an out-of-date one (see Foreground.extensionVersion).
tasks.processResources {
    from(versionFile)
    from(rootProject.file("extension/manifest.json")) { rename { "extension-manifest.json" } }
    // What the local page shares with the sync server's status page (server/web): the look, the
    // icons, the Insights page, the font and xrnloop's tile. One copy of each, kept there.
    from(rootProject.file("server/web")) {
        include("xrn.css", "ui.js", "insights.js", "MiSansLatinVF.woff2", "xrnloop.svg")
        into("web")
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.dbus.java.core)
    implementation(libs.dbus.java.transport.unixsocket)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(libs.junit)
}

// A failed test's message in full, not only its class and line: AppJsTest's message is everything
// node printed, and on CI the console is the only place to read it.
tasks.test {
    jvmArgs(answerAtOnce)
    // The tests' own temporary folders go in one that is gone after the run: some 150 a run stayed
    // in /tmp. Its path is short, because IdleWatchTest's sockets have 108 letters for theirs, and
    // this checkout's own each time, so the last results still count as up to date.
    val scratch = File(System.getProperty("java.io.tmpdir"), "xt-${Integer.toHexString(rootDir.path.hashCode())}")
    doFirst { scratch.mkdirs() }
    systemProperty("java.io.tmpdir", scratch.path)
    doLast { scratch.deleteRecursively() }
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
    // ServerIconsTest and EndToEndTest run the sync servers themselves (xrnloop's when it is checked
    // out beside this repo). Without them as inputs, a change to a server alone took the last
    // results from the build cache, on CI too, and its tests never ran against it.
    inputs.files(rootProject.file("server/xrnrule-sync.py"), rootProject.file("../xrnloop/server/xrnloop-sync.py"))
        .withPropertyName("syncServers")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
}

// The page on made-up data, to look at it (DemoDaemon.kt): ./gradlew :desktop:demo --args="<port> <empty dir> [empty]"
tasks.register<JavaExec>("demo") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.xern.xrnrule.desktop.DemoDaemonKt")
}
