package dev.unison.server

import dev.unison.server.video.PreviewVideoBackend
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.sql.ResultSet
import java.util.UUID

@Serializable internal data class HouseholdProfile(
    val id: Long, val accountId: Long, val name: String, val avatar: String,
    val locked: Boolean, val primary: Boolean, val policy: HouseholdPolicy
)
@Serializable internal data class HouseholdView(
    val accountId: Long, val activeId: Long, val remember: Boolean, val manager: Boolean,
    val admin: Boolean, val profiles: List<HouseholdProfile>,
    val ownAccount: Boolean = false, val canRecover: Boolean = false
)
@Serializable internal data class ProfileSelection(val id: Long, val pin: String = "", val remember: Boolean = false)
@Serializable internal data class UserEdit(
    val username: String, val id: Long = 0, val name: String = "", val role: String = "member",
    val password: String? = null, val avatar: String = "teal", val pin: String? = null,
    val policy: HouseholdPolicy = HouseholdPolicy()
)
@Serializable internal data class ManagedUser(
    val id: Long, val username: String, val name: String, val role: String, val created: Long,
    val avatar: String, val locked: Boolean, val policy: HouseholdPolicy, val hasPassword: Boolean
)
@Serializable internal data class DeviceAccess(val userIds: List<Long>)
@Serializable private data class Recovery(val password: String, val pin: String)
@Serializable internal data class Screen(
    val id: String, val accountId: Long, val device: String, val lastSeen: Long,
    val activeId: Long, val current: Boolean, val streams: Int, val userIds: List<Long>
)
@Serializable internal data class HouseholdAdmin(
    val users: List<ManagedUser>, val devices: List<Screen>, val audit: List<AuditEntry>,
    val weeklyUsage: Map<Long, Int> = emptyMap()
)
internal data class Viewer(val account: User, val key: String, val generation: String, val view: HouseholdView) {
    val active get() = view.profiles.find { it.id == view.activeId }
    val accountUser get() = if (view.admin) account else account.copy(role = "member")
    val selected: User get() = active?.takeUnless { it.primary }?.let {
        User(it.id, it.name, "member", 0)
    } ?: accountUser
}
private val ManagerKey = AttributeKey<Household>("householdManager")
internal fun ApplicationCall.stillSelected(): Boolean =
    attributes.getOrNull(ManagerKey)?.current(viewer) ?: true
private val ViewerKey = AttributeKey<Viewer>("household")
private val ApplicationCall.viewer get() = attributes[ViewerKey]
internal val ApplicationCall.deviceOwnerId get() = attributes.getOrNull(ViewerKey)?.account?.id ?: user.id
internal val ApplicationCall.canManageDevices get() = attributes.getOrNull(ViewerKey)?.view?.ownAccount != false
internal val ApplicationCall.policy get() = attributes.getOrNull(ViewerKey)?.active?.policy ?: HouseholdPolicy()
internal val ApplicationCall.deviceKey get() = attributes.getOrNull(ViewerKey)?.key ?: Users.sha256(attributes[TokenKey])
internal val ApplicationCall.playbackKey get() = attributes.getOrNull(ViewerKey)?.generation ?: deviceKey
internal val ApplicationCall.profileAvatar get() = attributes.getOrNull(ViewerKey)?.active?.avatar ?: "teal"

/** Each user owns one identity across all libraries. A token identifies a device and its
 * original sign-in, never a second person's data. Extra users are granted per token. */
