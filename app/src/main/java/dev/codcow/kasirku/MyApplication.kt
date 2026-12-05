package dev.codcow.kasirku

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import dagger.hilt.android.HiltAndroidApp
import dev.codcow.kasirku.core.data.di.BASE_URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor
import javax.inject.Inject

@HiltAndroidApp
class MyApplication : Application(), ImageLoaderFactory {

    // Lazy so building the client (and Gson, TLS setup) never runs on the main thread at launch
    @Inject lateinit var http: dagger.Lazy<OkHttpClient>

    override fun onCreate() {
        super.onCreate()
        // Open the HTTPS connection while the splash plays, so the first menu/beranda load skips
        // DNS + TLS. If the primary host is unreachable, BaseUrlFailoverInterceptor switches to
        // the fallback host here and warms that connection instead.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { http.get().newCall(Request.Builder().url(BASE_URL).head().build()).execute().close() }
        }
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient {
                http.get().newBuilder()
                    // Coil keeps its own disk cache; don't share the API's ETag cache or log image bytes
                    .cache(null)
                    .apply { interceptors().removeAll { it is HttpLoggingInterceptor } }
                    .build()
            }
            .build()
}
