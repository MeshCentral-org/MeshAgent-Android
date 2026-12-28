package com.meshcentral.agent

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

// The web client used by every connection.
internal object MeshHttp {
    // MARK: - Shared HTTP Client
    // Made the first time it's needed, then shared.
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.MINUTES)
            .build()
    }
}
