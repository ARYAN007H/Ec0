/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Wire models for ec0-engine Input Share (`category = "input"`,
 * `cmd_type = "input_key" | "input_pointer"`, docs/engine/design.md §6.3).
 */
package ec0.core.engine.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

object InputProtocol {
    const val CATEGORY_INPUT: String = "input"
    const val CMD_INPUT_KEY: String = "input_key"
    const val CMD_INPUT_POINTER: String = "input_pointer"
    const val CMD_PHONE_TOUCH: String = "phone_touch"

    const val KEY_ACTION_DOWN: String = "down"
    const val KEY_ACTION_UP: String = "up"
    const val KEY_ACTION_COMMIT_TEXT: String = "commit_text"

    const val POINTER_ACTION_MOVE: String = "move"
    const val POINTER_ACTION_DOWN: String = "down"
    const val POINTER_ACTION_UP: String = "up"
    const val POINTER_ACTION_SCROLL: String = "scroll"
    const val POINTER_ACTION_CLICK: String = "click"

    const val TOUCH_ACTION_TAP: String = "tap"
    const val TOUCH_ACTION_SWIPE: String = "swipe"
    const val TOUCH_ACTION_SCROLL: String = "scroll"
    const val TOUCH_ACTION_BACK: String = "back"
    const val TOUCH_ACTION_HOME: String = "home"
    const val TOUCH_ACTION_RECENTS: String = "recents"
    const val TOUCH_ACTION_NOTIFICATIONS: String = "notifications"
    const val TOUCH_ACTION_LOCK: String = "lock"
    const val TOUCH_ACTION_TEXT: String = "text"

    val VALID_PHONE_TOUCH_ACTIONS: Set<String> = setOf(
        TOUCH_ACTION_TAP,
        TOUCH_ACTION_SWIPE,
        TOUCH_ACTION_SCROLL,
        TOUCH_ACTION_BACK,
        TOUCH_ACTION_HOME,
        TOUCH_ACTION_RECENTS,
        TOUCH_ACTION_NOTIFICATIONS,
        TOUCH_ACTION_LOCK,
        TOUCH_ACTION_TEXT,
    )

    const val MOD_SHIFT: Int = 1 shl 0
    const val MOD_CTRL: Int = 1 shl 1
    const val MOD_ALT: Int = 1 shl 2
    const val MOD_META: Int = 1 shl 3

    const val MAX_COMMIT_TEXT_BYTES: Int = 4096
}

data class InputKeyEvent(
    val action: String,
    val keyCode: Int = 0,
    val modifiers: Int = 0,
    val text: String? = null,
) {
    init {
        require(
            action == InputProtocol.KEY_ACTION_DOWN ||
                action == InputProtocol.KEY_ACTION_UP ||
                action == InputProtocol.KEY_ACTION_COMMIT_TEXT,
        ) { "Unsupported key action: '$action'" }
        if (text != null) {
            require(text.encodeToByteArray().size <= InputProtocol.MAX_COMMIT_TEXT_BYTES) {
                "InputKeyEvent text exceeds ${InputProtocol.MAX_COMMIT_TEXT_BYTES} UTF-8 bytes"
            }
        }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("action", action)
        put("key_code", keyCode)
        put("modifiers", modifiers)
        if (text != null) {
            put("text", text)
        }
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): InputKeyEvent {
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'action' in input_key")
            val keyCode = (obj["key_code"] as? JsonPrimitive)?.intOrNull ?: 0
            val modifiers = (obj["modifiers"] as? JsonPrimitive)?.intOrNull ?: 0
            val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return InputKeyEvent(
                action = action,
                keyCode = keyCode,
                modifiers = modifiers,
                text = text,
            )
        }
    }
}

