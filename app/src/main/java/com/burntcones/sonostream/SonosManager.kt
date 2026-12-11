package com.burntcones.sonostream

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import javax.xml.parsers.DocumentBuilderFactory

data class SonosSpeaker(
    val name: String,
    val model: String,
    val ip: String,
    val port: Int,
    val controlUrl: String,
    val renderingUrl: String,
    val location: String,
    val uuid: String = "",
    val isCoordinator: Boolean = true,
    val groupMembers: List<String> = emptyList(),
    val groupId: String = "",
    val groupMemberUuids: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("model", model)
        put("ip", ip)
        put("port", port)
        put("control_url", controlUrl)
        put("rendering_url", renderingUrl)
        put("location", location)
        put("uuid", uuid)
        put("is_coordinator", isCoordinator)
        put("group_members", org.json.JSONArray(groupMembers))
        put("group_id", groupId)
    }
}

object SonosManager {

    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"

    var speakers: MutableMap<String, SonosSpeaker> = mutableMapOf()
        private set

    /**
     * WiFi Network object, used to route outbound Sonos traffic over WiFi when
     * cellular is default. Used per-socket (not via bindProcessToNetwork) so a
     * zombie process binding from a previous app lifecycle can't strand us on a
     * dead network — see CLAUDE.md Bug 2.
     */
    @Volatile private var wifiNet: android.net.Network? = null

    /**
     * Open an HttpURLConnection that routes over the WiFi network when available.
     * Falls back to the default network if wifiNet is null.
     */
    private fun openWifiConnection(url: URL): HttpURLConnection {
        val net = wifiNet
        return (if (net != null) net.openConnection(url) else url.openConnection()) as HttpURLConnection
    }

    /**
     * Reset SonosManager state. Called by StreamerService on service create
     * so a new app lifecycle never inherits stale speakers or a stale network
     * reference from a process that the OS kept alive in the background.
     */
    fun clearState() {
        speakers = mutableMapOf()
        wifiNet = null
        lastDiagnostics = "State cleared"
    }

    private const val TAG = "SonosManager"

    /** Diagnostic info from the last discovery attempt */
    var lastDiagnostics: String = "No scan attempted yet"
        private set

    /** Ring buffer of recent SOAP call logs (visible via /api/debug) */
    private val soapLogs = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private const val MAX_SOAP_LOGS = 200

    /** The tablet's WiFi address at the time discovery last ran. Compared against
     *  the live address so a network change can be detected — see
     *  [Diagnostics.shouldRediscover]. Null until the first discovery. */
    @Volatile var lastDiscoveryIp: String? = null
        private set

    // ── Persisted satellite knowledge ────────────────────────────────────
    // Which UUIDs are bonded satellites (stereo-pair second unit, surrounds,
    // subs). Learned from successful ZGT parses and persisted so it survives
    // discoveries where the satellite is the ONLY unit SSDP hears back from —
    // in that case ZGT (answered by the satellite itself) reveals no topology
    // and, without memory, the app adopts the satellite → UPnP 1023 on every
    // play (BC Paragon, 2026-08-03). See ZoneGroups.effectiveSatellites.
    @Volatile private var knownSatellites: Set<String> = emptySet()
    @Volatile private var satellitesLoaded = false
    private var appContext: Context? = null
    private const val TOPO_PREFS = "sonos_topology"
    private const val KEY_SATELLITES = "known_satellites"

    private fun loadKnownSatellites(context: Context?) {
        if (context != null) appContext = context.applicationContext
        if (satellitesLoaded) return
        val ctx = appContext ?: return
        try {
            val raw = ctx.getSharedPreferences(TOPO_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SATELLITES, null)
            if (raw != null) {
                val arr = org.json.JSONArray(raw)
                knownSatellites = (0 until arr.length()).map { arr.getString(it) }.toSet()
            }
            satellitesLoaded = true
        } catch (_: Exception) { /* best-effort — worst case we re-learn from ZGT */ }
    }

    /** Replace (not union) on fresh knowledge, so a re-bonded pair with swapped
     *  roles heals on the next good parse instead of both units being excluded. */
    private fun saveKnownSatellites(fresh: Set<String>) {
        if (fresh.isEmpty() || fresh == knownSatellites) return
        knownSatellites = fresh
        val ctx = appContext ?: return
        try {
            ctx.getSharedPreferences(TOPO_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_SATELLITES, org.json.JSONArray(fresh.toList()).toString()).apply()
            logSoap("Topology: persisted satellite UUIDs ${fresh.map { it.removePrefix("RINCON_").take(12) }}")
        } catch (_: Exception) { /* best-effort */ }
    }

    /** Last observed CurrentTransportState per speaker. Used to log only
     *  state CHANGES from the 2-second polling loop, not every poll. */
    private val lastTransportState = ConcurrentHashMap<String, String>()

    /** Last observed volume per speaker. Same rationale as lastTransportState:
     *  the UI polls GetVolume every 2s, and logging every hit floods the 200-
     *  entry ring buffer so the actual failure events (Play/Pause/SetURI/state
     *  changes) get evicted within ~6 min. v2.3.12: log GetVolume only on
     *  change — this is what made the IOI silent-stop dumps un-diagnosable. */
    private val lastVolume = ConcurrentHashMap<String, Int>()

