package com.sameh.carromoverlay

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Vec2(val x: Float, val y: Float)

enum class ShotKind { DIRECT, BANK_LEFT, BANK_RIGHT, BANK_TOP, BANK_BOTTOM }

data class ShotPath(
    val start: Vec2,              // striker centre
    val ghost: Vec2,              // striker centre at impact
    val target: Vec2,             // target coin centre
    val pocket: Vec2,
    val targetBounce: Vec2? = null, // cushion point for a bank shot
    val score: Float = 0f,
    val kind: ShotKind = ShotKind.DIRECT,
    val angleDeg: Float = 0f,
    val confidencePct: Int = 0,
    val pocketName: String = "",
    val typeLabel: String = ""
)

object BoardGeometry {
    // Carrom Pool board: four corner pockets only.
    // Coordinates are normalized inside a square board crop.
    val pockets = listOf(
        Vec2(0.055f, 0.055f), Vec2(0.945f, 0.055f),
        Vec2(0.055f, 0.945f), Vec2(0.945f, 0.945f)
    )

    private const val MIN_EDGE = 0.035f
    private const val MAX_EDGE = 0.965f

    private fun add(a: Vec2, b: Vec2) = Vec2(a.x + b.x, a.y + b.y)
    private fun sub(a: Vec2, b: Vec2) = Vec2(a.x - b.x, a.y - b.y)
    private fun mul(a: Vec2, k: Float) = Vec2(a.x * k, a.y * k)
    private fun length(a: Vec2) = hypot(a.x, a.y)
    private fun unit(a: Vec2): Vec2? {
        val n = length(a)
        return if (n < 1e-5f) null else mul(a, 1f / n)
    }
    private fun distance(a: Vec2, b: Vec2) = length(sub(a, b))

    private fun pocketName(p: Vec2): String = when {
        p.x < 0.5f && p.y < 0.5f -> "العلوي الأيسر"
        p.x >= 0.5f && p.y < 0.5f -> "العلوي الأيمن"
        p.x < 0.5f -> "السفلي الأيسر"
        else -> "السفلي الأيمن"
    }

    private fun angle(a: Vec2, b: Vec2): Float {
        val d = sub(b, a)
        return Math.toDegrees(atan2(d.y.toDouble(), d.x.toDouble())).toFloat()
    }

    private fun inside(p: Vec2, margin: Float = 0.015f) =
        p.x >= MIN_EDGE + margin && p.x <= MAX_EDGE - margin &&
        p.y >= MIN_EDGE + margin && p.y <= MAX_EDGE - margin

    private fun pointSegmentDistance(p: Vec2, a: Vec2, b: Vec2): Float {
        val ab = sub(b, a)
        val denom = ab.x * ab.x + ab.y * ab.y
        if (denom < 1e-8f) return distance(p, a)
        val ap = sub(p, a)
        val t = ((ap.x * ab.x + ap.y * ab.y) / denom).coerceIn(0f, 1f)
        return distance(p, add(a, mul(ab, t)))
    }

    private fun clearSegment(
        a: Vec2, b: Vec2, obstacles: List<Vec2>,
        clearance: Float, ignoredIndex: Int = -1
    ): Boolean {
        for (i in obstacles.indices) {
            if (i == ignoredIndex) continue
            if (pointSegmentDistance(obstacles[i], a, b) < clearance) return false
        }
        return true
    }

    private data class Candidate(
        val path: ShotPath,
        val targetIndex: Int
    )

