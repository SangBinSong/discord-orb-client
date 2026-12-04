import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuiltArtifactsLoader
import com.android.build.api.variant.FilterConfiguration
import io.github.sangbinsong.discordorb.gradle.ApkArtifactSource
import io.github.sangbinsong.discordorb.gradle.ApkNaming
import io.github.sangbinsong.discordorb.gradle.ApkNamingSpec
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.time.LocalDate

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

abstract class CopyNamedFlutterApksTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkFolder: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @get:Internal
    abstract val flutterApkDir: DirectoryProperty

    @get:Internal
    abstract val gitRepoDir: DirectoryProperty

    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val versionCode: Property<Int>

    @get:Input
    abstract val buildTypeName: Property<String>

    @TaskAction
    fun copyNamedApks() {
        val builtArtifacts = builtArtifactsLoader.get().load(apkFolder.get())
            ?: throw GradleException(
                "Failed to load built APK artifacts from ${apkFolder.get().asFile.absolutePath}"
            )

        val sources = builtArtifacts.elements.map { element ->
            val abi = element.filters
                .firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier
            ApkArtifactSource(
                sourceFile = File(element.outputFile),
                abi = abi,
            )
        }

        val gitMetadata = ApkNaming.resolveGitMetadata(gitRepoDir.get().asFile)
        val result = ApkNaming.syncNamedApks(
            outputDir = flutterApkDir.get().asFile,
            artifacts = sources,
            baseSpec = ApkNamingSpec(
                versionName = versionName.get(),
                versionCode = versionCode.get(),
                buildType = buildTypeName.get(),
                date = LocalDate.now(),
                gitSha = gitMetadata.shortSha,
                isDirty = gitMetadata.isDirty,
            ),
        )

        result.deletedFiles.forEach { deleted ->
            logger.info("Removed stale named APK: {}", deleted.name)
        }
        result.copiedFiles.forEach { copied ->
            logger.lifecycle("Copied named APK: {}", copied.name)
        }
    }
}

android {
    namespace = "io.github.sangbinsong.discord_orb"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "io.github.sangbinsong.discord_orb"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = flutter.minSdkVersion
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    buildTypes {
        release {
            // TODO: Add your own signing config for the release build.
            // Signing with the debug keys for now, so `flutter run --release` works.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

val flutterVersionNameValue: String = flutter.versionName
val flutterVersionCodeValue: Int = flutter.versionCode
val clientRootDir = rootProject.layout.projectDirectory.dir("..")
val flutterApkOutputDir = layout.buildDirectory.dir("outputs/flutter-apk")

androidComponents {
    onVariants { variant ->
        val buildType = variant.buildType ?: return@onVariants
        val variantCap = variant.name.replaceFirstChar { it.uppercaseChar() }
        val copyNamedApksTask = tasks.register<CopyNamedFlutterApksTask>(
            "copyNamedFlutterApks$variantCap"
        ) {
            group = "build"
            description = "Copies Flutter APK outputs for ${variant.name} using the discord-orb naming convention."
            apkFolder.set(variant.artifacts.get(SingleArtifact.APK))
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
            flutterApkDir.set(flutterApkOutputDir)
            gitRepoDir.set(clientRootDir)
            versionName.set(flutterVersionNameValue)
            versionCode.set(flutterVersionCodeValue)
            buildTypeName.set(buildType)
            outputs.upToDateWhen { false }
        }

        tasks.matching { it.name == "assemble$variantCap" }.configureEach {
            finalizedBy(copyNamedApksTask)
        }
    }
}
