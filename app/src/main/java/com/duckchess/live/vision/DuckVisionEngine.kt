package com.duckchess.live.vision

import android.graphics.Bitmap
import android.graphics.Rect
import com.duckchess.live.chess.ChessPosition
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.util.Arrays
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multi-theme 8x8 piece & opening vision engine ported from Desktop duckchess v1.2+:
 * - 384x384 canonical board, 36x36 2-channel signed local-contrast signatures
 * - +/-3px two-stage shift search
 * - CIE LAB interior scanline two-army clustering (theme-free, immune to cartoon outlines & textures)
 * - 0..4 ply opening inference & orientation auto-detection
 * - Persistent 12-Theme Bank + UniversalPiecePriors fallback
 * - GeometricArrowMask neutralization + Coral-Red Premove filter + 3-square Check cosine pair + Checked-King repair
 */
class DuckVisionEngine(private val themeBankFile: File? = null) {
    data class OpeningDetection(
        val fen: String,
        val boardFen: String,
        val orientation: String,
        val movesUci: List<String>,
        val confidence: Float
    )

    data class RecognitionOutput(
        val boardFen: String,
        val labels: CharArray,
        val confidence: Float,
        val whiteBitboard: Long,
        val blackBitboard: Long,
        val occupiedBitboard: Long,
        val highlightedPair: Pair<Int, Int>?,
        val singleHighlightSquare: Int? = null
    )

    private data class ThemeProfile(
        val prototypes: MutableMap<Char, MutableList<FloatArray>>,
        var orientation: String,
        val meanVec: FloatArray,
        val whiteL: Float = Float.NaN,
        val blackL: Float = Float.NaN
    )

    private var activePrototypes: MutableMap<Char, MutableList<FloatArray>> = HashMap()
    private val themeBank: ArrayList<ThemeProfile> = ArrayList()
    private val builtInThemes: List<ThemeProfile> by lazy { loadBuiltInThemeProfiles() }
    private val universalPriors: Map<Char, List<FloatArray>> by lazy { UniversalPiecePriors.buildBaselinePrototypes() }

    @Volatile
    private var calibratedWhiteL: Float = Float.NaN

    @Volatile
    private var calibratedBlackL: Float = Float.NaN

    @Volatile
    var orientation: String = "white"

    val isCalibrated: Boolean
        get() = activePrototypes.isNotEmpty()

    val learnedThemeCount: Int
        get() = themeBank.size

    init {
        loadThemeBank()
    }

    fun clearThemeBank() {
        themeBank.clear()
        activePrototypes.clear()
        calibratedWhiteL = Float.NaN
        calibratedBlackL = Float.NaN
        themeBankFile?.delete()
    }

    fun cropAndCanonicalize(bitmap: Bitmap, boardRect: Rect): IntArray {
        val left = boardRect.left.coerceIn(0, max(0, bitmap.width - 1))
        val top = boardRect.top.coerceIn(0, max(0, bitmap.height - 1))
        val cw = boardRect.width().coerceIn(1, bitmap.width - left)
        val ch = boardRect.height().coerceIn(1, bitmap.height - top)
        val raw = IntArray(cw * ch)
        bitmap.getPixels(raw, 0, cw, left, top, cw, ch)
        return SquareNumberCleaner.clean(BoardDetector.resizeBox(raw, cw, ch, BOARD_SIZE, BOARD_SIZE))
    }

    fun cropAndCanonicalize(pixels: IntArray, w: Int, h: Int, left: Int, top: Int, size: Int): IntArray {
        val l = left.coerceIn(0, max(0, w - 1))
        val t = top.coerceIn(0, max(0, h - 1))
        val s = min(size, min(w - l, h - t)).coerceAtLeast(1)
        val cropped = IntArray(s * s)
        for (y in 0 until s) {
            System.arraycopy(pixels, (t + y) * w + l, cropped, y * s, s)
        }
        return SquareNumberCleaner.clean(BoardDetector.resizeBox(cropped, s, s, BOARD_SIZE, BOARD_SIZE))
    }

    /**
     * Calibrate prototypes from a known FEN & orientation and store into 12-Theme Bank.
     */
    fun calibrate(canonicalPixels: IntArray, boardFen: String, ori: String, arrowMask: BooleanArray? = null): Boolean {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return false
        orientation = if (ori == "black") "black" else "white"
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val protos = HashMap<Char, MutableList<FloatArray>>()

        // Prefer interior files (col 1..6) first so calibrated pawn/piece prototypes avoid edge rank/file labels
        val orderedVis = (0 until 64).sortedBy { vi ->
            val col = vi % 8
            val row = vi / 8
            (if (col == 0 || col == 7) 2 else 0) + (if (row == 0 || row == 7) 1 else 0)
        }
        for (visIdx in orderedVis) {
            val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
            val label = pos.pieceAt(sq)
            val list = protos.getOrPut(label) { ArrayList(4) }
            if (list.size < 4) {
                list.add(sigs[visIdx])
            }
        }
        if (!protos.containsKey('.') || protos.size < 4) return false

        // Record calibrated White & Black lightness priors for sparse <6-piece endgame stability
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)
        val wLs = FloatArray(32)
        val bLs = FloatArray(32)
        var wCount = 0
        var bCount = 0
        for (visIdx in 0 until 64) {
            val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
            val piece = pos.pieceAt(sq)
            if (piece == '.') continue
            val lVal = features.fillLabs[visIdx * 3]
            if (piece.isUpperCase()) {
                if (wCount < wLs.size) wLs[wCount++] = lVal
            } else {
                if (bCount < bLs.size) bLs[bCount++] = lVal
            }
        }
        var wPrior = Float.NaN
        var bPrior = Float.NaN
        if (wCount > 0 && bCount > 0) {
            val medW = medianSlice(wLs, wCount)
            val medB = medianSlice(bLs, bCount)
            if (medW - medB >= 24f) {
                wPrior = medW
                bPrior = medB
            }
        }

