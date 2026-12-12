package com.example.meowmba.core.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout

/** Shared transport policy for the opt-in remote media generators. */
object MediaHttpClientFactory {
    fun create(
        engine: HttpClientEngine,
        requestTimeoutMillis: Long,
        socketTimeoutMillis: Long,
    ): HttpClient = HttpClient(engine) {
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            this.requestTimeoutMillis = requestTimeoutMillis
            this.socketTimeoutMillis = socketTimeoutMillis
        }
        // Ktor's redirect default remains enabled; no provider-specific policy is changed here.
    }
}
