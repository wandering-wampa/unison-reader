package dev.unison.server

import dev.unison.server.video.PreviewVideoBackend
import dev.unison.server.video.VideoStore
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.*

class HouseholdTest {
    private fun testHome(block: (Users, Household, User, String) -> Unit) {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute("PRAGMA foreign_keys=ON") }
            val users = Users(db, "legacy-test-server")
            val member = users.create("Member","test-only-password","member")
            val key = Users.sha256(users.issue(member.id,"Test TV"))
            block(users,Household(users),member,key)
        }
    }
    private fun admin(users: Users, h: Household): Viewer {
        val a = users.byId(1)!!
        return h.resolve(a, Users.sha256(users.issue(a.id, "Household admin")))
    }

    private val child = UserEdit("Child", password="test-child-password",policy=HouseholdPolicy(kids=true))
    private fun grantChild(h: Household, owner: Viewer): Long {
        h.edit(owner,child)
        val admin = h.admin(owner)
        val kid = admin.users.single { it.username == "Child" }
        h.share(owner,admin.devices.single { it.current }.id,DeviceAccess(listOf(kid.id)))
        return kid.id
    }

    @Test fun independentUsersAndExplicitDeviceGrants() = testHome { users,h,u,key ->
        val parent = admin(users,h)
        val phone = Users.sha256(users.issue(u.id,"Phone"))
        val viewer = h.resolve(u,key)
        assertEquals(viewer.view,Household(users).resolve(u,key).view)
        assertTrue(viewer.view.ownAccount)
        assertFalse(viewer.view.manager)
        assertFailsWith<Forbidden> { h.edit(viewer,child) }
        assertFailsWith<Forbidden> { h.recover(viewer,"test-only-password","9876") }
        h.edit(parent,child)
        val kid = users.byName("Child")!!
        assertEquals(kid.id,users.login("Child","test-child-password","Kid tablet")!!.first.id)
        val tv = h.admin(parent).devices.single { it.device=="Test TV" }
        assertFailsWith<IllegalArgumentException> { h.share(parent,tv.id,DeviceAccess(listOf(kid.id))) }
        val adult = UserEdit(u.name,id=u.id,name="Adult",pin="123456")
        h.edit(parent,adult)
        h.share(parent,tv.id,DeviceAccess(listOf(kid.id)))
        assertFailsWith<Forbidden> { h.select(h.resolve(u,phone),ProfileSelection(kid.id)) }
        assertFailsWith<Forbidden> { h.share(viewer,tv.id,DeviceAccess(emptyList())) }
        assertFailsWith<Forbidden> { h.select(viewer,ProfileSelection(kid.id)) }
        assertFailsWith<IllegalArgumentException> { h.edit(parent,adult.copy(pin="")) }
        h.select(h.resolve(u,key),ProfileSelection(kid.id,remember=true))
        val selected = Household(users).resolve(u,key)
        assertTrue(selected.view.remember)
        assertEquals(kid.id,selected.selected.id)
        assertFalse(selected.view.ownAccount || selected.view.admin)
        assertFailsWith<Forbidden> { h.select(selected,ProfileSelection(u.id,"654321")) }
        assertFailsWith<Forbidden> { h.edit(selected,adult) }
        h.share(parent,tv.id,DeviceAccess(emptyList()))
        assertEquals(0L,h.resolve(u,key).view.activeId)
        assertFailsWith<Forbidden> { h.select(h.resolve(u,key),ProfileSelection(kid.id)) }
        assertEquals(u.id,h.select(h.resolve(u,key),ProfileSelection(u.id,"123456")).activeId)
    }

    @Test fun legacyIdsSurviveMigrationAndRestart() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            val users = Users(db,"legacy-test-server")
            val adult = users.create("Member","test-only-password","member")
            db.createStatement().use { st ->
                st.execute("CREATE TABLE household_profiles(id INTEGER PRIMARY KEY, owner INTEGER,name TEXT,avatar TEXT,policy TEXT,salt TEXT,verifier TEXT)")
                st.execute("INSERT INTO household_profiles VALUES(2,2,'My name','forest','{}','',''),(-7,2,'Member','rose','{}','salt','verifier')")
            }
            repeat(2) {
                val h = Household(users)
                val all = h.admin(admin(users,h)).users
                assertEquals(3,all.size)
                val migrated = all.single { it.id == -7L }
                assertTrue(migrated.locked && !migrated.hasPassword)
                assertNotEquals(adult.name,migrated.username)
                assertEquals("Member",migrated.name)
                assertEquals("My name",all.single { it.id==adult.id }.name)
                assertNull(users.login(migrated.username,"test-only-password","TV"))
                assertEquals(adult.id,users.login(adult.name,"test-only-password","TV")!!.first.id)
            }
        }
    }

    @Test fun viewerPrimaryCanBeRestrictedByAnAdministratorOnly() = testHome { users,h,u,key ->
        val parent = admin(users,h)
        val edit = UserEdit(u.name,u.id,"Young viewer",policy=HouseholdPolicy(kids=true))
        h.resolve(u,key)
        h.edit(parent,edit)
        val viewer = h.resolve(u,key)
        val primary = viewer.view.profiles.single()
        assertTrue(primary.primary && primary.policy.kids && primary.policy.restricted)
        assertFalse(primary.policy.movies)
        assertFalse(primary.policy.allows("movie","42","R"))
        h.select(viewer,ProfileSelection(primary.id))
        val restricted = h.resolve(u,key)
        assertEquals(primary.id,restricted.view.activeId)
        assertFalse(restricted.view.manager || restricted.view.admin || restricted.view.ownAccount || restricted.view.canRecover)
        assertFailsWith<Forbidden> { h.edit(restricted,edit.copy(policy=HouseholdPolicy())) }
        assertFailsWith<Forbidden> { h.recover(restricted,"test-only-password","9876") }
        h.edit(parent,edit.copy(policy=HouseholdPolicy()))
        assertFailsWith<Forbidden> { h.admin(restricted) }
        assertFalse(h.policyFor(u.id)!!.restricted)
        assertFailsWith<IllegalArgumentException> { h.edit(parent,edit.copy(id=1,username="admin",role="admin")) }
    }

    @Test fun recoveryRequiresAdminAccountAndPrimaryOrChooser() = testHome { users,h,_,_ ->
        val password = "test-only-password"
        users.setPassword(1,password)
        val parent = admin(users,h)
        val account = parent.account
        val key = parent.key
        assertFailsWith<Forbidden> { h.recover(parent,"wrong","9876") }
        h.recover(parent,password,"9876")
        assertEquals(0L,h.resolve(account,key).view.activeId)
        val locked = h.resolve(account,key)
        assertTrue(locked.view.canRecover)
        assertFalse(locked.view.manager)
        h.recover(locked,password,"123456")
        assertTrue(h.select(h.resolve(account,key),ProfileSelection(1,"123456")).admin)
        val owner = h.resolve(account,key)
        val kid = grantChild(h,owner)
        h.select(h.resolve(account,key),ProfileSelection(kid))
        assertFailsWith<Forbidden> { h.recover(h.resolve(account,key),password,"9876") }
        assertTrue(h.select(h.resolve(account,key),ProfileSelection(1,"123456")).manager)
        assertFalse(users.auditLog().any { "9876" in it.detail || "123456" in it.detail })
    }

    @Test fun adminDeviceAndKids() = testHome { users,h,u,key ->
        val a = users.byId(1)!!
        val adminKey = Users.sha256(users.issue(1,"Admin"))
        val v = h.resolve(a,adminKey)
        h.resolve(u,key)
        val device = h.admin(v).devices.single { it.accountId == u.id }
        h.revoke(v,device.id)
        assertFailsWith<Forbidden> { h.resolve(u,key) }
        h.edit(v,UserEdit("admin",1,"Parent",role="admin",pin="4321",policy=HouseholdPolicy(approve=true)))
        val parent = h.resolve(a,adminKey)
        val kid = grantChild(h,parent)
        h.select(h.resolve(a,adminKey),ProfileSelection(kid))
        val child = h.resolve(a,adminKey)
        assertEquals("member",child.accountUser.role)
        assertFailsWith<Forbidden> { h.admin(child) }
        assertFailsWith<Forbidden> { h.admin(parent) }
        repeat(5) { assertFailsWith<Forbidden> { h.select(child,ProfileSelection(1,"9999")) } }
        assertFailsWith<Forbidden> { h.select(child,ProfileSelection(1,"4321")) }
    }
    @Test fun signOutEverywhereAlsoRemovesGuestAccess() = testHome { users,h,u,key ->
        val parent = admin(users,h)
        h.edit(parent,UserEdit(u.name,id=u.id,pin="4321"))
        h.edit(parent,child)
        val id = users.byName(child.username)!!.id
        val tv = h.admin(parent).devices.single { it.accountId == u.id }
        h.share(parent,tv.id,DeviceAccess(listOf(id)))
        h.select(h.resolve(u,key),ProfileSelection(id))
        val old=h.resolve(u,key)
        users.revokeAll(id)
        assertFalse(h.current(old))
        assertEquals(0L,h.resolve(u,key).view.activeId)
        assertEquals(1,h.resolve(u,key).view.profiles.size)
    }
    @Test fun deletingSharedUserRevokesAccessAndIdsAreNotReused() = testHome { users,h,u,key ->
        val parent = admin(users,h)
        h.edit(parent,UserEdit(u.name,id=u.id,pin="4321"))
        h.edit(parent,child)
        val id = users.byName(child.username)!!.id
        val tv = h.admin(parent).devices.single { it.accountId == u.id }
        h.share(parent,tv.id,DeviceAccess(listOf(id)))
        h.select(h.resolve(u,key),ProfileSelection(id))
        val old=h.resolve(u,key)
        users.delete(id)
        assertFalse(h.current(old))
        assertEquals(0L,h.resolve(u,key).view.activeId)
        assertEquals(1,h.resolve(u,key).view.profiles.size)
        h.edit(parent,child)
        assertNotEquals(id,users.byName(child.username)!!.id)
        users.setRole(u.id,"admin")
        assertTrue(h.policyFor(u.id)!!.approve)
        users.setRole(u.id,"member")
        assertFalse(h.policyFor(u.id)!!.approve)
    }

    @Test fun ratingAndExceptions() {
        val p = HouseholdPolicy(kids=true,allow=listOf("movie:99"),deny=listOf("show:10"))
        p.validate()
        assertTrue(p.allows("movie","1","PG · 7/10"))
        assertFalse(p.allows("movie","1","PG-13 · 7/10"))
        assertFalse(p.allows("show","3","8/10"))
        assertFalse(p.allows("show","3",null))
        assertTrue(p.allows("episode","3","TV-Y7-FV"))
        assertFalse(p.allows("episode","10","TV-G"))
        assertTrue(p.allows("movie","99","R"))
        assertFalse(p.allows("show","99","TV-MA"))
        assertFailsWith<IllegalArgumentException> { p.copy(approve=true).validate() }
        assertFailsWith<IllegalArgumentException> { p.copy(movieRating="ALL").validate() }
    }

    @Test fun changingOwnPasswordPreservesCurrentHouseholdSession() = testHome { users, h, u, _ ->
        val rawKeep = users.issue(u.id, "Current Browser")
        val rawOther = users.issue(u.id, "Other Phone")
        val keepKey = Users.sha256(rawKeep)
        val otherKey = Users.sha256(rawOther)
        val keepViewer = h.resolve(u, keepKey)
        val otherViewer = h.resolve(u, otherKey)
        assertEquals(u.id, keepViewer.view.activeId)
        assertEquals(u.id, otherViewer.view.activeId)
        users.setPassword(u.id, "updated-secret-pass", keepToken = rawKeep)
        assertTrue(h.current(keepViewer), "caller's own household session must remain fresh")
        assertEquals(u.id, h.resolve(u, keepKey).view.activeId)
        assertFalse(h.current(otherViewer), "other devices must be invalidated")
        assertNull(users.authenticate(rawOther))
        assertNotNull(users.authenticate(rawKeep))
    }

    @Test fun videoOnlyTokenCanSelectPinProfileAndAccessVideoOnly() {
        val root = Files.createTempDirectory("unison-video-only-").toFile()
        val audio = File(root, "audio").apply { mkdirs() }
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val videoDir = File(root, "video").apply { mkdirs() }
        val manifest = File(root, "manifest.json").apply { writeText("[]") }
        val model = File(root, "model.onnx").apply { writeBytes(ByteArray(4)) }
        val config = Config(audio, ebooks, data, model, "test-setup-key", 1, 0)
        val catalog = Catalog(File(data, "catalog.db"))
        val users = Users(catalog.connection, "test-setup-key")
        val scanner = Scanner(config, catalog)
        val sync = SyncService(config, catalog, scanner)
        val stats = Stats(catalog.connection)
        val lists = Lists(catalog.connection)
        val vStore = VideoStore(File(data, "video.db"))
        val backend = PreviewVideoBackend(videoDir, manifest, vStore)
        val video = VideoService(vStore, backend)
        try {
            assertTrue(users.setUp("admin-secret-pass"))
            val member = users.create("tvuser", "member-secret-pass", "member")
            val h = Household(users, backend)
            val adminViewer = h.resolve(users.byId(1)!!, Users.sha256(users.issue(1, "Admin")))
            h.edit(adminViewer, UserEdit(member.name, id = member.id, name = "TV User", pin = "1234"))
            val rawToken = users.issue(member.id, "Living Room TV")
            val digest = Users.sha256(rawToken)
            catalog.connection.prepareStatement("INSERT INTO video_only_tokens(digest) VALUES(?)").use {
                it.setString(1, digest)
                it.executeUpdate()
            }

            testApplication {
                application { unisonModule(config, catalog, scanner, sync, users, stats, lists, {}, null, video) }
                assertEquals(HttpStatusCode.OK, client.get("/api/household") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)
                assertEquals(HttpStatusCode.OK, client.get("/api/video") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/video/home") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/works") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/me/shelf") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)

                val selected = client.post("/api/household/select") {
                    header(HttpHeaders.Authorization, "Bearer $rawToken")
                    contentType(ContentType.Application.Json)
                    setBody("""{"id":${member.id},"pin":"1234"}""")
                }
                assertEquals(HttpStatusCode.OK, selected.status)
                assertEquals(HttpStatusCode.OK, client.get("/api/video/home") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/works") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/me/shelf") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)

                val signOut = client.delete("/api/me/tokens/${users.prefixOf(rawToken)}%E2%80%A6") {
                    header(HttpHeaders.Authorization, "Bearer $rawToken")
                }
                assertEquals(HttpStatusCode.OK, signOut.status)
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/video") { header(HttpHeaders.Authorization, "Bearer $rawToken") }.status)
            }
        } finally {
            video.close()
            catalog.connection.close()
            root.deleteRecursively()
        }
    }
}
