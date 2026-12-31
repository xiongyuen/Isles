package io.isles.files

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.DataInputStream
import java.io.DataOutputStream

class MeshTest {
    private fun config(peers: String = "localhost:11010", devices: String = "", enabled: Boolean = true) =
        MeshConfig("isles-test","test-only",peers,"",devices,enabled)

    private val lan = "192.168.64.137"
    private val phoneIp = "10.123.44.6"
    private val pcIp = "10.123.44.1"
    private val vpn = MeshVpn(41,setOf(phoneIp),setOf(VpnRoute("10.123.44.0",24)))
    private val originalConfig = MeshConfig("isles-test","test-only","localhost:11010",phoneIp,"$lan=$pcIp")

    @Test fun linkingAnotherDevicePreservesAnExistingTransferButInvalidatesNewMappings() {
        val pending = "192.168.64.55"
        val cfg = MeshConfig("n","s","localhost:11010",phoneIp,"$lan=$pcIp")
        try {
            MeshNetwork.install(cfg,null)
            val parallel = MeshNetwork.parallelRoute(lan)
            val watching = MeshNetwork.watchRoute(lan)
            val unmapped = MeshNetwork.watchRoute(pending)
            val local = MeshNetwork.watchRoute("192.168.64.75")
            val extra = MeshConfig(cfg.name,cfg.secret,cfg.peers,cfg.local,
                cfg.devices+"\n$pending=10.123.44.2",policy=cfg.policy)
            MeshNetwork.install(extra,null)
            assertNotNull(parallel)
            assertEquals(parallel,MeshNetwork.parallelRoute(lan))
            assertTrue(watching())
            assertFalse(unmapped())
            MeshNetwork.install(null,null)
            assertFalse(watching())
            assertTrue(local())
            MeshNetwork.install(null,null,unavailable=true)
            assertFalse(local())
        } finally { MeshNetwork.install(null,null) }
    }

    @Test fun pastedProfileKeepsLabelsAndOffsetsButHidesValuesAndUnknownSecrets() {
        val raw = "[network_identity]\r\nnetwork_name = 'demo'\nnetwork_secret = 'hidden' # comment\n" +
            "[[peer]]\nuri = 'tcp://localhost:100'\nlocal_private_key = 'private'\nunknown_secret = 'unknown'"
        val masked = maskMeshProfile(raw)
        assertEquals(raw.length,masked.length)
        assertEquals(raw.lines().map { it.length },masked.lines().map { it.length })
        assertTrue(masked.startsWith("[network_identity]\r\nnetwork_name = "))
        assertTrue("[[peer]]\nuri =" in masked)
        listOf("demo","hidden","comment","localhost","'private'","unknown").forEach { assertFalse(it in masked) }
    }

    @Test fun applyingImportUsesFreshCredentialsAndEndpointsWithoutDisclosingSecrets() {
        val previous = originalConfig.mode(true,phoneIp)
        val seed = "tcp://localhost:1234"
        val policy = MeshPolicy(true,true,mapOf(seed to "test-pin"),mapOf("group-name" to "group-key"))
        val next = meshDraft("new network","changed-secret","$seed\nudp://localhost:1235\n","",
            previous.devices,policy,true,true,"group-name","group-key")
        assertTrue(next.embedded)
        assertNull(next.vpnAddress)
        assertEquals("changed-secret",next.secret)
        assertEquals(pcIp,next.destination(lan))
        assertSame(policy.identity,next.policy.identity)
        assertEquals(policy.pins,next.policy.pins)
        assertEquals(policy.groups,next.policy.groups)
        val description = next.summary()
        listOf("new network",seed,"udp://localhost:1235","自动分配","访问组 1 个",pcIp).forEach {
            assertTrue(it in description)
        }
        listOf("changed-secret","group-key","test-pin","group-name").forEach { assertFalse(it in description) }
    }

