package com.deadkeys.controller;

import com.deadkeys.exception.BadRequestException;
import com.deadkeys.model.Dtos.GuestProgressImport;
import com.deadkeys.model.Dtos.RunResult;
import com.deadkeys.model.Profile;
import com.deadkeys.model.Stats;
import com.deadkeys.persistence.ProfileStore;
import com.deadkeys.persistence.repository.ProfileRepository;
import com.deadkeys.security.FirebaseAuthFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Simultaneous requests for one account must behave as if they ran one after the
 * other: no purchase, coin or finished run may be overwritten by another request.
 * Runs against a real (in-memory) database because the guarantee lives in its
 * transactions, and through the controller because that is what players hit.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:concurrencytest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "sentry.dsn="
})
class ConcurrentProfileUpdateTest {
  /** Each round races a fresh account, so a lost update cannot hide behind lucky timing. */
  private static final int ROUNDS = 10;
  private static final int SIMULTANEOUS_REQUESTS = 8;
  private static final int GRENADE_COST = 120;
  private static final int REWARD_COINS = 50;
  private static final String EMAIL = "player@example.com";

  @Autowired private ApiController controller;
  @Autowired private ProfileStore store;
  @Autowired private ProfileRepository savedProfiles;

  private final ExecutorService requests = Executors.newCachedThreadPool();
  private String uid;

  @BeforeEach
  void newAccount() {
    uid = "uid-" + UUID.randomUUID();
  }

  @AfterEach
  void stopRequests() {
    requests.shutdownNow();
  }

  @RepeatedTest(ROUNDS)
  void everySimultaneousPurchaseIsChargedAndDelivered() throws Exception {
    signInWithCoins(SIMULTANEOUS_REQUESTS * GRENADE_COST);

    List<Exception> failures = runTogether(Collections.nCopies(SIMULTANEOUS_REQUESTS, this::buyGrenade));

    assertEquals(List.of(), failures);
    assertEquals(SIMULTANEOUS_REQUESTS, saved().powerups.get("grenade"));
    assertEquals(0, saved().stats.totalCoins);
  }

  @RepeatedTest(ROUNDS)
  void theSameCoinsCannotBeSpentTwice() throws Exception {
    signInWithCoins(GRENADE_COST);

    List<Exception> failures = runTogether(Collections.nCopies(SIMULTANEOUS_REQUESTS, this::buyGrenade));

    assertEquals(SIMULTANEOUS_REQUESTS - 1, failures.size(), "only one purchase was affordable");
    failures.forEach(failure -> assertInstanceOf(BadRequestException.class, failure));
    assertEquals(1, saved().powerups.get("grenade"));
    assertEquals(0, saved().stats.totalCoins);
  }

  @RepeatedTest(ROUNDS)
  void aFinishedRunAndAPurchaseBothSurvive() throws Exception {
    signInWithCoins(GRENADE_COST);

    List<Exception> failures = runTogether(List.of(this::buyGrenade, () -> finishRun(70)));

    assertEquals(List.of(), failures);
    assertEquals(1, saved().powerups.get("grenade"));
    assertEquals(1, saved().stats.gamesPlayed);
    assertEquals(70, saved().stats.totalCoins);
  }

  @RepeatedTest(ROUNDS)
  void theSameRunSentSeveralTimesAtOnceIsCreditedOnce() throws Exception {
    signInWithCoins(0);

    List<Exception> failures = runTogether(
        Collections.nCopies(SIMULTANEOUS_REQUESTS, () -> finishRun(70, "one-run")));

    assertEquals(List.of(), failures);
    assertEquals(70, saved().stats.totalCoins);
    assertEquals(1, saved().stats.gamesPlayed);
  }

  @RepeatedTest(ROUNDS)
  void everyKindOfProfileWriteSurvivesTheOthers() throws Exception {
    int startingCoins = 20_000;
    signInWithCoins(startingCoins);
    controller.buyPowerup(request(), Map.of("key", "freeze"));
    String newName = "p" + uid.substring(uid.length() - 12);
    String newEmail = "new-" + EMAIL;

    List<Exception> failures = runTogether(List.of(
        () -> controller.buyUpgrade(request(), Map.of("key", "startShield")),
        () -> controller.buyMap(request(), Map.of("mapId", "city")),
        () -> controller.buyCosmetic(request(), Map.of("key", "outfit-neon")),
        this::buyGrenade,
        () -> controller.usePowerup(request(), Map.of("key", "freeze")),
        () -> controller.claimReward(request()),
        () -> controller.setName(request(), Map.of("name", newName)),
        () -> controller.equipCharacter(request(), Map.of(
            "skinTone", "deep", "hair", "mohawk", "hairColor", "cyan", "expression", "blood-rush",
            "outfit", "outfit-field", "accessory", "accessory-none")),
        () -> finishRun(70)));
    controller.getProfile(request(newEmail));

    assertEquals(List.of(), failures);
    Profile saved = saved();
    assertEquals(1, saved.upgrades.startShield);
    assertTrue(saved.maps.contains("city"));
    assertTrue(saved.cosmetics.contains("outfit-neon"));
    assertEquals(1, saved.powerups.get("grenade"));
    assertEquals(0, saved.powerups.get("freeze"));
    assertEquals(newName, saved.name);
    assertEquals(newEmail, saved.email);
    assertEquals("mohawk", saved.character.hair);
    assertEquals(1, saved.stats.gamesPlayed);
    int spent = 180 + 400 + 350 + 2_600 + GRENADE_COST; // freeze, shield, city, neon, grenade
    assertEquals(startingCoins - spent + REWARD_COINS + 70, saved.stats.totalCoins);
  }

