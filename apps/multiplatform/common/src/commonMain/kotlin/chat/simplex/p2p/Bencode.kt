package chat.simplex.p2p

import java.io.ByteArrayOutputStream
import java.util.TreeMap

object Bencode {
  fun encode(value: Any): ByteArray {
    val out = ByteArrayOutputStream()
    write(value, out)
    return out.toByteArray()
  }

  private fun write(v: Any, out: ByteArrayOutputStream) {
    when (v) {
      is ByteArray -> {
        out.write(v.size.toString().toByteArray(Charsets.US_ASCII))
        out.write(':'.code)
        out.write(v)
      }
      is String -> write(v.toByteArray(Charsets.UTF_8), out)
      is Int -> write(v.toLong(), out)
      is Long -> {
        out.write('i'.code)
        out.write(v.toString().toByteArray(Charsets.US_ASCII))
        out.write('e'.code)
      }
      is List<*> -> {
        out.write('l'.code)
        v.forEach { if (it != null) write(it, out) }
        out.write('e'.code)
      }
      is Map<*, *> -> {
        out.write('d'.code)
        val sorted = TreeMap<String, Any>()
        v.forEach { (k, valObj) ->
          if (k != null && valObj != null) sorted[k.toString()] = valObj
        }
        sorted.forEach { (k, valObj) ->
          write(k.toByteArray(Charsets.US_ASCII), out)
          write(valObj, out)
        }
        out.write('e'.code)
      }
      else -> error("Unsupported bencode type: ${v::class.java}")
    }
  }

  fun decode(data: ByteArray, length: Int = data.size): Any? = runCatching {
    val cursor = IntArray(1)
    read(data, length, cursor)
  }.getOrNull()

  private fun read(buf: ByteArray, limit: Int, pos: IntArray): Any {
    if (pos[0] >= limit) error("Unexpected EOF")
    return when (buf[pos[0]].toInt().toChar()) {
      'i' -> {
        pos[0]++
        val end = indexOf(buf, limit, pos[0], 'e'.code.toByte())
        val num = String(buf, pos[0], end - pos[0], Charsets.US_ASCII).toLong()
        pos[0] = end + 1
        num
      }
      'l' -> {
        pos[0]++
        val list = ArrayList<Any>()
        while (pos[0] < limit && buf[pos[0]] != 'e'.code.toByte()) {
          list.add(read(buf, limit, pos))
        }
        pos[0]++
        list
      }
      'd' -> {
        pos[0]++
        val map = LinkedHashMap<String, Any>()
        while (pos[0] < limit && buf[pos[0]] != 'e'.code.toByte()) {
          val keyBytes = read(buf, limit, pos) as ByteArray
          val value = read(buf, limit, pos)
          map[String(keyBytes, Charsets.US_ASCII)] = value
        }
        pos[0]++
        map
      }
      in '0'..'9' -> {
        val colon = indexOf(buf, limit, pos[0], ':'.code.toByte())
        val len = String(buf, pos[0], colon - pos[0], Charsets.US_ASCII).toInt()
        val start = colon + 1
        if (len < 0 || start + len > limit) error("Invalid string length")
        pos[0] = start + len
        buf.copyOfRange(start, start + len)
      }
      else -> error("Invalid bencode token at ${pos[0]}")
    }
  }

  private fun indexOf(buf: ByteArray, limit: Int, from: Int, target: Byte): Int {
    for (i in from until limit) if (buf[i] == target) return i
    error("Delimiter not found")
  }
}
