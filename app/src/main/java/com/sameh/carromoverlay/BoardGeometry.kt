
package com.sameh.carromoverlay

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Vec2(val x: Float, val y: Float)

enum class ShotKind {
    DIRECT, BANK_LEFT, BANK_RIGHT, BANK_TOP, BANK_BOTTOM
}

data class ShotPath(
    val start: Vec2,
    val ghost: Vec2,
    val target: Vec2,
    val pocket: Vec2,
    val targetBounce: Vec2? = null,
    val score: Float = 0f,
    val kind: ShotKind = ShotKind.DIRECT,
    val angleDeg: Float = 0f,
    val confidencePct: Int = 0,
    val pocketName: String = "",
    val typeLabel: String = ""
)

object BoardGeometry {

    val pockets = listOf(
        Vec2(0.055f, 0.055f),
        Vec2(0.945f, 0.055f),
        Vec2(0.055f, 0.945f),
        Vec2(0.945f, 0.945f)
    )

    private const val MIN_EDGE = 0.035f
    private const val MAX_EDGE = 0.965f

    private const val SAFETY_MARGIN = 0.006f
    private const val MIN_ANGLE = 5f
    private const val MAX_ANGLE = 85f

    private fun add(a: Vec2, b: Vec2) =
        Vec2(a.x + b.x, a.y + b.y)

    private fun sub(a: Vec2, b: Vec2) =
        Vec2(a.x - b.x, a.y - b.y)

    private fun mul(a: Vec2, k: Float) =
        Vec2(a.x * k, a.y * k)

    private fun length(a: Vec2) =
        hypot(a.x, a.y)

    private fun distance(a: Vec2, b: Vec2) =
        length(sub(a, b))

    private fun unit(a: Vec2): Vec2? {
        val n = length(a)
        return if (n < 0.00001f) null else mul(a, 1f / n)
    }

    private fun inside(p: Vec2, margin: Float = 0f): Boolean {
        return p.x >= MIN_EDGE + margin &&
            p.x <= MAX_EDGE - margin &&
            p.y >= MIN_EDGE + margin &&
            p.y <= MAX_EDGE - margin
    }

    private fun angle(a: Vec2, b: Vec2): Float {
        val d = sub(b, a)
        return Math.toDegrees(
            atan2(d.y.toDouble(), d.x.toDouble())
        ).toFloat()
    }

    private fun pocketName(p: Vec2): String {
        return when {
            p.x < 0.5f && p.y < 0.5f -> "العلوي الأيسر"
            p.x >= 0.5f && p.y < 0.5f -> "العلوي الأيمن"
            p.x < 0.5f -> "السفلي الأيسر"
            else -> "السفلي الأيمن"
        }
    }

    private fun pointSegmentDistance(
        p: Vec2,
        a: Vec2,
        b: Vec2
    ): Float {
        val ab = sub(b, a)
        val denom = ab.x * ab.x + ab.y * ab.y

        if (denom < 1e-8f) return distance(p, a)

        val ap = sub(p, a)
        val t = (
            (ap.x * ab.x + ap.y * ab.y) / denom
        ).coerceIn(0f, 1f)

        return distance(p, add(a, mul(ab, t)))
    }