internal class Household(private val users: Users, private val backend: PreviewVideoBackend? = null) {
    private val db = users.connection
    private fun exec(sql: String, vararg args: Any?) = db.prepareStatement(sql).use { p ->
        args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
        p.executeUpdate()
    }
    private fun <T> rows(sql: String, vararg args: Any?, read: (ResultSet) -> T) = db.prepareStatement(sql).use { p ->
        args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
        p.executeQuery().use { r -> buildList { while (r.next()) add(read(r)) } }
    }
    private fun random() = UUID.randomUUID().toString()
    private fun <T> transaction(block: () -> T): T {
        check(db.autoCommit)
        db.autoCommit = false
        try {
            val result = block()
            db.commit()
            return result
        } catch (e: Throwable) {
            db.rollback()
            throw e
        } finally { db.autoCommit = true }
    }
    init {
        synchronized(db) {
            transaction {
                exec("""CREATE TABLE IF NOT EXISTS household_devices(
                    digest TEXT PRIMARY KEY REFERENCES tokens(token) ON DELETE CASCADE,
                    handle TEXT UNIQUE NOT NULL, active INTEGER NOT NULL, remember INTEGER NOT NULL, generation TEXT NOT NULL)""")
                exec("""CREATE TABLE IF NOT EXISTS device_users(
                    digest TEXT NOT NULL REFERENCES household_devices(digest) ON DELETE CASCADE,
                    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    PRIMARY KEY(digest,user_id))""")
                if (rows("SELECT 1 FROM pragma_table_info('users') WHERE name='view_policy'") { true }.isEmpty()) migrate()
            }
            exec("CREATE TABLE IF NOT EXISTS video_only_tokens(digest TEXT PRIMARY KEY REFERENCES tokens(token) ON DELETE CASCADE)")
            users.onDeviceRevoked = { backend?.revokeDevice(it) }
            users.onAllDevicesRevoked = { id, except ->
                invalidate(id, except)
                if (except.isEmpty()) exec("DELETE FROM device_users WHERE user_id=?",id)
                else exec("DELETE FROM device_users WHERE user_id=? AND digest!=?",id,except)
            }
            users.onRoleChanged = { id, role ->
                val policy = policyFor(id) ?: HouseholdPolicy()
                exec("UPDATE users SET view_policy=? WHERE id=?",
                    Json.encodeToString(policy.copy(approve=role == "admin")),id)
                invalidate(id)
            }
        }
    }

