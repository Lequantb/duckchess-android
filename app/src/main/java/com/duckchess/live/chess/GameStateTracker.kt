package com.duckchess.live.chess

import kotlin.math.abs
import kotlin.math.max

/**
 * Tracks legal game state, reconciles noisy 1..4 ply board observations (with bitboard Hamming pruning),
 * protects both own-turn and opponent-turn lifted/dragged pieces and visual premoves,
 * repairs wrong side-to-move from 2-square highlights (including Lichess castling),
 * resolves mid-game ambiguous-turn syncs, and gates mid-game auto-resync safely.
 */
class GameStateTracker {
    enum class Outcome {
        UNCHANGED,
        ADVANCED,
        HOLDING_PIECE,
        PREMOVE_QUEUED,
        AMBIGUOUS,
        REJECTED
    }

    data class ReconciliationResult(
        val outcome: Outcome,
        val position: ChessPosition,
        val lastMoveUci: String? = null,
        val lastMoveSan: String? = null,
        val detail: String? = null,
        val plyCount: Int = 0,
        val wasFuzzy: Boolean = false,
        val needsSecondConfirmation: Boolean = false
    )

    @Volatile
    var position: ChessPosition = ChessPosition.start()
        private set

    @Volatile
    var lastMoveUci: String? = null
        private set

    @Volatile
    var lastMoveSan: String? = null
        private set

    private var stuckTicks = 0
    private var lastRejectedBoardFen: String? = null
    private var sameRejectedCount = 0
    private var sameRejectedSinceMs = 0L
    private var turnAmbiguousAfterSync = false
    private var pendingConfirmTargetBoardFen: String? = null
    private var unconfirmedWobbleStreak = 0
    private var rejectionsSinceConfirmCandidate = 0

    @Synchronized
    fun reset(pos: ChessPosition, lastMove: String? = null) {
        position = pos
        lastMoveUci = lastMove
        lastMoveSan = null
        turnAmbiguousAfterSync = false
        clearRejectionState()
    }

    @Synchronized
    fun resetToStart() {
        reset(ChessPosition.start(), null)
    }

    private fun clearRejectionState() {
        stuckTicks = 0
        lastRejectedBoardFen = null
        sameRejectedCount = 0
        sameRejectedSinceMs = 0L
        pendingConfirmTargetBoardFen = null
        unconfirmedWobbleStreak = 0
        rejectionsSinceConfirmCandidate = 0
    }

    private fun recordRejection() {
        stuckTicks++
        rejectionsSinceConfirmCandidate++
        if (rejectionsSinceConfirmCandidate >= 2) {
            pendingConfirmTargetBoardFen = null
            unconfirmedWobbleStreak = 0
        }
    }

    private data class SearchNode(
        val pos: ChessPosition,
        val moves: List<ChessPosition.Move>,
        val lastMovingPiece: Char = '.',
        val usedCastling: Boolean = false,
        val diff: Int = 0
    )

