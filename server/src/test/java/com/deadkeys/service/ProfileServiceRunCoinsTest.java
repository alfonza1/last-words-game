package com.deadkeys.service;

import com.deadkeys.model.Dtos.RunResult;
import com.deadkeys.model.Profile;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A run may only pay what the game could have paid for it, and only once. */
class ProfileServiceRunCoinsTest {
  private static final int FAKED_COINS = 1_000_000;
  private static final long HOUR_MS = Duration.ofHours(1).toMillis();
  private static final long SIX_HOURS_MS = 6 * HOUR_MS;

  private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
  private ProfileService service;
  private Profile profile;
  private ProfileService.Account account;
  private int runsSubmitted;

  @BeforeEach
  void setup() {
    profile = new Profile("uid-1", "tester");
    service = new ProfileService(StoredProfile.storeHolding(profile), "", 0, 50, now::get);
    account = StoredProfile.accountOf(profile);
  }

  // --- honest players ----------------------------------------------------------

  /**
   * Runs recorded from the real client engine, played by simulated typists (40 to 300
   * WPM) and solvers with every upgrade: the richest play the game allows.
   */
  @ParameterizedTest
  @CsvFileSource(resources = "/engine-runs.csv", useHeadersInDisplayName = true, numLinesToSkip = 1)
  void everyRunTheGameCanProduceKeepsAllItsCoins(
      String mode, String difficulty, String style, int wave, long survivalMs, int kills, int bosses, int coins) {
    submit(new RunResult(1_000, wave, 90, 97, survivalMs, kills, bosses, 10, coins,
        mode, difficulty, !style.equals("typing"), style, nextRunId()));

    assertEquals(coins, profile.stats.totalCoins);
  }

  @Test
  void twoDevicesPlayingTheSameAccountAllDayKeepAllTheirCoins() {
    // 150 WPM on Nightmare, as recorded in engine-runs.csv, on both devices at once.
    long survivalMs = 2_948_600;
    int coins = 35_454;
    int runs = 24;
    for (int i = 0; i < runs; i++) {
      now.addAndGet(survivalMs);
      submit(run("survival", "nightmare", 50, survivalMs, coins));
      submit(run("survival", "nightmare", 50, survivalMs, coins));
    }

    assertEquals(2 * runs * coins, profile.stats.totalCoins);
  }

  @Test
  void quickRestartsKeepTheirCoins() {
    for (int i = 0; i < 200; i++) {
      now.addAndGet(2_500);
      submit(run("bossrush", "normal", 1, 2_000, 103));
    }

    assertEquals(200 * 103, profile.stats.totalCoins);
  }

  @Test
  void aRunSentByAnOlderClientStillCounts() throws Exception {
    RunResult sent = new ObjectMapper().readValue("""
        {"score":300,"wave":3,"wpm":42,"accuracy":96.5,"survivalMs":60000.25,"kills":5,"bossesDefeated":0,
         "streak":4,"coins":33,"mode":"survival","difficulty":"normal","riddle":false,"style":"typing"}""",
        RunResult.class);

    submit(sent);

    assertEquals(33, profile.stats.totalCoins);
    assertEquals(1, profile.stats.gamesPlayed);
  }

  // --- faked coins ---------------------------------------------------------------

  @ParameterizedTest
  @CsvSource({
      // One wave: 10 easy, 6 normal or 8 nightmare zombies paying 11, 14 or 23 at best, or one boss.
      "survival, easy,      1,    60000,    110",
      "survival, normal,    1,    60000,    84",
      "survival, nightmare, 1,    60000,    184",
      "bossrush, normal,    1,    60000,    103",
      // Ten waves: 160 zombies and the bosses of waves 5 and 10.
      "survival, nightmare, 10,   600000,   4173",
      // No wave was reached, so nothing was killed.
      "survival, nightmare, 0,    21600000, 0",
      // Six hours could pay more than any person can earn.
      "survival, nightmare, 1000, 21600000, 250000",
      "made-up,  made-up,   1000, 21600000, 250000",
  })
  void aFakedCoinCountIsCutToWhatTheRunCouldEarn(
      String mode, String difficulty, int wave, long survivalMs, int most) {
    submit(run(mode, difficulty, wave, survivalMs, FAKED_COINS));

    assertEquals(most, profile.stats.totalCoins);
    assertEquals(most, profile.stats.coinsEarned);
  }

