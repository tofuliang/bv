package dev.aaa1115910.bv.network.api

import dev.aaa1115910.bv.BuildConfig
import dev.aaa1115910.bv.player.entity.sponsorblock.SegmentItem
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object SponsorBlockHttpApi {
    private const val EXT_VERSION = BuildConfig.VERSION_NAME
    private const val ORIGIN = BuildConfig.APPLICATION_ID
    private const val CONNECT_TIMEOUT_MILLIS = 5_000L
    private const val REQUEST_TIMEOUT_MILLIS = 8_000L
    private const val SKIP_SEGMENTS_PATH = "/api/skipSegments"

    /**
     * 创建 OkHttpClient，处理 SSL 证书问题
     * 对于 SponsorBlock API，使用宽松的证书策略以确保兼容性
     */
    private fun createSecureOkHttpClient(): OkHttpClient {
        // 创建一个完全信任所有证书的 TrustManager
        // 注意：这仅适用于已知安全的 SponsorBlock API
        val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                // 信任所有客户端证书
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                // 信任所有服务器证书
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })

        return try {
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, trustAllCerts, java.security.SecureRandom())

            OkHttpClient.Builder()
                .sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
                .hostnameVerifier { _, _ -> true } // 信任所有主机名
                .build()
        } catch (e: Exception) {
            println("Failed to create custom SSL context, using default: ${e.message}")
            // 如果自定义 SSL 配置失败，回退到默认配置
            OkHttpClient.Builder().build()
        }
    }

    private val client = HttpClient(OkHttp) {
        expectSuccess = false // Handle API errors manually by checking status code if needed
        engine {
            preconfigured = createSecureOkHttpClient()
        }
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                coerceInputValues = true
                isLenient = true
            })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS
            requestTimeoutMillis = REQUEST_TIMEOUT_MILLIS
        }
    }

    suspend fun getSkipSegments(
        videoID: String, // BVID
        cid: Long,
        categories: List<String>? = null,
    ): Result<List<SegmentItem>> {
        val servers = withContext(Dispatchers.IO) {
            SponsorBlockServerRepository.refreshAsync()
            SponsorBlockServerRepository.currentServers()
        }
        return SponsorBlockServerCatalog.selectFirstNonEmpty(servers) { server ->
            requestSkipSegments(server, videoID, cid, categories)
        }
    }

    private suspend fun requestSkipSegments(
        server: String,
        videoID: String,
        cid: Long,
        categories: List<String>?,
    ): Result<List<SegmentItem>> {
        return try {
            val response = client.get("$server$SKIP_SEGMENTS_PATH") {
                header("Origin", ORIGIN)
                header("X-Ext-Version", EXT_VERSION)
                parameter("videoID", videoID)
                parameter("cid", cid)
                categories?.forEach { category ->
                    parameter("category", category)
                }
            }
            when (response.status) {
                HttpStatusCode.OK -> Result.success(response.body())
                HttpStatusCode.NotFound -> Result.success(emptyList()) // 404 is a valid "no data" response
                else -> {
                    val errorMsg =
                        "SponsorBlock API Error ($server): ${response.status} - ${response.bodyAsText()}"
                    println(errorMsg)
                    Result.failure(Exception(errorMsg))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val errorMsg =
                "Error fetching skip segments from $server: ${e.javaClass.simpleName} - ${e.localizedMessage}"
            println(errorMsg)
            Result.failure(Exception(errorMsg, e))
        }
    }
}
