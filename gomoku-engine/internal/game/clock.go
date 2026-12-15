package game

import (
	"time"

	"gomoku-engine/internal/board"
	"gomoku-engine/internal/config"
)

// Clock: 두 플레이어의 남은 시간.
type Clock struct {
	remaining     [3]time.Duration // board.Stone으로 인덱싱 (Empty는 미사용)
	increment     time.Duration
	turnStartedAt time.Time // 현재 차례가 시작된 시각
}

func newClock(now time.Time) Clock {
	initial := config.InitialTimeSeconds * time.Second
	return Clock{
		remaining:     [3]time.Duration{board.Black: initial, board.White: initial},
		increment:     config.IncrementSeconds * time.Second,
		turnStartedAt: now,
	}
}

// timeLeft: now 시점에 color에게 남은 시간. 대국 중이 아니면 시계는 멈춰 있다.
func (g *GameSession) timeLeft(color board.Stone, now time.Time) time.Duration {
	left := g.Clock.remaining[color]
	if g.Status == StatusPlaying && g.Turn == color {
		left -= now.Sub(g.Clock.turnStartedAt)
	}
	return max(left, 0)
}

// checkTimeout: 현재 차례의 시간이 다 됐으면 시간패로 게임을 끝낸다.
func (g *GameSession) checkTimeout(now time.Time) {
	if g.Status != StatusPlaying || g.timeLeft(g.Turn, now) > 0 {
		return
	}
	g.Clock.remaining[g.Turn] = 0
	g.Status = StatusTimeout
	g.Winner = board.Opponent(g.Turn)
}

// pressClock: color가 착수를 마쳤을 때 사용한 시간을 빼고 추가 시간을 준다.
// Status와 Turn을 바꾸기 전에 호출해야 한다.
func (g *GameSession) pressClock(color board.Stone, now time.Time) {
	g.Clock.remaining[color] = g.timeLeft(color, now) + g.Clock.increment
	g.Clock.turnStartedAt = now
}

func thinkingBudget(left, increment time.Duration) time.Duration {
	const margin = 500 * time.Millisecond
	budget := left/2 + increment*8/10
	limit := left - margin
	if limit < left/2 {
		limit = left / 2
	}
	return min(budget, limit)
}