    @Synchronized
    fun reconcilePiecePlacement(
        observedBoardFen: String,
        highlightedSquares: Pair<Int, Int>? = null,
        singleHighlightSquare: Int? = null,
        observedWhiteMask: Long = 0L,
        observedBlackMask: Long = 0L,
        maxSquareMismatches: Int = 1,
        maxPlies: Int = 4,
        allowFuzzyOrMultiPlyCommit: Boolean = true
    ): ReconciliationResult {
        val observed = ChessPosition.fromFen("$observedBoardFen w - - 0 1")
            ?: return ReconciliationResult(Outcome.REJECTED, position, detail = "Bố trí quân không hợp lệ")

        if (observedBoardFen == position.boardFen()) {
            clearRejectionState()
            return ReconciliationResult(Outcome.UNCHANGED, position, lastMoveUci, lastMoveSan)
        }

        // 1. Mid-drag / lifted piece / finger occlusion guard (works on BOTH own turn & opponent turn!)
        if (isFingerHoldingOrOccluding(position, observed, observedWhiteMask, observedBlackMask)) {
            clearRejectionState()
            return ReconciliationResult(
                Outcome.HOLDING_PIECE,
                position,
                lastMoveUci,
                lastMoveSan,
                "Đang cầm quân — chờ thả quân để nhận diện…"
            )
        }

        val targetSig = placementTuple(observed)
        val targetWhiteBb = observed.whiteBitboard
        val targetBlackBb = observed.blackBitboard
        val hlSet = if (highlightedSquares != null) {
            setOf(highlightedSquares.first, highlightedSquares.second)
        } else emptySet()
        val depthLimit = maxPlies.coerceIn(1, 4)

        // Helper: check whether 2-square highlight explicitly proves active side (position.whiteToMove) just moved last
        val activeSideHighlightedLast = run {
            if (highlightedSquares == null) false
            else {
                val p1 = observed.pieceAt(highlightedSquares.first)
                val p2 = observed.pieceAt(highlightedSquares.second)
                if ((p1 == '.') != (p2 == '.')) {
                    val occupiedPiece = if (p1 != '.') p1 else p2
                    occupiedPiece.isUpperCase() == position.whiteToMove
                } else if (p1 == '.' && p2 == '.') {
                    val castleSideWhite = inferLichessEmptyCastlingMoverIsWhite(observed, hlSet)
                    castleSideWhite != null && castleSideWhite == position.whiteToMove
                } else {
                    false
                }
            }
        }

        var startPos = position
        val depth1Candidates = ArrayList<SearchNode>()
        var matches = ArrayList<SearchNode>()
        var fallbackShorterMatches: ArrayList<SearchNode>? = null
        var usedFuzzy = false

        var frontier = listOf(SearchNode(startPos, emptyList()))
        for (depth in 1..depthLimit) {
            // Check 1-ply out-of-turn Visual Premove Preview BEFORE depth >= 3 so a fake 3-ply
            // triangulation (e.g. 1...Nf6 2.Nf3 Ng8) can never swallow a 1-ply premove preview!
            if (depth == 3 && matches.isEmpty() && fallbackShorterMatches == null && !activeSideHighlightedLast) {
                if (isQueuedPremovePreview(position, observed, targetSig, observedWhiteMask, observedBlackMask)) {
                    clearRejectionState()
                    return ReconciliationResult(
                        Outcome.PREMOVE_QUEUED,
                        position,
                        lastMoveUci,
                        lastMoveSan,
                        "Đã đặt Premove — chờ đối thủ đi…"
                    )
                }
            }

            val rem = depthLimit - depth
            val nextFrontier = ArrayList<SearchNode>()
            val depthMatches = ArrayList<SearchNode>()
            for (parent in frontier) {
                for (m in parent.pos.legalMoves()) {
                    val movingPiece = parent.pos.pieceAt(m.from)
                    val isCastle = isCastlingMove(movingPiece, m)
                    val nextPos = parent.pos.applyMove(m)
                    val item = SearchNode(
                        pos = nextPos,
                        moves = parent.moves + m,
                        lastMovingPiece = movingPiece,
                        usedCastling = parent.usedCastling || isCastle
                    )
                    if (depth == 1) {
                        depth1Candidates.add(item)
                    }
                    val armyDiff = java.lang.Long.bitCount(nextPos.whiteBitboard xor targetWhiteBb) +
                        java.lang.Long.bitCount(nextPos.blackBitboard xor targetBlackBb)
                    if (armyDiff == 0 && placementTuple(nextPos).contentEquals(targetSig)) {
                        depthMatches.add(item)
                    } else if (rem > 0 && armyDiff <= 4 * rem && nextFrontier.size < 4500) {
                        // Exact lossless bitboard Hamming bound (<= 4 bit-flips per ply including castling)
                        nextFrontier.add(item)
                    }
                }
            }

            // When 1-ply normal turn finds no match:
            // (a) If highlightedSquares matches a 1-ply legal move on the opposite turn, it is a REAL COMMITTED MOVE
            //     (DuckVisionEngine already stripped coral-red/pink/blue premove tints) -> repair stale turn & advance!
            // (b) If turnAmbiguousAfterSync is true (mid-game sync without highlights), accept a unique 1-ply legal
            //     move on the opposite turn and clear turnAmbiguousAfterSync!
            if (depth == 1 && depthMatches.isEmpty() && (hlSet.isNotEmpty() || turnAmbiguousAfterSync)) {
                val oppResolved = tryResolveOppositeTurnOnePly(targetSig, hlSet)
                if (oppResolved != null) {
                    return oppResolved
                }
            }

            if (depthMatches.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hlMatches = depthMatches.filter {
                        highlightMatchesMove(it.moves.last(), it.lastMovingPiece, hlSet)
                    }
                    if (hlMatches.isNotEmpty()) {
                        matches = ArrayList(hlMatches)
                        break
                    } else if (depth < depthLimit && nextFrontier.isNotEmpty()) {
                        // A longer sequence (e.g. 2-ply or 3-ply premove chain) may end on the highlighted squares!
                        if (fallbackShorterMatches == null) {
                            fallbackShorterMatches = depthMatches
                        }
                        frontier = nextFrontier
                        continue
                    }
                } else if (singleHighlightSquare != null && depthMatches.size > 1) {
                    val singleHl = depthMatches.filter {
                        val lm = it.moves.last()
                        lm.from == singleHighlightSquare || lm.to == singleHighlightSquare
                    }
                    if (singleHl.isNotEmpty()) {
                        matches = ArrayList(singleHl)
                        break
                    }
                }
                matches = depthMatches
                break
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }

        if (matches.isEmpty() && fallbackShorterMatches != null) {
            matches = fallbackShorterMatches
        }

        // Fallback ONLY if normal position couldn't match an actual castling move due to missing castling rights
        if (matches.isEmpty()) {
            val inferredStart = position.withInferredHomeCastlingRights()
            if (inferredStart.castlingMask != position.castlingMask) {
                val castleFallbackMatches = searchCastlingFallbackExact(
                    inferredStart = inferredStart,
                    targetSig = targetSig,
                    targetWhiteBb = targetWhiteBb,
                    targetBlackBb = targetBlackBb,
                    hlSet = hlSet,
                    singleHighlightSquare = singleHighlightSquare,
                    depthLimit = depthLimit
                )
                if (castleFallbackMatches.isNotEmpty()) {
                    startPos = inferredStart
                    matches = castleFallbackMatches
                }
            }
        }

        // 2. Visual Premove Preview guard (Chess.com / Lichess mobile move the waiting player's piece on screen!)
        if (matches.isEmpty() && isQueuedPremovePreview(position, observed, targetSig, observedWhiteMask, observedBlackMask)) {
            clearRejectionState()
            return ReconciliationResult(
                Outcome.PREMOVE_QUEUED,
                position,
                lastMoveUci,
                lastMoveSan,
                "Đã đặt Premove — chờ đối thủ đi…"
            )
        }

        // 3. Strict 1-ply fuzzy fallback: NEVER allow premature detection when m.from is still occupied!
        if (matches.isEmpty() && maxSquareMismatches > 0) {
            val obsOcc = if ((observedWhiteMask or observedBlackMask) != 0L) {
                observedWhiteMask or observedBlackMask
            } else {
                observed.occupiedBitboard
            }
            val obsMoverArmy = if ((observedWhiteMask or observedBlackMask) != 0L) {
                if (position.whiteToMove) observedWhiteMask else observedBlackMask
            } else {
                if (position.whiteToMove) observed.whiteBitboard else observed.blackBitboard
            }
            val obsOccCount = java.lang.Long.bitCount(obsOcc)

            var bestDist = Int.MAX_VALUE
            var bestList = ArrayList<SearchNode>()
            for (cand in depth1Candidates) {
                val mv = cand.moves[0]
                val fromBit = 1L shl mv.from
                val toBit = 1L shl mv.to

                // Invariant 1: Origin square MUST actually be vacated!
                if (observed.pieceAt(mv.from) != '.' || (obsOcc and fromBit) != 0L) continue
                // Invariant 2: Destination square MUST hold a piece of the mover's army!
                val obsToPiece = observed.pieceAt(mv.to)
                if (obsToPiece == '.' || obsToPiece.isUpperCase() != position.whiteToMove) continue
                if ((obsMoverArmy and toBit) == 0L) continue
                // Invariant 3: Total piece count conservation (prevents hallucinating captures before mover leaves)
                if (obsOccCount != java.lang.Long.bitCount(cand.pos.occupiedBitboard)) continue

                val d = boardDiff(observed, cand.pos)
                if (d < bestDist) {
                    bestDist = d
                    bestList = arrayListOf(cand)
                } else if (d == bestDist) {
                    bestList.add(cand)
                }
            }
            if (bestDist <= maxSquareMismatches && bestList.size == 1) {
                matches.add(bestList[0])
                usedFuzzy = true
            }
        }

        if (matches.isEmpty()) {
            recordRejection()
            return ReconciliationResult(
                Outcome.REJECTED,
                position,
                lastMoveUci,
                lastMoveSan,
                detail = "Chưa khớp nước hợp lệ ($stuckTicks)"
            )
        }

        val unique = LinkedHashMap<String, SearchNode>()
        for (m in matches) {
            unique.putIfAbsent("${m.pos.boardFen()}|${m.pos.whiteToMove}|${m.pos.castlingMask}|${m.pos.epSquare}", m)
        }
        if (unique.size > 1) {
            recordRejection()
            return ReconciliationResult(Outcome.AMBIGUOUS, position, lastMoveUci, lastMoveSan, "Có ${unique.size} thế cờ khớp")
        }

        val chosen = unique.values.first()
        val targetBoardFen = chosen.pos.boardFen()
        val confirmedByTarget = pendingConfirmTargetBoardFen != null && pendingConfirmTargetBoardFen == targetBoardFen

        // Only fuzzy (1-mismatch) matches require a second confirmation frame matching chosen.pos.boardFen();
        // exact 0-mismatch 1..4 ply legal moves commit immediately once motion has settled!
        if (usedFuzzy && !allowFuzzyOrMultiPlyCommit && !confirmedByTarget) {
            unconfirmedWobbleStreak++
            if (unconfirmedWobbleStreak >= 6) {
                pendingConfirmTargetBoardFen = null
                unconfirmedWobbleStreak = 0
                recordRejection()
                return ReconciliationResult(
                    Outcome.REJECTED,
                    position,
                    lastMoveUci,
                    lastMoveSan,
                    detail = "Nhiễu kéo dài ($stuckTicks)"
                )
            }
            pendingConfirmTargetBoardFen = targetBoardFen
            rejectionsSinceConfirmCandidate = 0
            return ReconciliationResult(
                Outcome.UNCHANGED,
                position,
                lastMoveUci,
                lastMoveSan,
                detail = "Đang xác nhận nước đi…",
                plyCount = chosen.moves.size,
                wasFuzzy = true,
                needsSecondConfirmation = true
            )
        }

        return commitChosenNode(startPos, chosen, highlightedSquares, hlSet, usedFuzzy)
    }

