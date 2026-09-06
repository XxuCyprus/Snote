package com.snote.app

import android.app.Application
import android.graphics.Bitmap
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class SnoteApplication : Application(), ImageLoaderFactory {

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .crossfade(false)
            .bitmapConfig(Bitmap.Config.ARGB_8888)
            .allowHardware(true)
            // 内存缓存 25%→35%：照片多时来回滚动命中率更高、出图更快。
            // 只是显示层的已解码缓存，不碰原始图片文件。
            .memoryCache {
                MemoryCache.Builder(this).maxSizePercent(0.35).build()
            }
            .build()
    }
}
