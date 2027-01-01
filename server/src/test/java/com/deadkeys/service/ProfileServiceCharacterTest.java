package com.deadkeys.service;

import com.deadkeys.exception.BadRequestException;
import com.deadkeys.model.Profile;
import com.deadkeys.persistence.ProfileStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

class ProfileServiceCharacterTest {
  private ProfileStore store;
  private ProfileService service;
  private Profile profile;
  private ProfileService.Account account;

  @BeforeEach
  void setup() {
    profile = new Profile("uid-1", "tester");
    profile.stats.totalCoins = 4_000;
    store = StoredProfile.storeHolding(profile);
    service = new ProfileService(store, "", 0, 50);
    account = StoredProfile.accountOf(profile);
  }

  @Test
  void buyingCosmeticDeductsCoinsAndAddsOwnership() {
    service.buyCosmetic(account, "outfit-neon"); // costs 2600

    assertEquals(1_400, profile.stats.totalCoins);
    assertTrue(profile.cosmetics.contains("outfit-neon"));
    verify(store).updateProfile(eq("uid-1"), any());
  }

  @Test
  void newProfilesDefaultToBuzzHair() {
    assertEquals("buzz", profile.character.hair);
    assertEquals("last-light", profile.character.expression);
  }

  @Test
  void freeMeteorStarterCanBeEquippedWithoutProfileBackfill() {
    service.equipCharacter(account, "warm", "buzz", "charcoal", "star-ready", "outfit-orbit-cadet", "accessory-none");

    assertEquals("star-ready", profile.character.expression);
    assertEquals("outfit-orbit-cadet", profile.character.outfit);
    verify(store).updateProfile(eq("uid-1"), any());
  }

  @Test
  void meteorManiaDefaultFaceAndAlienSkinCanBeEquipped() {
    // Regression: the Meteor Mania default face ("first-light") and the family
    // "alien" skin were missing from the server catalog, so equipping any outfit
    // in Meteor Mania failed with "unknown expression".
    service.equipCharacter(account, "alien", "buzz", "charcoal", "first-light", "outfit-orbit-cadet", "accessory-none");

    assertEquals("alien", profile.character.skinTone);
    assertEquals("first-light", profile.character.expression);
    assertEquals("outfit-orbit-cadet", profile.character.outfit);
    verify(store).updateProfile(eq("uid-1"), any());
  }

  @Test
  void signalHoodieMustBePurchased() {
    service.buyCosmetic(account, "outfit-hoodie");

    assertEquals(3_200, profile.stats.totalCoins);
    assertTrue(profile.cosmetics.contains("outfit-hoodie"));
    verify(store).updateProfile(eq("uid-1"), any());
  }

  @Test
  void ownedCosmeticsCanBeEquippedWithFreeAppearanceChoices() {
    profile.cosmetics.add("outfit-neon");
    profile.cosmetics.add("accessory-goggles");

    service.equipCharacter(account, "deep", "mohawk", "cyan", "blood-rush", "outfit-neon", "accessory-goggles");

    assertEquals("deep", profile.character.skinTone);
    assertEquals("mohawk", profile.character.hair);
    assertEquals("cyan", profile.character.hairColor);
    assertEquals("blood-rush", profile.character.expression);
    assertEquals("outfit-neon", profile.character.outfit);
    assertEquals("accessory-goggles", profile.character.accessory);
    verify(store).updateProfile(eq("uid-1"), any());
  }

  @Test
  void unownedCosmeticCannotBeEquipped() {
    assertThrows(
        BadRequestException.class,
        () -> service.equipCharacter(
            account, "warm", "buzz", "charcoal", "last-light", "outfit-inferno", "accessory-none"));
  }

  @Test
  void rejectsUnknownExpressions() {
    assertThrows(
        BadRequestException.class,
        () -> service.equipCharacter(
            account, "warm", "buzz", "charcoal", "possessed", "outfit-field", "accessory-none"));
  }
}
