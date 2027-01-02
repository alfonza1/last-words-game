import { describe, expect, it } from 'vitest';
import type { Difficulty, ZombieType } from '../types';
import { DEFAULT_SETTINGS, DEFAULT_UPGRADES } from '../lib/storage';
import { UPGRADE_DEFS } from '../data/upgrades';
import { createBossZombie } from './boss';
import { BOSSES } from '../data/bosses';
import { getDifficultyConfig, isBossWave, typingDefenseWaveZombieCount, waveZombieCount } from './difficulty';
import { GameEngine } from './engine';
import { createScreamerAdd, createZombie } from './spawn';

// The server refuses to pay more coins than these rules allow. If a test here fails
// because the game now pays more, raise the limits in RunEarnings.java
// (server/src/main/java/com/deadkeys/service) in the same change, and deploy the server
// first. Otherwise players lose coins they earned.

const TYPES: ZombieType[] = ['walker', 'runner', 'crawler', 'tank', 'screamer', 'glitch', 'armored'];
const SPAWN = { rng: () => 0.5, width: 960, wave: 1, speed: 1 };
const BEST_SCAVENGER = UPGRADE_DEFS.find((def) => def.key === 'bonusCoins')!.maxLevel;

function coinsForKill(type: ZombieType, difficulty: Difficulty): number {
  const engine = new GameEngine({
    mode: 'survival',
    difficulty,
    upgrades: { ...DEFAULT_UPGRADES, bonusCoins: BEST_SCAVENGER },
    settings: DEFAULT_SETTINGS,
    width: 960,
    height: 600,
    seed: 1,
  });
  const target = createZombie(type, SPAWN);
  engine.state.wave = 1;
  engine.state.betweenWaves = 0;
  engine.state.zombies = [{ ...target, hp: 1 }];
  if (type === 'screamer') {
    for (let add = 0; add < target.spawnsLeft!; add++) {
      engine.state.zombies.push({ ...createScreamerAdd(target, SPAWN), hp: 1 });
    }
  }
  const kills = engine.state.zombies.length;
  for (let kill = 0; kill < kills; kill++) engine.handleInput(`${engine.state.wordQueue[0]} `);
  expect(engine.state.kills).toBe(kills);
  return engine.state.coins;
}

describe('coin rules mirrored by the server in RunEarnings.java', () => {
  it.each([
    ['easy', 11],
    ['normal', 14],
    ['nightmare', 23],
  ] as const)('no %s zombie pays more than %i coins, its adds included', (difficulty, best) => {
    expect(Math.max(...TYPES.map((type) => coinsForKill(type, difficulty)))).toBe(best);
  });

  it.each([
    ['easy', 10, 46, 5, 23],
    ['normal', 6, 24, 6, 24],
    ['nightmare', 8, 35, 8, 35],
  ] as const)('%s waves hold the expected zombies', (difficulty, typing1, typing10, solver1, solver10) => {
    const cfg = getDifficultyConfig(difficulty);
    expect([1, 10].map((wave) => typingDefenseWaveZombieCount(cfg, wave))).toEqual([typing1, typing10]);
    expect([1, 10].map((wave) => waveZombieCount(cfg, wave))).toEqual([solver1, solver10]);
  });

  it('bosses come every fifth wave with the expected reward and health', () => {
    expect([4, 5, 9, 10].map(isBossWave)).toEqual([false, true, false, true]);
    const boss = createBossZombie(BOSSES[0], 0, 1, 20);
    expect(boss.reward.coins).toBe(320);
    expect(boss.hp).toBe(40);
  });
});
