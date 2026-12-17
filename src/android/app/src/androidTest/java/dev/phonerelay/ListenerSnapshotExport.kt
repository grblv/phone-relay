package dev.phonerelay

import android.content.Context
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Only the six tagged emulator samples and ephemeral software keys go to the browser test. */
internal fun exportListenerSnapshot(
    context: Context,
    records: List<MirroringSource>,
) {
    val phone = ECKeyGenerator(Curve.P_256).keyID("test-phone").generate()
    val browser = ECKeyGenerator(Curve.P_256).keyID("test-browser").generate()
    val recipients =
        JSONArray().put(JSONObject().put("browserId", browser.keyID).put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())))
    val sent = JSONArray()
    val publication = JSONObject().put("recordJwses", sent)
    runBlocking {
        NotificationPublication().publish(
            JSONObject().put("protocol", PairingProtocol.VERSION).put("origin", "https://skylab.example.ts.net")
                .put("owner", "configured-owner").put("installation", phone.keyID).put("epoch", 1).put("revision", 1),
            recipients,
            records,
            "synced",
            phone.toECPrivateKey(),
        ) { path, body ->
            val signed = body.getString("jws")
            if (path.endsWith("/records")) sent.put(signed) else publication.put("manifestJws", signed)
            JSONObject().put("jws", signed).put("acceptedAt", 1234)
        }
    }
    context.openFileOutput("rich-listener.json", Context.MODE_PRIVATE).bufferedWriter().use {
        it.write(
            JSONObject().put("phoneKey", JSONObject(phone.toPublicJWK().toJSONString()))
                .put("phonePrivateKey", JSONObject(phone.toJSONString())).put("browserPrivateKey", JSONObject(browser.toJSONString()))
                .put("publications", JSONArray().put(publication)).toString(),
        )
    }
}
