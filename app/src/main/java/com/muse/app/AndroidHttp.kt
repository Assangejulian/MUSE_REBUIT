package com.muse.app

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object AndroidHttp {
    // Let Android route new sockets and DNS lookups through the app's current
    // default network. A network captured at startup may disconnect or reject binding.
    fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()
}
