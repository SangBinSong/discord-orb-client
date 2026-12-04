package io.github.sangbinsong.discordorb.gradle

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GitMetadata(
    val shortSha: String,
    val isDirty: Boolean,
) {
    companion object {
        const val FALLBACK_SHA = "nogit"
    }
}

data class CommandResult(
    val exitCode: Int,
    val stdout: String,
)

data class ApkNamingSpec(
    val versionName: String,
    val versionCode: Int,
    val buildType: String,
    val date: LocalDate,
    val gitSha: String,
    val isDirty: Boolean,
    val abi: String? = null,
)

data class ApkArtifactSource(
    val sourceFile: File,
    val abi: String? = null,
)

data class ApkSyncResult(
    val copiedFiles: List<File>,
    val deletedFiles: List<File>,
)

object ApkNaming {
    const val APP_PREFIX = "discord-orb"
    private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE

    fun sanitizeVersionName(rawVersionName: String): String {
        val sanitized = rawVersionName
            .trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
            .replace(Regex("\\.{2,}"), ".")
            .replace(Regex("-{2,}"), "-")
            .trim('.', '-', '_')
        return sanitized.ifEmpty { "unknown" }
    }

    fun sanitizeBuildType(rawBuildType: String): String {
        val sanitized = rawBuildType
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .replace(Regex("-{2,}"), "-")
            .trim('-')
        return sanitized.ifEmpty { "unknown" }
    }

    fun sanitizeGitSha(rawGitSha: String): String {
        val sanitized = rawGitSha
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "")
        return sanitized.ifEmpty { GitMetadata.FALLBACK_SHA }
    }

    fun sanitizeAbi(rawAbi: String?): String? {
        if (rawAbi.isNullOrBlank()) {
            return null
        }
        val sanitized = rawAbi
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .replace(Regex("-{2,}"), "-")
            .trim('-')
        return sanitized.ifEmpty { null }
    }

    fun formatApkFileName(spec: ApkNamingSpec): String {
        require(spec.versionCode >= 0) {
            "versionCode must be non-negative, got ${spec.versionCode}"
        }
        val versionName = sanitizeVersionName(spec.versionName)
        val buildType = sanitizeBuildType(spec.buildType)
        val dateStamp = spec.date.format(DATE_FORMATTER)
        val gitSha = sanitizeGitSha(spec.gitSha)
        val abi = sanitizeAbi(spec.abi)

        return buildString {
            append(APP_PREFIX)
            append("-v")
            append(versionName)
            append("-b")
            append(spec.versionCode)
            append('-')
            append(buildType)
            append('-')
            append(dateStamp)
            append('-')
            append(gitSha)
            if (spec.isDirty && gitSha != GitMetadata.FALLBACK_SHA) {
                append("-dirty")
            }
            if (abi != null) {
                append('-')
                append(abi)
            }
            append(".apk")
        }
    }

    fun isManagedApkForBuildType(fileName: String, buildType: String): Boolean {
        val normalizedBuildType = sanitizeBuildType(buildType)
        val pattern = Regex(
            "^${Regex.escape(APP_PREFIX)}-v.+-b\\d+-${Regex.escape(normalizedBuildType)}-\\d{8}-.+\\.apk$"
        )
        return pattern.matches(fileName)
    }

    fun resolveGitMetadata(
        workingDir: File,
        commandRunner: (File, List<String>) -> CommandResult = ::runGitCommand,
    ): GitMetadata {
        val shaResult = runCatching {
            commandRunner(workingDir, listOf("git", "rev-parse", "--short=7", "HEAD"))
        }.getOrNull()

        if (shaResult == null || shaResult.exitCode != 0) {
            return GitMetadata(shortSha = GitMetadata.FALLBACK_SHA, isDirty = false)
        }

        val sha = sanitizeGitSha(shaResult.stdout)
        if (sha == GitMetadata.FALLBACK_SHA) {
            return GitMetadata(shortSha = GitMetadata.FALLBACK_SHA, isDirty = false)
        }

        val statusResult = runCatching {
            commandRunner(workingDir, listOf("git", "status", "--porcelain"))
        }.getOrNull()

        val isDirty = statusResult != null &&
            statusResult.exitCode == 0 &&
            statusResult.stdout.isNotBlank()

        return GitMetadata(shortSha = sha, isDirty = isDirty)
    }

    fun syncNamedApks(
        outputDir: File,
        artifacts: List<ApkArtifactSource>,
        baseSpec: ApkNamingSpec,
    ): ApkSyncResult {
        if (artifacts.isEmpty()) {
            return ApkSyncResult(copiedFiles = emptyList(), deletedFiles = emptyList())
        }

        val targets = artifacts.map { artifact ->
            require(artifact.sourceFile.isFile) {
                "Source APK does not exist: ${artifact.sourceFile.absolutePath}"
            }
            val fileName = formatApkFileName(baseSpec.copy(abi = artifact.abi))
            artifact.sourceFile to File(outputDir, fileName)
        }

        outputDir.mkdirs()

        val targetNames = targets.map { it.second.name }.toSet()
        val deletedFiles = mutableListOf<File>()
        outputDir.listFiles().orEmpty().forEach { existing ->
            if (
                existing.isFile &&
                isManagedApkForBuildType(existing.name, baseSpec.buildType) &&
                existing.name !in targetNames
            ) {
                if (existing.delete()) {
                    deletedFiles.add(existing)
                }
            }
        }

        val copiedFiles = targets.map { (sourceFile, targetFile) ->
            Files.copy(
                sourceFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            targetFile
        }

        return ApkSyncResult(
            copiedFiles = copiedFiles,
            deletedFiles = deletedFiles,
        )
    }

    private fun runGitCommand(workingDir: File, command: List<String>): CommandResult {
        return try {
            val process = ProcessBuilder(command)
                .directory(workingDir.canonicalFile)
                .redirectErrorStream(false)
                .start()
            val stdout = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                CommandResult(exitCode = -1, stdout = "")
            } else {
                CommandResult(exitCode = process.exitValue(), stdout = stdout)
            }
        } catch (_: IOException) {
            CommandResult(exitCode = -1, stdout = "")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            CommandResult(exitCode = -1, stdout = "")
        }
    }
}
