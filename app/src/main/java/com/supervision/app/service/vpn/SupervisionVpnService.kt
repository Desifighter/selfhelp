package com.supervision.app.service.vpn

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.supervision.app.R
import com.supervision.app.SupervisionApp
import com.supervision.app.presentation.MainActivity
import com.supervision.app.data.repository.BlockedRequestRepository
import com.supervision.app.service.watchdog.WatchdogAlarmReceiver
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@AndroidEntryPoint
class SupervisionVpnService : VpnService() {

    @Inject
    lateinit var dnsInterceptor: DnsInterceptor

    @Inject
    lateinit var blockedRequestRepository: BlockedRequestRepository

    private var vpnInterface: ParcelFileDescriptor? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var isRunning = false
    private var isExplicitlyStopped = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private data class CachedDnsRecord(
        val payload: ByteArray,
        val isBlocked: Boolean,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val dnsMemoryCache = ConcurrentHashMap<String, CachedDnsRecord>()

    companion object {
        const val ACTION_START = "com.supervision.app.VPN_START"
        const val ACTION_STOP = "com.supervision.app.VPN_STOP"
        private const val VPN_MTU = 1500
        private const val VPN_ADDRESS = "10.0.0.2"
        private const val DNS_SERVER = "10.0.0.1"
        private const val NOTIFICATION_ID = 1
        private const val DNS_CACHE_TTL_MS = 600_000L // 10 minutes high-speed cache

        private val UPSTREAM_SERVERS = listOf(
            "1.1.1.3",         // Cloudflare Families (Malware & Adult Content Blocker)
            "1.0.0.3",         // Cloudflare Families Secondary
            "185.228.168.168", // CleanBrowsing Adult Filter
            "8.8.8.8"          // Google DNS fallback
        )
    }

    override fun onCreate() {
        super.onCreate()
        Timber.d("SupervisionVpnService created")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Timber.i("SupervisionVpnService onTaskRemoved — ensuring persistent background execution")
        scheduleResurrectionAlarm()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isExplicitlyStopped = true
                stopVpn()
                return START_NOT_STICKY
            }
            else -> {
                isExplicitlyStopped = false
                startVpn()
                WatchdogAlarmReceiver.scheduleNextWatchdog(applicationContext)
                return START_STICKY
            }
        }
    }

    private fun createVpnBuilder(): Builder {
        val builder = Builder()
            .setSession("Supervision")
            .addAddress(VPN_ADDRESS, 32)
            .addRoute(DNS_SERVER, 32)
            .addDnsServer(DNS_SERVER)
            .addAddress("fd00::2", 128)
            .addRoute("fd00::1", 128)
            .addDnsServer("fd00::1")
            // Also intercept direct queries to common public DNS resolvers
            .addRoute("8.8.8.8", 32)
            .addRoute("8.8.4.4", 32)
            .addRoute("1.1.1.1", 32)
            .addRoute("1.0.0.1", 32)
            .addRoute("9.9.9.9", 32)
            .addRoute("149.112.112.112", 32)
            .addRoute("208.67.222.222", 32)
            .addRoute("208.67.220.220", 32)
            .addRoute("94.140.14.14", 32)
            .addRoute("94.140.15.15", 32)
            // Intercept IPv6 public DNS / DoH endpoints so 5G IPv6 networks cannot bypass filtering
            .addRoute("2001:4860:4860::8888", 128)
            .addRoute("2001:4860:4860::8844", 128)
            .addRoute("2606:4700:4700::1111", 128)
            .addRoute("2606:4700:4700::1001", 128)
            .addRoute("2620:fe::fe", 128)
            .addRoute("2620:fe::9", 128)
            .setMtu(VPN_MTU)
            .setBlocking(true)

        // Essential work, notification, system and banking packages bypass VPN completely
        // Guarantees zero latency impact, zero notification delays (Teams, Outlook, FCM), and full 5G speed
        val excludedPackages = listOf(
            "com.microsoft.teams",
            "com.microsoft.office.outlook",
            "com.microsoft.windowsintune.companyportal",
            "com.microsoft.emmx",
            "com.microsoft.skydrive",
            "com.microsoft.office.officehubrow",
            "com.google.android.gms",             // FCM Push Notifications & Play Services
            "com.google.android.gsf",             // Google Services Framework
            "cris.org.in.prs.ima",                // IRCTC Rail Connect
            "org.cris.aikyam",                    // CRIS Aikyam
            "com.motorola.securevault",
            "com.android.phone",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.messaging",
            "com.google.android.apps.messaging",
            "com.android.emergency"
        )

        for (pkg in excludedPackages) {
            try {
                builder.addDisallowedApplication(pkg)
                Timber.d("Disallowed application from VPN: $pkg")
            } catch (_: Exception) {}
        }
        return builder
    }

    private fun startVpn() {
        if (isRunning) {
            Timber.w("VPN already running")
            return
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                createNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification())
        }

        try {
            val builder = createVpnBuilder()
            vpnInterface = builder.establish()

            if (vpnInterface == null) {
                Timber.e("Failed to establish VPN interface")
                stopSelf()
                return
            }

            isRunning = true
            Timber.i("VPN interface established (High-Performance DNS engine with IPv4/IPv6 support)")

            // Register network callback to dynamically track underlying network (WiFi <-> Cellular)
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (networkCallback == null && cm != null) {
                    val callback = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            Timber.d("Default network available: $network")
                            try {
                                setUnderlyingNetworks(arrayOf(network))
                            } catch (e: Exception) {
                                Timber.e(e, "Error updating underlying networks")
                            }
                        }

                        override fun onLost(network: Network) {
                            Timber.d("Default network lost: $network")
                            try {
                                setUnderlyingNetworks(null)
                            } catch (_: Exception) {}
                        }
                    }
                    networkCallback = callback
                    cm.registerDefaultNetworkCallback(callback)
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to register network callback")
            }

            serviceScope.launch {
                handleVpnTraffic()
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to start VPN")
            stopSelf()
        }
    }

    private fun reconnectVpnInterface() {
        try {
            vpnInterface?.close()
        } catch (_: Exception) {}
        vpnInterface = null

        try {
            val builder = createVpnBuilder()
            vpnInterface = builder.establish()
            if (vpnInterface != null) {
                Timber.i("VPN interface successfully re-established")
            } else {
                Timber.e("Failed to re-establish VPN interface")
            }
        } catch (e: Exception) {
            Timber.e(e, "Exception re-establishing VPN interface")
        }
    }

    private suspend fun handleVpnTraffic() {
        while (isRunning) {
            val vpnFd = vpnInterface
            if (vpnFd == null) {
                kotlinx.coroutines.delay(500)
                continue
            }

            var inputStream: FileInputStream? = null
            var outputStream: FileOutputStream? = null

            try {
                inputStream = FileInputStream(vpnFd.fileDescriptor)
                outputStream = FileOutputStream(vpnFd.fileDescriptor)
                val buffer = ByteArray(VPN_MTU)

                while (isRunning) {
                    val length = try {
                        inputStream.read(buffer)
                    } catch (e: Exception) {
                        Timber.w("VPN inputStream.read interrupted/closed: ${e.message}")
                        -1
                    }

                    if (length < 0) {
                        // EOF or interface closed — break inner loop to cleanly re-establish
                        Timber.w("VPN interface reached EOF or was closed (length=$length)")
                        break
                    }
                    if (length == 0) continue

                    val packet = buffer.copyOf(length)

                    if (isDnsPacket(packet)) {
                        serviceScope.launch(Dispatchers.IO) {
                            try {
                                val response = processDnsPacket(packet)
                                if (response != null) {
                                    synchronized(outputStream) {
                                        outputStream.write(response)
                                        outputStream.flush()
                                    }
                                }
                            } catch (e: Exception) {
                                Timber.e(e, "Error processing DNS packet")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    Timber.e(e, "VPN traffic handler error")
                }
            } finally {
                try { inputStream?.close() } catch (_: Exception) {}
                try { outputStream?.close() } catch (_: Exception) {}
            }

            // If we are still supposed to be running, re-establish the VPN interface
            if (isRunning && !isExplicitlyStopped) {
                Timber.i("Re-establishing VPN interface after disconnection...")
                kotlinx.coroutines.delay(1000)
                reconnectVpnInterface()
            }
        }
    }

    private fun isDnsPacket(packet: ByteArray): Boolean {
        if (packet.size < 28) return false
        val version = (packet[0].toInt() shr 4) and 0x0F
        if (version == 4) {
            val protocol = packet[9].toInt() and 0xFF
            if (protocol != 17) return false
            val headerLength = (packet[0].toInt() and 0x0F) * 4
            if (packet.size < headerLength + 8) return false
            val destPort = ((packet[headerLength + 2].toInt() and 0xFF) shl 8) or
                    (packet[headerLength + 3].toInt() and 0xFF)
            return destPort == 53
        } else if (version == 6) {
            if (packet.size < 48) return false
            val nextHeader = packet[6].toInt() and 0xFF
            if (nextHeader != 17) return false
            val destPort = ((packet[42].toInt() and 0xFF) shl 8) or
                    (packet[43].toInt() and 0xFF)
            return destPort == 53
        }
        return false
    }

    private suspend fun processDnsPacket(packet: ByteArray): ByteArray? {
        try {
            val version = (packet[0].toInt() shr 4) and 0x0F
            val ipHeaderLength = if (version == 6) 40 else (packet[0].toInt() and 0x0F) * 4
            val udpStart = ipHeaderLength
            val dnsPayload = packet.copyOfRange(udpStart + 8, packet.size)

            val parsed = extractDomainAndTypeFromDns(dnsPayload)
            val domainName = parsed?.first
            val qType = parsed?.second ?: 1

            if (domainName.isNullOrEmpty()) {
                return forwardDnsAndBuildResponse(packet, dnsPayload, null, qType)
            }

            // 1. High-speed In-Memory Cache (<0.1ms lookup)
            val safeSearchTarget = dnsInterceptor.getSafeSearchTarget(domainName)
            val cacheKey = if (safeSearchTarget != null) {
                "safesearch:$safeSearchTarget:$qType"
            } else {
                "$domainName:$qType"
            }
            val cached = dnsMemoryCache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.timestamp < DNS_CACHE_TTL_MS) {
                if (cached.isBlocked) {
                    return buildBlockedDnsResponse(packet, dnsPayload, qType)
                } else if (cached.payload.size > 12) {
                    val fastResponse = if (safeSearchTarget != null) {
                        rebuildResponseForOriginalQuestion(dnsPayload, cached.payload)
                    } else {
                        cached.payload.copyOf().also {
                            it[0] = dnsPayload[0]
                            it[1] = dnsPayload[1]
                        }
                    }
                    return buildIpUdpPacket(packet, fastResponse, swapAddresses = true)
                }
            }

            // 2. Check local rules & blocklists
            val result = dnsInterceptor.shouldBlock(domainName)
            if (result.blocked) {
                Timber.i("Blocking DNS for: $domainName (reason: ${result.reason})")
                pruneDnsCacheIfNeeded()
                dnsMemoryCache[cacheKey] = CachedDnsRecord(byteArrayOf(), isBlocked = true)
                return buildBlockedDnsResponse(packet, dnsPayload, qType)
            }

            // 3. Enforce SafeSearch DNS CNAME/VIP redirection for supported search engines (Brave, Google, Bing, DDG)
            if (safeSearchTarget != null) {
                val safeResponse = resolveSafeSearchResponse(packet, dnsPayload, domainName, safeSearchTarget, qType)
                if (safeResponse != null) {
                    return safeResponse
                }
            }

            // 4. Forward to fast adult-filtering upstream resolvers (Cloudflare Families 1.1.1.3)
            return forwardDnsAndBuildResponse(packet, dnsPayload, domainName, qType)
        } catch (e: Exception) {
            Timber.e(e, "Error processing DNS packet")
            return null
        }
    }

    private fun pruneDnsCacheIfNeeded() {
        if (dnsMemoryCache.size <= 1500) return
        val cutoff = System.currentTimeMillis() - DNS_CACHE_TTL_MS
        val iterator = dnsMemoryCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.timestamp < cutoff) {
                iterator.remove()
            }
        }
        if (dnsMemoryCache.size > 1500) {
            dnsMemoryCache.clear()
        }
    }

    private fun extractDomainAndTypeFromDns(dnsPayload: ByteArray): Pair<String, Int>? {
        try {
            if (dnsPayload.size < 12) return null

            var offset = 12
            val parts = mutableListOf<String>()

            while (offset < dnsPayload.size) {
                val labelLength = dnsPayload[offset].toInt() and 0xFF
                if (labelLength == 0) {
                    offset++
                    break
                }
                if (offset + 1 + labelLength > dnsPayload.size) return null

                parts.add(String(dnsPayload, offset + 1, labelLength))
                offset += 1 + labelLength
            }

            val domain = if (parts.isNotEmpty()) parts.joinToString(".").lowercase() else return null
            val qType = if (offset + 2 <= dnsPayload.size) {
                ((dnsPayload[offset].toInt() and 0xFF) shl 8) or (dnsPayload[offset + 1].toInt() and 0xFF)
            } else 1

            return Pair(domain, qType)
        } catch (e: Exception) {
            return null
        }
    }

    private fun buildBlockedDnsResponse(originalPacket: ByteArray, dnsPayload: ByteArray, qType: Int = 1): ByteArray {
        val isAaaa = qType == 28
        val rdataLen = if (isAaaa) 16 else 4
        val zeroIp = ByteArray(rdataLen)
        val payload = buildSyntheticDnsResponsePayload(dnsPayload, qType, listOf(zeroIp))
        return buildIpUdpPacket(originalPacket, payload, swapAddresses = true)
    }

    private fun resolveSafeSearchResponse(
        originalPacket: ByteArray,
        originalDnsPayload: ByteArray,
        originalDomain: String,
        safeSearchTarget: String,
        qType: Int
    ): ByteArray? {
        val cacheKey = "safesearch:$safeSearchTarget:$qType"
        // For HTTPS/SVCB (65) or other non-A/AAAA records, return NODATA so the browser uses our SafeSearch A/AAAA IPs
        if (qType != 1 && qType != 28) {
            val noDataPayload = buildSyntheticDnsResponsePayload(originalDnsPayload, qType, emptyList())
            dnsMemoryCache[cacheKey] = CachedDnsRecord(noDataPayload, isBlocked = false)
            return buildIpUdpPacket(originalPacket, noDataPayload, swapAddresses = true)
        }

        val queryPayload = buildDnsQueryForHost(safeSearchTarget, qType)
        for (serverIp in UPSTREAM_SERVERS) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                protect(socket)
                socket.soTimeout = 1500

                val upstreamDns = InetAddress.getByName(serverIp)
                val request = DatagramPacket(queryPayload, queryPayload.size, upstreamDns, 53)
                socket.send(request)

                val responseBuffer = ByteArray(4096)
                val response = DatagramPacket(responseBuffer, responseBuffer.size)
                socket.receive(response)

                val ips = extractRecordBytesFromDnsResponse(responseBuffer, response.length, qType)
                val syntheticPayload = buildSyntheticDnsResponsePayload(originalDnsPayload, qType, ips)
                Timber.i("SafeSearch enforced: $originalDomain -> $safeSearchTarget (qType=$qType, records=${ips.size})")
                dnsMemoryCache[cacheKey] = CachedDnsRecord(syntheticPayload, isBlocked = false)
                return buildIpUdpPacket(originalPacket, syntheticPayload, swapAddresses = true)
            } catch (_: Exception) {
                // Try next upstream resolver
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun findQuestionEndOffset(dnsPayload: ByteArray): Int {
        if (dnsPayload.size < 12) return dnsPayload.size
        var offset = 12
        while (offset < dnsPayload.size) {
            val len = dnsPayload[offset].toInt() and 0xFF
            if (len == 0) {
                offset++
                break
            }
            if ((len and 0xC0) == 0xC0) {
                offset += 2
                break
            }
            offset += 1 + len
        }
        return (offset + 4).coerceAtMost(dnsPayload.size)
    }

    private fun buildSyntheticDnsResponsePayload(
        originalDnsPayload: ByteArray,
        qType: Int,
        answers: List<ByteArray>
    ): ByteArray {
        val questionEnd = findQuestionEndOffset(originalDnsPayload)
        val rdataLen = if (qType == 28) 16 else 4
        val perAnswerLen = 12 + rdataLen
        val responsePayload = ByteArray(questionEnd + answers.size * perAnswerLen)
        System.arraycopy(originalDnsPayload, 0, responsePayload, 0, questionEnd)

        responsePayload[2] = (0x81).toByte() // QR=1, RD=1
        responsePayload[3] = (0x80).toByte() // RA=1, RCODE=0
        responsePayload[4] = 0x00
        responsePayload[5] = 0x01 // QDCOUNT = 1
        responsePayload[6] = ((answers.size shr 8) and 0xFF).toByte()
        responsePayload[7] = (answers.size and 0xFF).toByte()
        responsePayload[8] = 0x00
        responsePayload[9] = 0x00 // NSCOUNT = 0
        responsePayload[10] = 0x00
        responsePayload[11] = 0x00 // ARCOUNT = 0

        var answerOffset = questionEnd
        for (ipBytes in answers) {
            if (ipBytes.size != rdataLen) continue
            responsePayload[answerOffset++] = 0xC0.toByte()
            responsePayload[answerOffset++] = 0x0C.toByte()
            responsePayload[answerOffset++] = 0x00
            responsePayload[answerOffset++] = (if (qType == 28) 0x1C else 0x01).toByte()
            responsePayload[answerOffset++] = 0x00
            responsePayload[answerOffset++] = 0x01
            responsePayload[answerOffset++] = 0x00
            responsePayload[answerOffset++] = 0x00
            responsePayload[answerOffset++] = 0x01
            responsePayload[answerOffset++] = 0x2C.toByte() // TTL 300s
            responsePayload[answerOffset++] = 0x00
            responsePayload[answerOffset++] = rdataLen.toByte()
            System.arraycopy(ipBytes, 0, responsePayload, answerOffset, rdataLen)
            answerOffset += rdataLen
        }

        return responsePayload.copyOf(answerOffset)
    }

    private fun rebuildResponseForOriginalQuestion(
        originalDnsPayload: ByteArray,
        cachedTemplatePayload: ByteArray
    ): ByteArray {
        val origQuestionEnd = findQuestionEndOffset(originalDnsPayload)
        val cachedQuestionEnd = findQuestionEndOffset(cachedTemplatePayload)
        val answerBytesLen = (cachedTemplatePayload.size - cachedQuestionEnd).coerceAtLeast(0)
        val result = ByteArray(origQuestionEnd + answerBytesLen)
        System.arraycopy(originalDnsPayload, 0, result, 0, origQuestionEnd)
        System.arraycopy(cachedTemplatePayload, 2, result, 2, 10)
        if (answerBytesLen > 0) {
            System.arraycopy(cachedTemplatePayload, cachedQuestionEnd, result, origQuestionEnd, answerBytesLen)
        }
        return result
    }

    private fun buildDnsQueryForHost(host: String, qType: Int): ByteArray {
        val parts = host.split('.').filter { it.isNotEmpty() }
        var totalLen = 12 + 1 + 4
        for (part in parts) {
            totalLen += 1 + part.length
        }
        val query = ByteArray(totalLen)
        query[0] = 0x2A
        query[1] = 0x1B
        query[2] = 0x01
        query[3] = 0x00
        query[4] = 0x00
        query[5] = 0x01

        var offset = 12
        for (part in parts) {
            val bytes = part.toByteArray(Charsets.US_ASCII)
            query[offset++] = bytes.size.toByte()
            System.arraycopy(bytes, 0, query, offset, bytes.size)
            offset += bytes.size
        }
        query[offset++] = 0x00
        query[offset++] = ((qType shr 8) and 0xFF).toByte()
        query[offset++] = (qType and 0xFF).toByte()
        query[offset++] = 0x00
        query[offset] = 0x01
        return query
    }

    private fun extractRecordBytesFromDnsResponse(response: ByteArray, length: Int, targetType: Int): List<ByteArray> {
        val records = mutableListOf<ByteArray>()
        try {
            if (length < 12) return records
            val qdCount = ((response[4].toInt() and 0xFF) shl 8) or (response[5].toInt() and 0xFF)
            val anCount = ((response[6].toInt() and 0xFF) shl 8) or (response[7].toInt() and 0xFF)
            if (anCount == 0) return records

            var offset = 12
            for (q in 0 until qdCount) {
                while (offset < length) {
                    val len = response[offset].toInt() and 0xFF
                    if (len == 0) {
                        offset += 5
                        break
                    }
                    if ((len and 0xC0) == 0xC0) {
                        offset += 6
                        break
                    }
                    offset += 1 + len
                }
            }

            val expectedRdLength = if (targetType == 28) 16 else 4
            for (i in 0 until anCount) {
                if (offset >= length) break
                if ((response[offset].toInt() and 0xC0) == 0xC0) {
                    offset += 2
                } else {
                    while (offset < length && response[offset].toInt() != 0) {
                        offset += 1 + (response[offset].toInt() and 0xFF)
                    }
                    offset++
                }
                if (offset + 10 > length) break
                val type = ((response[offset].toInt() and 0xFF) shl 8) or (response[offset + 1].toInt() and 0xFF)
                offset += 8
                val rdLength = ((response[offset].toInt() and 0xFF) shl 8) or (response[offset + 1].toInt() and 0xFF)
                offset += 2
                if (offset + rdLength > length) break
                if (type == targetType && rdLength == expectedRdLength) {
                    records.add(response.copyOfRange(offset, offset + rdLength))
                }
                offset += rdLength
            }
        } catch (_: Exception) {}
        return records
    }

    private fun forwardDnsAndBuildResponse(
        originalPacket: ByteArray,
        dnsPayload: ByteArray,
        domainName: String?,
        qType: Int
    ): ByteArray? {
        for (serverIp in UPSTREAM_SERVERS) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                protect(socket)
                socket.soTimeout = 1200

                val upstreamDns = InetAddress.getByName(serverIp)
                val request = DatagramPacket(dnsPayload, dnsPayload.size, upstreamDns, 53)
                socket.send(request)

                val responseBuffer = ByteArray(4096)
                val response = DatagramPacket(responseBuffer, responseBuffer.size)
                socket.receive(response)

                val responseData = responseBuffer.copyOf(response.length)

                if (isBlockedUpstreamResponse(responseData) && domainName != null) {
                    Timber.i("Upstream resolver ($serverIp) blocked adult content: $domainName")
                    dnsMemoryCache["$domainName:$qType"] = CachedDnsRecord(responseData, isBlocked = true)
                    serviceScope.launch {
                        try {
                            blockedRequestRepository.recordBlockedRequest(
                                domain = domainName,
                                category = "PORNOGRAPHY",
                                wasAutoDiscovered = true
                            )
                        } catch (_: Exception) {}
                    }
                    return buildBlockedDnsResponse(originalPacket, dnsPayload, qType)
                }

                if (domainName != null && responseData.size > 12) {
                    dnsMemoryCache["$domainName:$qType"] = CachedDnsRecord(responseData, isBlocked = false)
                }

                return buildIpUdpPacket(originalPacket, responseData, swapAddresses = true)
            } catch (_: Exception) {
                // Try next upstream resolver
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun isBlockedUpstreamResponse(responseData: ByteArray): Boolean {
        if (responseData.size < 12) return false
        val anCount = ((responseData[6].toInt() and 0xFF) shl 8) or (responseData[7].toInt() and 0xFF)
        if (anCount == 0) return false

        val cleanBrowsingIp = byteArrayOf(185.toByte(), 228.toByte(), 168.toByte(), 10.toByte())
        for (i in 12 until responseData.size - 4) {
            if (responseData[i] == cleanBrowsingIp[0] &&
                responseData[i + 1] == cleanBrowsingIp[1] &&
                responseData[i + 2] == cleanBrowsingIp[2] &&
                responseData[i + 3] == cleanBrowsingIp[3]) {
                return true
            }
        }

        var offset = 12
        val qdCount = ((responseData[4].toInt() and 0xFF) shl 8) or (responseData[5].toInt() and 0xFF)
        try {
            for (q in 0 until qdCount) {
                while (offset < responseData.size) {
                    val len = responseData[offset].toInt() and 0xFF
                    if (len == 0) {
                        offset += 5
                        break
                    }
                    if ((len and 0xC0) == 0xC0) {
                        offset += 6
                        break
                    }
                    offset += 1 + len
                }
            }

            if (offset < responseData.size) {
                if ((responseData[offset].toInt() and 0xC0) == 0xC0) {
                    offset += 2
                } else {
                    while (offset < responseData.size && responseData[offset] != 0.toByte()) {
                        offset += 1 + (responseData[offset].toInt() and 0xFF)
                    }
                    offset++
                }

                if (offset + 10 <= responseData.size) {
                    val type = ((responseData[offset].toInt() and 0xFF) shl 8) or (responseData[offset + 1].toInt() and 0xFF)
                    offset += 8
                    val rdLength = ((responseData[offset].toInt() and 0xFF) shl 8) or (responseData[offset + 1].toInt() and 0xFF)
                    offset += 2

                    if (type == 1 && rdLength == 4 && offset + 4 <= responseData.size) {
                        val isAllZero = responseData[offset] == 0.toByte() &&
                                responseData[offset + 1] == 0.toByte() &&
                                responseData[offset + 2] == 0.toByte() &&
                                responseData[offset + 3] == 0.toByte()
                        if (isAllZero) return true
                    } else if (type == 28 && rdLength == 16 && offset + 16 <= responseData.size) {
                        var isAllZero = true
                        for (j in 0 until 16) {
                            if (responseData[offset + j] != 0.toByte()) {
                                isAllZero = false
                                break
                            }
                        }
                        if (isAllZero) return true
                    }
                }
            }
        } catch (_: Exception) {}

        return false
    }

    private fun buildIpUdpPacket(
        originalPacket: ByteArray,
        payload: ByteArray,
        swapAddresses: Boolean
    ): ByteArray {
        val version = (originalPacket[0].toInt() shr 4) and 0x0F
        if (version == 6) {
            val ipHeaderLength = 40
            val totalLength = ipHeaderLength + 8 + payload.size
            val result = ByteArray(totalLength)

            System.arraycopy(originalPacket, 0, result, 0, ipHeaderLength)

            val v6PayloadLength = 8 + payload.size
            result[4] = ((v6PayloadLength shr 8) and 0xFF).toByte()
            result[5] = (v6PayloadLength and 0xFF).toByte()

            if (swapAddresses) {
                for (i in 0 until 16) {
                    val temp = result[8 + i]
                    result[8 + i] = result[24 + i]
                    result[24 + i] = temp
                }
            }

            val udpStart = 40
            if (swapAddresses) {
                val srcPort0 = originalPacket[udpStart]
                val srcPort1 = originalPacket[udpStart + 1]
                result[udpStart] = originalPacket[udpStart + 2]
                result[udpStart + 1] = originalPacket[udpStart + 3]
                result[udpStart + 2] = srcPort0
                result[udpStart + 3] = srcPort1
            }

            val udpLength = 8 + payload.size
            result[udpStart + 4] = ((udpLength shr 8) and 0xFF).toByte()
            result[udpStart + 5] = (udpLength and 0xFF).toByte()
            result[udpStart + 6] = 0
            result[udpStart + 7] = 0

            System.arraycopy(payload, 0, result, udpStart + 8, payload.size)
            return result
        }

        val ipHeaderLength = (originalPacket[0].toInt() and 0x0F) * 4
        val totalLength = ipHeaderLength + 8 + payload.size
        val result = ByteArray(totalLength)

        System.arraycopy(originalPacket, 0, result, 0, ipHeaderLength)

        result[2] = ((totalLength shr 8) and 0xFF).toByte()
        result[3] = (totalLength and 0xFF).toByte()

        if (swapAddresses) {
            for (i in 0 until 4) {
                val temp = result[12 + i]
                result[12 + i] = result[16 + i]
                result[16 + i] = temp
            }
        }

        result[10] = 0
        result[11] = 0

        var checksum = 0L
        for (i in 0 until ipHeaderLength step 2) {
            checksum += ((result[i].toInt() and 0xFF) shl 8) or (result[i + 1].toInt() and 0xFF)
        }
        while (checksum > 0xFFFF) {
            checksum = (checksum and 0xFFFF) + (checksum shr 16)
        }
        val ipChecksum = checksum.inv().toInt() and 0xFFFF
        result[10] = ((ipChecksum shr 8) and 0xFF).toByte()
        result[11] = (ipChecksum and 0xFF).toByte()

        val udpStart = ipHeaderLength
        if (swapAddresses) {
            val srcPort0 = originalPacket[udpStart]
            val srcPort1 = originalPacket[udpStart + 1]
            result[udpStart] = originalPacket[udpStart + 2]
            result[udpStart + 1] = originalPacket[udpStart + 3]
            result[udpStart + 2] = srcPort0
            result[udpStart + 3] = srcPort1
        }

        val udpLength = 8 + payload.size
        result[udpStart + 4] = ((udpLength shr 8) and 0xFF).toByte()
        result[udpStart + 5] = (udpLength and 0xFF).toByte()

        result[udpStart + 6] = 0
        result[udpStart + 7] = 0

        System.arraycopy(payload, 0, result, udpStart + 8, payload.size)
        return result
    }

    private fun forwardPacket(packet: ByteArray, outputStream: FileOutputStream) {
        try {
            outputStream.write(packet)
            outputStream.flush()
        } catch (e: Exception) {
            Timber.e(e, "Error forwarding packet")
        }
    }

    private fun stopVpn() {
        isRunning = false
        try {
            networkCallback?.let {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(it)
            }
        } catch (_: Exception) {}
        networkCallback = null
        try {
            vpnInterface?.close()
        } catch (e: Exception) {
            Timber.e(e, "Error closing VPN interface")
        }
        vpnInterface = null
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        Timber.i("VPN stopped")
    }

    private fun createNotification(): android.app.Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, SupervisionApp.CHANNEL_VPN)
            .setContentTitle("Supervision Active")
            .setContentText("Website filtering is active")
            .setSmallIcon(R.drawable.ic_shield)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun scheduleResurrectionAlarm() {
        WatchdogAlarmReceiver.scheduleNextWatchdog(applicationContext)
    }

    override fun onDestroy() {
        if (!isExplicitlyStopped) {
            Timber.w("SupervisionVpnService destroyed unexpectedly! Scheduling resurrection...")
            scheduleResurrectionAlarm()
        }
        stopVpn()
        super.onDestroy()
    }

    override fun onRevoke() {
        Timber.w("VPN permission revoked")
        isExplicitlyStopped = true
        stopVpn()
        super.onRevoke()
    }
}

