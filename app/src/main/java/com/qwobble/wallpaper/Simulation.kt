package com.qwobble.wallpaper

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tanh

/**
 * 與 Q彈照片網頁相同的物理模型：
 * 筆刷範圍是彈性網格（果凍），水滴範圍是水球模型（擺盪、伸縮、內部水體延遲）。
 * 只能在 GL 執行緒上使用。
 */
class Simulation(private val s: Scene) {
    private val cols = s.cols
    private val rows = s.rows
    private val nv = cols * rows
    private val cell = s.cell
    val width = s.width
    val height = s.height

    private val dx = FloatArray(nv)
    private val dy = FloatArray(nv)
    private val vx = FloatArray(nv)
    private val vy = FloatArray(nv)
    private val wt = s.wt
    private val dropW = FloatArray(nv)
    private val active: BooleanArray

    val outX = FloatArray(nv)
    val outY = FloatArray(nv)
    private val tmp = FloatArray(nv)

    private class DropState {
        var px = 0f; var py = 0f; var vx = 0f; var vy = 0f
        var qx = 0f; var qy = 0f; var wx = 0f; var wy = 0f
        var st = 0f; var sv = 0f
        fun reset() { px = 0f; py = 0f; vx = 0f; vy = 0f; qx = 0f; qy = 0f; wx = 0f; wy = 0f; st = 0f; sv = 0f }
    }
    private val ds = Array(s.drops.size) { DropState() }

    class Pointer(val g: FloatArray, val drops: IntArray, val sx: Float, val sy: Float) {
        var ox = 0f
        var oy = 0f
    }
    private val pointers = HashMap<Int, Pointer>()
    private val pointerList = ArrayList<Pointer>()

    private val k: Float = (35.0 * 16.0.pow(s.firm / 100.0)).toFloat()
    private val damp: Float = (6.3 * 0.09.pow(s.ring / 100.0)).toFloat()

    val hasMask: Boolean
    var awake = true
    private var acc = 0f

    init {
        for (d in s.drops) for (i in d.ids.indices) {
            val id = d.ids[i]
            if (d.w[i] > dropW[id]) dropW[id] = d.w[i]
        }
        active = BooleanArray(nv) { wt[it] > 0.001f || dropW[it] > 0.001f }
        hasMask = wt.sum() + dropW.sum() > 0.5f
    }

    fun update(elapsed: Float, ax: Float, ay: Float) {
        acc += min(elapsed, 1f / 15f)
        while (acc >= DT) {
            step(DT, ax, ay)
            acc -= DT
        }
        if (pointerList.isEmpty() && hypot(ax, ay) < 0.3f && energy() < 0.00012f) {
            settle()
            awake = false
        }
    }

    fun settle() {
        dx.fill(0f); dy.fill(0f); vx.fill(0f); vy.fill(0f)
        for (d in ds) d.reset()
        acc = 0f
    }

    // ---------- 觸控（座標為場景單位） ----------
    fun pointerDown(id: Int, x: Float, y: Float) {
        if (!hasMask) return
        val rr = 0.0289f
        val g = FloatArray(nv)
        for (j in 0 until rows) for (i in 0 until cols) {
            val ddx = i * cell - x
            val ddy = j * cell - y
            val d2 = ddx * ddx + ddy * ddy
            if (d2 < rr * 4f) g[j * cols + i] = exp(-d2 / rr)
        }
        val hit = s.drops.indices.filter { inside(s.drops[it].poly, x, y) }.toIntArray()
        pointers[id] = Pointer(g, hit, x, y)
        rebuildPointerList()
        awake = true
    }

    fun pointerMove(id: Int, x: Float, y: Float) {
        val p = pointers[id] ?: return
        p.ox = soft(x - p.sx)
        p.oy = soft(y - p.sy)
    }

    fun pointerUp(id: Int) {
        if (pointers.remove(id) != null) {
            rebuildPointerList()
            awake = true
        }
    }

    fun pointerCancelAll() {
        pointers.clear()
        rebuildPointerList()
        awake = true
    }

    private fun rebuildPointerList() {
        pointerList.clear()
        pointerList.addAll(pointers.values)
    }

    private fun soft(v: Float) = 0.17f * tanh(v / 0.17f)