    private fun migrate() {
        for (column in listOf("display_name","avatar","view_policy","pin_salt","pin_verifier"))
            exec("ALTER TABLE users ADD COLUMN $column TEXT NOT NULL DEFAULT ''")
        val legacy = rows("SELECT 1 FROM sqlite_master WHERE type='table' AND name='household_profiles'") { true }.isNotEmpty()
        if (legacy) {
            // Keep the original video IDs, even for former secondary profiles. No cross-store
            // remapping of progress, tickets, quota charges or notifications is needed.
            val extra = rows("SELECT id,name FROM household_profiles WHERE id!=owner ORDER BY id DESC") {
                it.getLong(1) to it.getString(2)
            }
            for ((id, name) in extra) {
                require(id < 0 && users.byId(id) == null) { "Conflicting legacy identity" }
                val stem = name.trim().take(30).takeIf { it.length >= 2 } ?: "viewer"
                var login = stem
                var n = 1
                while (users.byName(login) != null) login = "$stem-${n++}"
                // No inherited password. An admin assigns a login password or shares an authorized device.
                exec("INSERT INTO users(id,name,created) VALUES(?,?,?)",id,login,System.currentTimeMillis())
            }
            exec("""UPDATE users SET (display_name,avatar,view_policy,pin_salt,pin_verifier)=
                (SELECT name,avatar,policy,salt,verifier FROM household_profiles WHERE id=users.id)
                WHERE id IN (SELECT id FROM household_profiles)""")
            exec("UPDATE household_devices SET active=0,remember=0,generation=lower(hex(randomblob(16))) WHERE active<0")
            exec("DROP TABLE household_profiles")
            exec("DROP TABLE IF EXISTS household_sequence")
        }
        for (u in users.all()) {
            if (rows("SELECT 1 FROM users WHERE id=? AND view_policy=''",u.id) { true }.isEmpty()) continue
            val pref = backend?.profiles?.get(u.id,u.name)
            exec("UPDATE users SET display_name=?,avatar=?,view_policy=? WHERE id=?",
                pref?.profileName ?: u.name,pref?.avatar ?: "teal",Json.encodeToString(HouseholdPolicy(approve=u.role=="admin")),u.id)
        }
    }
    private fun decodePolicy(json: String, role: String): HouseholdPolicy =
        if (json.isEmpty()) HouseholdPolicy(approve=role=="admin") else Json.decodeFromString<HouseholdPolicy>(json)
    fun policyFor(id: Long): HouseholdPolicy? = synchronized(db) {
        rows("SELECT view_policy,role FROM users WHERE id=?",id) { decodePolicy(it.getString(1),it.getString(2)) }.singleOrNull()
    }
    private fun readUser(r: ResultSet) = ManagedUser(r.getLong("id"), r.getString("name"),
        r.getString("display_name").ifBlank { r.getString("name") },r.getString("role"),r.getLong("created"),
        r.getString("avatar").ifBlank { "teal" },r.getBoolean("locked"),
        decodePolicy(r.getString("view_policy"),r.getString("role")),r.getBoolean("has_password"))
    private val fields = """SELECT id,name,display_name,role,created,avatar,view_policy,
        pin_verifier!='' AS locked,hash!='' AS has_password FROM users"""
    private fun roster(owner: Long, key: String) = rows(
        "$fields WHERE id=? OR id IN (SELECT user_id FROM device_users WHERE digest=?) ORDER BY id!=?,name COLLATE NOCASE",
        owner,key,owner,read=::readUser).map {
        HouseholdProfile(it.id,it.id,it.name,it.avatar,it.locked,it.id==owner,
            if (it.id != owner && it.role == "admin") it.policy.copy(approve=false) else it.policy)
    }
    private fun authorize(ok: Boolean) { if (!ok) throw Forbidden("This user cannot do that") }
    fun resolve(account: User, key: String): Viewer = synchronized(db) {
        authorize(rows("SELECT 1 FROM tokens WHERE token=? AND user=?", key,account.id) { true }.isNotEmpty())
        val limited = rows("SELECT 1 FROM video_only_tokens WHERE digest=?",key) { true }.isNotEmpty()
        val profiles = roster(account.id,key).map {
            if (limited) it.copy(policy=it.policy.copy(approve=false)) else it
        }
        val defaultId = profiles.singleOrNull()?.takeUnless { it.locked }?.id ?: 0L
        exec("INSERT OR IGNORE INTO household_devices VALUES(?,?,?,0,?)",key,random(),defaultId,random())
        val (id, remember, generation) = rows("SELECT active,remember,generation FROM household_devices WHERE digest=?",key) {
            Triple(it.getLong(1),it.getBoolean(2),it.getString(3))
        }.single()
        val active = profiles.find { it.id == id }
        // A viewer can keep their own login secure without being able to change profile rules.
        val ownAccount = !limited && active?.primary == true && !active.policy.restricted
        val admin = ownAccount && account.role == "admin"
        Viewer(account,key,generation,HouseholdView(account.id,active?.id ?: 0,remember,
            manager = admin, admin = admin, profiles = profiles, ownAccount = ownAccount,
            canRecover = !limited && account.role == "admin" && (admin || active == null)))
    }
    fun current(v: Viewer) = synchronized(db) {
        try { checkFresh(v); true } catch (_: Forbidden) { false }
    }
    private fun checkFresh(v: Viewer) {
        authorize(users.byId(v.account.id)?.role == v.account.role &&
            rows("SELECT generation FROM household_devices JOIN tokens ON token=digest WHERE digest=?",v.key) { it.getString(1) }.singleOrNull() == v.generation)
    }
    private fun rotate(key: String, id: Long = 0, remember: Boolean = false) {
        exec("UPDATE household_devices SET active=?,remember=?,generation=? WHERE digest=?",id,remember,random(),key)
        backend?.revokeDevice(key)
    }
    private fun audit(v: Viewer, action: String, detail: String) = users.audit(v.account.name, "household $action", "", detail)
    fun select(v: Viewer, request: ProfileSelection): HouseholdView {
        val pinPair = synchronized(db) {
            checkFresh(v)
            if (request.id == 0L) null else rows(
                """SELECT pin_salt,pin_verifier FROM users WHERE id=? AND
                    (id=? OR id IN (SELECT user_id FROM device_users WHERE digest=?))""",
                request.id, v.account.id, v.key,
            ) { it.getString(1) to it.getString(2) }.singleOrNull() ?: throw Forbidden("User unavailable on this device")
        }
        if (pinPair != null && pinPair.second.isNotBlank()) {
            val throttle = "profile:" + request.id
            if (users.throttle.blocked(throttle) != null) throw Forbidden("Too many attempts. Try again later.")
            if (!validPin(request.pin) || !Users.constantEquals(Users.hash(request.pin, pinPair.first), pinPair.second)) {
                users.throttle.fail(throttle)
                audit(v, "PIN refused", request.id.toString())
                throw Forbidden("Incorrect PIN")
            }
            users.throttle.clear(throttle)
        }
        return synchronized(db) {
            checkFresh(v)
            if (request.id != 0L) {
                val currentPin = rows(
                    """SELECT pin_salt,pin_verifier FROM users WHERE id=? AND
                        (id=? OR id IN (SELECT user_id FROM device_users WHERE digest=?))""",
                    request.id, v.account.id, v.key,
                ) { it.getString(1) to it.getString(2) }.singleOrNull() ?: throw Forbidden("User unavailable on this device")
                if (currentPin.second.isNotBlank() && currentPin != pinPair) throw Forbidden("Incorrect PIN")
            }
            rotate(v.key, request.id, request.id != 0L && request.remember)
            audit(v, "selected", request.id.toString())
            resolve(v.account, v.key).view
        }
    }
    private fun validPin(pin: String) = pin.matches(Regex("[0-9]{4,8}"))
    private fun hashPin(pin: String): Pair<String, String> {
        require(pin.isEmpty() || validPin(pin)) { "Choose a PIN of 4 to 8 digits" }
        val salt = random()
        return salt to if (pin.isEmpty()) "" else Users.hash(pin, salt)
    }
    private fun setPinHash(id: Long, saltAndVerifier: Pair<String, String>) {
        exec("UPDATE users SET pin_salt=?,pin_verifier=? WHERE id=?", saltAndVerifier.first, saltAndVerifier.second, id)
        users.throttle.clear("profile:$id")
    }
    private fun invalidate(id: Long, except: String = "") {
        rows("SELECT digest FROM household_devices WHERE active=? AND digest!=?",id,except) { it.getString(1) }.forEach { rotate(it) }
    }
    fun recover(v: Viewer, password: String, pin: String): HouseholdView {
        synchronized(db) {
            checkFresh(v)
            authorize(v.view.canRecover)
        }
        val key = "password:" + v.account.id
        if (users.throttle.blocked(key) != null) throw Forbidden("Too many attempts. Try again later.")
        if (!users.checkPassword(v.account.id, password)) {
            users.throttle.fail(key)
            audit(v, "recovery refused", "")
            throw Forbidden("Incorrect account password")
        }
        require(validPin(pin)) { "Choose a PIN of 4 to 8 digits" }
        users.throttle.clear(key)
        val hashedPin = hashPin(pin)
        return synchronized(db) {
            checkFresh(v)
            authorize(v.view.canRecover)
            setPinHash(v.account.id, hashedPin)
            invalidate(v.account.id)
            audit(v, "PIN recovered", v.account.id.toString())
            resolve(v.account, v.key).view
        }
    }
    fun edit(v: Viewer, edit: UserEdit): HouseholdView {
        synchronized(db) {
            checkFresh(v)
            authorize(v.view.admin)
        }
        val username = edit.username.trim()
        require(username.length in 2..40 && username.none { it.isISOControl() }) { "Choose a username of 2–40 characters" }
        val name = edit.name.trim().ifBlank { username }
        require(name.length in 1..80 && name.none { it.isISOControl() }) { "Choose a display name" }
        require(edit.avatar in setOf("teal","sunset","violet","ocean","forest","rose")) { "Unknown avatar" }
        val policy = edit.policy
        policy.validate()
        require(edit.role in setOf("admin","member"))
        require(edit.role != "admin" || !policy.restricted) { "Admin users must be unrestricted" }
        require(edit.id != v.account.id || (edit.role == "admin" && edit.password.isNullOrEmpty())) {
            "Use Account for your own password and another admin for role changes"
        }
        require(edit.pin.isNullOrEmpty() || validPin(edit.pin)) { "Choose a PIN of 4 to 8 digits" }
        val password = edit.password?.takeIf { it.isNotEmpty() }
        if (edit.id == 0L || password != null) require((password?.length ?: 0) >= Users.MIN_PASSWORD) {
            "A password is at least 8 characters"
        }
        val hashedPassword = password?.let { users.hashPassword(it) }
        val hashedPin = edit.pin?.let { hashPin(it) }
        return synchronized(db) {
            checkFresh(v)
            authorize(v.view.admin)
            val existing = if (edit.id == 0L) null else requireNotNull(users.byId(edit.id)) { "Unknown user" }
            require(users.byName(username)?.id.let { it == null || it == edit.id }) { "That username is taken" }
            require(edit.id != 1L || username == existing?.name) { "The built-in admin keeps its login" }
            if (existing != null && !policy.kids) {
                val pinned = edit.pin?.isNotEmpty() ?: rows("SELECT pin_verifier!='' FROM users WHERE id=?",edit.id) { it.getBoolean(1) }.single()
                require(pinned || rows("""SELECT 1 FROM device_users d JOIN tokens t ON t.token=d.digest
                    WHERE d.user_id=? OR t.user=? LIMIT 1""",edit.id,edit.id) { true }.isEmpty()) {
                    "Set a PIN for shared devices or remove sharing first"
                }
            }
            transaction {
                val id = existing?.id ?: users.createWithHash(username,requireNotNull(hashedPassword),edit.role).id
                if (existing != null && edit.role != existing.role) users.setRole(id,edit.role)
                if (existing != null && hashedPassword != null) users.setPasswordWithHash(id,hashedPassword)
                exec("UPDATE users SET name=?,display_name=?,avatar=?,view_policy=? WHERE id=?",
                    username,name,edit.avatar,Json.encodeToString(policy),id)
                hashedPin?.let { setPinHash(id,it) }
                invalidate(id,v.key)
                if (id == v.view.activeId) rotate(v.key,id,v.view.remember)
                audit(v,if (existing == null) "created user" else "edited user",
                    "user=$id role=${edit.role} kids=${policy.kids} weekly=${policy.weekly} approve=${policy.approve} PIN changed=${edit.pin != null}")
            }
            resolve(v.account,v.key).view
        }
    }

