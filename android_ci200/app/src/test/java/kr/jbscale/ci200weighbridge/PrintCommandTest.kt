package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.2.0 프린터 키 — D{dd}KB(Print key) · D{dd}KC(Total print key) 명령 인코딩 · 메아리 해석 ·
 * ACK 추적(영점·중량요청·접점과 섞이지 않음) · 프레임 버퍼 테스트.
 *
 * CAS CI-600A 매뉴얼 Appendix 2 (Command Mode 2, Menu-2207 = 6):
 *   D{ID}KB  Print key        → "Return the received"
 *   D{ID}KC  Total print key  → "Return the received"
 */
class PrintCommandTest {

    private fun ascii(bytes: ByteArray): String = String(bytes, Charsets.US_ASCII)

    // ------------------------------------------------------------------
    // 인코딩 — 6바이트 ASCII + CR LF
    // ------------------------------------------------------------------
    @Test
    fun encodesPrintKeyCommandAsSevenAsciiBytesWithCrlf() {
        val cmd = Ci200Protocol.encodePrintCommand(0)
        // "D00KB"(5 ASCII) + CR + LF = 7바이트 — 영점 "D00KZ\r\n" 과 같은 길이
        assertEquals(7, cmd.size)
        assertArrayEquals("D00KB\r\n".toByteArray(Charsets.US_ASCII), cmd)
        // 44 30 30 4B 42 0D 0A
        assertEquals("44 30 30 4B 42 0D 0A", cmd.joinToString(" ") { String.format("%02X", it.toInt() and 0xFF) })
        assertEquals("D00KB", Ci200Protocol.printCommandAscii(0))
        assertEquals("D00KB\r\n", ascii(cmd))
    }

    @Test
    fun encodesPrintKeyForDeviceId11AndStringIds() {
        assertEquals("D11KB\r\n", ascii(Ci200Protocol.encodePrintCommand(11)))
        assertEquals("D11KB", Ci200Protocol.printCommandAscii(11))
        // 문자열 Device ID 도 영점 명령과 같은 규칙(00~99 정규화)으로 받는다
        assertEquals("D07KB\r\n", ascii(Ci200Protocol.encodePrintCommand("7")))
        assertEquals("D07KB\r\n", ascii(Ci200Protocol.encodePrintCommand(" 07 ")))
        assertEquals("D00KB\r\n", ascii(Ci200Protocol.encodePrintCommand("")))
        assertEquals("D00KB\r\n", ascii(Ci200Protocol.encodePrintCommand(null as String?)))
        assertEquals("D99KB\r\n", ascii(Ci200Protocol.encodePrintCommand("150")))
    }

    @Test
    fun clampsOutOfRangeDeviceIdLikeZeroCommand() {
        assertEquals("D99KB\r\n", ascii(Ci200Protocol.encodePrintCommand(150)))
        assertEquals("D00KB\r\n", ascii(Ci200Protocol.encodePrintCommand(-3)))
        assertEquals("D99KB\r\n", ascii(Ci200Protocol.encodePrintCommand(99)))
        // 영점 명령과 같은 클램프 규칙
        assertEquals("D99KZ\r\n", ascii(Ci200Protocol.encodeZeroCommand(150)))
        assertEquals("D00KZ\r\n", ascii(Ci200Protocol.encodeZeroCommand(-3)))
    }

    @Test
    fun encodesTotalPrintKeyCommand() {
        assertEquals("D00KC\r\n", ascii(Ci200Protocol.encodeTotalPrintCommand(0)))
        assertEquals("D11KC\r\n", ascii(Ci200Protocol.encodeTotalPrintCommand(11)))
        assertEquals("D99KC\r\n", ascii(Ci200Protocol.encodeTotalPrintCommand(120)))
        assertEquals("D00KC", Ci200Protocol.totalPrintCommandAscii(0))
        assertEquals(7, Ci200Protocol.encodeTotalPrintCommand(0).size)
        assertArrayEquals("D00KC\r\n".toByteArray(Charsets.US_ASCII), Ci200Protocol.encodeTotalPrintCommand(0))
    }

