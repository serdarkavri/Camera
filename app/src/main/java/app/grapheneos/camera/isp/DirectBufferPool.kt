package app.grapheneos.camera.isp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue

/**
 * Her fotoğraf çekiminde ve önizleme karesinde GC (Garbage Collector) duraksamalarını
 * önlemek için önceden ayrılmış (pre-allocated) DirectByteBuffer havuzu.
 */
class DirectBufferPool(
    private val capacityBytes: Int,
    poolSize: Int = 3
) {
    private val pool = ArrayBlockingQueue<ByteBuffer>(poolSize)

    init {
        require(capacityBytes > 0) { "Buffer kapasitesi 0'dan buyuk olmalidir." }
        require(poolSize > 0) { "Havuz boyutu 0'dan buyuk olmalidir." }

        repeat(poolSize) {
            val buf = ByteBuffer.allocateDirect(capacityBytes).order(ByteOrder.nativeOrder())
            pool.offer(buf)
        }
    }

    fun acquire(): ByteBuffer {
        val buf = pool.poll()
            ?: ByteBuffer.allocateDirect(capacityBytes).order(ByteOrder.nativeOrder())
        buf.clear()
        return buf
    }

    fun release(buffer: ByteBuffer) {
        if (buffer.isDirect && buffer.capacity() >= capacityBytes) {
            buffer.clear()
            pool.offer(buffer)
        }
    }
}
