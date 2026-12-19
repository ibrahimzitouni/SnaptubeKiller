package com.example.engine

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

object NewPipeDownloaderImpl : Downloader() {

    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val contentType = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.toMediaTypeOrNull()

        val requestBody = when {
            httpMethod.equals("GET", ignoreCase = true) ||
                httpMethod.equals("HEAD", ignoreCase = true) -> null
            dataToSend != null -> dataToSend.toRequestBody(contentType)
            httpMethod.equals("POST", ignoreCase = true) -> ByteArray(0).toRequestBody(contentType)
            else -> null
        }

        val builder = okhttp3.Request.Builder()
            .url(url)
            .method(httpMethod, requestBody)
            .header("User-Agent", NativeOkHttpClient.USER_AGENT)

        headers.forEach { (name, values) ->
            if (values.size > 1) {
                builder.removeHeader(name)
                values.forEach { value ->
                    builder.addHeader(name, value)
                }
            } else if (values.size == 1) {
                builder.header(name, values.first())
            }
        }

        NativeOkHttpClient.client.newCall(builder.build()).execute().use { okResponse ->
            val code = okResponse.code
            val latestUrl = okResponse.request.url.toString()

            if (code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", latestUrl)
            }

            val bodyString = okResponse.body?.string()
            val responseHeaders = okResponse.headers.toMultimap()

            return Response(
                code,
                okResponse.message,
                responseHeaders,
                bodyString,
                latestUrl
            )
        }
    }
}
