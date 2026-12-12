package com.example.meowmba.ui.desk

import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.meowmba.projects.TeamActivity
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.abs

private val bandColors = listOf(Color(0xFF087B73), Color(0xFFAE5730), Color(0xFF7256AE), Color(0xFF365CA6))

internal fun DeskState.withTeam(team: TeamActivity?) = if (team == null) this else copy(
    projectTitle = team.title.replace('\n', ' ').replace('\r', ' '), projectStatus = team.stage,
    tallyDone = team.completed, tallyTotal = team.names.size + 2,
    pinnedNote = listOf("Team", (team.names.size + 1).toString() + " cats"),
    monitorLines = listOf(
        MonitorLine("MEOW TEAM", true),
        MonitorLine(when {
            team.done -> "Report ready"
            team.completed == 0 -> "Planning"
            team.completed > team.names.size -> "Combining reports"
            else -> "Helper " + team.completed + " working"
        }),
        MonitorLine(team.completed.toString() + "/" + (team.names.size + 2) + " complete")
    )
)

/** Draw-time state only. No timer for idle projects, reduced motion or a hidden Desk. */
@Composable
internal fun rememberTeamClock(team: TeamActivity?, animate: Boolean, fps: Int): FloatState {
    val time = remember(team, animate) { mutableFloatStateOf(if (animate) 0f else 3.2f) }
    LaunchedEffect(team, animate, fps) {
        if (team == null || !animate) return@LaunchedEffect
        val begin = withFrameNanos { it }
        while (true) {
            time.floatValue = withFrameNanos { (it - begin) / 1_000_000_000f }
            if (team.done && time.floatValue > 3.5f) break
            delay(if (time.floatValue < 3.3f) 1000L / fps.coerceIn(1, 15) else 250L)
        }
    }
    return time
}

/** One helper per real assignment. The existing rig supplies paw motion, ears and blinks.
 * A letter travels from the lead to the active cat, then back when that helper finishes. */
internal fun DrawScope.drawProjectHelpers(
    team: TeamActivity, time: Float, catX: Float, catY: Float, wide: Boolean, apartment: Boolean
) {
    val room = if (apartment) DeskRoom.of(catX) else DeskRoom.OFFICE
    val lead = Offset(catX + 55f, catY + 37f)
    val turn = team.completed - 1
    val ink = Color(0xFF303333)
    val period = (2 * PI).toFloat()
    team.names.indices.forEach { i ->
        val active = !team.done && turn == i
        val returning = turn == i + 1 && !team.done
        val finished = turn > i
        val color = bandColors[i % bandColors.size]
        val base = if (wide) when (i) {
            0 -> -211f
            1 -> 603f
            2 -> 55f
            else -> 351f
        } else room.left + 48f + 103f * i
        val side = if (base < lead.x) -1f else 1f
        val receive = (lead.x + side * (70f + i * 3f)).coerceIn(room.left + 32f, room.right - 32f)
        val station = if (catY > 610f && abs(base - lead.x) < 72f) base + side * 50f else base
        val t = ((time - .65f) / 1.9f).coerceIn(0f, 1f)
        val eased = t * t * (3f - 2f * t)
        val x = if (active) receive + (station - receive) * eased else station
        val paws = 734f - if (i % 2 == 0) 0f else 9f
        val walking = active && t > 0f && t < 1f && abs(base - receive) > 12f
        val phase = (time * .65f + i * .23f) % 1f
        val pose = when {
            walking -> DeskCatPose.WALK
            active && t == 1f -> DeskCatPose.TYPE
            active || returning -> DeskCatPose.LISTEN
            team.done -> DeskCatPose.TALK
            else -> DeskCatPose.REST
        }
        val k = if (wide) .69f else .60f
        withTransform({ translate(x - 55f * k, paws - 84f * k); scale(k, k, Offset.Zero) }) {
            with(DeskPainter) {
                drawCat(0f, 0f, walking, (time * 8).toInt() % 2, if (phase > .94f) 1f else 0f,
                    sin(phase * period) * 9f, side * -.42f, if (walking) station < receive else lead.x < x,
                    pose, phase * period, if (finished) DeskCatFace.HAPPY else if (active) DeskCatFace.FOCUSED else DeskCatFace.CURIOUS)
            }
        }
        val badge = Offset(x, paws - 94f * k)
        drawCircle(ink, 10f, badge)
        drawCircle(color, 8.4f, badge)
        if (finished) {
            drawLine(Color.White, badge + Offset(-5f, 0f), badge + Offset(-1f, 4f), 2.4f)
            drawLine(Color.White, badge + Offset(-1f, 4f), badge + Offset(5f, -4f), 2.4f)
        } else for (n in 0..i) drawCircle(Color.White, 1.4f, badge + Offset((n - i / 2f) * 3.4f, 0f))
        if ((active || returning) && time < 1.15f) {
            val p = (time / 1.15f).coerceIn(0f, 1f)
            val q = if (returning) 1f - p else p
            val mid = lead + (badge - lead) * q + Offset(0f, -78f * sin(p * PI.toFloat()))
            val corner = mid - Offset(12f, 8f)
            drawRoundRect(ink, corner - Offset(1.5f, 1.5f), Size(27f, 19f), CornerRadius(3f))
            drawRoundRect(Color(0xFFFFF4D5), corner, Size(24f, 16f), CornerRadius(2f))
            drawLine(color, corner, mid + Offset(0f, 2f), 1.8f)
            drawLine(color, corner + Offset(24f, 0f), mid + Offset(0f, 2f), 1.8f)
        }
    }
}