    @Synchronized
    fun reconcileOccupancyAndColors(
        whiteMask: Long,
        blackMask: Long,
        highlightedSquares: Pair<Int, Int>? = null,
        singleHighlightSquare: Int? = null,
        maxPlies: Int = 4,
        maxMismatches: Int = 1,
        allowFuzzyOrMultiPlyCommit: Boolean = true
    ): ReconciliationResult {
        val currentWhite = position.whiteBitboard
        val currentBlack = position.blackBitboard
        if (whiteMask == currentWhite && blackMask == currentBlack) {
            clearRejectionState()
            return ReconciliationResult(Outcome.UNCHANGED, position, lastMoveUci, lastMoveSan)
        }

        val obsOcc = whiteMask or blackMask
        val obsMoverMask = if (position.whiteToMove) whiteMask else blackMask

        // Color-agnostic mid-drag / lifted-piece guard (protects BOTH own turn and opponent-turn premove pickup!)
        val missingWhite = currentWhite and whiteMask.inv()
        val missingBlack = currentBlack and blackMask.inv()
        val addedWhite = whiteMask and currentWhite.inv()
        val addedBlack = blackMask and currentBlack.inv()
        if (addedWhite == 0L && addedBlack == 0L) {
            val mw = java.lang.Long.bitCount(missingWhite)
            val mb = java.lang.Long.bitCount(missingBlack)
            if ((mw in 1..2 && mb == 0) || (mb in 1..2 && mw == 0) || (mw == 1 && mb == 1)) {
                clearRejectionState()
                return ReconciliationResult(Outcome.HOLDING_PIECE, position, lastMoveUci, lastMoveSan, "Đang cầm quân — chờ thả quân…")
            }
        }

        val hlSet = if (highlightedSquares != null) setOf(highlightedSquares.first, highlightedSquares.second) else emptySet()
        val depthLimit = maxPlies.coerceIn(1, 4)
        var startPos = position
        var frontier = listOf(SearchNode(startPos, emptyList(), diff = 64))
        var bestExact = ArrayList<SearchNode>()
        var fallbackShorterExact: ArrayList<SearchNode>? = null
        var bestFuzzy = ArrayList<SearchNode>()
        var bestFuzzyDiff = Int.MAX_VALUE

        val activeSideBitboardHighlightedLast = run {
            if (highlightedSquares == null) false
            else {
                val b1 = 1L shl highlightedSquares.first
                val b2 = 1L shl highlightedSquares.second
                val occ1 = (obsOcc and b1) != 0L
                val occ2 = (obsOcc and b2) != 0L
                if (occ1 != occ2) {
                    val dstBit = if (occ1) b1 else b2
                    (obsMoverMask and dstBit) != 0L
                } else if (!occ1 && !occ2) {
                    val castleSideWhite = inferLichessEmptyCastlingBitboardsMoverIsWhite(whiteMask, blackMask, hlSet)
                    castleSideWhite != null && castleSideWhite == position.whiteToMove
                } else {
                    false
                }
            }
        }

        for (depth in 1..depthLimit) {
            if (depth == 3 && bestExact.isEmpty() && fallbackShorterExact == null && !activeSideBitboardHighlightedLast) {
                if (isQueuedPremoveBitboards(position, whiteMask, blackMask)) {
                    clearRejectionState()
                    return ReconciliationResult(
                        Outcome.PREMOVE_QUEUED,
                        position,
                        lastMoveUci,
                        lastMoveSan,
                        "Đã đặt Premove — chờ đối thủ đi…"
                    )
                }
            }

            val rem = depthLimit - depth
            val nextFrontier = ArrayList<SearchNode>()
            val depthExact = ArrayList<SearchNode>()
            for (parent in frontier) {
                for (m in parent.pos.legalMoves()) {
                    val movingPiece = parent.pos.pieceAt(m.from)
                    val isCastle = isCastlingMove(movingPiece, m)
                    val nextPos = parent.pos.applyMove(m)
                    val diff = java.lang.Long.bitCount(nextPos.whiteBitboard xor whiteMask) +
                        java.lang.Long.bitCount(nextPos.blackBitboard xor blackMask)
                    val node = SearchNode(
                        pos = nextPos,
                        moves = parent.moves + m,
                        lastMovingPiece = movingPiece,
                        usedCastling = parent.usedCastling || isCastle,
                        diff = diff
                    )
                    if (diff == 0) {
                        depthExact.add(node)
                    } else {
                        if (diff <= maxMismatches && depth == 1) {
                            val fromVacated = (obsOcc and (1L shl m.from)) == 0L
                            val toOccupiedByMover = (obsMoverMask and (1L shl m.to)) != 0L
                            val countMatches = java.lang.Long.bitCount(obsOcc) == java.lang.Long.bitCount(nextPos.occupiedBitboard)
                            if (fromVacated && toOccupiedByMover && countMatches) {
                                if (diff < bestFuzzyDiff) {
                                    bestFuzzyDiff = diff
                                    bestFuzzy = arrayListOf(node)
                                } else if (diff == bestFuzzyDiff) {
                                    bestFuzzy.add(node)
                                }
                            }
                        }
                        if (rem > 0 && diff <= 4 * rem && nextFrontier.size < 4000) {
                            nextFrontier.add(node)
                        }
                    }
                }
            }

            if (depth == 1 && depthExact.isEmpty() && (hlSet.isNotEmpty() || turnAmbiguousAfterSync)) {
                val oppResolved = tryResolveOppositeTurnOnePlyBitboards(whiteMask, blackMask, hlSet)
                if (oppResolved != null) {
                    return oppResolved
                }
            }

            if (depthExact.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hl = depthExact.filter { highlightMatchesMove(it.moves.last(), it.lastMovingPiece, hlSet) }
                    if (hl.isNotEmpty()) {
                        bestExact = ArrayList(hl)
                        break
                    } else if (depth < depthLimit && nextFrontier.isNotEmpty()) {
                        if (fallbackShorterExact == null) fallbackShorterExact = depthExact
                        frontier = nextFrontier
                        continue
                    }
                } else if (singleHighlightSquare != null && depthExact.size > 1) {
                    val shl = depthExact.filter {
                        val lm = it.moves.last()
                        lm.from == singleHighlightSquare || lm.to == singleHighlightSquare
                    }
                    if (shl.isNotEmpty()) {
                        bestExact = ArrayList(shl)
                        break
                    }
                }
                bestExact = depthExact
                break
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }

        if (bestExact.isEmpty() && fallbackShorterExact != null) {
            bestExact = fallbackShorterExact
        }

        if (bestExact.isEmpty()) {
            val inferredStart = position.withInferredHomeCastlingRights()
            if (inferredStart.castlingMask != position.castlingMask) {
                val castleBitboardMatches = searchCastlingFallbackBitboards(
                    inferredStart = inferredStart,
                    whiteMask = whiteMask,
                    blackMask = blackMask,
                    hlSet = hlSet,
                    singleHighlightSquare = singleHighlightSquare,
                    depthLimit = depthLimit
                )
                if (castleBitboardMatches.isNotEmpty()) {
                    startPos = inferredStart
                    bestExact = castleBitboardMatches
                }
            }
        }

        // Visual Premove Preview check on bitboards
        if (bestExact.isEmpty() && bestFuzzy.isEmpty() && isQueuedPremoveBitboards(position, whiteMask, blackMask)) {
            clearRejectionState()
            return ReconciliationResult(Outcome.PREMOVE_QUEUED, position, lastMoveUci, lastMoveSan, "Đã đặt Premove — chờ đối thủ đi…")
        }

        val usedFuzzy = bestExact.isEmpty()
        val chosenList = if (bestExact.isNotEmpty()) bestExact else bestFuzzy
        if (chosenList.isEmpty()) {
            recordRejection()
            return ReconciliationResult(Outcome.REJECTED, position, lastMoveUci, lastMoveSan)
        }

        // Collapse promotion siblings (q, r, b, n) on the exact same (from, to) sequence by preferring Queen 'q'
        val collapsedPromotions = collapseBitboardPromotionCandidates(chosenList)
        val unique = LinkedHashMap<String, SearchNode>()
        for (n in collapsedPromotions) {
            unique.putIfAbsent("${n.pos.boardFen()}|${n.pos.whiteToMove}", n)
        }
        if (unique.size > 1) {
            recordRejection()
            return ReconciliationResult(Outcome.AMBIGUOUS, position, lastMoveUci, lastMoveSan)
        }
        val chosen = unique.values.first()
        val targetBoardFen = chosen.pos.boardFen()
        val confirmedByTarget = pendingConfirmTargetBoardFen != null && pendingConfirmTargetBoardFen == targetBoardFen

        if (usedFuzzy && !allowFuzzyOrMultiPlyCommit && !confirmedByTarget) {
            unconfirmedWobbleStreak++
            if (unconfirmedWobbleStreak >= 6) {
                pendingConfirmTargetBoardFen = null
                unconfirmedWobbleStreak = 0
                recordRejection()
                return ReconciliationResult(Outcome.REJECTED, position, lastMoveUci, lastMoveSan)
            }
            pendingConfirmTargetBoardFen = targetBoardFen
            rejectionsSinceConfirmCandidate = 0
            return ReconciliationResult(
                Outcome.UNCHANGED,
                position,
                lastMoveUci,
                lastMoveSan,
                plyCount = chosen.moves.size,
                wasFuzzy = true,
                needsSecondConfirmation = true
            )
        }

        return commitChosenNode(startPos, chosen, highlightedSquares, hlSet, usedFuzzy)
    }

