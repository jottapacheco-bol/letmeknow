package org.bolcr.letmeknow.radio

/**
 * Reads a dex file's code (only reads): for each method that uses a string [want] accepts, the method's name, the
 * other strings it uses and the methods it calls. Shows how the radio's programs change a setting.
 */
object Dex {
    fun uses(b: ByteArray, want: (String) -> Boolean): List<String> {
        fun u16(o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
        fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)
        if (b.size < 0x70) return emptyList()
        val strIds = u32(0x3C); val typeIds = u32(0x44); val methIds = u32(0x5C)
        val classCount = u32(0x60); val classDefs = u32(0x64)
        fun str(i: Int): String {
            var o = u32(strIds + i * 4)
            while (b[o].toInt() and 0x80 != 0) o++
            o++
            var end = o
            while (end < b.size && b[end].toInt() != 0) end++
            return String(b, o, end - o, Charsets.UTF_8)
        }
        fun type(i: Int) = str(u32(typeIds + i * 4)).removePrefix("L").removeSuffix(";").substringAfterLast('/')
        fun method(i: Int) = type(u16(methIds + i * 8)) + "." + str(u32(methIds + i * 8 + 4))
        // Width in 16-bit units of each instruction, by opcode.
        fun width(op: Int): Int = when (op) {
            0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x23, 0x29, 0xfe, 0xff -> 2
            in 0x2d..0x3d, in 0x44..0x6d, in 0x90..0xaf, in 0xd0..0xe2 -> 2
            0x03, 0x06, 0x09, 0x14, 0x17, 0x1b, 0x24, 0x25, 0x26, 0x2a, 0x2b, 0x2c, 0xfc, 0xfd -> 3
            in 0x6e..0x72, in 0x74..0x78 -> 3
            0x18 -> 5
            0xfa, 0xfb -> 4
            else -> 1
        }
        var p = 0
        fun uleb(): Int { var r = 0; var s = 0; while (true) { val x = b[p++].toInt() and 255; r = r or ((x and 0x7f) shl s); if (x < 0x80) return r; s += 7 } }
        val out = ArrayList<String>()
        for (ci in 0 until classCount) {
            val data = u32(classDefs + ci * 32 + 24)
            if (data == 0) continue
            val cls = type(u32(classDefs + ci * 32))
            p = data
            val sf = uleb(); val inf = uleb(); val dm = uleb(); val vm = uleb()
            repeat((sf + inf) * 2) { uleb() }
            var idx = 0
            for (m in 0 until dm + vm) {
                if (m == dm) idx = 0
                idx += uleb(); uleb(); val code = uleb()
                if (code == 0) continue
                val size = u32(code + 12)
                val start = code + 16
                val strings = LinkedHashSet<String>(); val calls = LinkedHashSet<String>()
                var i = 0
                while (i < size) {
                    val at = start + i * 2
                    val unit = u16(at)
                    val op = unit and 255
                    i += when {
                        unit == 0x0100 -> 4 + u16(at + 2) * 2
                        unit == 0x0200 -> 2 + u16(at + 2) * 4
                        unit == 0x0300 -> 4 + ((u16(at + 2).toLong() * u32(at + 4) + 1) / 2).toInt()
                        else -> {
                            when (op) {
                                0x1a -> strings += str(u16(at + 2))
                                0x1b -> strings += str(u32(at + 2))
                                in 0x6e..0x72, in 0x74..0x78 -> calls += method(u16(at + 2))
                            }
                            width(op)
                        }
                    }
                }
                if (strings.any(want)) {
                    val name = str(u32(methIds + idx * 8 + 4))
                    out += "$cls.$name: «${strings.take(8).joinToString("», «") { it.take(60) }}» → " +
                        calls.filterNot { it.startsWith("StringBuilder.") }.take(8).joinToString()
                }
            }
        }
        return out
    }
}