    /** Last successful SOAP call per speaker (keyed by UUID, which is stable
     *  across name/IP changes). Used by speakerCtx() to annotate failure logs
     *  with "how long since this speaker last responded successfully" so we
     *  can tell a brief blip from a speaker that's been unreachable for
     *  minutes. v2.3.11 diagnostic. */
    private val lastSoapSuccessMs = ConcurrentHashMap<String, Long>()

    /** Compact failure context for a SOAP log entry: cached IP, short UUID,
     *  and seconds since last successful SOAP. v2.3.11 diagnostic.
     *
     *  When the next debug dump comes in, this is what disambiguates:
     *  - IP cached as X but discovery returns Y for the same UUID → stale IP cache (H3)
     *  - Same UUID has been failing for hundreds of seconds → not a transient blip
     *  - UUID differs from a previous-known coordinator UUID → group coordinator shift (H2)
     */
    /** Milliseconds since this speaker last answered any SOAP call, or null if
     *  it never has. Fed to [Diagnostics.speakerUnreachableTooLong] so the
     *  monitor can detect a speaker whose cached IP has gone stale. */
    fun lastOkAgeMs(uuid: String): Long? =
        lastSoapSuccessMs[uuid]?.let { System.currentTimeMillis() - it }

    private fun speakerCtx(sp: SonosSpeaker): String {
        val last = lastSoapSuccessMs[sp.uuid]
        val sinceSec = if (last != null) (System.currentTimeMillis() - last) / 1000 else -1L
        val uuidShort = sp.uuid.removePrefix("uuid:").removePrefix("RINCON_").take(12)
        return "ip=${sp.ip} u=$uuidShort lastOk=${sinceSec}s"
    }

    // Collapse a repeating identical failure into one entry + a count. When BC
    // Paragon lost its network, 200/200 buffer slots filled with the same
    // "GetTransportInfo FAILED" line within minutes, evicting the discovery,
    // ResolveGroups and App START entries needed to diagnose it. Same class of
    // problem as the v2.3.12 GetVolume spam.
    private var lastRepeatKey: String = ""
    private var lastRepeatCount: Int = 0

    private fun logSoap(msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        // key on the message shape, ignoring the volatile tail (ports, timings)
        val key = msg.substringBefore(" body=").substringBefore(", data=").take(90)
        synchronized(soapLogs) {
            if (key == lastRepeatKey && soapLogs.isNotEmpty()) {
                lastRepeatCount++
                // rewrite the existing entry rather than appending a new one
                soapLogs.pollLast()
                soapLogs.addLast("[$ts] $msg  (×$lastRepeatCount consecutive)")
            } else {
                lastRepeatKey = key
                lastRepeatCount = 1
                soapLogs.addLast("[$ts] $msg")
            }
            while (soapLogs.size > MAX_SOAP_LOGS) soapLogs.pollFirst()
        }
        Log.d(TAG, msg)
    }

    fun getSoapLogs(): List<String> = soapLogs.toList()

    /**
     * Find the WiFi Network and IPv4 address. Does NOT require WiFi to be
     * the "active" (default) network — scans ALL networks for TRANSPORT_WIFI.
     * This is critical for cafe/IoT WiFi networks that have no internet,
     * where Android makes cellular the default network.
     */
    data class WifiInfo(val address: InetAddress, val network: android.net.Network?)