    fun share(v: Viewer, handle: String, access: DeviceAccess): HouseholdView = synchronized(db) {
        checkFresh(v)
        authorize(v.view.admin)
        val (key,owner) = rows("SELECT digest,user FROM household_devices JOIN tokens ON digest=token WHERE handle=?",handle) {
            it.getString(1) to it.getLong(2)
        }.singleOrNull() ?: throw Forbidden("Unknown device")
        val ids = access.userIds.distinct()
        require(owner !in ids && ids.size <= 100) { "Choose additional users only" }
        if (ids.isNotEmpty()) for (id in ids + owner) {
            val u = requireNotNull(rows("$fields WHERE id=?",id,read=::readUser).singleOrNull()) { "Unknown user" }
            require(u.locked || u.policy.kids) { "Set a PIN for every adult on a shared device first" }
        }
        transaction {
            exec("DELETE FROM device_users WHERE digest=?",key)
            ids.forEach { exec("INSERT INTO device_users(digest,user_id) VALUES(?,?)",key,it) }
            rotate(key)
            audit(v,"updated device sharing","owner=$owner additional users=${ids.joinToString()}")
        }
        resolve(v.account,v.key).view
    }
    fun admin(v: Viewer): HouseholdAdmin = synchronized(db) {
        checkFresh(v)
        authorize(v.view.admin)
        val accounts = rows("$fields ORDER BY name COLLATE NOCASE",read=::readUser)
        val grants = rows("SELECT digest,user_id FROM device_users ORDER BY user_id") { it.getString(1) to it.getLong(2) }
            .groupBy({ it.first }, { it.second })
        val tokens = rows("SELECT token,user FROM tokens WHERE NOT EXISTS(SELECT 1 FROM household_devices WHERE digest=token)") {
            it.getString(1) to it.getLong(2)
        }
        for ((key,id) in tokens) users.byId(id)?.let { resolve(it,key) }
        val screens = rows("""SELECT handle,user,device,last_seen,active,digest FROM tokens
            JOIN household_devices ON digest=token ORDER BY last_seen DESC""") {
            val key = it.getString(6)
            Screen(it.getString(1),it.getLong(2),it.getString(3),it.getLong(4),it.getLong(5),
                key == v.key,backend?.deviceStreams(key) ?: 0,grants[key].orEmpty())
        }
        HouseholdAdmin(accounts,screens,users.auditLog(150).filter { it.action.startsWith("household ") })
    }
    fun clearHistory(v: Viewer, id: Long, store: dev.unison.server.video.VideoStore) = synchronized(db) {
        checkFresh(v)
        authorize(v.view.admin && policyFor(id) != null)
        invalidate(id, v.key)
        if (v.view.activeId == id) rotate(v.key,id,v.view.remember)
        store.clearViewingHistory(id)
        audit(v,"cleared viewing history","user=$id")
    }
    fun revoke(v: Viewer, handle: String) = synchronized(db) {
        checkFresh(v)
        authorize(v.view.admin)
        val key = rows("SELECT digest FROM household_devices WHERE handle=?",handle) { it.getString(1) }.singleOrNull()
            ?: throw Forbidden("Unknown device")
        exec("DELETE FROM tokens WHERE token=?",key)
        backend?.revokeDevice(key)
        audit(v,"revoked device",handle)
    }
    fun bind(call: ApplicationCall, account: User, path: String): User {
        val v = resolve(account,Users.sha256(call.attributes[TokenKey]))
        val limited = synchronized(db) { rows("SELECT 1 FROM video_only_tokens WHERE digest=?",v.key) { true }.isNotEmpty() }
        val selfToken = path.startsWith("/api/me/tokens/") &&
            path.removePrefix("/api/me/tokens/").trimEnd('…') == users.prefixOf(call.attributes[TokenKey])
        if (limited && !path.startsWith("/api/video/") &&
            path !in setOf("/api/video","/api/me","/api/household","/api/household/select","/api/me/cookie") &&
            !selfToken)
            throw Forbidden("Video device session")
        call.attributes.put(ViewerKey,v)
        call.attributes.put(ManagerKey,this)
        if (path.startsWith("/api/household") || path.startsWith("/api/video")) {
            call.response.header(HttpHeaders.CacheControl,"private, no-store")
        }
        if (path.startsWith("/api/video/")) {
            val p = v.active ?: throw Forbidden("Choose a user first")
            return v.selected.copy(name=p.name)
        }
        if (!v.view.ownAccount && (path == "/api/me/password" || (path.startsWith("/api/me/tokens/") && !selfToken)))
            throw Forbidden("Choose the primary profile first")
        if (v.active == null && path != "/api/video" && !path.startsWith("/api/household") &&
            path !in setOf("/api/me","/api/me/cookie") && !path.startsWith("/api/me/tokens/"))
            throw Forbidden("Choose a user first")
        return v.selected
    }
}

internal fun Route.householdRoutes(h: Household, video: VideoService) {
    route("/household") {
        get { call.respond(call.viewer.view) }
        post("/select") { call.respond(h.select(call.viewer,call.receive())) }
        post("/users") { call.respond(h.edit(call.viewer,call.receive())) }
        post("/profiles") { throw Forbidden("Manage people in Settings → Users") }
        put("/devices/{id}") {
            call.respond(h.share(call.viewer,call.parameters["id"].orEmpty(),call.receive()))
        }
        post("/recover") {
            val body = call.receive<Recovery>()
            call.respond(h.recover(call.viewer,body.password,body.pin))
        }
        get("/admin") {
            val snapshot = h.admin(call.viewer)
            call.respond(snapshot.copy(weeklyUsage = video.acquisition?.desk?.weeklyUsage().orEmpty()))
        }
        delete("/users/{id}/history") {
            val id = requireNotNull(call.parameters["id"]?.toLongOrNull())
            h.clearHistory(call.viewer,id,video.store)
            call.respond(Message("Viewing history cleared"))
        }
        delete("/devices/{id}") {
            h.revoke(call.viewer,call.parameters["id"].orEmpty())
            call.respond(Message("Device signed out"))
        }
    }
}
