package com.hifimusic.player

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View

/** 旋转唱片 + 跳动波形 + 播放时间。只有 playing 为 true 时才动。 */
class NowPlayingView(context: Context) : View(context) {
    private var playing = false
    private var position = 0L
    private var duration = 0L
    private var updated = 0L
    private var angle = 0f
    private var phase = 0.0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var onPlayingChanged: (Boolean) -> Unit = {}
    val isPlayingNow get() = playing

    fun update(isPlaying: Boolean, positionSeconds: Long, durationSeconds: Long) {
        updated = SystemClock.elapsedRealtime()
        position = positionSeconds; duration = durationSeconds
        setPlaying(isPlaying)
        invalidate()
    }

    private fun setPlaying(value: Boolean) {
        if (value != playing) { playing = value; onPlayingChanged(value); invalidate() }
    }

    private fun time(s: Long) = "%d:%02d".format(s / 60, s % 60)

    override fun onDraw(canvas: Canvas) {
        // 超过 5 秒没有收到状态（断网、已停止等）就视为未播放
        if (playing && SystemClock.elapsedRealtime() - updated > 5000) setPlaying(false)
        val d = resources.displayMetrics.density
        val cx = width / 2f
        val r = 52 * d
        val cy = r + 8 * d
        paint.style = Paint.Style.FILL
        paint.color = if (playing) Color.argb(55, 240, 122, 96) else Color.argb(25, 150, 150, 170)
        canvas.drawCircle(cx, cy, r + 8 * d, paint)
        canvas.save(); canvas.rotate(angle, cx, cy)
        paint.color = Color.rgb(38, 40, 52); canvas.drawCircle(cx, cy, r, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = d
        paint.color = Color.rgb(75, 78, 96)
        for (i in 1..4) canvas.drawCircle(cx, cy, r - i * 9 * d, paint)
        paint.style = Paint.Style.FILL; paint.color = Color.rgb(240, 122, 96); canvas.drawCircle(cx, cy, r * 0.35f, paint)
        paint.color = Color.WHITE; canvas.drawCircle(cx, cy - r * 0.22f, 4 * d, paint); canvas.drawCircle(cx, cy, 3 * d, paint)
        canvas.restore()

        val waveY = cy + r + 30 * d
        paint.textSize = 12 * d; paint.color = Color.LTGRAY
        paint.textAlign = Paint.Align.LEFT; canvas.drawText(time(position), 0f, waveY + 4 * d, paint)
        paint.textAlign = Paint.Align.RIGHT; canvas.drawText(time(duration), width.toFloat(), waveY + 4 * d, paint)
        val left = 45 * d
        val count = 40
        val step = (width - 2 * left) / (count - 1)
        paint.strokeWidth = 2 * d
        for (i in 0 until count) {
            val h = if (playing) (4 + 18 * Math.abs(Math.sin(phase + i * 0.7) * Math.cos(phase * 0.6 + i * 0.23))).toFloat() * d else 3 * d
            val played = duration > 0 && i.toFloat() / count <= position.toFloat() / duration
            paint.color = if (played) Color.rgb(240, 122, 96) else Color.rgb(120, 125, 140)
            canvas.drawLine(left + i * step, waveY - h, left + i * step, waveY + h, paint)
        }
        if (playing) { angle = (angle + 1.5f) % 360; phase += 0.22; postInvalidateDelayed(40) }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), (168 * resources.displayMetrics.density).toInt())
    }
}
