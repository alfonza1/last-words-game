package com.deadkeys.service;

import com.deadkeys.model.Dtos.RunResult;

/**
 * The most coins one run could have earned, worked out from the client's own rules
 * (client/src/game: engine.ts, difficulty.ts, spawn.ts, boss.ts). Update both together:
 * if the game starts paying more than this, real players lose coins.
 *
 * <p>Every assumption favours the player. All zombies are the best-paying kind, the
 * coin upgrade is at its highest level, and zombies fall faster than anyone can type.
 * Real runs, recorded in src/test/resources/engine-runs.csv, stay well below it.
 */
final class RunEarnings {
  /**
   * The most one run can pay. A 200 WPM typist with every upgrade needs about six
   * hours without a break to reach 180,000.
   */
  static final int MAX_RUN_COINS = 250_000;

  /** Time per zombie, or per hit on a boss: 300 words a minute, each one a kill. */
  private static final long FASTEST_SHOT_MS = 200;
  /** Pause between waves (INTER_WAVE_BREATHER). */
  private static final long WAVE_BREAK_MS = 2_400;

  private static final double PAYOUT_RATE = 0.421875; // MATCH_COIN_PAYOUT_RATE
  private static final double BEST_COIN_UPGRADE = 1.5; // Scavenger level 5
  private static final int BEST_ZOMBIE_COINS = 18; // tank; a screamer and its two adds pay less
  private static final int BOSS_WAVE_INTERVAL = 5;
  private static final int BEST_BOSS_HIT = 7; // double damage plus Boss Slayer level 3

  private record Difficulty(int firstWave, int addedPerWave, int typingMultiplier, double coinMultiplier) {}

  private static final Difficulty EASY = new Difficulty(5, 2, 2, 1);
  private static final Difficulty NORMAL = new Difficulty(6, 2, 1, 1.25);
  private static final Difficulty NIGHTMARE = new Difficulty(8, 3, 1, 2);

  private final Difficulty difficulty;
  private final boolean bossRush;
  private final boolean typing;
  private final int lastWave;
  private final long survivalMs;

  RunEarnings(RunResult run) {
    bossRush = "bossrush".equals(run.mode());
    difficulty = bossRush ? NORMAL : difficultyNamed(run.difficulty());
    typing = !run.riddle();
    lastWave = run.wave();
    survivalMs = run.survivalMs();
  }

  /** The most this run could have earned, if only {@code playableMs} of it can be real. */
  int mostCoins(long playableMs) {
    // No break follows the last wave, so the run itself may be one break shorter.
    double msLeft = Math.min(survivalMs + WAVE_BREAK_MS, playableMs);
    double coins = 0;
    for (int wave = 1; wave <= lastWave && msLeft > 0 && coins < MAX_RUN_COINS; wave++) {
      double part = Math.min(1, msLeft / fastestMs(wave));
      coins += part * coinsIn(wave);
      msLeft -= fastestMs(wave);
    }
    return (int) Math.min(MAX_RUN_COINS, coins);
  }

  /** The least playing time in which this run could have earned {@code coins}. */
  long fastestMsToEarn(int coins) {
    double coinsLeft = coins;
    double ms = 0;
    for (int wave = 1; wave <= lastWave && coinsLeft > 0; wave++) {
      double part = Math.min(1, coinsLeft / coinsIn(wave));
      ms += part * fastestMs(wave);
      coinsLeft -= coinsIn(wave);
    }
    return (long) Math.ceil(ms);
  }

  private long coinsIn(int wave) {
    return isBossWave(wave) ? payout(120 + wave * 10) : zombiesIn(wave) * payout(BEST_ZOMBIE_COINS);
  }

  private long fastestMs(int wave) {
    long shots = isBossWave(wave) ? hitsToKillBoss(wave) : zombiesIn(wave);
    return (shots - 1) * FASTEST_SHOT_MS + WAVE_BREAK_MS;
  }

  private boolean isBossWave(int wave) {
    return bossRush || wave % BOSS_WAVE_INTERVAL == 0;
  }

  private long zombiesIn(int wave) {
    long zombies = difficulty.firstWave() + (long) difficulty.addedPerWave() * (wave - 1);
    return typing ? zombies * difficulty.typingMultiplier() : zombies;
  }

  private static long hitsToKillBoss(int wave) {
    int health = 10 + (int) (wave * 1.5);
    return (health + BEST_BOSS_HIT - 1) / BEST_BOSS_HIT;
  }

  private long payout(int baseCoins) {
    return Math.round(baseCoins * PAYOUT_RATE * BEST_COIN_UPGRADE * difficulty.coinMultiplier());
  }

  /** An unknown name gets the best-paying rules, so a newer client never loses coins. */
  private static Difficulty difficultyNamed(String name) {
    if ("easy".equals(name)) return EASY;
    if ("normal".equals(name)) return NORMAL;
    return NIGHTMARE;
  }
}
