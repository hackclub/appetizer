package com.fantamomo.slack.approver.slack

import com.fantamomo.slack.approver.model.AppRestrictionType
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.serialization.json.JsonArray as StateArray
import kotlinx.serialization.json.JsonObject as StateObject

internal object RestrictionInput {
    private const val BLOCK_ID = "restriction_type_block"
    private const val ACTION_ID = "permanent_restriction"

    fun block(): JsonObject = JsonObject().apply {
        addProperty("type", "input")
        addProperty("block_id", BLOCK_ID)
        addProperty("optional", true)
        add("label", plainText("Restriction type"))
        add("hint", plainText("Clear the checkbox for a scope-based restriction. Slack allows new requests after scopes change."))
        add("element", JsonObject().apply {
            addProperty("type", "checkboxes")
            addProperty("action_id", ACTION_ID)
            val option = JsonObject().apply {
                add("text", plainText(AppRestrictionType.PERMANENT.label))
                add("description", plainText("Automatically deny future requests even if the app's scopes change."))
                addProperty("value", AppRestrictionType.PERMANENT.name)
            }
            add("options", JsonArray().apply { add(option) })
            add("initial_options", JsonArray().apply { add(option) })
        })
    }

    fun read(values: StateObject?): AppRestrictionType {
        val block = values?.get(BLOCK_ID) as? StateObject
        val input = block?.get(ACTION_ID) as? StateObject
        val selected = input?.get("selected_options")
        return if ((selected as? StateArray)?.isEmpty() == true) {
            AppRestrictionType.SCOPE_BASED
        } else {
            AppRestrictionType.PERMANENT
        }
    }

    private fun plainText(text: String) = JsonObject().apply {
        addProperty("type", "plain_text")
        addProperty("text", text)
    }
}
