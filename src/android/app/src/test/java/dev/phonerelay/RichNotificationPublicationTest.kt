package dev.phonerelay

import android.app.Notification
import android.app.Person
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Framework extraction fixtures plus one explicitly normalized Unicode stress record; no device observation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RichNotificationPublicationTest {
    @Test
    fun completeRichFieldsAndGroupingSurviveBoundedSignedPublicationForTwoRecipients() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val appId = PairingProtocol.digest("synthetic-chat")
            val groupId = PairingProtocol.digest("synthetic-group")
            val newsId = PairingProtocol.digest("synthetic-news")
            // The chat app's records carry a real drawn icon; the news app's carry none.
            shadowOf(context.packageManager).installPackage(
                PackageInfo().apply {
                    packageName = "com.example.synthetic.chat"
                    applicationInfo = ApplicationInfo().apply { packageName = "com.example.synthetic.chat" }
                },
            )
            shadowOf(context.packageManager).setApplicationIcon(
                "com.example.synthetic.chat",
                AdaptiveIconDrawable(ColorDrawable(Color.rgb(31, 90, 150)), ColorDrawable(Color.WHITE)),
            )
            val chatIcon = NotificationAppIcons(context.packageManager).icon("com.example.synthetic.chat")
            assertTrue(chatIcon.isNotEmpty())
            val chat =
                Notification.Builder(context, "synthetic").setWhen(80).setGroup("private-group")
                    .setStyle(
                        Notification.MessagingStyle(Person.Builder().setName("Me").build()).setConversationTitle("Project chat")
                            .addMessage("First 😀", 10, Person.Builder().setName("Alice").build())
                            .addMessage("Second 🚀", 20, Person.Builder().setName("Bob").build()),
                    ).build()
            chat.extras.putCharSequence(Notification.EXTRA_TITLE, "Chat title")
            chat.extras.putCharSequence(Notification.EXTRA_TEXT, "Short chat preview")
            val duplicate =
                chat.clone().apply {
                    flags = flags or Notification.FLAG_GROUP_SUMMARY
                    `when` = 79
                }
            val distinct =
                duplicate.clone().apply {
                    `when` = 78
                    extras.putCharSequence(Notification.EXTRA_BIG_TEXT, "Distinct summary detail")
                }
            val expanded =
                Notification.Builder(context, "synthetic").setWhen(70).setContentTitle("Expanded title")
                    .setContentText("Short news preview").setStyle(
                        Notification.BigTextStyle().bigText("Complete news details 😀")
                            .setBigContentTitle("Expanded news heading").setSummaryText("Distinct news summary"),
                    ).build()
            val inbox =
                Notification.Builder(context, "synthetic").setWhen(60).setContentTitle("Inbox title")
                    .setContentText(
                        "Inbox preview",
                    ).setStyle(Notification.InboxStyle().addLine("Inbox line A").addLine("Inbox line B")).build()
            val partial = Notification.Builder(context, "synthetic").setWhen(0).setContentTitle("Title only").build()
            val sources =
                listOf(
                    AndroidNotificationContent.read(chat, "rich-message", "Synthetic chat", appId, groupId).copy(appIcon = chatIcon),
                    AndroidNotificationContent.read(duplicate, "rich-duplicate", "Synthetic chat", appId, groupId)
                        .copy(appIcon = chatIcon),
                    AndroidNotificationContent.read(distinct, "rich-distinct", "Synthetic chat", appId, groupId)
                        .copy(appIcon = chatIcon),
                    AndroidNotificationContent.read(expanded, "rich-expanded", "Synthetic news", newsId, null),
                    AndroidNotificationContent.read(inbox, "rich-inbox", "Synthetic news", newsId, null),
                    AndroidNotificationContent.read(partial, "rich-partial", "Synthetic news", newsId, null),
                    AndroidNotificationContent.read(
                        Notification().apply { `when` = 0 },
                        "rich-unavailable",
                        "Synthetic news",
                        newsId,
                        null,
                    ),
                    // Normalized load injection, not a claim that Android exposes this maximum payload through a builder.
                    MirroringSource(
                        "rich-bounded", "🛰", "📬", "😀".repeat(15_970), 50,
                        expandedText = "Expanded", sender = "Sender", conversation = "Thread",
                        lines =
                            listOf(
                                "🚀".repeat(10),
                            ),
                        appId = "bounded-app",
                    ),
                )
            val phone = ECKeyGenerator(Curve.P_256).keyID("test-phone").generate()
            val browsers = listOf("test-browser", "second-browser").map { ECKeyGenerator(Curve.P_256).keyID(it).generate() }
            val recipients =
                JSONArray(
                    browsers.map { JSONObject().put("browserId", it.keyID).put("publicKey", JSONObject(it.toPublicJWK().toJSONString())) },
                )
            val sent = JSONArray()
            var manifest = ""
            val platform =
                object : MirroringPlatform {
                    override var enabled = true
                    override var cleanup: MirroringCleanup? = null
                    override var excludedPackages = emptySet<String>()
                    override var skipSilentNotifications = false

                    override fun installedApps() = emptyList<InstalledMirroringApp>()

                    override fun resetFinished() = true

                    override fun hasAccess() = true

                    override fun listenerConnected() = true

                    override suspend fun pairing() = MirroringPairing(true)

                    override suspend fun activeNotifications(filter: MirroringFilter) = MirroringObservation(sources)

                    override suspend fun pushedTexts() =
                        listOf(
                            PushedText("rich-pushed", "Read https://example.com/pushed 😀", 40),
                            PushedText("rich-chosen", "Chosen for this browser", 35, browserId = "test-browser"),
                            PushedText("rich-elsewhere", "Chosen for the second browser", 30, browserId = "second-browser"),
                        )

                    override suspend fun publish(
                        records: List<MirroringSource>,
                        state: String,
                        omitted: Int,
                        pairing: MirroringPairing?,
                        isCurrent: () -> Boolean,
                    ): Long =
                        NotificationPublication().publish(
                            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                                .put("owner", "configured-owner").put("installation", "test-phone").put("epoch", 2).put("revision", 1),
                            recipients,
                            records,
                            state,
                            phone.toECPrivateKey(),
                            omitted,
                        ) { path, body ->
                            assertTrue(isCurrent())
                            assertTrue(body.toString().toByteArray(Charsets.UTF_8).size <= 524_288)
                            val signed = JWSObject.parse(body.getString("jws"))
                            assertTrue(signed.verify(ECDSAVerifier(phone.toECPublicKey())))
                            val clear = JSONObject(signed.payload.toString())
                            for (value in listOf(
                                "Synthetic chat",
                                "Project chat",
                                "Alice",
                                "private-group",
                                appId,
                                groupId,
                                chatIcon,
                                "pushed 😀",
                                "Chosen for",
                            )) {
                                assertFalse(clear.toString().contains(value))
                            }
                            if (path.endsWith("/records")) {
                                sent.put(body.getString("jws"))
                                val expected = records.single { it.id == clear.getString("id") }
                                for ((index, browser) in browsers.withIndex()) {
                                    val encrypted = JWEObject.parse(clear.getJSONArray("envelopes").getJSONObject(index).getString("jwe"))
                                    encrypted.decrypt(ECDHDecrypter(browser.toECPrivateKey()))
                                    val content = JSONObject(encrypted.payload.toString())
                                    val elsewhere = expected.browserId != null && expected.browserId != browser.keyID
                                    assertEquals(elsewhere, content.optBoolean("otherBrowser"))
                                    assertEquals(if (elsewhere) "" else expected.body, content.getString("body"))
                                    assertEquals(expected.expandedText, content.getString("expandedText"))
                                    assertEquals(expected.expandedTitle, content.getString("expandedTitle"))
                                    assertEquals(expected.summaryText, content.getString("summaryText"))
                                    assertEquals(expected.sender, content.getString("sender"))
                                    assertEquals(expected.conversation, content.getString("conversation"))
                                    assertEquals(
                                        expected.lines,
                                        (0 until content.getJSONArray("lines").length()).map {
                                            content.getJSONArray(
                                                "lines",
                                            ).getString(it)
                                        },
                                    )
                                    assertEquals(expected.appId, content.getString("appId"))
                                    assertEquals(expected.groupId, content.opt("groupId").takeUnless { it == JSONObject.NULL })
                                    assertEquals(expected.groupSummary, content.getBoolean("groupSummary"))
                                    assertEquals(expected.appIcon.isNotEmpty(), content.has("appIcon"))
                                    assertEquals(expected.appIcon, content.optString("appIcon"))
                                    if (expected.id == "rich-bounded") {
                                        assertEquals(listOf("🚀".repeat(8)), expected.lines)
                                        assertTrue(expected.truncated)
                                    }
                                }
                            } else {
                                manifest = body.getString("jws")
                            }
                            JSONObject().put("jws", body.getString("jws")).put("acceptedAt", 1234)
                        }
                }
            val mirror = NotificationMirroring(platform)
            mirror.sourceChanged()
            assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
            assertEquals(11, sent.length())
            System.getenv("RICH_INTEROP_FILE")?.let {
                File(it).writeText(
                    JSONObject().put("phoneKey", JSONObject(phone.toPublicJWK().toJSONString()))
                        .put(
                            "phonePrivateKey",
                            JSONObject(phone.toJSONString()),
                        ).put("browserPrivateKey", JSONObject(browsers[0].toJSONString()))
                        .put("otherBrowserKey", JSONObject(browsers[1].toPublicJWK().toJSONString()))
                        .put(
                            "publications",
                            JSONArray().put(JSONObject().put("recordJwses", sent).put("manifestJws", manifest)),
                        ).toString(),
                )
            }
            Unit
        }
}