    private fun inside(poly: FloatArray, x: Float, y: Float): Boolean {
        var c = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val ax = poly[i * 2]; val ay = poly[i * 2 + 1]
            val bx = poly[j * 2]; val by = poly[j * 2 + 1]
            if ((ay > y) != (by > y) && x < (bx - ax) * (y - ay) / (by - ay) + ax) c = !c
            j = i
        }
        return c
    }

    // ---------- 物理 ----------
    private fun step(dt: Float, ax0: Float, ay0: Float) {
        val damping = exp(-damp * dt)
        dropStep(dt, ax0, ay0)
        for (j in 1 until rows - 1) {
            var id = j * cols + 1
            for (i in 1 until cols - 1) {
                val m = wt[id]
                if (m >= 0.001f) {
                    val x = dx[id]
                    val y = dy[id]
                    var ax = -k * x +
                        COUPLE * (dx[id - 1] + dx[id + 1] + dx[id - cols] + dx[id + cols] - 4f * x) +
                        VISC * (vx[id - 1] + vx[id + 1] + vx[id - cols] + vx[id + cols] - 4f * vx[id]) + ax0
                    var ay = -k * y +
                        COUPLE * (dy[id - 1] + dy[id + 1] + dy[id - cols] + dy[id + cols] - 4f * y) +
                        VISC * (vy[id - 1] + vy[id + 1] + vy[id - cols] + vy[id + cols] - 4f * vy[id]) + ay0
                    for (p in pointerList) {
                        val g = p.g[id]
                        if (g > 0.002f) {
                            ax += GRAB * g * (p.ox - x)
                            ay += GRAB * g * (p.oy - y)
                        }
                    }
                    vx[id] = (vx[id] + ax * m * dt) * damping
                    vy[id] = (vy[id] + ay * m * dt) * damping
                }
                id++
            }
        }
        for (id in 0 until nv) {
            if (wt[id] < 0.001f) continue
            dx[id] = (dx[id] + vx[id] * dt).coerceIn(-MAXD, MAXD)
            dy[id] = (dy[id] + vy[id] * dt).coerceIn(-MAXD, MAXD)
        }
    }

    private fun dropStep(dt: Float, ax0: Float, ay0: Float) {
        for (n in ds.indices) {
            val d = ds[n]
            val u = s.drops[n]
            var fx = ax0
            var fy = ay0
            for (p in pointerList) {
                if (p.drops.contains(n)) {
                    fx += 420f * (p.ox - d.px)
                    fy += 420f * (p.oy - d.py)
                }
            }
            val kp = k * 1.3f
            val ks = k * 2.4f
            val kq = k * 4f
            val dm = damp * 1.2f
            val ax = -kp * d.px - dm * d.vx + fx
            val ay = -kp * d.py - dm * d.vy + fy
            d.vx += ax * dt; d.vy += ay * dt
            d.px += d.vx * dt; d.py += d.vy * dt
            val along = fx * u.ux + fy * u.uy
            d.sv += (-ks * d.st - damp * 1.2f * d.sv + 0.5f * along) * dt
            d.st += d.sv * dt
            d.wx += (-kq * d.qx - damp * 1.6f * d.wx - 0.45f * ax) * dt
            d.wy += (-kq * d.qy - damp * 1.6f * d.wy - 0.45f * ay) * dt
            d.qx += d.wx * dt; d.qy += d.wy * dt
        }
    }

    private fun energy(): Float {
        var e = 0f
        for (i in 0 until nv) e += abs(vx[i]) + abs(vy[i]) + abs(dx[i]) + abs(dy[i])
        e /= nv
        for (d in ds) {
            e += (abs(d.vx) + abs(d.vy) + abs(d.px) + abs(d.py) + abs(d.sv) + abs(d.st) + abs(d.wx) + abs(d.wy)) * 0.05f
        }
        return e
    }

    // ---------- 顯示用位移 ----------
    fun computeDisplay() {
        smooth(dx, outX)
        smooth(dy, outY)
        addDropDisplacement()
        unfold()
    }

    private fun smooth(src: FloatArray, out: FloatArray) {
        System.arraycopy(src, 0, out, 0, nv)
        repeat(3) {
            System.arraycopy(out, 0, tmp, 0, nv)
            for (j in 1 until rows - 1) for (i in 1 until cols - 1) {
                val id = j * cols + i
                if (wt[id] < 0.001f) continue
                out[id] = (tmp[id] * 4f + tmp[id - 1] + tmp[id + 1] + tmp[id - cols] + tmp[id + cols]) / 8f
            }
        }
    }

    private fun sat(x: Float, y: Float, lim: Float, out: FloatArray) {
        val m = hypot(x, y)
        if (m < 1e-7f) { out[0] = 0f; out[1] = 0f; return }
        val f = lim * tanh(m / lim) / m
        out[0] = x * f; out[1] = y * f
    }

    private val rp = FloatArray(2)
    private val rq = FloatArray(2)

    private fun addDropDisplacement() {
        for (n in ds.indices) {
            val d = ds[n]
            val u = s.drops[n]
            sat(d.px, d.py, u.lim, rp)
            sat(d.qx, d.qy, u.lim * 0.35f, rq)
            val st = 0.3f * tanh(d.st / 0.3f)
            var tot = st + (rp[0] * u.ux + rp[1] * u.uy) / u.len
            tot = 0.35f * tanh(tot / 0.35f)
            for (i in u.ids.indices) {
                val id = u.ids[i]
                val w = u.w[i]
                val tt = u.tt[i]
                val a = 0.2f + 0.8f * tt
                val bd = tt * tt
                val axial = st * u.au[i]
                val lat = -0.5f * tot * u.bn[i]
                outX[id] += w * (a * rp[0] + bd * rq[0] + axial * u.ux + lat * u.nx)
                outY[id] += w * (a * rp[1] + bd * rq[1] + axial * u.uy + lat * u.ny)
            }
        }
    }

    /** 防摺疊：相鄰頂點距離過近時往兩側撐開，避免邊緣鋸齒。 */
    private fun unfold() {
        val gap = cell * 0.3f
        repeat(4) {
            for (j in 1 until rows - 1) for (i in 0 until cols - 1) {
                val a = j * cols + i
                val b = a + 1
                val g = cell + outX[b] - outX[a]
                if (g < gap) {
                    val fa = if (active[a]) 1 else 0
                    val fb = if (active[b]) 1 else 0
                    val c = (gap - g) / max(1, fa + fb)
                    outX[a] -= c * fa
                    outX[b] += c * fb
                }
            }
            for (j in 0 until rows - 1) for (i in 1 until cols - 1) {
                val a = j * cols + i
                val b = a + cols
                val g = cell + outY[b] - outY[a]
                if (g < gap) {
                    val fa = if (active[a]) 1 else 0
                    val fb = if (active[b]) 1 else 0
                    val c = (gap - g) / max(1, fa + fb)
                    outY[a] -= c * fa
                    outY[b] += c * fb
                }
            }
        }
    }

    companion object {
        const val DT = 1f / 240f
        const val COUPLE = 5400f
        const val VISC = 36f
        const val GRAB = 900f
        const val MAXD = 0.22f
    }
}