    private fun commitChosenNode(
        startPos: ChessPosition,
        chosen: SearchNode,
        highlightedSquares: Pair<Int, Int>?,
        hlSet: Set<Int>,
        usedFuzzy: Boolean
    ): ReconciliationResult {
        val originalCastlingMask = position.castlingMask
        var cur = startPos
        var lastSan = ""
        var whiteCastled = false
        var blackCastled = false
        for (mv in chosen.moves) {
            val movingPiece = cur.pieceAt(mv.from)
            if (isCastlingMove(movingPiece, mv)) {
                if (movingPiece == 'K') whiteCastled = true
                if (movingPiece == 'k') blackCastled = true
            }
            lastSan = cur.toSan(mv)
            cur = cur.applyMove(mv)
        }

        // Ensure fallback home-castling inference never re-grants lost castling rights to a side that didn't castle
        if (startPos.castlingMask != originalCastlingMask) {
            var allowedMask = originalCastlingMask
            if (whiteCastled) allowedMask = allowedMask or (ChessPosition.CASTLE_WK or ChessPosition.CASTLE_WQ)
            if (blackCastled) allowedMask = allowedMask or (ChessPosition.CASTLE_BK or ChessPosition.CASTLE_BQ)
            val cleanCastleMask = cur.castlingMask and allowedMask
            if (cleanCastleMask != cur.castlingMask) {
                cur = rebuildWithCastlingMask(cur, cleanCastleMask)
            }
        }

        position = cur
        lastMoveUci = chosen.moves.last().uci()
        lastMoveSan = lastSan
        turnAmbiguousAfterSync = false
        clearRejectionState()

        // Fix #10 (fallbackShorterMatches out-of-order 2-ply swallow):
        // If a 2-ply [m1, m2] match committed where highlightedSquares clearly belongs to m1
        // (empty m1.from + m1's piece color still sitting on m1.to, while m2 moved a different piece and is NOT highlighted),
        // repair position.whiteToMove via correctTurnFromHighlight so we are never left inverted on "Chờ đối thủ"!
        if (chosen.moves.size == 2 && highlightedSquares != null) {
            val m1 = chosen.moves[0]
            val m2 = chosen.moves[1]
            val m1MovingPiece = startPos.pieceAt(m1.from)
            val m1IsWhite = startPos.whiteToMove
            val afterM1 = startPos.applyMove(m1)
            val m2MovingPiece = afterM1.pieceAt(m2.from)
            val m1MatchesHl = highlightMatchesMove(m1, m1MovingPiece, hlSet)
            val m2MatchesHl = highlightMatchesMove(m2, m2MovingPiece, hlSet)
            val m1OriginEmpty = position.pieceAt(m1.from) == '.'
            val m1DestPiece = position.pieceAt(m1.to)
            val m1ColorStillOnDest = m1DestPiece != '.' && m1DestPiece.isUpperCase() == m1IsWhite
            val m2MovedDifferentPiece = m2.from != m1.to && m2.to != m1.to
            if (m1MatchesHl && !m2MatchesHl && m1OriginEmpty && m1ColorStillOnDest && m2MovedDifferentPiece) {
                if (correctTurnFromHighlight(highlightedSquares)) {
                    val reorderedAfterM2 = startPos.withTurn(!m1IsWhite).applyMove(m2)
                    val m1InOrder = reorderedAfterM2.parseUciMove(m1.uci())
                    if (m1InOrder != null) {
                        lastMoveUci = m1InOrder.uci()
                        lastMoveSan = reorderedAfterM2.toSan(m1InOrder)
                    }
                }
            }
        }

        return ReconciliationResult(
            Outcome.ADVANCED,
            position,
            lastMoveUci,
            lastMoveSan,
            plyCount = chosen.moves.size,
            wasFuzzy = usedFuzzy
        )
    }