    private fun clearSegment(
        a: Vec2,
        b: Vec2,
        obstacles: List<Vec2>,
        clearance: Float,
        ignoredIndex: Int = -1
    ): Boolean {

        if (distance(a, b) < 0.001f) return false

        for (i in obstacles.indices) {
            if (i == ignoredIndex) continue

            val d = pointSegmentDistance(
                obstacles[i],
                a,
                b
            )

            if (d < clearance) return false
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
        targetColors: Set<PieceColor> =
            setOf(PieceColor.BLACK, PieceColor.WHITE),
        pieceRadius: Float = 0.025f
    ): List<ShotPath> {

        if (!inside(striker)) return emptyList()
        if (pieces.isEmpty()) return emptyList()
        if (maxResults <= 0) return emptyList()

        val radius = pieceRadius.coerceIn(0.01f, 0.06f)

        // Collision distance between two coin centres.
        val collisionDistance =
            radius * 2f + SAFETY_MARGIN

        val eligible = pieces.withIndex().filter {
            it.value.color in targetColors &&
                inside(it.value.pos)
        }

        if (eligible.isEmpty()) return emptyList()

        val centers = pieces.map { it.pos }
        val candidates = mutableListOf<Candidate>()

        for ((targetIndex, targetPiece) in eligible) {

            val target = targetPiece.pos

            // Do not calculate a shot to a coin overlapping the striker.
            if (distance(striker, target) < collisionDistance) {
                continue
            }

            for (pocket in pockets) {

                val directDirection =
                    unit(sub(pocket, target)) ?: continue

                // Ghost-ball position: striker centre at impact.
                val ghost = sub(
                    target,
                    mul(directDirection, collisionDistance)
                )

                if (!inside(ghost, radius)) continue

                // Striker travel must be clear.
                if (!clearSegment(
                        striker,
                        ghost,
                        centers,
                        collisionDistance,
                        targetIndex
                    )
                ) continue

                // Target coin travel must be clear.
                if (!clearSegment(
                        target,
                        pocket,
                        centers,
                        collisionDistance,
                        targetIndex
                    )
                ) continue

                val strikerDirection =
                    unit(sub(ghost, striker)) ?: continue

                // Impact direction should be reasonably aligned.
                val dot = (
                    strikerDirection.x * directDirection.x +
                    strikerDirection.y * directDirection.y
                ).coerceIn(-1f, 1f)

                val impactAngle = Math.toDegrees(
                    kotlin.math.acos(dot.toDouble())
                ).toFloat()

                if (impactAngle > MAX_ANGLE) continue

                val strikeDistance = distance(striker, ghost)
                val coinDistance = distance(target, pocket)

                val anglePenalty =
                    impactAngle / 90f

                val score = calculateScore(
                    strikeDistance,
                    coinDistance,
                    anglePenalty,
                    0f
                )

                candidates += Candidate(
                    ShotPath(
                        start = striker,
                        ghost = ghost,
                        target = target,
                        pocket = pocket,
                        score = score,
                        kind = ShotKind.DIRECT,
                        angleDeg = angle(striker, ghost),
                        confidencePct = confidence(
                            strikeDistance,
                            coinDistance,
                            anglePenalty,
                            false
                        ),
                        pocketName = pocketName(pocket),
                        typeLabel = "مباشر"
                    ),
                    targetIndex
                )

                // One-cushion bank paths.
                val mirrors = listOf(
                    Triple(
                        ShotKind.BANK_LEFT,
                        Vec2(2f * MIN_EDGE - pocket.x, pocket.y),
                        0
                    ),
                    Triple(
                        ShotKind.BANK_RIGHT,
                        Vec2(2f * MAX_EDGE - pocket.x, pocket.y),
                        1
                    ),
                    Triple(
                        ShotKind.BANK_TOP,
                        Vec2(pocket.x, 2f * MIN_EDGE - pocket.y),
                        2
                    ),
                    Triple(
                        ShotKind.BANK_BOTTOM,
                        Vec2(pocket.x, 2f * MAX_EDGE - pocket.y),
                        3
                    )
                )

                for ((kind, virtualPocket, wall) in mirrors) {

                    val bounce = wallIntersection(
                        target,
                        virtualPocket,
                        wall
                    ) ?: continue

                    if (wall == 0 || wall == 1) {
                        if (bounce.y < 0.12f ||
                            bounce.y > 0.88f
                        ) continue
                    } else {
                        if (bounce.x < 0.12f ||
                            bounce.x > 0.88f
                        ) continue
                    }

                    val bankDirection =
                        unit(sub(bounce, target)) ?: continue

                    val bankGhost = sub(
                        target,
                        mul(bankDirection, collisionDistance)
                    )

                    if (!inside(bankGhost, radius)) continue

                    if (!clearSegment(
                            striker,
                            bankGhost,
                            centers,
                            collisionDistance,
                            targetIndex
                        )
                    ) continue

                    if (!clearSegment(
                            target,
                            bounce,
                            centers,
                            collisionDistance,
                            targetIndex
                        )
                    ) continue

                    if (!clearSegment(
                            bounce,
                            pocket,
                            centers,
                            collisionDistance,
                            targetIndex
                        )
                    ) continue

                    val strikeDistance =
                        distance(striker, bankGhost)

                    val coinDistance =
                        distance(target, bounce) +
                        distance(bounce, pocket)

                    val score = calculateScore(
                        strikeDistance,
                        coinDistance,
                        0.15f,
                        0.20f
                    )

                    candidates += Candidate(
                        ShotPath(
                            start = striker,
                            ghost = bankGhost,
                            target = target,
                            pocket = pocket,
                            targetBounce = bounce,
                            score = score,
                            kind = kind,
                            angleDeg = angle(striker, bankGhost),
                            confidencePct = confidence(
                                strikeDistance,
                                coinDistance,
                                0.15f,
                                true
                            ),
                            pocketName = pocketName(pocket),
                            typeLabel = "ارتداد"
                        ),
                        targetIndex
                    )
                }
            }
        }

        return candidates
            .sortedByDescending { it.path.score }
            .distinctBy {
                "${it.targetIndex}:${pocketIndex(it.path.pocket)}:${it.path.kind}"
            }
            .take(maxResults)
            .map { it.path }
    }

    private fun calculateScore(
        strikeDistance: Float,
        coinDistance: Float,
        anglePenalty: Float,
        bankPenalty: Float
    ): Float {

        val totalDistance =
            strikeDistance + coinDistance

        return 1f / (
            0.15f +
            totalDistance +
            anglePenalty * 0.5f +
            bankPenalty
        )
    }

    private fun pocketIndex(p: Vec2): Int {
        return pockets.indexOfFirst {
            distance(it, p) < 0.001f
        }
    }

    private fun wallIntersection(
        start: Vec2,
        end: Vec2,
        wall: Int
    ): Vec2? {

        val d = sub(end, start)

        val t = when (wall) {
            0 -> {
                if (abs(d.x) < 1e-6f) return null
                (MIN_EDGE - start.x) / d.x
            }

            1 -> {
                if (abs(d.x) < 1e-6f) return null
                (MAX_EDGE - start.x) / d.x
            }

            2 -> {
                if (abs(d.y) < 1e-6f) return null
                (MIN_EDGE - start.y) / d.y
            }

            else -> {
                if (abs(d.y) < 1e-6f) return null
                (MAX_EDGE - start.y) / d.y
            }
        }

        if (t <= 0f || t >= 1f) return null

        val point = add(start, mul(d, t))

        return if (
            point.x in 0f..1f &&
            point.y in 0f..1f
        ) point else null
    }

    private fun confidence(
        strikeDistance: Float,
        coinDistance: Float,
        anglePenalty: Float,
        bank: Boolean
    ): Int {

        val distancePenalty =
            (strikeDistance + coinDistance) * 35f

        val bankCost = if (bank) 12f else 0f

        return (
            95f -
            distancePenalty -
            anglePenalty * 30f -
            bankCost
        ).toInt().coerceIn(10, 90)
    }
}