  @RepeatedTest(ROUNDS)
  void syncingAChangedEmailKeepsASimultaneousPurchase() throws Exception {
    signInWithCoins(GRENADE_COST);

    List<Exception> failures = runTogether(List.of(
        this::buyGrenade,
        () -> controller.getProfile(request("changed@example.com"))));

    assertEquals(List.of(), failures);
    assertEquals(1, saved().powerups.get("grenade"));
    assertEquals(0, saved().stats.totalCoins);
  }

  @RepeatedTest(ROUNDS)
  void simultaneousRewardClaimsPayOnce() throws Exception {
    signInWithCoins(0);

    List<Exception> failures = runTogether(
        Collections.nCopies(SIMULTANEOUS_REQUESTS, () -> controller.claimReward(request())));

    assertEquals(SIMULTANEOUS_REQUESTS - 1, failures.size(), "the cooldown allows one claim");
    assertEquals(REWARD_COINS, saved().stats.totalCoins);
  }

  @RepeatedTest(ROUNDS)
  void simultaneousFirstSignInsCreateOneAccountAndImportGuestProgressOnce() throws Exception {
    List<Object> imported = Collections.synchronizedList(new ArrayList<>());

    List<Exception> failures = runTogether(Collections.nCopies(SIMULTANEOUS_REQUESTS, () -> {
      Map<?, ?> body = (Map<?, ?>) controller.bootstrapProfile(request(), guestWithCoins(275));
      if (Boolean.TRUE.equals(body.get("imported"))) imported.add(body);
      return body;
    }));

    assertEquals(List.of(), failures);
    assertEquals(1, imported.size());
    assertEquals(275, saved().stats.totalCoins);
  }

  @Test
  void anAccountWithoutAnEmailCanSignInAndBuy() {
    controller.bootstrapProfile(request(null), guestWithCoins(GRENADE_COST));

    controller.buyPowerup(request(null), Map.of("key", "grenade"));

    assertNull(saved().email);
    assertEquals(1, saved().powerups.get("grenade"));
  }

  @Test
  void aProfileSavedByAnOlderVersionKeepsItsProgress() {
    savedProfiles.insert(uid, "veteran", null, """
        {"guestId":"%s","name":"veteran","stats":{"bestScore":900,"totalCoins":500,"missedWords":{"wold":1}},
         "maps":["city"],"powerups":{"grenade":2}}""".formatted(uid));

    controller.buyPowerup(request(), Map.of("key", "grenade"));

    assertEquals("veteran", saved().name);
    assertEquals(EMAIL, saved().email);
    assertEquals(900, saved().stats.bestScore);
    assertEquals(500 - GRENADE_COST, saved().stats.totalCoins);
    assertEquals(3, saved().powerups.get("grenade"));
    assertTrue(saved().maps.containsAll(List.of("city", "graveyard")));
  }

  // --- requests --------------------------------------------------------------

  private void signInWithCoins(int coins) {
    controller.bootstrapProfile(request(), guestWithCoins(coins));
  }

  private Object buyGrenade() {
    return controller.buyPowerup(request(), Map.of("key", "grenade"));
  }

  private Object finishRun(int coins) {
    return finishRun(coins, UUID.randomUUID().toString());
  }

  private Object finishRun(int coins, String runId) {
    return controller.submitRun(request(), new RunResult(
        300, 3, 42, 96.5, 60_000, 5, 0, 4, coins, "survival", "normal", false, "typing", runId));
  }

  private MockHttpServletRequest request() {
    return request(EMAIL);
  }

  private MockHttpServletRequest request(String email) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setAttribute(FirebaseAuthFilter.UID_ATTR, uid);
    request.setAttribute(FirebaseAuthFilter.NAME_ATTR, "tester");
    request.setAttribute(FirebaseAuthFilter.EMAIL_ATTR, email);
    return request;
  }

  private Profile saved() {
    return store.findProfile(uid);
  }

  private static GuestProgressImport guestWithCoins(int coins) {
    Stats stats = new Stats();
    stats.totalCoins = coins;
    return new GuestProgressImport(stats, null, null, 0, null, null, null, null);
  }

  /** Releases every call at the same instant and returns the exceptions they threw. */
  private List<Exception> runTogether(List<Callable<Object>> calls) throws Exception {
    CyclicBarrier start = new CyclicBarrier(calls.size());
    List<Future<Object>> running = new ArrayList<>();
    for (Callable<Object> call : calls) {
      running.add(requests.submit(() -> {
        start.await(10, TimeUnit.SECONDS);
        return call.call();
      }));
    }
    List<Exception> failures = new ArrayList<>();
    for (Future<Object> result : running) {
      try {
        result.get(30, TimeUnit.SECONDS);
      } catch (ExecutionException e) {
        failures.add((Exception) e.getCause());
      }
    }
    return failures;
  }
}
