package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    // ------------------------------------------------------------------
    // 실제 NetEye S4101WD + CI-200 캡처 프레임 (2027-01-02)
    // 53 54 2C 47 53 2C 00 C4 2C 20 20 20 20 30 2E 32 34 20 6B 67 0D 0A
    // ST,GS,\x00\xC4,    0.24 kg\r\n  (lamp 0xC4 = 1100_0100 → 안정·총중량)
    // ------------------------------------------------------------------
    private fun capturedRealFrame(): ByteArray = byteArrayOf(
        0x53, 0x54, 0x2C, 0x47, 0x53, 0x2C, 0x00, 0xC4.toByte(),
        0x2C, 0x20, 0x20, 0x20, 0x20, 0x30, 0x2E, 0x32, 0x34,
        0x20, 0x6B, 0x67, 0x0D, 0x0A
    )

    @Test
    fun parsesCapturedRealNetEyeFrameWhole() {
        val raw = capturedRealFrame()
        assertEquals(22, raw.size)
        val frame = Ci200Protocol.parseFrame(raw)
        assertEquals("ST", frame.status)
        assertEquals("GS", frame.mode)
        assertEquals(0, frame.deviceId)
        assertEquals(0xC4, frame.lamp)
        assertEquals(0.24, frame.weight!!.toDouble(), 0.0001)
        assertEquals("kg", frame.unit)
        assertEquals(0.24, frame.weightKg!!.toDouble(), 0.0001)
        assertTrue(frame.lampValid)
        assertTrue(frame.stable)
        assertTrue(frame.grossLamp)
        assertFalse(frame.zeroLamp)
        assertTrue(frame.raw.contentEquals(raw))

        val buffer = Ci200FrameBuffer()
        val frames = buffer.feedParsed(raw)
        assertEquals(1, frames.size)
        assertEquals(0, buffer.errorCount)
        assertEquals(0.24, frames[0].weight!!.toDouble(), 0.0001)
    }

    @Test
    fun parsesCapturedRealNetEyeFrameSplitAfterByte7() {
        // NetEye S4101WD 가 실제로 쪼개 보내는 8바이트 + 14바이트 TCP 청크
        val raw = capturedRealFrame()
        val chunk1 = raw.copyOfRange(0, 8)
        val chunk2 = raw.copyOfRange(8, 22)
        val buffer = Ci200FrameBuffer()
        assertTrue(buffer.feed(chunk1).isEmpty())
        assertEquals(8, buffer.pending.size)
        val frames = buffer.feedParsed(chunk2)
        assertEquals(1, frames.size)
        assertEquals("ST", frames[0].status)
        assertEquals("GS", frames[0].mode)
        assertEquals(0.24, frames[0].weight!!.toDouble(), 0.0001)
        assertEquals("kg", frames[0].unit)
        assertEquals(0xC4, frames[0].lamp)
        assertEquals(0, buffer.errorCount)
    }

    // ------------------------------------------------------------------
    // 소수점 자리수 설정 (v1.0.2)
    // ------------------------------------------------------------------
    /** 무게 필드(9..16, 8바이트 ASCII)에 주어진 원문을 그대로 넣은 실제 22바이트 프레임을 만든다. */
    private fun frameWithWeightText(weightField: String): Ci200Frame {
        assertEquals(8, weightField.length)
        val raw = ("ST,GS," + '\u0000' + '\u00C4' + "," + weightField + " kg\r\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(22, raw.size)
        return Ci200Protocol.parseFrame(raw)
    }

    @Test
    fun decimalPlacesParsedFromRawWeightField() {
        // 실제 CI-200A 표시(-1.62 kg) 와 캡처 프레임(0.24 kg) 형태
        assertEquals(2, frameWithWeightText("    0.24").decimalPlaces)
        assertEquals(2, frameWithWeightText("   -1.62").decimalPlaces)
        assertEquals(0, frameWithWeightText("   12450").decimalPlaces)
        assertEquals(1, frameWithWeightText("   123.5").decimalPlaces)
        assertEquals(1, frameWithWeightText("     0.0").decimalPlaces)
        assertEquals(3, frameWithWeightText("   0.005").decimalPlaces)
        assertEquals(0, frameWithWeightText("      -0").decimalPlaces)
        // 과부하(OL) 프레임은 소수 0
        val ol = Ci200Protocol.parseFrame(Ci200Protocol.encodeFrame(null, "OL", "GS", 0, "kg"))
        assertEquals(0, ol.decimalPlaces)
    }

    @Test
    fun decimalPlacesFollowsEncodedFrameWeight() {
        assertEquals(
            2,
            Ci200Protocol.parseFrame(Ci200Protocol.encodeFrame(BigDecimal("0.24"), "ST", "GS")).decimalPlaces
        )
        assertEquals(
            2,
            Ci200Protocol.parseFrame(Ci200Protocol.encodeFrame(BigDecimal("-1.62"), "ST", "GS")).decimalPlaces
        )
        assertEquals(
            0,
            Ci200Protocol.parseFrame(Ci200Protocol.encodeFrame(BigDecimal("12450"), "ST", "GS")).decimalPlaces
        )
        assertEquals(
            1,
            Ci200Protocol.parseFrame(Ci200Protocol.encodeFrame(BigDecimal("123.5"), "ST", "GS")).decimalPlaces
        )
    }

    @Test
    fun formatWeightHonorsDecimalSetting() {
        // AUTO: 저울에서 감지한 자리수(fallbackDecimals) 를 따른다
        assertEquals("12,450", WeightFormat.formatWeight(12450.0, "AUTO", 0))
        assertEquals("-1.62", WeightFormat.formatWeight(-1.62, "AUTO", 2))
        assertEquals("-1.6", WeightFormat.formatWeight(-1.62, "AUTO", 1))
        assertEquals("12,450.00", WeightFormat.formatWeight(12450.0, "auto", 2)) // 대소문자 무관
        // 고정 자리수
        assertEquals("-2", WeightFormat.formatWeight(-1.62, "0"))
        assertEquals("-1.6", WeightFormat.formatWeight(-1.62, "1"))
        assertEquals("-1.62", WeightFormat.formatWeight(-1.62, "2"))
        assertEquals("-1.620", WeightFormat.formatWeight(-1.62, "3"))
        assertEquals("12,450", WeightFormat.formatWeight(12450.0, "0"))
        assertEquals("1,234.57", WeightFormat.formatWeight(1234.567, "2"))
        assertEquals("1,234.570", WeightFormat.formatWeight(1234.57, "3"))
        assertEquals("0.00", WeightFormat.formatWeight(0.0, "2"))
        // -0.001 은 2자리 반올림에서 "-0.00" 이 아니라 "0.00"
        assertEquals("0.00", WeightFormat.formatWeight(-0.001, "2"))
        // 잘못된 설정값이나 빈 값은 AUTO(감지값)로 되돌아간다
        assertEquals("-1.62", WeightFormat.formatWeight(-1.62, "abc", 2))
        assertEquals("-1.62", WeightFormat.formatWeight(-1.62, null, 2))
        // 해석 규칙
        assertEquals(2, WeightFormat.resolveDecimals("AUTO", 2))
        assertEquals(0, WeightFormat.resolveDecimals("AUTO", 0))
        assertEquals(3, WeightFormat.resolveDecimals("3", 1))
        assertEquals(2, WeightFormat.resolveDecimals(null, 2))
        // 설정 스냅샷
        val cfg = WeightFormatConfig.from(mapOf("decimal_places" to "AUTO", "detected_decimals" to "2"))
        assertEquals("-1.62", cfg.format(-1.62))
        assertEquals("12450.00", cfg.formatPlain(12450.0))
        val fixedCfg = WeightFormatConfig.from(mapOf("decimal_places" to "0", "detected_decimals" to "2"))
        assertEquals("12,450", fixedCfg.format(12450.0))
    }

    @Test
    fun formatPlainForCsvUsesDecimalSetting() {
        assertEquals("12450", WeightFormat.formatPlain(12450.0, "AUTO", 0))
        assertEquals("12450.00", WeightFormat.formatPlain(12450.0, "AUTO", 2))
        assertEquals("-1.62", WeightFormat.formatPlain(-1.62, "2"))
        assertEquals("-1.6", WeightFormat.formatPlain(-1.62, "1"))
        assertEquals("-2", WeightFormat.formatPlain(-1.62, "0"))
        assertEquals("0.00", WeightFormat.formatPlain(-0.001, "2"))
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(15)
        }
        return cond()
    }

    @Test
    fun tcpServerAcceptsNetEyeClientRealSplitFrameAndReconnect() {
        val frames = CopyOnWriteArrayList<Ci200Frame>()
        val states = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<String>()
        val peers = CopyOnWriteArrayList<String>()
        val raws = CopyOnWriteArrayList<ByteArray>()
        val frameLatch = CountDownLatch(2)
        val listeningAgain = CountDownLatch(1)
        val sawConnected = AtomicBoolean(false)
        val server = Ci200TcpServer(
            port = 0,
            onFrame = { f -> frames.add(f); frameLatch.countDown() },
            onState = { s ->
                states.add(s)
                if (s == "connected") sawConnected.set(true)
                if (s == "listening" && sawConnected.get()) listeningAgain.countDown()
            },
            onEvent = { e -> events.add(e) },
            onPeer = { p -> peers.add(p) },
            onRaw = { b -> raws.add(b) }
        )
        var port = 0
        server.start()
        try {
            assertTrue("listening state missing: $states", waitFor(5000) { states.contains("listening") && server.boundPort > 0 })
            port = server.boundPort
            val raw = capturedRealFrame()

            // NetEye 클라이언트 흉내: 정확히 8바이트 + 14바이트로 쪼개서 전송
            val s1 = Socket("127.0.0.1", port)
            s1.tcpNoDelay = true
            val out1 = s1.getOutputStream()
            out1.write(raw.copyOfRange(0, 8))
            out1.flush()
            Thread.sleep(40)
            out1.write(raw.copyOfRange(8, 22))
            out1.flush()
            // 두 번째 프레임은 한 덩어리로
            out1.write(Ci200Protocol.encodeFrame(BigDecimal("12450.0"), "ST", "GS", 0, "kg"))
            out1.flush()
            assertTrue("frames=${frames.size} states=$states", frameLatch.await(5, TimeUnit.SECONDS))
            assertEquals(2, frames.size)
            assertEquals("ST", frames[0].status)
            assertEquals("GS", frames[0].mode)
            assertEquals(0.24, frames[0].weight!!.toDouble(), 0.0001)
            assertEquals("kg", frames[0].unit)
            assertEquals(0xC4, frames[0].lamp)
            assertTrue(frames[0].raw.contentEquals(raw))
            assertEquals(12450.0, frames[1].weightKg!!.toDouble(), 0.001)
            assertTrue(peers.contains("127.0.0.1"))
            assertTrue(raws.isNotEmpty())
            assertTrue(events.any { it.contains("서버 시작") })
            assertTrue(events.any { it.contains("클라이언트 접속") })

            // NetEye Expire Time 처럼 상대가 끊으면 다시 listening 으로 돌아온다
            s1.close()
            assertTrue("not back to listening: $states", listeningAgain.await(5, TimeUnit.SECONDS))

            // 재접속 후에는 22바이트 한 덩어리로 수신
            val s2 = Socket("127.0.0.1", port)
            s2.tcpNoDelay = true
            s2.getOutputStream().write(raw)
            s2.getOutputStream().flush()
            Thread.sleep(60)
            s2.getOutputStream().write(raw.copyOfRange(0, 8))
            s2.getOutputStream().flush()
            Thread.sleep(30)
            s2.getOutputStream().write(raw.copyOfRange(8, 22))
            s2.getOutputStream().flush()
            assertTrue("reconnect frames=${frames.size}", waitFor(5000) { frames.size >= 4 })
            assertEquals(4, frames.size)
            assertEquals(0.24, frames[3].weight!!.toDouble(), 0.0001)
            assertEquals(2, states.count { it == "connected" })
            s2.close()
        } finally {
            server.stop()
        }
        // stop() 후 포트가 바로 풀려 다시 바인딩할 수 있어야 한다
        assertTrue(port > 0)
        val rebound = ServerSocket()
        rebound.reuseAddress = true
        rebound.bind(InetSocketAddress("127.0.0.1", port))
        rebound.close()
    }

    @Test
    fun tcpServerReplacesOldClientWhenNewClientConnects() {
        val frames = CopyOnWriteArrayList<Ci200Frame>()
        val states = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<String>()
        val server = Ci200TcpServer(
            port = 0,
            onFrame = { f -> frames.add(f) },
            onState = { s -> states.add(s) },
            onEvent = { e -> events.add(e) }
        )
        server.start()
        try {
            assertTrue(waitFor(5000) { states.contains("listening") && server.boundPort > 0 })
            val port = server.boundPort
            val a = Socket("127.0.0.1", port)
            a.tcpNoDelay = true
            assertTrue(waitFor(5000) { states.count { it == "connected" } == 1 })
            a.getOutputStream().write(Ci200Protocol.encodeFrame(BigDecimal("100.0"), "ST", "GS", 0, "kg"))
            a.getOutputStream().flush()
            assertTrue(waitFor(5000) { frames.size == 1 })

            // 새 클라이언트 B 접속 → 서버가 옛 A 연결을 닫아야 한다
            val b = Socket("127.0.0.1", port)
            b.tcpNoDelay = true
            assertTrue(waitFor(5000) { states.count { it == "connected" } == 2 })
            a.soTimeout = 1500
            val aClosed = try {
                a.getInputStream().read() < 0
            } catch (e: Exception) {
                true
            }
            assertTrue("old client should be closed by server", aClosed)
            assertTrue(events.any { it.contains("기존 연결 교체") })

            b.getOutputStream().write(Ci200Protocol.encodeFrame(BigDecimal("200.0"), "ST", "GS", 0, "kg"))
            b.getOutputStream().flush()
            assertTrue(waitFor(5000) { frames.size == 2 })
            assertEquals(200.0, frames[1].weight!!.toDouble(), 0.001)
            a.close()
            b.close()
        } finally {
            server.stop()
        }
    }

    @Test
    fun networkUtilsPrefersWifiAndHandlesOfflineGracefully() {
        assertNull(NetworkUtils.chooseBestIpv4(emptyList()))
        // 모바일 데이터(rmnet0)가 함께 있어도 Wi-Fi(wlan0) 주소를 고른다
        assertEquals(
            "10.11.105.23",
            NetworkUtils.chooseBestIpv4(listOf("rmnet0" to "10.99.1.2", "wlan0" to "10.11.105.23"))
        )
        assertEquals("192.168.0.7", NetworkUtils.chooseBestIpv4(listOf("wlan0" to "192.168.0.7")))
        assertEquals("8.8.4.4", NetworkUtils.chooseBestIpv4(listOf("wlan0" to "8.8.4.4")))
        assertTrue(NetworkUtils.isPrivate("10.0.0.1"))
        assertTrue(NetworkUtils.isPrivate("192.168.1.5"))
        assertTrue(NetworkUtils.isPrivate("172.16.5.4"))
        assertFalse(NetworkUtils.isPrivate("172.32.5.4"))
        // 실제 인터페이스 조회가 예외 없이 끝나야 한다 (오프라인이면 null 가능)
        NetworkUtils.currentWifiIpv4()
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

    // ------------------------------------------------------------------
    // v1.0.3 원격 영점(ZERO) 명령 — CAS CI-200A 공식 프로토콜
    // 형식: 'D' + dd(F26 Device ID 2자리) + 'K' + 'Z' + CR + LF
    // ------------------------------------------------------------------
    private fun hex(bytes: ByteArray): String =
        bytes.joinToString(" ") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }

    @Test
    fun encodeZeroCommandDeviceId00() {
        val cmd = Ci200Protocol.encodeZeroCommand(0)
        assertEquals(7, cmd.size)
        assertEquals("44 30 30 4B 5A 0D 0A", hex(cmd))
        assertEquals("D00KZ\r\n", String(cmd, Charsets.US_ASCII))
        assertEquals("D00KZ", Ci200Protocol.zeroCommandAscii(0))
    }

    @Test
    fun encodeZeroCommandDeviceId11AndBounds() {
        val cmd = Ci200Protocol.encodeZeroCommand(11)
        assertEquals("44 31 31 4B 5A 0D 0A", hex(cmd))
        assertEquals("D11KZ\r\n", String(cmd, Charsets.US_ASCII))
        // 범위(0~99) 밖은 0~99 로 잘라낸다
        assertEquals("D99KZ", Ci200Protocol.zeroCommandAscii(150))
        assertEquals("D00KZ", Ci200Protocol.zeroCommandAscii(-5))
        assertEquals("44 39 39 4B 5A 0D 0A", hex(Ci200Protocol.encodeZeroCommand(150)))
        // 설정값 정규화: "0"/"7"/"11" → 두 자리, 잘못된 값 → "00"
        assertEquals("00", Ci200Protocol.normalizeDeviceId(null))
        assertEquals("00", Ci200Protocol.normalizeDeviceId(""))
        assertEquals("00", Ci200Protocol.normalizeDeviceId("0"))
        assertEquals("07", Ci200Protocol.normalizeDeviceId("7"))
        assertEquals("11", Ci200Protocol.normalizeDeviceId("11"))
        assertEquals("99", Ci200Protocol.normalizeDeviceId("150"))
    }

    @Test
    fun tcpServerSendDeliversZeroCommandToLoopbackClient() {
        val states = CopyOnWriteArrayList<String>()
        val server = Ci200TcpServer(
            port = 0,
            onFrame = {},
            onState = { s -> states.add(s) }
        )
        server.start()
        try {
            assertTrue(waitFor(5000) { states.contains("listening") && server.boundPort > 0 })
            val client = Socket("127.0.0.1", server.boundPort)
            client.tcpNoDelay = true
            client.soTimeout = 3000
            try {
                assertTrue(waitFor(5000) { states.contains("connected") })
                val input = client.getInputStream()
                // 접속한 클라이언트로 D00KZ\r\n 이 그대로 전달되어야 한다
                assertTrue(server.send(Ci200Protocol.encodeZeroCommand(0)))
                val buf = ByteArray(7)
                var read = 0
                while (read < 7) {
                    val n = input.read(buf, read, 7 - read)
                    assertTrue("unexpected EOF after $read bytes", n > 0)
                    read += n
                }
                assertEquals("44 30 30 4B 5A 0D 0A", hex(buf))
                // Device ID 11 → D11KZ\r\n (CAS 공식 매뉴얼 예시)
                assertTrue(server.send(Ci200Protocol.encodeZeroCommand(11)))
                val buf2 = ByteArray(7)
                var read2 = 0
                while (read2 < 7) {
                    val n = input.read(buf2, read2, 7 - read2)
                    assertTrue("unexpected EOF after $read2 bytes", n > 0)
                    read2 += n
                }
                assertEquals("44 31 31 4B 5A 0D 0A", hex(buf2))
            } finally {
                client.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun tcpServerSendReturnsFalseWithoutClient() {
        val states = CopyOnWriteArrayList<String>()
        val server = Ci200TcpServer(
            port = 0,
            onFrame = {},
            onState = { s -> states.add(s) }
        )
        // 시작 전에도 예외 없이 false
        assertFalse(server.send(Ci200Protocol.encodeZeroCommand(0)))
        server.start()
        try {
            assertTrue(waitFor(5000) { states.contains("listening") && server.boundPort > 0 })
            // 수신 대기 중(클라이언트 없음)에도 false
            assertFalse(server.send(Ci200Protocol.encodeZeroCommand(0)))
            // 접속 중에는 true, 끊기면 다시 false
            val c = Socket("127.0.0.1", server.boundPort)
            assertTrue(waitFor(5000) { states.contains("connected") })
            assertTrue(server.send(Ci200Protocol.encodeZeroCommand(0)))
            c.close()
            assertTrue(waitFor(5000) { states.count { it == "listening" } >= 2 })
            assertFalse(server.send(Ci200Protocol.encodeZeroCommand(0)))
        } finally {
            server.stop()
        }
    }

    @Test
    fun tcpClientSendDeliversZeroCommandToLoopbackServer() {
        val ss = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port = ss.localPort
        val received = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        val serverThread = Thread {
            try {
                ss.accept().use { sock ->
                    sock.soTimeout = 3000
                    val buf = ByteArray(7)
                    val input = sock.getInputStream()
                    var read = 0
                    while (read < 7) {
                        val n = input.read(buf, read, 7 - read)
                        if (n <= 0) break
                        read += n
                    }
                    received.add(buf.copyOfRange(0, read))
                    Thread.sleep(200)
                }
            } catch (e: Exception) {
                // 서버 종료
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val states = CopyOnWriteArrayList<String>()
        val client = Ci200TcpClient(
            host = "127.0.0.1",
            port = port,
            onFrame = {},
            onState = { s -> states.add(s) }
        )
        // 연결 전에는 false
        assertFalse(client.send(Ci200Protocol.encodeZeroCommand(0)))
        client.start()
        try {
            assertTrue(waitFor(5000) { states.contains("connected") })
            assertTrue(client.send(Ci200Protocol.encodeZeroCommand(0)))
            val got = received.poll(5, TimeUnit.SECONDS)
            assertNotNull("zero command not received by loopback server", got)
            assertEquals("44 30 30 4B 5A 0D 0A", hex(got!!))
        } finally {
            client.stop()
            ss.close()
        }
    }

    // ------------------------------------------------------------------
    // v1.0.4 F31=4 명령 모드 중량 자동 요청(D{dd}KW)
    // 형식: 'D' + dd(F26 Device ID 2자리) + 'K' + 'W' + CR + LF
    // ------------------------------------------------------------------
    private fun readExactly(input: java.io.InputStream, size: Int): ByteArray {
        val buf = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buf, read, size - read)
            assertTrue("unexpected EOF after $read bytes", n > 0)
            read += n
        }
        return buf
    }

    @Test
    fun encodeWeightRequestCommandDeviceId00And11() {
        val c0 = Ci200Protocol.encodeWeightRequestCommand(0)
        assertEquals(7, c0.size)
        assertEquals("44 30 30 4B 57 0D 0A", hex(c0))
        assertEquals("D00KW\r\n", String(c0, Charsets.US_ASCII))
        assertEquals("D00KW", Ci200Protocol.weightRequestAscii(0))

        val c11 = Ci200Protocol.encodeWeightRequestCommand(11)
        assertEquals(7, c11.size)
        assertEquals("44 31 31 4B 57 0D 0A", hex(c11))
        assertEquals("D11KW\r\n", String(c11, Charsets.US_ASCII))
        assertEquals("D11KW", Ci200Protocol.weightRequestAscii(11))

        // 범위(0~99) 밖은 0~99 로 잘라낸다
        assertEquals("D99KW", Ci200Protocol.weightRequestAscii(150))
        assertEquals("D00KW", Ci200Protocol.weightRequestAscii(-5))
        assertEquals("44 39 39 4B 57 0D 0A", hex(Ci200Protocol.encodeWeightRequestCommand(150)))

        // 영점 명령(D{dd}KZ)과는 마지막 글자(W/Z)만 다르다
        assertEquals("D00K", Ci200Protocol.zeroCommandAscii(0).dropLast(1))
        assertEquals("D00K", Ci200Protocol.weightRequestAscii(0).dropLast(1))
        assertEquals("D07K", Ci200Protocol.zeroCommandAscii(7).dropLast(1))
        assertEquals("D07K", Ci200Protocol.weightRequestAscii(7).dropLast(1))
    }

    @Test
    fun frameBufferResyncsAfterCommandEchoPrefix() {
        val raw = capturedRealFrame()

        // 1) 명령 메아리 D00KW\r\n 뒤에 실제 프레임이 한 덩어리로 온 경우 — 오류로 세지 않고 건너뛴다
        val buf1 = Ci200FrameBuffer()
        val f1 = buf1.feedParsed(Ci200Protocol.encodeWeightRequestCommand(0) + raw)
        assertEquals(1, f1.size)
        assertEquals("ST", f1[0].status)
        assertEquals("GS", f1[0].mode)
        assertEquals(0.24, f1[0].weight!!.toDouble(), 0.0001)
        assertEquals(2, f1[0].decimalPlaces)
        assertEquals(0xC4, f1[0].lamp)
        assertEquals(0, buf1.errorCount)
        assertEquals(0, buf1.pending.size)

        // 2) 영점 명령 메아리 D00KZ\r\n + 프레임을 1바이트씩 조각내도 그대로 파싱된다
        val buf2 = Ci200FrameBuffer()
        val stream = Ci200Protocol.encodeZeroCommand(0) + raw
        val out = ArrayList<Ci200Frame>()
        for (b in stream) out.addAll(buf2.feedParsed(byteArrayOf(b)))
        assertEquals(1, out.size)
        assertEquals(0.24, out[0].weight!!.toDouble(), 0.0001)
        assertEquals(2, out[0].decimalPlaces)
        assertEquals(0, buf2.errorCount)
        assertEquals(0, buf2.pending.size)

        // 3) 메아리 뒤에 바로 프레임 헤더가 붙어 CR LF 구분 없이 와도 ST, 헤더로 재동기화한다
        val buf3 = Ci200FrameBuffer()
        val glued = Ci200Protocol.weightRequestAscii(0).toByteArray(Charsets.US_ASCII) + raw
        val f3 = buf3.feedParsed(glued)
        assertEquals(1, f3.size)
        assertEquals("ST", f3[0].status)
        assertEquals(0.24, f3[0].weight!!.toDouble(), 0.0001)
        assertEquals(0, buf3.pending.size)

        // 4) 요청/응답 반복: D11KW 메아리 + 프레임 2쌍이 한 번에 와도 둘 다 파싱
        val buf4 = Ci200FrameBuffer()
        val two = Ci200Protocol.encodeWeightRequestCommand(11) + raw +
            Ci200Protocol.encodeWeightRequestCommand(11) + raw
        val f4 = buf4.feedParsed(two)
        assertEquals(2, f4.size)
        assertEquals(0.24, f4[0].weight!!.toDouble(), 0.0001)
        assertEquals(0.24, f4[1].weight!!.toDouble(), 0.0001)
        assertEquals(0, buf4.errorCount)
    }

    @Test
    fun tcpServerWeightRequestLoopbackGetsCapturedFrame() {
        val frames = CopyOnWriteArrayList<Ci200Frame>()
        val states = CopyOnWriteArrayList<String>()
        val server = Ci200TcpServer(
            port = 0,
            onFrame = { f -> frames.add(f) },
            onState = { s -> states.add(s) }
        )
        server.start()
        try {
            assertTrue(waitFor(5000) { states.contains("listening") && server.boundPort > 0 })
            // NetEye 뒤의 CI-200A 흉내: D00KW\r\n 을 읽으면 캡처 프레임으로 응답한다
            val device = Socket("127.0.0.1", server.boundPort)
            device.tcpNoDelay = true
            device.soTimeout = 3000
            try {
                assertTrue(waitFor(5000) { states.contains("connected") })
                val input = device.getInputStream()
                val output = device.getOutputStream()
                val captured = capturedRealFrame()

                // 1회차: D00KW\r\n → 실제 캡처 프레임(0.24 kg, 소수 2자리)으로 응답
                assertTrue(server.send(Ci200Protocol.encodeWeightRequestCommand(0)))
                val cmd1 = readExactly(input, 7)
                assertEquals("44 30 30 4B 57 0D 0A", hex(cmd1))
                output.write(captured)
                output.flush()

                // 2회차: 곧바로 한 번 더 요청 → 다른 중량으로 응답
                assertTrue(server.send(Ci200Protocol.encodeWeightRequestCommand(0)))
                val cmd2 = readExactly(input, 7)
                assertEquals("44 30 30 4B 57 0D 0A", hex(cmd2))
                output.write(Ci200Protocol.encodeFrame(BigDecimal("12450.0"), "ST", "GS", 0, "kg"))
                output.flush()

                assertTrue("frames=${frames.size}", waitFor(5000) { frames.size == 2 })
                val first = frames[0]
                assertEquals("ST", first.status)
                assertEquals("GS", first.mode)
                assertEquals(0.24, first.weight!!.toDouble(), 0.0001)
                assertEquals("kg", first.unit)
                assertEquals(2, first.decimalPlaces)
                assertEquals(0xC4, first.lamp)
                assertTrue(first.raw.contentEquals(captured))
                assertEquals(12450.0, frames[1].weightKg!!.toDouble(), 0.001)
            } finally {
                device.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun pollIntervalClampedAndDefaults() {
        assertEquals(300L, WeighbridgeDb.clampPollIntervalMs(null))
        assertEquals(300L, WeighbridgeDb.clampPollIntervalMs(""))
        assertEquals(300L, WeighbridgeDb.clampPollIntervalMs("abc"))
        assertEquals(150L, WeighbridgeDb.clampPollIntervalMs("50"))
        assertEquals(150L, WeighbridgeDb.clampPollIntervalMs("150"))
        assertEquals(500L, WeighbridgeDb.clampPollIntervalMs("500"))
        assertEquals(2000L, WeighbridgeDb.clampPollIntervalMs("2500"))
        assertEquals("1", WeighbridgeDb.DEFAULT_SETTINGS[WeighbridgeDb.SETTING_COMMAND_MODE_POLL])
        assertEquals("300", WeighbridgeDb.DEFAULT_SETTINGS[WeighbridgeDb.SETTING_POLL_INTERVAL_MS])
        assertEquals("00", WeighbridgeDb.DEFAULT_SETTINGS["device_id"])
    }

    // ------------------------------------------------------------------
    // v1.0.5 CI-600A Command Mode 2 (Menu-2207 = 6) — 1·2차 접점(S1/S2) 설정값 전송
    // 형식: 'D' + dd + 'S' + step(1~6) + 00000(5자리, 소수점 없음) + CR + LF
    // ------------------------------------------------------------------

    @Test
    fun encodeSetpointCommandStep1AndStep2() {
        // ID 00, 1차 접점 1500 → D00S101500\r\n (매뉴얼 예시 그대로)
        val c1 = Ci200Protocol.encodeSetpointCommand(0, 1, 1500)
        assertEquals(12, c1.size)
        assertEquals("44 30 30 53 31 30 31 35 30 30 0D 0A", hex(c1))
        assertEquals("D00S101500\r\n", String(c1, Charsets.US_ASCII))
        assertEquals("D00S101500", Ci200Protocol.setpointCommandAscii(0, 1, 1500))

        // ID 00, 2차 접점 3000 → D00S203000\r\n
        val c2 = Ci200Protocol.encodeSetpointCommand(0, 2, 3000)
        assertEquals(12, c2.size)
        assertEquals("44 30 30 53 32 30 33 30 30 30 0D 0A", hex(c2))
        assertEquals("D00S203000\r\n", String(c2, Charsets.US_ASCII))
        assertEquals("D00S203000", Ci200Protocol.setpointCommandAscii(0, 2, 3000))
    }

    @Test
    fun encodeSetpointCommandDeviceId11AndFiveDigitPadding() {
        val c = Ci200Protocol.encodeSetpointCommand(11, 1, 50)
        assertEquals(12, c.size)
        assertEquals("D11S100050\r\n", String(c, Charsets.US_ASCII))
        assertEquals("D11S100050", Ci200Protocol.setpointCommandAscii(11, 1, 50))
        assertEquals("44 31 31 53 31 30 30 30 35 30 0D 0A", hex(c))

        // 소수점 없는 정수 5자리 0 채움
        assertEquals("D00S100000", Ci200Protocol.setpointCommandAscii(0, 1, 0))
        assertEquals("D00S299999", Ci200Protocol.setpointCommandAscii(0, 2, 99999))
        assertEquals("D07S300000", Ci200Protocol.setpointCommandAscii(7, 3, 0))
        // step 1~6 모두 한 자리 그대로
        assertEquals("D00S401500", Ci200Protocol.setpointCommandAscii(0, 4, 1500))
        assertEquals("D00S501500", Ci200Protocol.setpointCommandAscii(0, 5, 1500))
        assertEquals("D00S601500", Ci200Protocol.setpointCommandAscii(0, 6, 1500))
        // 범위(0~99) 밖 Device ID 는 0~99 로 잘라낸다
        assertEquals("D99S100001", Ci200Protocol.setpointCommandAscii(150, 1, 1))
        assertEquals("D00S100001", Ci200Protocol.setpointCommandAscii(-5, 1, 1))
    }

    @Test
    fun encodeSetpointCommandRejectsInvalidStepAndValue() {
        val bad: List<() -> ByteArray> = listOf(
            { Ci200Protocol.encodeSetpointCommand(0, 0, 100) },
            { Ci200Protocol.encodeSetpointCommand(0, 7, 100) },
            { Ci200Protocol.encodeSetpointCommand(0, -1, 100) },
            { Ci200Protocol.encodeSetpointCommand(0, 1, -1) },
            { Ci200Protocol.encodeSetpointCommand(0, 1, 100000) }
        )
        for (call in bad) {
            var thrown = false
            try {
                call()
            } catch (e: FrameException) {
                thrown = true
            }
            assertTrue("expected FrameException", thrown)
        }
    }

    @Test
    fun parseSetpointToRawIntScalesByActiveDecimalPlaces() {
        // 소수 자리수만큼 10^dp 를 곱해 소수점 없는 정수로 (매뉴얼: "Please input without the decimal point.")
        assertEquals(1500, Ci200Protocol.parseSetpointToRawInt("1500", 0))
        assertEquals(150, Ci200Protocol.parseSetpointToRawInt("1.50", 2))
        assertEquals(125, Ci200Protocol.parseSetpointToRawInt("12.5", 1))
        assertEquals(1500, Ci200Protocol.parseSetpointToRawInt("1,500", 0))
        assertEquals(1500, Ci200Protocol.parseSetpointToRawInt(" 1,500 ", 0))
        assertEquals(0, Ci200Protocol.parseSetpointToRawInt("0", 0))
        assertEquals(99999, Ci200Protocol.parseSetpointToRawInt("99999", 0))
        assertEquals(99999, Ci200Protocol.parseSetpointToRawInt("99.999", 3))
        // HALF_UP 반올림
        assertEquals(156, Ci200Protocol.parseSetpointToRawInt("1.555", 2))
        assertEquals(1501, Ci200Protocol.parseSetpointToRawInt("1500.5", 0))
        assertEquals(150, Ci200Protocol.parseSetpointToRawInt("1.5", 2))

        // 잘못된 입력 · 음수 · 99999 초과는 null
        assertNull(Ci200Protocol.parseSetpointToRawInt("", 0))
        assertNull(Ci200Protocol.parseSetpointToRawInt("   ", 0))
        assertNull(Ci200Protocol.parseSetpointToRawInt("-1", 0))
        assertNull(Ci200Protocol.parseSetpointToRawInt("-0.01", 0))
        assertNull(Ci200Protocol.parseSetpointToRawInt("-1.50", 2))
        assertNull(Ci200Protocol.parseSetpointToRawInt("100000", 0))
        assertNull(Ci200Protocol.parseSetpointToRawInt("100.000", 3))
        assertNull(Ci200Protocol.parseSetpointToRawInt("abc", 0))
        assertNull(Ci200Protocol.parseSetpointToRawInt("1.2.3", 2))

        // 입력값 그대로 12바이트 명령까지 이어진다: dp=2, "1.50" → D00S100150\r\n
        val raw = Ci200Protocol.parseSetpointToRawInt("1.50", 2)!!
        assertEquals("D00S100150\r\n", String(Ci200Protocol.encodeSetpointCommand(0, 1, raw), Charsets.US_ASCII))
    }

    @Test
    fun frameBufferSkipsSetpointCommandEchoCleanly() {
        val raw = capturedRealFrame()

        // 1) D00S101500\r\n 메아리 뒤에 실제 22바이트 프레임 — 오류 0, 프레임 1개
        val buf1 = Ci200FrameBuffer()
        val f1 = buf1.feedParsed(Ci200Protocol.encodeSetpointCommand(0, 1, 1500) + raw)
        assertEquals(1, f1.size)
        assertEquals("ST", f1[0].status)
        assertEquals("GS", f1[0].mode)
        assertEquals(0.24, f1[0].weight!!.toDouble(), 0.0001)
        assertEquals(2, f1[0].decimalPlaces)
        assertEquals(0, buf1.errorCount)
        assertEquals(0, buf1.pending.size)

        // 2) 1차·2차 메아리가 연달아 오고 1바이트씩 조각나도 그대로 파싱된다
        val buf2 = Ci200FrameBuffer()
        val stream = Ci200Protocol.encodeSetpointCommand(0, 1, 1500) +
            Ci200Protocol.encodeSetpointCommand(0, 2, 3000) + raw
        val out = ArrayList<Ci200Frame>()
        for (b in stream) out.addAll(buf2.feedParsed(byteArrayOf(b)))
        assertEquals(1, out.size)
        assertEquals(0.24, out[0].weight!!.toDouble(), 0.0001)
        assertEquals(2, out[0].decimalPlaces)
        assertEquals(0, buf2.errorCount)
        assertEquals(0, buf2.pending.size)

        // 3) 메아리만 왔을 때 — 프레임 0개, 오류 0, 버퍼에 남는 것 없음
        val buf3 = Ci200FrameBuffer()
        assertEquals(0, buf3.feedParsed(Ci200Protocol.encodeSetpointCommand(0, 1, 1500)).size)
        assertEquals(0, buf3.feedParsed(Ci200Protocol.encodeSetpointCommand(0, 2, 3000)).size)
        assertEquals(0, buf3.errorCount)
        assertEquals(0, buf3.pending.size)

        // 4) step 이 1~6 밖인 D00S701500 은 메아리가 아니므로 오류로 센다
        val buf4 = Ci200FrameBuffer()
        assertEquals(0, buf4.feedParsed("D00S701500\r\n".toByteArray(Charsets.US_ASCII)).size)
        assertEquals(1, buf4.errorCount)

        // 5) 영점·중량 요청·접점 메아리가 섞여도 모두 조용히 건너뛴다
        val buf5 = Ci200FrameBuffer()
        val mixed = Ci200Protocol.encodeWeightRequestCommand(0) +
            Ci200Protocol.encodeSetpointCommand(0, 1, 1500) +
            Ci200Protocol.encodeZeroCommand(0) +
            Ci200Protocol.encodeSetpointCommand(0, 2, 3000) + raw
        val f5 = buf5.feedParsed(mixed)
        assertEquals(1, f5.size)
        assertEquals(0.24, f5[0].weight!!.toDouble(), 0.0001)
        assertEquals(0, buf5.errorCount)
        assertEquals(0, buf5.pending.size)
    }

    @Test
    fun tcpServerSendDeliversSetpointCommandToLoopbackClient() {
        val frames = CopyOnWriteArrayList<Ci200Frame>()
        val states = CopyOnWriteArrayList<String>()
        val server = Ci200TcpServer(
            port = 0,
            onFrame = { f -> frames.add(f) },
            onState = { s -> states.add(s) }
        )
        server.start()
        try {
            assertTrue(waitFor(5000) { states.contains("listening") && server.boundPort > 0 })
            val client = Socket("127.0.0.1", server.boundPort)
            client.tcpNoDelay = true
            client.soTimeout = 3000
            try {
                assertTrue(waitFor(5000) { states.contains("connected") })
                val input = client.getInputStream()
                val output = client.getOutputStream()

                // 1차 접점 1500 → D00S101500\r\n 12바이트가 그대로 도착한다
                assertTrue(server.send(Ci200Protocol.encodeSetpointCommand(0, 1, 1500)))
                val buf1 = readExactly(input, 12)
                assertEquals("44 30 30 53 31 30 31 35 30 30 0D 0A", hex(buf1))
                assertEquals("D00S101500\r\n", String(buf1, Charsets.US_ASCII))

                // 2차 접점 3000 → D00S203000\r\n
                assertTrue(server.send(Ci200Protocol.encodeSetpointCommand(0, 2, 3000)))
                val buf2 = readExactly(input, 12)
                assertEquals("44 30 30 53 32 30 33 30 30 30 0D 0A", hex(buf2))

                // CI-600A 처럼 받은 명령을 그대로 메아리한 뒤 실제 22바이트 중량 프레임을 보낸다
                output.write(buf1)
                output.write(buf2)
                output.write(capturedRealFrame())
                output.flush()
                assertTrue("frames=${frames.size}", waitFor(5000) { frames.size == 1 })
                assertEquals("ST", frames[0].status)
                assertEquals(0.24, frames[0].weight!!.toDouble(), 0.0001)
                assertEquals(2, frames[0].decimalPlaces)
            } finally {
                client.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun setpointSettingDefaultsAndKeys() {
        assertEquals("", WeighbridgeDb.DEFAULT_SETTINGS[WeighbridgeDb.SETTING_SP1_VALUE])
        assertEquals("", WeighbridgeDb.DEFAULT_SETTINGS[WeighbridgeDb.SETTING_SP2_VALUE])
        assertEquals("sp1_value", WeighbridgeDb.SETTING_SP1_VALUE)
        assertEquals("sp2_value", WeighbridgeDb.SETTING_SP2_VALUE)
        assertEquals("1", WeighbridgeDb.DEFAULT_SETTINGS["command_mode_poll"])
        assertEquals("00", WeighbridgeDb.DEFAULT_SETTINGS["device_id"])
    }

    // ------------------------------------------------------------------
    // v1.0.6 CI-600A 마이너스 무게 — 부호와 숫자 사이 공백(" -  135 ")
    // 매뉴얼 9-4 Weight Data(8 byte): 135kg = "    135 ", -135kg = " -  135 "
    // ------------------------------------------------------------------

    @Test
    fun normalizeWeightNumberJoinsSignAndDigits() {
        assertEquals("-135", Ci200Protocol.normalizeWeightNumber(" -  135 "))
        assertEquals("-1.62", Ci200Protocol.normalizeWeightNumber("-   1.62"))
        assertEquals("-0.24", Ci200Protocol.normalizeWeightNumber("-  0.24 "))
        assertEquals("-13.5", Ci200Protocol.normalizeWeightNumber(" -  13.5"))
        assertEquals("2.5", Ci200Protocol.normalizeWeightNumber("+  2.5"))
        assertEquals("2.5", Ci200Protocol.normalizeWeightNumber("  +2.5 "))
        assertEquals("135", Ci200Protocol.normalizeWeightNumber("    135 "))
        assertEquals("-135", Ci200Protocol.normalizeWeightNumber("-135"))
        assertEquals("", Ci200Protocol.normalizeWeightNumber("        "))
        // 숫자 사이에 공백이 낀 문자열은 건드리지 않는다 (BigDecimal 이 거부)
        assertEquals("1 2", Ci200Protocol.normalizeWeightNumber(" 1 2 "))
    }

    @Test
    fun parsesCi600NegativeWeightWithSpacesBetweenSignAndDigits() {
        // CAS CI-600A 매뉴얼 9-4 예시 그대로: -135kg → ' ' '-' ' ' ' ' '1' '3' '5' ' '
        val f135 = frameWithWeightText(" -  135 ")
        assertEquals("ST", f135.status)
        assertEquals(-135.0, f135.weight!!.toDouble(), 0.0001)
        assertEquals(0, f135.decimalPlaces)
        assertEquals(" -  135 ", f135.weightText)

        val f162 = frameWithWeightText("-   1.62")
        assertEquals(-1.62, f162.weight!!.toDouble(), 0.0001)
        assertEquals(2, f162.decimalPlaces)

        val f024 = frameWithWeightText("-  0.24 ")
        assertEquals(-0.24, f024.weight!!.toDouble(), 0.0001)
        assertEquals(2, f024.decimalPlaces)

        val f135d = frameWithWeightText(" -  13.5")
        assertEquals(-13.5, f135d.weight!!.toDouble(), 0.0001)
        assertEquals(1, f135d.decimalPlaces)

        // 실제 CI-600A 에서 "-22 kg" 로 들어오던 형태 (부호 뒤 공백)
        val f22 = frameWithWeightText(" -   22 ")
        assertEquals(-22.0, f22.weight!!.toDouble(), 0.0001)
        assertEquals(0, f22.decimalPlaces)

        // 양수와 공백 없는 음수는 그대로
        assertEquals(135.0, frameWithWeightText("    135 ").weight!!.toDouble(), 0.0001)
        assertEquals(-135.0, frameWithWeightText("    -135").weight!!.toDouble(), 0.0001)

        // 과부하 표시("--------") 는 숫자가 아니다
        assertNull(frameWithWeightText("--------").weight)
        assertNull(Ci200Protocol.parseFrame(Ci200Protocol.encodeFrame(null, "OL", "GS", 0, "kg")).weight)
    }

    @Test
    fun relayStatusByteAtByte17KeepsUnitAndWeightParsing() {
        // CI-600A Menu-2206=4 "CAS 22Bytes with relay status": [17] 자리에 릴레이 상태 바이트(Out1~Out8)가 온다.
        // 예) Out1·Out3 켜짐 = 0x05
        val body = "ST,GS," + '\u0000' + '\u00C4' + "," + " -  135 " + '\u0005' + "kg"
        val raw = (body + "\r\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(22, raw.size)
        val frame = Ci200Protocol.parseFrame(raw)
        assertEquals("kg", frame.unit)
        assertEquals(-135.0, frame.weight!!.toDouble(), 0.0001)
        assertEquals(0, frame.decimalPlaces)

        // 릴레이 바이트가 0x7F 를 넘어도(Out8 켜짐 = 0x80) 단위는 그대로 [18:20] 에서 읽는다
        val hi = ("ST,GS," + '\u0000' + '\u00C4' + "," + " -  135 " + '\u0080' + "kg\r\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(0x80, hi[17].toInt() and 0xFF)
        val f2 = Ci200Protocol.parseFrame(hi)
        assertEquals("kg", f2.unit)
        assertEquals(-135.0, f2.weight!!.toDouble(), 0.0001)

        // 릴레이 바이트가 우연히 0x20(공백)이어도 표준 22바이트와 똑같이 읽는다
        val sp = ("ST,GS," + '\u0000' + '\u00C4' + "," + " -  135 " + ' ' + "kg\r\n").toByteArray(Charsets.ISO_8859_1)
        val f3 = Ci200Protocol.parseFrame(sp)
        assertEquals("kg", f3.unit)
        assertEquals(-135.0, f3.weight!!.toDouble(), 0.0001)

        // [17] 에 단위가 바로 붙고 [19] 가 공백인 22바이트 변형은 [17:19] 를 단위로 읽는다
        val glued = ("ST,GS," + '\u0000' + '\u00C4' + "," + "   610.0" + "kg \r\n").toByteArray(Charsets.ISO_8859_1)
        assertEquals(22, glued.size)
        val f4 = Ci200Protocol.parseFrame(glued)
        assertEquals("kg", f4.unit)
        assertEquals(610.0, f4.weight!!.toDouble(), 0.0001)
    }
}