        calibratedWhiteL = wPrior
        calibratedBlackL = bPrior
        activePrototypes = protos
        upsertThemeBank(protos, orientation, wPrior, bPrior)
        saveThemeBank()
        return true
    }

    /**
     * Auto-select the closest matching learned or built-in theme for this board frame.
     * Runs mid-game orientation auto-detection when keepOrientation is false,
     * and never overwrites orientation with built-in theme defaults ("white") when inferredOri is null.
     */
    fun selectBestTheme(
        canonicalPixels: IntArray,
        arrowMask: BooleanArray? = null,
        keepOrientation: Boolean = false
    ): Boolean {
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)

        fun findClosest(candidates: List<ThemeProfile>): Pair<ThemeProfile?, Float> {
            var bestProf: ThemeProfile? = null
            var bestMeanDist = Float.MAX_VALUE
            for (profile in candidates) {
                var sum = 0f
                for (visIdx in 0 until 64) {
                    var minD = Float.MAX_VALUE
                    for (protoList in profile.prototypes.values) {
                        for (p in protoList) {
                            val d = zeroShiftMse(sigs[visIdx], p)
                            if (d < minD) minD = d
                        }
                    }
                    sum += minD
                }
                val mean = sum / 64f
                if (mean < bestMeanDist) {
                    bestMeanDist = mean
                    bestProf = profile
                }
            }
            return bestProf to bestMeanDist
        }

        val (bestUser, userDist) = findClosest(themeBank)
        if (bestUser != null && userDist < 0.048f) {
            activePrototypes = bestUser.prototypes
            calibratedWhiteL = bestUser.whiteL
            calibratedBlackL = bestUser.blackL
            if (!keepOrientation) {
                val inferredOri = inferMidGameOrientation(canonicalPixels, sigs, arrowMask)
                orientation = inferredOri ?: bestUser.orientation
            }
            return true
        }

        val (bestBuiltIn, builtInDist) = findClosest(builtInThemes)
        if (bestBuiltIn != null && builtInDist < 0.056f) {
            activePrototypes = bestBuiltIn.prototypes
            calibratedWhiteL = Float.NaN
            calibratedBlackL = Float.NaN
            if (!keepOrientation) {
                val inferredOri = inferMidGameOrientation(canonicalPixels, sigs, arrowMask)
                if (inferredOri != null) {
                    orientation = inferredOri
                }
            }
            return true
        }

        if (!keepOrientation) {
            val inferredOri = inferMidGameOrientation(canonicalPixels, sigs, arrowMask)
            if (inferredOri != null) {
                orientation = inferredOri
            }
        }
        return false
    }

    /**
     * Selects theme (if not calibrated), evaluates orientation evidence carefully
     * (combining inferMidGameOrientation, prototype-matched Pawn distribution on visual rows
     * 4..6 vs 1..3, back-rank King/Rook structure, and preferredOrientation tie-break),
     * updates [orientation], and returns full board recognition.
     */
    fun recognizeBestOrientation(
        canonicalPixels: IntArray,
        arrowMask: BooleanArray? = null,
        preferredOrientation: String? = null
    ): RecognitionOutput {
        if (!isCalibrated) {
            selectBestTheme(canonicalPixels, arrowMask, keepOrientation = true)
        }
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)

        val normPref = when (preferredOrientation) {
            "white" -> "white"
            "black" -> "black"
            else -> null
        }

        val directMidOri = inferMidGameOrientationFromFeatures(sigs, features)
        val evidenceScore = evaluateOrientationEvidence(sigs, features)

        val resolvedOri = when {
            normPref != null -> {
                if (abs(evidenceScore) < 2.25f) {
                    normPref
                } else if (evidenceScore > 0f) {
                    "white"
                } else {
                    "black"
                }
            }
            directMidOri != null -> directMidOri
            evidenceScore >= 1.0f -> "white"
            evidenceScore <= -1.0f -> "black"
            else -> orientation
        }

        orientation = resolvedOri
        return recognizeWithPrecomputed(canonicalPixels, sigs, features, arrowMask)
    }

    private fun inferMidGameOrientation(
        canonicalPixels: IntArray,
        sigs: Array<FloatArray>,
        arrowMask: BooleanArray?
    ): String? {
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)
        return inferMidGameOrientationFromFeatures(sigs, features)
    }

    private fun inferMidGameOrientationFromFeatures(
        sigs: Array<FloatArray>,
        features: ColorFeatures
    ): String? {
        val order = (0 until 64).sortedByDescending { features.occScores[it] }
        var bestK = 0
        var bestRatio = 0f
        for (k in 6..32) {
            val occMin = features.occScores[order[k - 1]]
            val empMax = features.occScores[order[k]]
            if (occMin < 0.10f || empMax > occMin * 0.56f) continue
            val ratio = (occMin + 0.01f) / (empMax + 0.01f)
            if (ratio > bestRatio) {
                bestRatio = ratio
                bestK = k
            }
        }
        if (bestK >= 6 && bestRatio >= 1.85f) {
            val occVis = IntArray(bestK) { order[it] }
            val army = classifyTwoArmyColors(features.fillLabs, occVis)
            if (army.size == bestK) {
                var whiteBottomScore = 0
                for (vi in occVis) {
                    val row = vi / 8
                    val isW = army[vi]?.first == 'w'
                    when {
                        row <= 1 -> whiteBottomScore += if (isW) -2 else 2
                        row == 2 -> whiteBottomScore += if (isW) -1 else 1
                        row == 5 -> whiteBottomScore += if (isW) 1 else -1
                        row >= 6 -> whiteBottomScore += if (isW) 2 else -2
                    }
                }
                if (whiteBottomScore >= 3) return "white"
                if (whiteBottomScore <= -3) return "black"
            }
        }

        // Fallback when |whiteBottomScore| < 3 or bestRatio < 1.85f:
        // combine LAB army row balance with prototype-classified Pawn & back-rank King/Rook asymmetry
        val combined = evaluateOrientationEvidence(sigs, features)
        return when {
            combined >= 2.0f -> "white"
            combined <= -2.0f -> "black"
            else -> null
        }
    }

    private fun evaluateOrientationEvidence(
        sigs: Array<FloatArray>,
        features: ColorFeatures
    ): Float {
        val order = (0 until 64).sortedByDescending { features.occScores[it] }
        var bestK = 0
        var bestRatio = 0f
        for (k in 2..32) {
            val occMin = features.occScores[order[k - 1]]
            val empMax = features.occScores[order[k]]
            if (occMin < 0.10f || empMax > occMin * 0.56f) continue
            val ratio = (occMin + 0.01f) / (empMax + 0.01f)
            if (ratio > bestRatio) {
                bestRatio = ratio
                bestK = k
            }
        }
        if (bestK < 2 || bestRatio < 1.85f) {
            bestK = 0
            bestRatio = 0f
            for (k in 2..32) {
                val occMin = features.occScores[order[k - 1]]
                val empMax = features.occScores[order[k]]
                if (occMin < 0.08f || empMax > occMin * 0.72f) continue
                val ratio = (occMin + 0.01f) / (empMax + 0.01f)
                if (ratio > bestRatio) {
                    bestRatio = ratio
                    bestK = k
                }
            }
        }

        val occVis = if (bestK >= 2 && bestRatio >= 1.38f) {
            IntArray(bestK) { order[it] }
        } else {
            val active = IntArray(32)
            var cnt = 0
            for (i in 0 until min(32, order.size)) {
                val vi = order[i]
                if (features.occScores[vi] >= 0.11f) {
                    active[cnt++] = vi
                }
            }
            if (cnt < 2) return 0f
            active.copyOf(cnt)
        }

        val army = classifyTwoArmyColors(features.fillLabs, occVis)
        val hasArmy = army.size == occVis.size
        var labRowScore = 0f
        if (hasArmy) {
            for (vi in occVis) {
                val row = vi / 8
                val isW = army[vi]?.first == 'w'
                when {
                    row <= 1 -> labRowScore += if (isW) -2f else 2f
                    row == 2 -> labRowScore += if (isW) -1f else 1f
                    row == 5 -> labRowScore += if (isW) 1f else -1f
                    row >= 6 -> labRowScore += if (isW) 2f else -2f
                }
            }
        }

        val protos = resolvePrototypesForSigs(sigs) ?: universalPriors
        val allClasses = protos.keys.toList()
        val whiteClasses = allClasses.filter { it != '.' && it.isUpperCase() }
        val blackClasses = allClasses.filter { it != '.' && it.isLowerCase() }

        val detectedChars = CharArray(64) { '.' }
        var totalPawns = 0
        for (vi in occVis) {
            val pool = if (hasArmy) {
                if (army[vi]?.first == 'w') whiteClasses else blackClasses
            } else {
                allClasses
            }
            if (pool.isEmpty()) continue
            var bestCh = '.'
            var bestD = Float.MAX_VALUE
            for (c in pool) {
                val plist = protos[c] ?: continue
                for (p in plist) {
                    val d = shiftSearchMse(sigs[vi], p)
                    if (d < bestD) {
                        bestD = d
                        bestCh = c
                    }
                }
            }
            detectedChars[vi] = bestCh
            if (bestCh == 'P' || bestCh == 'p') totalPawns++
        }

        val pawnWeight = if (totalPawns <= 1) 0.35f else 1.0f
        var pawnScore = 0f
        var backRankScore = 0f

        for (vi in occVis) {
            val ch = detectedChars[vi]
            if (ch == '.') continue
            val row = vi / 8
            when (ch) {
                'P' -> {
                    when (row) {
                        6 -> pawnScore += 2.2f * pawnWeight
                        4, 5 -> pawnScore += 1.15f * pawnWeight
                        1 -> pawnScore -= 2.2f * pawnWeight
                        2, 3 -> pawnScore -= 1.15f * pawnWeight
                    }
                }
                'p' -> {
                    when (row) {
                        1 -> pawnScore += 2.2f * pawnWeight
                        2, 3 -> pawnScore += 1.15f * pawnWeight
                        6 -> pawnScore -= 2.2f * pawnWeight
                        4, 5 -> pawnScore -= 1.15f * pawnWeight
                    }
                }
                'K', 'R' -> {
                    if (row == 7) backRankScore += 2.0f
                    else if (row == 0) backRankScore -= 2.0f
                }
                'k', 'r' -> {
                    if (row == 0) backRankScore += 2.0f
                    else if (row == 7) backRankScore -= 2.0f
                }
                'Q', 'B', 'N' -> {
                    if (row == 7) backRankScore += 0.9f
                    else if (row == 0) backRankScore -= 0.9f
                }
                'q', 'b', 'n' -> {
                    if (row == 0) backRankScore += 0.9f
                    else if (row == 7) backRankScore -= 0.9f
                }
            }
        }

        return labRowScore * 0.65f + pawnScore + backRankScore
    }

    private fun resolvePrototypesForSigs(sigs: Array<FloatArray>): Map<Char, List<FloatArray>>? {
        if (activePrototypes.isNotEmpty()) return activePrototypes
        if (builtInThemes.isNotEmpty()) {
            var bestProf: ThemeProfile? = null
            var bestMean = Float.MAX_VALUE
            for (profile in builtInThemes) {
                var sum = 0f
                for (visIdx in 0 until 64) {
                    var minD = Float.MAX_VALUE
                    for (protoList in profile.prototypes.values) {
                        for (p in protoList) {
                            val d = zeroShiftMse(sigs[visIdx], p)
                            if (d < minD) minD = d
                        }
                    }
                    sum += minD
                }
                val mean = sum / 64f
                if (mean < bestMean) {
                    bestMean = mean
                    bestProf = profile
                }
            }
            if (bestProf != null && bestMean < 0.056f) {
                return bestProf.prototypes
            }
        }
        return null
    }

    /**
     * Theme-free 0..5 ply opening position & orientation detection in CIE LAB.
     */
    fun inferOpeningPosition(canonicalPixels: IntArray, maxPlies: Int = 5, arrowMask: BooleanArray? = null): OpeningDetection? {
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)

        // 1. Exact 0-ply starting position check
        val energies = FloatArray(64) { idx -> edgeEnergy(sigs[idx]) }
        if (isStandardStartEnergies(energies)) {
            val outer = IntArray(32) { i -> if (i < 16) i else 48 + (i - 16) }
            val army = classifyTwoArmyColors(features.fillLabs, outer)
            if (army.size == 32) {
                var topW = 0; var botW = 0; var confSum = 0f
                for (i in 0 until 16) {
                    if (army[i]?.first == 'w') topW++
                    confSum += army[i]?.second ?: 0f
                }
                for (i in 48 until 64) {
                    if (army[i]?.first == 'w') botW++
                    confSum += army[i]?.second ?: 0f
                }
                val topB = 16 - topW
                val botB = 16 - botW
                val meanConf = confSum / 32f
                if (botW >= 14 && topB >= 14) {
                    return OpeningDetection(
                        ChessPosition.STARTING_FEN,
                        ChessPosition.STARTING_BOARD_FEN,
                        "white",
                        emptyList(),
                        meanConf
                    )
                }
                if (botB >= 14 && topW >= 14) {
                    return OpeningDetection(
                        ChessPosition.STARTING_FEN,
                        ChessPosition.STARTING_BOARD_FEN,
                        "black",
                        emptyList(),
                        meanConf
                    )
                }
            }
        }

        if (maxPlies < 1) return null

        // 2. Early opening 1..maxPlies check (28..32 pieces)
        val order = (0 until 64).sortedByDescending { features.occScores[it] }
        var bestK = 0
        var bestRatio = 0f
        for (k in 28..32) {
            val occMin = features.occScores[order[k - 1]]
            val empMax = features.occScores[order[k]]
            if (occMin < 0.12f || empMax > occMin * 0.52f) continue
            val ratio = (occMin + 0.01f) / (empMax + 0.01f)
            if (ratio > bestRatio) {
                bestRatio = ratio
                bestK = k
            }
        }
        if (bestK < 28 || bestRatio < 2.0f) return null

        val occVis = IntArray(bestK) { order[it] }
        val armyMap = classifyTwoArmyColors(features.fillLabs, occVis)
        if (armyMap.size != bestK) return null
        var confAcc = 0f
        var minConf = Float.MAX_VALUE
        for (entry in armyMap.values) {
            val c = entry.second
            confAcc += c
            if (c < minConf) minConf = c
        }
        val meanArmyConf = confAcc / bestK.toFloat()
        if (meanArmyConf < 0.38f || minConf < 0.24f) return null

        val wVis = armyMap.filter { it.value.first == 'w' }.keys
        val bVis = armyMap.filter { it.value.first == 'b' }.keys
        if (wVis.size !in 14..16 || bVis.size !in 14..16) return null

        val topW = wVis.count { it < 16 }
        val topB = bVis.count { it < 16 }
        val botW = wVis.count { it >= 48 }
        val botB = bVis.count { it >= 48 }
        val inferredOri = when {
            botW >= 12 && topB >= 12 && topW == 0 && botB == 0 -> "white"
            botB >= 12 && topW >= 12 && topB == 0 && botW == 0 -> "black"
            else -> return null
        }

        var obsWhite = 0L
        for (vi in wVis) obsWhite = obsWhite or (1L shl ChessPosition.visualIndexToSquare(vi, inferredOri))
        var obsBlack = 0L
        for (vi in bVis) obsBlack = obsBlack or (1L shl ChessPosition.visualIndexToSquare(vi, inferredOri))

        val hlVis = inferHighlightedVisualPair(canonicalPixels, arrowMask)
        val hlSet = if (hlVis != null) {
            setOf(
                ChessPosition.visualIndexToSquare(hlVis.first, inferredOri),
                ChessPosition.visualIndexToSquare(hlVis.second, inferredOri)
            )
        } else emptySet()

        data class Node(val pos: ChessPosition, val moves: List<ChessPosition.Move>)
        var frontier = listOf(Node(ChessPosition.start(), emptyList()))
        for (depth in 1..maxPlies) {
            val rem = maxPlies - depth
            val nextFrontier = ArrayList<Node>()
            var matches = ArrayList<Node>()
            for (parent in frontier) {
                for (mv in parent.pos.legalMoves()) {
                    val cand = parent.pos.applyMove(mv)
                    val diffBits = java.lang.Long.bitCount(cand.whiteBitboard xor obsWhite) +
                        java.lang.Long.bitCount(cand.blackBitboard xor obsBlack)
                    if (diffBits == 0) {
                        matches.add(Node(cand, parent.moves + mv))
                    } else if (rem > 0 && diffBits <= 3 * rem && nextFrontier.size < 3000) {
                        nextFrontier.add(Node(cand, parent.moves + mv))
                    }
                }
            }
            if (matches.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hlMatches = matches.filter { setOf(it.moves.last().from, it.moves.last().to) == hlSet }
                    if (hlMatches.isNotEmpty()) {
                        matches = ArrayList(hlMatches)
                    } else if (depth < maxPlies) {
                        frontier = nextFrontier
                        continue
                    }
                }
                val unique = LinkedHashMap<String, Node>()
                for (m in matches) unique.putIfAbsent(m.pos.posKey(), m)
                if (unique.size == 1) {
                    val chosen = unique.values.first()
                    val bfen = chosen.pos.boardFen()
                    if (java.lang.Long.bitCount(chosen.pos.occupiedBitboard) >= 28) {
                        return OpeningDetection(
                            chosen.pos.toFen(),
                            bfen,
                            inferredOri,
                            chosen.moves.map { it.uci() },
                            meanArmyConf
                        )
                    }
                }
                return null
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }
        return null
    }

    /**
     * Full frame recognition: prototype +/-3px shift search + CIE LAB occupancy/colors +
     * highlight/premove filtering + universal legal chess piece-count, non-adjacent King, & back-rank repair.
     */
    fun recognize(canonicalPixels: IntArray, arrowMask: BooleanArray? = null): RecognitionOutput {
        val sigs = extractAllSignatures(canonicalPixels, arrowMask)
        val features = extractBoardColorFeatures(canonicalPixels, sigs, arrowMask)
        return recognizeWithPrecomputed(canonicalPixels, sigs, features, arrowMask)
    }

    private fun recognizeWithPrecomputed(
        canonicalPixels: IntArray,
        sigs: Array<FloatArray>,
        features: ColorFeatures,
        arrowMask: BooleanArray?
    ): RecognitionOutput {
        val (whiteBb, blackBb, occBb) = computeBitboards(features)

        // Auto-resolve built-in theme prototypes when uncalibrated so mid-game sync works out-of-the-box
        val protos: Map<Char, List<FloatArray>>? = resolvePrototypesForSigs(sigs)

        val labels = CharArray(64) { '.' }
        val sqClassDists = Array(64) { HashMap<Char, Float>(8) }
        var confSum = 0f

        if (protos != null) {
            val allClasses = protos.keys.toList()
            val whiteClasses = allClasses.filter { it != '.' && it.isUpperCase() }
            val blackClasses = allClasses.filter { it != '.' && it.isLowerCase() }
            val step = BOARD_SIZE / 8

            for (visIdx in 0 until 64) {
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val bit = 1L shl sq
                val maskFrac = if (arrowMask != null) squareMaskFraction(arrowMask, visIdx, step) else 0f
                val sqMask36 = if (arrowMask != null && maskFrac in 0.08f..0.88f) {
                    buildSquareMask36(arrowMask, visIdx, step)
                } else null

                // CIE LAB 2-army bitboards already exclude arrowMask pixels! As long as >=12% of
                // the inner square is unmasked (even under 3 arrows + ★ badge, ~35-40% is unmasked),
                // gate empty vs white-piece vs black-piece strictly by CIE LAB!
                if (occBb != 0L && maskFrac < 0.88f) {
                    if ((occBb and bit) == 0L) {
                        labels[visIdx] = '.'
                        confSum += 0.94f
                        continue
                    }
                    val isW = (whiteBb and bit) != 0L
                    val armyClasses = if (isW) whiteClasses else blackClasses
                    if (armyClasses.isNotEmpty()) {
                        val sqSig = sigs[visIdx]
                        var bestChar = armyClasses[0]
                        var bestDist = Float.MAX_VALUE
                        var secondDist = Float.MAX_VALUE
                        for (c in armyClasses) {
                            var classMin = Float.MAX_VALUE
                            for (p in protos[c]!!) {
                                val d = if (sqMask36 != null) maskedShiftSearchMse(sqSig, p, sqMask36) else shiftSearchMse(sqSig, p)
                                if (d < classMin) classMin = d
                            }
                            sqClassDists[sq][c] = classMin
                            if (classMin < bestDist) {
                                secondDist = bestDist
                                bestDist = classMin
                                bestChar = c
                            } else if (classMin < secondDist) {
                                secondDist = classMin
                            }
                        }
                        labels[visIdx] = bestChar
                        val margin = if (secondDist > 1e-6f && secondDist < Float.MAX_VALUE) {
                            ((secondDist - bestDist) / secondDist).coerceAtLeast(0f)
                        } else 1f
                        val absConf = 1f / (1f + bestDist * 12f)
                        confSum += (0.7f * margin + 0.3f * absConf).coerceIn(0f, 1f)
                        continue
                    }
                }

                val sqSig = sigs[visIdx]
                var bestChar = '.'
                var bestDist = Float.MAX_VALUE
                var secondDist = Float.MAX_VALUE
                for (c in allClasses) {
                    var classMin = Float.MAX_VALUE
                    for (p in protos[c]!!) {
                        val d = shiftSearchMse(sqSig, p)
                        if (d < classMin) classMin = d
                    }
                    if (c != '.') sqClassDists[sq][c] = classMin
                    if (classMin < bestDist) {
                        secondDist = bestDist
                        bestDist = classMin
                        bestChar = c
                    } else if (classMin < secondDist) {
                        secondDist = classMin
                    }
                }
                labels[visIdx] = bestChar
                val margin = if (secondDist > 1e-6f) ((secondDist - bestDist) / secondDist).coerceAtLeast(0f) else 1f
                val absConf = 1f / (1f + bestDist * 12f)
                confSum += (0.7f * margin + 0.3f * absConf).coerceIn(0f, 1f)
            }
        } else {
            // Uncalibrated mid-game fallback using UniversalPiecePriors + CIE LAB army colors
            for (visIdx in 0 until 64) {
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val bit = 1L shl sq
                if ((occBb and bit) == 0L) {
                    labels[visIdx] = '.'
                    confSum += 0.8f
                    continue
                }
                val isW = (whiteBb and bit) != 0L
                val sqSig = sigs[visIdx]
                val candidates = if (isW) "PNBRQK" else "pnbrqk"
                var bestChar = if (isW) 'P' else 'p'
                var bestDist = Float.MAX_VALUE
                for (c in candidates) {
                    var classMin = Float.MAX_VALUE
                    for (p in universalPriors[c].orEmpty()) {
                        val d = shiftSearchMse(sqSig, p)
                        if (d < classMin) classMin = d
                    }
                    sqClassDists[sq][c] = classMin
                    if (classMin < bestDist) {
                        bestDist = classMin
                        bestChar = c
                    }
                }
                labels[visIdx] = bestChar
                confSum += (1f / (1f + bestDist * 10f)).coerceIn(0f, 1f)
            }
        }

        val activeModel = protos ?: universalPriors
        val (repairedFen, finalWhiteBb, finalBlackBb) = repairToLegalChessBoard(
            sigs = sigs,
            protos = activeModel,
            sqClassDists = sqClassDists,
            fillLabs = features.fillLabs,
            boardFen = labelsToBoardFen(labels),
            occBb = occBb,
            whiteBb = whiteBb,
            blackBb = blackBb
        )

        val (hlVisPair, hlVisSingle) = inferHighlightedVisualSquares(canonicalPixels, arrowMask)
        val hlSquares = if (hlVisPair != null) {
            ChessPosition.visualIndexToSquare(hlVisPair.first, orientation) to
                ChessPosition.visualIndexToSquare(hlVisPair.second, orientation)
        } else null
        val singleHlSquare = if (hlVisSingle != null) {
            ChessPosition.visualIndexToSquare(hlVisSingle, orientation)
        } else null

        return RecognitionOutput(
            boardFen = repairedFen,
            labels = labels,
            confidence = confSum / 64f,
            whiteBitboard = finalWhiteBb,
            blackBitboard = finalBlackBb,
            occupiedBitboard = finalWhiteBb or finalBlackBb,
            highlightedPair = hlSquares,
            singleHighlightSquare = singleHlSquare
        )
    }

    private fun kingsChebyshevDist(sqA: Int, sqB: Int): Int {
        return max(abs((sqA shr 3) - (sqB shr 3)), abs((sqA and 7) - (sqB and 7)))
    }

    /**
     * Ensures recognized mid-game/endgame boards always satisfy fundamental legal chess constraints:
     * 1) 0 pawns on Rank 1 or Rank 8
     * 2) Cross-army King flip when raw King counts are (2, 0) or (0, 2) so endgame highlight/glow
     *    never turns a real King into a Queen and a Pawn into an adjacent fake King
     * 3) Exactly 1 White King 'K' and 1 Black King 'k' with non-adjacency (Chebyshev distance >= 2)
     * 4) At most 8 White Pawns 'P' and 8 Black Pawns 'p'
     */
    private fun repairToLegalChessBoard(
        sigs: Array<FloatArray>,
        protos: Map<Char, List<FloatArray>>,
        sqClassDists: Array<HashMap<Char, Float>>,
        fillLabs: FloatArray,
        boardFen: String,
        occBb: Long,
        whiteBb: Long,
        blackBb: Long
    ): Triple<String, Long, Long> {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return Triple(boardFen, whiteBb, blackBb)
        val initWk = pos.kingSquare(true)
        val initBk = pos.kingSquare(false)
        if (pos.isPlausiblePieceCounts() && initWk >= 0 && initBk >= 0 && kingsChebyshevDist(initWk, initBk) >= 2) {
            return Triple(boardFen, whiteBb, blackBb)
        }

        val repaired = pos.board.copyOf()
        var adjWhiteBb = whiteBb
        var adjBlackBb = blackBb

        fun distFor(sq: Int, ch: Char): Float {
            sqClassDists[sq][ch]?.let { return it }
            val list = protos[ch] ?: universalPriors[ch] ?: return 1f
            val visIdx = ChessPosition.squareToVisualIndex(sq, orientation)
            var minD = Float.MAX_VALUE
            for (p in list) {
                val d = shiftSearchMse(sigs[visIdx], p)
                if (d < minD) minD = d
            }
            sqClassDists[sq][ch] = minD
            return minD
        }

        fun bestReplacement(sq: Int, candidates: String): Char {
            var bestC = candidates[0]
            var bestD = Float.MAX_VALUE
            for (c in candidates) {
                val d = distFor(sq, c)
                if (d < bestD) {
                    bestD = d
                    bestC = c
                }
            }
            return bestC
        }

        fun squareLightness(sq: Int): Float {
            val vis = ChessPosition.squareToVisualIndex(sq, orientation)
            return fillLabs[vis * 3]
        }

        // 1. Replace any impossible pawns on Rank 1 (rank 0) or Rank 8 (rank 7)
        for (sq in 0 until 64) {
            val rank = sq shr 3
            if (rank != 0 && rank != 7) continue
            if (repaired[sq] == 'P') {
                repaired[sq] = bestReplacement(sq, "NBRQ")
            } else if (repaired[sq] == 'p') {
                repaired[sq] = bestReplacement(sq, "nbrq")
            }
        }

        // 2a. Cross-army King flip when raw King counts are (2, 0) or (0, 2)
        val rawWk = (0 until 64).filter { repaired[it] == 'K' }
        val rawBk = (0 until 64).filter { repaired[it] == 'k' }
        if (rawWk.size == 2 && rawBk.isEmpty() && kingsChebyshevDist(rawWk[0], rawWk[1]) >= 2) {
            val s0 = rawWk[0]
            val s1 = rawWk[1]
            val l0 = squareLightness(s0)
            val l1 = squareLightness(s1)
            val flipToBlack = if (abs(l0 - l1) >= 2f) {
                if (l0 <= l1) s0 else s1
            } else {
                val m0 = distFor(s0, 'k') - distFor(s0, 'K')
                val m1 = distFor(s1, 'k') - distFor(s1, 'K')
                if (m0 <= m1) s0 else s1
            }
            repaired[flipToBlack] = 'k'
            val bit = 1L shl flipToBlack
            adjWhiteBb = adjWhiteBb and bit.inv()
            adjBlackBb = adjBlackBb or bit
        } else if (rawBk.size == 2 && rawWk.isEmpty() && kingsChebyshevDist(rawBk[0], rawBk[1]) >= 2) {
            val s0 = rawBk[0]
            val s1 = rawBk[1]
            val l0 = squareLightness(s0)
            val l1 = squareLightness(s1)
            val flipToWhite = if (abs(l0 - l1) >= 2f) {
                if (l0 >= l1) s0 else s1
            } else {
                val m0 = distFor(s0, 'K') - distFor(s0, 'k')
                val m1 = distFor(s1, 'K') - distFor(s1, 'k')
                if (m0 <= m1) s0 else s1
            }
            repaired[flipToWhite] = 'K'
            val bit = 1L shl flipToWhite
            adjBlackBb = adjBlackBb and bit.inv()
            adjWhiteBb = adjWhiteBb or bit
        }

        // 2b. Enforce exact 1 White King 'K' and 1 Black King 'k' with King non-adjacency
        for ((kingChar, isWhite) in listOf('K' to true, 'k' to false)) {
            val armyBb = if (isWhite) adjWhiteBb else adjBlackBb
            val otherKingChar = if (isWhite) 'k' else 'K'
            val nonKingAll = if (isWhite) "QRBNP" else "qrbnp"
            val nonKingBackRank = if (isWhite) "QRBN" else "qrbn"
            val kingSquares = (0 until 64).filter { repaired[it] == kingChar }
            val otherKingSq = (0 until 64).firstOrNull { repaired[it] == otherKingChar } ?: -1

            if (kingSquares.size > 1) {
                val validPool = if (otherKingSq >= 0) {
                    kingSquares.filter { kingsChebyshevDist(it, otherKingSq) >= 2 }.ifEmpty { kingSquares }
                } else kingSquares
                val keeper = validPool.minByOrNull { sq ->
                    val rank = sq shr 3
                    val alts = if (rank == 0 || rank == 7) nonKingBackRank else nonKingAll
                    val altBest = alts.minOf { distFor(sq, it) }
                    distFor(sq, kingChar) - altBest
                }
                for (sq in kingSquares) {
                    if (sq != keeper) {
                        val rank = sq shr 3
                        val alts = if (rank == 0 || rank == 7) nonKingBackRank else nonKingAll
                        repaired[sq] = bestReplacement(sq, alts)
                    }
                }
            } else if (kingSquares.isEmpty()) {
                fun findBestKingCandidate(requireSameArmy: Boolean, requireNonAdjacent: Boolean): Int {
                    var bestSq = -1
                    var bestScore = Float.MAX_VALUE
                    for (sq in 0 until 64) {
                        val bit = 1L shl sq
                        val existing = repaired[sq]
                        if (existing == 'K' || existing == 'k') continue
                        if (requireNonAdjacent && otherKingSq >= 0 && kingsChebyshevDist(sq, otherKingSq) < 2) continue
                        val occupied = if (occBb != 0L) (occBb and bit) != 0L else existing != '.'
                        if (!occupied) continue
                        if (requireSameArmy) {
                            val belongsToArmy = if (armyBb != 0L) {
                                (armyBb and bit) != 0L
                            } else {
                                existing != '.' && existing.isUpperCase() == isWhite
                            }
                            if (!belongsToArmy) continue
                        }
                        val rank = sq shr 3
                        val alts = if (rank == 0 || rank == 7) nonKingBackRank else nonKingAll
                        val altBest = alts.minOf { distFor(sq, it) }
                        val score = distFor(sq, kingChar) - 0.55f * altBest
                        if (score < bestScore) {
                            bestScore = score
                            bestSq = sq
                        }
                    }
                    return bestSq
                }

                var bestSq = findBestKingCandidate(requireSameArmy = true, requireNonAdjacent = true)
                if (bestSq < 0) {
                    // Cross-army fallback before ever violating King non-adjacency!
                    bestSq = findBestKingCandidate(requireSameArmy = false, requireNonAdjacent = true)
                }
                if (bestSq < 0) {
                    bestSq = findBestKingCandidate(requireSameArmy = true, requireNonAdjacent = false)
                }
                if (bestSq >= 0) {
                    repaired[bestSq] = kingChar
                    val bit = 1L shl bestSq
                    if (isWhite) {
                        adjWhiteBb = adjWhiteBb or bit
                        adjBlackBb = adjBlackBb and bit.inv()
                    } else {
                        adjBlackBb = adjBlackBb or bit
                        adjWhiteBb = adjWhiteBb and bit.inv()
                    }
                }
            }
        }

        // 2c. Final King non-adjacency repair if raw (1, 1) Kings were detected on adjacent squares
        val curWk = (0 until 64).firstOrNull { repaired[it] == 'K' } ?: -1
        val curBk = (0 until 64).firstOrNull { repaired[it] == 'k' } ?: -1
        if (curWk >= 0 && curBk >= 0 && kingsChebyshevDist(curWk, curBk) < 2) {
            fun altsFor(sq: Int, white: Boolean): String {
                val r = sq shr 3
                return if (r == 0 || r == 7) {
                    if (white) "QRBN" else "qrbn"
                } else {
                    if (white) "QRBNP" else "qrbnp"
                }
            }

            fun bestRelocateKing(kingCh: Char, white: Boolean, fixedOtherKing: Int, excludeSq: Int): Pair<Int, Float> {
                var bestSq = -1
                var bestCost = Float.MAX_VALUE
                val armyBb = if (white) adjWhiteBb else adjBlackBb
                for (pass in 0..1) {
                    for (sq in 0 until 64) {
                        if (sq == fixedOtherKing || sq == excludeSq) continue
                        if (kingsChebyshevDist(sq, fixedOtherKing) < 2) continue
                        val bit = 1L shl sq
                        val existing = repaired[sq]
                        val occupied = if (occBb != 0L) (occBb and bit) != 0L else existing != '.'
                        if (!occupied) continue
                        val sameArmy = if (armyBb != 0L) (armyBb and bit) != 0L else (existing != '.' && existing.isUpperCase() == white)
                        if (pass == 0 && !sameArmy) continue
                        val alts = altsFor(sq, white)
                        val altBest = alts.minOf { distFor(sq, it) }
                        val cost = distFor(sq, kingCh) - 0.55f * altBest + (if (sameArmy) 0f else 0.04f)
                        if (cost < bestCost) {
                            bestCost = cost
                            bestSq = sq
                        }
                    }
                    if (bestSq >= 0) break
                }
                return bestSq to bestCost
            }

            val wDemoteCost = altsFor(curWk, true).minOf { distFor(curWk, it) } - distFor(curWk, 'K')
            val bDemoteCost = altsFor(curBk, false).minOf { distFor(curBk, it) } - distFor(curBk, 'k')
            val (newBk, newBkCost) = bestRelocateKing('k', false, curWk, curBk)
            val (newWk, newWkCost) = bestRelocateKing('K', true, curBk, curWk)

            val moveBlackTotal = if (newBk >= 0) bDemoteCost + newBkCost else Float.MAX_VALUE
            val moveWhiteTotal = if (newWk >= 0) wDemoteCost + newWkCost else Float.MAX_VALUE

            if (newBk >= 0 && moveBlackTotal <= moveWhiteTotal) {
                repaired[curBk] = bestReplacement(curBk, altsFor(curBk, false))
                repaired[newBk] = 'k'
                val bit = 1L shl newBk
                adjBlackBb = adjBlackBb or bit
                adjWhiteBb = adjWhiteBb and bit.inv()
            } else if (newWk >= 0) {
                repaired[curWk] = bestReplacement(curWk, altsFor(curWk, true))
                repaired[newWk] = 'K'
                val bit = 1L shl newWk
                adjWhiteBb = adjWhiteBb or bit
                adjBlackBb = adjBlackBb and bit.inv()
            }
        }

        // 3. Cap Pawns at <= 8 per side
        for ((pawnChar, officers) in listOf('P' to "NBRQ", 'p' to "nbrq")) {
            val pawnSqs = (0 until 64).filter { repaired[it] == pawnChar }
            if (pawnSqs.size > 8) {
                val sortedByWorstPawn = pawnSqs.sortedByDescending { sq ->
                    val bestOffDist = officers.minOf { distFor(sq, it) }
                    distFor(sq, pawnChar) - bestOffDist
                }
                for (sq in sortedByWorstPawn.take(pawnSqs.size - 8)) {
                    repaired[sq] = bestReplacement(sq, officers)
                }
            }
        }

        val finalFen = ChessPosition.fromFen("${boardArrayToFen(repaired)} w - - 0 1")?.boardFen() ?: boardFen
        return Triple(finalFen, adjWhiteBb, adjBlackBb)
    }

    /**
     * Coral-red + Pink/Magenta/Indigo premove filter (preserving cyan last-move highlights on Blue boards) +
     * Lichess olive-green opposite-parity implied-overlay & blue-drop pair matching +
     * 3-square check-glow cosine pair recovery + 1-square capture highlight detection.
     */
    fun inferHighlightedVisualPair(canonicalPixels: IntArray, arrowMask: BooleanArray? = null): Pair<Int, Int>? {
        return detectHighlightedMovePair(canonicalPixels, arrowMask).first
    }

    private fun inferHighlightedVisualSquares(
        canonicalPixels: IntArray,
        arrowMask: BooleanArray? = null
    ): Pair<Pair<Int, Int>?, Int?> = detectHighlightedMovePair(canonicalPixels, arrowMask)

    private fun detectHighlightedMovePair(
        canonicalPixels: IntArray,
        arrowMask: BooleanArray? = null
    ): Pair<Pair<Int, Int>?, Int?> {
        val step = BOARD_SIZE / 8
        val colors = Array(64) { FloatArray(3) } // [0]=B, [1]=G, [2]=R
        val borderUnmasked = BooleanArray(64)
        val scratchB = FloatArray(320)
        val scratchG = FloatArray(320)
        val scratchR = FloatArray(320)

        for (idx in 0 until 64) {
            val r = idx / 8
            val c = idx % 8
            val unmaskedCount = sampleSquareBackgroundBgr(
                canonical = canonicalPixels,
                y0 = r * step,
                x0 = c * step,
                step = step,
                arrowMask = arrowMask,
                allowMaskedFallback = false,
                outBgr = colors[idx],
                bufB = scratchB,
                bufG = scratchG,
                bufR = scratchR
            )
            borderUnmasked[idx] = unmaskedCount >= 6
        }

        val deltas = Array(64) { FloatArray(3) }
        val distances = FloatArray(64)
        val medB = FloatArray(2)
        val medG = FloatArray(2)
        val medR = FloatArray(2)
        val pBufB = FloatArray(32)
        val pBufG = FloatArray(32)
        val pBufR = FloatArray(32)

        for (parity in 0..1) {
            var cnt = 0
            for (idx in 0 until 64) {
                if ((((idx / 8) + (idx % 8)) and 1) == parity && borderUnmasked[idx]) {
                    pBufB[cnt] = colors[idx][0]
                    pBufG[cnt] = colors[idx][1]
                    pBufR[cnt] = colors[idx][2]
                    cnt++
                }
            }
            if (cnt == 0) return null to null
            val mb = medianSlice(pBufB, cnt)
            val mg = medianSlice(pBufG, cnt)
            val mr = medianSlice(pBufR, cnt)
            medB[parity] = mb
            medG[parity] = mg
            medR[parity] = mr

            for (idx in 0 until 64) {
                if ((((idx / 8) + (idx % 8)) and 1) != parity) continue
                if (!borderUnmasked[idx]) {
                    deltas[idx][0] = 0f; deltas[idx][1] = 0f; deltas[idx][2] = 0f
                    distances[idx] = 0f
                } else {
                    val db = colors[idx][0] - mb
                    val dg = colors[idx][1] - mg
                    val dr = colors[idx][2] - mr
                    deltas[idx][0] = db; deltas[idx][1] = dg; deltas[idx][2] = dr
                    distances[idx] = sqrt(db * db + dg * dg + dr * dr)
                }
            }
        }

        val bgSep = sqrt(
            (medB[0] - medB[1]) * (medB[0] - medB[1]) +
                (medG[0] - medG[1]) * (medG[0] - medG[1]) +
                (medR[0] - medR[1]) * (medR[0] - medR[1])
        )

        val ranked = (0 until 64).sortedByDescending { distances[it] }
        val first = ranked[0]; val second = ranked[1]; val third = ranked[2]; val fourth = ranked[3]

        fun isPremoveOrCheckTint(idx: Int): Boolean {
            if (!borderUnmasked[idx]) return false
            val b = colors[idx][0]; val g = colors[idx][1]; val r = colors[idx][2]
            val db = deltas[idx][0]; val dg = deltas[idx][1]; val dr = deltas[idx][2]

            // 1. Coral-red premove / check glow (Chess.com & Lichess red)
            val redShift = dr - max(db, dg)
            val redAbs = r - max(b, g)
            if (redShift >= 28f && redAbs >= 34f) return true

            // 2. Pink / magenta premove (both R and B exceed G; never matches cyan where G >> R)
            if ((r - g) >= 24f && (b - g) >= 20f && ((dr - dg) + (db - dg)) >= 20f) return true

            // 3. Deep dark-indigo / violet premove (Lichess rgba(20, 30, 85, 0.5) where R and G both darken sharply,
            // unlike cyan last-move highlights on Blue boards where G stays bright / increases)
            return (db - dg) >= 26f && (b - g) >= 22f && dg <= -24f && dr <= -24f
        }

        fun areCompatibleHighlightPair(a: Int, b: Int, minCos: Float = 0.84f, minMagRatio: Float = 0.52f): Boolean {
            val distA = distances[a]
            val distB = distances[b]
            if (distA < 16f || distB < 16f) return false
            val magRatio = min(distA, distB) / max(distA, distB).coerceAtLeast(1e-6f)
            val cosAb = cosineSim(deltas[a], distA, deltas[b], distB)
            if (cosAb >= minCos && magRatio >= minMagRatio) return true

            // Consistent yellow-green / olive-green blue-drop on both squares (ΔB < -18 && ΔG - ΔB > 18)
            val ygA = deltas[a][0] < -18f && (deltas[a][1] - deltas[a][0]) > 18f
            val ygB = deltas[b][0] < -18f && (deltas[b][1] - deltas[b][0]) > 18f
            if (ygA && ygB && magRatio >= 0.34f) return true

            // Opposite-parity implied-overlay check: C_implied = (C_obs - (1 - 0.42) * C_med) / 0.42
            // Handles Lichess olive-green rgba(155, 199, 0, 0.41) & translucent highlights whose RGB sits
            // between dark and light square medians (causing raw ΔR / ΔG to flip sign across parities).
            val parA = ((a / 8) + (a % 8)) and 1
            val parB = ((b / 8) + (b % 8)) and 1
            if (parA != parB && magRatio >= 0.32f) {
                val alpha = 0.42f
                val keep = 1f - alpha
                val impBa = (colors[a][0] - keep * medB[parA]) / alpha
                val impGa = (colors[a][1] - keep * medG[parA]) / alpha
                val impRa = (colors[a][2] - keep * medR[parA]) / alpha

                val impBb = (colors[b][0] - keep * medB[parB]) / alpha
                val impGb = (colors[b][1] - keep * medG[parB]) / alpha
                val impRb = (colors[b][2] - keep * medR[parB]) / alpha

                val dImpB = impBa - impBb
                val dImpG = impGa - impGb
                val dImpR = impRa - impRb
                val impDiff = sqrt(dImpB * dImpB + dImpG * dImpG + dImpR * dImpR)
                val maxImpDiff = max(25f, bgSep * 0.35f)
                if (impDiff <= maxImpDiff) return true
            }
            return false
        }

        val hasPremoveTint = ranked.take(4).any { distances[it] >= 18f && isPremoveOrCheckTint(it) }
        if (hasPremoveTint) {
            val clean = ranked.take(10).filter { !isPremoveOrCheckTint(it) }
            if (clean.isEmpty()) return null to null
            if (clean.size >= 2) {
                val a = clean[0]; val b = clean[1]
                val c = if (clean.size >= 3) clean[2] else b
                if (distances[b] >= 18f) {
                    if (distances[b] >= 25f && distances[b] >= max(1f, distances[c]) * 2.2f) return (a to b) to null
                    if (distances[b] >= max(1f, distances[c]) * 1.45f && areCompatibleHighlightPair(a, b)) return (a to b) to null
                }
            }
            val topSingle = clean[0]
            val nextDist = if (clean.size >= 2) distances[clean[1]] else 0f
            if (distances[topSingle] >= 28f && nextDist < 16f && distances[topSingle] >= max(1f, nextDist) * 2.5f) {
                return null to topSingle
            }
            return null to null
        }

        if (distances[second] >= 25f && distances[second] >= max(1f, distances[third]) * 2.5f) {
            return (first to second) to null
        }

        if (distances[second] >= 18f && distances[second] >= max(1f, distances[third]) * 1.48f) {
            if (areCompatibleHighlightPair(first, second, minCos = 0.85f, minMagRatio = 0.55f)) {
                val thirdLooksPaired = distances[third] > 14f &&
                    (areCompatibleHighlightPair(first, third) || areCompatibleHighlightPair(second, third))
                if (distances[second] >= max(1f, distances[third]) * 1.85f || !thirdLooksPaired) {
                    return (first to second) to null
                }
            }
        }

        if (distances[third] >= 18f && distances[third] >= max(1f, distances[fourth]) * 1.45f) {
            val pairs = listOf(Triple(first, second, third), Triple(first, third, second), Triple(second, third, first))
            val matching = ArrayList<Pair<Int, Int>>(2)
            for ((a, b, c) in pairs) {
                val cosAc = cosineSim(deltas[a], distances[a], deltas[c], distances[c])
                val cosBc = cosineSim(deltas[b], distances[b], deltas[c], distances[c])
                val cIncompatible = max(cosAc, cosBc) < 0.65f &&
                    !areCompatibleHighlightPair(a, c) &&
                    !areCompatibleHighlightPair(b, c)
                if (areCompatibleHighlightPair(a, b) && cIncompatible) {
                    matching.add(a to b)
                }
            }
            if (matching.size == 1) return matching[0] to null
        }

        // Single-square highlight fallback (e.g. CHECKMATE! capture 15...c5xb4 where only c5 is yellow)
        if (distances[first] >= 28f && distances[second] < 16f && distances[first] >= max(1f, distances[second]) * 2.5f) {
            return null to first
        }
        return null to null
    }

    private fun squareBackgroundBgr(
        canonical: IntArray,
        y0: Int,
        x0: Int,
        step: Int,
        arrowMask: BooleanArray?
    ): FloatArray {
        val out = FloatArray(3)
        val bufB = FloatArray(320)
        val bufG = FloatArray(320)
        val bufR = FloatArray(320)
        sampleSquareBackgroundBgr(
            canonical = canonical,
            y0 = y0,
            x0 = x0,
            step = step,
            arrowMask = arrowMask,
            allowMaskedFallback = true,
            outBgr = out,
            bufB = bufB,
            bufG = bufG,
            bufR = bufR
        )
        return out
    }

    /**
     * Samples upper border strip (dy in 3..6, dx in 10..37) and mid-side strips
     * (dy in 12..30, dx in 3..6 and 41..44) on a 48x48 square so wide cburnett piece bases
     * (dy = 40..43), rank/file corner labels, and 4-corner Lichess capture triangles never
     * pollute background medians. Uses primitive FloatArray sorting (zero boxing).
     */
    private fun sampleSquareBackgroundBgr(
        canonical: IntArray,
        y0: Int,
        x0: Int,
        step: Int,
        arrowMask: BooleanArray?,
        allowMaskedFallback: Boolean,
        outBgr: FloatArray,
        bufB: FloatArray,
        bufG: FloatArray,
        bufR: FloatArray
    ): Int {
        val topDyStart = (3 * step) / 48
        val topDyEnd = max(topDyStart, (6 * step) / 48)
        val topDxStart = (10 * step) / 48
        val topDxEnd = min(step - 1, (37 * step) / 48)

        val sideDyStart = (12 * step) / 48
        val sideDyEnd = min(step - 1, (30 * step) / 48)
        val leftDxStart = (3 * step) / 48
        val leftDxEnd = max(leftDxStart, (6 * step) / 48)
        val rightDxStart = (41 * step) / 48
        val rightDxEnd = min(step - 1, (44 * step) / 48)

        fun collect(ignoreMask: Boolean): Int {
            var count = 0
            for (dy in topDyStart..topDyEnd) {
                val rowOff = (y0 + dy) * BOARD_SIZE + x0
                for (dx in topDxStart..topDxEnd) {
                    val idx = rowOff + dx
                    if (!ignoreMask && arrowMask != null && arrowMask[idx]) continue
                    val c = canonical[idx]
                    bufB[count] = (c and 0xFF).toFloat()
                    bufG[count] = ((c shr 8) and 0xFF).toFloat()
                    bufR[count] = ((c shr 16) and 0xFF).toFloat()
                    count++
                }
            }
            for (dy in sideDyStart..sideDyEnd) {
                val rowOff = (y0 + dy) * BOARD_SIZE + x0
                for (dx in leftDxStart..leftDxEnd) {
                    val idx = rowOff + dx
                    if (!ignoreMask && arrowMask != null && arrowMask[idx]) continue
                    val c = canonical[idx]
                    bufB[count] = (c and 0xFF).toFloat()
                    bufG[count] = ((c shr 8) and 0xFF).toFloat()
                    bufR[count] = ((c shr 16) and 0xFF).toFloat()
                    count++
                }
                for (dx in rightDxStart..rightDxEnd) {
                    val idx = rowOff + dx
                    if (!ignoreMask && arrowMask != null && arrowMask[idx]) continue
                    val c = canonical[idx]
                    bufB[count] = (c and 0xFF).toFloat()
                    bufG[count] = ((c shr 8) and 0xFF).toFloat()
                    bufR[count] = ((c shr 16) and 0xFF).toFloat()
                    count++
                }
            }
            return count
        }

        var n = collect(ignoreMask = false)
        val unmaskedCount = n
        if (n < 6 && allowMaskedFallback && arrowMask != null) {
            n = collect(ignoreMask = true)
        }
        if (n <= 0) {
            outBgr[0] = 128f; outBgr[1] = 128f; outBgr[2] = 128f
            return 0
        }
        outBgr[0] = medianSlice(bufB, n)
        outBgr[1] = medianSlice(bufG, n)
        outBgr[2] = medianSlice(bufR, n)
        return unmaskedCount
    }

    private data class ColorFeatures(val occScores: FloatArray, val fillLabs: FloatArray)

    private fun extractBoardColorFeatures(
        canonical: IntArray,
        sigs: Array<FloatArray>,
        arrowMask: BooleanArray?
    ): ColorFeatures {
        val step = BOARD_SIZE / 8 // 48
        val margin = max(5, step / 6)
        val occScores = FloatArray(64)
        val fillLabs = FloatArray(64 * 3)
        val labBuf = FloatArray(step * step * 3)

        // Reusable zero-boxing primitive scratch buffers
        val bgBgr = FloatArray(3)
        val bgLab = FloatArray(3)
        val bgScratchB = FloatArray(320)
        val bgScratchG = FloatArray(320)
        val bgScratchR = FloatArray(320)
        val diffs = FloatArray(step * step)
        val innerEdges = FloatArray((SIG - 8) * (SIG - 8))

        val maxScanPts = (SIG - 8) * (SIG - 8)
        val scanL = FloatArray(maxScanPts)
        val scanA = FloatArray(maxScanPts)
        val scanB = FloatArray(maxScanPts)
        val scanDiff = FloatArray(maxScanPts)
        val fgL = FloatArray(maxScanPts)
        val fgA = FloatArray(maxScanPts)
        val fgB = FloatArray(maxScanPts)

        val centerPx = (step - 1) * 0.5f
        val dotInnerR2 = (6.8f * step / 48f) * (6.8f * step / 48f)
        val ringMinR2 = (8.5f * step / 48f) * (8.5f * step / 48f)
        val ringMaxR2 = (16.5f * step / 48f) * (16.5f * step / 48f)
        val sigCenter = (SIG - 1) * 0.5f

        for (idx in 0 until 64) {
            val row = idx / 8
            val col = idx % 8
            val y0 = row * step
            val x0 = col * step
            sampleSquareBackgroundBgr(
                canonical = canonical,
                y0 = y0,
                x0 = x0,
                step = step,
                arrowMask = arrowMask,
                allowMaskedFallback = true,
                outBgr = bgBgr,
                bufB = bgScratchB,
                bufG = bgScratchG,
                bufR = bgScratchR
            )
            val bgRgb = (bgBgr[2].roundToInt().coerceIn(0, 255) shl 16) or
                (bgBgr[1].roundToInt().coerceIn(0, 255) shl 8) or
                bgBgr[0].roundToInt().coerceIn(0, 255)
            CieLabConverter.rgbToLab(bgRgb, bgLab, 0)

            var diffCount = 0
            var centerTotal = 0
            var centerFg = 0
            var ringTotal = 0
            var ringFg = 0
            var ringStrongFg = 0

            for (dy in 0 until step) {
                val gy = y0 + dy
                val rdy = dy - centerPx
                for (dx in 0 until step) {
                    val gx = x0 + dx
                    val off = (dy * step + dx) * 3
                    val c = canonical[gy * BOARD_SIZE + gx]
                    CieLabConverter.rgbToLab(c, labBuf, off)
                    val unmasked = arrowMask == null || !arrowMask[gy * BOARD_SIZE + gx]
                    if (!unmasked) continue

                    val dl = labBuf[off] - bgLab[0]
                    val da = labBuf[off + 1] - bgLab[1]
                    val db = labBuf[off + 2] - bgLab[2]
                    val de = sqrt(dl * dl + da * da + db * db)

                    if (dy in margin until step - margin && dx in margin until step - margin) {
                        diffs[diffCount++] = de
                    }

                    val rdx = dx - centerPx
                    val r2 = rdx * rdx + rdy * rdy
                    if (r2 <= dotInnerR2) {
                        centerTotal++
                        if (de >= 12f) centerFg++
                    } else if (r2 in ringMinR2..ringMaxR2) {
                        ringTotal++
                        if (de >= 12f) ringFg++
                        if (de >= 18f) ringStrongFg++
                    }
                }
            }

            Arrays.sort(diffs, 0, diffCount)
            val p80 = if (diffCount > 0) diffs[((diffCount * 0.80f).toInt()).coerceIn(0, diffCount - 1)] else 0f
            val sig = sigs[idx]
            var rawOcc = p80 * 0.02f + edgeEnergy(sig) * 2.5f

            // Reject small centered circular legal-move dots (energy confined to r <= 6px center
            // while outer piece ring r in 8..16px is completely empty) so tapping a King in a
            // 2..6-piece endgame never poisons occVis or 2-means clustering.
            if (centerTotal >= 32 && ringTotal >= 120 && centerFg >= 6) {
                val ringFgFrac = ringFg.toFloat() / ringTotal.toFloat()
                if (ringFgFrac < 0.035f && ringStrongFg <= 4) {
                    var ringEdgeSum = 0f
                    var ringEdgeCnt = 0
                    for (sy in 3 until SIG - 3) {
                        val sdy = sy - sigCenter
                        for (sx in 3 until SIG - 3) {
                            val sdx = sx - sigCenter
                            val sr2 = sdx * sdx + sdy * sdy
                            if (sr2 in 48f..185f) {
                                ringEdgeSum += sig[SIG_AREA + sy * SIG + sx]
                                ringEdgeCnt++
                            }
                        }
                    }
                    val ringEdgeMean = if (ringEdgeCnt > 0) ringEdgeSum / ringEdgeCnt else 0f
                    if (ringEdgeMean < 0.035f) {
                        rawOcc = min(rawOcc, 0.02f)
                    }
                }
            }
            occScores[idx] = rawOcc

            // Scanline interior LAB extraction using channel 1 (edge strength) of 36x36 signature
            val ch1Off = SIG_AREA
            var edgeCount = 0
            for (sy in 4 until SIG - 4) {
                val rowBase = ch1Off + sy * SIG
                for (sx in 4 until SIG - 4) {
                    innerEdges[edgeCount++] = sig[rowBase + sx]
                }
            }
            Arrays.sort(innerEdges, 0, edgeCount)
            val p82 = if (edgeCount > 0) innerEdges[((edgeCount * 0.82f).toInt()).coerceIn(0, edgeCount - 1)] else 0f
            val thr = max(0.14f, p82 * 0.55f)

            var scanCount = 0
            for (sy in 4 until SIG - 4) {
                var xFirst = -1
                var xLast = -1
                val rowBase = ch1Off + sy * SIG
                for (sx in 4 until SIG - 4) {
                    if (sig[rowBase + sx] >= thr) {
                        if (xFirst < 0) xFirst = sx
                        xLast = sx
                    }
                }
                if (xFirst < 0 || (xLast - xFirst) < 5) continue
                val dy = ((sy + 0.5f) * step / SIG).toInt().coerceIn(0, step - 1)
                for (sx in (xFirst + 2) until (xLast - 1)) {
                    val dx = ((sx + 0.5f) * step / SIG).toInt().coerceIn(0, step - 1)
                    if (arrowMask != null && arrowMask[(y0 + dy) * BOARD_SIZE + (x0 + dx)]) continue
                    val off = (dy * step + dx) * 3
                    val l = labBuf[off]; val a = labBuf[off + 1]; val b = labBuf[off + 2]
                    val dl = l - bgLab[0]; val da = a - bgLab[1]; val db = b - bgLab[2]
                    scanL[scanCount] = l
                    scanA[scanCount] = a
                    scanB[scanCount] = b
                    scanDiff[scanCount] = sqrt(dl * dl + da * da + db * db)
                    scanCount++
                }
            }

            // Filter interior scanline pixels by foreground ΔE >= max(12f, 0.32f * min(p80, medScan))
            // to eliminate background pixels bridged across non-convex King cross / crown / Knight gaps
            // without stripping low-ΔE cream/white piece fills surrounded by high-ΔE dark cartoon outlines!
            val medScan = if (scanCount > 0) {
                System.arraycopy(scanDiff, 0, fgL, 0, scanCount)
                medianSlice(fgL, scanCount)
            } else p80
            val fgThr = max(12f, 0.32f * min(p80, medScan))
            var fgCount = 0
            if (medScan >= 12f) {
                for (i in 0 until scanCount) {
                    if (scanDiff[i] >= fgThr) {
                        fgL[fgCount] = scanL[i]
                        fgA[fgCount] = scanA[i]
                        fgB[fgCount] = scanB[i]
                        fgCount++
                    }
                }
            }

            // Graceful fallback if < 6 foreground pixels pass (or if only a <45% cartoon outline ring
            // passed while the majority interior fill had subtle ΔE against a same-brightness tile)
            if (fgCount < 6 || (scanCount >= 16 && fgCount < (scanCount * 0.45f).toInt())) {
                if (scanCount >= 10) {
                    System.arraycopy(scanL, 0, fgL, 0, scanCount)
                    System.arraycopy(scanA, 0, fgA, 0, scanCount)
                    System.arraycopy(scanB, 0, fgB, 0, scanCount)
                    fgCount = scanCount
                } else {
                    fgCount = 0
                    val pStart = (14 * step) / 48
                    val pEnd = (34 * step) / 48
                    for (dy in pStart until pEnd step 2) {
                        for (dx in pStart until pEnd step 2) {
                            if (arrowMask != null && arrowMask[(y0 + dy) * BOARD_SIZE + (x0 + dx)]) continue
                            val off = (dy * step + dx) * 3
                            val l = labBuf[off]; val a = labBuf[off + 1]; val b = labBuf[off + 2]
                            val dl = l - bgLab[0]; val da = a - bgLab[1]; val db = b - bgLab[2]
                            if (sqrt(dl * dl + da * da + db * db) >= 12f) {
                                fgL[fgCount] = l; fgA[fgCount] = a; fgB[fgCount] = b
                                fgCount++
                            }
                        }
                    }
                    if (fgCount < 6) {
                        fgCount = 0
                        for (dy in pStart until pEnd step 2) {
                            for (dx in pStart until pEnd step 2) {
                                val off = (dy * step + dx) * 3
                                fgL[fgCount] = labBuf[off]
                                fgA[fgCount] = labBuf[off + 1]
                                fgB[fgCount] = labBuf[off + 2]
                                fgCount++
                            }
                        }
                    }
                }
            }

            // In-place primitive insertion sort by L* (zero boxing / zero allocations)
            for (i in 1 until fgCount) {
                val kl = fgL[i]; val ka = fgA[i]; val kb = fgB[i]
                var j = i - 1
                while (j >= 0 && fgL[j] > kl) {
                    fgL[j + 1] = fgL[j]
                    fgA[j + 1] = fgA[j]
                    fgB[j + 1] = fgB[j]
                    j--
                }
                fgL[j + 1] = kl; fgA[j + 1] = ka; fgB[j + 1] = kb
            }

            val lo = (fgCount * 0.45f).toInt().coerceIn(0, max(0, fgCount - 1))
            val hi = max(lo + 1, (fgCount * 0.78f).toInt()).coerceIn(lo + 1, max(1, fgCount))
            var sL = 0f; var sA = 0f; var sB = 0f
            for (k in lo until hi) {
                sL += fgL[k]; sA += fgA[k]; sB += fgB[k]
            }
            val n = max(1, hi - lo).toFloat()
            fillLabs[idx * 3] = sL / n
            fillLabs[idx * 3 + 1] = sA / n
            fillLabs[idx * 3 + 2] = sB / n
        }
        return ColorFeatures(occScores, fillLabs)
    }

    private fun classifyTwoArmyColors(fillLabs: FloatArray, occupiedIndices: IntArray): Map<Int, Pair<Char, Float>> {
        if (occupiedIndices.size < 2) return emptyMap()
        val useSparsePrior = occupiedIndices.size < 6 &&
            !calibratedWhiteL.isNaN() &&
            !calibratedBlackL.isNaN() &&
            (calibratedWhiteL - calibratedBlackL) >= 24f

        val cDark: FloatArray
        val cLight: FloatArray
        if (useSparsePrior) {
            cDark = floatArrayOf(calibratedBlackL, 128f, 128f)
            cLight = floatArrayOf(calibratedWhiteL, 128f, 128f)
        } else {
            var darkIdx = occupiedIndices[0]
            var lightIdx = occupiedIndices[0]
            for (vi in occupiedIndices) {
                if (fillLabs[vi * 3] < fillLabs[darkIdx * 3]) darkIdx = vi
                if (fillLabs[vi * 3] > fillLabs[lightIdx * 3]) lightIdx = vi
            }
            cDark = floatArrayOf(fillLabs[darkIdx * 3], fillLabs[darkIdx * 3 + 1], fillLabs[darkIdx * 3 + 2])
            cLight = floatArrayOf(fillLabs[lightIdx * 3], fillLabs[lightIdx * 3 + 1], fillLabs[lightIdx * 3 + 2])
        }

        val priorWeight = if (useSparsePrior) 1.5f else 0f

        repeat(8) {
            val sumD = FloatArray(3); var wD = 0f
            val sumL = FloatArray(3); var wL = 0f
            if (priorWeight > 0f) {
                sumD[0] = calibratedBlackL * priorWeight; sumD[1] = 128f * priorWeight; sumD[2] = 128f * priorWeight
                wD = priorWeight
                sumL[0] = calibratedWhiteL * priorWeight; sumL[1] = 128f * priorWeight; sumL[2] = 128f * priorWeight
                wL = priorWeight
            }
            for (vi in occupiedIndices) {
                val l = fillLabs[vi * 3]; val a = fillLabs[vi * 3 + 1]; val b = fillLabs[vi * 3 + 2]
                // Down-weight (Δa² + Δb²) by 0.18f when strong red check-glow tint (a* > 154) is present
                val chromaW = if (a > 154f) 0.18f else 1.0f
                val dd = (l - cDark[0]) * (l - cDark[0]) +
                    chromaW * ((a - cDark[1]) * (a - cDark[1]) + (b - cDark[2]) * (b - cDark[2]))
                val dl = (l - cLight[0]) * (l - cLight[0]) +
                    chromaW * ((a - cLight[1]) * (a - cLight[1]) + (b - cLight[2]) * (b - cLight[2]))
                val effA = if (a > 154f) 128f + (a - 128f) * 0.25f else a
                if (dd <= dl) {
                    sumD[0] += l; sumD[1] += effA; sumD[2] += b; wD += 1f
                } else {
                    sumL[0] += l; sumL[1] += effA; sumL[2] += b; wL += 1f
                }
            }
            if (wD > 0f) { cDark[0] = sumD[0] / wD; cDark[1] = sumD[1] / wD; cDark[2] = sumD[2] / wD }
            if (wL > 0f) { cLight[0] = sumL[0] / wL; cLight[1] = sumL[1] / wL; cLight[2] = sumL[2] / wL }
        }
        if (cDark[0] > cLight[0]) {
            val tmp0 = cDark[0]; val tmp1 = cDark[1]; val tmp2 = cDark[2]
            cDark[0] = cLight[0]; cDark[1] = cLight[1]; cDark[2] = cLight[2]
            cLight[0] = tmp0; cLight[1] = tmp1; cLight[2] = tmp2
        }
        val lSep = cLight[0] - cDark[0]
        val minSep = if (useSparsePrior) 28f else 36f
        if (lSep < minSep) return emptyMap()
        val sepFactor = ((lSep - 26f) / 40f).coerceIn(0f, 1f)

        val out = HashMap<Int, Pair<Char, Float>>(occupiedIndices.size)
        for (vi in occupiedIndices) {
            val l = fillLabs[vi * 3]; val a = fillLabs[vi * 3 + 1]; val b = fillLabs[vi * 3 + 2]
            val chromaW = if (a > 154f) 0.18f else 1.0f
            val dW = sqrt(
                (l - cLight[0]) * (l - cLight[0]) +
                    chromaW * ((a - cLight[1]) * (a - cLight[1]) + (b - cLight[2]) * (b - cLight[2]))
            )
            val dB = sqrt(
                (l - cDark[0]) * (l - cDark[0]) +
                    chromaW * ((a - cDark[1]) * (a - cDark[1]) + (b - cDark[2]) * (b - cDark[2]))
            )
            val label = if (dW <= dB) 'w' else 'b'
            val margin = abs(dB - dW) / max(dW, dB).coerceAtLeast(1e-6f)
            val conf = ((0.35f + 0.65f * margin) * sepFactor).coerceIn(0f, 1f)
            out[vi] = label to conf
        }
        return out
    }

    private fun computeBitboards(features: ColorFeatures): Triple<Long, Long, Long> {
        val order = (0 until 64).sortedByDescending { features.occScores[it] }
        var bestK = 0
        var bestRatio = 0f
        for (k in 2..32) {
            val occMin = features.occScores[order[k - 1]]
            val empMax = features.occScores[order[k]]
            if (occMin < 0.10f || empMax > occMin * 0.56f) continue
            val ratio = (occMin + 0.01f) / (empMax + 0.01f)
            if (ratio > bestRatio) {
                bestRatio = ratio
                bestK = k
            }
        }
        if (bestK < 2 || bestRatio < 1.85f) return Triple(0L, 0L, 0L)
        val occVis = IntArray(bestK) { order[it] }
        val army = classifyTwoArmyColors(features.fillLabs, occVis)
        if (army.size != bestK) return Triple(0L, 0L, 0L)

        var wBb = 0L
        var bBb = 0L
        for (vi in occVis) {
            val sq = ChessPosition.visualIndexToSquare(vi, orientation)
            val bit = 1L shl sq
            if (army[vi]?.first == 'w') wBb = wBb or bit else bBb = bBb or bit
        }
        return Triple(wBb, bBb, wBb or bBb)
    }

    private fun extractAllSignatures(canonical: IntArray, arrowMask: BooleanArray?): Array<FloatArray> {
        val step = BOARD_SIZE / 8 // 48
        val margin = 2
        val sqSide = step - 2 * margin // 44
        val grayTile = FloatArray(sqSide * sqSide)
        val bgBgr = FloatArray(3)
        val bufB = FloatArray(320)
        val bufG = FloatArray(320)
        val bufR = FloatArray(320)

        return Array(64) { idx ->
            val r = idx / 8
            val c = idx % 8
            val y0 = r * step
            val x0 = c * step
            sampleSquareBackgroundBgr(
                canonical = canonical,
                y0 = y0,
                x0 = x0,
                step = step,
                arrowMask = arrowMask,
                allowMaskedFallback = true,
                outBgr = bgBgr,
                bufB = bufB,
                bufG = bufG,
                bufR = bufR
            )
            val bgLuma = (0.299f * bgBgr[2] + 0.587f * bgBgr[1] + 0.114f * bgBgr[0]) / 255f

            for (dy in 0 until sqSide) {
                val gy = y0 + margin + dy
                for (dx in 0 until sqSide) {
                    val gx = x0 + margin + dx
                    val masked = arrowMask != null && arrowMask[gy * BOARD_SIZE + gx]
                    grayTile[dy * sqSide + dx] = if (masked) bgLuma else CieLabConverter.rgbToLuma(canonical[gy * BOARD_SIZE + gx])
                }
            }
            computeSquareSignature(grayTile, sqSide, null, bgLuma)
        }
    }

    private fun isStandardStartEnergies(energies: FloatArray): Boolean {
        var outerMin = Float.MAX_VALUE
        var outerSum = 0f
        var innerMax = 0f
        for (i in 0 until 64) {
            val e = energies[i]
            if (i < 16 || i >= 48) {
                outerSum += e
                if (e < outerMin) outerMin = e
            } else {
                if (e > innerMax) innerMax = e
            }
        }
        val outerAvg = outerSum / 32f
        return outerAvg >= 0.06f && outerMin >= 0.03f && outerMin > innerMax * 1.35f
    }

    private fun edgeEnergy(sig: FloatArray): Float {
        var sum = 0f
        for (i in SIG_AREA until 2 * SIG_AREA) sum += sig[i]
        return sum / SIG_AREA
    }

    private fun labelsToBoardFen(visLabels: CharArray): String {
        val board = CharArray(64) { '.' }
        for (visIdx in 0 until 64) {
            val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
            board[sq] = visLabels[visIdx]
        }
        return boardArrayToFen(board)
    }

    private fun boardArrayToFen(board: CharArray): String {
        val sb = StringBuilder(72)
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0 until 8) {
                val ch = board[rank * 8 + file]
                if (ch == '.') empty++
                else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(ch)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        return sb.toString()
    }

    private fun zeroShiftMse(a: FloatArray, b: FloatArray): Float = shiftMse(a, b, 0, 0)

    private fun shiftSearchMse(a: FloatArray, b: FloatArray): Float {
        var best = shiftMse(a, b, 0, 0)
        if (best <= 0.008f) return best
        var bestDy = 0
        var bestDx = 0
        for (dy in intArrayOf(-2, 0, 2)) {
            for (dx in intArrayOf(-2, 0, 2)) {
                if (dy == 0 && dx == 0) continue
                val d = shiftMse(a, b, dy, dx)
                if (d < best) {
                    best = d; bestDy = dy; bestDx = dx
                }
            }
        }
        for (oy in -1..1) {
            for (ox in -1..1) {
                if (oy == 0 && ox == 0) continue
                val sy = (bestDy + oy).coerceIn(-SHIFT_PAD, SHIFT_PAD)
                val sx = (bestDx + ox).coerceIn(-SHIFT_PAD, SHIFT_PAD)
                val d = shiftMse(a, b, sy, sx)
                if (d < best) best = d
            }
        }
        return best
    }

    private fun squareMaskFraction(mask: BooleanArray, visIdx: Int, step: Int): Float {
        val y0 = (visIdx / 8) * step
        val x0 = (visIdx % 8) * step
        var masked = 0
        var total = 0
        for (dy in 4 until step - 4 step 2) {
            val rowOff = (y0 + dy) * BOARD_SIZE
            for (dx in 4 until step - 4 step 2) {
                total++
                if (mask[rowOff + x0 + dx]) masked++
            }
        }
        return if (total > 0) masked.toFloat() / total else 0f
    }

    private fun buildSquareMask36(mask: BooleanArray, visIdx: Int, step: Int): BooleanArray {
        val margin = 2
        val sqSide = step - 2 * margin
        val y0 = (visIdx / 8) * step + margin
        val x0 = (visIdx % 8) * step + margin
        val out = BooleanArray(SIG_AREA)
        val ratio = sqSide.toFloat() / SIG
        for (dy in 0 until SIG) {
            val sy = min(sqSide - 1, (dy * ratio).toInt())
            val syMin = max(0, sy - 1)
            val syMax = min(sqSide - 1, sy + 1)
            for (dx in 0 until SIG) {
                val sx = min(sqSide - 1, (dx * ratio).toInt())
                val sxMin = max(0, sx - 1)
                val sxMax = min(sqSide - 1, sx + 1)
                // Dilate in 2D (sy-1..sy+1, sx-1..sx+1) so 5x5 Gaussian blur halo around masked arrows never pollutes MSE
                var hit = false
                var ny = syMin
                while (ny <= syMax && !hit) {
                    val rowOff = (y0 + ny) * BOARD_SIZE + x0
                    var nx = sxMin
                    while (nx <= sxMax) {
                        if (mask[rowOff + nx]) {
                            hit = true
                            break
                        }
                        nx++
                    }
                    ny++
                }
                out[dy * SIG + dx] = hit
            }
        }
        return out
    }

    private fun maskedShiftSearchMse(a: FloatArray, b: FloatArray, mask36: BooleanArray): Float {
        var best = Float.MAX_VALUE
        for (dy in -2..2) {
            for (dx in -2..2) {
                var sumCh0 = 0f
                var sumCh1 = 0f
                var count = 0
                for (y in 0 until INNER_SIG) {
                    val aRow0 = (y + SHIFT_PAD + dy) * SIG + (SHIFT_PAD + dx)
                    val bRow0 = (y + SHIFT_PAD) * SIG + SHIFT_PAD
                    val aRow1 = SIG_AREA + aRow0
                    val bRow1 = SIG_AREA + bRow0
                    for (x in 0 until INNER_SIG) {
                        if (mask36[aRow0 + x]) continue
                        val d0 = a[aRow0 + x] - b[bRow0 + x]
                        val d1 = a[aRow1 + x] - b[bRow1 + x]
                        sumCh0 += d0 * d0
                        sumCh1 += d1 * d1
                        count++
                    }
                }
                if (count >= 60) {
                    val d = (0.28f * sumCh0 + 0.72f * sumCh1) / count.toFloat()
                    if (d < best) best = d
                }
            }
        }
        return if (best < Float.MAX_VALUE) best else shiftSearchMse(a, b)
    }

    private fun shiftMse(a: FloatArray, b: FloatArray, dy: Int, dx: Int): Float {
        var sumCh0 = 0f
        var sumCh1 = 0f
        for (y in 0 until INNER_SIG) {
            val aRow0 = (y + SHIFT_PAD + dy) * SIG + (SHIFT_PAD + dx)
            val bRow0 = (y + SHIFT_PAD) * SIG + SHIFT_PAD
            val aRow1 = SIG_AREA + aRow0
            val bRow1 = SIG_AREA + bRow0
            for (x in 0 until INNER_SIG) {
                val d0 = a[aRow0 + x] - b[bRow0 + x]
                val d1 = a[aRow1 + x] - b[bRow1 + x]
                sumCh0 += d0 * d0
                sumCh1 += d1 * d1
            }
        }
        val area = (INNER_SIG * INNER_SIG).toFloat()
        return (0.28f * sumCh0 + 0.72f * sumCh1) / area
    }

    private fun upsertThemeBank(
        protos: MutableMap<Char, MutableList<FloatArray>>,
        ori: String,
        whiteL: Float = Float.NaN,
        blackL: Float = Float.NaN
    ) {
        val mv = meanProtoVec(protos)
        val existingIdx = themeBank.indexOfFirst { profile ->
            var diff = 0f
            for (i in mv.indices) {
                val d = mv[i] - profile.meanVec[i]
                diff += d * d
            }
            (diff / mv.size) < 0.0045f && profile.orientation == ori
        }
        if (existingIdx >= 0) {
            themeBank.removeAt(existingIdx)
        }
        themeBank.add(0, ThemeProfile(protos, ori, mv, whiteL, blackL))
        while (themeBank.size > MAX_THEME_BANK) {
            themeBank.removeAt(themeBank.size - 1)
        }
    }

    private fun meanProtoVec(protos: Map<Char, List<FloatArray>>): FloatArray {
        val out = FloatArray(2 * SIG_AREA)
        var count = 0
        for ((k, list) in protos) {
            if (k == '.') continue
            for (v in list) {
                for (i in out.indices) out[i] += v[i]
                count++
            }
        }
        if (count > 0) for (i in out.indices) out[i] = out[i] / count
        return out
    }

    private fun saveThemeBank() {
        val file = themeBankFile ?: return
        try {
            val root = JSONObject()
            val arr = JSONArray()
            for (profile in themeBank) {
                val obj = JSONObject()
                obj.put("orientation", profile.orientation)
                if (!profile.whiteL.isNaN()) obj.put("whiteL", profile.whiteL.toDouble())
                if (!profile.blackL.isNaN()) obj.put("blackL", profile.blackL.toDouble())
                val pObj = JSONObject()
                for ((ch, list) in profile.prototypes) {
                    val pArr = JSONArray()
                    for (vec in list) {
                        val vArr = JSONArray()
                        for (f in vec) vArr.put(f.toDouble())
                        pArr.put(vArr)
                    }
                    pObj.put(ch.toString(), pArr)
                }
                obj.put("prototypes", pObj)
                arr.put(obj)
            }
            root.put("themes", arr)
            file.parentFile?.mkdirs()
            file.writeText(root.toString())
        } catch (_: Exception) {
        }
    }

    private fun loadThemeBank() {
        val file = themeBankFile ?: return
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("themes") ?: return
            themeBank.clear()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ori = if (obj.optString("orientation") == "black") "black" else "white"
                val pObj = obj.optJSONObject("prototypes") ?: continue
                val protos = HashMap<Char, MutableList<FloatArray>>()
                val keys = pObj.keys()
                while (keys.hasNext()) {
                    val kStr = keys.next()
                    if (kStr.isEmpty()) continue
                    val ch = kStr[0]
                    val pArr = pObj.optJSONArray(kStr) ?: continue
                    val list = ArrayList<FloatArray>()
                    for (j in 0 until pArr.length()) {
                        val vArr = pArr.optJSONArray(j) ?: continue
                        if (vArr.length() != 2 * SIG_AREA) continue
                        val vec = FloatArray(2 * SIG_AREA) { idx -> vArr.optDouble(idx, 0.0).toFloat() }
                        list.add(vec)
                    }
                    if (list.isNotEmpty()) protos[ch] = list
                }
                if (protos.isNotEmpty()) {
                    val wL = if (obj.has("whiteL")) obj.optDouble("whiteL", Double.NaN).toFloat() else Float.NaN
                    val bL = if (obj.has("blackL")) obj.optDouble("blackL", Double.NaN).toFloat() else Float.NaN
                    themeBank.add(ThemeProfile(protos, ori, meanProtoVec(protos), wL, bL))
                }
            }
            if (themeBank.isNotEmpty()) {
                activePrototypes = themeBank[0].prototypes
                orientation = themeBank[0].orientation
                calibratedWhiteL = themeBank[0].whiteL
                calibratedBlackL = themeBank[0].blackL
            }
        } catch (_: Exception) {
        }
    }

    private fun loadBuiltInThemeProfiles(): List<ThemeProfile> {
        val stream = javaClass.classLoader?.getResourceAsStream("duckchess_builtin_themes.bin.gz") ?: return emptyList()
        val list = ArrayList<ThemeProfile>(4)
        try {
            DataInputStream(BufferedInputStream(GZIPInputStream(stream))).use { dis ->
                val b0 = dis.readUnsignedByte().toChar()
                val b1 = dis.readUnsignedByte().toChar()
                val b2 = dis.readUnsignedByte().toChar()
                val b3 = dis.readUnsignedByte().toChar()
                if ("$b0$b1$b2$b3" != "DCBT") return emptyList()
                val version = dis.readUnsignedShort()
                if (version != 1) return emptyList()
                val themeCount = dis.readUnsignedShort()
                val vecLen = 2 * SIG_AREA
                for (t in 0 until themeCount) {
                    val ori = if (dis.readUnsignedByte() == 1) "black" else "white"
                    val classCount = dis.readUnsignedByte()
                    val protos = HashMap<Char, MutableList<FloatArray>>(classCount)
                    for (cIdx in 0 until classCount) {
                        val ch = dis.readUnsignedByte().toChar()
                        val vecCount = dis.readUnsignedByte()
                        val vecs = ArrayList<FloatArray>(vecCount)
                        for (vIdx in 0 until vecCount) {
                            val vec = FloatArray(vecLen)
                            for (i in 0 until vecLen) {
                                vec[i] = dis.readUnsignedShort() / 10000f
                            }
                            vecs.add(vec)
                        }
                        if (vecs.isNotEmpty()) {
                            protos[ch] = vecs
                        }
                    }
                    if (protos.isNotEmpty()) {
                        list.add(ThemeProfile(protos, ori, meanProtoVec(protos)))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    private fun cosineSim(a: FloatArray, normA: Float, b: FloatArray, normB: Float): Float {
        val denom = normA * normB + 1e-8f
        return (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / denom
    }

    private fun medianSlice(arr: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        Arrays.sort(arr, 0, count)
        val mid = count ushr 1
        return if ((count and 1) == 0) 0.5f * (arr[mid - 1] + arr[mid]) else arr[mid]
    }

    companion object {
        const val BOARD_SIZE = 384
        const val SIG = 36
        const val SIG_AREA = SIG * SIG
        const val SHIFT_PAD = 3
        const val INNER_SIG = SIG - 2 * SHIFT_PAD // 30
        const val INNER_DIM = 2 * INNER_SIG * INNER_SIG // 1800
        const val MAX_THEME_BANK = 12
        private const val WOOD_GRAIN_DEADZONE = 0.012f

        private val GAUSS_KERNEL = floatArrayOf(0.0545f, 0.2442f, 0.4026f, 0.2442f, 0.0545f)

        fun computeSquareSignature(
            grayTile: FloatArray,
            side: Int,
            @Suppress("UNUSED_PARAMETER") unusedMask: BooleanArray?,
            @Suppress("UNUSED_PARAMETER") unusedBg: Float
        ): FloatArray {
            // Separable Gaussian blur (5x5, sigma ~1.5)
            val tmp = FloatArray(side * side)
            val blurred = FloatArray(side * side)
            for (y in 0 until side) {
                val rOff = y * side
                for (x in 0 until side) {
                    var acc = 0f
                    for (k in -2..2) {
                        val sx = (x + k).coerceIn(0, side - 1)
                        acc += grayTile[rOff + sx] * GAUSS_KERNEL[k + 2]
                    }
                    tmp[rOff + x] = acc
                }
            }
            for (y in 0 until side) {
                for (x in 0 until side) {
                    var acc = 0f
                    for (k in -2..2) {
                        val sy = (y + k).coerceIn(0, side - 1)
                        acc += tmp[sy * side + x] * GAUSS_KERNEL[k + 2]
                    }
                    blurred[y * side + x] = acc
                }
            }

            val signed = FloatArray(side * side)
            val edge = FloatArray(side * side)
            for (i in grayTile.indices) {
                val rawLc = grayTile[i] - blurred[i]
                val lc = if (abs(rawLc) <= WOOD_GRAIN_DEADZONE) 0f else rawLc
                signed[i] = (lc * 4f + 0.5f).coerceIn(0f, 1f)
                edge[i] = (abs(lc) * 4f).coerceIn(0f, 1f)
            }

            val out = FloatArray(2 * SIG_AREA)
            val ratio = side.toFloat() / SIG
            for (dy in 0 until SIG) {
                val sy = min(side - 1, (dy * ratio).toInt())
                for (dx in 0 until SIG) {
                    val sx = min(side - 1, (dx * ratio).toInt())
                    val sIdx = sy * side + sx
                    val dIdx = dy * SIG + dx
                    out[dIdx] = signed[sIdx]
                    out[SIG_AREA + dIdx] = edge[sIdx]
                }
            }
            return out
        }
    }
}