    // ------------------------------------------------------------------
    // 메아리 해석
    // ------------------------------------------------------------------
    @Test
    fun parserRecognizesPrintAndTotalPrintEchoes() {
        val kb = CommandEchoParser.parse("D00KB")
        assertNotNull(kb)
        assertEquals("D00KB", kb!!.ascii)
        assertEquals(0, kb.deviceId)
        assertEquals(CommandEchoKind.PRINT, kb.kind)
        assertNull(kb.step)
        assertNull(kb.rawValue)

        val kc = CommandEchoParser.parse("D11KC")
        assertNotNull(kc)
        assertEquals("D11KC", kc!!.ascii)
        assertEquals(11, kc.deviceId)
        assertEquals(CommandEchoKind.TOTAL_PRINT, kc.kind)

        // 소문자·공백·CR LF 정규화도 영점·접점과 같다
        val lower = CommandEchoParser.parse(" d00kb \r\n")
        assertNotNull(lower)
        assertEquals("D00KB", lower!!.ascii)
        assertEquals(CommandEchoKind.PRINT, lower.kind)
    }

    @Test
    fun parserRejectsMalformedPrintEchoes() {
        assertNull(CommandEchoParser.parse("D00KA"))
        assertNull(CommandEchoParser.parse("D00K"))
        assertNull(CommandEchoParser.parse("D00KBB"))
        assertNull(CommandEchoParser.parse("D0KB"))
        assertNull(CommandEchoParser.parse("D000KB"))
        assertNull(CommandEchoParser.parse("X00KB"))
        assertNull(CommandEchoParser.parse("D0AKB"))
        assertNull(CommandEchoParser.parse("KB"))
        assertNull(CommandEchoParser.parse(""))
    }

    @Test
    fun parseBytesAcceptsPrintEchoAndRejectsBinary() {
        val e = CommandEchoParser.parseBytes("D00KB ".toByteArray(Charsets.US_ASCII))
        assertNotNull(e)
        assertEquals(CommandEchoKind.PRINT, e!!.kind)
        assertNull(
            CommandEchoParser.parseBytes(
                byteArrayOf('D'.code.toByte(), '0'.code.toByte(), '0'.code.toByte(), 'K'.code.toByte(), 0x80.toByte())
            )
        )
    }

    // ------------------------------------------------------------------
    // ACK 추적 — D00KB 는 D00KZ · D00KW · D00S1 · D00KC 와 섞이지 않는다
    // ------------------------------------------------------------------
    @Test
    fun trackerMatchesPrintAckOnlyForSameCommandAndId() {
        val t = CommandAckTracker()
        val p = t.register("D00KB", "인쇄 명령", nowMs = 1_000L)
        assertNotNull(p)
        assertEquals(CommandEchoKind.PRINT, p!!.kind)
        assertEquals(CommandAckTracker.DEFAULT_TIMEOUT_MS, p.timeoutMs)

        // 다른 명령·다른 Device ID 메아리는 맞지 않는다
        assertNull(t.match(CommandEchoParser.parse("D00KZ")!!, 1_100L))
        assertNull(t.match(CommandEchoParser.parse("D00KW")!!, 1_200L))
        assertNull(t.match(CommandEchoParser.parse("D00S100200")!!, 1_300L))
        assertNull(t.match(CommandEchoParser.parse("D00KC")!!, 1_400L))
        assertNull(t.match(CommandEchoParser.parse("D01KB")!!, 1_500L))
        assertEquals(1, t.pendingCount())

        // 정규화된 같은 명령만 확인된다
        val m = t.match(CommandEchoParser.parse(" d00kb \r\n")!!, 1_600L)
        assertNotNull(m)
        assertEquals(p.id, m!!.id)
        assertEquals(CommandEchoKind.PRINT, m.kind)
        assertEquals("인쇄 명령", m.label)
        assertEquals(0, t.pendingCount())
        // 한 번 확인된 항목은 사라진다 (중복 확인 없음)
        assertNull(t.match(CommandEchoParser.parse("D00KB")!!, 1_700L))
    }

