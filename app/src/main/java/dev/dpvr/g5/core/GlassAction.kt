package dev.dpvr.g5.core

/** 入力（メディアボタン・BLE 通知・ジェスチャ）へ割当可能な動作。§5.2 */
enum class GlassAction { NONE, TAKE_PHOTO, TOGGLE_VIDEO, TOGGLE_AUDIO_REC, INVOKE_AI, TOGGLE_LIVE_VIEW, TOGGLE_STREAM, TOGGLE_LIVE_RECORD }
