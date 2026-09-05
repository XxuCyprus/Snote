package com.snote.app.data.storage

import android.content.Context
import android.os.Environment
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 统一管理数据目录和权限检查。
 *
 * 所有模块（Notes、Todo、Countdown、StudyTime）共用同一个根目录：
 * Documents/Snote/（公共外部存储）。数据只存这一处 —— 卸载 App 后
 * 文件夹保留在公共目录，重新安装授予权限即可完整恢复；
 * 用户在外部删除该文件夹后，App 内数据随之清空，不设任何内部副本。
 */
@Singleton
class AppDataManager @Inject constructor(
    @Suppress("unused") @ApplicationContext private val context: Context
) {

    /**
     * 数据根目录：Documents/Snote/
     */
    val dataDir: File
        get() = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "Snote"
        )

    /**
     * 是否拥有完整文件访问权限（API 30+，App 最低支持 API 30）
     */
    fun hasFullStorageAccess(): Boolean = Environment.isExternalStorageManager()

    /**
     * 获取数据目录的绝对路径字符串
     */
    fun getDataDirPath(): String = dataDir.absolutePath

    /**
     * 获取文件的绝对路径
     */
    fun getAbsolutePath(relativePath: String): File {
        return File(dataDir, relativePath)
    }
}
