package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.0.0 명령 메아리(ACK) 확인 — 접점 S1/S2 · 영점 KZ 메아리 해석·정규화·불일치 거부·시간 초과 테스트.
 */
class CommandAckTest {

    // ------------------------------------------------------------------
    // CommandEchoParser — 메아리 해석과 정규화
    // ------------------------------------------------------------------
    @Test
    fun parsesSetpointEchoesForSp1AndSp2() {
        val s1 = CommandEchoParser.parse("D00S100200")
        assertNotNull(s1)
        assertEquals("D00S100200", s1!!.ascii)
        assertEquals(0, s1.deviceId)
        assertEquals(CommandEchoKind.SETPOINT, s1.kind)
        assertEquals(1, s1.step)
        assertEquals(200, s1.rawValue)

        val s2 = CommandEchoParser.parse("D00S200350")
        assertNotNull(s2)
        assertEquals("D00S200350", s2!!.ascii)
        assertEquals(CommandEchoKind.SETPOINT, s2.kind)
        assertEquals(2, s2.step)
        assertEquals(350, s2.rawValue)
    }

    @Test
    fun parsesZeroAndWeightRequestEchoes() {
        val kz = CommandEchoParser.parse("D00KZ")
        assertNotNull(kz)
        assertEquals("D00KZ", kz!!.ascii)
        assertEquals(CommandEchoKind.ZERO, kz.kind)
        assertEquals(0, kz.deviceId)

        val kw = CommandEchoParser.parse("D11KW")
        assertNotNull(kw)
        assertEquals(CommandEchoKind.WEIGHT_REQUEST, kw!!.kind)
        assertEquals(11, kw.deviceId)
    }

    @Test
    fun normalizesWhitespaceCrLfAndCase() {
        // 앞뒤 공백 + CR LF + 소문자
        val a = CommandEchoParser.parse("  d00s100200 \r\n")
        assertNotNull(a)
        assertEquals("D00S100200", a!!.ascii)
        assertEquals(CommandEchoKind.SETPOINT, a.kind)
        assertEquals(1, a.step)
        assertEquals(200, a.rawValue)

        // 영점 소문자 + CR LF
        val b = CommandEchoParser.parse("d00kz\r\n")
        assertNotNull(b)
        assertEquals("D00KZ", b!!.ascii)
        assertEquals(CommandEchoKind.ZERO, b.kind)

        // 명령 중간에 낀 공백·탭
        val c = CommandEchoParser.parse(" D00\tS2 00350 ")
        assertNotNull(c)
        assertEquals("D00S200350", c!!.ascii)
        assertEquals(2, c.step)
        assertEquals(350, c.rawValue)

        assertEquals("D00S100200", CommandEchoParser.normalize(" d00s100200\r\n"))
    }

    @Test
    fun rejectsMalformedEchoes() {
        // 접점 번호 1~6 밖
        assertNull(CommandEchoParser.parse("D00S701500"))
        assertNull(CommandEchoParser.parse("D00S001500"))
        // 자릿수·문자 오류
        assertNull(CommandEchoParser.parse("D00S10020"))
        assertNull(CommandEchoParser.parse("D00S1002001"))
        assertNull(CommandEchoParser.parse("D00S1ABCDE"))
        assertNull(CommandEchoParser.parse("X00S100200"))
        assertNull(CommandEchoParser.parse("D0AS100200"))
        assertNull(CommandEchoParser.parse("D00KX"))
        assertNull(CommandEchoParser.parse("D0KZ"))
        assertNull(CommandEchoParser.parse("D000KZ"))
        assertNull(CommandEchoParser.parse(""))
        // 숫자 3자리 device id 는 메아리가 아니다
        assertNull(CommandEchoParser.parse("D000S100200"))
    }

    @Test
    fun parseBytesAcceptsPrintableAsciiEchoAndRejectsBinary() {
        val echo = CommandEchoParser.parseBytes(" D00S100200 ".toByteArray(Charsets.US_ASCII))
        assertNotNull(echo)
        assertEquals("D00S100200", echo!!.ascii)
        // 0x80 이상의 바이트가 낀 조각은 메아리로 보지 않는다
        assertNull(CommandEchoParser.parseBytes(byteArrayOf('D'.code.toByte(), 0x80.toByte(), 'K'.code.toByte(), 'Z'.code.toByte())))
        assertNull(CommandEchoParser.parseBytes(ByteArray(0)))
    }

