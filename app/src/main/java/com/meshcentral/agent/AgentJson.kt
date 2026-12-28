package com.meshcentral.agent

import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject

// Turns a message into the format MeshCentral expects.
internal fun encodeAgentJson(json: JSONObject): ByteString {
    // MeshCentral reads these messages as Latin-1, so other characters are sent as JSON escapes.
    val serialized = json.toString()
    return buildString(serialized.length) {
        for (char in serialized) {
            if (char.code > 0x7f) {
                append("\\u")
                append(char.code.toString(16).padStart(4, '0'))
            } else {
                append(char)
            }
        }
    }.encodeUtf8()
}