    private fun tryResolveOppositeTurnOnePly(
        targetSig: LongArray,
        hlSet: Set<Int>
    ): ReconciliationResult? {
        val oppTurn = !position.whiteToMove
        val oppBase = position.withTurn(oppTurn)
        if (!oppBase.isValid()) return null

        val candidates = ArrayList<Pair<ChessPosition, ChessPosition.Move>>()
        for (m in oppBase.legalMoves()) {
            val after = oppBase.applyMove(m)
            if (placementTuple(after).contentEquals(targetSig)) {
                candidates.add(oppBase to m)
            }
        }
        if (candidates.isEmpty()) {
            val oppInferred = position.withInferredHomeCastlingRights().withTurn(oppTurn)
            if (oppInferred.castlingMask != oppBase.castlingMask && oppInferred.isValid()) {
                for (m in oppInferred.legalMoves()) {
                    val movingPiece = oppInferred.pieceAt(m.from)
                    if (!isCastlingMove(movingPiece, m)) continue
                    val after = oppInferred.applyMove(m)
                    if (placementTuple(after).contentEquals(targetSig)) {
                        candidates.add(oppInferred to m)
                    }
                }
            }
        }
        if (candidates.isEmpty()) return null

        if (hlSet.isNotEmpty()) {
            val hlMatched = candidates.filter { (start, mv) ->
                highlightMatchesMove(mv, start.pieceAt(mv.from), hlSet)
            }
            val uniqueHl = LinkedHashMap<String, Pair<ChessPosition, ChessPosition.Move>>()
            for (pair in hlMatched) {
                val after = pair.first.applyMove(pair.second)
                uniqueHl.putIfAbsent(after.boardFen(), pair)
            }
            if (uniqueHl.size == 1) {
                val (start, mv) = uniqueHl.values.first()
                val node = SearchNode(
                    pos = start.applyMove(mv),
                    moves = listOf(mv),
                    lastMovingPiece = start.pieceAt(mv.from),
                    usedCastling = isCastlingMove(start.pieceAt(mv.from), mv)
                )
                return commitChosenNode(start, node, null, emptySet(), usedFuzzy = false)
            }
        }

        if (turnAmbiguousAfterSync) {
            val uniqueOpp = LinkedHashMap<String, Pair<ChessPosition, ChessPosition.Move>>()
            for (pair in candidates) {
                val after = pair.first.applyMove(pair.second)
                uniqueOpp.putIfAbsent(after.boardFen(), pair)
            }
            if (uniqueOpp.size == 1) {
                val (start, mv) = uniqueOpp.values.first()
                val node = SearchNode(
                    pos = start.applyMove(mv),
                    moves = listOf(mv),
                    lastMovingPiece = start.pieceAt(mv.from),
                    usedCastling = isCastlingMove(start.pieceAt(mv.from), mv)
                )
                return commitChosenNode(start, node, null, emptySet(), usedFuzzy = false)
            }
        }
        return null
    }

    private fun tryResolveOppositeTurnOnePlyBitboards(
        whiteMask: Long,
        blackMask: Long,
        hlSet: Set<Int>
    ): ReconciliationResult? {
        val oppTurn = !position.whiteToMove
        val oppBase = position.withTurn(oppTurn)
        if (!oppBase.isValid()) return null

        val rawNodes = ArrayList<Pair<ChessPosition, SearchNode>>()
        for (m in oppBase.legalMoves()) {
            val movingPiece = oppBase.pieceAt(m.from)
            val after = oppBase.applyMove(m)
            if (after.whiteBitboard == whiteMask && after.blackBitboard == blackMask) {
                rawNodes.add(
                    oppBase to SearchNode(
                        pos = after,
                        moves = listOf(m),
                        lastMovingPiece = movingPiece,
                        usedCastling = isCastlingMove(movingPiece, m)
                    )
                )
            }
        }
        if (rawNodes.isEmpty()) {
            val oppInferred = position.withInferredHomeCastlingRights().withTurn(oppTurn)
            if (oppInferred.castlingMask != oppBase.castlingMask && oppInferred.isValid()) {
                for (m in oppInferred.legalMoves()) {
                    val movingPiece = oppInferred.pieceAt(m.from)
                    if (!isCastlingMove(movingPiece, m)) continue
                    val after = oppInferred.applyMove(m)
                    if (after.whiteBitboard == whiteMask && after.blackBitboard == blackMask) {
                        rawNodes.add(
                            oppInferred to SearchNode(
                                pos = after,
                                moves = listOf(m),
                                lastMovingPiece = movingPiece,
                                usedCastling = true
                            )
                        )
                    }
                }
            }
        }
        if (rawNodes.isEmpty()) return null

        if (hlSet.isNotEmpty()) {
            val hlPairs = rawNodes.filter { (_, node) ->
                highlightMatchesMove(node.moves[0], node.lastMovingPiece, hlSet)
            }
            val collapsed = collapsePairedPromotionCandidates(hlPairs)
            if (collapsed.size == 1) {
                val (start, node) = collapsed[0]
                return commitChosenNode(start, node, null, emptySet(), usedFuzzy = false)
            }
        }

        if (turnAmbiguousAfterSync) {
            val collapsed = collapsePairedPromotionCandidates(rawNodes)
            if (collapsed.size == 1) {
                val (start, node) = collapsed[0]
                return commitChosenNode(start, node, null, emptySet(), usedFuzzy = false)
            }
        }
        return null
    }

    private fun searchCastlingFallbackExact(
        inferredStart: ChessPosition,
        targetSig: LongArray,
        targetWhiteBb: Long,
        targetBlackBb: Long,
        hlSet: Set<Int>,
        singleHighlightSquare: Int?,
        depthLimit: Int
    ): ArrayList<SearchNode> {
        var frontier = listOf(SearchNode(inferredStart, emptyList()))
        var fallbackShorter: ArrayList<SearchNode>? = null
        for (depth in 1..depthLimit) {
            val rem = depthLimit - depth
            val nextFrontier = ArrayList<SearchNode>()
            val depthCastleMatches = ArrayList<SearchNode>()
            for (parent in frontier) {
                for (m in parent.pos.legalMoves()) {
                    val movingPiece = parent.pos.pieceAt(m.from)
                    val isCastle = isCastlingMove(movingPiece, m)
                    val nextPos = parent.pos.applyMove(m)
                    val usedCastle = parent.usedCastling || isCastle
                    val item = SearchNode(nextPos, parent.moves + m, movingPiece, usedCastle)
                    val armyDiff = java.lang.Long.bitCount(nextPos.whiteBitboard xor targetWhiteBb) +
                        java.lang.Long.bitCount(nextPos.blackBitboard xor targetBlackBb)
                    if (usedCastle && armyDiff == 0 && placementTuple(nextPos).contentEquals(targetSig)) {
                        depthCastleMatches.add(item)
                    } else if (rem > 0 && armyDiff <= 4 * rem && nextFrontier.size < 4500) {
                        nextFrontier.add(item)
                    }
                }
            }
            if (depthCastleMatches.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hl = depthCastleMatches.filter { highlightMatchesMove(it.moves.last(), it.lastMovingPiece, hlSet) }
                    if (hl.isNotEmpty()) return ArrayList(hl)
                    if (depth < depthLimit && nextFrontier.isNotEmpty()) {
                        if (fallbackShorter == null) fallbackShorter = depthCastleMatches
                        frontier = nextFrontier
                        continue
                    }
                } else if (singleHighlightSquare != null && depthCastleMatches.size > 1) {
                    val shl = depthCastleMatches.filter {
                        val lm = it.moves.last()
                        lm.from == singleHighlightSquare || lm.to == singleHighlightSquare
                    }
                    if (shl.isNotEmpty()) return ArrayList(shl)
                }
                return depthCastleMatches
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }
        return fallbackShorter ?: ArrayList()
    }