    @Test fun supplementalReadsRequireActiveUncontestedEmbeddedMapping() {
        try {
            MeshNetwork.install(originalConfig,File("missing-worker"))
            assertEquals(MeshNetwork.revision,MeshNetwork.embeddedRoute(lan))
            assertNull(MeshNetwork.embeddedRoute("192.168.64.5"))
            MeshNetwork.updateVpn(vpn)
            assertNull(MeshNetwork.embeddedRoute(lan))
            MeshNetwork.install(originalConfig.mode(true,phoneIp),File("missing-worker"))
            assertNull(MeshNetwork.embeddedRoute(lan))
            MeshNetwork.install(originalConfig.mode(false),File("missing-worker"))
            assertNull(MeshNetwork.embeddedRoute(lan))
            MeshNetwork.install(null,null)
            assertNull(MeshNetwork.embeddedRoute(lan))
        } finally {
            MeshNetwork.install(null,null)
            MeshNetwork.updateVpn(null)
        }
    }

    @Test fun defaultVpnIsNotProofOfOverlayAndSpecificExclusionsWin() {
        val unrelated = MeshVpn(12,setOf("10.111.0.10"),setOf(VpnRoute("0.0.0.0",0)))
        assertFalse(unrelated.conflicts(originalConfig))
        assertNull(unrelated.candidate(originalConfig))
        assertFalse(unrelated.covers(pcIp))
        assertTrue(vpn.conflicts(originalConfig))
        assertTrue(vpn.conflicts(config(devices = pcIp)))
        assertTrue(vpn.conflicts(originalConfig.mode(false)))
        assertEquals(phoneIp,vpn.candidate(originalConfig))
        assertFalse(vpn.covers(phoneIp))
        val excluded = vpn.copy(routes = vpn.routes + VpnRoute(pcIp,32,false))
        assertFalse(excluded.covers(pcIp))
        assertNull(excluded.candidate(originalConfig))
        assertFalse(vpn.covers("10.123.45.1"))
        val external = originalConfig.mode(true,phoneIp)
        assertNull(external.vpnProblem(vpn,pcIp))
        assertNotNull(external.vpnProblem(excluded,pcIp))
        assertNotNull(external.vpnProblem(vpn.copy(addresses = setOf("10.123.44.9")),pcIp))
        assertThrows(IllegalArgumentException::class.java) { originalConfig.mode(true,pcIp) }
    }

    @Test fun officialFirstHandoffPauseAndVpnLossCannotStartCoreOrFallBackToLan() {
        val exe = File("missing-worker")
        val before = MeshNetwork.coreStarts.value
        fun path(ip: String) = java.net.Socket().use { MeshNetwork.socketFor(ip,it) }
        try {
            MeshNetwork.updateVpn(vpn)
            MeshNetwork.install(originalConfig,exe)
            MeshNetwork.keepAlive(originalConfig)
            assertEquals(VPN_CONFLICT,assertThrows(MeshFailure::class.java) { path(lan) }.message)
            assertEquals(VPN_CONFLICT,assertThrows(MeshFailure::class.java) { MeshNetwork.status() }.message)
            val system = originalConfig.mode(true,phoneIp)
            MeshNetwork.install(system,exe)
            MeshNetwork.keepAlive(system)
            assertEquals(pcIp,(path(lan) as MeshPath.System).target)
            assertEquals(vpn,(path(pcIp) as MeshPath.System).vpn)
            assertNull(path("192.168.64.5"))
            assertThrows(MeshFailure::class.java) { checkDirectStart(setOf(pcIp)) }
            java.net.Socket().use { live ->
                MeshNetwork.socketFor(lan,live)
                val rev = MeshNetwork.revision
                MeshNetwork.updateVpn(vpn.copy())
                MeshNetwork.updateVpn(vpn.copy(routes = vpn.routes + VpnRoute("192.168.97.0",24)))
                assertFalse(live.isClosed)
                assertEquals(rev,MeshNetwork.revision)
                MeshNetwork.updateVpn(vpn.copy(routes = vpn.routes + VpnRoute(pcIp,32,false)))
                assertTrue(live.isClosed)
                assertThrows(MeshFailure::class.java) { path(lan) }
            }
            MeshNetwork.updateVpn(vpn)
            java.net.Socket().use { live ->
                MeshNetwork.socketFor(pcIp,live)
                val rev = MeshNetwork.revision
                MeshNetwork.updateVpn(null)
                assertTrue(live.isClosed)
                assertTrue(MeshNetwork.revision > rev)
            }
            MeshNetwork.keepAlive(originalConfig)
            assertThrows(MeshFailure::class.java) { path(lan) }
            MeshNetwork.updateVpn(vpn.copy(handle = 42))
            assertEquals(42L,(path(lan) as MeshPath.System).vpn.handle)
            val paused = system.mode(false)
            MeshNetwork.install(paused,exe)
            MeshNetwork.keepAlive(paused)
            MeshNetwork.updateVpn(null)
            assertNull(path(lan))
            assertThrows(MeshFailure::class.java) { path(pcIp) }
            assertFalse(paused.embedded)
            assertEquals(before,MeshNetwork.coreStarts.value)
        } finally {
            MeshNetwork.install(null,null)
            MeshNetwork.updateVpn(null)
        }
    }

