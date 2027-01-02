package com.deadkeys.service;

import com.deadkeys.catalog.MapCatalog;
import com.deadkeys.catalog.PowerupCatalog;
import com.deadkeys.catalog.UpgradeCatalog;
import com.deadkeys.catalog.CharacterCatalog;
import com.deadkeys.exception.BadRequestException;
import com.deadkeys.model.CharacterLoadout;
import com.deadkeys.model.Dtos.GuestProgressImport;
import com.deadkeys.model.Dtos.LeaderboardEntry;
import com.deadkeys.model.Dtos.RunResult;
import com.deadkeys.model.Profile;
import com.deadkeys.model.Stats;
import com.deadkeys.model.Upgrades;
import com.deadkeys.persistence.ProfileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Domain logic for a player's profile: merging finished runs (with anti-cheat
 * sanity caps), buying upgrades / maps / powerups, and the once-per-week rename.
 * Keeps the web layer thin and all rules in one place.
 *
 * <p>Every change takes the account, not a loaded profile, so its checks always run
 * against the locked, current row (see {@link ProfileStore#updateProfile}).
 */
@Service
public class ProfileService {
  /** The signed-in account, exactly as the verified auth token describes it. */
  public record Account(String uid, String name, String email) {}

  public record ProfileBootstrap(Profile profile, boolean created, boolean imported) {}

  public record AppliedRun(Profile profile, boolean isHighScore) {}

  public record ClaimedReward(Profile profile, int coins) {}

  private static final Logger log = LoggerFactory.getLogger(ProfileService.class);
  private static final long USERNAME_COOLDOWN_MS = 7L * 24 * 60 * 60 * 1000; // once per week
  private static final long REWARD_COOLDOWN_MS = 20_000; // limit rewarded-ad spam

  // Anti-cheat: clamp a submitted run to plausible maxima before it is stored,
  // so a spoofed request can't inject an impossible score/coin haul.
  private static final int MAX_SCORE = 5_000_000;
  private static final int MAX_WAVE = 1_000;
  private static final int MAX_WPM = 400;
  private static final long MAX_SURVIVAL_MS = 6L * 60 * 60 * 1000; // 6 hours
  private static final int MAX_KILLS = 200_000;
  private static final int MAX_BOSSES = 5_000;
  private static final int MAX_STREAK = 200_000;
  // About 26 hours of 100 WPM boss rush, the best-paying mode, without buying any
  // maps or gear. A lower limit protects little: 430,000 already buys all of them.
  private static final int MAX_IMPORTED_COINS = 1_000_000;
  private static final int MAX_IMPORTED_COINS_EARNED = 10_000_000; // a lifetime record, not spendable
  private static final int MAX_IMPORTED_GAMES = 100_000;
  private static final int MAX_IMPORTED_KILLS = 20_000_000;
  private static final int MAX_IMPORTED_BOSSES = 500_000;
  private static final int MAX_IMPORTED_POWERUPS = 1_000;

  // Playing time an account can save up while away, for earning run coins. It covers the
  // fastest possible MAX_RUN_COINS run, so no single run is cut by it.
  private static final long MAX_SAVED_RUN_TIME_MS = 90L * 60 * 1000;
  // A repeat comes right after the original, so a short memory is enough.
  private static final int REMEMBERED_RUNS = 10;
  private static final int MAX_RUN_ID_LENGTH = 64;

  private final ProfileStore store;
  private final String grantUser;
  private final int grantCoins;
  private final int rewardCoins;
  private final LongSupplier clock;

  // @Autowired tells Spring which constructor to use; the other one is for tests.
  @Autowired
  public ProfileService(
      ProfileStore store,
      @Value("${deadkeys.grantUser:}") String grantUser,
      @Value("${deadkeys.grantCoins:30000}") int grantCoins,
      @Value("${deadkeys.rewardCoins:50}") int rewardCoins) {
    this(store, grantUser, grantCoins, rewardCoins, System::currentTimeMillis);
  }

  ProfileService(ProfileStore store, String grantUser, int grantCoins, int rewardCoins, LongSupplier clock) {
    this.store = store;
    this.grantUser = grantUser;
    this.grantCoins = grantCoins;
    this.rewardCoins = rewardCoins;
    this.clock = clock;
  }

  /** The current account's profile (created on first sign-in), grant applied. */
  public Profile getOrCreate(Account account) {
    return bootstrapProfile(account, null).profile();
  }

  /**
   * Load the account and optionally transfer local guest progress. The transfer
   * is accepted only when this same request creates the server profile, so an
   * existing account can never absorb unrelated device-local guest data.
   */
  public ProfileBootstrap bootstrapProfile(Account account, GuestProgressImport guest) {
    ProfileStore.EnsuredProfile ensured = ensureProfile(account);
    boolean importsGuest = ensured.created() && guest != null;
    Profile profile = ensured.profile();
    // Most loads change nothing, so only take the row lock when there is something to
    // save. This copy was read without the lock: it decides, but is never written back.
    if (bringUpToDate(profile, account) || importsGuest) {
      profile = store.updateProfile(account.uid(), latest -> {
        bringUpToDate(latest, account);
        if (importsGuest) mergeGuestProgress(latest, guest);
        return latest;
      });
    }
    return new ProfileBootstrap(profile, ensured.created(), importsGuest);
  }

  /** Apply a change to the account's current profile as one atomic step. */
  private <T> T update(Account account, Function<Profile, T> change) {
    ensureProfile(account);
    return store.updateProfile(account.uid(), profile -> {
      bringUpToDate(profile, account);
      return change.apply(profile);
    });
  }

  private ProfileStore.EnsuredProfile ensureProfile(Account account) {
    return store.ensureProfile(account.uid(), account.name(), account.email());
  }

  /** Backfills, email sync and the one-time grant. Reports whether anything changed. */
  private boolean bringUpToDate(Profile profile, Account account) {
    boolean changed = normalizeProfile(profile);
    // Keep the account email in sync with the verified token claim. This also
    // backfills profiles created before we captured it. Email is auth-controlled,
    // so it's only ever set from the token, never by the player.
    String email = account.email();
    if (email != null && !email.isBlank() && !email.equalsIgnoreCase(profile.email)) {
      profile.email = email;
      changed = true;
    }
    if (!profile.granted) {
      maybeGrant(profile);
      changed = changed || profile.granted;
    }
    return changed;
  }

  private void mergeGuestProgress(Profile profile, GuestProgressImport guest) {
    mergeImportedStats(profile.stats, guest.stats());
    mergeImportedStats(profile.riddleStats, guest.riddleStats());
    profile.riddleStats.highestWpm = 0;

    if (guest.upgrades() != null) {
      for (UpgradeCatalog.Def def : UpgradeCatalog.DEFS) {
        int imported = clampInt(guest.upgrades().get(def.key()), def.maxLevel());
        profile.upgrades.set(def.key(), Math.max(profile.upgrades.get(def.key()), imported));
      }
    }
    profile.upgradeGames = Math.max(
        profile.upgradeGames,
        clampInt(guest.upgradeGames(), UpgradeCatalog.LIFESPAN));

    if (guest.powerups() != null) {
      for (PowerupCatalog.Def def : PowerupCatalog.DEFS) {
        int imported = clampInt(guest.powerups().getOrDefault(def.key(), 0), MAX_IMPORTED_POWERUPS);
        if (imported > 0) {
          profile.powerups.put(
              def.key(),
              cappedAdd(profile.powerups.getOrDefault(def.key(), 0), imported, Integer.MAX_VALUE));
        }
      }
    }

    if (guest.maps() != null) {
      for (String mapId : guest.maps()) {
        if (MapCatalog.find(mapId) != null && !profile.maps.contains(mapId)) profile.maps.add(mapId);
      }
    }
    if (guest.cosmetics() != null) {
      for (String key : guest.cosmetics()) {
        if (CharacterCatalog.find(key) != null && !profile.cosmetics.contains(key)) profile.cosmetics.add(key);
      }
    }

    applyImportedCharacter(profile, guest.character());
    profile.guestProgressImported = true;
    log.info("guest progress imported uid={} games={} coins={} maps={} cosmetics={}",
        profile.guestId, profile.stats.gamesPlayed, profile.stats.totalCoins,
        profile.maps.size(), profile.cosmetics.size());
  }

  /**
   * Merge a finished (or abandoned) run into the profile + leaderboard. Sending the same
   * run again changes nothing.
   */
  public AppliedRun applyRun(Account account, RunResult run) {
    String runId = identify(run);
    RunResult plausible = clamp(run);
    return update(account, profile -> {
      if (profile.recentRunIds.contains(runId)) {
        log.info("repeated run ignored uid={}", profile.guestId);
        return new AppliedRun(profile, isBestRun(profile, plausible));
      }
      rememberRun(profile, runId);
      RunResult safe = plausible.withCoins(payForRun(profile, plausible));
      return new AppliedRun(profile, applyRun(profile, safe, plausible.coins()));
    });
  }

  /** The client's id for the run. Older clients send none, so their run is named by its contents. */
  private static String identify(RunResult run) {
    String id = run.runId();
    if (id != null && !id.isBlank() && id.length() <= MAX_RUN_ID_LENGTH) return id;
    return UUID.nameUUIDFromBytes(run.toString().getBytes(StandardCharsets.UTF_8)).toString();
  }

  private static void rememberRun(Profile profile, String runId) {
    profile.recentRunIds.add(runId);
    while (profile.recentRunIds.size() > REMEMBERED_RUNS) profile.recentRunIds.remove(0);
  }

  private static boolean isBestRun(Profile profile, RunResult run) {
    return run.score() > 0 && run.score() == recordsFor(profile, run).bestScore;
  }

  private static Stats recordsFor(Profile profile, RunResult run) {
    return run.riddle() ? profile.riddleStats : profile.stats;
  }

  /**
   * Decide how many of the claimed coins to pay, and use up the real time needed to earn
   * them. A made-up run can claim any length, but an account only gets 24 hours a day.
   */
  private int payForRun(Profile profile, RunResult run) {
    long now = clock.getAsLong();
    long usedUntil = Math.max(profile.runTimeUsedUntil, now - MAX_SAVED_RUN_TIME_MS);
    RunEarnings earnings = new RunEarnings(run);
    int coins = Math.min(run.coins(), earnings.mostCoins(now - usedUntil));
    profile.runTimeUsedUntil = usedUntil + earnings.fastestMsToEarn(coins);
    return coins;
  }

  private boolean applyRun(Profile profile, RunResult safe, int claimedCoins) {
    Stats recordStats = recordsFor(profile, safe);
    boolean isHighScore = safe.score() > recordStats.bestScore && safe.score() > 0;
    mergeStats(recordStats, safe);
    // Coins are one shared wallet even though the record panels are separate.
    if (safe.riddle()) profile.stats.totalCoins += safe.coins();
    consumeUpgradeLife(profile);
    // One leaderboard row per player — only updated on a new personal best.
    store.upsertLeaderboard(profile.guestId, new LeaderboardEntry(
        null, profile.name, safe.score(), safe.wave(), safe.wpm(),
        safe.accuracy(), safe.mode(), safe.difficulty(), safe.riddle(), safe.style(), 0));
    log.info("run applied uid={} score={} wave={} kills={} coins+={} claimed={} highScore={}",
        profile.guestId, safe.score(), safe.wave(), safe.kills(), safe.coins(), claimedCoins, isHighScore);
    return isHighScore;
  }

  /** Grant the rewarded-ad bonus (coins for watching an optional ad). */
  public ClaimedReward claimReward(Account account) {
    return update(account, profile -> new ClaimedReward(profile, claimReward(profile)));
  }

  private int claimReward(Profile profile) {
    long now = System.currentTimeMillis();
    if (now - profile.lastRewardAt < REWARD_COOLDOWN_MS) {
      throw new BadRequestException("Reward not ready yet — play another match first.");
    }
    profile.lastRewardAt = now;
    profile.stats.totalCoins += rewardCoins;
    log.info("reward claimed uid={} coins+={}", profile.guestId, rewardCoins);
    return rewardCoins;
  }

  private static RunResult clamp(RunResult r) {
    int wpm = r.riddle() ? 0 : clampInt(r.wpm(), MAX_WPM);
    return new RunResult(
        clampInt(r.score(), MAX_SCORE),
        clampInt(r.wave(), MAX_WAVE),
        wpm,
        Math.max(0, Math.min(100, r.accuracy())),
        Math.max(0, Math.min(MAX_SURVIVAL_MS, r.survivalMs())),
        clampInt(r.kills(), MAX_KILLS),
        clampInt(r.bossesDefeated(), MAX_BOSSES),
        clampInt(r.streak(), MAX_STREAK),
        Math.max(0, r.coins()), // limited by payForRun
        r.mode(), r.difficulty(), r.riddle(), r.style(), r.runId());
  }

  private static int clampInt(int v, int max) {
    return Math.max(0, Math.min(max, v));
  }

  private static int cappedAdd(int current, int added, int max) {
    return (int) Math.min(max, (long) Math.max(0, current) + Math.max(0, added));
  }

  private static void mergeImportedStats(Stats target, Stats imported) {
    if (imported == null) return;
    int importedBestScore = clampInt(imported.bestScore, MAX_SCORE);
    if (importedBestScore > target.bestScore || (importedBestScore == target.bestScore && target.bestMode.isBlank())) {
      target.bestMode = normalizeBestMode(imported.bestMode);
    }
    target.bestScore = Math.max(target.bestScore, importedBestScore);
    target.longestSurvivalMs = Math.max(
        target.longestSurvivalMs,
        Math.max(0, Math.min(MAX_SURVIVAL_MS, imported.longestSurvivalMs)));
    target.highestWpm = Math.max(target.highestWpm, clampInt(imported.highestWpm, MAX_WPM));
    target.bestAccuracy = Math.max(target.bestAccuracy, Math.max(0, Math.min(100, imported.bestAccuracy)));
    target.totalKills = cappedAdd(
        target.totalKills,
        clampInt(imported.totalKills, MAX_IMPORTED_KILLS),
        Integer.MAX_VALUE);
    target.bossesDefeated = cappedAdd(
        target.bossesDefeated,
        clampInt(imported.bossesDefeated, MAX_IMPORTED_BOSSES),
        Integer.MAX_VALUE);
    target.longestStreak = Math.max(target.longestStreak, clampInt(imported.longestStreak, MAX_STREAK));
    target.coinsEarned = cappedAdd(
        target.coinsEarned,
        clampInt(imported.coinsEarned, MAX_IMPORTED_COINS_EARNED),
        Integer.MAX_VALUE);
    target.totalCoins = cappedAdd(
        target.totalCoins,
        clampInt(imported.totalCoins, MAX_IMPORTED_COINS),
        Integer.MAX_VALUE);
    target.gamesPlayed = cappedAdd(
        target.gamesPlayed,
        clampInt(imported.gamesPlayed, MAX_IMPORTED_GAMES),
        Integer.MAX_VALUE);

  }

  private static void applyImportedCharacter(Profile profile, CharacterLoadout imported) {
    if (imported == null) return;
    if (CharacterCatalog.SKIN_TONES.contains(imported.skinTone)) profile.character.skinTone = imported.skinTone;
    if (CharacterCatalog.HAIR_STYLES.contains(imported.hair)) profile.character.hair = imported.hair;
    if (CharacterCatalog.HAIR_COLORS.contains(imported.hairColor)) profile.character.hairColor = imported.hairColor;
    if (CharacterCatalog.EXPRESSIONS.contains(imported.expression)) profile.character.expression = imported.expression;
    CharacterCatalog.Def outfit = CharacterCatalog.find(imported.outfit);
    if (outfit != null
        && CharacterCatalog.OUTFIT.equals(outfit.slot())
        && profile.cosmetics.contains(imported.outfit)) {
      profile.character.outfit = imported.outfit;
    }
    CharacterCatalog.Def accessory = CharacterCatalog.find(imported.accessory);
    if (accessory != null
        && CharacterCatalog.ACCESSORY.equals(accessory.slot())
        && profile.cosmetics.contains(imported.accessory)) {
      profile.character.accessory = imported.accessory;
    }
  }

  private static void mergeStats(Stats stats, RunResult run) {
    if (run.score() > stats.bestScore || (run.score() == stats.bestScore && stats.bestMode.isBlank())) {
      stats.bestMode = normalizeBestMode(run.style());
    }
    stats.bestScore = Math.max(stats.bestScore, run.score());
    stats.longestSurvivalMs = Math.max(stats.longestSurvivalMs, run.survivalMs());
    stats.highestWpm = Math.max(stats.highestWpm, run.wpm());
    stats.bestAccuracy = Math.max(stats.bestAccuracy, run.accuracy());
    stats.totalKills += run.kills();
    stats.bossesDefeated += run.bossesDefeated();
    stats.longestStreak = Math.max(stats.longestStreak, run.streak());
    stats.coinsEarned += run.coins();
    stats.totalCoins += run.coins();
    stats.gamesPlayed += 1;
  }

  private static String normalizeBestMode(String style) {
    if (style == null) return "";
    return switch (style) {
      case "typing", "riddles", "math", "trivia" -> style;
      default -> "";
    };
  }

  /** Each finished/abandoned run consumes one game of the upgrade lifespan. */
  private static void consumeUpgradeLife(Profile profile) {
    if (profile.upgradeGames <= 0) return;
    profile.upgradeGames -= 1;
    if (profile.upgradeGames <= 0) profile.upgrades = new Upgrades();
  }

  /** Buy one level of an upgrade. */
  public Profile buyUpgrade(Account account, String key) {
    if (key == null || key.isBlank()) throw new BadRequestException("upgrade key is required");
    UpgradeCatalog.Def def = UpgradeCatalog.find(key);
    if (def == null) throw new BadRequestException("unknown upgrade key: " + key);
    return update(account, profile -> {
      buyUpgrade(profile, def);
      return profile;
    });
  }

  private static void buyUpgrade(Profile profile, UpgradeCatalog.Def def) {
    String key = def.key();
    int currentLevel = profile.upgrades.get(key);
    int costLevel = Math.min(currentLevel, def.maxLevel() - 1);
    int cost = UpgradeCatalog.cost(def, costLevel);
    spendCoins(profile, cost);

    if (currentLevel < def.maxLevel()) {
      profile.upgrades.set(key, currentLevel + 1);
    }
    profile.upgradeGames += UpgradeCatalog.LIFESPAN;
    log.info("upgrade bought uid={} key={} strength={} games={} cost={}",
        profile.guestId, key, profile.upgrades.get(key), profile.upgradeGames, cost);
  }

  /** Update the display name. Limited to once per week per account. */
  public Profile setName(Account account, String name) {
    return update(account, profile -> {
      setName(profile, name);
      return profile;
    });
  }

  private void setName(Profile profile, String name) {
    long now = System.currentTimeMillis();
    if (profile.usernameChangedAt > 0 && now - profile.usernameChangedAt < USERNAME_COOLDOWN_MS) {
      long days = Math.max(1, (USERNAME_COOLDOWN_MS - (now - profile.usernameChangedAt)) / (24L * 60 * 60 * 1000));
      throw new BadRequestException("You can change your username again in about " + days + " day(s).");
    }
    // Display names must be unique (case-insensitive) so leaderboard entries are
    // distinguishable. Recasing/keeping your own name doesn't count as taken.
    if (store.isNameTaken(name, profile.guestId)) {
      throw new BadRequestException("That username is already taken — please pick another.");
    }
    profile.name = name;
    profile.usernameChangedAt = now;
    maybeGrant(profile);
  }

  /** Buy a map theme. */
  public Profile buyMap(Account account, String mapId) {
    MapCatalog.Def def = MapCatalog.find(mapId);
    if (def == null) throw new BadRequestException("unknown map");
    return update(account, profile -> {
      if (profile.maps.contains(mapId)) return profile; // already owned — no-op
      spendCoins(profile, def.cost());
      profile.maps.add(mapId);
      log.info("map bought uid={} map={} cost={}", profile.guestId, mapId, def.cost());
      return profile;
    });
  }

  private static void spendCoins(Profile profile, int cost) {
    if (profile.stats.totalCoins < cost) throw new BadRequestException("not enough coins");
    profile.stats.totalCoins -= cost;
  }

  /** Buy a permanent outfit or accessory. */
  public Profile buyCosmetic(Account account, String key) {
    CharacterCatalog.Def def = CharacterCatalog.find(key);
    if (def == null) throw new BadRequestException("unknown cosmetic");
    return update(account, profile -> {
      if (profile.cosmetics.contains(key)) return profile; // already owned — no-op
      spendCoins(profile, def.cost());
      profile.cosmetics.add(key);
      log.info("cosmetic bought uid={} key={} cost={}", profile.guestId, key, def.cost());
      return profile;
    });
  }

  /** Equip a complete validated survivor appearance. */
  public Profile equipCharacter(
      Account account,
      String skinTone,
      String hair,
      String hairColor,
      String expression,
      String outfit,
      String accessory) {
    if (!CharacterCatalog.SKIN_TONES.contains(skinTone)) throw new BadRequestException("unknown skin tone");
    if (!CharacterCatalog.HAIR_STYLES.contains(hair)) throw new BadRequestException("unknown hair style");
    if (!CharacterCatalog.HAIR_COLORS.contains(hairColor)) throw new BadRequestException("unknown hair color");
    String safeExpression = expression == null ? "last-light" : expression;
    if (!CharacterCatalog.EXPRESSIONS.contains(safeExpression)) throw new BadRequestException("unknown expression");

    CharacterCatalog.Def outfitDef = CharacterCatalog.find(outfit);
    if (outfitDef == null || !CharacterCatalog.OUTFIT.equals(outfitDef.slot())) {
      throw new BadRequestException("unknown outfit");
    }
    CharacterCatalog.Def accessoryDef = CharacterCatalog.find(accessory);
    if (accessoryDef == null || !CharacterCatalog.ACCESSORY.equals(accessoryDef.slot())) {
      throw new BadRequestException("unknown accessory");
    }
    return update(account, profile -> {
      if (!ownsCosmetic(profile, outfitDef) || !ownsCosmetic(profile, accessoryDef)) {
        throw new BadRequestException("cosmetic is not owned");
      }
      profile.character.skinTone = skinTone;
      profile.character.hair = hair;
      profile.character.hairColor = hairColor;
      profile.character.expression = safeExpression;
      profile.character.outfit = outfit;
      profile.character.accessory = accessory;
      log.info("character equipped uid={} outfit={} accessory={}", profile.guestId, outfit, accessory);
      return profile;
    });
  }

  private static boolean ownsCosmetic(Profile profile, CharacterCatalog.Def def) {
    return def.cost() == 0 || profile.cosmetics.contains(def.key());
  }

  /** Buy one charge of a consumable powerup. */
  public Profile buyPowerup(Account account, String key) {
    PowerupCatalog.Def def = PowerupCatalog.find(key);
    if (def == null) throw new BadRequestException("unknown powerup");
    return update(account, profile -> {
      spendCoins(profile, def.cost());
      profile.powerups.merge(key, 1, Integer::sum);
      log.info("powerup bought uid={} key={} cost={}", profile.guestId, key, def.cost());
      return profile;
    });
  }

  /** Add coins from a completed coin-pack purchase (called after payment). */
  public Profile grantCoins(String uid, int coins) {
    return store.updateProfile(uid, profile -> {
      profile.stats.totalCoins += coins;
      log.info("coins granted uid={} coins+={}", uid, coins);
      return profile;
    });
  }

  /** Spend one charge of a consumable powerup (used in-game). No-op if none owned. */
  public Profile usePowerup(Account account, String key) {
    return update(account, profile -> {
      int have = profile.powerups.getOrDefault(key, 0);
      if (have > 0) profile.powerups.put(key, have - 1);
      return profile;
    });
  }

  /**
   * Apply the one-time owner coin grant. Matches the configured name, or grants
   * to every account once when DEADKEYS_GRANT_USER is "*" (handy for local/dev
   * testing where you don't want to match an exact username).
   */
  private void maybeGrant(Profile profile) {
    if (profile.granted) return;
    if (grantUser == null || grantUser.isBlank()) return;
    if (!"*".equals(grantUser) && !grantUser.equalsIgnoreCase(profile.name)) return;
    profile.stats.totalCoins += grantCoins;
    profile.granted = true;
  }

  /** Backfill fields for profiles saved before newer profile features existed. */
  private static boolean normalizeProfile(Profile profile) {
    boolean changed = false;
    if (profile.stats == null) {
      profile.stats = new Stats();
      changed = true;
    }
    if (profile.riddleStats == null) {
      profile.riddleStats = new Stats();
      changed = true;
    }
    if (profile.riddleStats.highestWpm != 0) {
      profile.riddleStats.highestWpm = 0;
      changed = true;
    }
    if (profile.stats.bestMode == null) {
      profile.stats.bestMode = "";
      changed = true;
    }
    if (profile.riddleStats.bestMode == null) {
      profile.riddleStats.bestMode = "";
      changed = true;
    }
    if (profile.upgrades == null) {
      profile.upgrades = new Upgrades();
      changed = true;
    }
    if (profile.powerups == null) {
      profile.powerups = new LinkedHashMap<>();
      changed = true;
    }
    if (profile.recentRunIds == null) {
      profile.recentRunIds = new ArrayList<>();
      changed = true;
    }
    if (profile.maps == null) {
      profile.maps = new ArrayList<>();
      changed = true;
    }
    if (!profile.maps.contains("graveyard")) {
      profile.maps.add("graveyard");
      changed = true;
    }
    if (profile.cosmetics == null) {
      profile.cosmetics = new ArrayList<>();
      changed = true;
    }
    if (profile.cosmetics.removeIf(key -> CharacterCatalog.find(key) == null)) {
      changed = true;
    }
    for (String key : CharacterCatalog.DEFAULT_OWNED) {
      if (!profile.cosmetics.contains(key)) {
        profile.cosmetics.add(key);
        changed = true;
      }
    }
    if (profile.character == null) {
      profile.character = new CharacterLoadout();
      changed = true;
    }
    if (!CharacterCatalog.SKIN_TONES.contains(profile.character.skinTone)) {
      profile.character.skinTone = "warm";
      changed = true;
    }
    if (!CharacterCatalog.HAIR_STYLES.contains(profile.character.hair)) {
      profile.character.hair = "buzz";
      changed = true;
    }
    if (!CharacterCatalog.HAIR_COLORS.contains(profile.character.hairColor)) {
      profile.character.hairColor = "charcoal";
      changed = true;
    }
    if (!CharacterCatalog.EXPRESSIONS.contains(profile.character.expression)) {
      profile.character.expression = "last-light";
      changed = true;
    }
    CharacterCatalog.Def outfit = CharacterCatalog.find(profile.character.outfit);
    if (outfit == null
        || !CharacterCatalog.OUTFIT.equals(outfit.slot())
        || !profile.cosmetics.contains(profile.character.outfit)) {
      profile.character.outfit = "outfit-field";
      changed = true;
    }
    CharacterCatalog.Def accessory = CharacterCatalog.find(profile.character.accessory);
    if (accessory == null
        || !CharacterCatalog.ACCESSORY.equals(accessory.slot())
        || !profile.cosmetics.contains(profile.character.accessory)) {
      profile.character.accessory = "accessory-none";
      changed = true;
    }
    return changed;
  }
}
