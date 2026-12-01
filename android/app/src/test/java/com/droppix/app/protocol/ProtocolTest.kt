package com.droppix.app.protocol

import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun encodeMessageMatchesHostWireFormat() {
        // Must match the C++ host test byte-for-byte:
        // length = 1 (type) + 2 (body) = 3, big-endian; type=VIDEO(3).
        val m = Protocol.encodeMessage(MsgType.VIDEO, byteArrayOf(0xAA.toByte(), 0xBB.toByte()))
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 3, 3, 0xAA.toByte(), 0xBB.toByte()), m)
    }

    @Test fun encodeHelloLayout() {
        val b = Protocol.encodeHello(1, 1920, 1080, 320)
        // 4xu32 header + empty name (u16 len=0) + empty id (u16 len=0) when name/id omitted.
        assertEquals(20, b.size)
        // version=1, width=1920(0x780), height=1080(0x438), density=320(0x140)
        assertArrayEquals(byteArrayOf(0,0,0,1), b.copyOfRange(0,4))
        assertArrayEquals(byteArrayOf(0,0,0x07,0x80.toByte()), b.copyOfRange(4,8))
        assertArrayEquals(byteArrayOf(0,0,0x04,0x38), b.copyOfRange(8,12))
        assertArrayEquals(byteArrayOf(0,0,0x01,0x40), b.copyOfRange(12,16))
        assertArrayEquals(byteArrayOf(0,0), b.copyOfRange(16,18))
        assertArrayEquals(byteArrayOf(0,0), b.copyOfRange(18,20))
    }

    @Test fun encodeHelloV3MatchesHostWireFormat() {
        // version=3,w=1,h=2,density=3, name="ab", id="cd"
        val b = Protocol.encodeHello(3, 1, 2, 3, "ab", "cd")
        // 4xu32 + u16 len + "ab" + u16 len + "cd"
        assertArrayEquals(byteArrayOf(0,0,0,3, 0,0,0,1, 0,0,0,2, 0,0,0,3,
                                      0,2, 'a'.code.toByte(),'b'.code.toByte(),
                                      0,2, 'c'.code.toByte(),'d'.code.toByte()), b)
    }

    @Test fun decodeConfigRoundTrip() {
        // Build a CONFIG body the way the host does: w,h,fps,edlen,extradata.
        val ed = byteArrayOf(0x67, 0x42, 0x00)
        val body = beU32(1920) + beU32(1080) + beU32(30) + beU32(ed.size) + ed
        val c = Protocol.decodeConfig(body)!!
        assertEquals(1920, c.width); assertEquals(1080, c.height); assertEquals(30, c.fps)
        assertArrayEquals(ed, c.extradata)
    }

    @Test fun decodeVideoRoundTrip() {
        val nal = byteArrayOf(0,0,0,1, 0x65, 0x11)
        val body = beU64(123456L) + byteArrayOf(1) + nal  // pts, keyframe=1, nal
        val v = Protocol.decodeVideo(body)!!
        assertEquals(123456L, v.ptsUs); assertTrue(v.keyframe)
        assertArrayEquals(nal, v.nal)
    }

    @Test fun parserReassemblesAcrossPartialFeeds() {
        val m = Protocol.encodeMessage(MsgType.PING, byteArrayOf(1, 2, 3))
        val p = MessageParser()
        p.feed(m.copyOfRange(0, 3), 3)
        assertNull(p.next())
        p.feed(m.copyOfRange(3, m.size), m.size - 3)
        val msg = p.next()!!
        assertEquals(MsgType.PING, msg.type)
        assertArrayEquals(byteArrayOf(1, 2, 3), msg.body)
        assertNull(p.next())
    }

    // big-endian helpers for the tests
    private fun beU32(x: Int) = byteArrayOf(
        (x ushr 24).toByte(), (x ushr 16).toByte(), (x ushr 8).toByte(), x.toByte())
    private fun beU64(x: Long) = ByteArray(8) { i -> (x ushr (56 - i * 8)).toByte() }

    @Test fun encodeInputMatchesHostWireFormat() {
        // action=2, x=0x0102, y=0x0304, pressure=0x0506 ; encodeMessage adds [00 00 00 08][07]
        val m = Protocol.encodeMessage(MsgType.INPUT, Protocol.encodeInput(2, 0x0102, 0x0304, 0x0506))
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 8, 7, 0x02, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06), m)
    }

    @Test fun encodeTouchMatchesHostWireFormat() {
        // one contact id=2, x=0x0102, y=0x0304, pressure=0x0506; body = [count 01][id 02][x][y][p];
        // encodeMessage adds [00 00 00 09][0B]. Must match the C++ TouchWireLayout test.
        val m = Protocol.encodeMessage(MsgType.TOUCH,
            Protocol.encodeTouch(listOf(Contact(2, 0x0102, 0x0304, 0x0506))))
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 9, 11, 0x01, 0x02, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06), m)
    }
    @Test fun encodeTouchEmptyMeansAllUp() {
        assertArrayEquals(byteArrayOf(0), Protocol.encodeTouch(emptyList()))
    }

    @Test fun encodeOrientationMatchesHostWireFormat() {
        // code=1 ; encodeMessage adds [00 00 00 02][08]
        val m = Protocol.encodeMessage(MsgType.ORIENTATION, Protocol.encodeOrientation(1))
        assertArrayEquals(byteArrayOf(0, 0, 0, 2, 8, 0x01), m)
    }

    @Test fun audioMessageFramingMatchesHost() {
        val m = Protocol.encodeMessage(MsgType.AUDIO,
            byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()))
        assertArrayEquals(
            byteArrayOf(0,0,0,5, 9, 0xDE.toByte(),0xAD.toByte(),0xBE.toByte(),0xEF.toByte()), m)
    }

    @Test fun helloV4LayoutMatchesHost() {
        val b = Protocol.encodeHello(4, 1280, 720, 160, "n", "i",
                                     fps = 30, audioWanted = 1, orientationCode = 1)
        fun u32(o: Int) = ((b[o].toInt() and 0xFF) shl 24) or ((b[o+1].toInt() and 0xFF) shl 16) or
                          ((b[o+2].toInt() and 0xFF) shl 8) or (b[o+3].toInt() and 0xFF)
        assertEquals(4, u32(0)); assertEquals(1280, u32(4)); assertEquals(720, u32(8))
        assertEquals(160, u32(12))
        assertEquals(30, u32(16))                       // fps
        assertEquals(1, b[20].toInt() and 0xFF)         // audio_wanted
        assertEquals(1, b[21].toInt() and 0xFF)         // orientation_code
        assertEquals(0, b[22].toInt() and 0xFF); assertEquals(1, b[23].toInt() and 0xFF) // name len u16 = 1
        assertEquals('n'.code, b[24].toInt() and 0xFF)  // name
        assertEquals(0, b[25].toInt() and 0xFF); assertEquals(1, b[26].toInt() and 0xFF) // id len u16 = 1
        assertEquals('i'.code, b[27].toInt() and 0xFF)  // id
    }

    @Test fun helloV2OmitsNewFields() {
        // Legacy shape: strings immediately after density (offset 16), no fps/audio/orient.
        val b = Protocol.encodeHello(2, 1920, 1080, 96, "a", "b")
        assertEquals(0, b[16].toInt() and 0xFF); assertEquals(1, b[17].toInt() and 0xFF) // name len at 16
        assertEquals('a'.code, b[18].toInt() and 0xFF)
    }

    @Test fun helloV5CarriesBitrate() {
        val b = Protocol.encodeHello(5, 1280, 720, 160, "n", "i",
                                     fps = 30, audioWanted = 1, orientationCode = 1, bitrateKbps = 12000)
        fun u32(o: Int) = ((b[o].toInt() and 0xFF) shl 24) or ((b[o+1].toInt() and 0xFF) shl 16) or
                          ((b[o+2].toInt() and 0xFF) shl 8) or (b[o+3].toInt() and 0xFF)
        assertEquals(5, u32(0)); assertEquals(30, u32(16))
        assertEquals(1, b[20].toInt() and 0xFF); assertEquals(1, b[21].toInt() and 0xFF)
        assertEquals(12000, u32(22))                                   // bitrate
        assertEquals(0, b[26].toInt() and 0xFF); assertEquals(1, b[27].toInt() and 0xFF)  // name-len @26
        assertEquals('n'.code, b[28].toInt() and 0xFF)
    }

    @Test fun helloV4OmitsBitrate() {
        val b = Protocol.encodeHello(4, 1280, 720, 160, "n", "i", fps = 30, audioWanted = 1, orientationCode = 1)
        assertEquals(0, b[22].toInt() and 0xFF); assertEquals(1, b[23].toInt() and 0xFF)  // name-len @22
        assertEquals('n'.code, b[24].toInt() and 0xFF)
    }

    @Test fun scrollLayout() {
        val b = Protocol.encodeScroll(-3, 5, 1000, 2000)
        fun i16(o: Int) = ((b[o].toInt() shl 8) or (b[o+1].toInt() and 0xFF)).toShort().toInt()
        fun u16(o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o+1].toInt() and 0xFF)
        assertEquals(-3, i16(0)); assertEquals(5, i16(2)); assertEquals(1000, u16(4)); assertEquals(2000, u16(6))
    }
    @Test fun mouseButtonLayout() {
        val b = Protocol.encodeMouseButton(2, 1, 1234, 5678)
        assertEquals(2, b[0].toInt() and 0xFF); assertEquals(1, b[1].toInt() and 0xFF)
        fun u16(o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o+1].toInt() and 0xFF)
        assertEquals(1234, u16(2)); assertEquals(5678, u16(4))
    }

    @Test fun encodeKeyMatchesWire() {
        val b = Protocol.encodeKey(300, 2)     // 300 = u16 (0x012C), action 2
        assertEquals(3, b.size)
        assertEquals(0x01.toByte(), b[0]); assertEquals(0x2C.toByte(), b[1]); assertEquals(0x02.toByte(), b[2])
    }

    @Test fun encodePenMatchesWire() {
        val b = Protocol.encodePen(40000, 20000, 900, 0x03)  // 0x9C40, 0x4E20, 0x0384, 0x03
        assertEquals(7, b.size)
        assertEquals(0x9C.toByte(), b[0]); assertEquals(0x40.toByte(), b[1])
        assertEquals(0x4E.toByte(), b[2]); assertEquals(0x20.toByte(), b[3])
        assertEquals(0x03.toByte(), b[4]); assertEquals(0x84.toByte(), b[5])
        assertEquals(0x03.toByte(), b[6])
    }

    @Test fun encodeHelloV6Wall() {
        val b = Protocol.encodeHello(6, 1280, 800, 213, "Tab", "id", 60, 1, 0, 8000, 2, 1)
        // after v5 fixed block (offset 26): wall_col=2 (00 02), wall_row=1 (00 01)
        assertEquals(0x00.toByte(), b[26]); assertEquals(0x02.toByte(), b[27])
        assertEquals(0x00.toByte(), b[28]); assertEquals(0x01.toByte(), b[29])
        assertEquals(6, Protocol.VERSION)
    }
    @Test fun parserHandlesABigMessageInSmallChunksInLinearTime() {
        // feed() used to re-copy everything pending on every chunk: a large keyframe arriving
        // in 16 KB reads cost O(n^2) copying on the tablet's slow CPU.
        val body = ByteArray(8 * 1024 * 1024) { (it % 251).toByte() }
        val wire = Protocol.encodeMessage(MsgType.VIDEO, body) +
                   Protocol.encodeMessage(MsgType.PING, ByteArray(8) { 7 })
        val p = MessageParser()
        val started = System.nanoTime()
        var got: ParsedMessage? = null
        var i = 0
        while (i < wire.size) {
            val n = minOf(4096, wire.size - i)
            p.feed(wire.copyOfRange(i, i + n), n)
            i += n
            p.next()?.let { if (got == null) got = it else assertEquals(MsgType.PING, it.type) }
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals(MsgType.VIDEO, got!!.type)
        assertArrayEquals(body, got!!.body)
        assertTrue("took $ms ms", ms < 2_000)
    }
}