    @Test fun onlyListedHostsUseTheOverlay() {
        val addresses = "192.168.1.2=10.0.1.2\n10.0.1.3"
        val c = config(devices = addresses)
        assertEquals("10.0.1.2",c.destination("192.168.1.2"))
        assertEquals("10.0.1.2",c.destination("10.0.1.2"))
        assertEquals("10.0.1.3",c.destination("10.0.1.3"))
        assertNull(c.destination("192.168.1.22"))
        assertNull(c.destination("nas.local"))
        val paused = config(devices = addresses,enabled = false)
        assertNull(paused.destination("192.168.1.2"))
        assertThrows(MeshFailure::class.java) { paused.destination("10.0.1.2") }
        assertFalse(c.toString().contains(c.secret))
    }

    @Test fun discoveryAloneDoesNotRedirectFilesAndLinkingPreservesOtherRoutes() {
        val pc = MeshDevice("10.42.1.4","PC",2,112)
        val other = MeshDevice("10.42.1.7","Second",1,20)
        val status = MeshStatus("10.42.1.6/24",listOf(pc,other),false)
        val original = "192.168.50.20"
        val empty = config()
        assertNull(empty.destination(pc.ip))
        assertNull(empty.destination(original))
        val standalone = empty.allowDevice(pc,status)
        assertNull(standalone.destination(original))
        assertEquals(pc.ip,standalone.destination(pc.ip))
        val mapped = standalone.allowDevice(pc,status,original)
        assertEquals("$original=${pc.ip}",mapped.devices)
        assertEquals(pc.ip,mapped.destination(Login(Protocol.SMB,"$original/photo","","").serverHost()!!))
        assertEquals(pc.ip,mapped.destination(Login(Protocol.DAV,"http://$original:8888/webdav","","").serverHost()!!))
        assertSame(mapped,mapped.allowDevice(pc,status,original))
        assertSame(empty.policy,mapped.policy)
        val extra = mapped.allowDevice(other,status,"172.16.0.13")
        assertEquals(pc.ip,extra.destination(original))
        assertEquals(other.ip,extra.destination("172.16.0.13"))
        assertEquals(extra.targets,config(devices = extra.devices).targets)
    }

    @Test fun quickLinkRefusesConflictsOfflinePeersAndUnrelatedEndpoints() {
        val pc = MeshDevice("10.42.1.4","PC",2,14)
        val status = MeshStatus("10.42.1.6/24",listOf(pc,MeshDevice("10.42.1.8","Other",1,5)),false)
        val configured = config(devices = "192.168.0.1=10.42.1.7")
        for (host in listOf("10.42.1.6","10.42.1.7","10.42.1.8","192.168.0.1","192.0.2.1",
            "172.32.0.1","127.0.0.1","10.01.1.2","nas.local","10.42.1.5\n10.42.1.9")) {
            assertFalse(configured.canLink(host,status))
            assertThrows(IllegalArgumentException::class.java) { configured.allowDevice(pc,status,host) }
        }
        assertThrows(IllegalArgumentException::class.java) { configured.allowDevice(pc,status.copy(devices = emptyList())) }
        assertThrows(IllegalArgumentException::class.java) { configured.allowDevice(pc.copy(name="Changed"),status) }
        assertThrows(IllegalArgumentException::class.java) { config(enabled=false).allowDevice(pc,status) }
        assertThrows(IllegalArgumentException::class.java) { config(devices="10.42.1.4=10.42.1.5").allowDevice(pc,status) }
    }

