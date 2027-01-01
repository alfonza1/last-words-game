package com.deadkeys.persistence;

import com.deadkeys.persistence.entity.ProfileEntity;
import com.deadkeys.persistence.repository.ProfileRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

/** Removes retired weak-word maps from profile JSON already stored in the database. */
@Component
public class LegacyProfileDataCleaner implements ApplicationRunner {
  private static final Logger log = LoggerFactory.getLogger(LegacyProfileDataCleaner.class);

  private final ProfileRepository profiles;
  private final ObjectMapper mapper;
  private final TransactionOperations transactions;
  /**
   * One-time data migration — OFF by default so it never scans the whole profile
   * table on each Cloud Run cold start (that cost grows with the user count).
   * To run it once, set DEADKEYS_LEGACY_CLEANUP_ENABLED=true, deploy, let it run,
   * then turn it back off. The {@code missedWords} field it strips is already
   * ignored on read, so leaving it disabled is harmless.
   */
  private final boolean enabled;

  public LegacyProfileDataCleaner(
      ProfileRepository profiles,
      ObjectMapper mapper,
      TransactionOperations transactions,
      @Value("${deadkeys.legacyCleanup.enabled:false}") boolean enabled) {
    this.profiles = profiles;
    this.mapper = mapper;
    this.transactions = transactions;
    this.enabled = enabled;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (!enabled) return;
    int cleaned = 0;
    for (ProfileEntity entity : profiles.findAll()) {
      if (removeWeakWords(mapper, entity.json) == null) continue;
      if (Boolean.TRUE.equals(transactions.execute(status -> cleanLatest(entity.id)))) cleaned++;
    }
    if (cleaned > 0) log.info("removed legacy weak-word data from {} profiles", cleaned);
  }

  /** Re-reads the row under its lock: players may have saved progress since the scan. */
  private boolean cleanLatest(String id) {
    ProfileEntity latest = profiles.findByIdForUpdate(id).orElse(null);
    if (latest == null) return false;
    String updated = removeWeakWords(mapper, latest.json);
    if (updated == null) return false;
    latest.json = updated;
    profiles.save(latest);
    return true;
  }

  static String removeWeakWords(ObjectMapper mapper, String json) {
    if (json == null || json.isBlank()) return null;
    try {
      JsonNode root = mapper.readTree(json);
      if (!(root instanceof ObjectNode object)) return null;
      boolean changed = removeFromStats(object.get("stats"));
      changed = removeFromStats(object.get("riddleStats")) || changed;
      return changed ? mapper.writeValueAsString(object) : null;
    } catch (Exception ex) {
      throw new IllegalStateException("could not clean legacy profile data", ex);
    }
  }

  private static boolean removeFromStats(JsonNode stats) {
    return stats instanceof ObjectNode object && object.remove("missedWords") != null;
  }
}
