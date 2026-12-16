package com.glasswing.browser2

import org.json.JSONObject

/**
 * Executes a command from the agent. The MainActivity provides the live WebView handle.
 */
interface CommandHandler {
    fun execute(cmd: String, args: JSONObject): Any?
}