    @Test fun validateEndpointsAndMappings() {
        assertEquals("10.42.1.4",Login(Protocol.SMB,"smb://10.42.1.4:445/图片 文件","","").serverHost())
        assertEquals("10.42.1.4",Login(Protocol.DAV,"10.42.1.4/files","","").serverHost())
        assertEquals("tcp",config("192.0.2.1:999").entries.single().scheme)
        assertTrue(config("udp://[2001:db8::1]:1122").resolvedSeeds().startsWith("udp://["))
        for (s in listOf("tcp://a:0","http://a:100","tcp://user@host:80","udp://example.com:9/path",
            "tcp://host","host:65536","", "tcp://host:123?key=v")) {
            assertThrows(IllegalArgumentException::class.java) { config(s) }
        }
        for (s in listOf("1.2.3.4=1.2.3.5\n1.2.3.4=1.2.3.6","0.0.0.0","10.01.2.3",
            "localhost","10.42.1.1/24","127.0.0.1","10.42.1.1=10.1.2.3=10.9.0.1")) {
            assertThrows(IllegalArgumentException::class.java) { config(devices = s) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            MeshConfig("a","b","localhost:11010","10.42.1.4","10.42.1.4")
        }
    }

    @Test fun seedEditorPreservesEarlierRowsAndSupportsMultilinePasteWithoutImeNewline() {
        val tcp = "tcp://example.test:11010"
        val udp = "udp://example.test:11011"
        val ipv6 = "udp://[2001:db8::2]:11011"
        val added = tcp + "\n"
        assertEquals(2,added.lines().size)
        val edited = editMeshSeed(added,1,udp)
        assertEquals(listOf(tcp,udp),config(cleanMeshSeeds(edited)).entries.map { it.toString() })
        assertEquals(tcp,editMeshSeed(edited,1,null))
        assertEquals(udp,editMeshSeed(edited,0,null))
        val pasted = editMeshSeed(edited,1,"  $udp\r\n$ipv6\r\n\n")
        assertEquals(listOf(tcp,udp,ipv6),pasted.lines())
        assertEquals(edited,cleanMeshSeeds("$edited\n$tcp\n\n"))
        val eight = (1..8).joinToString("\n") { "test.local:$it" }
        assertEquals(8,config(eight).entries.size)
        assertThrows(IllegalArgumentException::class.java) { editMeshSeed(eight,7,"$tcp\n$udp") }
        assertThrows(IllegalArgumentException::class.java) { config("tcpd://example.test:11010") }
        val policy = MeshPolicy(true,true,mapOf(tcp to "test-pin"))
        val linked = MeshConfig("name","test",edited,"","",policy = policy)
        assertEquals("test-pin",linked.policy.pins[tcp])
        assertThrows(IllegalArgumentException::class.java) {
            MeshConfig("name","test",editMeshSeed(edited,0,null),"","",policy = policy)
        }
    }

    @Test fun liveMeshUpdatesImmediatelyAndRecoversWithoutRepeatingOldDirectState() {
        val relay = MeshDevice("10.42.1.4","pc",2,12)
        val direct = relay.copy(hops = 1,latency = 240)
        val now = MeshStatus("10.42.1.6/24",listOf(relay),false)
        val delays = mutableListOf<Long>()
        var sample = 0
        val readings = runBlocking {
            meshReadings(read = {
                when (sample++) {
                    0 -> { assertTrue(delays.isEmpty()); now }
                    1 -> now.copy(devices = listOf(direct))
                    2 -> throw java.io.IOException("private detail")
                    else -> now
                }
            },nanos = { 0L },pause = { delays.add(it) }).take(4).toList()
        }
        assertEquals(listOf(1000L,1000L,3000L),delays)
        assertEquals("中继",readings.first().status?.route(relay.ip)?.pathLabel)
        assertEquals("直连",readings[1].status?.route(relay.ip)?.pathLabel)
        assertNull(readings[2].status)
        assertFalse(readings[2].warning.contains("private detail"))
        assertEquals(now,readings[3].status)
        assertTrue(readings[3].warning.isEmpty())
        assertEquals(4,sample)
    }

    @Test fun foregroundStartsOnEntryRetriesAndRespectsPauseAndBackground() = runBlocking {
        withTimeout(5000) {
            val enabled = config()
            val profiles = MutableStateFlow<MeshConfig?>(null)
            val waits = Channel<Long>(Channel.UNLIMITED)
            val ticks = Channel<Unit>()
            val stops = Channel<Unit>(Channel.UNLIMITED)
            var calls = 0
            fun foreground() = launch {
                maintainForegroundMesh(profiles,beat = {
                    assertSame(enabled,it)
                    if (++calls == 1) throw java.io.IOException()
                },pause = {
                    waits.send(it)
                    try { ticks.receive() } finally { stops.trySend(Unit) }
                })
            }
            val first = foreground()
            profiles.value = enabled
            assertEquals(3000L,waits.receive())
            ticks.send(Unit)
            stops.receive()
            assertEquals(25000L,waits.receive())
            profiles.value = config(enabled=false)
            stops.receive()
            yield()
            assertEquals(2,calls)
            profiles.value = enabled
            assertEquals(25000L,waits.receive())
            first.cancelAndJoin()
            stops.receive()
            assertEquals(3,calls)
            val second = foreground()
            assertEquals(25000L,waits.receive())
            profiles.value = null
            stops.receive()
            second.cancelAndJoin()
            assertEquals(4,calls)
        }
    }

    @Test fun samplePeriodIncludesReadTimeAndLatencyIsLabeled() = runBlocking {
        var now = 0L
        val waits = mutableListOf<Long>()
        val node = MeshDevice("10.42.1.4","pc",2,758,"hub","TCP",437)
        meshReadings(read = {
            now += 340_000_000L
            MeshStatus("10.42.1.6",listOf(node),false)
        },nanos={now},pause={waits.add(it)}).take(2).toList()
        assertEquals(listOf(660L),waits)
        assertTrue(node.routeSummary.contains("经 hub"))
        assertTrue(node.routeSummary.contains("首跳 437 ms"))
        assertTrue(node.routeSummary.contains("路由估计 758 ms"))
        assertTrue(node.copy(hops=1).routeSummary.contains("437 ms"))
        assertFalse(node.copy(hops=1).routeSummary.contains("758"))
        assertEquals("暂无结果",natLabel("Unknown"))
    }

    @Test fun childDnsQueriesCanPrecedePortAndDontBlockEachOther() {
        val inbound = java.io.PipedInputStream()
        val writer = DataOutputStream(java.io.PipedOutputStream(inbound))
        val answers = java.io.PipedInputStream()
        val responses = DataInputStream(answers)
        val output = DataOutputStream(java.io.PipedOutputStream(answers))
        val gate = java.util.concurrent.CountDownLatch(1)
        try {
            for (id in 1..2) {
                writer.writeShort(0)
                writer.writeByte(id)
                writer.writeInt(id)
                writer.field("query$id")
            }
            writer.writeShort(42222)
            writer.flush()
            val port = meshChildPort(DataInputStream(inbound),output) { kind,data ->
                if (kind == 1) gate.await(3,TimeUnit.SECONDS)
                data
            }
            assertEquals(42222,port)
            assertEquals(2,responses.readInt())
            assertEquals("query2",responses.field())
            gate.countDown()
            assertEquals(1,responses.readInt())
            assertEquals("query1",responses.field())
        } finally {
            gate.countDown()
            writer.close()
            responses.close()
        }
    }

    @Test fun directPasteChecksBothEndpointsAndRejectsStaleOrAmbiguousRoutes() {
        val pc = MeshDevice("10.42.1.4","pc",1,240)
        val nas = MeshDevice("10.42.1.7","nas",1,20)
        val other = MeshDevice("10.42.1.1","seed",1,40)
        val active = MeshStatus("10.42.1.6/24",listOf(other,nas,pc),false)
        val cfg = config(devices="192.168.0.2=10.42.1.4\n10.42.1.7")
        val source = Login(Protocol.SMB,"192.168.0.2/photos","","")
        val dest = Login(Protocol.SMB,nas.ip,"","")
        assertEquals(listOf(pc,nas,other),active.sortedDevices(cfg))
        assertEquals(setOf(pc.ip),cfg.transferTargets(source,null))
        assertEquals(setOf(pc.ip),cfg.transferTargets(source,Login(Protocol.DAV,pc.ip,"","")))
        assertEquals(setOf(nas.ip),cfg.transferTargets(null,dest))
        assertTrue(config(enabled=false,devices=cfg.devices).transferTargets(source,dest).isEmpty())
        checkDirectStart(emptySet()) { error("local paste should not wake EasyTier") }
        val both = cfg.transferTargets(source,dest)
        assertEquals(setOf(pc.ip,nas.ip),both)
        assertTrue(active.directToAll(both))
        checkDirectStart(both) { active }
        val stale = active.copy(devices=listOf(nas,pc.copy(hops=2,latency=1)))
        for (s in listOf(stale,active.copy(waitingForPin=true),active.copy(local=""),
                active.copy(devices=listOf(pc)),active.copy(devices=listOf(pc,pc,nas)),
                active.copy(devices=listOf(pc,nas.copy(hops=0))))) {
            assertFalse(s.directToAll(both))
            assertThrows(MeshFailure::class.java) { checkDirectStart(both) { s } }
        }
        assertThrows(MeshFailure::class.java) { checkDirectStart(both) { throw java.io.IOException() } }
    }

    @Test fun rejectNetworkAndBroadcastInsteadOfAssigningThemToPhone() {
        for (addr in listOf("10.42.1.0/24","10.42.1.0","10.42.1.255/24","10.42.1.128/25","10.42.1.63/26")) {
            assertFalse(phoneHostValid(addr))
            assertThrows(IllegalArgumentException::class.java) { MeshConfig("a","key","localhost:1",addr,"") }
        }
        for (addr in listOf("","10.42.1.0/23","10.42.1.1/24","10.42.1.0/31")) assertTrue(phoneHostValid(addr))
    }

    @Test fun pinnedSeedsSurviveResolutionAndPersistence() {
        val seed = "tcp://127.0.0.1:999"
        val policy = MeshPolicy(true,true,mapOf(seed to "test pin"),mapOf("test group" to "test secret"))
        val roundtrip = java.io.DataInputStream(policy.bytes().inputStream()).use { MeshPolicy.read(it) }
        assertEquals(policy.groups,roundtrip.groups)
        assertTrue(roundtrip.secure && roundtrip.privateMode)
        assertArrayEquals(policy.identity,roundtrip.identity)
        assertEquals(policy.pins,MeshConfig("a","key",seed,"","",policy = roundtrip).resolvedTargets())
        assertThrows(IllegalArgumentException::class.java) {
            MeshConfig("a","key","tcp://other.test:999","","",policy = roundtrip)
        }
        assertThrows(IllegalArgumentException::class.java) { MeshPolicy(false,false,policy.pins) }
    }

    @Test fun failClosedWhenCoreIsMissing() {
        try {
            MeshNetwork.install(config(devices="10.123.44.1"),File("not-existing-lib"))
            val error = assertThrows(java.io.IOException::class.java) {
                SmbVolume("10.123.44.1:15445/sample","test","test").use { it.list(it.root) }
            }
            assertTrue(error.message.orEmpty(),error.message.orEmpty().contains("EasyTier"))
        } finally { MeshNetwork.install(null,null) }
    }

    @Test fun realTwoNodeWebDavRangeAndSmb() {
        val bin = System.getenv("ISLES_EASYTIER_TEST")
        assumeTrue(!bin.isNullOrBlank())
        val peer = ProcessBuilder(System.getenv("ISLES_PEER_TEST")).start()
        try {
            val lines = peer.inputStream.bufferedReader()
            val seed = requireNotNull(lines.readLine())
            val pin = requireNotNull(lines.readLine())
            val raw = """
                ipv4 = "10.123.44.6/24"
                [network_identity]
                network_name = "isles-test"
                network_secret = "test-only"
                [[peer]]
                uri = "$seed"
                peer_public_key = "$pin"
                [secure_mode]
                enabled = true
                local_private_key = "not-an-actual-key"
                [flags]
                private_mode = true
                [acl.acl_v1.group]
                members = ["office"]
                [[acl.acl_v1.group.declares]]
                group_name = "office"
                group_secret = "test-group-only"
            """.trimIndent().toByteArray()
            val exe = File(requireNotNull(bin))
            val imported = parseMeshProfile(exe,raw)
            assertTrue(raw.all { it == 0.toByte() })
            assertTrue(imported.local.isEmpty() && imported.policy.secure && imported.policy.privateMode)
            assertEquals(pin, imported.policy.pins[seed])
            assertEquals("test-group-only",imported.policy.groups["office"])
            MeshNetwork.install(imported,exe)
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var live = MeshNetwork.status()
            while (live.devices.isEmpty() && System.nanoTime() < until) {
                Thread.sleep(200)
                live = MeshNetwork.status()
            }
            val pc = live.devices.single()
            val original = "192.168.64.137"
            assertEquals("10.123.44.1",pc.ip)
            assertNull(imported.destination(original))
            val mapped = imported.allowDevice(pc,live,original)
            assertEquals(pc.ip,mapped.destination(original))
            MeshNetwork.install(mapped,exe)
            assertEquals(live.local,MeshNetwork.status().local)
            MockWebServer().use { http ->
                http.start(InetAddress.getByName("127.0.0.1"),18888)
                http.enqueue(MockResponse().setResponseCode(206).setBody("abcdef")
                    .addHeader("Content-Range","bytes 5-10/11"))
                DavVolume("http://$original:18888/files","test","test").use { dav ->
                    val data = ByteArray(6)
                    dav.reader(File(dav.root,"video.mp4")).use { reader ->
                        assertEquals(6,reader.readAt(5,data,0,6))
                        assertEquals("abcdef",String(data))
                    }
                    val req = requireNotNull(http.takeRequest(3,TimeUnit.SECONDS))
                    assertEquals("$original:18888",req.getHeader("Host"))
                    assertEquals("bytes=5-10",req.getHeader("Range"))
                }
            }
            val status = MeshNetwork.status()
            assertTrue(status.local.isNotBlank())
            assertEquals("10.123.44.1",status.devices.single().ip)
            assertEquals("IslesTest",status.devices.single().name)
            assertEquals(1,status.devices.single().hops)
            assertEquals("TCP",status.devices.single().transport)
            assertTrue(status.udpNat.isNotBlank())
            assertTrue(status.tcpNat.isNotBlank())
            MeshNetwork.keepAlive(mapped)
            checkDirectStart(setOf(pc.ip))
            if (System.getenv("ISLES_SMB_TEST") == "true") {
                val started = MeshNetwork.coreStarts.value
                SmbVolume("$original:15445","tester","sample-only").use { smb ->
                    val root = smb.listDirectory(smb.root,browsing = true).single { it.name == "sample" }.file
                    val first = smb.child(root,"browse-" + System.nanoTime())
                    val second = smb.child(first,"sub")
                    smb.mkdir(first)
                    smb.mkdir(second)
                    repeat(4) {
                        assertTrue(smb.listDirectory(root,browsing = true).any { it.file == first })
                        assertTrue(smb.listDirectory(first,browsing = true).any { it.file == second })
                        assertTrue(smb.listDirectory(second,browsing = true).isEmpty())
                    }
                    smb.listDirectory(smb.root,refresh = true,reconnect = false,browsing = true)
                    assertEquals(1,smb.sessionStarts.value)
                    assertEquals(started,MeshNetwork.coreStarts.value)
                    checkDirectStart(setOf(pc.ip))
                }
                SmbVolume("$original:15445/sample","tester","sample-only").use { smb ->
                    val src = File.createTempFile("mesh","tmp")
                    try {
                        val data = ByteArray(300000) { it.toByte() }
                        val movie = ByteArray(2 * 1024 * 1024 + 777).also { java.util.Random(61).nextBytes(it) }
                        src.writeBytes(movie)
                        val remoteMovie = File(smb.root,src.name + ".mp4")
                        smb.upload(src,remoteMovie) {}
                        val entry = smb.list(smb.root).single { it.file == remoteMovie }
                        VideoInput(smb,entry).use { video ->
                            assertTrue(video.buffered)
                            val start = System.nanoTime()
                            val actual = ByteArray(movie.size)
                            video.range(0,-1).use { input ->
                                val cursor = StreamCursor(input,entry.size,0,-1,video.buffered)
                                var n = 0
                                while (n < actual.size) {
                                    val count = cursor.read(actual,n,minOf(65536,actual.size - n))
                                    assertTrue(count > 0)
                                    n += count
                                }
                            }
                            println("EasyTier SMB: ${movie.size} bytes in ${(System.nanoTime() - start) / 1000000}ms")
                            assertArrayEquals(movie,actual)
                            val sample = ByteArray(100)
                            video.range(66123,100).use { assertEquals(100,it.readAt(66123,sample,0,100)) }
                            assertArrayEquals(movie.copyOfRange(66123,66223),sample)
                            assertEquals(entry.size + 100,video.totalBytes)
                        }
                        assertEquals(1,smb.sessionStarts.value)
                        assertEquals(started,MeshNetwork.coreStarts.value)
                        checkDirectStart(setOf(pc.ip))
                        src.writeBytes(data)
                        val target = File(smb.root,src.name)
                        smb.upload(src,target) {}
                        assertTrue(smb.list(smb.root).any { it.name == src.name })
                        val out = java.io.ByteArrayOutputStream()
                        smb.read(target,out) {}
                        assertArrayEquals(data,out.toByteArray())
                        val tmp = java.nio.file.Files.createTempDirectory("isles-twins").toFile()
                        try {
                            val phone = File(tmp, "phone").apply { mkdir() }
                            val local = File(phone, "phone.jpg").apply { writeText("from phone") }
                            val dir = File(smb.root, "mesh-sync")
                            smb.mkdir(dir)
                            smb.upload(src, File(dir,"pc.jpg")) {}
                            fun sync() = SyncEngine(SyncFolder(phone),SyncFolder(dir,smb),Direction.BOTH,
                                SyncBook(File(tmp,"history"))).run()
                            assertEquals(2,sync().copied)
                            assertArrayEquals(data, File(phone,"pc.jpg").readBytes())
                            assertTrue(smb.list(dir).any { it.name == local.name })
                            assertEquals(0,sync().copied)
                        } finally { tmp.deleteRecursively() }
                    } finally { src.delete() }
                }
            }
            val starts = MeshNetwork.coreStarts.value
            MeshNetwork.updateVpn(vpn)
            assertThrows(MeshFailure::class.java) { MeshNetwork.status() }
            MeshNetwork.install(mapped.mode(false),exe)
            MeshNetwork.updateVpn(null)
            MeshNetwork.keepAlive(mapped)
            assertEquals(starts,MeshNetwork.coreStarts.value)
        } finally {
            MeshNetwork.install(null,null)
            MeshNetwork.updateVpn(null)
            peer.outputStream.close()
            if (!peer.waitFor(2,TimeUnit.SECONDS)) peer.destroyForcibly()
        }
    }
}