  @ParameterizedTest
  @CsvSource({"survival, nightmare", "survival, easy", "bossrush, normal"})
  void aFakedWaveCannotBeReachedInAMinute(String mode, String difficulty) {
    submit(run(mode, difficulty, 1_000, 60_000, FAKED_COINS));

    int coins = profile.stats.totalCoins;
    assertTrue(coins > 0 && coins < 8_000, coins + " coins for one minute");
  }

  @Test
  void aNegativeCoinCountTakesNothing() {
    profile.stats.totalCoins = 100;

    submit(run("survival", "easy", 3, 60_000, -50));

    assertEquals(100, profile.stats.totalCoins);
  }

  @Test
  void aFloodOfFakedRunsIsLimitedByRealTime() {
    for (int i = 0; i < 500; i++) submit(run("survival", "nightmare", 1_000, SIX_HOURS_MS, FAKED_COINS));
    int inOneBurst = profile.stats.totalCoins;
    for (int i = 0; i < 500; i++) submit(run("bossrush", "normal", 1, 60_000, FAKED_COINS));

    assertTrue(inOneBurst <= 1_000_000, inOneBurst + " coins from one burst");
    assertEquals(inOneBurst, profile.stats.totalCoins, "no playing time is left to pay for more runs");

    now.addAndGet(HOUR_MS);
    for (int i = 0; i < 500; i++) submit(run("survival", "nightmare", 1_000, SIX_HOURS_MS, FAKED_COINS));
    int inTheNextHour = profile.stats.totalCoins - inOneBurst;
    assertTrue(inTheNextHour > 0, "playing time comes back");
    assertTrue(inTheNextHour <= 500_000, inTheNextHour + " coins in an hour");
  }

  // --- repeated submissions --------------------------------------------------------

  @Test
  void theSameRunIsCreditedOnceEvenIfItsNumbersChange() {
    profile.upgradeGames = 5;
    service.applyRun(account, run("survival", "easy", 3, 60_000, 40, "run-a"));
    service.applyRun(account, run("survival", "easy", 3, 60_000, 40, "run-a"));
    service.applyRun(account, run("survival", "easy", 4, 61_000, 50, "run-a"));

    assertEquals(40, profile.stats.totalCoins);
    assertEquals(1, profile.stats.gamesPlayed);
    assertEquals(4, profile.upgradeGames);
  }

  @Test
  void repeatingAHighScoreRunStillReportsTheHighScore() {
    assertTrue(service.applyRun(account, run("survival", "easy", 3, 60_000, 40, "run-a")).isHighScore());
    assertTrue(service.applyRun(account, run("survival", "easy", 3, 60_000, 40, "run-a")).isHighScore());
  }

  @Test
  void anOlderClientRepeatingARunIsCreditedOnce() {
    service.applyRun(account, run("survival", "easy", 3, 60_000, 40, null));
    service.applyRun(account, run("survival", "easy", 3, 60_000, 40, null));
    assertEquals(40, profile.stats.totalCoins);

    service.applyRun(account, run("survival", "easy", 3, 60_016, 40, null));
    assertEquals(80, profile.stats.totalCoins, "a different run still counts");
  }

  @Test
  void equalRunsWithDifferentIdsBothCount() {
    service.applyRun(account, run("survival", "easy", 3, 60_000, 40, "run-a"));
    service.applyRun(account, run("survival", "easy", 3, 60_000, 40, "run-b"));

    assertEquals(80, profile.stats.totalCoins);
  }

  @Test
  void rememberedRunsStayFewAndShort() throws Exception {
    for (int i = 0; i < 100; i++) {
      service.applyRun(account, run("survival", "easy", 3, 60_000, 1, i + "x".repeat(5_000)));
    }

    assertEquals(100, profile.stats.gamesPlayed);
    assertTrue(new ObjectMapper().writeValueAsString(profile).length() < 5_000);
  }

  // --- helpers ------------------------------------------------------------------

  private void submit(RunResult run) {
    service.applyRun(account, run);
  }

  private String nextRunId() {
    return "run-" + runsSubmitted++;
  }

  private RunResult run(String mode, String difficulty, int wave, long survivalMs, int coins) {
    return run(mode, difficulty, wave, survivalMs, coins, nextRunId());
  }

  private static RunResult run(
      String mode, String difficulty, int wave, long survivalMs, int coins, String runId) {
    return new RunResult(
        300, wave, 42, 96.5, survivalMs, 5, 0, 4, coins, mode, difficulty, false, "typing", runId);
  }
}
