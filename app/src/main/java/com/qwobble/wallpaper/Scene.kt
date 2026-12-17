package com.qwobble.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一個水滴圈選範圍，數值由 Q彈照片網頁預先算好。 */
class DropData(
    val ids: IntArray,
    val w: FloatArray,
    val tt: FloatArray,
    val au: FloatArray,
    val bn: FloatArray,
    val ux: Float,
    val uy: Float,
    val nx: Float,
    val ny: Float,
    val len: Float,
    val lim: Float,
    val poly: FloatArray,
)

class Scene(
    val cols: Int,
    val rows: Int,
    val cell: Float,
    val firm: Float,
    val ring: Float,
    val wt: FloatArray,
    val drops: List<DropData>,
    val bitmap: Bitmap,
) {
    val width: Float get() = (cols - 1) * cell
    val height: Float get() = (rows - 1) * cell
}

object SceneStore {
    private const val FILE_NAME = "scene.json"
    private const val PROJECT_NAME = "project.json"
    const val PREFS = "qwobble"
    const val KEY_TILT = "tilt"

    /** 桌布使用的設定（已算好的晃動資料）。 */
    fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    /** 編輯器的作品（照片、水滴、筆刷），用來下次繼續編輯。 */
    fun projectFile(ctx: Context): File = File(ctx.filesDir, PROJECT_NAME)

    /** 先寫入暫存檔再改名，避免桌布讀到寫到一半的檔案。 */
    fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "無法儲存檔案" }
        }
    }

    /** 讀取並檢查設定檔；格式不符時丟出 IllegalArgumentException。 */
    fun parse(text: String): Scene {
        val o = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("這不是 Q彈照片匯出的設定檔")
        }
        require(o.optString("format") == "q-wobble-scene") { "這不是 Q彈照片匯出的設定檔" }
        require(o.optInt("version", 0) == 1) { "設定檔版本不相容，請更新 App" }

        val cols = o.getInt("cols")
        val rows = o.getInt("rows")
        require(cols in 4..256 && rows in 4..256 && cols * rows <= 32000) { "網格大小不正確" }
        val nv = cols * rows
        val cell = o.getDouble("cell").toFloat()
        require(cell > 0f) { "網格大小不正確" }

        val wt = floats(o.getJSONArray("wt"))
        require(wt.size == nv) { "晃動範圍資料不完整" }

        val drops = ArrayList<DropData>()
        val arr = o.optJSONArray("drops") ?: JSONArray()
        for (n in 0 until arr.length()) {
            val d = arr.getJSONObject(n)
            val ids = ints(d.getJSONArray("ids"))
            val w = floats(d.getJSONArray("w"))
            val tt = floats(d.getJSONArray("tt"))
            val au = floats(d.getJSONArray("au"))
            val bn = floats(d.getJSONArray("bn"))
            require(w.size == ids.size && tt.size == ids.size && au.size == ids.size && bn.size == ids.size) { "水滴資料不完整" }
            require(ids.all { it in 0 until nv }) { "水滴資料不正確" }
            val poly = floats(d.getJSONArray("poly"))
            require(poly.size >= 6 && poly.size % 2 == 0) { "水滴外框不正確" }
            drops.add(
                DropData(
                    ids, w, tt, au, bn,
                    d.getDouble("ux").toFloat(), d.getDouble("uy").toFloat(),
                    d.getDouble("nx").toFloat(), d.getDouble("ny").toFloat(),
                    d.getDouble("len").toFloat().coerceAtLeast(1e-4f),
                    d.getDouble("lim").toFloat().coerceIn(1e-3f, 0.2f),
                    poly,
                )
            )
        }

        val bytes = Base64.decode(o.getString("image"), Base64.DEFAULT)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalArgumentException("照片無法讀取")

        return Scene(
            cols, rows, cell,
            o.optDouble("firm", 38.0).toFloat(),
            o.optDouble("ring", 55.0).toFloat(),
            wt, drops, bmp,
        )
    }

    private fun floats(a: JSONArray) = FloatArray(a.length()) { a.getDouble(it).toFloat() }
    private fun ints(a: JSONArray) = IntArray(a.length()) { a.getInt(it) }
}
