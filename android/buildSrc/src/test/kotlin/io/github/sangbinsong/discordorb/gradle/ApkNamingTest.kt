package io.github.sangbinsong.discordorb.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApkNamingTest {

    private val fixedDate = LocalDate.of(2026, 12, 4)

    @Test
    fun `formats clean universal release apk filename`() {
        val fileName = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 1,
                buildType = "release",
                date = fixedDate,
                gitSha = "217fe2a",
                isDirty = false,
                abi = null,
            )
        )

        assertEquals("discord-orb-v0.1.0-b1-release-20261204-217fe2a.apk", fileName)
    }

    @Test
    fun `formats dirty universal debug and profile apk filenames`() {
        val debugName = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 1,
                buildType = "DEBUG",
                date = fixedDate,
                gitSha = "217FE2A",
                isDirty = true,
                abi = "",
            )
        )
        val profileName = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 12,
                buildType = "profile",
                date = fixedDate,
                gitSha = "217fe2a",
                isDirty = true,
                abi = "   ",
            )
        )

        assertEquals("discord-orb-v0.1.0-b1-debug-20261204-217fe2a-dirty.apk", debugName)
        assertEquals("discord-orb-v0.1.0-b12-profile-20261204-217fe2a-dirty.apk", profileName)
    }

    @Test
    fun `formats split-per-abi apk filenames for clean and dirty builds`() {
        val cleanArm64 = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 1,
                buildType = "release",
                date = fixedDate,
                gitSha = "217fe2a",
                isDirty = false,
                abi = "arm64-v8a",
            )
        )
        val dirtyArmv7 = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 1,
                buildType = "release",
                date = fixedDate,
                gitSha = "217fe2a",
                isDirty = true,
                abi = "armeabi-v7a",
            )
        )
        val dirtyX8664 = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 1,
                buildType = "release",
                date = fixedDate,
                gitSha = "217fe2a",
                isDirty = true,
                abi = "x86_64",
            )
        )

        assertEquals("discord-orb-v0.1.0-b1-release-20261204-217fe2a-arm64-v8a.apk", cleanArm64)
        assertEquals("discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-armeabi-v7a.apk", dirtyArmv7)
        assertEquals("discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-x86_64.apk", dirtyX8664)
    }

    @Test
    fun `falls back to nogit and omits dirty when git sha is unavailable`() {
        val fromFallback = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 1,
                buildType = "release",
                date = fixedDate,
                gitSha = "",
                isDirty = true,
                abi = null,
            )
        )
        val explicitNoGitWithAbi = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "0.1.0",
                versionCode = 1,
                buildType = "release",
                date = fixedDate,
                gitSha = GitMetadata.FALLBACK_SHA,
                isDirty = true,
                abi = "arm64-v8a",
            )
        )

        assertEquals("discord-orb-v0.1.0-b1-release-20261204-nogit.apk", fromFallback)
        assertEquals("discord-orb-v0.1.0-b1-release-20261204-nogit-arm64-v8a.apk", explicitNoGitWithAbi)
    }

    @Test
    fun `normalizes unsafe characters in versionName`() {
        assertEquals("0.1.0", ApkNaming.sanitizeVersionName("0.1.0"))
        assertEquals("1.2.3-beta.1", ApkNaming.sanitizeVersionName("1.2.3-beta.1"))
        assertEquals("1.2.3-45", ApkNaming.sanitizeVersionName("1.2.3+45"))
        assertEquals("1.0.0-hotfix-rc1", ApkNaming.sanitizeVersionName("1.0.0/hotfix:rc1*?"))
        assertEquals("0.2.0-alpha", ApkNaming.sanitizeVersionName("  0.2.0 alpha  "))
        assertEquals("1.0.0", ApkNaming.sanitizeVersionName("../1.0.0"))
        assertEquals("1.2.3", ApkNaming.sanitizeVersionName("1..2..3"))
        assertEquals("unknown", ApkNaming.sanitizeVersionName("   ///...   "))

        val formatted = ApkNaming.formatApkFileName(
            ApkNamingSpec(
                versionName = "1.0.0+rc/1 beta",
                versionCode = 7,
                buildType = "release",
                date = fixedDate,
                gitSha = "217fe2a",
                isDirty = false,
                abi = null,
            )
        )
        assertEquals("discord-orb-v1.0.0-rc-1-beta-b7-release-20261204-217fe2a.apk", formatted)
    }

    @Test
    fun `resolves git metadata for clean, dirty, and unavailable git`(@TempDir tempDir: File) {
        val clean = ApkNaming.resolveGitMetadata(tempDir) { _, cmd ->
            when (cmd[1]) {
                "rev-parse" -> CommandResult(0, "217fe2a\n")
                "status" -> CommandResult(0, "")
                else -> error("Unexpected command: $cmd")
            }
        }
        assertEquals(GitMetadata(shortSha = "217fe2a", isDirty = false), clean)

        val dirty = ApkNaming.resolveGitMetadata(tempDir) { _, cmd ->
            when (cmd[1]) {
                "rev-parse" -> CommandResult(0, "217fe2a\n")
                "status" -> CommandResult(0, " M android/app/build.gradle.kts\n")
                else -> error("Unexpected command: $cmd")
            }
        }
        assertEquals(GitMetadata(shortSha = "217fe2a", isDirty = true), dirty)

        val failed = ApkNaming.resolveGitMetadata(tempDir) { _, _ ->
            CommandResult(128, "")
        }
        assertEquals(GitMetadata(shortSha = GitMetadata.FALLBACK_SHA, isDirty = false), failed)

        val thrown = ApkNaming.resolveGitMetadata(tempDir) { _, _ ->
            throw IllegalStateException("git missing")
        }
        assertEquals(GitMetadata(shortSha = GitMetadata.FALLBACK_SHA, isDirty = false), thrown)
    }

    @Test
    fun `matches only managed apk filenames for the target buildType`() {
        assertTrue(
            ApkNaming.isManagedApkForBuildType(
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty.apk",
                "release",
            )
        )
        assertTrue(
            ApkNaming.isManagedApkForBuildType(
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-arm64-v8a.apk",
                "release",
            )
        )
        assertFalse(
            ApkNaming.isManagedApkForBuildType(
                "discord-orb-v0.1.0-b1-debug-20261204-217fe2a-dirty.apk",
                "release",
            )
        )
        assertFalse(
            ApkNaming.isManagedApkForBuildType(
                "app-release.apk",
                "release",
            )
        )
        assertFalse(
            ApkNaming.isManagedApkForBuildType(
                "app-arm64-v8a-release.apk",
                "release",
            )
        )
        assertFalse(
            ApkNaming.isManagedApkForBuildType(
                "app-release.apk.sha1",
                "release",
            )
        )
        assertFalse(
            ApkNaming.isManagedApkForBuildType(
                "discord-orb-v1.0.0-debug-b2-release-20261204-217fe2a.apk",
                "debug",
            )
        )
    }

    @Test
    fun `syncs named apks while isolating buildTypes and preserving default flutter outputs`(
        @TempDir tempDir: File,
    ) {
        val sourceDir = File(tempDir, "sources").apply { mkdirs() }
        val outputDir = File(tempDir, "flutter-apk").apply { mkdirs() }

        // Default Flutter artifacts that must NEVER be deleted
        val defaultRelease = File(outputDir, "app-release.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val defaultReleaseSha = File(outputDir, "app-release.apk.sha1").apply { writeText("abc") }
        val defaultDebug = File(outputDir, "app-debug.apk").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val defaultDebugSha = File(outputDir, "app-debug.apk.sha1").apply { writeText("def") }

        val universalReleaseSrc = File(sourceDir, "app-release.apk").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val debugSrc = File(sourceDir, "app-debug.apk").apply { writeBytes(byteArrayOf(40, 50, 60)) }
        val armv7Src = File(sourceDir, "app-armeabi-v7a-release.apk").apply { writeBytes(byteArrayOf(70, 71)) }
        val arm64Src = File(sourceDir, "app-arm64-v8a-release.apk").apply { writeBytes(byteArrayOf(80, 81)) }
        val x8664Src = File(sourceDir, "app-x86_64-release.apk").apply { writeBytes(byteArrayOf(90, 91)) }

        val releaseSpec = ApkNamingSpec(
            versionName = "0.1.0",
            versionCode = 1,
            buildType = "release",
            date = fixedDate,
            gitSha = "217fe2a",
            isDirty = true,
        )
        val debugSpec = releaseSpec.copy(buildType = "debug")

        // 1. Universal release build
        val r1 = ApkNaming.syncNamedApks(
            outputDir = outputDir,
            artifacts = listOf(ApkArtifactSource(universalReleaseSrc, abi = null)),
            baseSpec = releaseSpec,
        )
        assertEquals(listOf("discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty.apk"), r1.copiedFiles.map { it.name })
        assertTrue(r1.deletedFiles.isEmpty())
        assertContentEquals(universalReleaseSrc.readBytes(), r1.copiedFiles.single().readBytes())

        // 2. Debug build preserves release named APK
        val r2 = ApkNaming.syncNamedApks(
            outputDir = outputDir,
            artifacts = listOf(ApkArtifactSource(debugSrc, abi = null)),
            baseSpec = debugSpec,
        )
        assertEquals(listOf("discord-orb-v0.1.0-b1-debug-20261204-217fe2a-dirty.apk"), r2.copiedFiles.map { it.name })
        assertTrue(r2.deletedFiles.isEmpty())
        assertTrue(File(outputDir, "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty.apk").exists())

        // 3. Split-per-ABI release build removes universal release named APK, keeps all 3 ABIs + debug APK
        val r3 = ApkNaming.syncNamedApks(
            outputDir = outputDir,
            artifacts = listOf(
                ApkArtifactSource(armv7Src, abi = "armeabi-v7a"),
                ApkArtifactSource(arm64Src, abi = "arm64-v8a"),
                ApkArtifactSource(x8664Src, abi = "x86_64"),
            ),
            baseSpec = releaseSpec,
        )
        assertEquals(
            setOf(
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-armeabi-v7a.apk",
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-arm64-v8a.apk",
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-x86_64.apk",
            ),
            r3.copiedFiles.map { it.name }.toSet(),
        )
        assertEquals(
            listOf("discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty.apk"),
            r3.deletedFiles.map { it.name },
        )
        assertFalse(File(outputDir, "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty.apk").exists())
        assertTrue(File(outputDir, "discord-orb-v0.1.0-b1-debug-20261204-217fe2a-dirty.apk").exists())

        // 4. Subsequent universal release build removes all 3 split release APKs, keeps debug APK + default outputs
        val r4 = ApkNaming.syncNamedApks(
            outputDir = outputDir,
            artifacts = listOf(ApkArtifactSource(universalReleaseSrc, abi = null)),
            baseSpec = releaseSpec,
        )
        assertEquals(listOf("discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty.apk"), r4.copiedFiles.map { it.name })
        assertEquals(
            setOf(
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-armeabi-v7a.apk",
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-arm64-v8a.apk",
                "discord-orb-v0.1.0-b1-release-20261204-217fe2a-dirty-x86_64.apk",
            ),
            r4.deletedFiles.map { it.name }.toSet(),
        )
        assertTrue(File(outputDir, "discord-orb-v0.1.0-b1-debug-20261204-217fe2a-dirty.apk").exists())
        assertTrue(defaultRelease.exists())
        assertTrue(defaultReleaseSha.exists())
        assertTrue(defaultDebug.exists())
        assertTrue(defaultDebugSha.exists())
    }
}