    private fun searchCastlingFallbackBitboards(
        inferredStart: ChessPosition,
        whiteMask: Long,
        blackMask: Long,
        hlSet: Set<Int>,
        singleHighlightSquare: Int?,
        depthLimit: Int
    ): ArrayList<SearchNode> {
        var frontier = listOf(SearchNode(inferredStart, emptyList(), diff = 64))
        var fallbackShorter: ArrayList<SearchNode>? = null
        for (depth in 1..depthLimit) {
            val rem = depthLimit - depth
            val nextFrontier = ArrayList<SearchNode>()
            val depthCastleMatches = ArrayList<SearchNode>()
            for (parent in frontier) {
                for (m in parent.pos.legalMoves()) {
                    val movingPiece = parent.pos.pieceAt(m.from)
                    val isCastle = isCastlingMove(movingPiece, m)
                    val nextPos = parent.pos.applyMove(m)
                    val usedCastle = parent.usedCastling || isCastle
                    val diff = java.lang.Long.bitCount(nextPos.whiteBitboard xor whiteMask) +
                        java.lang.Long.bitCount(nextPos.blackBitboard xor blackMask)
                    val item = SearchNode(nextPos, parent.moves + m, movingPiece, usedCastle, diff)
                    if (usedCastle && diff == 0) {
                        depthCastleMatches.add(item)
                    } else if (rem > 0 && diff <= 4 * rem && nextFrontier.size < 4000) {
                        nextFrontier.add(item)
                    }
                }
            }
            if (depthCastleMatches.isNotEmpty()) {
                if (hlSet.isNotEmpty()) {
                    val hl = depthCastleMatches.filter { highlightMatchesMove(it.moves.last(), it.lastMovingPiece, hlSet) }
                    if (hl.isNotEmpty()) return ArrayList(hl)
                    if (depth < depthLimit && nextFrontier.isNotEmpty()) {
                        if (fallbackShorter == null) fallbackShorter = depthCastleMatches
                        frontier = nextFrontier
                        continue
                    }
                } else if (singleHighlightSquare != null && depthCastleMatches.size > 1) {
                    val shl = depthCastleMatches.filter {
                        val lm = it.moves.last()
                        lm.from == singleHighlightSquare || lm.to == singleHighlightSquare
                    }
                    if (shl.isNotEmpty()) return ArrayList(shl)
                }
                return depthCastleMatches
            }
            frontier = nextFrontier
            if (frontier.isEmpty()) break
        }
        return fallbackShorter ?: ArrayList()
    }

    private fun collapseBitboardPromotionCandidates(nodes: List<SearchNode>): List<SearchNode> {
        if (nodes.size <= 1) return nodes
        val byCoordPath = LinkedHashMap<List<Int>, MutableList<SearchNode>>()
        for (n in nodes) {
            val coordKey = n.moves.map { (it.from shl 6) or it.to }
            byCoordPath.getOrPut(coordKey) { ArrayList(4) }.add(n)
        }
        val collapsed = ArrayList<SearchNode>(byCoordPath.size)
        for (group in byCoordPath.values) {
            val preferred = group.firstOrNull { cand ->
                cand.moves.all { it.promotion == '\u0000' || it.promotion == 'q' }
            } ?: group.first()
            collapsed.add(preferred)
        }
        return collapsed
    }

    private fun collapsePairedPromotionCandidates(
        pairs: List<Pair<ChessPosition, SearchNode>>
    ): List<Pair<ChessPosition, SearchNode>> {
        if (pairs.size <= 1) return pairs
        val byCoordPath = LinkedHashMap<List<Int>, MutableList<Pair<ChessPosition, SearchNode>>>()
        for (p in pairs) {
            val coordKey = p.second.moves.map { (it.from shl 6) or it.to }
            byCoordPath.getOrPut(coordKey) { ArrayList(4) }.add(p)
        }
        val dedup = LinkedHashMap<String, Pair<ChessPosition, SearchNode>>()
        for (group in byCoordPath.values) {
            val preferred = group.firstOrNull { (_, cand) ->
                cand.moves.all { it.promotion == '\u0000' || it.promotion == 'q' }
            } ?: group.first()
            dedup.putIfAbsent("${preferred.second.pos.boardFen()}|${preferred.second.pos.whiteToMove}", preferred)
        }
        return dedup.values.toList()
    }

    /**
     * Port of Desktop GameState.correct_turn_from_highlight (worker.py lines 1004-1049), upgraded for:
     * - Ray-clear move geometry check (never tricked by blocked B/R/Q rays or pawn mid-squares)
     * - Lichess 2-empty-square castling highlights (e1+h1, e1+a1, e8+h8, e8+a8)
     * - Single empty origin highlight disambiguation when strictly one army could have vacated it.
     */
    @Synchronized
    @JvmOverloads
    fun correctTurnFromHighlight(
        highlightedSquares: Pair<Int, Int>?,
        singleHighlightSquare: Int? = null
    ): Boolean {
        var expectedWhiteToMove: Boolean? = null
        var inferredUci: String? = null
        var epName = "-"
        var clearWhiteCastle = false
        var clearBlackCastle = false

        if (highlightedSquares != null) {
            val s1 = highlightedSquares.first
            val s2 = highlightedSquares.second
            if (s1 in 0..63 && s2 in 0..63 && s1 != s2) {
                val p1 = position.pieceAt(s1)
                val p2 = position.pieceAt(s2)
                if (p1 == '.' && p2 == '.') {
                    val pairSet = setOf(s1, s2)
                    when {
                        pairSet == setOf(60, 63) && position.pieceAt(62) == 'k' && position.pieceAt(61) == 'r' -> {
                            expectedWhiteToMove = true
                            inferredUci = "e8g8"
                            clearBlackCastle = true
                        }
                        pairSet == setOf(60, 56) && position.pieceAt(58) == 'k' && position.pieceAt(59) == 'r' -> {
                            expectedWhiteToMove = true
                            inferredUci = "e8c8"
                            clearBlackCastle = true
                        }
                        pairSet == setOf(4, 7) && position.pieceAt(6) == 'K' && position.pieceAt(5) == 'R' -> {
                            expectedWhiteToMove = false
                            inferredUci = "e1g1"
                            clearWhiteCastle = true
                        }
                        pairSet == setOf(4, 0) && position.pieceAt(2) == 'K' && position.pieceAt(3) == 'R' -> {
                            expectedWhiteToMove = false
                            inferredUci = "e1c1"
                            clearWhiteCastle = true
                        }
                    }
                } else if ((p1 == '.') != (p2 == '.')) {
                    val src = if (p1 == '.') s1 else s2
                    val dst = if (p1 == '.') s2 else s1
                    val movedPiece = position.pieceAt(dst)
                    if (position.matchesMoveGeometry(src, dst, movedPiece)) {
                        expectedWhiteToMove = !movedPiece.isUpperCase()
                        inferredUci = "${ChessPosition.squareName(src)}${ChessPosition.squareName(dst)}"
                        if (movedPiece == 'K') clearWhiteCastle = true
                        if (movedPiece == 'k') clearBlackCastle = true
                        if (movedPiece.lowercaseChar() == 'p' && (src and 7) == (dst and 7) && abs((src shr 3) - (dst shr 3)) == 2) {
                            epName = ChessPosition.squareName((src + dst) ushr 1)
                        }
                    }
                }
            }
        }

        if (expectedWhiteToMove == null && singleHighlightSquare != null && singleHighlightSquare in 0..63) {
            if (position.pieceAt(singleHighlightSquare) == '.') {
                var whiteCandidateDst = -1
                var whiteCount = 0
                var blackCandidateDst = -1
                var blackCount = 0
                for (dst in 0 until 64) {
                    val piece = position.pieceAt(dst)
                    if (piece == '.') continue
                    if (position.matchesMoveGeometry(singleHighlightSquare, dst, piece)) {
                        if (piece.isUpperCase()) {
                            whiteCount++
                            whiteCandidateDst = dst
                        } else {
                            blackCount++
                            blackCandidateDst = dst
                        }
                    }
                }
                if (whiteCount > 0 && blackCount == 0) {
                    expectedWhiteToMove = false
                    if (whiteCount == 1) {
                        inferredUci = "${ChessPosition.squareName(singleHighlightSquare)}${ChessPosition.squareName(whiteCandidateDst)}"
                    }
                } else if (blackCount > 0 && whiteCount == 0) {
                    expectedWhiteToMove = true
                    if (blackCount == 1) {
                        inferredUci = "${ChessPosition.squareName(singleHighlightSquare)}${ChessPosition.squareName(blackCandidateDst)}"
                    }
                }
            }
        }

        val nextTurn = expectedWhiteToMove ?: return false
        if (nextTurn == position.whiteToMove) {
            turnAmbiguousAfterSync = false
            return false
        }

        var nextCastleMask = position.castlingMask
        if (clearWhiteCastle) nextCastleMask = nextCastleMask and (ChessPosition.CASTLE_WK or ChessPosition.CASTLE_WQ).inv()
        if (clearBlackCastle) nextCastleMask = nextCastleMask and (ChessPosition.CASTLE_BK or ChessPosition.CASTLE_BQ).inv()

        val turnChar = if (nextTurn) "w" else "b"
        val castleStr = formatCastlingMask(nextCastleMask)
        val bfen = position.boardFen()
        var repaired = ChessPosition.fromFen("$bfen $turnChar $castleStr $epName 0 ${position.fullmoveNumber}")
        if (repaired == null || !repaired.isValid()) {
            repaired = ChessPosition.fromFen("$bfen $turnChar $castleStr - 0 ${position.fullmoveNumber}")
        }
        if (repaired == null || !repaired.isValid()) return false

        position = repaired
        if (inferredUci != null) {
            lastMoveUci = inferredUci
        }
        lastMoveSan = null
        turnAmbiguousAfterSync = false
        clearRejectionState()
        return true
    }

