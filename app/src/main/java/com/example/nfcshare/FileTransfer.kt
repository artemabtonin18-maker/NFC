package com.example.nfcshare

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

object FileTransfer {

    const val PORT = 8988
    private const val BUFFER_SIZE = 64 * 1024
    private const val ACK = 1

    data class FileInfo(val name: String, val size: Long)

    fun describe(resolver: ContentResolver, uri: Uri): FileInfo {
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0) ?: "file"
                val size = cursor.getLong(1)
                if (size > 0) return FileInfo(name, size)
            }
        }
        throw IOException("Не удалось определить размер файла")
    }

    /**
     * Владелец группы Wi-Fi Direct принимает соединение,
     * клиент подключается к его адресу.
     */
    suspend fun openSocket(isGroupOwner: Boolean, groupOwnerIp: String): Socket =
        withContext(Dispatchers.IO) {
            if (isGroupOwner) {
                return@withContext ServerSocket(PORT).use { server ->
                    server.soTimeout = 60_000
                    server.accept().apply { soTimeout = 30_000 }
                }
            }

            var last: IOException? = null
            repeat(15) {
                try {
                    return@withContext Socket(groupOwnerIp, PORT).apply { soTimeout = 30_000 }
                } catch (e: IOException) {
                    last = e
                    delay(1_000)
                }
            }
            throw last ?: IOException("Нет соединения с владельцем группы")
        }

    /** Отправитель. Протокол: получатель присылает токен, затем получает имя, размер и данные. */
    suspend fun send(
        socket: Socket,
        expectedToken: String,
        info: FileInfo,
        input: InputStream,
        onProgress: (Long, Long) -> Unit
    ) {
        withContext(Dispatchers.IO) {
            socket.use { s ->
                val din = DataInputStream(BufferedInputStream(s.getInputStream()))
                val dout = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

                val token = din.readUTF()
                if (token != expectedToken) throw IOException("Неверный токен, соединение отклонено")

                dout.writeUTF(info.name)
                dout.writeLong(info.size)
                input.use { copy(it, dout, info.size, onProgress) }
                dout.flush()

                if (din.readInt() != ACK) throw IOException("Получатель не подтвердил приём")
            }
        }
    }

    /** Получатель. Возвращает имя принятого файла. */
    suspend fun receive(
        socket: Socket,
        token: String,
        openOutput: (String) -> OutputStream,
        onProgress: (Long, Long) -> Unit
    ): String =
        withContext(Dispatchers.IO) {
            socket.use { s ->
                val din = DataInputStream(BufferedInputStream(s.getInputStream()))
                val dout = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

                dout.writeUTF(token)
                dout.flush()

                val name = din.readUTF()
                val size = din.readLong()
                openOutput(name).use { out -> copy(din, out, size, onProgress) }

                dout.writeInt(ACK)
                dout.flush()
                name
            }
        }

    /** Создаёт файл в папке «Загрузки» через MediaStore (Android 10+). */
    fun openDownload(resolver: ContentResolver, name: String): OutputStream {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Не удалось создать файл")
        return resolver.openOutputStream(uri)
            ?: throw IOException("Не удалось открыть файл для записи")
    }

    private fun copy(
        input: InputStream,
        output: OutputStream,
        total: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        var done = 0L
        while (done < total) {
            val toRead = minOf(buffer.size.toLong(), total - done).toInt()
            val n = input.read(buffer, 0, toRead)
            if (n < 0) throw IOException("Соединение оборвалось")
            output.write(buffer, 0, n)
            done += n
            onProgress(done, total)
        }
    }
}
