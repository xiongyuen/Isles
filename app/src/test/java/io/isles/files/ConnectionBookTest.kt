package io.isles.files

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ConnectionBookTest {
    @get:Rule val temp = TemporaryFolder()

    // Host JVM tests exercise persistent storage and login reuse. The Android
    // Keystore is replaced at the vault boundary with opaque, ID-bound tokens.
    private val tokens = mutableMapOf<String, Pair<String,Login>>()
    private var failSave = false
    private val vault = object : LoginVault {
        override fun seal(login: Login, id: String): String {
            check(!failSave)
            return UUID.randomUUID().toString().also { tokens[it] = id to login }
        }
        override fun open(secret: String, id: String): Login {
            val pair = tokens.getValue(secret)
            require(pair.first == id)
            val saved = pair.second
            return Login(saved.protocol, saved.address, saved.user, saved.password)
        }
    }
    private fun restart() = ConnectionBook(temp.root, vault)
    private val smb = Login(Protocol.SMB,"nas.local","domain\\person","opaque-smb-password")
    private val dav = Login(Protocol.DAV,"https://nas.local:5006/dav","person","opaque-dav-password")
    private fun task(login: Login, path: String): SyncPlan {
        val id = UUID.randomUUID().toString()
        return SyncPlan(id,path,"/local/test",path,login.address,vault.seal(login,id),Direction.ADD,
            Timing.MANUAL,15,true,false)
    }

    @Test fun restartRestoresBothProtocolsWithoutPlaintextOrNetwork() {
        val first = restart()
        first.save(ConnectionProfile(smb))
        first.save(ConnectionProfile(dav))
        val disk = temp.root.listFiles()!!.single().readText()
        for (term in listOf("nas.local","person",smb.password,dav.password)) assertFalse(disk.contains(term))
        val restored = restart().load(emptyList())
        assertEquals(0,restored.failures)
        assertEquals(2,restored.profiles.size)
        for (login in listOf(smb,dav)) {
            val profile = restored.profiles.single { it.identity == login.identity() }
            assertTrue(profile.retained)
            assertEquals(login.password,profile.login.password)
            profile.login.connect().use { assertEquals(login.protocol,it.protocol) }
        }
        assertEquals(2,restart().load(emptyList()).profiles.size)
    }

    @Test fun existingTasksShareOneShortcutAndRemovalDoesNotCancelOrResurrectIt() {
        val alias = Login(Protocol.SMB,"SMB://NAS.LOCAL:445/","DOMAIN\\person",smb.password)
        val plans = listOf(task(smb,"webdav/test"),task(alias,"webdav/中转"),
            task(smb,"webdav/项目资料").copy(paused = true),task(dav,"/reports"))
        val current = restart().load(plans)
        assertEquals(2,current.profiles.size)
        val entry = current.profiles.single { it.login.protocol == Protocol.SMB }
        assertEquals(3,entry.tasks.size)
        assertNull(entry.id)
        assertTrue(temp.root.listFiles()!!.isEmpty())
        restart().forget(entry)
        val hidden = restart().load(plans)
        assertTrue(hidden.hiddenTasks)
        assertEquals(Protocol.DAV,hidden.profiles.single().login.protocol)
        for (plan in plans) assertNotNull(vault.open(plan.secret,plan.id))
        restart().showTaskShortcuts()
        assertFalse(restart().load(plans).hiddenTasks)
        assertEquals(2, restart().load(plans).profiles.size)
        restart().save(ConnectionProfile(smb))
        assertEquals(2,restart().load(plans).profiles.size)
        assertEquals(3,restart().load(plans).profiles.single { it.id != null }.tasks.size)
    }

    @Test fun explicitSaveOutlivesTaskAndNewPasswordOnlyUpdatesBrowser() {
        val plan = task(dav,"docs")
        val linked = restart().load(listOf(plan)).profiles.single()
        val saved = restart().save(linked)
        val replacement = Login(Protocol.DAV,dav.address,dav.user,"updated")
        restart().save(saved.copy(login = replacement))
        val result = restart().load(listOf(plan)).profiles.single()
        assertEquals("updated",result.login.password)
        assertEquals(dav.password,vault.open(plan.secret,plan.id).password)
        assertEquals("updated",restart().load(emptyList()).profiles.single().login.password)
        restart().forget(result)
        assertTrue(restart().load(listOf(plan)).profiles.isEmpty())
    }

    @Test fun separateAccountsSharesSubfoldersAndPortsRemainDistinct() {
        fun key(raw: String, user: String = "user") = Login(Protocol.SMB,raw,user,"").identity()
        assertEquals(key("NAS:445/share"),key("\\\\nas\\SHARE\\"))
        assertNotEquals(key("nas"),key("nas/share"))
        assertNotEquals(key("nas/share"),key("nas/share","other"))
        assertNotEquals(key("nas/share"),key("nas:1445/share"))
        assertNotEquals(key("nas/shared/Foo"),key("nas/shared/foo"))
        fun davKey(url: String) = Login(Protocol.DAV,url,"user","").identity()
        assertEquals(davKey("192.168.1.8"),davKey("http://192.168.1.8:8888/"))
        assertNotEquals(davKey("https://nas/dav"),davKey("http://nas/dav"))
        assertNotEquals(davKey("https://nas/A"),davKey("https://nas/a"))
    }

    @Test fun badEntryAndFailedUpdateDoNotDiscardOtherAccounts() {
        val one = restart().save(ConnectionProfile(smb))
        restart().save(ConnectionProfile(dav))
        failSave = true
        assertThrows(IllegalStateException::class.java) { restart().save(one) }
        assertEquals(2,restart().load(emptyList()).profiles.size)
        tokens.entries.removeIf { it.value.first == one.id }
        val loaded = restart().load(emptyList())
        assertEquals(1,loaded.failures)
        assertEquals(Protocol.DAV,loaded.profiles.single().login.protocol)
        assertFalse(File(temp.root,"connections-v1.properties.new").exists())
    }

    @Test fun webDavOpensOnlyOnDemandUsingRestoredCredentials() {
        MockWebServer().use { http ->
            val login = Login(Protocol.DAV,http.url("/albums/").toString(),"person","sample-only")
            restart().save(ConnectionProfile(login))
            restart().load(emptyList()).profiles.single().login.connect().use { volume ->
                assertEquals(0,http.requestCount)
                http.enqueue(MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:"/>"""))
                assertTrue(volume.list(volume.root).isEmpty())
                val req = http.takeRequest()
                assertEquals("/albums/",req.path)
                assertEquals("PROPFIND",req.method)
                assertEquals(okhttp3.Credentials.basic("person","sample-only"),req.getHeader("Authorization"))
            }
        }
    }

    @Test fun smbCanListSharesAfterProcessRestartWithoutRetypingCredentials() {
        assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val login = Login(Protocol.SMB,"127.0.0.1:15445","tester","sample-only")
        val plan = task(login,"sample/photos")
        val linked = restart().load(listOf(plan)).profiles.single()
        linked.login.connect().use { v -> assertTrue(v.list(v.root).any { it.name == "sample" }) }
        restart().save(linked)
        restart().load(emptyList()).profiles.single().login.connect().use { v ->
            assertTrue(v.list(v.root).any { it.name == "sample" })
        }
    }
}