    /**
     * Desktop-grade safe auto-resync gate: requires an identical, plausible chess board
     * to stay completely settled across >= 16 reads (>= 1.25s) so dragging or pausing a finger
     * mid-move NEVER triggers a premature destructive resync after 180ms.
     */
    @Synchronized
    fun shouldAutoResync(observedBoardFen: String, isPlausible: Boolean, nowMs: Long): Boolean {
        if (!isPlausible) {
            lastRejectedBoardFen = null
            sameRejectedCount = 0
            sameRejectedSinceMs = 0L
            return false
        }
        if (observedBoardFen != lastRejectedBoardFen) {
            lastRejectedBoardFen = observedBoardFen
            sameRejectedCount = 1
            sameRejectedSinceMs = nowMs
            return false
        }
        sameRejectedCount++
        return sameRejectedCount >= 16 && (nowMs - sameRejectedSinceMs) >= 1250L
    }

    @Synchronized
    @JvmOverloads
    fun resyncPiecePlacement(
        boardFen: String,
        whiteToMove: Boolean,
        lastMove: String? = null,
        turnAmbiguous: Boolean = false
    ): Boolean {
        val observed = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return false
        val castleStr = ChessPosition.inferHomeCastlingFen(observed.board)
        val totalPieces = java.lang.Long.bitCount(observed.occupiedBitboard)
        val estimatedFullmove = if (boardFen == ChessPosition.STARTING_BOARD_FEN) {
            1
        } else {
            max(2, 1 + (32 - totalPieces))
        }

        for (candidateTurn in listOf(whiteToMove, !whiteToMove)) {
            var epName = "-"
            if (lastMove != null && lastMove.length >= 4) {
                val from = ChessPosition.parseSquare(lastMove.substring(0, 2))
                val to = ChessPosition.parseSquare(lastMove.substring(2, 4))
                if (from >= 0 && to >= 0) {
                    val moved = observed.pieceAt(to)
                    if (moved.lowercaseChar() == 'p' && moved.isUpperCase() != candidateTurn &&
                        (from and 7) == (to and 7) && abs((from shr 3) - (to shr 3)) == 2
                    ) {
                        epName = ChessPosition.squareName((from + to) ushr 1)
                    }
                }
            }
            val turnChar = if (candidateTurn) "w" else "b"
            var recovered = ChessPosition.fromFen("$boardFen $turnChar $castleStr $epName 0 $estimatedFullmove")
            if (recovered == null || !recovered.isValid()) {
                recovered = ChessPosition.fromFen("$boardFen $turnChar $castleStr - 0 $estimatedFullmove")
            }
            if (recovered == null || !recovered.isValid()) {
                recovered = ChessPosition.fromFen("$boardFen $turnChar - - 0 $estimatedFullmove")
            }
            if (recovered != null && recovered.isValid()) {
                position = recovered
                lastMoveUci = lastMove
                lastMoveSan = null
                turnAmbiguousAfterSync = (candidateTurn == whiteToMove) &&
                    turnAmbiguous &&
                    !recovered.isInCheck(true) &&
                    !recovered.isInCheck(false)
                clearRejectionState()
                return true
            }
        }
        return false
    }

    private fun isCastlingMove(movingPiece: Char, move: ChessPosition.Move): Boolean {
        return (movingPiece == 'K' || movingPiece == 'k') && abs((move.to and 7) - (move.from and 7)) == 2
    }

    private fun highlightMatchesMove(
        move: ChessPosition.Move,
        movingPiece: Char,
        hlSet: Set<Int>
    ): Boolean {
        if (hlSet.size != 2) return false
        if (move.from in hlSet && move.to in hlSet) return true
        return when (movingPiece) {
            'K' -> (move.from == 4 && move.to == 6 && hlSet == setOf(4, 7)) ||
                (move.from == 4 && move.to == 2 && hlSet == setOf(4, 0))
            'k' -> (move.from == 60 && move.to == 62 && hlSet == setOf(60, 63)) ||
                (move.from == 60 && move.to == 58 && hlSet == setOf(60, 56))
            else -> false
        }
    }

    private fun inferLichessEmptyCastlingMoverIsWhite(obs: ChessPosition, hlSet: Set<Int>): Boolean? {
        if (hlSet.size != 2) return null
        return when {
            hlSet == setOf(4, 7) && obs.pieceAt(6) == 'K' && obs.pieceAt(5) == 'R' -> true
            hlSet == setOf(4, 0) && obs.pieceAt(2) == 'K' && obs.pieceAt(3) == 'R' -> true
            hlSet == setOf(60, 63) && obs.pieceAt(62) == 'k' && obs.pieceAt(61) == 'r' -> false
            hlSet == setOf(60, 56) && obs.pieceAt(58) == 'k' && obs.pieceAt(59) == 'r' -> false
            else -> null
        }
    }

