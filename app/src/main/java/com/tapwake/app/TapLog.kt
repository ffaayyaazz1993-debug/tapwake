package com.tapwake.app

import android.util.Log

/** Debug-only logging: release builds must not spend CPU on logcat traffic. */
object TapLog {
    fun d(tag: String, msg: String) { if (BuildConfig.DEBUG) Log.d(tag, msg) }
    fun w(tag: String, msg: String) { if (BuildConfig.DEBUG) Log.w(tag, msg) }
    fun w(tag: String, msg: String, t: Throwable) { if (BuildConfig.DEBUG) Log.w(tag, msg, t) }
    fun e(tag: String, msg: String) { if (BuildConfig.DEBUG) Log.e(tag, msg) }
    fun e(tag: String, msg: String, t: Throwable) { if (BuildConfig.DEBUG) Log.e(tag, msg, t) }
}
