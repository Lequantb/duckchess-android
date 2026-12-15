package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.engine.FallbackTacticalEngine
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import com.duckchess.live.vision.GeometricArrowMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class VisionPipelineTest {
    private fun renderPhoneScreenshot(
        pos: ChessPosition,
        orientation: String = "white",
        screenW: Int = 540,
        screenH: Int = 1200,
        boardLeft: Int = 0,
        boardTop: Int = 320,
        boardSize: Int = 540,
        highlightSquares: Set<Int> = emptySet(),
        premoveSquares: Set<Int> = emptySet(),
        drawGreenArrow: Pair<Int, Int>? = null
    ): IntArray {
        val pixels = IntArray(screenW * screenH) { 0xFF1A1917.toInt() }
        val cell = boardSize / 8f

        for (y in boardTop until min(screenH, boardTop + boardSize)) {
            val row = ((y - boardTop) / cell).toInt().coerceIn(0, 7)
            for (x in boardLeft until min(screenW, boardLeft + boardSize)) {
                val col = ((x - boardLeft) / cell).toInt().coerceIn(0, 7)
                val visIdx = row * 8 + col
                val sq = ChessPosition.visualIndexToSquare(visIdx, orientation)
                val isLight = ((row + col) and 1) == 0

                var bg = if (isLight) 0xFFEEEED2.toInt() else 0xFF769656.toInt()
                if (sq in highlightSquares) {
                    bg = if (isLight) 0xFFF6F669.toInt() else 0xFFBACA2B.toInt()
                }
                if (sq in premoveSquares) {
                    bg = 0xFFE85A5A.toInt() // coral-red premove
                }

                val lx = (x - boardLeft - col * cell) / cell
                val ly = (y - boardTop - row * cell) / cell
                val piece = pos.pieceAt(sq)
                var pxColor = bg
                if (piece != '.') {
                    val dist = pieceSdf(piece.lowercaseChar(), lx, ly)
                    if (dist < 0f) {
                        val isW = piece.isUpperCase()
                        pxColor = if (dist > -0.05f) {
                            0xFF181818.toInt() // dark cartoon outline
                        } else {
                            if (isW) 0xFFF7E7B4.toInt() else 0xFF28664B.toInt() // cream vs emerald Marvel-like theme!
                        }
                    }
                }
                pixels[y * screenW + x] = pxColor
            }
        }

        if (drawGreenArrow != null) {
            val fVis = ChessPosition.squareToVisualIndex(drawGreenArrow.first, orientation)
            val tVis = ChessPosition.squareToVisualIndex(drawGreenArrow.second, orientation)
            val x1 = boardLeft + ((fVis % 8) + 0.5f) * cell
            val y1 = boardTop + ((fVis / 8) + 0.5f) * cell
            val x2 = boardLeft + ((tVis % 8) + 0.5f) * cell
            val y2 = boardTop + ((tVis / 8) + 0.5f) * cell
            val dx = x2 - x1; val dy = y2 - y1
            val len2 = dx * dx + dy * dy
            for (y in boardTop until boardTop + boardSize) {
                for (x in boardLeft until boardLeft + boardSize) {
                    val t = (((x - x1) * dx + (y - y1) * dy) / len2).coerceIn(0f, 1f)
                    val d = hypot((x - (x1 + t * dx)).toDouble(), (y - (y1 + t * dy)).toDouble())
                    if (d <= cell * 0.12f) {
                        pixels[y * screenW + x] = 0xFF5BCF6A.toInt()
                    }
                }
            }
        }
        return pixels
    }

    private fun pieceSdf(kind: Char, x: Float, y: Float): Float {
        val dx = abs(x - 0.5f)
        return when (kind) {
            'p' -> min(hypot((x - 0.5f).toDouble(), (y - 0.30f).toDouble()).toFloat() - 0.11f, max(y - 0.84f, max(0.38f - y, dx - 0.22f)))
            'r' -> max(abs(y - 0.52f) - 0.28f, dx - 0.20f)
            'n' -> hypot(((x - 0.48f) * 1.1f).toDouble(), ((y - 0.50f) * 0.9f).toDouble()).toFloat() - 0.22f
            'b' -> hypot(((x - 0.5f) * 1.2f).toDouble(), ((y - 0.50f) * 0.85f).toDouble()).toFloat() - 0.20f
            'q' -> max(abs(y - 0.50f) - 0.30f, dx - 0.25f)
            else -> max(abs(y - 0.50f) - 0.32f, dx - 0.22f)
        }
    }

    @Test
    fun boardDetectorLocatesFullWidthMobileBoardAndDuckVisionAutoLearnsTheme() {
        val start = ChessPosition.start()
        val afterE4E5 = start.applyUci("e2e4")!!.applyUci("e7e5")!!
        val e7 = ChessPosition.parseSquare("e7")
        val e5 = ChessPosition.parseSquare("e5")

        val pixels = renderPhoneScreenshot(
            pos = afterE4E5,
            orientation = "black",
            screenW = 540,
            screenH = 1200,
            boardLeft = 0,
            boardTop = 300,
            boardSize = 540,
            highlightSquares = setOf(e7, e5)
        )

        val region = BoardDetector.locateBoard(pixels, 540, 1200)
        assertNotNull("BoardDetector should find full-width mobile board", region)
        assertTrue("Left should be near 0, got ${region!!.left}", region.left <= 6)
        assertTrue("Top should be near 300, got ${region.top}", abs(region.top - 300) <= 8)
        assertTrue("Size should be near 540, got ${region.size}", abs(region.size - 540) <= 10)

        val vision = DuckVisionEngine(null)
        val canonical = vision.cropAndCanonicalize(pixels, 540, 1200, region.left, region.top, region.size)
        val opening = vision.inferOpeningPosition(canonical, maxPlies = 4)
        assertNotNull("Should infer 2-ply opening on custom cream/emerald theme", opening)
        assertEquals("black", opening!!.orientation)
        assertEquals(afterE4E5.boardFen(), opening.boardFen)

        // Calibrate and test recognition even WITH coral-red premove squares AND green overlay arrow!
        assertTrue(vision.calibrate(canonical, opening.boardFen, opening.orientation))
        val afterNf3 = afterE4E5.applyUci("g1f3")!!
        val g1 = ChessPosition.parseSquare("g1")
        val f3 = ChessPosition.parseSquare("f3")
        val a7 = ChessPosition.parseSquare("a7")
        val a6 = ChessPosition.parseSquare("a6")

        val frame2 = renderPhoneScreenshot(
            pos = afterNf3,
            orientation = "black",
            boardTop = 300,
            highlightSquares = setOf(g1, f3),
            premoveSquares = setOf(a7, a6),
            drawGreenArrow = ChessPosition.parseSquare("b8") to ChessPosition.parseSquare("c6")
        )
        val mask = GeometricArrowMask.buildMask(
            DuckVisionEngine.BOARD_SIZE,
            "black",
            listOf(MoveSuggestion("b8c6", "Nc6", MoveCategory.BEST)),
            showArrows = true
        )
        val can2 = vision.cropAndCanonicalize(frame2, 540, 1200, region.left, region.top, region.size)
        val rec2 = vision.recognize(can2, mask)

        // Highlighted pair must ignore coral-red premove a7/a6 and pick g1/f3!
        assertEquals(setOf(g1, f3), rec2.highlightedPair?.let { setOf(it.first, it.second) })
    }

    @Test
    fun gameStateTrackerGuardsMidDragFingerHold() {
        val tracker = GameStateTracker()
        // White lifts e2 pawn (1 white square empty, 0 squares gained)
        val liftedFen = "rnbqkbnr/pppppppp/8/8/8/8/PPPP1PPP/RNBQKBNR"
        val res = tracker.reconcilePiecePlacement(liftedFen)
        assertEquals(GameStateTracker.Outcome.HOLDING_PIECE, res.outcome)
        assertEquals(ChessPosition.STARTING_BOARD_FEN, tracker.position.boardFen())
    }

    @Test
    fun realBlueStacksCheckmateScreenshotLocatesExactBoardAndInfersQueensGambit() {
        val stream = javaClass.classLoader!!.getResourceAsStream("bluestacks_checkmate_qg.rgb.gz")
        assertNotNull("Test resource bluestacks_checkmate_qg.rgb.gz must exist", stream)

        val w: Int
        val h: Int
        val rgb: IntArray
        DataInputStream(BufferedInputStream(GZIPInputStream(stream))).use { dis ->
            w = dis.readInt()
            h = dis.readInt()
            val bytes = ByteArray(w * h * 3)
            dis.readFully(bytes)
            rgb = IntArray(w * h)
            var bi = 0
            for (i in 0 until w * h) {
                val r = bytes[bi++].toInt() and 0xFF
                val g = bytes[bi++].toInt() and 0xFF
                val b = bytes[bi++].toInt() and 0xFF
                rgb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val region = BoardDetector.locateBoard(rgb, w, h)
        assertNotNull("BoardDetector must locate CHECKMATE! board on bright UI", region)
        assertTrue("Expected left near 64, got ${region!!.left}", region.left in 58..70)
        assertTrue("Expected top near 329 (must NOT shift 1 rank up to 271), got ${region.top}", region.top in 323..335)
        assertTrue("Expected size near 461, got ${region.size}", region.size in 455..467)

        val vision = DuckVisionEngine(null)
        val canonical = vision.cropAndCanonicalize(rgb, w, h, region.left, region.top, region.size)
        val opening = vision.inferOpeningPosition(canonical, maxPlies = 5)
        assertNotNull("Must infer 3-ply Queen's Gambit position & Black orientation", opening)
        assertEquals("black", opening!!.orientation)
        assertEquals(listOf("d2d4", "d7d5", "c2c4"), opening.movesUci)
        assertEquals("rnbqkbnr/ppp1pppp/8/3p4/2PP4/8/PP2PPPP/RNBQKBNR", opening.boardFen)

        assertTrue("Calibration from opening must succeed", vision.calibrate(canonical, opening.boardFen, opening.orientation))
        val rec = vision.recognize(canonical)
        assertEquals(opening.boardFen, rec.boardFen)

        val pos = ChessPosition.fromFen(opening.fen)!!
        val analysis = FallbackTacticalEngine().analyze(pos, movetimeMs = 250, multipv = 2)
        assertNotNull("Engine must suggest a legal Black response to Queen's Gambit", analysis.bestMove)
        assertTrue(analysis.suggestions.isNotEmpty())
    }

    private fun loadGzipRgbResource(resourceName: String): Triple<Int, Int, IntArray> {
        val stream = javaClass.classLoader!!.getResourceAsStream(resourceName)
        assertNotNull("Test resource $resourceName must exist", stream)
        DataInputStream(BufferedInputStream(GZIPInputStream(stream))).use { dis ->
            val w = dis.readInt()
            val h = dis.readInt()
            val bytes = ByteArray(w * h * 3)
            dis.readFully(bytes)
            val rgb = IntArray(w * h)
            var bi = 0
            for (i in 0 until w * h) {
                val r = bytes[bi++].toInt() and 0xFF
                val g = bytes[bi++].toInt() and 0xFF
                val b = bytes[bi++].toInt() and 0xFF
                rgb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            return Triple(w, h, rgb)
        }
    }

    @Test
    fun opponentMoveB5B4YellowHighlightRecognizesAll64SquaresAndAdvancesImmediately() {
        // 1. Calibrate theme bank from Game 1 (Black orientation Queen's Gambit)
        val (w0, h0, rgb0) = loadGzipRgbResource("bluestacks_checkmate_qg.rgb.gz")
        val reg0 = BoardDetector.locateBoard(rgb0, w0, h0)!!
        val vision = DuckVisionEngine(null)
        val can0 = vision.cropAndCanonicalize(rgb0, w0, h0, reg0.left, reg0.top, reg0.size)
        val open0 = vision.inferOpeningPosition(can0, maxPlies = 5)!!
        assertTrue(vision.calibrate(can0, open0.boardFen, open0.orientation))

        // 2. Load user's actual stuck-waiting screenshot (White orientation after Black played ...b5-b4)
        val (w2, h2, rgb2) = loadGzipRgbResource("bluestacks_checkmate_b4.rgb.gz")
        val reg2 = BoardDetector.locateBoard(rgb2, w2, h2)
        assertNotNull("BoardDetector must locate board in b4 screenshot", reg2)
        val can2 = vision.cropAndCanonicalize(rgb2, w2, h2, reg2!!.left, reg2.top, reg2.size)

        // Mid-game theme selection must auto-detect White orientation (not stay stuck on Game 1 Black)
        assertTrue(vision.selectBestTheme(can2, arrowMask = null, keepOrientation = false))
        assertEquals("white", vision.orientation)

        val rec2 = vision.recognize(can2)
        assertEquals(
            "Must recognize all 64/64 squares including yellow-highlighted b5/b4 without error",
            "rnb1kb1r/2q1pppp/p1p2n2/4N3/1pPP4/2N1P3/P2B1PPP/R2QKB1R",
            rec2.boardFen
        )

        // 3. Verify GameStateTracker advances Black's ...b5-b4 move immediately!
        val beforeB4 = ChessPosition.fromFen("rnb1kb1r/2q1pppp/p1p2n2/1p2N3/2PP4/2N1P3/P2B1PPP/R2QKB1R b KQkq - 0 8")!!
        val tracker = GameStateTracker()
        tracker.reset(beforeB4)
        val reconciled = tracker.reconcilePiecePlacement(
            observedBoardFen = rec2.boardFen,
            highlightedSquares = rec2.highlightedPair,
            observedWhiteMask = rec2.whiteBitboard,
            observedBlackMask = rec2.blackBitboard,
            allowFuzzyOrMultiPlyCommit = false // even on first frame, exact 1-ply MUST advance!
        )
        assertEquals(GameStateTracker.Outcome.ADVANCED, reconciled.outcome)
        assertEquals("b5b4", reconciled.lastMoveUci)
        assertTrue("It must now be White's turn!", tracker.position.whiteToMove)
    }

    @Test
    fun gameStateTrackerNeverTriggersPrematureBlackCaptureWhenOriginStillOccupied() {
        // After 1. d4 d5 2. c4 (Black to move — Black has NOT moved yet; pawn is still on d5!)
        val qgPos = ChessPosition.fromFen("rnbqkbnr/ppp1pppp/8/3p4/2PP4/8/PP2PPPP/RNBQKBNR b KQkq - 0 2")!!
        val tracker = GameStateTracker()
        tracker.reset(qgPos)

        // Simulate noisy frame where White's pawn on c4 was misread as 'p' while d5 STILL has Black's 'p'
        val noisyBoardFen = "rnbqkbnr/ppp1pppp/8/3p4/2pP4/8/PP2PPPP/RNBQKBNR"
        val noisyPos = ChessPosition.fromFen("$noisyBoardFen b - - 0 2")!!
        val res1 = tracker.reconcilePiecePlacement(
            observedBoardFen = noisyBoardFen,
            observedWhiteMask = noisyPos.whiteBitboard,
            observedBlackMask = noisyPos.blackBitboard,
            maxSquareMismatches = 2,
            allowFuzzyOrMultiPlyCommit = true
        )
        assertEquals("Must NOT prematurely fire dxc4 while d5 is still occupied!", GameStateTracker.Outcome.REJECTED, res1.outcome)

        val res2 = tracker.reconcileOccupancyAndColors(
            whiteMask = noisyPos.whiteBitboard,
            blackMask = noisyPos.blackBitboard,
            maxMismatches = 1,
            allowFuzzyOrMultiPlyCommit = true
        )
        assertEquals("Bitboard fallback must ALSO reject premature dxc4 while d5 is occupied!", GameStateTracker.Outcome.REJECTED, res2.outcome)
        assertEquals(qgPos.toFen(), tracker.position.toFen())
    }

    @Test
    fun playerMoveNe5UnderThreeActiveOverlayArrowsAndBadgesIsRecognizedCleanly() {
        // 1. Calibrate theme from Game 1
        val (w0, h0, rgb0) = loadGzipRgbResource("bluestacks_checkmate_qg.rgb.gz")
        val reg0 = BoardDetector.locateBoard(rgb0, w0, h0)!!
        val vision = DuckVisionEngine(null)
        val can0 = vision.cropAndCanonicalize(rgb0, w0, h0, reg0.left, reg0.top, reg0.size)
        val open0 = vision.inferOpeningPosition(can0, maxPlies = 5)!!
        assertTrue(vision.calibrate(can0, open0.boardFen, open0.orientation))

        // 2. Load user's actual Screenshot 1 where White ALREADY moved Nf3->e5 underneath 3 green/lime arrows!
        val (w1, h1, rgb1) = loadGzipRgbResource("bluestacks_checkmate_ne5_arrows.rgb.gz")
        val reg1 = BoardDetector.locateBoard(rgb1, w1, h1)
        assertNotNull("BoardDetector must locate board even with 3 overlay arrows drawn", reg1)
        val can1 = vision.cropAndCanonicalize(rgb1, w1, h1, reg1!!.left, reg1.top, reg1.size)

        val activeArrows = listOf(
            MoveSuggestion("f3e5", "Ne5", MoveCategory.BEST),
            MoveSuggestion("f3g5", "Ng5", MoveCategory.GOOD),
            MoveSuggestion("f3g1", "Ng1", MoveCategory.GOOD)
        )
        val mask = GeometricArrowMask.buildMask(DuckVisionEngine.BOARD_SIZE, "white", activeArrows, showArrows = true)
        vision.orientation = "white"
        val rec1 = vision.recognize(can1, mask)

        val beforeNe5 = ChessPosition.fromFen("rnbqkb1r/4pppp/p1p2n2/1p6/2pP4/2N1PN2/PP3PPP/R1BQKB1R w KQkq - 0 6")!!
        val tracker = GameStateTracker()
        tracker.reset(beforeNe5)
        var res = tracker.reconcilePiecePlacement(
            observedBoardFen = rec1.boardFen,
            highlightedSquares = rec1.highlightedPair,
            observedWhiteMask = rec1.whiteBitboard,
            observedBlackMask = rec1.blackBitboard,
            allowFuzzyOrMultiPlyCommit = true
        )
        if (res.outcome == GameStateTracker.Outcome.REJECTED && rec1.occupiedBitboard != 0L) {
            res = tracker.reconcileOccupancyAndColors(
                whiteMask = rec1.whiteBitboard,
                blackMask = rec1.blackBitboard,
                highlightedSquares = rec1.highlightedPair,
                allowFuzzyOrMultiPlyCommit = true
            )
        }
        assertEquals("Must advance White's Ne5 even under 3 active overlay arrows", GameStateTracker.Outcome.ADVANCED, res.outcome)
        assertEquals("f3e5", res.lastMoveUci)
    }

    @Test
    fun opponentQueensideCastlingOOOAdvancesImmediatelyEvenAfterMidGameResync() {
        // 1. Calibrate theme from Game 1
        val (w0, h0, rgb0) = loadGzipRgbResource("bluestacks_checkmate_qg.rgb.gz")
        val reg0 = BoardDetector.locateBoard(rgb0, w0, h0)!!
        val vision = DuckVisionEngine(null)
        val can0 = vision.cropAndCanonicalize(rgb0, w0, h0, reg0.left, reg0.top, reg0.size)
        val open0 = vision.inferOpeningPosition(can0, maxPlies = 5)!!
        assertTrue(vision.calibrate(can0, open0.boardFen, open0.orientation))

        // 2. Simulate mid-game resync right before 9... O-O-O (must preserve home castling rights!)
        val tracker = GameStateTracker()
        assertTrue(
            tracker.resyncPiecePlacement(
                boardFen = "r3kb1r/pppbqp1p/n3pp2/8/1PPP4/P3B3/5PPP/R2QKBNR",
                whiteToMove = false,
                lastMove = "b2b4"
            )
        )

        // 3. Load user's actual O-O-O screenshot
        val (wc, hc, rgbc) = loadGzipRgbResource("bluestacks_checkmate_castle_ooo.rgb.gz")
        val regc = BoardDetector.locateBoard(rgbc, wc, hc)
        assertNotNull("BoardDetector must locate board on O-O-O screenshot", regc)
        val canc = vision.cropAndCanonicalize(rgbc, wc, hc, regc!!.left, regc.top, regc.size)
        vision.selectBestTheme(canc, arrowMask = null, keepOrientation = false)
        assertEquals("white", vision.orientation)

        val recc = vision.recognize(canc)
        assertEquals(
            "Must recognize all 64/64 squares including Black King on yellow c8 and Rook on d8",
            "2kr1b1r/pppbqp1p/n3pp2/8/1PPP4/P3B3/5PPP/R2QKBNR",
            recc.boardFen
        )

        val res = tracker.reconcilePiecePlacement(
            observedBoardFen = recc.boardFen,
            highlightedSquares = recc.highlightedPair,
            observedWhiteMask = recc.whiteBitboard,
            observedBlackMask = recc.blackBitboard,
            allowFuzzyOrMultiPlyCommit = false
        )
        assertEquals("Must advance Black's O-O-O immediately on first frame!", GameStateTracker.Outcome.ADVANCED, res.outcome)
        assertEquals("e8c8", res.lastMoveUci)
        assertEquals("O-O-O", res.lastMoveSan)
        assertTrue("It must now be White's turn!", tracker.position.whiteToMove)
    }

    @Test
    fun suggestedArrowD2D4OverSmallWhitePawnRemainsUnchangedAndNeverTriggersFalseHold() {
        // 1. Calibrate theme
        val (w0, h0, rgb0) = loadGzipRgbResource("bluestacks_checkmate_qg.rgb.gz")
        val reg0 = BoardDetector.locateBoard(rgb0, w0, h0)!!
        val vision = DuckVisionEngine(null)
        val can0 = vision.cropAndCanonicalize(rgb0, w0, h0, reg0.left, reg0.top, reg0.size)
        val open0 = vision.inferOpeningPosition(can0, maxPlies = 5)!!
        assertTrue(vision.calibrate(can0, open0.boardFen, open0.orientation))

        // 2. Load user's actual French Defense screenshot (1.e4 e6 2.Nc3 d5) and paint lime arrow d2->d4 on top!
        val (wd, hd, rgbd) = loadGzipRgbResource("bluestacks_checkmate_french_d4.rgb.gz")
        val regd = BoardDetector.locateBoard(rgbd, wd, hd)!!
        val cell = regd.size / 8f
        val d2Vis = ChessPosition.squareToVisualIndex(ChessPosition.parseSquare("d2"), "white")
        val d4Vis = ChessPosition.squareToVisualIndex(ChessPosition.parseSquare("d4"), "white")
        val x1 = regd.left + ((d2Vis % 8) + 0.5f) * cell
        val y1 = regd.top + ((d2Vis / 8) + 0.5f) * cell
        val x2 = regd.left + ((d4Vis % 8) + 0.5f) * cell
        val y2 = regd.top + ((d4Vis / 8) + 0.5f) * cell
        val dx = x2 - x1; val dy = y2 - y1; val len2 = dx * dx + dy * dy
        for (y in regd.top until regd.top + regd.size) {
            for (x in regd.left until regd.left + regd.size) {
                val t = (((x - x1) * dx + (y - y1) * dy) / len2).coerceIn(0f, 1f)
                val dist = hypot((x - (x1 + t * dx)).toDouble(), (y - (y1 + t * dy)).toDouble())
                if (dist <= cell * 0.06f) {
                    rgbd[y * wd + x] = 0xFFD9FF48.toInt()
                }
            }
        }

        val cand = vision.cropAndCanonicalize(rgbd, wd, hd, regd.left, regd.top, regd.size)
        vision.orientation = "white"
        val mask = GeometricArrowMask.buildMask(
            DuckVisionEngine.BOARD_SIZE,
            "white",
            listOf(MoveSuggestion("d2d4", "d4", MoveCategory.BEST)),
            showArrows = true
        )
        val recd = vision.recognize(cand, mask)
        val frenchPos = ChessPosition.fromFen("rnbqkbnr/ppp2ppp/4p3/3p4/4P3/2N5/PPPP1PPP/R1BQKBNR w KQkq - 0 3")!!
        val tracker = GameStateTracker()
        tracker.reset(frenchPos)
        val res = tracker.reconcilePiecePlacement(
            observedBoardFen = recd.boardFen,
            highlightedSquares = recd.highlightedPair,
            observedWhiteMask = recd.whiteBitboard,
            observedBlackMask = recd.blackBitboard
        )
        assertEquals("Drawn d2->d4 arrow must read as UNCHANGED (never HOLDING_PIECE!)", GameStateTracker.Outcome.UNCHANGED, res.outcome)
    }

    @Test
    fun twoPlyMoveC2C3AndRf8e8AdvancesImmediatelyOnFirstSettledFrameWithoutWaiting() {
        // 1. Calibrate theme
        val (w0, h0, rgb0) = loadGzipRgbResource("bluestacks_checkmate_qg.rgb.gz")
        val reg0 = BoardDetector.locateBoard(rgb0, w0, h0)!!
        val vision = DuckVisionEngine(null)
        val can0 = vision.cropAndCanonicalize(rgb0, w0, h0, reg0.left, reg0.top, reg0.size)
        val open0 = vision.inferOpeningPosition(can0, maxPlies = 5)!!
        assertTrue(vision.calibrate(can0, open0.boardFen, open0.orientation))

        // 2. Load user's actual 1-minute freeze screenshot (after 13. c2-c3 Rf8-e8)
        val (wr, hr, rgbr) = loadGzipRgbResource("bluestacks_checkmate_re8.rgb.gz")
        val regr = BoardDetector.locateBoard(rgbr, wr, hr)
        assertNotNull("BoardDetector must auto-locate board on Rf8-e8 screenshot", regr)
        val canr = vision.cropAndCanonicalize(rgbr, wr, hr, regr!!.left, regr.top, regr.size)

        assertTrue(vision.selectBestTheme(canr, arrowMask = null, keepOrientation = false))
        assertEquals("Must auto-detect White orientation without manual flip button", "white", vision.orientation)

        val recr = vision.recognize(canr)
        assertEquals(
            "Must recognize all 64/64 squares after 13. c2-c3 Rf8-e8",
            "rnb1r1k1/5ppp/2p2n2/p7/1b3p2/BPP2N2/P2PB1PP/RN3RK1",
            recr.boardFen
        )

        // 3. Tracker starts at position where +1.0 · c3 was suggested (before 13. c2-c3 Rf8-e8)
        val beforeC3 = ChessPosition.fromFen("rnb2rk1/5ppp/2p2n2/p7/1b3p2/BP3N2/P1PPB1PP/RN3RK1 w - - 0 13")!!
        val tracker = GameStateTracker()
        tracker.reset(beforeC3)
        val res = tracker.reconcilePiecePlacement(
            observedBoardFen = recr.boardFen,
            highlightedSquares = recr.highlightedPair,
            observedWhiteMask = recr.whiteBitboard,
            observedBlackMask = recr.blackBitboard,
            maxPlies = 2,
            allowFuzzyOrMultiPlyCommit = false // Must commit immediately on 1st settled frame!
        )
        assertEquals("Exact 2-ply [c2c3, f8e8] must advance immediately without waiting for another frame!", GameStateTracker.Outcome.ADVANCED, res.outcome)
        assertEquals(2, res.plyCount)
        assertEquals("f8e8", res.lastMoveUci)
        assertTrue("It must now be White's turn!", tracker.position.whiteToMove)

        val reply = FallbackTacticalEngine().analyze(tracker.position, movetimeMs = 350, multipv = 2)
        assertNotNull("Engine must immediately return a strong tactical response!", reply.bestMove)
        assertTrue(
            "Expected tactical response addressing hanging Bb4 / undefended Be2 (c3b4 or e2c4), got ${reply.bestMove}",
            reply.bestMove in setOf("c3b4", "e2c4")
        )
    }

    @Test
    fun midGameAnyPositionSyncOnRealCxb4ScreenshotWorksWithoutMove1CalibrationAndUnsticksManualSync() {
        // Brand-new DuckVisionEngine(null) — ZERO Move-1 calibration!
        val vision = DuckVisionEngine(null)
        val (w, h, rgb) = loadGzipRgbResource("bluestacks_checkmate_cxb4_sync.rgb.gz")
        val reg = BoardDetector.locateBoard(rgb, w, h)
        assertNotNull("BoardDetector must locate board on cxb4 screenshot", reg)
        assertTrue("Expected left near 35, got ${reg!!.left}", reg.left in 30..40)
        assertTrue("Expected top near 188, got ${reg.top}", reg.top in 183..194)
        assertTrue("Expected size near 378, got ${reg.size}", reg.size in 372..384)

        val canonical = vision.cropAndCanonicalize(rgb, w, h, reg.left, reg.top, reg.size)
        // Must auto-select built-in theme and auto-detect White orientation mid-game without Move-1 learning!
        assertTrue(
            "Built-in theme bank must match CHECKMATE! mid-game board without Move-1 calibration",
            vision.selectBestTheme(canonical, arrowMask = null, keepOrientation = false)
        )
        assertEquals("white", vision.orientation)

        val rec = vision.recognize(canonical)
        val expectedBoardFen = "r2qr1k1/1p1b1pbp/p2p1np1/n2Pp3/PpP1P3/2N1BN1P/2Q1BPP1/1R3RK1"
        assertEquals(
            "Must recognize all 64/64 squares at Move 16 without ever starting from Move 1",
            expectedBoardFen,
            rec.boardFen
        )
        // CHECKMATE! only highlighted c5 (yellow empty origin of ...c5xb4), NOT b4!
        assertEquals(null, rec.highlightedPair)
        assertEquals(ChessPosition.parseSquare("c5"), rec.singleHighlightSquare)

        // Scenario A: Tracker was stuck on "-1.7 · Chờ đối thủ" (same boardFen, wrong whiteToMove = false).
        // Manual ↻ sync must recover White's turn and produce suggestions!
        val tracker = GameStateTracker()
        assertTrue(tracker.resyncPiecePlacement(expectedBoardFen, whiteToMove = false))
        val unchanged = tracker.reconcilePiecePlacement(rec.boardFen)
        assertEquals(GameStateTracker.Outcome.UNCHANGED, unchanged.outcome)

        // Manual ↻ sync overrides stale "Chờ đối thủ" -> forces playerIsWhite = true!
        assertTrue(tracker.resyncPiecePlacement(rec.boardFen, whiteToMove = true))
        assertTrue("Manual ↻ sync must restore White's turn!", tracker.position.whiteToMove)
        val analysis = FallbackTacticalEngine().analyze(tracker.position, movetimeMs = 250, multipv = 2)
        assertNotNull("Engine must immediately return a legal White move after mid-game sync", analysis.bestMove)

        // Scenario B: Live 2-ply transition 15. b2-b4 c5xb4 from Move 15 must also advance cleanly to White's turn!
        val beforeB4 = ChessPosition.fromFen("r2qr1k1/1p1b1pbp/p2p1np1/n1pPp3/P1P1P3/2N1BN1P/1PQ1BPP1/1R3RK1 w - - 0 15")!!
        tracker.reset(beforeB4)
        val liveAdv = tracker.reconcilePiecePlacement(
            observedBoardFen = rec.boardFen,
            highlightedSquares = rec.highlightedPair,
            singleHighlightSquare = rec.singleHighlightSquare,
            observedWhiteMask = rec.whiteBitboard,
            observedBlackMask = rec.blackBitboard,
            maxPlies = 4,
            allowFuzzyOrMultiPlyCommit = false
        )
        assertEquals(GameStateTracker.Outcome.ADVANCED, liveAdv.outcome)
        assertEquals(2, liveAdv.plyCount)
        assertEquals("c5b4", liveAdv.lastMoveUci)
        assertTrue(tracker.position.whiteToMove)
    }

    @Test
    fun premoveOpponentTurnLiftVisualPreviewAndThreePlyBotChainNeverCorruptState() {
        // Position after 1. e4 (Black's turn: whiteToMove = false)
        val afterE4 = ChessPosition.start().applyUci("e2e4")!!
        val tracker = GameStateTracker()
        tracker.reset(afterE4, "e2e4")

        // 1. User (White) picks up White Knight g1 during Black's turn to prepare a premove!
        val liftedWhiteKnightBoard = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKB1R"
        val liftedPos = ChessPosition.fromFen("$liftedWhiteKnightBoard b KQkq - 0 1")!!
        val holdRes = tracker.reconcilePiecePlacement(
            observedBoardFen = liftedWhiteKnightBoard,
            observedWhiteMask = liftedPos.whiteBitboard,
            observedBlackMask = liftedPos.blackBitboard
        )
        assertEquals(
            "Lifting player's White piece during Black's turn MUST be HOLDING_PIECE, never REJECTED!",
            GameStateTracker.Outcome.HOLDING_PIECE,
            holdRes.outcome
        )
        assertEquals(afterE4.toFen(), tracker.position.toFen())

        // 2. User drops premove Nf3 visually on screen (Chess.com / Lichess mobile visual premove preview)
        // BEFORE Black has moved!
        val premovePreviewPos = afterE4.withTurn(true).applyUci("g1f3")!!
        val preRes = tracker.reconcilePiecePlacement(
            observedBoardFen = premovePreviewPos.boardFen(),
            observedWhiteMask = premovePreviewPos.whiteBitboard,
            observedBlackMask = premovePreviewPos.blackBitboard
        )
        assertEquals(
            "Visual 1-ply out-of-turn premove preview MUST return PREMOVE_QUEUED and preserve true game state!",
            GameStateTracker.Outcome.PREMOVE_QUEUED,
            preRes.outcome
        )
        assertEquals(afterE4.toFen(), tracker.position.toFen())

        // Also test diagonal pawn premove onto currently empty d5 (e4->d5 premove anticipating ...d5)!
        val pawnDiagPremoveFen = "rnbqkbnr/pppppppp/8/3P4/8/8/PPPP1PPP/RNBQKBNR"
        val pawnDiagPos = ChessPosition.fromFen("$pawnDiagPremoveFen b KQkq - 0 1")!!
        val diagPreRes = tracker.reconcilePiecePlacement(
            observedBoardFen = pawnDiagPremoveFen,
            observedWhiteMask = pawnDiagPos.whiteBitboard,
            observedBlackMask = pawnDiagPos.blackBitboard
        )
        assertEquals(GameStateTracker.Outcome.PREMOVE_QUEUED, diagPreRes.outcome)

        // 3. Now Bot plays 1...e5 (ply 1) + White's Nf3 premove fires instantaneously (ply 2) +
        // Bot replies 2...Nc6 in 60ms (ply 3) -> 3-ply jump landing back on White's turn!
        val after3Plies = afterE4.applyUci("e7e5")!!.applyUci("g1f3")!!.applyUci("b8c6")!!
        val b8 = ChessPosition.parseSquare("b8")
        val c6 = ChessPosition.parseSquare("c6")
        val threePlyRes = tracker.reconcilePiecePlacement(
            observedBoardFen = after3Plies.boardFen(),
            highlightedSquares = b8 to c6,
            observedWhiteMask = after3Plies.whiteBitboard,
            observedBlackMask = after3Plies.blackBitboard,
            maxPlies = 4,
            allowFuzzyOrMultiPlyCommit = false
        )
        assertEquals("3-ply Bot + Premove + Bot chain must advance immediately!", GameStateTracker.Outcome.ADVANCED, threePlyRes.outcome)
        assertEquals(3, threePlyRes.plyCount)
        assertEquals("b8c6", threePlyRes.lastMoveUci)
        assertTrue("After 3 plies from Black's turn, it must be White's turn!", tracker.position.whiteToMove)

        // 4. Pausing a dragged piece over an illegal square for 500ms (8 reads) must NEVER trigger auto-resync!
        val hoveredIllegalFen = "r1bqkbnr/pppp1ppp/2n5/4p3/3RP3/5N2/PPPP1PPP/1NBQKB1R" // Ra1 hovering over d4
        for (tick in 0 until 8) {
            assertTrue(
                "Mid-drag pause (< 1.25s) must NOT trigger destructive auto-resync!",
                !tracker.shouldAutoResync(hoveredIllegalFen, isPlausible = true, nowMs = 1000L + tick * 60L)
            )
        }
    }

    @Test
    fun correctTurnFromHighlightRepairsStaleOpponentTurnOnIdenticalBoard() {
        val boardFen = "rnb1kb1r/2q1pppp/p1p2n2/4N3/1pPP4/2N1P3/P2B1PPP/R2QKB1R"
        val tracker = GameStateTracker()
        // Simulate previous recovery that got all 64 pieces right but wrong side-to-move (false instead of true)
        assertTrue(tracker.resyncPiecePlacement(boardFen, whiteToMove = false))
        val b5 = ChessPosition.parseSquare("b5")
        val b4 = ChessPosition.parseSquare("b4")

        // Highlight on b5 (empty) -> b4 (Black pawn 'p') proves Black just moved, so White is to move!
        assertTrue(tracker.correctTurnFromHighlight(b5 to b4))
        assertTrue(tracker.position.whiteToMove)
        assertEquals("b5b4", tracker.lastMoveUci)
    }

    @Test
    fun allOpeningBookLinesContain100PercentLegalMoves() {
        for ((key, lines) in OpeningBook.allWhiteLines()) {
            for ((lineIdx, line) in lines.withIndex()) {
                var pos = ChessPosition.start()
                for ((plyIdx, uci) in line.withIndex()) {
                    val mv = pos.parseUciMove(uci)
                    assertNotNull("Illegal White book move in '$key' line #$lineIdx ply #$plyIdx: $uci at ${pos.toFen()}", mv)
                    pos = pos.applyMove(mv!!)
                }
            }
        }
        for ((key, lines) in OpeningBook.allBlackLines()) {
            for ((lineIdx, line) in lines.withIndex()) {
                var pos = ChessPosition.start()
                for ((plyIdx, uci) in line.withIndex()) {
                    val mv = pos.parseUciMove(uci)
                    assertNotNull("Illegal Black book move in '$key' line #$lineIdx ply #$plyIdx: $uci at ${pos.toFen()}", mv)
                    pos = pos.applyMove(mv!!)
                }
            }
        }
    }

    @Test
    fun alienGambitGuidesSingleArrowAndForcesMandatoryKnightSacrificeAcrossAllDefenses() {
        fun dummyEngineSuggestions(pos: ChessPosition): List<MoveSuggestion> {
            return pos.legalMoves().take(3).mapIndexed { idx, mv ->
                MoveSuggestion(
                    move = mv.uci(),
                    san = pos.toSan(mv),
                    category = if (idx == 0) MoveCategory.BEST else MoveCategory.GOOD
                )
            }
        }

        // 1. Witty_Alien Download(7).mp4 Immortal line: 6.Nxf7!! and 13.Rxe6!! with strictly 1 arrow at every White turn
        val wittyLine = listOf(
            "e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6",
            "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "e7e6", "f1c4", "c6c5",
            "f3e5", "f7g8", "e1g1", "b8c6", "e5g6", "c5d4", "f1e1", "f8d6",
            "e1e6", "c8e6", "c4e6", "g8h7", "d1d3"
        )
        var pos = ChessPosition.start()
        for (expectedUci in wittyLine) {
            if (pos.whiteToMove) {
                val guided = OpeningBook.applyOpeningPreference(pos, dummyEngineSuggestions(pos), "alien_gambit")
                assertEquals("Alien Gambit MUST return exactly 1 guiding arrow at ${pos.toFen()}", 1, guided.size)
                assertEquals(expectedUci, guided[0].move)
                if (expectedUci == "g5f7" || expectedUci == "e1e6") {
                    assertEquals(MoveCategory.BRILLIANT, guided[0].category)
                }
            }
            pos = pos.applyUci(expectedUci)!!
        }

        // 2. GothamChess alien(7).mp4 7...Bg4?? & 7...Bf5 & Classical 4...Bf5
        var posBg4 = ChessPosition.start()
        for (u in listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8g4")) {
            posBg4 = posBg4.applyUci(u)!!
        }
        val afterBg4 = OpeningBook.applyOpeningPreference(posBg4, dummyEngineSuggestions(posBg4), "alien_gambit")
        assertEquals(1, afterBg4.size)
        assertEquals("f3e5", afterBg4[0].move)

        // 3. Off-book random Black moves (1...a6, 2...b6, 3...Bb7, 4...h6) -> Dynamic engine MUST still setup & force 5.Nxf7!!
        var offBookPos = ChessPosition.start()
        val blackRandomReplies = listOf("a7a6", "b7b6", "c8b7", "h7h6")
        var sacrificedOnF7 = false
        for (blackReply in blackRandomReplies) {
            val guided = OpeningBook.applyOpeningPreference(offBookPos, dummyEngineSuggestions(offBookPos), "alien_gambit")
            assertEquals("Off-book Alien Gambit MUST still show only 1 arrow!", 1, guided.size)
            val whiteMove = guided[0]
            if (whiteMove.move.endsWith("f7")) {
                sacrificedOnF7 = true
                assertEquals(MoveCategory.BRILLIANT, whiteMove.category)
            }
            offBookPos = offBookPos.applyUci(whiteMove.move)!!
            offBookPos = offBookPos.applyUci(blackReply)!!
        }
        val finalStrike = OpeningBook.applyOpeningPreference(offBookPos, dummyEngineSuggestions(offBookPos), "alien_gambit")
        assertEquals(1, finalStrike.size)
        if (finalStrike[0].move.endsWith("f7")) {
            sacrificedOnF7 = true
            assertEquals(MoveCategory.BRILLIANT, finalStrike[0].category)
        }
        assertTrue("Dynamic Alien Gambit MUST reach mandatory Nxf7!! against random bot moves!", sacrificedOnF7)

        // 4. Off-book 5th move in Caro-Kann (5...a6 or 5...Qc7) MUST still force 6.Nxf7!! Brilliant!
        for (weirdReply in listOf("a7a6", "d8c7", "b7b5")) {
            var caroOff5 = ChessPosition.start()
            for (u in listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", weirdReply)) {
                caroOff5 = caroOff5.applyUci(u)!!
            }
            val forcedSac = OpeningBook.applyOpeningPreference(caroOff5, dummyEngineSuggestions(caroOff5), "alien_gambit")
            assertEquals(1, forcedSac.size)
            assertEquals("g5f7", forcedSac[0].move)
            assertEquals(MoveCategory.BRILLIANT, forcedSac[0].category)
        }
    }

    @Test
    fun testFlagSecureBlackFrameRejectsFalseBoardAndV22ContractsDefaultCleanly() {
        val w = 540
        val h = 1200
        val blackFrame = IntArray(w * h) { 0xFF000000.toInt() }
        // Simulate floating HUD pill visible over a FLAG_SECURE blacked-out Chess.com window
        for (y in 70 until 135) {
            for (x in 16 until 260) {
                blackFrame[y * w + x] = if ((x + y) % 7 == 0) 0xFFD9FF61.toInt() else 0xFF141812.toInt()
            }
        }
        assertNull("FLAG_SECURE black frame must never hallucinate a chessboard", BoardDetector.locateBoard(blackFrame, w, h))

        val defaultSettings = LiveSettings()
        assertEquals("https://www.chess.com/play/online", defaultSettings.inAppChessUrl)
        val defaultStatus = LiveStatusSnapshot()
        assertFalse(defaultStatus.isProtectedBlackFrame)
        assertFalse(defaultStatus.inAppModeActive)
    }

    @Test
    fun testInAppWebScrolledViewportRelocatesBoardWithoutLosingPosition() {
        val pos = ChessPosition.start().applyUci("e2e4")!!.applyUci("c7c6")!!
        val initialFrame = renderPhoneScreenshot(pos, orientation = "white", boardTop = 320)
        val scrolledFrame = renderPhoneScreenshot(pos, orientation = "white", boardTop = 196)

        val det1 = BoardDetector.locateBoard(initialFrame, 540, 1200)
        assertNotNull(det1)
        assertTrue(abs(det1!!.top - 320) <= 6)

        val det2 = BoardDetector.locateBoard(scrolledFrame, 540, 1200)
        assertNotNull(det2)
        assertTrue("Scrolled In-App WebView board must re-lock accurately", abs(det2!!.top - 196) <= 6)

        val engine = DuckVisionEngine(null)
        val canonical2 = engine.cropAndCanonicalize(scrolledFrame, 540, 1200, det2.left, det2.top, det2.size)
        val opening2 = engine.inferOpeningPosition(canonical2, maxPlies = 4, arrowMask = null)
        assertNotNull(opening2)
        assertEquals(pos.boardFen(), opening2!!.boardFen)
        assertEquals("white", opening2.orientation)

        // verifyCachedRegion must accept det1 on initialFrame and reject det1 once scrolled to boardTop = 196!
        assertTrue(BoardDetector.verifyCachedRegion(initialFrame, 540, 1200, det1))
        assertFalse(
            "verifyCachedRegion must detect webpage scroll immediately via 4-edge parity",
            BoardDetector.verifyCachedRegion(scrolledFrame, 540, 1200, det1)
        )
    }

    @Test
    fun lichessOliveGreenOppositeParityCaptureAndCastlingHighlightsUnstickOpponentTurn() {
        // 1. Calibrate theme from real screenshot
        val (w0, h0, rgb0) = loadGzipRgbResource("bluestacks_checkmate_qg.rgb.gz")
        val reg0 = BoardDetector.locateBoard(rgb0, w0, h0)!!
        val vision = DuckVisionEngine(null)
        val can0 = vision.cropAndCanonicalize(rgb0, w0, h0, reg0.left, reg0.top, reg0.size)
        val open0 = vision.inferOpeningPosition(can0, maxPlies = 5)!!
        assertTrue(vision.calibrate(can0, open0.boardFen, open0.orientation))

        // 2. Render Lichess brown board (#F0D9B5 light / #B58863 dark) with Lichess olive-green
        // rgba(155, 199, 0, 0.41) blended across OPPOSITE-PARITY squares d8 (light) -> d5 (dark) after Qxd5!
        val afterQxd5 = ChessPosition.fromFen("r1b1k2r/pp2ppbp/2n3p1/3q4/2PP4/2N1BN2/PP1Q1PPP/R3K2R w KQkq - 0 10")!!
        val d8 = ChessPosition.parseSquare("d8")
        val d5 = ChessPosition.parseSquare("d5")
        val screenW = 540
        val screenH = 1200
        val boardTop = 300
        val boardSize = 540
        val cell = boardSize / 8f
        val lichessPixels = IntArray(screenW * screenH) { 0xFF161512.toInt() }

        fun blendOlive(bg: Int): Int {
            val a = 0.41f
            val br = (bg shr 16) and 0xFF
            val bgc = (bg shr 8) and 0xFF
            val bb = bg and 0xFF
            val nr = (br * (1f - a) + 155f * a).toInt().coerceIn(0, 255)
            val ng = (bgc * (1f - a) + 199f * a).toInt().coerceIn(0, 255)
            val nb = (bb * (1f - a) + 0f * a).toInt().coerceIn(0, 255)
            return (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }

        for (y in boardTop until boardTop + boardSize) {
            val row = ((y - boardTop) / cell).toInt().coerceIn(0, 7)
            for (x in 0 until boardSize) {
                val col = (x / cell).toInt().coerceIn(0, 7)
                val visIdx = row * 8 + col
                val sq = ChessPosition.visualIndexToSquare(visIdx, "white")
                val isLight = ((row + col) and 1) == 0
                var bg = if (isLight) 0xFFF0D9B5.toInt() else 0xFFB58863.toInt()
                if (sq == d8 || sq == d5) {
                    bg = blendOlive(bg)
                }
                val lx = (x - col * cell) / cell
                val ly = (y - boardTop - row * cell) / cell
                val piece = afterQxd5.pieceAt(sq)
                var px = bg
                if (piece != '.') {
                    val dist = pieceSdf(piece.lowercaseChar(), lx, ly)
                    if (dist < 0f) {
                        px = if (dist > -0.05f) 0xFF181818.toInt()
                        else if (piece.isUpperCase()) 0xFFFAFAFA.toInt() else 0xFF262421.toInt()
                    }
                }
                lichessPixels[y * screenW + x] = px
            }
        }

        val canLichess = vision.cropAndCanonicalize(lichessPixels, screenW, screenH, 0, boardTop, boardSize)
        vision.orientation = "white"
        val recLichess = vision.recognize(canLichess)
        assertEquals(
            "Lichess opposite-parity olive-green highlight (d8 light -> d5 dark) must be detected!",
            setOf(d8, d5),
            recLichess.highlightedPair?.let { setOf(it.first, it.second) }
        )

        // 3. Opposite-turn highlighted 1-ply recovery: if tracker was wedged on Black's turn (whiteToMove = false)
        // when White actually played 10.Qc2 (d2->c2 highlighted), tracker must commit ADVANCED instead of PREMOVE_QUEUED!
        val wedgedBeforeQc2 = afterQxd5.withTurn(false)
        val afterQc2 = afterQxd5.applyUci("d2c2")!!
        val d2 = ChessPosition.parseSquare("d2")
        val c2 = ChessPosition.parseSquare("c2")
        val tracker = GameStateTracker()
        tracker.reset(wedgedBeforeQc2)
        val unstuck = tracker.reconcilePiecePlacement(
            observedBoardFen = afterQc2.boardFen(),
            highlightedSquares = d2 to c2,
            observedWhiteMask = afterQc2.whiteBitboard,
            observedBlackMask = afterQc2.blackBitboard
        )
        assertEquals(
            "Real highlighted player move must unstick wrong-phase tracker instead of returning PREMOVE_QUEUED",
            GameStateTracker.Outcome.ADVANCED,
            unstuck.outcome
        )
        assertEquals("d2c2", unstuck.lastMoveUci)
        assertFalse("After White played Qc2, it must now be Black's turn", tracker.position.whiteToMove)

        // 4. Lichess 2-empty-square castling highlight (e8 + h8 empty after Black O-O) must repair stale turn!
        val afterBlackOO = ChessPosition.fromFen("r1bq1rk1/pppp1ppp/2n2n2/2b1p3/2B1P3/5N2/PPPP1PPP/RNBQK2R w KQ - 4 4")!!
        tracker.resyncPiecePlacement(afterBlackOO.boardFen(), whiteToMove = false)
        assertTrue(
            "Lichess e8+h8 castling highlight must repair stale Black turn to White's turn",
            tracker.correctTurnFromHighlight(ChessPosition.parseSquare("e8") to ChessPosition.parseSquare("h8"))
        )
        assertTrue(tracker.position.whiteToMove)

        // 5. Blocked sliding ray (empty d8 + White Queen on d1 blocked by White pawn on d2/d4) must NEVER false-flip turn!
        val startAfterE4E5 = ChessPosition.start().applyUci("e2e4")!!.applyUci("e7e5")!! // White to move, d2 has 'P', d1 has 'Q'
        val withEmptyD8 = ChessPosition.fromFen("rnb1kbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2")!!
        tracker.reset(withEmptyD8)
        assertFalse(
            "Blocked ray d8->d1 through pawns must NOT falsely flip White's turn to Black!",
            tracker.correctTurnFromHighlight(ChessPosition.parseSquare("d8") to ChessPosition.parseSquare("d1"))
        )
        assertTrue(tracker.position.whiteToMove)
        assertNotNull(startAfterE4E5)
    }

    @Test
    fun endgameKingProximityCheckGlowAndAdjacentKingGuardNeverSwapTeamColors() {
        // 1. Adjacent Kings are illegal in chess and must be rejected by isPlausiblePieceCounts()
        val illegalAdjacentKings = ChessPosition.fromFen("8/8/8/4K3/4k3/8/8/8 w - - 0 1")!!
        assertFalse("Adjacent Kings (e5 & e4) must be rejected as implausible", illegalAdjacentKings.isPlausiblePieceCounts())

        val legalOppositionKings = ChessPosition.fromFen("8/4k3/8/4K3/8/8/8/8 w - - 0 1")!!
        assertTrue("Opposition Kings separated by 1 rank (e5 & e7) must be plausible", legalOppositionKings.isPlausiblePieceCounts())

        // 2. Sparse 3-piece endgame (Ke5, Pd6 checking ke7 with bright red check-glow on e7!)
        val endgamePos = ChessPosition.fromFen("8/4k3/3P4/4K3/8/8/8/8 b - - 0 60")!!
        val e7 = ChessPosition.parseSquare("e7")
        val pixels = renderPhoneScreenshot(
            pos = endgamePos,
            orientation = "white",
            premoveSquares = setOf(e7) // coral/red check tint on Black King's square e7!
        )
        val reg = BoardDetector.locateBoard(pixels, 540, 1200)
        assertNotNull(reg)
        val vision = DuckVisionEngine(null)
        val can = vision.cropAndCanonicalize(pixels, 540, 1200, reg!!.left, reg.top, reg.size)
        vision.orientation = "white"
        val rec = vision.recognize(can)
        val recPos = ChessPosition.fromFen("${rec.boardFen} b - - 0 60")
        assertNotNull(recPos)
        assertTrue(
            "Sparse endgame with red check-glow near opposing King must preserve legal non-adjacent Kings",
            recPos!!.isPlausiblePieceCounts()
        )
        assertEquals('K', recPos.pieceAt(ChessPosition.parseSquare("e5")))
        assertEquals('k', recPos.pieceAt(ChessPosition.parseSquare("e7")))
    }

    @Test
    fun blackSideMidGameSyncAndAmbiguousTurnRecoveryWorkWithoutMove1Calibration() {
        // Mid-game Sicilian position viewed from BLACK's perspective (orientation = "black"), ZERO Move-1 calibration!
        val midBlackPos = ChessPosition.fromFen("r1bq1rk1/pp2ppbp/2np1np1/8/3NP3/2N1BP2/PPPQ2PP/R3KB1R b KQ - 2 9")!!
        val frame = renderPhoneScreenshot(pos = midBlackPos, orientation = "black", boardTop = 280)
        val reg = BoardDetector.locateBoard(frame, 540, 1200)
        assertNotNull(reg)

        val vision = DuckVisionEngine(null)
        val can = vision.cropAndCanonicalize(frame, 540, 1200, reg!!.left, reg.top, reg.size)
        val rec = vision.recognizeBestOrientation(can, arrowMask = null, preferredOrientation = null)
        assertEquals(
            "Mid-game Black-at-bottom board must auto-detect 'black' orientation (never default to built-in 'white')",
            "black",
            vision.orientation
        )
        assertTrue(java.lang.Long.bitCount(rec.occupiedBitboard) >= 24)

        // Sync without highlight (turnAmbiguous = true, assuming Black to move = false), then White actually plays 0-0-0!
        val whiteToMovePos = midBlackPos.withTurn(true)
        val afterWhiteOOO = whiteToMovePos.applyUci("e1c1")!!
        val tracker = GameStateTracker()
        assertTrue(tracker.resyncPiecePlacement(midBlackPos.boardFen(), whiteToMove = false, turnAmbiguous = true))
        val adv = tracker.reconcilePiecePlacement(
            observedBoardFen = afterWhiteOOO.boardFen(),
            observedWhiteMask = afterWhiteOOO.whiteBitboard,
            observedBlackMask = afterWhiteOOO.blackBitboard
        )
        assertEquals(
            "Ambiguous-turn mid-game sync must seamlessly accept opposite side's 1-ply move!",
            GameStateTracker.Outcome.ADVANCED,
            adv.outcome
        )
        assertEquals("e1c1", adv.lastMoveUci)
        assertFalse("After White played O-O-O, it must be Black's turn!", tracker.position.whiteToMove)
    }

    @Test
    fun gameOverCenterModalOcclusionIsDetectedWithoutFalsePositivesOnActiveGames() {
        val pos = ChessPosition.start().applyUci("e2e4")!!.applyUci("e7e5")!!.applyUci("g1f3")!!.applyUci("b8c6")!!
        val cleanFrame = renderPhoneScreenshot(pos, orientation = "white", boardTop = 300, boardSize = 540)
        val reg = BoardDetector.locateBoard(cleanFrame, 540, 1200)!!
        assertFalse(
            "Normal active game must NOT be flagged as modal-occluded",
            BoardDetector.isCenterModalOccluded(cleanFrame, 540, 1200, reg)
        )

        // Paint a typical dark rounded Game-Over modal card covering the inner 4x4 squares of the board
        val modalFrame = cleanFrame.copyOf()
        val modalLeft = reg.left + (reg.size * 0.20f).toInt()
        val modalRight = reg.left + (reg.size * 0.80f).toInt()
        val modalTop = reg.top + (reg.size * 0.22f).toInt()
        val modalBottom = reg.top + (reg.size * 0.78f).toInt()
        for (y in modalTop until modalBottom) {
            for (x in modalLeft until modalRight) {
                modalFrame[y * 540 + x] = if (y in (modalBottom - 52)..(modalBottom - 18)) 0xFF81B64C.toInt() else 0xFF262421.toInt()
            }
        }
        assertTrue(
            "Centered Game-Over modal card covering inner 4x4 squares must be detected to pause CPU thrashing!",
            BoardDetector.isCenterModalOccluded(modalFrame, 540, 1200, reg)
        )
    }

    @Test
    fun promotionCalloutContractsBitboardPromotionAndSettingsFilterWorkCleanly() {
        val queenPromo = MoveSuggestion("e7e8q", "e8=Q+", MoveCategory.BEST)
        val knightPromo = MoveSuggestion("e7e8n", "e8=N+", MoveCategory.BRILLIANT)
        val normalMove = MoveSuggestion("e2e4", "e4", MoveCategory.BEST)

        assertEquals("=Q", queenPromo.promotionBadgeLabel())
        assertEquals("Phong Hậu", queenPromo.promotionVietnameseLabel())
        assertEquals("=N", knightPromo.promotionBadgeLabel())
        assertEquals("Phong Mã", knightPromo.promotionVietnameseLabel())
        assertNull(normalMove.promotionBadgeLabel())
        assertNull(normalMove.promotionVietnameseLabel())

        // GeometricArrowMask must cover the promotion badge corner slot on destination square e8!
        val mask = GeometricArrowMask.buildMask(
            DuckVisionEngine.BOARD_SIZE,
            "white",
            listOf(knightPromo),
            showArrows = true
        )
        assertNotNull(mask)
        val cell = DuckVisionEngine.BOARD_SIZE / 8f
        val e8Vis = ChessPosition.squareToVisualIndex(ChessPosition.parseSquare("e8"), "white")
        val bx = (((e8Vis % 8) + 0.5f + 0.21f) * cell).toInt().coerceIn(0, DuckVisionEngine.BOARD_SIZE - 1)
        val by = (((e8Vis / 8) + 0.5f - 0.21f) * cell).toInt().coerceIn(0, DuckVisionEngine.BOARD_SIZE - 1)
        assertTrue("Promotion corner badge center must be masked in GeometricArrowMask", mask!![by * DuckVisionEngine.BOARD_SIZE + bx])

        // Bitboard fallback on pawn promotion must resolve to Queen promotion instead of failing with AMBIGUOUS!
        val prePromo = ChessPosition.fromFen("8/4P1k1/8/8/8/8/6K1/8 w - - 0 1")!!
        val postPromo = prePromo.applyUci("e7e8q")!!
        val tracker = GameStateTracker()
        tracker.reset(prePromo)
        val bitboardRes = tracker.reconcileOccupancyAndColors(
            whiteMask = postPromo.whiteBitboard,
            blackMask = postPromo.blackBitboard
        )
        assertEquals(GameStateTracker.Outcome.ADVANCED, bitboardRes.outcome)
        assertEquals("e7e8q", bitboardRes.lastMoveUci)

        // UI-only settings change must NOT trigger unnecessary Stockfish reanalysis
        val base = LiveSettings()
        val uiOnlyChanged = base.copy(showOverlayArrows = false, arrowOpacityPercent = 70, inAppChessUrl = "https://lichess.org")
        val engineChanged = base.copy(elo = 1800)
        assertFalse(uiOnlyChanged.requiresEngineReanalysis(base))
        assertTrue(engineChanged.requiresEngineReanalysis(base))
    }
}
