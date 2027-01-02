package com.deadkeys.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/** Request/response DTOs. */
public final class Dtos {
  private Dtos() {}

  public record Guest(String id, String name) {}

  public record LeaderboardEntry(
      String id, String name, int score, int wave, int wpm,
      double accuracy, String mode, String difficulty, boolean riddle, String style, long at) {}

  /**
   * A finished run submitted by the client (mirrors RunResult + mode/difficulty).
   * {@code runId} names the run so sending it twice counts once; it is null from
   * clients loaded before it existed.
   */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record RunResult(
      int score, int wave, int wpm, double accuracy, long survivalMs,
      int kills, int bossesDefeated, int streak, int coins,
      String mode, String difficulty, boolean riddle, String style, String runId) {

    public RunResult withCoins(int creditedCoins) {
      return new RunResult(
          score, wave, wpm, accuracy, survivalMs, kills, bossesDefeated, streak, creditedCoins,
          mode, difficulty, riddle, style, runId);
    }
  }

  /** Locally stored progress offered once when a guest signs into an account. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record GuestProgressImport(
      Stats stats,
      Stats riddleStats,
      Upgrades upgrades,
      int upgradeGames,
      Map<String, Integer> powerups,
      List<String> maps,
      List<String> cosmetics,
      CharacterLoadout character) {}
}
