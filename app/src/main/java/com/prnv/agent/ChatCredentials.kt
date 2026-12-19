package com.prnv.agent

import org.json.JSONObject
import java.util.Base64

/** Keep the bearer and its workspace together, including on a 401 retry. */
internal class ChatCredentials private constructor(val token: String, val accountId: String?) {
    companion object {
        private val accountFormat = Regex("[A-Za-z0-9_-]{1,128}")

        // Routing hint only. OpenAI authenticates the bearer and decides access.
        private fun workspace(jwt: String): String? {
            val parts = jwt.split('.', limit = 4)
            if (parts.size != 3) return null
            return runCatching {
                val payload = Base64.getUrlDecoder().decode(parts[1]).decodeToString()
                val auth = JSONObject(payload).optJSONObject("https://api.openai.com/auth")
                (auth?.opt("chatgpt_account_id") as? String)?.takeIf(accountFormat::matches)
            }.getOrNull()
        }

        fun stored(session: JSONObject): ChatCredentials {
            val token = session.getString("access_token")
            // Older encrypted sessions only saved the access and refresh tokens.
            val account = (session.opt("account_id") as? String)?.takeIf(accountFormat::matches)
            return ChatCredentials(token, account ?: workspace(token))
        }

        fun exchanged(result: JSONObject, refreshing: ChatCredentials? = null): ChatCredentials {
            val token = result.getString("access_token")
            val account = workspace(token) ?: workspace(result.optString("id_token"))
            // A fresh browser login must never inherit the last workspace.
            return ChatCredentials(token, account ?: refreshing?.accountId)
        }
    }
}
