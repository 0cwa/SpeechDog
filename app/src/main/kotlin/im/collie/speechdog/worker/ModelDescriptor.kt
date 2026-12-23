/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.worker

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import dev.notune.transcribe.models.InstalledModel
import dev.notune.transcribe.models.ModelStore
import dev.notune.transcribe.writeSafely
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only file descriptor + byte range for a model or VAD file, suitable for passing
 * across Binder into an android:isolatedProcess worker without filesystem access.
 */
internal class ModelDescriptor private constructor(
    val fd: ParcelFileDescriptor,
    val offset: Long,
    val length: Long,
    private val assetDescriptor: AssetFileDescriptor? = null,
) : Closeable {
    override fun close() {
        if (assetDescriptor != null) {
            assetDescriptor.close()
        } else {
            fd.close()
        }
    }

    companion object {
        fun forModel(context: Context, model: InstalledModel): ModelDescriptor =
            if (model.file == null) forAsset(context, ModelStore.INCLUDED_ASSET)
            else forFile(model.file)

        fun forFile(file: File): ModelDescriptor {
            val length = file.length()
            require(length > 0) { "Model file is empty: ${file.name}" }
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return ModelDescriptor(pfd, 0L, length)
        }

        fun forAsset(context: Context, asset: String): ModelDescriptor {
            val afd = try {
                context.assets.openFd(asset)
            } catch (_: FileNotFoundException) {
                return forFile(extract(context, asset))
            }
            return ModelDescriptor(afd.parcelFileDescriptor, afd.startOffset, afd.length, afd)
        }

        private fun extract(context: Context, asset: String): File {
            val installed = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            val folder = File(context.noBackupFilesDir, "extracted")
            val suffix = "-" + asset.replace('/', '_')
            val target = File(folder, "$installed$suffix")
            if (!target.exists()) {
                folder.mkdirs()
                folder.listFiles { file -> file.name.endsWith(suffix) }?.forEach(File::delete)
                val part = File(folder, "part$suffix")
                context.assets.open(asset).use { source -> part.writeSafely { source.copyTo(it) } }
                check(part.renameTo(target)) { "Cannot store $asset" }
            }
            return target
        }
    }
}
