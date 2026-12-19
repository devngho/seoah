package config

const BoardSize = 15
const WinLength = 5

const DefaultSearchDepth = 8
const DefaultMaxNodes = 20000000

const LineWindowRadius = 4
const LineWindowSize = LineWindowRadius*2 + 1 // 9

const (
	InitialTimeSeconds = 60
	IncrementSeconds   = 1
)

// UntimedThinkingSeconds: 시계 없는 게임에서 엔진이 한 번 탐색하는 시간 상한.
const UntimedThinkingSeconds = 5

// CandidateThinkingSeconds: 후보 수를 요청받았을 때의 탐색 시간 상한.
// 후보를 받은 쪽(서아)이 고르는 데에도 같은 시계를 쓰므로 탐색에 시간을 다 쓰지 않는다.
const CandidateThinkingSeconds = 3

const WinScore = 1_000_000_000

const (
	PosInf = 1 << 62
	NegInf = -PosInf
)

const (
	DefaultSoftmaxEnabled     = true
	DefaultSoftmaxTemperature = 0.1
	DefaultSoftmaxTopP        = 0.8
	DefaultSoftmaxSeed        = 42
)
