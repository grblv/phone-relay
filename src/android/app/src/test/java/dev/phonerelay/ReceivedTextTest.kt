package dev.phonerelay

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.DirectEncrypter
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.util.Base64URL
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec

/** A text's way through the real platform, encrypted storage, notification and screen, against an in-process receiver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceivedTextTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val file = File(context.noBackupFilesDir, "received-texts")
    private val waiting = linkedMapOf<String, Pair<String, String>>()
    private val opened = mutableListOf<ActivityController<*>>()
    private val platform get() = MirroringRuntime.get(context).platform

    @Before
    fun setUp() {
        SoftwareKeyStore.install()
        SoftwareKeyStore.entries["phone-relay-notification-checkpoint"] =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        SoftwareKeyStore.entries["phone-relay-notification-identity-phone"] = SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions(
            "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/dev.phonerelay.MirroringNotificationListener",
        )
        MirroringRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        platform.enabled = true
        pair()
    }

    @After
    fun tearDown() {
        opened.forEach { it.pause().stop().destroy() }
        platform.enabled = false
    }

    private fun pair(revoking: String? = null) {
        pairBrowsers(context, mapOf("laptop" to "Work laptop", "desktop" to null), revoking = revoking)
        runBlocking { platform.pairing() }
        val session = ReceiverConnections.current!!
        ReceiverConnections.current = { path, body ->
            when {
                path == "/api/mirroring/texts/collected" -> {
                    val ids = JSONObject(JWSObject.parse(JSONObject(body).getString("jws")).payload.toString()).getJSONArray("ids")
                    for (index in 0 until ids.length()) waiting.remove(ids.getString(index))
                    JSONObject()
                }
                path.startsWith("/api/mirroring/texts/") ->
                    JSONObject().put("jwe", waiting.getValue(path.substringAfterLast('/')).second)
                path == "/api/mirroring/texts" ->
                    JSONObject().put("version", "v").put(
                        "texts",
                        JSONArray(waiting.map { JSONObject().put("id", it.key).put("browserId", it.value.first) }),
                    )
                else -> session(path, body)
            }
        }
    }

    private fun key(browserId: String) =
        javax.crypto.Mac.getInstance("HmacSHA256").apply { init(SoftwareKeyStore.entries["phone-relay-notification-identity-phone"]) }
            .doFinal("text-key:$browserId".toByteArray())

    private fun receive(
        id: String,
        text: String,
        browserId: String = "laptop",
        sentAt: Long = System.currentTimeMillis(),
    ) {
        val content =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "text-to-phone")
                .put("origin", "https://$RECEIVER_HOST").put("owner", "owner").put("installation", "phone")
                .put("browserId", browserId).put("id", id).put("text", text).put("sentAt", sentAt)
        val header = JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).keyID(browserId).build()
        waiting[id] =
            browserId to JWEObject(header, Payload(content.toString())).apply { encrypt(DirectEncrypter(key(browserId))) }.serialize()
        collect()
    }

    private fun collect() =
        BrowserRequests(carriedOutMutes(context), newPorts = { platform.browserRequestPorts {} }, turnOff = {}, sync = {}).collectOnce()

    private fun listed() = runBlocking { platform.receivedTexts().map { it.text } }

    private fun notified() = manager.activeNotifications.map { it.tag }.toSet()

    private fun notification(id: String): Notification = manager.activeNotifications.single { it.tag == id }.notification

    private fun lock() {
        PairingIdentityStore(context).run { save(read()!!.put(PairingProtocol.SIGNS_WHILE_LOCKED, true)) }
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)
    }

    private fun settle() =
        repeat(20) {
            Thread.sleep(10)
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }

    @Test
    fun aScreenThatGoesOffAndOnWithoutLockingKeepsWaitingForTexts() {
        val asked = AtomicInteger()
        val receiver = ReceiverConnections.current!!
        ReceiverConnections.current = { path, body ->
            if (path == "/api/mirroring/texts") asked.incrementAndGet()
            receiver(path, body)
        }
        val power = shadowOf(context.getSystemService(PowerManager::class.java))

        /** Lets [seconds] pass, and reports whether the phone asked for texts meanwhile. */
        fun asksWithin(seconds: Long): Boolean {
            val before = asked.get()
            repeat(seconds.toInt()) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                Thread.sleep(20)
            }
            return asked.get() > before
        }
        platform.syncOnlyWhileUnlocked = true
        power.setIsInteractive(true)
        MirroringRuntime.get(context).changed()
        assertTrue(asksWithin(10))
        power.setIsInteractive(false)
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        asksWithin(1)
        assertFalse(asksWithin(10))
        // Android announces no unlock, as the phone never locked.
        power.setIsInteractive(true)
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        assertTrue(asksWithin(10))
    }

    @Test
    fun aReceivedTextIsSavedEncryptedNotifiedAndAcknowledged() {
        receive("a", "Buy milk")
        assertEquals(emptySet<String>(), waiting.keys)
        assertEquals(listOf("Buy milk"), listed())
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("Buy milk"))
        val shown = notification("a")
        assertEquals("From Work laptop", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Buy milk", shown.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(listOf("Copy"), shown.actions.map { it.title.toString() })
        assertEquals(Notification.VISIBILITY_SECRET, shown.visibility)
    }

    @Test
    fun aTextShowsTheNameItsBrowserHasWhenItArrivesNotWhenTheRequestBegan() {
        val receiver = ReceiverConnections.current!!
        ReceiverConnections.current = { path, body ->
            if (path == "/api/mirroring/texts") {
                PairingIdentityStore(context).run {
                    save(read()!!.put(PairingProtocol.BROWSER_NAMES, JSONObject().put("laptop", "Home laptop")))
                }
            }
            receiver(path, body)
        }
        receive("a", "Buy milk")
        assertEquals("From Home laptop", notification("a").extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun aTextOlderThanADayIsErasedFromTheDiskByACollectionAndByAnAppStart() {
        val store = NotificationCheckpointStore(context, receivedTextFile(context))
        val sent = System.currentTimeMillis() - ReceivedText.LIFETIME_MILLIS

        fun keepOldText() {
            ReceivedTexts(store) { sent }.add(ReceivedText("old", "Old words", "laptop", sent))
            assertTrue(store.read().toString().contains("Old words"))
        }
        keepOldText()
        collect()
        assertFalse(store.read().toString().contains("Old words"))

        keepOldText()
        MirroringRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        MirroringRuntime.get(context)
        waitFor("the old text to go") { !store.read().toString().contains("Old words") }
    }

    @Test
    fun aTextArrivingOnALockedPhoneShowsThatOneArrivedButNotItsWordsUntilTheUnlock() {
        lock()
        receive("a", "The code is 4821")
        val line = manager.activeNotifications.single { it.tag == null }.notification
        assertEquals("Text from your dashboard", line.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(Notification.VISIBILITY_PUBLIC, line.visibility)
        assertFalse(line.extras.keySet().any { line.extras.get(it).toString().contains("4821") })
        // The line is what vibrates, so the owner sees why.
        assertEquals(Notification.GROUP_ALERT_ALL, line.groupAlertBehavior)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, notification("a").groupAlertBehavior)
        assertEquals(Notification.VISIBILITY_SECRET, notification("a").visibility)

        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(setOf<String?>("a"), notified())
    }

    @Test
    fun turningMirroringOffWhileLockedClearsTheLineToo() {
        lock()
        receive("a", "A")
        platform.enabled = false
        assertEquals(emptySet<String?>(), notified())
    }

    @Test
    fun copyPutsTheExactTextOnTheClipboardAndClearsOnlyTheNotification() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        receive("a", " Buy milk\n")
        receive("b", "Eggs")
        assertNull(clipboard.primaryClip)
        press(notification("a").actions.single())
        assertEquals(" Buy milk\n", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertEquals(setOf("b"), notified())
        assertEquals(2, listed().size)
    }

    @Test
    fun openOpensTheFirstWebLink() {
        receive("a", "See https://example.com/a_(b), or http://example.org.")
        val open = notification("a").actions.single { it.title == "Open" }
        // Anything may open a link on a phone with a browser.
        shadowOf(context).checkActivities(false)
        press(open)
        val started = shadowOf(context).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(Uri.parse("https://example.com/a_(b)"), started.data)
        assertEquals(emptySet<String>(), notified())
    }

    /** Runs a notification button as Android does. */
    private fun press(action: Notification.Action) {
        val intent = shadowOf(action.actionIntent).savedIntent
        Robolectric.buildActivity(ReceivedTextActionActivity::class.java, intent).create()
    }

    @Test
    fun linksAreFoundWithoutTheSentenceAroundThem() {
        assertEquals("https://example.com/x?a=1#b", webLink("(https://example.com/x?a=1#b)."))
        assertEquals("http://example.com", webLink("http://example.com, then https://example.org"))
        assertNull(webLink("example.com javascript:alert(1) https:// ftp://example.com"))
    }

    @Test
    fun removingATextOrRevokingItsBrowserClearsItsNotificationToo() {
        receive("a", "A")
        receive("b", "B", "desktop")
        receive("c", "C")
        platform.removeReceivedText("a")
        assertEquals(setOf("b", "c"), notified())
        pair(revoking = "laptop")
        assertEquals(listOf("B"), listed())
        assertEquals(setOf("b"), notified())
    }

    @Test
    fun turningMirroringOffDeletesTheTextsAndTheirNotifications() {
        receive("a", "A")
        platform.enabled = false
        assertFalse(file.exists())
        assertEquals(emptySet<String>(), notified())
    }

    @Test
    fun disconnectingThePhoneDeletesTheTextsAndTheirNotifications() {
        receive("a", "A")
        PhoneResetStore(context).run {
            begin { }
            finishLocal()
        }
        assertFalse(file.exists())
        assertEquals(emptySet<String>(), notified())
    }

    @Test
    fun eachBrowserGetsItsOwnKeyInsideTheDetailsOnlyItCanOpen() {
        val browsers = listOf("laptop", "desktop").associateWith { ECKeyGenerator(Curve.P_256).keyID(it).generate() }
        val context =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "o").put("owner", "owner")
                .put("installation", "phone").put("epoch", 1).put("revision", 1)
        val recipients =
            JSONArray(
                browsers.map { (id, key) ->
                    JSONObject().put("browserId", id).put("publicKey", JSONObject(key.toPublicJWK().toJSONString()))
                },
            )
        val signing = ECKeyGenerator(Curve.P_256).keyID("phone").generate().toECPrivateKey()
        lateinit var manifest: JSONObject
        runBlocking {
            NotificationPublication().publish(context, recipients, emptyList(), "synced", signing, 0, { "key of $it" }) { _, body ->
                manifest = JSONObject(JWSObject.parse(body.getString("jws")).payload.toString())
                JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1)
            }
        }
        val details = manifest.getJSONArray("details")
        for (index in 0 until details.length()) {
            val envelope = details.getJSONObject(index)
            val id = envelope.getString("browserId")
            val opened = JWEObject.parse(envelope.getString("jwe")).apply { decrypt(ECDHDecrypter(browsers.getValue(id))) }
            assertEquals("key of $id", JSONObject(opened.payload.toString()).getString("textKey"))
        }
        assertNotEquals(Base64URL.encode(key("laptop")), Base64URL.encode(key("desktop")))
    }

    private fun open(intent: Intent = Intent(context, PushTextActivity::class.java)): PushTextActivity {
        val controller = Robolectric.buildActivity(PushTextActivity::class.java, intent).setup()
        opened.add(controller)
        settle()
        return controller.get()
    }

    private val PushTextActivity.rows get() = findViewById<ViewGroup>(R.id.push_text_rows)

    private fun PushTextActivity.row(index: Int) = rows.getChildAt(index)

    private fun View.title() = findViewById<TextView>(R.id.text_body)

    @Test
    fun theChatShowsBothDirectionsWithTheNewestAtTheBottom() {
        val now = System.currentTimeMillis()
        receive("old", "Older", sentAt = now - 60_000)
        platform.pushText("From here")
        receive("new", "Newer", "desktop", now + 60_000)
        val screen = open()
        assertEquals(listOf("Older", "From here", "Newer"), (0..2).map { screen.row(it).title().text.toString() })
        val subtitle = screen.row(0).findViewById<TextView>(R.id.text_state).text.toString()
        assertTrue(subtitle, subtitle.endsWith(" · From Work laptop (laptop)"))
        assertEquals(View.GONE, screen.row(1).findViewById<View>(R.id.text_copy).visibility)
        screen.row(0).findViewById<Button>(R.id.text_copy).performClick()
        assertEquals("Older", context.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString())
        screen.row(2).findViewById<Button>(R.id.text_remove).performClick()
        settle()
        assertEquals(listOf("Older"), listed())
        assertEquals(setOf("old"), notified())
    }

    @Test
    fun theTappedNotificationOpensItsTextInFull() {
        receive("a", "A\nB\nC\nD\nE\nF\nG")
        receive("b", "1\n2\n3\n4\n5\n6\n7")
        val screen = open(shadowOf(notification("a").contentIntent).savedIntent)
        val lines = (0..1).associate { screen.row(it).title().text.toString() to screen.row(it).title().maxLines }
        assertEquals(Int.MAX_VALUE, lines["A\nB\nC\nD\nE\nF\nG"])
        assertEquals(6, lines["1\n2\n3\n4\n5\n6\n7"])
    }

    private val PushTextActivity.thread get() = findViewById<View>(R.id.chat_thread)

    /** Long texts around a short one, "4", in the middle. */
    private fun receiveNine() {
        val now = System.currentTimeMillis()
        for (index in 0..8) receive("$index", if (index == 4) "Here" else "word ".repeat(400), sentAt = now - 10_000 + index)
    }

    @Test
    fun theTappedTextIsAtTheTopOfTheChatBelowCutOffOnes() {
        receiveNine()
        val screen = open(shadowOf(notification("4").contentIntent).savedIntent)
        assertEquals("Here", screen.row(4).title().text.toString())
        assertEquals(screen.row(4).top, screen.thread.scrollY)
    }

    @Test
    fun readingJustAboveTheNewestTextIsNotInterruptedWhenTheTextsAreReadAgain() {
        receiveNine()
        val screen = open()
        assertFalse(screen.thread.canScrollVertically(1))
        val place = screen.thread.scrollY - 20
        screen.thread.scrollTo(0, place)
        opened.last().pause().stop().start().resume()
        settle()
        assertEquals(place, screen.thread.scrollY)
    }

    @Test
    fun theChatOpensOutsideTheAppsOwnTaskSoBackReturnsToTheOtherApp() {
        fun affinity(screen: Class<*>) =
            context.packageManager.getActivityInfo(android.content.ComponentName(context, screen), 0).taskAffinity
        assertNotEquals(affinity(MainActivity::class.java), affinity(PushTextActivity::class.java))
    }

    @Test
    fun aTextThatIsCutOffOffersToShowTheRestAndAShortOneDoesNot() {
        receive("long", "word ".repeat(400), sentAt = System.currentTimeMillis() - 1_000)
        receive("short", "Milk")
        val screen = open()

        fun more(index: Int) = screen.row(index).findViewById<Button>(R.id.text_more)
        assertEquals(View.GONE, more(1).visibility)
        assertEquals("Show more", more(0).text.toString())
        assertTrue(more(0).isShown)
        more(0).performClick()
        settle()
        assertEquals(Int.MAX_VALUE, screen.row(0).title().maxLines)
        assertEquals("Show less", more(0).text.toString())
        more(0).performClick()
        settle()
        assertEquals("Show more", more(0).text.toString())
    }

    @Test
    fun theScreenSaysWhenNotificationsAreBlocked() {
        assertEquals(View.GONE, open().findViewById<View>(R.id.push_text_blocked).visibility)
        shadowOf(manager).setNotificationsEnabled(false)
        receive("a", "A")
        val screen = open()
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.push_text_blocked).visibility)
        assertEquals(1, screen.rows.childCount)
        screen.findViewById<Button>(R.id.push_text_allow).performClick()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(screen).nextStartedActivity.action)
    }
}
