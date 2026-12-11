package com.aliothmoon.maameow.extension

import android.os.Build
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.api.HttpClientHelper
import com.aliothmoon.maameow.data.datasource.ResourceDownloader
import com.aliothmoon.maameow.data.model.update.UpdateCheckResult
import com.aliothmoon.maameow.data.model.update.UpdateError
import com.aliothmoon.maameow.data.model.update.UpdateInfo
import com.aliothmoon.maameow.utils.i18n.LocalizedException
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest

/** Pylinx171 fork 仓库主页地址。 */
internal const val PYLINX_REPO_URL = "https://github.com/Pylinx171/MAA-Meow"

/** 格式化 fork 展示版本号，保留括号内的本地迭代号。 */
internal fun formatPylinxDisplayVersion(versionName: String, versionCode: Int): String =
    "v${versionName.removePrefix("v")} ($versionCode)"

/** 个人更新源适配器：只接受指定仓库的清单与哈希，取消操作必须继续向上传播。 */
internal class PylinxUpdates(
    private val http: HttpClientHelper,
) {
    /** 仅对兼容设备架构且版本号递增的应用提示更新。 */
    suspend fun checkApp(): UpdateCheckResult = check { index ->
        if (index.app.versionCode > BuildConfig.VERSION_CODE && index.app.abi in Build.SUPPORTED_ABIS) {
            UpdateCheckResult.Available(UpdateInfo(index.app.versionName, index.app.releaseNote))
        } else {
            UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME)
        }
    }

    /** 资源更新必须与当前核心版本匹配。 */
    suspend fun checkResources(current: String): UpdateCheckResult = check { index ->
        if (index.resource.core == BuildConfig.MAA_CORE_VERSION &&
            ResourceDownloader.compareVersions(index.resource.version, current) > 0
        ) {
            UpdateCheckResult.Available(UpdateInfo(ResourceDownloader.formatVersionForDisplay(index.resource.version)))
        } else {
            UpdateCheckResult.UpToDate(current)
        }
    }

    /** 下载前重新确认目标版本，避免清单更新后下载到另一构建。 */
    suspend fun appAsset(version: String): Result<UpdateAsset> = fetchIndex().mapCatching { index ->
        index.app.asset.takeIf {
            index.app.versionName == version && index.app.versionCode > BuildConfig.VERSION_CODE &&
                index.app.abi in Build.SUPPORTED_ABIS
        } ?: throw LocalizedException(uiTextOf(R.string.pylinx_update_index_changed))
    }

    /** 资源下载复查核心与时间戳，不复用过期检查结果。 */
    suspend fun resourceAsset(current: String): Result<UpdateAsset> = fetchIndex().mapCatching { index ->
        index.resource.asset.takeIf {
            index.resource.core == BuildConfig.MAA_CORE_VERSION &&
                ResourceDownloader.compareVersions(index.resource.version, current) > 0
        } ?: throw LocalizedException(uiTextOf(R.string.pylinx_update_index_changed))
    }

    /** 将清单读取失败转换为界面可本地化的检查结果。 */
    private suspend fun check(onSuccess: (Index) -> UpdateCheckResult): UpdateCheckResult =
        fetchIndex().fold(onSuccess) { e ->
            UpdateCheckResult.Error(
                if (e is LocalizedException) UpdateError.UnknownError(e.uiText)
                else UpdateError.NetworkError(e.message),
            )
        }

    /** 禁用缓存读取清单；协程取消不降级为网络错误。 */
    private suspend fun fetchIndex(): Result<Index> = withContext(Dispatchers.IO) {
        runCatching {
            http.get(INDEX_URL, headers = mapOf("Cache-Control" to "no-cache")).use { response ->
                if (!response.isSuccessful) {
                    throw LocalizedException(uiTextOf(R.string.update_error_http_status, response.code))
                }
                parseIndex(response.body.string())
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    /** 更新清单根对象；协议校验通过后才可消费。 */
    @Serializable
    internal data class Index(val schema: Int, val app: App, val resource: Resource)

    /** 应用构建元数据，含架构、版本号与下载资产。 */
    @Serializable
    internal data class App(
        val versionName: String,
        val versionCode: Int,
        val abi: String,
        val asset: UpdateAsset,
        val releaseNote: String? = null,
    )

    /** 绑定核心版本的资源时间戳与下载资产。 */
    @Serializable
    internal data class Resource(val core: String, val version: String, val asset: UpdateAsset)

    /** 固定个人更新入口与协议校验规则，不由远端清单改写。 */
    companion object {
        const val INDEX_URL = "https://raw.githubusercontent.com/Pylinx171/MAA-Meow/pylinx-updates/update.json"
        const val RELEASES_URL = "https://github.com/Pylinx171/MAA-Meow/releases"
        private val json = Json { ignoreUnknownKeys = true }

        /** 校验协议版本、版本格式和两类下载资产，拒绝来源漂移。 */
        internal fun parseIndex(content: String): Index {
            val index = json.decodeFromString<Index>(content)
            require(index.schema == 1 && index.app.versionCode > 0 && index.app.abi == "arm64-v8a")
            require(Regex("""\d+\.\d+\.\d+""").matches(index.app.versionName))
            require(Regex("""v\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?""").matches(index.resource.core))
            require(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}""").matches(index.resource.version))
            require(validAsset(index.app.asset, ".apk") && validAsset(index.resource.asset, ".zip"))
            return index
        }

        /** 只接受个人仓库的规范 HTTPS 发布链接与完整小写哈希。 */
        private fun validAsset(asset: UpdateAsset, suffix: String): Boolean {
            val uri = URI(asset.url)
            return uri.scheme == "https" && uri.host == "github.com" && uri.port == -1 &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                uri.rawPath.startsWith("/Pylinx171/MAA-Meow/releases/download/") &&
                uri.rawPath.endsWith(suffix) && uri.normalize() == uri &&
                asset.sha256?.matches(Regex("[0-9a-f]{64}")) == true
        }
    }
}

/** 下载资产及可选校验值；只有通用上游路径允许缺省哈希。 */
@Serializable
internal data class UpdateAsset(val url: String, val sha256: String? = null) {
    /** 分块校验文件哈希并响应取消；上游未提供哈希时保持兼容行为。 */
    suspend fun verifies(file: File): Boolean {
        val expected = sha256 ?: return true
        return withContext(Dispatchers.IO) {
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                file.inputStream().buffered().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val length = input.read(buffer)
                        if (length < 0) break
                        hash.update(buffer, 0, length)
                    }
                }
                ensureActive()
                hash.digest().toHexString() == expected
            } catch (_: IOException) {
                false
            }
        }
    }
}
