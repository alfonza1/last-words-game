package com.deadkeys.service;

import com.deadkeys.model.Profile;
import com.deadkeys.persistence.ProfileStore;

import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A mocked store that already holds one account, for testing the rules without a database. */
final class StoredProfile {
  private StoredProfile() {}

  static ProfileService.Account accountOf(Profile profile) {
    return new ProfileService.Account(profile.guestId, profile.name, profile.email);
  }

  static ProfileStore storeHolding(Profile profile) {
    ProfileStore store = mock(ProfileStore.class);
    when(store.ensureProfile(eq(profile.guestId), any(), any()))
        .thenReturn(new ProfileStore.EnsuredProfile(profile, false));
    when(store.updateProfile(eq(profile.guestId), any()))
        .thenAnswer(call -> call.<Function<Profile, ?>>getArgument(1).apply(profile));
    return store;
  }
}