    private fun inferLichessEmptyCastlingBitboardsMoverIsWhite(
        whiteMask: Long,
        blackMask: Long,
        hlSet: Set<Int>
    ): Boolean? {
        if (hlSet.size != 2) return null
        return when {
            hlSet == setOf(4, 7) && (whiteMask and ((1L shl 5) or (1L shl 6))) == ((1L shl 5) or (1L shl 6)) -> true
            hlSet == setOf(4, 0) && (whiteMask and ((1L shl 2) or (1L shl 3))) == ((1L shl 2) or (1L shl 3)) -> true
            hlSet == setOf(60, 63) && (blackMask and ((1L shl 61) or (1L shl 62))) == ((1L shl 61) or (1L shl 62)) -> false
            hlSet == setOf(60, 56) && (blackMask and ((1L shl 58) or (1L shl 59))) == ((1L shl 58) or (1L shl 59)) -> false
            else -> null
        }
    }

    private fun formatCastlingMask(mask: Int): String {
        if (mask == 0) return "-"
        return buildString(4) {
            if ((mask and ChessPosition.CASTLE_WK) != 0) append('K')
            if ((mask and ChessPosition.CASTLE_WQ) != 0) append('Q')
            if ((mask and ChessPosition.CASTLE_BK) != 0) append('k')
            if ((mask and ChessPosition.CASTLE_BQ) != 0) append('q')
            if (isEmpty()) append('-')
        }
    }

    private fun rebuildWithCastlingMask(pos: ChessPosition, castlingMask: Int): ChessPosition {
        val turnChar = if (pos.whiteToMove) "w" else "b"
        val castleStr = formatCastlingMask(castlingMask)
        val ep = if (pos.epSquare in 0..63) ChessPosition.squareName(pos.epSquare) else "-"
        return ChessPosition.fromFen(
            "${pos.boardFen()} $turnChar $castleStr $ep ${pos.halfmoveClock} ${pos.fullmoveNumber}"
        ) ?: pos
    }

    private fun isFingerHoldingOrOccluding(
        cur: ChessPosition,
        obs: ChessPosition,
        obsWhiteMask: Long,
        obsBlackMask: Long
    ): Boolean {
        val hasBitboards = (obsWhiteMask or obsBlackMask) != 0L
        val obsW = if (hasBitboards) obsWhiteMask else obs.whiteBitboard
        val obsB = if (hasBitboards) obsBlackMask else obs.blackBitboard
        val curW = cur.whiteBitboard
        val curB = cur.blackBitboard

        val missingW = curW and obsW.inv()
        val missingB = curB and obsB.inv()
        val addedW = obsW and curW.inv()
        val addedB = obsB and curB.inv()

        // 1. Piece lifted into the air or covered by finger (either army — works on opponent's turn too!)
        if (addedW == 0L && addedB == 0L) {
            val mw = java.lang.Long.bitCount(missingW)
            val mb = java.lang.Long.bitCount(missingB)
            if ((mw in 1..2 && mb == 0) || (mb in 1..2 && mw == 0) || (mw == 1 && mb == 1)) {
                return true
            }
        }

        // Also check board[] directly in case bitboards were unavailable
        var missingWhiteBoard = 0
        var missingBlackBoard = 0
        var otherBoardDiffs = 0
        for (sq in 0 until 64) {
            val c = cur.pieceAt(sq)
            val o = obs.pieceAt(sq)
            if (c == o) continue
            if (c != '.' && o == '.') {
                if (c.isUpperCase()) missingWhiteBoard++ else missingBlackBoard++
            } else {
                otherBoardDiffs++
            }
        }
        if (otherBoardDiffs == 0 &&
            ((missingWhiteBoard in 1..2 && missingBlackBoard == 0) ||
                (missingBlackBoard in 1..2 && missingWhiteBoard == 0) ||
                (missingWhiteBoard == 1 && missingBlackBoard == 1))
        ) {
            return true
        }
        return false
    }

    /**
     * Detects when a chess app (like Chess.com Mobile or Lichess Mobile) visually renders
     * the waiting player's queued 1-ply Premove on screen before the active side has moved.
     */
    private fun isQueuedPremovePreview(
        cur: ChessPosition,
        obs: ChessPosition,
        targetSig: LongArray,
        obsWhiteMask: Long,
        obsBlackMask: Long
    ): Boolean {
        val waitingSideWhite = !cur.whiteToMove
        val waitingStart = cur.withInferredHomeCastlingRights().withTurn(waitingSideWhite)
        for (m in waitingStart.legalMoves()) {
            val after = waitingStart.applyMove(m)
            if (placementTuple(after).contentEquals(targetSig)) {
                return true
            }
        }

        // Chess.com & Lichess also allow premoving a pawn diagonally forward onto a currently empty square
        // (anticipating an opponent capture/arrival) or recapturing onto a square even while waiting.
        val dir = if (waitingSideWhite) 1 else -1
        val pawnChar = if (waitingSideWhite) 'P' else 'p'
        for (sq in 0 until 64) {
            if (cur.pieceAt(sq) != pawnChar) continue
            val r = sq shr 3
            val f = sq and 7
            val nr = r + dir
            if (nr !in 0..7) continue
            for (df in intArrayOf(-1, 1)) {
                val nf = f + df
                if (nf !in 0..7) continue
                val dst = nr * 8 + nf
                if (cur.pieceAt(dst) != '.') continue
                val promo = if (nr == 0 || nr == 7) 'q' else '\u0000'
                val after = waitingStart.applyMoveUnchecked(ChessPosition.Move(sq, dst, promo))
                if (placementTuple(after).contentEquals(targetSig)) {
                    return true
                }
            }
        }

        if ((obsWhiteMask or obsBlackMask) != 0L && isQueuedPremoveBitboards(cur, obsWhiteMask, obsBlackMask)) {
            // Confirm board diff is at most 2 squares (from + to)
            if (boardDiff(cur, obs) <= 2) return true
        }
        return false
    }

    private fun isQueuedPremoveBitboards(cur: ChessPosition, whiteMask: Long, blackMask: Long): Boolean {
        val waitingSideWhite = !cur.whiteToMove
        val waitingStart = cur.withInferredHomeCastlingRights().withTurn(waitingSideWhite)
        for (m in waitingStart.legalMoves()) {
            val after = waitingStart.applyMove(m)
            if (after.whiteBitboard == whiteMask && after.blackBitboard == blackMask) {
                return true
            }
        }
        val dir = if (waitingSideWhite) 1 else -1
        val pawnChar = if (waitingSideWhite) 'P' else 'p'
        for (sq in 0 until 64) {
            if (cur.pieceAt(sq) != pawnChar) continue
            val r = sq shr 3
            val f = sq and 7
            val nr = r + dir
            if (nr !in 0..7) continue
            for (df in intArrayOf(-1, 1)) {
                val nf = f + df
                if (nf !in 0..7) continue
                val dst = nr * 8 + nf
                if (cur.pieceAt(dst) != '.') continue
                val after = waitingStart.applyMoveUnchecked(ChessPosition.Move(sq, dst))
                if (after.whiteBitboard == whiteMask && after.blackBitboard == blackMask) {
                    return true
                }
            }
        }
        return false
    }

    private fun boardDiff(a: ChessPosition, b: ChessPosition): Int {
        var d = 0
        for (sq in 0 until 64) {
            if (a.board[sq] != b.board[sq]) d++
        }
        return d
    }

    private fun placementTuple(p: ChessPosition): LongArray = longArrayOf(
        p.pawnsBitboard,
        p.knightsBitboard,
        p.bishopsBitboard,
        p.rooksBitboard,
        p.queensBitboard,
        p.kingsBitboard,
        p.whiteBitboard,
        p.blackBitboard
    )
}