data class InputPointerEvent(
    val action: String,
    val dx: Int = 0,
    val dy: Int = 0,
    val scrollX: Int = 0,
    val scrollY: Int = 0,
    val buttonsMask: Int = 0,
) {
    init {
        require(
            action == InputProtocol.POINTER_ACTION_MOVE ||
                action == InputProtocol.POINTER_ACTION_DOWN ||
                action == InputProtocol.POINTER_ACTION_UP ||
                action == InputProtocol.POINTER_ACTION_SCROLL ||
                action == InputProtocol.POINTER_ACTION_CLICK,
        ) { "Unsupported pointer action: '$action'" }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("action", action)
        put("buttons", buttonsMask)
        put("dx", dx)
        put("dy", dy)
        put("scroll_x", scrollX)
        put("scroll_y", scrollY)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): InputPointerEvent {
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'action' in input_pointer")
            val buttons = (obj["buttons"] as? JsonPrimitive)?.intOrNull ?: 0
            val dx = (obj["dx"] as? JsonPrimitive)?.intOrNull ?: 0
            val dy = (obj["dy"] as? JsonPrimitive)?.intOrNull ?: 0
            val scrollX = (obj["scroll_x"] as? JsonPrimitive)?.intOrNull ?: 0
            val scrollY = (obj["scroll_y"] as? JsonPrimitive)?.intOrNull ?: 0
            return InputPointerEvent(
                action = action,
                dx = dx,
                dy = dy,
                scrollX = scrollX,
                scrollY = scrollY,
                buttonsMask = buttons,
            )
        }
    }
}

/**
 * Zero-ADB normalized touch / gesture / global navigation command sent from the
 * desktop embedded mirror viewport directly to Android's `AccessibilityService`.
 * Coordinates are integer permille (`0..1000`) to preserve deterministic RFC 8785
 * CanonicalJson signing across all JVM/Android runtimes.
 */
data class PhoneTouchCommand(
    val action: String,
    val xPermille: Int = 500,
    val yPermille: Int = 500,
    val endXPermille: Int = 500,
    val endYPermille: Int = 500,
    val durationMs: Int = 60,
    val text: String? = null,
) {
    init {
        require(action in InputProtocol.VALID_PHONE_TOUCH_ACTIONS) {
            "Unsupported phone_touch action: '$action'"
        }
        require(xPermille in 0..1000 && yPermille in 0..1000) {
            "Start coordinates out of bounds: ($xPermille, $yPermille)"
        }
        require(endXPermille in 0..1000 && endYPermille in 0..1000) {
            "End coordinates out of bounds: ($endXPermille, $endYPermille)"
        }
        require(durationMs in 10..2000) {
            "Touch gesture duration out of bounds: $durationMs"
        }
        if (text != null) {
            require(text.encodeToByteArray().size <= InputProtocol.MAX_COMMIT_TEXT_BYTES) {
                "PhoneTouchCommand text exceeds ${InputProtocol.MAX_COMMIT_TEXT_BYTES} UTF-8 bytes"
            }
        }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("action", action)
        put("duration_ms", durationMs)
        put("end_x_permille", endXPermille)
        put("end_y_permille", endYPermille)
        if (text != null) {
            put("text", text)
        }
        put("x_permille", xPermille)
        put("y_permille", yPermille)
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): PhoneTouchCommand {
            val action = (obj["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw IllegalArgumentException("Missing 'action' in phone_touch")
            val x = ((obj["x_permille"] as? JsonPrimitive)?.intOrNull ?: 500).coerceIn(0, 1000)
            val y = ((obj["y_permille"] as? JsonPrimitive)?.intOrNull ?: 500).coerceIn(0, 1000)
            val endX = ((obj["end_x_permille"] as? JsonPrimitive)?.intOrNull ?: x).coerceIn(0, 1000)
            val endY = ((obj["end_y_permille"] as? JsonPrimitive)?.intOrNull ?: y).coerceIn(0, 1000)
            val dur = ((obj["duration_ms"] as? JsonPrimitive)?.intOrNull ?: 60).coerceIn(10, 2000)
            val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return PhoneTouchCommand(
                action = action,
                xPermille = x,
                yPermille = y,
                endXPermille = endX,
                endYPermille = endY,
                durationMs = dur,
                text = text,
            )
        }
    }
}
