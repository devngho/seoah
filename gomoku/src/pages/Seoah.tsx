import { createMemo, createSignal, For, onCleanup, Show } from "solid-js";
import { getFeaturedGame, placeMove, type GameState } from "../game/api";
import {
  BoardView,
  fromApiBoard,
  fromApiStone,
  PlayerClock,
  ReplayView,
  type Move,
} from "./Game";

/** How often the page asks for seoah's game: her moves and new games show up within this. */
const POLL_MS = 700;

/**
 * Seoah's latest game, always at this one address, laid out like the game page.
 * The visitor plays by clicking; seoah hears about the move and answers on the board.
 */
export default function Seoah() {
  const [state, setState] = createSignal<GameState | null>(null);
  const [loaded, setLoaded] = createSignal(false);
  const [placing, setPlacing] = createSignal(false);
  const [error, setError] = createSignal<string | null>(null);
  const [isReviewing, setIsReviewing] = createSignal(false);

  // 서버가 알려준 남은 시간과 그 값을 받은 시각
  const [clock, setClock] = createSignal({ black: 0, white: 0, at: 0 });
  const [now, setNow] = createSignal(performance.now());

  function apply(next: GameState | null) {
    const current = state();
    // a poll sent before our own move may answer after it
    if (
      next &&
      current &&
      next.gameId === current.gameId &&
      next.history.length < current.history.length
    )
      return;
    if (next?.gameId !== current?.gameId) {
      setError(null);
      setIsReviewing(false);
    }
    const at = performance.now();
    setNow(at);
    setClock({
      black: next?.blackTimeMs ?? 0,
      white: next?.whiteTimeMs ?? 0,
      at,
    });
    setState(next);
    setLoaded(true);
  }

  // 폴링이 시계도 확정한다: 0이 된 뒤의 응답에 시간패가 실려 온다.
  let polling = false;
  async function poll() {
    if (polling) return;
    polling = true;
    try {
      apply(await getFeaturedGame());
    } catch (e) {
      setError(e instanceof Error ? e.message : "서버에 연결할 수 없습니다");
    } finally {
      polling = false;
    }
  }
  poll();
  const pollTimer = setInterval(poll, POLL_MS);
  const tick = setInterval(() => setNow(performance.now()), 100);
  onCleanup(() => {
    clearInterval(pollTimer);
    clearInterval(tick);
  });

  const human = () => fromApiStone(state()?.humanColor ?? 0);
  const turn = () => fromApiStone(state()?.turn ?? 0);
  const playing = () => state()?.status === "playing";
  const myTurn = () => playing() && !placing() && turn() === human();

  const timeLeft = (color: "black" | "white") => {
    const c = clock();
    const running = playing() && turn() === color;
    const elapsed = running ? Math.max(0, now() - c.at) : 0;
    return Math.max(0, c[color] - elapsed);
  };

  const winner = () => {
    const s = state();
    if (!s || s.status === "playing") return null;
    if (s.status === "draw") return "draw";
    return fromApiStone(s.winner ?? 0);
  };

  const board = createMemo(() => {
    const s = state();
    return s ? fromApiBoard(s.board) : [];
  });
  const history = createMemo<Move[]>(() =>
    (state()?.history ?? []).map((m) => ({
      row: m.row,
      col: m.col,
      color: fromApiStone(m.color),
    })),
  );
  const lastMove = createMemo(() => {
    const h = history();
    return h.length > 0 ? h[h.length - 1] : null;
  });
  const forbiddenSet = createMemo(
    () =>
      new Set((state()?.forbiddenMoves ?? []).map(([r, c]) => `${r}-${c}`)),
  );

  function handleCellClick(row: number, col: number) {
    const s = state();
    if (!s || !myTurn()) return;

    setPlacing(true);
    setError(null);
    placeMove(s.gameId, row, col)
      .then(apply)
      .catch((e) => setError(e instanceof Error ? e.message : "착수 실패"))
      .finally(() => setPlacing(false));
  }

  const label = () => {
    if (winner()) return "대국 종료";
    if (turn() === human()) return "당신의 차례입니다";
    return "서아가 생각 중입니다...";
  };

  return (
    <div class="game">
      <div class="home__board-overlay" />
      <Show
        when={state()}
        fallback={
          <div class="color-select">
            <h2 class="color-select__title">
              {loaded()
                ? "서아가 아직 오목을 시작하지 않았어요"
                : "불러오는 중..."}
            </h2>
            <p class="color-select__hint">
              서아에게 오목을 두자고 말해 보세요. 게임이 시작되면 여기에
              나타납니다.
            </p>
            <Show when={error()}>
              <p class="ai-error">{error()}</p>
            </Show>
          </div>
        }
      >
        <Show
          when={!isReviewing()}
          fallback={
            <ReplayView
              history={history()}
              onExit={() => setIsReviewing(false)}
            />
          }
        >
          <div class="game__content">
            <div class="turn-bar">
              <span
                class={`stone stone--${turn() ?? "black"} turn-bar__stone`}
              />
              <span>{label()}</span>
            </div>
            <Show when={state()!.timed}>
              <div class="clocks">
                <For each={["black", "white"] as const}>
                  {(color) => (
                    <PlayerClock
                      color={color}
                      ms={timeLeft(color)}
                      active={playing() && turn() === color}
                    />
                  )}
                </For>
              </div>
            </Show>
            <p class="color-select__hint">
              당신은 {human() === "black" ? "흑" : "백"}, 서아는{" "}
              {human() === "black" ? "백" : "흑"}입니다
            </p>
            <Show when={error()}>
              <p class="ai-error">{error()}</p>
            </Show>
            <BoardView
              board={board()}
              onCellClick={handleCellClick}
              forbiddenSet={forbiddenSet()}
              lastMove={lastMove()}
            />
            <Show when={winner()}>
              <div class="result-banner">
                <Show when={state()!.status === "timeout"}>
                  <p class="result-banner__reason">
                    {winner() === "black" ? "백" : "흑"} 시간 초과
                  </p>
                </Show>
                <p class="result-banner__text">
                  {winner() === "draw"
                    ? "무승부입니다"
                    : winner() === human()
                      ? "승리했습니다"
                      : "서아가 이겼습니다"}
                </p>
                <p class="color-select__hint">
                  서아와 한 판 더 두려면 다시 두자고 말해 주세요
                </p>
                <div class="result-banner__actions">
                  <button
                    type="button"
                    class="home__start-btn home__start-btn--ghost"
                    onClick={() => setIsReviewing(true)}
                  >
                    복기하기
                  </button>
                </div>
              </div>
            </Show>
          </div>
        </Show>
      </Show>
    </div>
  );
}
