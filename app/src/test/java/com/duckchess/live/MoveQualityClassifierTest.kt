package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class MoveQualityClassifierTest {
    @Test
    fun brilliantRequiresDeepSearchAndRealSacrifice() {
        // Greek Gift sacrifice position: White can play Bxh7+ (b3h7 -> wait, Bd3xh7+ = d3h7)
        val pos = ChessPosition.fromFen("r1bq1rk1/pppn1ppp/4pn2/3p4/2PP4/2NBPN2/PP3PPP/R1BQ1RK1 w - - 0 8")!!
        val shallowLines = listOf(
            EngineLine(1, "d3h7", "Bxh7+", EvalScore(EvalType.CP, 260), depth = 8, pv = listOf("d3h7", "g8h7")),
            EngineLine(2, "e1g1", "O-O", EvalScore(EvalType.CP, 30), depth = 8, pv = listOf("e1g1"))
        )
        assertEquals(MoveCategory.BEST, MoveQualityClassifier.classifyBestMoveQuality(pos, shallowLines).first)

        val deepLines = listOf(
            EngineLine(1, "d3h7", "Bxh7+", EvalScore(EvalType.CP, 260), depth = 14, pv = listOf("d3h7", "g8h7")),
            EngineLine(2, "e1g1", "O-O", EvalScore(EvalType.CP, 30), depth = 14, pv = listOf("e1g1"))
        )
        assertEquals(MoveCategory.BRILLIANT, MoveQualityClassifier.classifyBestMoveQuality(pos, deepLines).first)
    }

    @Test
    fun findMatingPremoveDetectsForcedMateAfterEveryReply() {
        // Black king on h8, only legal move Kh7 or Kg8; White Queen on f6 and Rook on e1 -> Wait: simple back-rank
        // Black to move: only Kh8->g8 (Kh7 blocked by pawn), White Qe7# or Re8#
        val pos = ChessPosition.fromFen("7k/5p1p/5Q2/8/8/8/8/4R1K1 b - - 0 1")!!
        val premove = MoveQualityClassifier.findMatingPremove(pos)
        assertNotNull(premove)
    }

    @Test
    fun indirectPawnPushLeavingFriendlyPieceHangingClassifiesAsBrilliant() {
        // White's Knight on c3 is attacked by Black's pawn on b4; instead of retreating Nc3,
        // White pushes e4-e5!! leaving Nc3 hanging to open a decisive winning attack!
        val pos = ChessPosition.fromFen("r1bq1rk1/2p2ppp/p1np1n2/8/1p2P3/2NB1N2/PPP2PPP/R1BQ1RK1 w - - 0 9")!!
        val lines = listOf(
            EngineLine(1, "e4e5", "e5", EvalScore(EvalType.CP, 320), depth = 14, pv = listOf("e4e5", "b4c3", "e5f6")),
            EngineLine(2, "c3e2", "Ne2", EvalScore(EvalType.CP, 25), depth = 14, pv = listOf("c3e2"))
        )
        val (cat, _) = MoveQualityClassifier.classifyBestMoveQuality(pos, lines)
        assertEquals("Pawn push leaving minor piece hanging with decisive eval gap must be BRILLIANT!", MoveCategory.BRILLIANT, cat)
    }
}
