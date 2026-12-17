package dev.phonerelay

import com.nimbusds.jose.jwk.ECKey
import org.json.JSONArray
import org.json.JSONObject

/** A receiver session listing each browser ID with the given public key. */
internal fun recipientSession(vararg entries: Pair<String, ECKey>): JSONObject =
    JSONObject().put(
        "recipients",
        JSONArray(
            entries.map { (id, key) ->
                JSONObject().put("browserId", id).put("publicKey", JSONObject(key.toPublicJWK().toJSONString()))
            },
        ),
    )