    private fun getWifiInfo(context: Context): WifiInfo? {
        val diag = StringBuilder()

        // Approach 1: ConnectivityManager — scan ALL networks, not just active
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    val lp = cm.getLinkProperties(network)
                    lp?.linkAddresses?.forEach { la ->
                        val addr = la.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            diag.append("WiFi found via ConnectivityManager: ${addr.hostAddress}\n")
                            Log.d(TAG, "WiFi via CM (allNetworks): ${addr.hostAddress}")
                            lastDiagnostics = diag.toString()
                            return WifiInfo(addr, network)
                        }
                    }
                }
            }
            diag.append("ConnectivityManager: no WiFi network with IPv4 found\n")
        } catch (e: Exception) {
            diag.append("ConnectivityManager failed: ${e.message}\n")
            Log.w(TAG, "ConnectivityManager lookup failed: ${e.message}")
        }

        // Approach 2: WifiManager (works even when WiFi isn't default)
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ip = wifi.connectionInfo.ipAddress
            if (ip != 0) {
                val ipBytes = byteArrayOf(
                    (ip and 0xff).toByte(),
                    (ip shr 8 and 0xff).toByte(),
                    (ip shr 16 and 0xff).toByte(),
                    (ip shr 24 and 0xff).toByte()
                )
                val addr = InetAddress.getByAddress(ipBytes)
                diag.append("WiFi found via WifiManager: ${addr.hostAddress}\n")
                Log.d(TAG, "WiFi via WifiManager: ${addr.hostAddress}")
                lastDiagnostics = diag.toString()
                return WifiInfo(addr, null)
            } else {
                diag.append("WifiManager: ipAddress is 0 (not connected?)\n")
            }
        } catch (e: Exception) {
            diag.append("WifiManager failed: ${e.message}\n")
            Log.w(TAG, "WifiManager lookup failed: ${e.message}")
        }

        // Approach 3: Enumerate all NetworkInterfaces, find private IPv4
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        diag.append("WiFi found via NetworkInterface(${iface.name}): ${addr.hostAddress}\n")
                        Log.d(TAG, "WiFi via NetworkInterface(${iface.name}): ${addr.hostAddress}")
                        lastDiagnostics = diag.toString()
                        return WifiInfo(addr, null)
                    }
                }
            }
            diag.append("NetworkInterface: no private IPv4 found on any interface\n")
        } catch (e: Exception) {
            diag.append("NetworkInterface enumeration failed: ${e.message}\n")
        }

        diag.append("FAILED: Could not determine WiFi address by any method\n")
        lastDiagnostics = diag.toString()
        Log.e(TAG, "Could not determine WiFi address:\n$diag")
        return null
    }

    fun discover(context: Context? = null, timeoutMs: Int = 4000): Map<String, SonosSpeaker> {
        // The monitor can now trigger re-discovery (network change / no usable
        // speakers) alongside UI-driven /api/discover — don't let two SSDP
        // scans interleave; the loser just uses the winner's result.
        if (!discoverInFlight.compareAndSet(false, true)) return speakers
        try {
            return discoverLocked(context, timeoutMs)
        } finally {
            discoverInFlight.set(false)
        }
    }

    private val discoverInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun discoverLocked(context: Context?, timeoutMs: Int): Map<String, SonosSpeaker> {
        val found = mutableMapOf<String, SonosSpeaker>()
        val diag = StringBuilder()

        val wifiInfo = if (context != null) getWifiInfo(context) else null
        diag.append(lastDiagnostics)
        loadKnownSatellites(context)

        if (wifiInfo == null) {
            diag.append("ABORT: No WiFi address detected\n")
            lastDiagnostics = diag.toString()
            speakers = mutableMapOf()
            return emptyMap()
        }

        val localAddr = wifiInfo.address
        val wifiNetwork = wifiInfo.network
        wifiNet = wifiNetwork  // Store for per-socket binding in SOAP / fetchDeviceInfo
        // Remember which network this discovery ran on. If the tablet later moves
        // to a different WiFi, every cached speaker IP is unreachable and the
        // audio URLs we hand Sonos point at an address we no longer own — the
        // monitor watches for this and re-discovers (BC Paragon, 10.4 h outage).
        val prevDiscoveryIp = lastDiscoveryIp
        lastDiscoveryIp = localAddr.hostAddress
        diag.append("Using WiFi IP: ${localAddr.hostAddress}\n")

        // NOTE: We intentionally do NOT call cm.bindProcessToNetwork() here.
        // A process-level binding survives beyond the app's visible lifecycle
        // (when the OS keeps the process alive after onTaskRemoved) and can
        // strand a reopened app on a dead Network object — the "needs device
        // restart or clear data" symptom from CLAUDE.md Bug 2. Instead we bind
        // individual sockets via wifiNetwork.bindSocket / openWifiConnection.

        // ── SSDP Discovery ──
        val msg = "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $SSDP_ADDR:$SSDP_PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 3\r\n" +
            "ST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n" +
            "\r\n"

        try {
            // Use MulticastSocket with an explicit network interface so
            // outbound M-SEARCH packets actually leave via the WiFi interface.
            // A plain DatagramSocket bound to localAddr is unreliable on Android
            // for multicast sending on multi-homed hosts.
            val iface: NetworkInterface? = try {
                NetworkInterface.getByInetAddress(localAddr)
            } catch (_: Exception) { null }

            val sock = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(localAddr, 0))
                if (iface != null) {
                    try { networkInterface = iface } catch (_: Exception) {}
                }
                timeToLive = 4
                soTimeout = timeoutMs
            }
            // As a belt-and-suspenders measure, also bind the underlying socket
            // to the WiFi network when the Network object is available.
            if (wifiNetwork != null) {
                try { wifiNetwork.bindSocket(sock) } catch (_: Exception) {}
            }

            diag.append("SSDP MulticastSocket bound to ${sock.localAddress?.hostAddress}:${sock.localPort} iface=${iface?.name}\n")
            Log.d(TAG, "SSDP bound to ${sock.localAddress?.hostAddress}:${sock.localPort} iface=${iface?.name}")

            val group = InetAddress.getByName(SSDP_ADDR)
            val sendData = msg.toByteArray()
            val packet = DatagramPacket(sendData, sendData.size, group, SSDP_PORT)

            for (i in 1..3) {
                try { sock.send(packet) } catch (e: Exception) {
                    diag.append("SSDP send #$i failed: ${e.message}\n")
                }
                if (i < 3) Thread.sleep(200)
            }
            diag.append("Sent 3 M-SEARCH packets\n")
            Log.d(TAG, "Sent 3 M-SEARCH packets")

            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            var responseCount = 0

            while (System.currentTimeMillis() < deadline) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    responseCount++
                    val response = String(pkt.data, 0, pkt.length)
                    Log.d(TAG, "SSDP response #$responseCount from ${pkt.address?.hostAddress}")

                    val locMatch = Pattern.compile("LOCATION:\\s*(.*?)\\r?\\n", Pattern.CASE_INSENSITIVE).matcher(response)
                    if (locMatch.find()) {
                        val location = locMatch.group(1)!!.trim()
                        if (location !in found.values.map { it.location }) {
                            fetchDeviceInfo(location)?.let {
                                Log.d(TAG, "SSDP found: ${it.name} @ ${it.ip}")
                                // Key by UUID, NOT name: bonded speakers (stereo
                                // pair / surrounds) all report the SAME ZoneName,
                                // so name-keying let a satellite overwrite its
                                // primary — after which resolveGroups couldn't
                                // find the coordinator and we targeted the
                                // satellite, which rejects playback (UPnP 1023).
                                found[it.uuid] = it
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    break
                }
            }
            sock.close()
            diag.append("SSDP: $responseCount responses, ${found.size} speakers\n")
        } catch (e: Exception) {
            diag.append("SSDP failed: ${e.message}\n")
            Log.e(TAG, "SSDP failed", e)
        }

        // ── Subnet scan fallback ──
        if (found.isEmpty()) {
            diag.append("SSDP found nothing — scanning subnet\n")
            Log.d(TAG, "Falling back to subnet scan")

            val ipParts = localAddr.hostAddress?.split(".") ?: emptyList()
            if (ipParts.size == 4) {
                val subnet = "${ipParts[0]}.${ipParts[1]}.${ipParts[2]}"
                diag.append("Scanning $subnet.1-254 on port 1400\n")

                val subnetFound = ConcurrentHashMap<String, SonosSpeaker>()
                val openPorts = ConcurrentHashMap<String, Boolean>()
                val executor = Executors.newFixedThreadPool(30)

                for (i in 1..254) {
                    executor.submit {
                        val ip = "$subnet.$i"
                        try {
                            val socket = Socket()
                            if (wifiNetwork != null) {
                                wifiNetwork.bindSocket(socket)
                            }
                            socket.connect(InetSocketAddress(ip, 1400), 400)
                            socket.close()
                            openPorts[ip] = true
                            Log.d(TAG, "Port 1400 open: $ip")
                            val speaker = fetchDeviceInfo("http://$ip:1400/xml/device_description.xml")
                            if (speaker != null) {
                                Log.d(TAG, "Subnet found: ${speaker.name} @ $ip")
                                subnetFound[speaker.name] = speaker
                            }
                        } catch (_: Exception) {}
                    }
                }

                executor.shutdown()
                executor.awaitTermination(10, TimeUnit.SECONDS)
                found.putAll(subnetFound)
                diag.append("Subnet scan: ${openPorts.size} hosts with port 1400 open, ${subnetFound.size} Sonos speakers\n")
            } else {
                diag.append("Could not parse subnet from IP: ${localAddr.hostAddress}\n")
            }
        }

        diag.append("Total found: ${found.size} speaker(s)\n")
        lastDiagnostics = diag.toString()
        Log.d(TAG, "Discovery complete:\n$diag")

        // A scan that heard nothing on the same network is a blip (speaker
        // briefly unresponsive), not proof it's gone — keep what we had rather
        // than leave staff with no speaker (Sunset Way, 2026-10-12).
        if (Diagnostics.keepPreviousSpeakers(found.size, prevDiscoveryIp, localAddr.hostAddress, speakers.isNotEmpty())) {
            logSoap("Discovery: found nothing on unchanged network ${localAddr.hostAddress} — keeping ${speakers.keys}")
            return speakers
        }

        // Resolve groups
        lastFound = found.toMap()
        val grouped = resolveGroups(found)
        speakers = grouped
        return grouped
    }

    /** Every unit the last discovery found, with its own room name — group
     *  members included, which `speakers` hides behind their coordinator.
     *  Lets [regroup] re-read the topology without a 4 s SSDP scan. */
    @Volatile private var lastFound: Map<String, SonosSpeaker> = emptyMap()

    /** Re-read the group topology for the speakers already found. */
    private fun regroup() {
        if (lastFound.isEmpty() || !discoverInFlight.compareAndSet(false, true)) return
        try {
            val grouped = resolveGroups(lastFound)
            if (grouped.isNotEmpty()) speakers = grouped
        } finally {
            discoverInFlight.set(false)
        }
    }

    /** The units in [sp]'s group (itself included), for per-speaker commands. */
    fun groupUnits(sp: SonosSpeaker): List<SonosSpeaker> =
        sp.groupMemberUuids.mapNotNull { u -> lastFound.values.firstOrNull { it.uuid == u } }
            .filter { it.uuid !in knownSatellites }
            .ifEmpty { listOf(sp) }

    /**
     * Join [selected] into one Sonos group so they play in sync, and return the
     * coordinator's (renamed) entry to play through. See [SpeakerGroups].
     */
    fun groupTogether(selected: List<SonosSpeaker>): SonosSpeaker? {
        val coord = SpeakerGroups.pickCoordinator(selected) ?: return null
        val joiners = SpeakerGroups.toJoin(selected, coord)
        if (joiners.isEmpty()) return coord
        val joined = joiners.filter { joinUnit(it, coord) }
        // Sonos updates its topology a moment after the join; wait for it so
        // the UI and the queue pick up the group's new name ("IOI + IOI 2").
        var entry: SonosSpeaker? = null
        for (attempt in 1..4) {
            regroup()
            entry = speakers.values.firstOrNull { it.uuid == coord.uuid }
            if (SpeakerGroups.isFormed(entry, joined)) break
            Thread.sleep(500)
        }
        logSoap("Group: ${entry?.name ?: coord.name} members=${entry?.groupMembers} (${joined.size}/${joiners.size} joined)")
        return entry ?: coord
    }

    /** Make [member] follow [coord] (SoCo's `join()`). */
    fun joinUnit(member: SonosSpeaker, coord: SonosSpeaker): Boolean {
        val uri = SpeakerGroups.joinUri(coord)
        logSoap("Group: joining ${member.name} to ${coord.name} ($uri)")
        val (status, data) = soap(member, member.controlUrl, AVT, "SetAVTransportURI",
            "<InstanceID>0</InstanceID><CurrentURI>$uri</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")
        logSoap("Group: join ${member.name} result: status=$status" + if (status != 200) " body=${data.take(400)} [${speakerCtx(member)}]" else "")
        return status == 200
    }

    /** Quick, silent check that [sp] answers on its Sonos port — so the
     *  monitor doesn't log a failed join every minute while it's unplugged. */
    fun isReachable(sp: SonosSpeaker): Boolean = try {
        Socket().use { s ->
            try { wifiNet?.bindSocket(s) } catch (_: Exception) { /* stale handle: default route */ }
            s.connect(InetSocketAddress(sp.ip, sp.port), 800)
            true
        }
    } catch (_: Exception) { false }

    /** UUIDs currently in [coord]'s group, read from the topology; null when
     *  the query fails or [coord] isn't leading a group. Read-only: it does not
     *  touch `speakers`, so names the UI is polling stay put. */
    fun currentGroupMembers(coord: SonosSpeaker): Set<String>? {
        val (status, data) = soap(coord, "/ZoneGroupTopology/Control",
            "urn:schemas-upnp-org:service:ZoneGroupTopology:1", "GetZoneGroupState", "")
        if (status != 200) return null
        val m = Pattern.compile("<ZoneGroupState>(.*?)</ZoneGroupState>", Pattern.DOTALL).matcher(data)
        if (!m.find()) return null
        return ZoneGroups.membersOf(unescapeXml(m.group(1)!!), coord.uuid)
    }

    private fun resolveGroups(discovered: Map<String, SonosSpeaker>): MutableMap<String, SonosSpeaker> {
        if (discovered.isEmpty()) return mutableMapOf()

        // Query ZoneGroupTopology — prefer a unit we don't already know to be a
        // satellite: a satellite answers ZGT but may reveal no topology, which
        // is how the only-satellite discovery trap forms.
        val anySpeaker = discovered.values.firstOrNull { it.uuid !in knownSatellites }
            ?: discovered.values.first()
        val zgtUrl = "/ZoneGroupTopology/Control"
        logSoap("ResolveGroups: querying ZGT via ${anySpeaker.name} ${speakerCtx(anySpeaker)} (${discovered.size} discovered)")
        val (status, data) = soap(anySpeaker, zgtUrl,
            "urn:schemas-upnp-org:service:ZoneGroupTopology:1",
            "GetZoneGroupState", "")

        if (status != 200 || data.isEmpty()) {
            // Fallback: return all speakers as individual coordinators
            logSoap("ResolveGroups: ZGT query failed status=$status — falling back to individuals: ${discovered.values.joinToString { "${it.name}(${it.uuid.removePrefix("RINCON_").take(12)})" }}")
            // MUST be name-keyed — `discovered` is UUID-keyed and the whole app
            // looks up speakers[roomName]. Persisted satellite knowledge still
            // applies: without ZGT this discovery can't tell who's bonded.
            return SpeakerKeying.nameKeyed(discovered, knownSatellites)
        }

        // Parse group state XML embedded in SOAP response
        val result = mutableMapOf<String, SonosSpeaker>()
        var satelliteUuids: Set<String> = emptySet()
        try {
            // Extract ZoneGroupState content (it's XML-escaped inside SOAP)
            val stateMatch = Pattern.compile("<ZoneGroupState>(.*?)</ZoneGroupState>", Pattern.DOTALL).matcher(data)
            if (!stateMatch.find()) {
                logSoap("ResolveGroups: no ZoneGroupState in response — falling back to individuals")
                return SpeakerKeying.nameKeyed(discovered, knownSatellites)
            }
            val stateXml = unescapeXml(stateMatch.group(1)!!)
            // Bonded satellites reject transport commands (UPnP 1023) and share
            // their primary's room name — never expose them as playable. Fresh
            // ZGT knowledge wins and is persisted; when this parse reveals
            // nothing (e.g. ZGT answered by the satellite itself), fall back to
            // what previous discoveries learned.
            val freshSatellites = ZoneGroups.satelliteUuids(stateXml)
            saveKnownSatellites(freshSatellites)
            satelliteUuids = ZoneGroups.effectiveSatellites(freshSatellites, knownSatellites)

            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(stateXml.byteInputStream())
            val groups = doc.getElementsByTagName("ZoneGroup")

            for (g in 0 until groups.length) {
                val group = groups.item(g)
                val coordinatorUuid = group.attributes?.getNamedItem("Coordinator")?.nodeValue ?: continue
                val groupId = group.attributes?.getNamedItem("ID")?.nodeValue ?: ""

                val members = group.childNodes
                val memberNames = mutableListOf<String>()
                val memberUuids = mutableListOf<String>()
                var coordinatorSpeaker: SonosSpeaker? = null

                for (m in 0 until members.length) {
                    val member = members.item(m)
                    if (member.nodeName != "ZoneGroupMember") continue
                    val memberUuid = member.attributes?.getNamedItem("UUID")?.nodeValue ?: continue
                    val memberName = member.attributes?.getNamedItem("ZoneName")?.nodeValue ?: continue

                    // Find matching discovered speaker
                    val matchedSpeaker = discovered.values.find { it.uuid == memberUuid }

                    if (memberUuid == coordinatorUuid && matchedSpeaker != null) {
                        coordinatorSpeaker = matchedSpeaker
                    }
                    memberNames.add(memberName)
                    memberUuids.add(memberUuid)
                }

                if (coordinatorSpeaker != null) {
                    // Build display name: "Living Room" or "Living Room + Kitchen"
                    val otherMembers = memberNames.filter { it != coordinatorSpeaker.name }
                    val displayName = if (otherMembers.isNotEmpty()) {
                        "${coordinatorSpeaker.name} + ${otherMembers.joinToString(", ")}"
                    } else {
                        coordinatorSpeaker.name
                    }

                    result[displayName] = coordinatorSpeaker.copy(
                        name = displayName,
                        isCoordinator = true,
                        groupMembers = memberNames,
                        groupId = groupId,
                        groupMemberUuids = memberUuids
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            logSoap("ResolveGroups: parse failed (${e.message}) — falling back to individuals")
            // The exception may have fired before satelliteUuids was assigned —
            // effectiveSatellites falls back to persisted knowledge either way.
            return SpeakerKeying.nameKeyed(discovered, ZoneGroups.effectiveSatellites(satelliteUuids, knownSatellites))
        }

        // Add any discovered speakers not represented in any group — but NEVER a
        // bonded satellite: it mirrors its primary and refuses playback, so
        // adding it here is what broke BC Paragon (two Era 100s as a stereo pair).
        discovered.values.forEach { sp ->
            if (sp.uuid in satelliteUuids) {
                logSoap("ResolveGroups: skipping bonded satellite ${sp.name} (${sp.uuid.removePrefix("RINCON_").take(12)}) — not a playable target")
                return@forEach
            }
            val alreadyRepresented = result.values.any { it.uuid == sp.uuid || it.groupMembers.contains(sp.name) }
            if (!alreadyRepresented) result[sp.name] = sp
        }

        // Log final group resolution: for each result, who's the coordinator
        // (UUID), what's the group ID, and what's the member list. v2.3.11
        // diagnostic so we can detect coordinator-role shifts at outlets like
        // IOI where 2 grouped speakers may swap coordinator between sessions.
        result.values.forEach { sp ->
            val coordU = sp.uuid.removePrefix("RINCON_").take(12)
            logSoap("ResolveGroups: ${sp.name} coord=$coordU ip=${sp.ip} group=${sp.groupId.take(20)} members=${sp.groupMembers}")
        }

        return if (result.isNotEmpty()) result else SpeakerKeying.nameKeyed(discovered, satelliteUuids)
    }

    private fun fetchDeviceInfo(location: String): SonosSpeaker? {
        return try {
            val url = URL(location)
            val conn = openWifiConnection(url)
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            val xml = conn.inputStream.bufferedReader().readText()
            conn.disconnect()

            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(xml.byteInputStream())

            // Get name, model, UUID from the root device (first <device>)
            val devices = doc.getElementsByTagName("device")
            if (devices.length == 0) return null
            val rootDevice = devices.item(0)

            var friendlyName = ""
            var roomName = ""
            var model = ""
            var uuid = ""

            for (i in 0 until rootDevice.childNodes.length) {
                val child = rootDevice.childNodes.item(i)
                when (child.nodeName) {
                    "friendlyName" -> friendlyName = child.textContent ?: ""
                    "roomName" -> roomName = child.textContent ?: ""
                    "modelName" -> model = child.textContent ?: ""
                    "UDN" -> uuid = (child.textContent ?: "").removePrefix("uuid:")
                }
            }
            // Prefer roomName (user-set name like "Living Room") over
            // friendlyName (which contains IP + model + RINCON UUID)
            val name = roomName.ifEmpty { friendlyName }

            // Search ALL <service> elements across ALL nested devices for
            // AVTransport and RenderingControl. Sonos puts these in a
            // sub-device (MediaRenderer) under deviceList, not the root device.
            var controlUrl = ""
            var renderingUrl = "/MediaRenderer/RenderingControl/Control"

            val services = doc.getElementsByTagName("service")
            for (i in 0 until services.length) {
                val svc = services.item(i)
                var svcType = ""
                var svcCtrl = ""
                for (j in 0 until svc.childNodes.length) {
                    val s = svc.childNodes.item(j)
                    when (s.nodeName) {
                        "serviceType" -> svcType = s.textContent ?: ""
                        "controlURL" -> svcCtrl = s.textContent ?: ""
                    }
                }
                if (svcType == AVT) controlUrl = svcCtrl
                if (svcType == RC) renderingUrl = svcCtrl
            }

            Log.d(TAG, "Parsed device: name=$name model=$model uuid=${uuid.take(12)} controlUrl=$controlUrl")

            if (controlUrl.isEmpty()) {
                Log.w(TAG, "No AVTransport service found in device XML at $location")
                return null
            }

            SonosSpeaker(
                name = name,
                model = model,
                ip = url.host,
                port = url.port.let { if (it == -1) 80 else it },
                controlUrl = controlUrl,
                renderingUrl = renderingUrl,
                location = location,
                uuid = uuid
            )
        } catch (e: Exception) {
            Log.e(TAG, "fetchDeviceInfo failed for $location: ${e.message}")
            null
        }
    }

    // ── UPnP SOAP ───────────────────────────────────────────────────────

    private fun soap(speaker: SonosSpeaker, serviceUrl: String, serviceType: String, action: String, argsXml: String = "", timeoutMs: Int = 5000): Pair<Int, String> {
        val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body><u:$action xmlns:u="$serviceType">$argsXml</u:$action></s:Body>
</s:Envelope>"""

        val url = URL("http://${speaker.ip}:${speaker.port}$serviceUrl")

        // First attempt: use the cached wifiNet binding (if any).
        var result = attemptSoap(url, body, serviceType, action, timeoutMs, wifiNet)

        // If the cached Network handle has gone stale (WiFi switched or the
        // handle was revoked by Android), per-socket bind fails with EPERM.
        // Clear the bad handle and retry once using the default route — this
        // keeps SOAP working until the next discovery() populates a fresh
        // wifiNet. Without this, every subsequent SOAP call fails forever.
        val msg = result.second
        if (result.first == 500 && (msg.contains("EPERM") || msg.contains("Binding socket to network"))) {
            logSoap("WARN: stale wifiNet binding (${msg.take(100)}); clearing and retrying without bind [${speakerCtx(speaker)}]")
            wifiNet = null
            result = attemptSoap(url, body, serviceType, action, timeoutMs, null)
        }
        if (result.first == 200 && speaker.uuid.isNotEmpty()) {
            lastSoapSuccessMs[speaker.uuid] = System.currentTimeMillis()
        }
        return result
    }

    /** Single SOAP attempt, optionally bound to a specific Network. */
    private fun attemptSoap(
        url: URL, body: String, serviceType: String, action: String,
        timeoutMs: Int, net: android.net.Network?
    ): Pair<Int, String> {
        return try {
            val conn = (if (net != null) net.openConnection(url) else url.openConnection()) as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Content-Type", """text/xml; charset="utf-8"""")
            conn.setRequestProperty("SOAPACTION", """"$serviceType#$action"""")
            conn.doOutput = true
            conn.outputStream.write(body.toByteArray())

            val status = conn.responseCode
            val data = try {
                conn.inputStream.bufferedReader().readText()
            } catch (_: Exception) {
                conn.errorStream?.bufferedReader()?.readText() ?: ""
            }
            conn.disconnect()
            status to data
        } catch (e: Exception) {
            500 to e.message.orEmpty()
        }
    }

    fun playUri(speaker: SonosSpeaker, uri: String, title: String): Boolean {
        val escUri = escapeXml(uri)
        val escTitle = escapeXml(title)
        val metadata = "&lt;DIDL-Lite xmlns:dc=&quot;http://purl.org/dc/elements/1.1/&quot; xmlns:upnp=&quot;urn:schemas-upnp-org:metadata-1-0/upnp/&quot; xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot;&gt;&lt;item id=&quot;1&quot; parentID=&quot;0&quot; restricted=&quot;1&quot;&gt;&lt;dc:title&gt;$escTitle&lt;/dc:title&gt;&lt;upnp:class&gt;object.item.audioItem.musicTrack&lt;/upnp:class&gt;&lt;res&gt;$escUri&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"

        val args = "<InstanceID>0</InstanceID><CurrentURI>$escUri</CurrentURI><CurrentURIMetaData>$metadata</CurrentURIMetaData>"
        logSoap("SetAVTransportURI: ${speaker.name} title=\"$title\" uri=${uri.take(80)}")
        val (status, data) = soap(speaker, speaker.controlUrl, AVT, "SetAVTransportURI", args)
        logSoap("SetAVTransportURI result: status=$status" + if (status != 200) " body=${data.take(800)} [${speakerCtx(speaker)}]" else "")
        if (status == 200) {
            logSoap("Play: ${speaker.name}")
            val (playStatus, playData) = soap(speaker, speaker.controlUrl, AVT, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
            logSoap("Play result: status=$playStatus" + if (playStatus != 200) " body=${playData.take(800)} [${speakerCtx(speaker)}]" else "")
        }
        return status == 200
    }

    fun transportAction(speaker: SonosSpeaker, action: String): Boolean {
        var args = "<InstanceID>0</InstanceID>"
        if (action == "Play") args += "<Speed>1</Speed>"
        logSoap("$action: ${speaker.name}")
        val (status, data) = soap(speaker, speaker.controlUrl, AVT, action, args)
        logSoap("$action result: status=$status" + if (status != 200) " body=${data.take(800)} [${speakerCtx(speaker)}]" else "")
        return status == 200
    }

    fun setVolume(speaker: SonosSpeaker, volume: Int): Boolean {
        val vol = volume.coerceIn(0, 100)
        val args = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$vol</DesiredVolume>"
        logSoap("SetVolume: ${speaker.name} → $vol, url=http://${speaker.ip}:${speaker.port}${speaker.renderingUrl}")
        val (status, data) = soap(speaker, speaker.renderingUrl, RC, "SetVolume", args)
        logSoap("SetVolume result: status=$status" + if (status != 200) " body=${data.take(800)} [${speakerCtx(speaker)}]" else ", response=${data.take(300)}")
        return status == 200
    }

    fun getVolume(speaker: SonosSpeaker): Int {
        val args = "<InstanceID>0</InstanceID><Channel>Master</Channel>"
        val (status, data) = soap(speaker, speaker.renderingUrl, RC, "GetVolume", args, timeoutMs = 2000)
        if (status == 200) {
            val m = Pattern.compile("<CurrentVolume>(\\d+)</CurrentVolume>").matcher(data)
            if (m.find()) {
                val vol = m.group(1)!!.toInt()
                // Log only on change (see lastVolume rationale) so polling
                // doesn't evict the meaningful SOAP history.
                if (lastVolume[speaker.name] != vol) {
                    logSoap("GetVolume: ${speaker.name} = $vol")
                    lastVolume[speaker.name] = vol
                }
                return vol
            }
        }
        logSoap("GetVolume FAILED: ${speaker.name}, status=$status, data=${data.take(800)} [${speakerCtx(speaker)}]")
        return 50
    }

    fun getTransportInfo(speaker: SonosSpeaker): String {
        val (status, data) = soap(speaker, speaker.controlUrl, AVT, "GetTransportInfo", "<InstanceID>0</InstanceID>", timeoutMs = 2000)
        if (status == 200) {
            val m = Pattern.compile("<CurrentTransportState>(.*?)</CurrentTransportState>").matcher(data)
            if (m.find()) {
                val state = m.group(1)!!
                // Log only STATE CHANGES (the UI polls this every 2s; logging
                // every hit would drown out useful entries in the ring buffer).
                val prev = lastTransportState[speaker.name]
                if (prev != state) {
                    logSoap("TransportState: ${speaker.name} ${prev ?: "?"} -> $state")
                    lastTransportState[speaker.name] = state
                }
                return state
            }
        } else {
            logSoap("GetTransportInfo FAILED: ${speaker.name} status=$status body=${data.take(800)} [${speakerCtx(speaker)}]")
        }
        return "UNKNOWN"
    }

    fun getPositionInfo(speaker: SonosSpeaker): JSONObject {
        val (status, data) = soap(speaker, speaker.controlUrl, AVT, "GetPositionInfo", "<InstanceID>0</InstanceID>", timeoutMs = 2000)
        val info = JSONObject().apply {
            put("track", "")
            put("duration", "00:00:00")
            put("position", "00:00:00")
            put("uri", "")
        }
        if (status == 200) {
            for ((tag, key) in listOf("TrackDuration" to "duration", "RelTime" to "position", "TrackURI" to "uri")) {
                val m = Pattern.compile("<$tag>(.*?)</$tag>").matcher(data)
                if (m.find()) info.put(key, m.group(1))
            }
            val metaMatch = Pattern.compile("<TrackMetaData>(.*?)</TrackMetaData>", Pattern.DOTALL).matcher(data)
            if (metaMatch.find()) {
                val meta = unescapeXml(metaMatch.group(1)!!)
                // Artist/album/art matter for foreign sessions (Spotify Connect,
                // Sonos app) — Sonos reports full DIDL metadata for any source,
                // so the UI can show what's playing without touching the stream.
                for ((tag, key) in listOf("dc:title" to "track", "dc:creator" to "artist", "upnp:album" to "album", "upnp:albumArtURI" to "album_art")) {
                    val m = Pattern.compile("<$tag>(.*?)</$tag>", Pattern.DOTALL).matcher(meta)
                    if (m.find()) info.put(key, m.group(1)!!.trim())
                }
            }
        } else {
            logSoap("GetPositionInfo FAILED: ${speaker.name} status=$status body=${data.take(800)} [${speakerCtx(speaker)}]")
        }
        return info
    }

    /**
     * Set Sonos native EQ. Instant — no audio processing needed.
     * @param eqType "Bass", "Treble", "NightMode", "DialogLevel", "SubGain"
     * @param value Bass/Treble: -10 to 10, NightMode/DialogLevel: 0 or 1
     */
    fun setEQ(speaker: SonosSpeaker, eqType: String, value: Int): Boolean {
        val args = "<InstanceID>0</InstanceID><EQType>$eqType</EQType><DesiredValue>$value</DesiredValue>"
        logSoap("SetEQ: ${speaker.name} $eqType=$value")
        val (status, data) = soap(speaker, speaker.renderingUrl, RC, "SetEQ", args)
        logSoap("SetEQ result: status=$status" + if (status != 200) " body=${data.take(800)} [${speakerCtx(speaker)}]" else ", response=${data.take(200)}")
        return status == 200
    }

    fun getEQ(speaker: SonosSpeaker, eqType: String): Int {
        val args = "<InstanceID>0</InstanceID><EQType>$eqType</EQType>"
        val (status, data) = soap(speaker, speaker.renderingUrl, RC, "GetEQ", args, timeoutMs = 2000)
        if (status == 200) {
            val m = Pattern.compile("<CurrentValue>(-?\\d+)</CurrentValue>").matcher(data)
            if (m.find()) return m.group(1)!!.toInt()
        }
        logSoap("GetEQ FAILED: ${speaker.name} $eqType, status=$status body=${data.take(800)} [${speakerCtx(speaker)}]")
        return 0
    }

    fun seek(speaker: SonosSpeaker, position: String): Boolean {
        val args = "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$position</Target>"
        logSoap("Seek: ${speaker.name} to $position")
        val (status, data) = soap(speaker, speaker.controlUrl, AVT, "Seek", args)
        logSoap("Seek result: status=$status" + if (status != 200) " body=${data.take(800)} [${speakerCtx(speaker)}]" else "")
        return status == 200
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun unescapeXml(s: String): String = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
}
