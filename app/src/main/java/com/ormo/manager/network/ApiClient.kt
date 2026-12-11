package com.ormo.manager.network

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.lang.reflect.Type
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

enum class HttpMethod { GET, POST, PATCH, PUT, DELETE }

/** 성공 응답. [status]는 HTTP 상태(거절의 환불 처리 중은 202). */
data class ApiSuccess<T>(val data: T, val status: Int)

/**
 * 서버 요청 하나를 보내고 공통 응답 `{timestamp, status, code, message, data, errors}`를 푼다.
 * 결과는 [Result]로 돌려주며 실패는 [ApiException]이다. 요청과 응답 본문, 토큰은 기록하지 않는다.
 *
 * 응답 클래스의 값은 서버가 빠뜨릴 수 있으므로(null 항목은 생략된다) null이 될 수 있게 선언한다.
 *
 * @param accessToken 로그인한 동안의 접근 토큰. 없으면 Authorization 헤더를 붙이지 않는다.
 */
class ApiClient(
    private val baseUrl: HttpUrl,
    private val accessToken: () -> String? = { null },
    private val http: OkHttpClient = defaultHttpClient(),
    private val gson: Gson = apiGson(),
) {

    /**
     * @param type data의 형. 돌려받을 값이 없으면 [Unit]
     * @param authorized false면 토큰이 있어도 보내지 않는다(로그인 · 토큰 재발급).
     * @param content JSON이 아닌 본문(사진 올리기). 있으면 [body]는 쓰지 않는다.
     */
    suspend fun <T> send(
        method: HttpMethod,
        path: String,
        type: Type,
        query: Map<String, String> = emptyMap(),
        body: Any? = null,
        authorized: Boolean = true,
        headers: Map<String, String> = emptyMap(),
        content: RequestBody? = null,
    ): Result<ApiSuccess<T>> = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request(method, path, query, body, authorized, headers, content))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(Result.failure(ApiException.Unreachable(e)))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response.use { read<T>(it, type) })
                }
            },
        )
    }

    /** [send]와 같지만 호출한 스레드에서 기다린다. 메인 스레드에서 부르지 않는다. */
    fun <T> sendBlocking(
        method: HttpMethod,
        path: String,
        type: Type,
        query: Map<String, String> = emptyMap(),
        body: Any? = null,
        authorized: Boolean = true,
    ): Result<ApiSuccess<T>> = try {
        http.newCall(request(method, path, query, body, authorized)).execute().use { read(it, type) }
    } catch (e: IOException) {
        Result.failure(ApiException.Unreachable(e))
    }

    private fun request(
        method: HttpMethod,
        path: String,
        query: Map<String, String>,
        body: Any?,
        authorized: Boolean,
        headers: Map<String, String> = emptyMap(),
        raw: RequestBody? = null,
    ): Request {
        val url = baseUrl.newBuilder().addPathSegments(path.trimStart('/'))
        query.forEach { (name, value) -> url.addQueryParameter(name, value) }
        // POST · PATCH · PUT은 본문이 없어도 빈 본문을 보내야 한다.
        val content = if (method == HttpMethod.GET) {
            null
        } else {
            raw ?: (body?.let(gson::toJson) ?: "").toRequestBody(JSON)
        }
        val request = Request.Builder().url(url.build()).method(method.name, content)
        headers.forEach { (name, value) -> request.header(name, value) }
        if (authorized) {
            accessToken()?.let { request.header("Authorization", "Bearer $it") }
        }
        return request.build()
    }

    private fun <T> read(response: Response, type: Type): Result<ApiSuccess<T>> {
        val envelope: JsonObject = try {
            JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
        } catch (e: IOException) {
            return Result.failure(ApiException.Unreachable(e))
        } catch (e: JsonParseException) {
            return Result.failure(ApiException.Unreadable(response.code, e))
        } catch (e: IllegalStateException) {
            return Result.failure(ApiException.Unreadable(response.code, e))
        }
        val code = envelope.string("code")
        if (!response.isSuccessful || code != SUCCESS) {
            if (code == null) return Result.failure(ApiException.Unreadable(response.code))
            return Result.failure(
                ApiException.Rejected(
                    httpStatus = response.code,
                    code = code,
                    serverMessage = envelope.string("message").orEmpty(),
                    data = envelope.get("data")?.takeIf { it.isJsonObject }?.asJsonObject,
                    fieldErrors = fieldErrors(envelope.get("errors")),
                ),
            )
        }
        return try {
            @Suppress("UNCHECKED_CAST")
            val data = if (type == Unit::class.java) Unit as T else gson.fromJson<T>(envelope.get("data"), type)
            if (data == null) {
                Result.failure(ApiException.Unreadable(response.code))
            } else {
                Result.success(ApiSuccess(data, response.code))
            }
        } catch (e: RuntimeException) {
            // 형이 다르거나 날짜 형식이 어긋난 응답
            Result.failure(ApiException.Unreadable(response.code, e))
        }
    }

    private fun fieldErrors(errors: JsonElement?): List<FieldError> {
        if (errors == null || !errors.isJsonArray) return emptyList()
        return errors.asJsonArray.mapNotNull { item ->
            val error = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            FieldError(error.string("field").orEmpty(), error.string("reason").orEmpty())
        }
    }

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString

    private companion object {
        const val SUCCESS = "SUCCESS"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .callTimeout(20, TimeUnit.SECONDS)
    .build()