    // ------------------------------------------------------------------
    // CommandAckTracker — 보낸 명령과 정확히 같은 메아리만 확인
    // ------------------------------------------------------------------
    @Test
    fun matchesSp1EchoOnlyForSameCommand() {
        val t = CommandAckTracker()
        val p = t.register("D00S100200", "SP1 200", nowMs = 1_000L)
        assertNotNull(p)
        // 다른 값(S1 201)은 불일치
        assertNull(t.match(CommandEchoParser.parse("D00S100201")!!, 1_100L))
        // 다른 접점(S2 200)도 불일치
        assertNull(t.match(CommandEchoParser.parse("D00S200200")!!, 1_200L))
        // 다른 Device ID(D01S100200)도 불일치
        assertNull(t.match(CommandEchoParser.parse("D01S100200")!!, 1_300L))
        // 영점(D00KZ)도 불일치
        assertNull(t.match(CommandEchoParser.parse("D00KZ")!!, 1_400L))
        assertEquals(1, t.pendingCount())

        // 정확히 같은 명령(정규화 포함)만 확인된다
        val matched = t.match(CommandEchoParser.parse(" d00s100200 \r\n")!!, 1_500L)
        assertNotNull(matched)
        assertEquals(p!!.id, matched!!.id)
        assertEquals("SP1 200", matched.label)
        assertEquals(CommandEchoKind.SETPOINT, matched.kind)
        assertEquals(1, matched.step)
        assertEquals(200, matched.rawValue)
        // 한 번 확인된 대기 항목은 사라진다 (중복 확인 없음)
        assertEquals(0, t.pendingCount())
        assertNull(t.match(CommandEchoParser.parse("D00S100200")!!, 1_600L))
    }

    @Test
    fun matchesSp2AndZeroEchoes() {
        val t = CommandAckTracker()
        val p2 = t.register("D00S200350", "SP2 350", nowMs = 0L)
        assertNotNull(p2)
        val m2 = t.match(CommandEchoParser.parse("D00S200350")!!, 200L)
        assertNotNull(m2)
        assertEquals(2, m2!!.step)
        assertEquals(350, m2.rawValue)

        val pz = t.register("D00KZ", "영점", nowMs = 1_000L)
        assertNotNull(pz)
        assertNull(t.match(CommandEchoParser.parse("D00S100200")!!, 1_100L))
        val mz = t.match(CommandEchoParser.parse("d00kz")!!, 1_200L)
        assertNotNull(mz)
        assertEquals(CommandEchoKind.ZERO, mz!!.kind)
        assertEquals("영점", mz.label)
    }

    @Test
    fun doesNotTrackWeightRequestOrInvalidCommands() {
        val t = CommandAckTracker()
        assertNull(t.register("D00KW", "중량", nowMs = 0L))
        assertNull(t.register("not a command", "", nowMs = 0L))
        assertEquals(0, t.pendingCount())
        // 중량 요청 메아리는 대기 항목과 맞지 않는다
        t.register("D00KZ", "영점", nowMs = 0L)
        assertNull(t.match(CommandEchoParser.parse("D00KW")!!, 100L))
        assertEquals(1, t.pendingCount())
    }

    @Test
    fun repeatedSameCommandMatchesLatestFirst() {
        val t = CommandAckTracker()
        val first = t.register("D00S100200", "SP1 200 #1", nowMs = 0L)!!
        val second = t.register("D00S100200", "SP1 200 #2", nowMs = 100L)!!
        val m1 = t.match(CommandEchoParser.parse("D00S100200")!!, 200L)
        assertEquals(second.id, m1!!.id)
        val m2 = t.match(CommandEchoParser.parse("D00S100200")!!, 900L)
        assertEquals(first.id, m2!!.id)
        assertEquals(0, t.pendingCount())
    }

