package kr.jbscale.ci200weighbridge

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 폰의 현재 Wi-Fi IPv4 주소를 읽는 헬퍼.
 * NetEye S4101WD 의 `Client Mode Target(Server) IP` 칸에 입력할 주소를 설정 화면에 보여준다.
 *
 * - NetworkInterface 만 사용하므로 추가 권한이 필요 없다(INTERNET / ACCESS_NETWORK_STATE 유지).
 * - 오프라인이거나 인터페이스를 읽지 못해도 예외 없이 null 을 돌려준다.
 */
object NetworkUtils {

    /** (인터페이스 이름, IPv4 주소) 목록. 실패하면 빈 목록. */
    fun listIpv4(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return out
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement() ?: continue
                try {
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name ?: ""
                    val addrs = ni.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val host = addr.hostAddress ?: continue
                            // 링크로컬(169.254.x.x)은 Wi-Fi LAN 주소가 아니므로 제외
                            if (host.startsWith("169.254.")) continue
                            if (out.none { it.second == host }) out.add(Pair(name, host))
                        }
                    }
                } catch (e: Exception) {
                    // 이 인터페이스는 건너뛴다
                }
            }
        } catch (e: Exception) {
            // 오프라인 등 — 빈 목록
        }
        return out
    }

    /**
     * 목록에서 Wi-Fi 로 보이는 인터페이스(wlan0 등)의 IPv4 를 우선 선택한다.
     * Wi-Fi 가 없으면(모바일 데이터 등) 남은 것 중 사설 IP 를 우선 돌려준다.
     */
    fun chooseBestIpv4(entries: List<Pair<String, String>>): String? {
        if (entries.isEmpty()) return null
        val wifi = entries.filter { isWifiLikeName(it.first) }
        val candidates = if (wifi.isNotEmpty()) wifi else entries
        candidates.firstOrNull { isPrivate(it.second) }?.let { return it.second }
        return candidates.firstOrNull()?.second
    }

    /** 폰의 현재 Wi-Fi IPv4 주소 (없으면 null). */
    fun currentWifiIpv4(): String? = chooseBestIpv4(listIpv4())

    /** Wi-Fi 인터페이스 이름 (예: wlan0). 없으면 null. */
    fun wifiInterfaceName(): String? {
        return listIpv4().firstOrNull { isWifiLikeName(it.first) }?.first
    }

    private fun isWifiLikeName(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("wlan") || n.startsWith("swlan") || n.startsWith("wifi") ||
            n.contains("wlan") || n.startsWith("softap")
    }

    fun isPrivate(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        if (a == 10) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b in 16..31) return true
        return false
    }
}
