import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DEFAULT_CHARACTER } from '../data/cosmetics';
import { DEFAULT_SETTINGS, DEFAULT_UPGRADES } from '../lib/storage';
import { GameScreen, type RunResult } from './GameScreen';

vi.mock('../lib/audio', () => ({
  audio: new Proxy({}, { get: () => () => undefined }),
}));

/** Opens a new game, pauses it and presses Quit `presses` times. */
function quitNewGame(presses: number): RunResult[] {
  const results: RunResult[] = [];
  const container = document.body.appendChild(document.createElement('div'));
  const root = createRoot(container);
  const ignore = () => undefined;
  act(() =>
    root.render(
      <GameScreen
        mode="survival"
        difficulty="easy"
        upgrades={DEFAULT_UPGRADES}
        powerups={{}}
        upgradesActive={false}
        settings={DEFAULT_SETTINGS}
        character={DEFAULT_CHARACTER}
        riddleMode={false}
        puzzleStyle="riddles"
        onGameOver={ignore}
        onUsePowerup={ignore}
        onQuit={(result) => results.push(result)}
        onRestart={ignore}
        onMusicToggle={ignore}
        onMusicVolume={ignore}
        onSfxVolume={ignore}
      />,
    ),
  );
  act(() => void window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' })));
  const quit = [...container.querySelectorAll('button')].find((button) => /quit/i.test(button.textContent ?? ''));
  for (let press = 0; press < presses; press++) act(() => quit!.click());
  act(() => root.unmount());
  container.remove();
  return results;
}

describe('run identity', () => {
  beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    vi.stubGlobal('ResizeObserver', class { observe() {} disconnect() {} });
    vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(null);
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('a run reported twice keeps its id', () => {
    const [first, second] = quitNewGame(2);

    expect(first.runId).toBeTruthy();
    expect(second.runId).toBe(first.runId);
  });

  it('every new game gets its own id, even where randomUUID is missing', () => {
    const withUuid = [quitNewGame(1)[0].runId, quitNewGame(1)[0].runId];
    vi.stubGlobal('crypto', {});
    const withoutUuid = [quitNewGame(1)[0].runId, quitNewGame(1)[0].runId];

    expect(new Set([...withUuid, ...withoutUuid]).size).toBe(4);
    for (const id of withoutUuid) expect(id.length).toBeLessThanOrEqual(64);
  });
});