    @Test
    fun expiresAfterTimeoutAndRejectsLateEcho() {
        val t = CommandAckTracker()
        val p = t.register("D00S100200", "SP1 200", nowMs = 0L)!!
        assertEquals(CommandAckTracker.DEFAULT_TIMEOUT_MS, p.timeoutMs)
        // 1.799초까지는 아직 대기 중
        assertTrue(t.expire(1_799L).isEmpty())
        assertEquals(1, t.pendingCount())
        // 정확히 1.8초에 만료 — 그 뒤 들어온 메아리는 맞지 않는다
        val expired = t.expire(1_800L)
        assertEquals(1, expired.size)
        assertEquals(p.id, expired[0].id)
        assertNull(t.match(CommandEchoParser.parse("D00S100200")!!, 1_900L))
        assertEquals(0, t.pendingCount())
    }

    @Test
    fun matchDropsExpiredPendingAndTimeoutIsHonored() {
        val t = CommandAckTracker()
        val p = t.register("D00KZ", "영점", nowMs = 1_000L, timeoutMs = 1_800L)!!
        // 만료 시각이 지난 뒤의 match 는 null 을 돌려주고 대기 항목도 정리한다
        assertNull(t.match(CommandEchoParser.parse("D00KZ")!!, 2_800L))
        assertEquals(0, t.pendingCount())
        // cancel 로도 시간 초과 대기 항목을 꺼낼 수 있다
        val q = t.register("D00KZ", "영점2", nowMs = 3_000L)!!
        val cancelled = t.cancel(q.id)
        assertNotNull(cancelled)
        assertEquals("영점2", cancelled!!.label)
        assertNull(t.cancel(q.id))
        assertEquals(0, t.pendingCount())
        assertEquals(p.ascii, q.ascii)
    }

    // ------------------------------------------------------------------
    // Ci200FrameBuffer — 메아리를 콜백으로 넘기고 프레임 오류로 세지 않는다
    // ------------------------------------------------------------------
    @Test
    fun frameBufferDeliversCommandEchoesToCallback() {
        val echoes = ArrayList<CommandEcho>()
        val buf = Ci200FrameBuffer(onCommandEcho = { e -> echoes.add(e) })
        val raw = Ci200Protocol.encodeFrame(java.math.BigDecimal("12.50"), status = "ST", mode = "GS", deviceId = 0, unit = "kg")
        val stream = Ci200Protocol.encodeSetpointCommand(0, 1, 200) +
            Ci200Protocol.encodeSetpointCommand(0, 2, 350) +
            Ci200Protocol.encodeZeroCommand(0) +
            Ci200Protocol.encodeWeightRequestCommand(0) +
            raw
        val frames = buf.feedParsed(stream)
        assertEquals(1, frames.size)
        assertEquals(0, buf.errorCount)
        assertEquals(4, echoes.size)
        assertEquals("D00S100200", echoes[0].ascii)
        assertEquals(CommandEchoKind.SETPOINT, echoes[0].kind)
        assertEquals(1, echoes[0].step)
        assertEquals(200, echoes[0].rawValue)
        assertEquals("D00S200350", echoes[1].ascii)
        assertEquals(2, echoes[1].step)
        assertEquals(350, echoes[1].rawValue)
        assertEquals("D00KZ", echoes[2].ascii)
        assertEquals(CommandEchoKind.ZERO, echoes[2].kind)
        assertEquals("D00KW", echoes[3].ascii)
        assertEquals(CommandEchoKind.WEIGHT_REQUEST, echoes[3].kind)
    }

    @Test
    fun frameBufferDeliversEchoesSplitAcrossChunksOnce() {
        val echoes = ArrayList<CommandEcho>()
        val buf = Ci200FrameBuffer(onCommandEcho = { e -> echoes.add(e) })
        val stream = " d00s100200 \r\nD00KZ\r\n".toByteArray(Charsets.US_ASCII)
        for (b in stream) buf.feedParsed(byteArrayOf(b))
        assertEquals(0, buf.errorCount)
        assertEquals(2, echoes.size)
        assertEquals("D00S100200", echoes[0].ascii)
        assertEquals("D00KZ", echoes[1].ascii)
    }
}