    @Test
    fun printAndZeroPendingOnSameIdDoNotCollide() {
        val t = CommandAckTracker()
        val z = t.register("D00KZ", "영점", nowMs = 0L)!!
        val p = t.register("D00KB", "인쇄 명령", nowMs = 100L)!!
        // 프린터 메아리는 프린터 항목만 맞춘다
        val m = t.match(CommandEchoParser.parse("D00KB")!!, 300L)
        assertNotNull(m)
        assertEquals(p.id, m!!.id)
        assertEquals(1, t.pendingCount())
        // 영점 항목은 그대로 남아 영점 메아리를 기다린다
        val mz = t.match(CommandEchoParser.parse("D00KZ")!!, 500L)
        assertNotNull(mz)
        assertEquals(z.id, mz!!.id)
        assertEquals(0, t.pendingCount())
    }

    @Test
    fun totalPrintKeyIsTrackedToo() {
        val t = CommandAckTracker()
        val p = t.register("D11KC", "합계 인쇄", nowMs = 0L)!!
        assertEquals(CommandEchoKind.TOTAL_PRINT, p.kind)
        assertNull(t.match(CommandEchoParser.parse("D11KB")!!, 100L))
        val m = t.match(CommandEchoParser.parse("D11KC")!!, 200L)
        assertNotNull(m)
        assertEquals(p.id, m!!.id)
        assertEquals(CommandEchoKind.TOTAL_PRINT, m.kind)
        assertEquals(0, t.pendingCount())
    }

    @Test
    fun printAckTimesOutAfter1800ms() {
        val t = CommandAckTracker()
        val p = t.register("D00KB", "인쇄 명령", nowMs = 0L)!!
        assertTrue(t.expire(1_799L).isEmpty())
        assertEquals(1, t.pendingCount())
        val expired = t.expire(1_800L)
        assertEquals(1, expired.size)
        assertEquals(p.id, expired[0].id)
        assertNull(t.match(CommandEchoParser.parse("D00KB")!!, 1_900L))
        assertEquals(0, t.pendingCount())
    }

    @Test
    fun repeatedPrintPressesMatchLatestFirst() {
        val t = CommandAckTracker()
        val first = t.register("D00KB", "인쇄 명령 #1", nowMs = 0L)!!
        val second = t.register("D00KB", "인쇄 명령 #2", nowMs = 100L)!!
        val m1 = t.match(CommandEchoParser.parse("D00KB")!!, 200L)
        assertEquals(second.id, m1!!.id)
        val m2 = t.match(CommandEchoParser.parse("D00KB")!!, 300L)
        assertEquals(first.id, m2!!.id)
        assertEquals(0, t.pendingCount())
    }

    // ------------------------------------------------------------------
    // 프레임 버퍼 — 메아리를 오류로 세지 않고 콜백으로 넘긴다
    // ------------------------------------------------------------------
    @Test
    fun frameBufferDeliversPrintEchoWithoutError() {
        val echoes = ArrayList<CommandEcho>()
        val buf = Ci200FrameBuffer(onCommandEcho = { e -> echoes.add(e) })
        val frame = Ci200Protocol.encodeFrame(
            java.math.BigDecimal("346"), status = "ST", mode = "GS", deviceId = 0, unit = "kg"
        )
        val stream = Ci200Protocol.encodePrintCommand(0) + frame + Ci200Protocol.encodeTotalPrintCommand(0)
        val frames = buf.feedParsed(stream)
        assertEquals(1, frames.size)
        assertEquals(0, buf.errorCount)
        assertEquals(2, echoes.size)
        assertEquals("D00KB", echoes[0].ascii)
        assertEquals(CommandEchoKind.PRINT, echoes[0].kind)
        assertEquals("D00KC", echoes[1].ascii)
        assertEquals(CommandEchoKind.TOTAL_PRINT, echoes[1].kind)
    }

    @Test
    fun frameBufferDeliversPrintEchoSplitAcrossChunksOnce() {
        val echoes = ArrayList<CommandEcho>()
        val buf = Ci200FrameBuffer(onCommandEcho = { e -> echoes.add(e) })
        val stream = "D00KB\r\n".toByteArray(Charsets.US_ASCII)
        for (b in stream) buf.feedParsed(byteArrayOf(b))
        assertEquals(0, buf.errorCount)
        assertEquals(1, echoes.size)
        assertEquals("D00KB", echoes[0].ascii)
        assertEquals(CommandEchoKind.PRINT, echoes[0].kind)
    }
}
