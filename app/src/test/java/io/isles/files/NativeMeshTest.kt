package io.isles.files

import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class NativeMeshTest {
    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()
    private val peer = "10.42.1.4"
    private val phone = "10.42.1.6"
    private val lan = "192.168.1.137"
    private val endpoint = "tcp://127.0.0.1:5401"
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val light = MeshConfig("unit-test","pass\"word\n#comment",endpoint,phone,"$lan=$peer",
        policy = MeshPolicy(true,true,mapOf(endpoint to key),mapOf("team" to "sample")))
    private val high = light.withNativeVpn(true)
    private val vpn = MeshVpn(3L,setOf(phone),setOf(VpnRoute(peer,32)))

    private val mobile = NativeTuning(kcp = true,smoltcp = true,mtu = 1360)
    private fun tuned(tuning: NativeTuning = mobile) = MeshConfig("test","fixture-secret",endpoint,
        phone,"$lan=$peer",policy = light.policy,highPerformance = true,tuning = tuning)

    @Test fun settingsSurviveDraftPauseReactivationHandoffAndAddingAnotherDevice() {
        val cfg = tuned()
        val draft = meshDraft(cfg.name,cfg.secret,cfg.peers,cfg.local,cfg.devices,cfg.policy,
            true,true,"team","sample",tuning = cfg.tuning)
        val native = draft.withNativeVpn(true)
        val paused = native.mode(false)
        val external = paused.mode(true,phone)
        val device = MeshDevice("10.42.1.8","Other",1,1)
        val extended = external.withNativeVpn(true).allowDevice(device,MeshStatus(phone,listOf(device),false))
        for (each in listOf(draft,native,paused,paused.mode(true),external,extended,extended.withNativeVpn(false))) {
            assertEquals(mobile,each.tuning)
            assertEquals(peer,each.targets[lan])
            assertSame(cfg.policy.identity,each.policy.identity)
            assertEquals(cfg.policy.pins,each.policy.pins)
            assertEquals(cfg.policy.groups,each.policy.groups)
        }
        assertTrue(draft.embedded)
        assertFalse(paused.nativeVpn)
        assertFalse(external.nativeVpn)
        assertTrue(extended.nativeVpn)
        assertEquals(device.ip,extended.destination(device.ip))
        assertFalse(native.summary().contains("fixture-secret"))
        assertTrue(native.summary().contains("MTU 1360"))
    }

    @Test fun oldSettingsAndIndependentSwitchesWriteTheRequestedNativeFlags() {
        assertEquals(NativeTuning(false,false,1380),high.tuning)
        for (tuning in listOf(high.tuning,mobile,mobile.copy(kcp = false),mobile.copy(smoltcp = false))) {
            val doc = tuned(tuning).nativeDocument(mapOf(endpoint to key))
            val flags = doc.substringAfter("[flags]\n").substringBefore("[secure_mode]")
            for (line in listOf("mtu = ${tuning.mtu}","enable_kcp_proxy = ${tuning.kcp}","use_smoltcp = ${tuning.smoltcp}"))
                assertEquals(1,flags.lines().count { it == line })
        }
        for (bad in listOf(-1,0,399,1381,65536)) assertThrows(IllegalArgumentException::class.java) { NativeTuning(mtu = bad) }
    }

    @Test fun mobileTomlViaRealImporterAndNativeConfigValidator() {
        val exe = System.getenv("ISLES_EASYTIER_TEST")
        org.junit.Assume.assumeTrue(!exe.isNullOrEmpty())
        val text = """
            ipv4 = "10.42.1.9/24"
            [network_identity]
            network_name = "demo"
            network_secret = "example-only"
            [[peer]]
            uri = "tcp://127.0.0.1:5401"
            [[peer]]
            uri = "udp://127.0.0.1:5402"
            [secure_mode]
            enabled = true
            local_private_key = "do-not-import"
            [flags]
            private_mode = true
            enable_kcp_proxy = true
            use_smoltcp = true
            mtu = 1360
            [acl.acl_v1.group]
            members = ["test"]
            [[acl.acl_v1.group.declares]]
            group_name = "test"
            group_secret = "example-only"
        """.trimIndent()
        val bytes = text.toByteArray()
        val first = parseMeshProfile(File(exe!!),bytes)
        assertTrue(bytes.all { it == 0.toByte() })
        assertEquals(2,first.entries.size)
        assertTrue(first.policy.secure && first.policy.privateMode)
        assertEquals(1,first.policy.groups.size)
        assertEquals(mobile,first.tuning)
        assertTrue(first.phone.isEmpty())
        val active = first.withNativeVpn(true)
        val doc = active.nativeDocument(active.resolvedTargets())
        assertFalse("do-not-import" in doc)
        assertEquals(mobile,parseMeshProfile(File(exe),doc.toByteArray()).tuning)
        val old = text.lines().filterNot { it.startsWith("enable_kcp") || it.startsWith("use_smoltcp") || it.startsWith("mtu") }
        assertEquals(NativeTuning(),parseMeshProfile(File(exe),old.joinToString("\n").toByteArray()).tuning)
        val bad = text.replace("1360","0").toByteArray()
        assertTrue(assertThrows(MeshFailure::class.java) { parseMeshProfile(File(exe),bad) }.message!!.contains("MTU"))
        assertTrue(bad.all { it == 0.toByte() })
        // Optional independent native TOML validation. Synthetic loopback profile only.
        System.getenv("ISLES_CHECK_CORE")?.let { core ->
            val file = temp.newFile("test-config.toml").apply { writeText(doc) }
            val proc = ProcessBuilder(core,"--check-config","-c",file.absolutePath)
                .redirectErrorStream(true).redirectOutput(temp.newFile("validator.log")).start()
            try {
                assertTrue(proc.waitFor(15,java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(0,proc.exitValue())
            } finally { if (proc.isAlive) proc.destroyForcibly() }
        }
    }

    @Test fun nativeReadbackAndLiveKcpSessionsAreSeparateAndScoped() {
        var reads = 0
        var sample = "{}"
        val diag = NativeDiagnostics { service,method,domain,payload ->
            assertEquals("""{"instance":{"instance_selector":{"name":"isles-mobile"}}}""",payload)
            if (method == "GetConfig") {
                assertEquals("api.config.ConfigRpcService",service)
                assertEquals("",domain)
                reads++
                """{"config":{"network_secret":"redacted","enable_kcp_proxy":true,"use_smoltcp":true,"mtu":1360}}"""
            } else {
                assertEquals("api.instance.TcpProxyRpcService",service)
                assertEquals("ListTcpProxyEntry",method)
                assertEquals("kcp_src",domain)
                sample
            }
        }
        val cfg = tuned()
        val empty = diag.sample(cfg)
        assertEquals(mobile,empty.core)
        assertEquals(emptyMap<String,Int>(),empty.connected)
        assertFalse("redacted" in empty.toString())
        sample = """{"entries":[
            {"dst":{"ipv4":{"addr":170524932},"port":445},"state":"Connected","transport_type":"KCP"},
            {"dst":{"ipv4":{"addr":170524932},"port":8888},"state":3,"transport_type":1},
            {"dst":{"ipv4":{"addr":170524932}},"state":"ClosingSrc","transport_type":"KCP"},
            {"dst":{"ipv4":{"addr":170524932}},"state":"Connected","transport_type":"QUIC"},
            {"dst":{"ipv4":{"addr":170524933}},"state":"Connected","transport_type":"KCP"}]}"""
        val attached = diag.sample(cfg)
        assertEquals(mapOf(peer to 2),attached.connected)
        assertEquals("KCP 已连接 ×2",attached.kcpLabel(peer))
        assertEquals("未检测到 KCP 连接",attached.kcpLabel("10.42.1.5"))
        val state = NativeState(cfg,nativeStatus(raw(),emptyMap()),vpn.handle,report = attached)
        assertEquals(attached,state.confirmed(cfg,vpn))
        assertNull(state.confirmed(cfg,vpn.copy(handle = 4)))
        assertNull(state.confirmed(tuned(),vpn))
        sample = "{}"
        assertEquals(empty,diag.sample(cfg))
        sample = "not a valid diagnostics reply"
        assertNull(diag.sample(cfg).connected)
        assertEquals(1,reads)
    }

    @Test fun failedOrPartialReadbackDoesNotInventConfirmationOrInterruptFiles() {
        val cfg = tuned()
        val diag = NativeDiagnostics { _,method,_,_ ->
            if (method == "GetConfig") """{"config":{"mtu":1360}}""" else throw IOException()
        }
        repeat(5) { assertEquals(NativeReport(),diag.sample(cfg)) }
        assertEquals(NativeReport(),NativeDiagnostics { _,_,_,_ -> throw UnsatisfiedLinkError() }.sample(cfg))
        val disabled = NativeDiagnostics { _,method,_,_ ->
            assertEquals("GetConfig",method)
            """{"config":{"enable_kcp_proxy":false,"use_smoltcp":false,"mtu":1380}}"""
        }
        assertEquals(NativeReport(NativeTuning()),disabled.sample(high))
    }

    @Test fun switchesPreserveMappingsAndIdentityAndExcludeOtherCores() {
        assertTrue(light.embedded)
        assertFalse(high.embedded)
        assertTrue(high.nativeVpn)
        assertFalse(high.mode(false).nativeVpn)
        assertTrue(high.mode(false).mode(true).nativeVpn)
        val external = high.mode(true,phone)
        assertFalse(external.embedded || external.nativeVpn)
        assertEquals(phone,external.vpnAddress)
        val again = external.withNativeVpn(false)
        for (cfg in listOf(high,external,again)) {
            assertSame(light.policy,cfg.policy)
            assertEquals(peer,cfg.destination(lan))
            assertNull(cfg.destination("192.168.1.100"))
        }
        assertTrue(again.embedded)
        assertThrows(IllegalArgumentException::class.java) {
            MeshConfig("test","pass",endpoint,phone,"",vpnAddress = phone,highPerformance = true)
        }
    }

    @Test fun nativeProfileEscapesSecretsAndPreservesPolicy() {
        val doc = high.nativeDocument(mapOf(endpoint to key))
        assertTrue("instance_name = \"isles-mobile\"" in doc)
        assertTrue("network_secret = \"pass\\\"word\\n#comment\"" in doc)
        assertTrue("peer_public_key = \"$key\"" in doc)
        assertTrue("members = [\"team\"]" in doc)
        assertTrue("private_mode = true" in doc)
        assertTrue("ipv4 = \"$phone/24\"" in doc)
        assertFalse(lan in doc)
        assertThrows(IllegalArgumentException::class.java) { high.nativeDocument(mapOf("tcp://$peer:1" to key)) }
        System.getenv("ISLES_EASYTIER_TEST")?.let {
            val recovered = parseMeshProfile(File(it),doc.toByteArray())
            assertEquals(high.name,recovered.name)
            assertEquals(high.secret,recovered.secret)
            assertEquals(high.policy.groups,recovered.policy.groups)
            assertEquals(high.policy.pins,recovered.policy.pins)
        }
    }

    private fun raw() = """{"map":{"isles-mobile":{
        "running":true,"error_msg":null,"my_node_info":{"peer_id":1,
          "virtual_ipv4":{"address":{"addr":170524934},"network_length":24},"stun_info":{"udp_nat_type":3}},
        "routes":[{"peer_id":2,"next_hop_peer_id":2,"cost":1,"hostname":"PC","path_latency":44,
          "ipv4_addr":{"address":{"addr":170524932}}},
          {"peer_id":3,"next_hop_peer_id":2,"cost":2,"hostname":"NAS",
          "ipv4_addr":{"address":{"addr":170524935}}}],
        "peers":[{"peer_id":2,"conns":[{"is_client":true,"is_closed":false,
          "noise_remote_static_pubkey":$KEY_ARRAY,"stats":{"latency_us":11001},
          "tunnel":{"tunnel_type":"tcp","remote_addr":{"url":"$endpoint/"}}}]}]}}}"""

    @Test fun nativeRouteRequiresMatchingOwnerHandlePeerAndKey() {
        val status = nativeStatus(raw(),mapOf(endpoint to key))
        assertEquals("$phone/24",status.local)
        assertEquals("FullCone",status.udpNat)
        assertTrue(status.directToAll(setOf(peer)))
        assertEquals(12,status.route(peer)?.linkLatency)
        assertEquals("PC",status.route("10.42.1.7")?.nextHop)
        val state = NativeState(high,status,3)
        assertTrue(state.permits(high,vpn,peer))
        assertFalse(state.permits(high,vpn.copy(handle = 5),peer))
        assertFalse(state.permits(high,vpn.copy(routes = emptySet()),peer))
        assertFalse(state.permits(high,null,peer))
        assertFalse(state.permits(high.mode(true),vpn,peer))
        assertFalse(state.permits(high,vpn,"10.42.1.7"))
        assertFalse(state.permits(high,vpn,lan))
        assertFalse(state.copy(status = status.copy(devices = emptyList())).permits(high,vpn,peer))
        assertTrue(nativeStatus(raw(),mapOf("udp://127.0.0.1:5401" to key)).waitingForPin)
        assertThrows(MeshFailure::class.java) { nativeStatus(raw(),mapOf(endpoint to "different")) }
    }

    @Test fun externalVpnParallelReadsOnlyWhenBoundAndApproved() {
        try {
            MeshNetwork.install(high.mode(true,phone),null)
            assertNull(MeshNetwork.parallelRoute(lan))
            MeshNetwork.updateVpn(vpn)
            assertEquals(MeshNetwork.revision,MeshNetwork.parallelRoute(lan))
            assertNull(MeshNetwork.parallelRoute("192.168.1.55"))
            MeshNetwork.updateVpn(null)
            assertNull(MeshNetwork.parallelRoute(lan))
            MeshNetwork.install(high,null)
            MeshNetwork.updateVpn(vpn)
            assertNull(MeshNetwork.parallelRoute(lan))
        } finally { MeshNetwork.install(null,null); MeshNetwork.updateVpn(null) }
    }

    @Test fun durablePrefixDoesNotTrustSparseEof() {
        val state = Properties()
        assertEquals(8192L,confirmedPrefix(state,8192L))
        state.setProperty("confirmed","4096")
        assertEquals(4096L,confirmedPrefix(state,8192L))
        assertEquals(0L,confirmedPrefix(state,4000L))
        state.setProperty("confirmed","invalid")
        assertEquals(0L,confirmedPrefix(state,8192L))
    }

    @Test fun interruptedParallelSyncOverwritesHolesEvenIfTailAndLengthMatch() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val data = ByteArray(6 * 1024 * 1024 + 19).also { java.util.Random(28).nextBytes(it) }
        val local = temp.newFolder("phone")
        val source = File(local,"incomplete.bin").apply { writeBytes(data) }
        val durable = 4 * 1024 * 1024
        val book = SyncBook(temp.newFolder("book"))
        val id = java.util.UUID.randomUUID().toString()
        book.save(source.name,Properties().apply {
            setProperty("version","true:" + Stamp(source.length(),source.lastModified()) + ":null")
            setProperty("part",id)
            setProperty("confirmed",durable.toString())
        })
        SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { smb ->
            val dir = smb.child(smb.root,"resume-" + id)
            smb.mkdir(dir)
            val staging = smb.child(dir,".isles-$id.part")
            smb.syncSink(staging,0,false).use {
                it.write(0,data,durable)
                val pos = data.size - 65536
                it.write(pos.toLong(),data.copyOfRange(pos,data.size),65536)
                it.flush()
            }
            assertEquals(data.size.toLong(),smb.syncStat(staging)?.size)
            val result = SyncEngine(SyncFolder(local),SyncFolder(dir,smb),Direction.UP,book).run()
            assertEquals(durable.toLong(),result.resumed)
            assertEquals(data.size - durable.toLong(),result.written)
            val out = java.io.ByteArrayOutputStream()
            smb.read(smb.child(dir,source.name),out) {}
            assertArrayEquals(data,out.toByteArray())
            assertNull(smb.syncStat(staging))
        }
    }

    @Test fun writesDrainEveryRangeAndNeverReplayFailedWrites() {
        val block = 256 * 1024 + 3
        val input = ByteArray(block) { (it % 197).toByte() }
        val out = ByteArray(block * 3)
        val closed = AtomicInteger()
        val attempts = AtomicInteger()
        fun handle() = object : SyncSink {
            override fun write(pos: Long,bytes: ByteArray,count: Int) {
                if (pos == 0L) Thread.sleep(90)
                if (pos == block * 2L) {
                    attempts.incrementAndGet()
                    throw IOException("write rejected")
                }
                bytes.copyInto(out,pos.toInt(),0,count)
            }
            override fun flush() {}
            override fun close() { closed.incrementAndGet() }
        }
        ParallelSmbSink(handle(),{true},{handle()}).use {
            it.write(0,input,block)
            assertEquals(4,it.count)
            it.write(block.toLong(),input,block)
            it.flush()
            assertArrayEquals(input,out.copyOfRange(block,block * 2))
            assertThrows(IOException::class.java) { it.write(block * 2L,input,block) }
            assertEquals(1,attempts.get())
        }
        assertEquals(4,closed.get())
    }

    private companion object { val KEY_ARRAY = (0..31).toList().toString() }
}
