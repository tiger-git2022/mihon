package tachiyomi.data.release

import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import tachiyomi.domain.release.interactor.GetApplicationRelease
import tachiyomi.domain.release.model.Release
import tachiyomi.domain.release.service.ReleaseService

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ReleaseServiceImpl(
    private val networkService: NetworkHelper,
    private val json: Json,
) : ReleaseService {

    override suspend fun latest(arguments: GetApplicationRelease.Arguments): Release? {
        val useProxyEligible = arguments.repository.startsWith(PROXY_OWNER_PREFIX, ignoreCase = true)
        val (release, usedProxy) = withContext(Dispatchers.IO) {
            // Fork: prefer the custom Cloudflare Worker mirror for direct access without VPN,
            // falling back to GitHub directly. Both try update.json first to avoid the 60 req/hr API limit.
            if (useProxyEligible) {
                try {
                    fetchRelease("$PROXY_GITHUB_PREFIX${arguments.repository}/releases/latest/download/update.json") to
                        true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    try {
                        fetchRelease("$PROXY_ORIGIN/api/repos/${arguments.repository}/releases/latest") to true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        fetchDirect(arguments.repository) to false
                    }
                }
            } else {
                fetchDirect(arguments.repository) to false
            }
        }

        val rawDownloadLink = getDownloadLink(release = release, isFoss = arguments.isFoss) ?: return null
        val downloadLink = if (usedProxy && rawDownloadLink.startsWith("https://github.com/")) {
            PROXY_GITHUB_PREFIX + rawDownloadLink.removePrefix("https://github.com/")
        } else {
            rawDownloadLink
        }

        return Release(
            version = release.version,
            info = release.info.substringBeforeLast("<!-->").replace(gitHubUsernameMentionRegex) { mention ->
                "[${mention.value}](https://github.com/${mention.value.substring(1)})"
            },
            releaseLink = release.releaseLink,
            downloadLink = downloadLink,
        )
    }

    private suspend fun fetchDirect(repository: String): GithubRelease = try {
        fetchRelease("https://github.com/$repository/releases/latest/download/update.json")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        fetchRelease("https://api.github.com/repos/$repository/releases/latest")
    }

    private suspend fun fetchRelease(url: String): GithubRelease = with(json) {
        networkService.client
            .newCall(GET(url))
            .awaitSuccess()
            .parseAs<GithubRelease>()
    }

    private fun getDownloadLink(release: GithubRelease, isFoss: Boolean): String? {
        val map = release.assets.associate { asset ->
            BUILD_TYPES.find { "-$it" in asset.name } to asset.downloadLink
        }

        return if (!isFoss) {
            map[Build.SUPPORTED_ABIS[0]] ?: map[null]
        } else {
            map[FOSS]
        }
    }

    companion object {
        private const val PROXY_ORIGIN = "https://gh.19890704.xyz"
        private const val PROXY_GITHUB_PREFIX = "$PROXY_ORIGIN/github/"
        private const val PROXY_OWNER_PREFIX = "tiger-git2022/"
        private const val FOSS = "foss"
        private val BUILD_TYPES = listOf(FOSS, "arm64-v8a", "armeabi-v7a", "x86_64", "x86")

        /**
         * Regular expression that matches a mention to a valid GitHub username, like it's
         * done in GitHub Flavored Markdown. It follows these constraints:
         *
         * - Alphanumeric with single hyphens (no consecutive hyphens)
         * - Cannot begin or end with a hyphen
         * - Max length of 39 characters
         *
         * Reference: https://stackoverflow.com/a/30281147
         */
        private val gitHubUsernameMentionRegex = """\B@([a-z0-9](?:-(?=[a-z0-9])|[a-z0-9]){0,38}(?<=[a-z0-9]))"""
            .toRegex(RegexOption.IGNORE_CASE)
    }
}
