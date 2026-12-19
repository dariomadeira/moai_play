import java.io.File
import java.security.MessageDigest

plugins {
    id("org.jetbrains.kotlin.jvm")
}

val androidSdkDir: String by project
val androidCompileSdk: String by project
val androidBuildTools: String by project
val androidJar = file("$androidSdkDir/platforms/android-$androidCompileSdk/android.jar")
val ndkDir = file("$androidSdkDir/ndk/28.2.13676358")
// En Windows el NDK sólo trae `ndk-build.cmd`; CreateProcess no autocompleta `.cmd`.
val ndkBuildExe = if (System.getProperty("os.name").lowercase().contains("win")) "ndk-build.cmd" else "ndk-build"
val abis = listOf("armeabi-v7a", "arm64-v8a", "x86_64")

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions.jvmTarget = "17"
}

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }

dependencies {
    compileOnly(project(":contract"))
    compileOnly(files(androidJar))
    // Mismas versiones que Artemis.
    implementation("org.bouncycastle:bcprov-jdk18on:1.81")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.81")
    implementation("org.jcodec:jcodec:0.2.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(files(androidJar))
    testImplementation(kotlin("test-junit"))
}

fun sha256(file: File): String =
    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

fun run(dir: File, command: List<String>) {
    val log = layout.buildDirectory.file("run.log").get().asFile.apply { parentFile.mkdirs() }
    val code = ProcessBuilder(command).directory(dir).redirectErrorStream(true).redirectOutput(log).start().waitFor()
    if (code != 0) logger.error(log.readText())
    require(code == 0) { "${command.first()} falló ($code)" }
}

/** Deja en `dist/` `plugin.dex`, un `.so` por ABI y `manifest.json` con sus SHA-256. */
tasks.register("packagePlugin") {
    dependsOn("jar", "test")
    doLast {
        val dist = rootProject.file("dist").apply { deleteRecursively(); mkdirs() }
        val work = layout.buildDirectory.dir("package-work").get().asFile.apply { deleteRecursively(); mkdirs() }

        val native = rootProject.file("native")
        run(native, listOf("$ndkDir/$ndkBuildExe", "-j8", "NDK_PROJECT_PATH=$native", "APP_ABI=${abis.joinToString(" ")}"))
        val libs = abis.associateWith { abi ->
            file("$native/libs/$abi/libmoonlight-core.so").copyTo(File(dist, "libmoonlight-core-$abi.so"))
        }

        // Sin ofuscar ni optimizar; BouncyCastle y el puente JNI se buscan por nombre.
        val rules = File(work, "r8.pro").apply {
            writeText(
                """
                -dontobfuscate
                -dontoptimize
                -dontwarn **
                -ignorewarnings
                -keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions
                -keep class com.infomak.moai.play.** { *; }
                -keep class com.limelight.nvstream.jni.** { *; }
                -keep class org.bouncycastle.jcajce.provider.** { *; }
                -keep class org.bouncycastle.jce.provider.** { *; }
                """.trimIndent(),
            )
        }
        val contract = project(":contract").tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val jars = configurations.runtimeClasspath.get().files.filter { it.extension == "jar" } +
            tasks.named<Jar>("jar").get().archiveFile.get().asFile
        run(
            work,
            listOf(
                "${System.getProperty("java.home")}/bin/java", "-Xmx2g",
                "-cp", "$androidSdkDir/build-tools/$androidBuildTools/lib/d8.jar",
                "com.android.tools.r8.R8", "--release", "--min-api", "26",
                "--lib", androidJar.path, "--lib", contract.path,
                "--pg-conf", rules.path, "--output", work.path,
            ) + jars.map { it.path },
        )
        require(!File(work, "classes2.dex").exists()) { "El plugin no entra en un solo .dex" }
        val dex = File(work, "classes.dex").copyTo(File(dist, "plugin.dex"))

        File(dist, "manifest.json").writeText(
            """
{
  "id": "moai_play",
  "nombre": "Moai Play (juegos de la PC)",
  "version": "${project.version}",
  "contractVersion": 1,
  "entryClass": "com.infomak.moai.play.MoaiPlayPlugin",
  "dex": { "path": "${dex.name}", "sha256": "${sha256(dex)}" },
  "nativeLibs": {
${libs.entries.joinToString(",\n") { (abi, so) -> """    "$abi": { "path": "${so.name}", "sha256": "${sha256(so)}" }""" }}
  }
}
""".trimStart(),
        )
    }
}
