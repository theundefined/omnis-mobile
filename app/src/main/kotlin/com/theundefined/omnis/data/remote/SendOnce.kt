package com.theundefined.omnis.data.remote

import okhttp3.Interceptor
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import retrofit2.Invocation

/**
 * Żądanie zmieniające stan konta (prolongata, rezerwacja, anulowanie): po zerwaniu połączenia nie
 * wolno go wysłać drugi raz, bo serwer mógł już wykonać pierwsze.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class SendOnce

/**
 * OkHttp domyślnie sam ponawia żądanie (także POST), gdy padnie połączenie z puli. Treść oznaczona
 * jako jednorazowa wyłącza to tylko dla metod z [SendOnce] — odczyty nadal są ponawiane.
 */
internal object SendOnceInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val method = request.tag(Invocation::class.java)?.method()
        val body = request.body
        if (body == null || method?.isAnnotationPresent(SendOnce::class.java) != true) {
            return chain.proceed(request)
        }
        return chain.proceed(request.newBuilder().method(request.method, OneShot(body)).build())
    }

    private class OneShot(private val body: RequestBody) : RequestBody() {
        override fun contentType() = body.contentType()

        override fun contentLength() = body.contentLength()

        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)

        override fun isOneShot() = true
    }
}
