package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class Ci200ParserTest {

    @Test
    fun parsesNormalStableFrame() {
        val raw = Ci200Protocol.encodeFrame(BigDecimal("12450.0"), status = "ST", mode = "GS", deviceId = 0, unit = "kg")
        assertEquals(22, raw.size)
        val frame = Ci200Protocol.parseFrame(raw)
        assertEquals("ST", frame.status)
        assertEquals("GS", frame.mode)
        assertEquals(0, frame.deviceId)
        assertEquals("kg", frame.unit)
        assertEquals(0, BigDecimal("12450.0").compareTo(frame.weight!!))
        assertTrue(frame.isStable)
        assertFalse(frame.isOverload)
        assertTrue(frame.lampValid)
        assertTrue(frame.stable)
        assertTrue(frame.zeroLamp.not())
        assertEquals(12450.0, frame.weightKg!!.toDouble(), 0.0001)
    }

    @Test
    fun parsesUnstableAndOverloadFrames() {
        val usRaw = Ci200Protocol.encodeFrame(BigDecimal("2510.5"), status = "US", mode = "GS", unit = "kg")
        val us = Ci200Protocol.parseFrame(usRaw)
        assertEquals("US", us.status)
        assertTrue(us.isUnstable)
        assertEquals(2510.5, us.weight!!.toDouble(), 0.0001)

        val olRaw = Ci200Protocol.encodeFrame(null, status = "OL", mode = "GS", unit = "kg")
        val ol = Ci200Protocol.parseFrame(olRaw)
        assertEquals("OL", ol.status)
        assertTrue(ol.isOverload)
        assertNull(ol.weight)
        assertEquals("--------", ol.weightText)
        assertNull(ol.weightKg)
    }

    @Test
    fun parsesNegativeWeight() {
        val raw = Ci200Protocol.encodeFrame(BigDecimal("-135.0"), status = "ST", mode = "NT", unit = "kg")
        val frame = Ci200Protocol.parseFrame(raw)
        assertEquals("NT", frame.mode)
        assertEquals(-135.0, frame.weight!!.toDouble(), 0.0001)
    }

    @Test
    fun handlesBinaryDeviceIdCommaAndLf() {
        // Device ID 44 -> 0x2C(','), 10 -> 0x0A(LF). Fixed-position slicing must survive.
        val commaRaw = Ci200Protocol.encodeFrame(BigDecimal("8730.0"), status = "ST", deviceId = 44, unit = "kg")
        assertEquals(0x2C, commaRaw[6].toInt() and 0xFF)
        val f1 = Ci200Protocol.parseFrame(commaRaw)
        assertEquals(44, f1.deviceId)
        assertEquals(8730.0, f1.weight!!.toDouble(), 0.0001)
        assertEquals("ST", f1.status)

        val lfRaw = Ci200Protocol.encodeFrame(BigDecimal("15680.0"), status = "US", deviceId = 10, unit = "kg")
        assertEquals(0x0A, lfRaw[6].toInt() and 0xFF)
        val f2 = Ci200Protocol.parseFrame(lfRaw)
        assertEquals(10, f2.deviceId)
        assertEquals("US", f2.status)
        assertEquals(15680.0, f2.weight!!.toDouble(), 0.0001)
    }

    @Test
    fun handlesFragmentedTcpChunks() {
        val a = Ci200Protocol.encodeFrame(BigDecimal("12450.0"), status = "ST", deviceId = 44)
        val b = Ci200Protocol.encodeFrame(BigDecimal("3200.0"), status = "US", deviceId = 10)
        val c = Ci200Protocol.encodeFrame(BigDecimal("0.0"), status = "ST", deviceId = 0)
        val stream = a + b + c

        val buffer = Ci200FrameBuffer()
        val parsed = ArrayList<Ci200Frame>()
        // 1-byte chunks (worst case TCP fragmentation)
        for (byte in stream) {
            parsed.addAll(buffer.feedParsed(byteArrayOf(byte)))
        }
        assertEquals(3, parsed.size)
        assertEquals(12450.0, parsed[0].weight!!.toDouble(), 0.0001)
        assertEquals(44, parsed[0].deviceId)
        assertEquals(3200.0, parsed[1].weight!!.toDouble(), 0.0001)
        assertEquals(10, parsed[1].deviceId)
        assertEquals(0.0, parsed[2].weight!!.toDouble(), 0.0001)
        assertEquals(0, buffer.errorCount)
    }

    @Test
    fun handlesCrLfSplitAcrossChunks() {
        val raw = Ci200Protocol.encodeFrame(BigDecimal("500.0"), status = "ST")
        val buffer = Ci200FrameBuffer()
        // Split right between CR and LF
        val part1 = raw.copyOfRange(0, raw.size - 1)
        val part2 = raw.copyOfRange(raw.size - 1, raw.size)
        assertEquals(0, buffer.feed(part1).size)
        val frames = buffer.feedParsed(part2)
        assertEquals(1, frames.size)
        assertEquals(500.0, frames[0].weight!!.toDouble(), 0.0001)
    }

    @Test
    fun resyncsAfterGarbagePrefix() {
        val garbage = byteArrayOf(0x00, 0x7F, 0x31, 0x32, 0x0D, 0x0A.toByte())
        val raw = Ci200Protocol.encodeFrame(BigDecimal("999.0"), status = "ST")
        val buffer = Ci200FrameBuffer()
        val frames = buffer.feedParsed(garbage + raw)
        assertEquals(1, frames.size)
        assertEquals(999.0, frames[0].weight!!.toDouble(), 0.0001)
    }

    @Test
    fun parses21ByteVariantWithoutSpaceSeparator() {
        val standard = Ci200Protocol.encodeFrame(BigDecimal("610.0"), status = "ST", unit = "kg")
        // remove separator space at index 17 -> 21 bytes
        val short = standard.copyOfRange(0, 17) + standard.copyOfRange(18, 22)
        assertEquals(21, short.size)
        val frame = Ci200Protocol.parseFrame(short)
        assertEquals("kg", frame.unit)
        assertEquals(610.0, frame.weight!!.toDouble(), 0.0001)
    }

    @Test
    fun convertsTonneUnitToKg() {
        val raw = Ci200Protocol.encodeFrame(BigDecimal("12.5"), status = "ST", unit = "t")
        val frame = Ci200Protocol.parseFrame(raw)
        assertEquals("t", frame.unit)
        assertEquals(12500.0, frame.weightKg!!.toDouble(), 0.0001)
    }

    @Test
    fun lampBitsDecoded() {
        val lamp = Ci200Protocol.buildLamp(stable = true, gross = true, zero = true)
        val raw = Ci200Protocol.encodeFrame(
            BigDecimal("0.0"),
            status = "ST",
            mode = "GS",
            deviceId = 0,
            unit = "kg",
            lamp = lamp
        )
        val frame = Ci200Protocol.parseFrame(raw)
        assertTrue(frame.lampValid)
        assertTrue(frame.stable)
        assertTrue(frame.grossLamp)
        assertTrue(frame.zeroLamp)
        assertFalse(frame.hold)
        assertFalse(frame.printer)
        assertFalse(frame.tareLamp)
    }

    @Test
    fun invalidHeaderRejected() {
        val bad = "XX,GS,     ,    0.0 kg\r\n".toByteArray(Charsets.US_ASCII)
        assertNull(Ci200Protocol.tryParse(bad))
    }

    @Test
    fun netWeightAndLossMath() {
        // 1차 12,450 / 2차 3,200 -> 기준 9,250
        val basic = WeighMath.calcNet(12450.0, 3200.0)
        assertEquals(9250.0, basic.base, 0.0001)
        assertEquals(0.0, basic.lossWeight, 0.0001)
        assertEquals(9250.0, basic.netWeight, 0.0001)

        // 감량(kg) 50 -> 실중량 9,200, 감량% 자동 계산
        val byKg = WeighMath.calcNet(12450.0, 3200.0, 0.0, 50.0)
        assertEquals(50.0, byKg.lossWeight, 0.0001)
        assertEquals(9200.0, byKg.netWeight, 0.0001)
        assertEquals(50.0 / 9250.0 * 100.0, byKg.lossPct, 0.001)

        // 감량% 2% -> 감량 185, 실중량 9,065
        val byPct = WeighMath.calcNet(12450.0, 3200.0, 2.0, 0.0)
        assertEquals(185.0, byPct.lossWeight, 0.0001)
        assertEquals(9065.0, byPct.netWeight, 0.0001)

        // 감량(kg) 이 기준보다 크면 0 아래로 내려가지 않는다
        val clamp = WeighMath.calcNet(5000.0, 4000.0, 0.0, 2000.0)
        assertEquals(0.0, clamp.netWeight, 0.0001)

        // 1회 단발: second=0
        val single = WeighMath.calcNet(3000.0, 0.0)
        assertEquals(3000.0, single.netWeight, 0.0001)
    }

    @Test
    fun amountCalcSupportsKgAndTonnePriceUnit() {
        assertEquals(920000L, WeighMath.calcAmount(9200.0, "kg", "kg", 100.0))
        // t 단가: 9,200 kg = 9.2 t x 100,000원 = 920,000원
        assertEquals(920000L, WeighMath.calcAmount(9200.0, "kg", "t", 100000.0))
        assertEquals(0L, WeighMath.calcAmount(9200.0, "kg", "kg", 0.0))
    }

    @Test
    fun frameBufferIgnoresEmptyInputAndKeepsPending() {
        val buffer = Ci200FrameBuffer()
        assertEquals(0, buffer.feed(ByteArray(0)).size)
        val raw = Ci200Protocol.encodeFrame(BigDecimal("123.0"), status = "ST")
        val partial = raw.copyOfRange(0, 10)
        assertEquals(0, buffer.feed(partial).size)
        assertEquals(10, buffer.pending.size)
        val done = buffer.feedParsed(raw.copyOfRange(10, raw.size))
        assertEquals(1, done.size)
        assertNotNull(done[0].weight)
        assertEquals(123.0, done[0].weight!!.toDouble(), 0.0001)
    }

    @Test
    fun tcpClientConnectsAndParsesStream() {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val out = sock.getOutputStream()
                    val f1 = Ci200Protocol.encodeFrame(BigDecimal("12450.0"), "ST", "GS", 44, "kg")
                    val f2 = Ci200Protocol.encodeFrame(BigDecimal("3200.0"), "US", "GS", 10, "kg")
                    // TCP 조각처럼 나눠서 전송
                    out.write(f1.copyOfRange(0, 10))
                    out.flush()
                    Thread.sleep(30)
                    out.write(f1.copyOfRange(10, f1.size))
                    out.write(f2)
                    out.flush()
                    Thread.sleep(400)
                }
            } catch (e: Exception) {
                // 서버 종료
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val latch = java.util.concurrent.CountDownLatch(2)
        val frames = java.util.concurrent.CopyOnWriteArrayList<Ci200Frame>()
        val states = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = Ci200TcpClient(
            host = "127.0.0.1",
            port = port,
            onFrame = { f ->
                frames.add(f)
                latch.countDown()
            },
            onState = { s -> states.add(s) }
        )
        client.start()
        val received = latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        client.stop()
        server.close()

        assertTrue("frames=${frames.size} states=$states", received)
        assertEquals(2, frames.size)
        assertEquals(12450.0, frames[0].weightKg!!.toDouble(), 0.001)
        assertEquals(44, frames[0].deviceId)
        assertEquals("ST", frames[0].status)
        assertEquals(3200.0, frames[1].weightKg!!.toDouble(), 0.001)
        assertEquals(10, frames[1].deviceId)
        assertEquals("US", frames[1].status)
        assertTrue(states.contains("connected"))
    }
}
