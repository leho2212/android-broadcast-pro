package com.broadcastpro.core.rtmp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Codificación AMF0 (Action Message Format) usada por los comandos RTMP. */
object Amf0 {
    fun encode(vararg values: Any?): ByteArray {
        val o = ByteArrayOutputStream()
        values.forEach { write(o, it) }
        return o.toByteArray()
    }

    private fun write(o: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> o.write(0x05)
            is Number -> { o.write(0x00); o.write(ByteBuffer.allocate(8).putDouble(v.toDouble()).array()) }
            is Boolean -> { o.write(0x01); o.write(if (v) 1 else 0) }
            is String -> { o.write(0x02); writeUtf(o, v) }
            is EcmaArray -> {
                o.write(0x08); o.write(ByteBuffer.allocate(4).putInt(v.map.size).array())
                v.map.forEach { (k, x) -> writeUtf(o, k); write(o, x) }
                o.write(byteArrayOf(0, 0, 9))
            }
            is Map<*, *> -> {
                o.write(0x03)
                v.forEach { (k, x) -> writeUtf(o, k.toString()); write(o, x) }
                o.write(byteArrayOf(0, 0, 9))
            }
            else -> error("Tipo AMF0 no soportado: ${v::class}")
        }
    }

    private fun writeUtf(o: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        o.write(b.size ushr 8); o.write(b.size and 0xFF); o.write(b)
    }

    /** Matriz ECMA (para onMetaData). */
    class EcmaArray(val map: Map<String, Any?>)

    /** Decodifica todos los valores AMF0 de un mensaje. Objetos → Map; tipos desconocidos detienen la lectura. */
    fun decode(data: ByteArray): List<Any?> {
        val b = ByteBuffer.wrap(data)
        val out = ArrayList<Any?>()
        while (b.hasRemaining()) {
            val v = try { read(b) } catch (_: Exception) { break }
            if (v === Unsupported) break
            out.add(v)
        }
        return out
    }

    private object Unsupported
    private object End

    private fun readUtf(b: ByteBuffer): String {
        val n = b.short.toInt() and 0xFFFF
        val a = ByteArray(n); b.get(a); return String(a, Charsets.UTF_8)
    }

    private fun read(b: ByteBuffer): Any? = when (b.get().toInt() and 0xFF) {
        0x00 -> b.double
        0x01 -> b.get().toInt() != 0
        0x02 -> readUtf(b)
        0x03 -> readObject(b)
        0x05, 0x06 -> null
        0x08 -> { b.int; readObject(b) }
        0x09 -> End
        0x0A -> { val n = b.int; List(n) { read(b) } }
        else -> Unsupported
    }

    private fun readObject(b: ByteBuffer): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        while (b.remaining() >= 3) {
            val k = readUtf(b)
            if (k.isEmpty() && b.get(b.position()).toInt() == 0x09) { b.get(); break }
            m[k] = read(b)
        }
        return m
    }
}
