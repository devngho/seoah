export type Stone = 0 | 1 | 2;
export type ApiBoard = Stone[][];

export interface RenjuConfig {
  enabled: boolean;
  forbidDoubleThree: boolean;
  forbidDoubleFour: boolean;
  forbidOverline: boolean;
}

export type GameStatus = "playing" | "win" | "draw" | "timeout";

export interface MoveRecord {
  row: number;
  col: number;
  color: Stone;
}

export interface GameState {
  gameId: string;
  board: ApiBoard;
  turn: Stone;
  status: GameStatus;
  winner?: Stone;
  history: MoveRecord[];
  forbiddenMoves: [number, number][];
  /** 응답 시점의 남은 시간(ms). 시간 판정은 서버가 한다. */
  blackTimeMs: number;
  whiteTimeMs: number;
  /** false in a game without a clock, whose times are then 0. */
  timed?: boolean;
  /** In seoah's game (the featured one): the color the page's visitor plays. */
  humanColor?: Stone;
}

export interface BestMoveResult extends GameState {
  move?: { y: number; x: number; score: number };
}

const BASE_URL = `${location.origin}/api/games`;

async function handleResponse<T>(res: Response): Promise<T> {
  if (!res.ok) {
    const err = await res.json().catch(() => ({}));
    throw new Error(err.error ?? `서버 에러: ${res.status}`);
  }
  return res.json();
}

export async function createGame(options?: {
  renju?: RenjuConfig;
  depth?: number;
  maxNodes?: number;
}): Promise<GameState> {
  const res = await fetch(BASE_URL, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(options ?? {}),
  });
  return handleResponse<GameState>(res);
}

/** The game seoah started last, or null before she has started one. */
export async function getFeaturedGame(): Promise<GameState | null> {
  const res = await fetch(`${location.origin}/api/featured`);
  if (res.status === 404) return null;
  return handleResponse<GameState>(res);
}

export async function getGameState(gameId: string): Promise<GameState> {
  const res = await fetch(`${BASE_URL}/${gameId}`);
  return handleResponse<GameState>(res);
}

export async function placeMove(
  gameId: string,
  row: number,
  col: number,
): Promise<GameState> {
  const res = await fetch(`${BASE_URL}/${gameId}/move`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ row, col }),
  });
  return handleResponse<GameState>(res);
}

export async function requestBestMove(
  gameId: string,
  place: boolean,
): Promise<BestMoveResult> {
  const res = await fetch(`${BASE_URL}/${gameId}/best-move`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ place }),
  });
  return handleResponse<BestMoveResult>(res);
}