    fun computeShots(
        striker: Vec2,
        pieces: List<Piece>,
        maxResults: Int = 4,
        targetColors: Set<PieceColor> = setOf(PieceColor.BLACK, PieceColor.WHITE),
        pieceRadius: Float = 0.025f
    ): List<ShotPath> {
        if (!inside(striker, 0f)) return emptyList()
        val eligible = pieces.withIndex().filter { it.value.color in targetColors }
        if (eligible.isEmpty()) return emptyList()

        val centers = pieces.map { it.pos }
        val clearance = pieceRadius * 2.05f
        val candidates = mutableListOf<Candidate>()

        for ((originalIndex, targetPiece) in eligible) {
            val target = targetPiece.pos
            for (pocket in pockets) {
                // Direct pocket route: target coin must have an unobstructed line to pocket.
                val directDir = unit(sub(pocket, target)) ?: continue
                val ghost = sub(target, mul(directDir, clearance))
                if (inside(ghost) &&
                    clearSegment(striker, ghost, centers, clearance, originalIndex) &&
                    clearSegment(target, pocket, centers, clearance, originalIndex)
                ) {
                    val dStrike = distance(striker, ghost)
                    val dCoin = distance(target, pocket)
                    val score = 1f / (0.12f + dStrike + dCoin)
                    candidates += Candidate(
                        ShotPath(
                            start = striker, ghost = ghost, target = target, pocket = pocket,
                            score = score, kind = ShotKind.DIRECT,
                            angleDeg = angle(striker, ghost),
                            confidencePct = confidence(dStrike, dCoin, 0f),
                            pocketName = pocketName(pocket), typeLabel = "مباشر"
                        ), originalIndex
                    )
                }

                // One-cushion target bank shots using the mirrored pocket method.
                val mirrors = listOf(
                    Triple(ShotKind.BANK_LEFT, Vec2(2f * MIN_EDGE - pocket.x, pocket.y), 0),
                    Triple(ShotKind.BANK_RIGHT, Vec2(2f * MAX_EDGE - pocket.x, pocket.y), 1),
                    Triple(ShotKind.BANK_TOP, Vec2(pocket.x, 2f * MIN_EDGE - pocket.y), 2),
                    Triple(ShotKind.BANK_BOTTOM, Vec2(pocket.x, 2f * MAX_EDGE - pocket.y), 3)
                )
                for ((kind, virtualPocket, wall) in mirrors) {
                    val bounce = wallIntersection(target, virtualPocket, wall) ?: continue
                    // Avoid bank contacts inside the pocket-mouth zone.
                    if (wall == 0 || wall == 1) {
                        if (bounce.y < 0.12f || bounce.y > 0.88f) continue
                    } else {
                        if (bounce.x < 0.12f || bounce.x > 0.88f) continue
                    }
                    val bankDir = unit(sub(bounce, target)) ?: continue
                    val bankGhost = sub(target, mul(bankDir, clearance))
                    if (!inside(bankGhost)) continue
                    if (!clearSegment(striker, bankGhost, centers, clearance, originalIndex)) continue
                    if (!clearSegment(target, bounce, centers, clearance, originalIndex)) continue
                    if (!clearSegment(bounce, pocket, centers, clearance, originalIndex)) continue

                    val dStrike = distance(striker, bankGhost)
                    val dCoin = distance(target, bounce) + distance(bounce, pocket)
                    val score = 0.78f / (0.16f + dStrike + dCoin)
                    candidates += Candidate(
                        ShotPath(
                            start = striker, ghost = bankGhost, target = target,
                            pocket = pocket, targetBounce = bounce, score = score,
                            kind = kind, angleDeg = angle(striker, bankGhost),
                            confidencePct = confidence(dStrike, dCoin, 0.12f),
                            pocketName = pocketName(pocket), typeLabel = "ارتداد"
                        ), originalIndex
                    )
                }
            }
        }

        // Keep distinct target/pocket solutions; do not return duplicates for the same coin.
        return candidates.sortedByDescending { it.path.score }
            .distinctBy { c ->
                "${c.targetIndex}:${pocketIndex(c.path.pocket)}:${c.path.kind}"
            }
            .take(maxResults)
            .map { it.path }
    }

    private fun pocketIndex(p: Vec2): Int = pockets.indexOfFirst {
        distance(it, p) < 0.001f
    }

    private fun wallIntersection(start: Vec2, end: Vec2, wall: Int): Vec2? {
        val d = sub(end, start)
        val t = when (wall) {
            0 -> if (abs(d.x) < 1e-6f) return null else (MIN_EDGE - start.x) / d.x
            1 -> if (abs(d.x) < 1e-6f) return null else (MAX_EDGE - start.x) / d.x
            2 -> if (abs(d.y) < 1e-6f) return null else (MIN_EDGE - start.y) / d.y
            else -> if (abs(d.y) < 1e-6f) return null else (MAX_EDGE - start.y) / d.y
        }
        if (t <= 0f || t >= 1f) return null
        val p = add(start, mul(d, t))
        return if (p.x in 0f..1f && p.y in 0f..1f) p else null
    }

    private fun confidence(dStrike: Float, dCoin: Float, bankPenalty: Float): Int {
        val value = 96f - (dStrike + dCoin) * 25f - bankPenalty * 100f
        return value.toInt().coerceIn(15, 90)
    }
}
