package com.autorecdav.util

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 进程级共享 OkHttpClient（复用 ConnectionPool、Dispatcher 与 TLS 会话缓存）。
 * 各业务客户端通过 newBuilder() 派生定制超时/拦截器，避免反复创建线程池与连接池。
 */
object SharedHttpClient {
    val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun newClient(
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        writeTimeoutMs: Long = readTimeoutMs,
        followRedirects: Boolean = true,
        retryOnConnectionFailure: Boolean = true
    ): OkHttpClient = base.newBuilder()
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(followRedirects)
        .followSslRedirects(followRedirects)
        .retryOnConnectionFailure(retryOnConnectionFailure)
        .build()
}
