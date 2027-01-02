package com.deadkeys.service;

import com.deadkeys.model.Profile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProfileServiceUpgradeTest {
  private ProfileService service;
  private Profile profile;
  private ProfileService.Account account;

  @BeforeEach
  void setup() {
    profile = new Profile("uid-1", "tester");
    profile.stats.totalCoins = 20_000;
    service = new ProfileService(StoredProfile.storeHolding(profile), "", 0, 50);
    account = StoredProfile.accountOf(profile);
  }

  @Test
  void eachPurchaseAddsFiveGames() {
    service.buyUpgrade(account, "startShield");
    service.buyUpgrade(account, "slowWaves");

    assertEquals(10, profile.upgradeGames);
    assertEquals(1, profile.upgrades.startShield);
    assertEquals(1, profile.upgrades.slowWaves);
  }

  @Test
  void cappedUpgradeCanBeRenewedForMoreGames() {
    service.buyUpgrade(account, "startShield");
    service.buyUpgrade(account, "startShield");
    service.buyUpgrade(account, "startShield");
    service.buyUpgrade(account, "startShield");

    assertEquals(3, profile.upgrades.startShield);
    assertEquals(20, profile.upgradeGames);
  }
}
