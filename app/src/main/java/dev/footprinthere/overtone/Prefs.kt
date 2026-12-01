package dev.footprinthere.overtone

import android.content.Context

/** 창 위치·크기, 표시 방식, 곡별 싱크 보정값. 위치·크기는 픽셀, -1 이면 아직 저장된 적 없음. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var compact: Boolean
        get() = sp.getBoolean("compact", false)
        set(v) = sp.edit().putBoolean("compact", v).apply()

    var clickThrough: Boolean
        get() = sp.getBoolean("clickThrough", false)
        set(v) = sp.edit().putBoolean("clickThrough", v).apply()

    /** 배경 불투명도 % */
    var opacity: Int
        get() = sp.getInt("opacity", 90)
        set(v) = sp.edit().putInt("opacity", v).apply()

    var fontSp: Int
        get() = sp.getInt("fontSp", 16)
        set(v) = sp.edit().putInt("fontSp", v).apply()

    /** 세로·가로 화면의 위치·크기를 따로 기억한다. 세로는 예전 키를 그대로 써서 기존 값을 이어받는다. */
    fun bounds(compact: Boolean, landscape: Boolean): IntArray {
        val p = boundsPrefix(compact, landscape)
        return intArrayOf(sp.getInt(p + "x", -1), sp.getInt(p + "y", -1), sp.getInt(p + "w", -1), sp.getInt(p + "h", -1))
    }

    fun saveBounds(compact: Boolean, landscape: Boolean, x: Int, y: Int, w: Int, h: Int) {
        val p = boundsPrefix(compact, landscape)
        sp.edit().putInt(p + "x", x).putInt(p + "y", y).putInt(p + "w", w).putInt(p + "h", h).apply()
    }

    fun resetBounds() {
        sp.edit().apply {
            listOf("c_", "f_", "cl_", "fl_").forEach { p -> "xywh".forEach { remove(p + it) } }
            listOf("b_", "bl_").forEach { p -> remove(p + "right"); remove(p + "y") }
        }.apply()
    }

    /** 접힌 아이콘이 붙은 쪽(오른쪽이면 true)과 세로 위치. 저장된 적 없으면 null. */
    fun bubble(landscape: Boolean): Pair<Boolean, Int>? {
        val p = if (landscape) "bl_" else "b_"
        val y = sp.getInt(p + "y", -1)
        return if (y < 0) null else sp.getBoolean(p + "right", true) to y
    }

    fun saveBubble(landscape: Boolean, right: Boolean, y: Int) {
        val p = if (landscape) "bl_" else "b_"
        sp.edit().putBoolean(p + "right", right).putInt(p + "y", y).apply()
    }

    private fun boundsPrefix(compact: Boolean, landscape: Boolean) =
        (if (compact) "c" else "f") + (if (landscape) "l_" else "_")

    fun offsetMs(trackKey: String): Long = sp.getLong("offset:$trackKey", 0L)

    fun setOffsetMs(trackKey: String, ms: Long) {
        sp.edit().apply { if (ms == 0L) remove("offset:$trackKey") else putLong("offset:$trackKey", ms) }.apply()
    }
}
