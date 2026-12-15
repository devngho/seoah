package engine

import (
	"gomoku-engine/internal/board"
	"gomoku-engine/internal/config"
)

// ============================================================
// 승패 확정 점수
// ============================================================

// 승리 점수는 WinScore-ply 형태다. 이 값 이상이면 승리 확정,
// -mateThreshold 이하면 패배 확정이다.
const mateThreshold = config.WinScore - 1000

// 전치표에는 "루트 기준"이 아니라 "해당 노드 기준" 거리로 저장해야
// 다른 ply에서 같은 국면을 만나도 점수가 맞는다.
func scoreToTT(score, ply int) int {
	if score >= mateThreshold {
		return score + ply
	}
	if score <= -mateThreshold {
		return score - ply
	}
	return score
}

func scoreFromTT(score, ply int) int {
	if score >= mateThreshold {
		return score - ply
	}
	if score <= -mateThreshold {
		return score + ply
	}
	return score
}

// ============================================================
// 패배 확정 시의 방어 수 선택
// ============================================================

// isStrongThreat: (y,x)에 s가 두면 한 수로는 못 막는 모양
// (열린 4, 4-4, 4-3, 3-3)이 되는지 확인.
func isStrongThreat(b *board.Board, y, x int, s board.Stone) bool {
	fours, threes := 0, 0
	for _, d := range board.Directions {
		w := lineWindow(b, y, x, d[0], d[1], s)
		w[config.LineWindowRadius] = 'S'
		switch v := scoreLine(w); {
		case v >= 100000:
			return true
		case v >= 10000:
			fours++
		case v >= 1000:
			threes++
		}
	}
	return fours >= 2 || (fours == 1 && threes >= 1) || threes >= 2
}

// remainingThreats: 지금 국면에서 opp가 다음 수에 바로 이길 수 있는 자리 수와,
// 막을 수 없는 모양을 만들 수 있는 자리 수.
func (e *Engine) remainingThreats(b *board.Board, opp board.Stone) (fives, strong int) {
	for y := 0; y < config.BoardSize; y++ {
		for x := 0; x < config.BoardSize; x++ {
			if e.isIllegal(b, y, x, opp) {
				continue
			}
			b.Set(y, x, opp)
			win := CheckWinAt(b, y, x, opp)
			b.Set(y, x, board.Empty)
			if win {
				fives++
			} else if isStrongThreat(b, y, x, opp) {
				strong++
			}
		}
	}
	return fives, strong
}

// bestDefense: 모든 수가 지는 것으로 읽힐 때 사용한다. 점수가 전부 "패배"라
// 탐색 결과만으로는 막는 수를 구별할 수 없으므로 아래 순서로 비교한다.
//  1. 상대가 바로 5를 만들 수 있는 자리가 적을 것
//  2. 상대의 결정적 위협 자리가 적을 것
//  3. 상대에게 가치가 큰 자리를 차지할 것
//  4. 더 오래 버틸 것
//  5. 그래도 같으면 내 공격에 유리할 것
func (e *Engine) bestDefense(b *board.Board, player board.Stone) (int, int, int) {
	opp := board.Opponent(player)

	searched := make(map[[2]int]int, len(e.rootResults))
	for _, r := range e.rootResults {
		searched[[2]int{r.y, r.x}] = r.score
	}

	bestY, bestX, bestScore := -1, -1, config.NegInf
	var bestKey [5]int
	for _, m := range e.GenerateMoves(b, 0) {
		y, x := m[0], m[1]
		score, ok := searched[m]
		if !ok || e.isIllegal(b, y, x, player) {
			continue
		}

		block := 0
		if !e.isIllegal(b, y, x, opp) {
			block = pointScore(b, y, x, opp)
		}
		attack := pointScore(b, y, x, player)

		b.Set(y, x, player)
		fives, strong := e.remainingThreats(b, opp)
		b.Set(y, x, board.Empty)

		key := [5]int{-fives, -strong, block, score, attack} // 클수록 좋음
		better := bestY == -1
		for i := 0; !better && i < len(key); i++ {
			if key[i] != bestKey[i] {
				better = key[i] > bestKey[i]
				break
			}
		}
		if better {
			bestY, bestX, bestScore, bestKey = y, x, score, key
		}
	}
	return bestY, bestX, bestScore
}
