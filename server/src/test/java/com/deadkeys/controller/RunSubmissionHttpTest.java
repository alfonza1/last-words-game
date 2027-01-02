package com.deadkeys.controller;

import com.deadkeys.persistence.ProfileStore;
import com.deadkeys.persistence.repository.ProfileRepository;
import com.deadkeys.security.FirebaseTokenVerifier;
import com.deadkeys.security.FirebaseTokenVerifier.FirebaseUser;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/** Finished runs sent over HTTP exactly as the browser sends them, saved in a real database. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:runsubmissiontest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "sentry.dsn="
})
class RunSubmissionHttpTest {
  private static final String TOKEN = "player-token";

  @Autowired private TestRestTemplate http;
  @Autowired private ProfileStore store;
  @Autowired private ProfileRepository savedProfiles;
  @MockBean private FirebaseTokenVerifier verifier;
  private String uid;

  @BeforeEach
  void signIn() {
    uid = "uid-" + UUID.randomUUID();
    when(verifier.verify(TOKEN)).thenReturn(new FirebaseUser(uid, "tester", "player@example.com"));
  }

  @Test
  void aRunFromAnOlderClientIsPaidOnceOnAnOlderProfile() {
    savedProfiles.insert(uid, "veteran", null, """
        {"guestId":"%s","name":"veteran","stats":{"totalCoins":500},"recentRunIds":null}""".formatted(uid));

    submit(run(33, ""));
    JsonNode repeated = submit(run(33, ""));

    assertEquals(533, repeated.at("/profile/stats/totalCoins").asInt());
    assertEquals(533, store.findProfile(uid).stats.totalCoins);
    assertEquals(1, store.findProfile(uid).stats.gamesPlayed);
  }

  @Test
  void aFakedRunIsLimitedAndCannotBeSentAgain() {
    String faked = run(1_000_000, ",\"runId\":\"run-a\"");

    submit(faked);
    submit(faked);

    int threeNormalWaves = (6 + 8 + 10) * 14;
    assertEquals(threeNormalWaves, store.findProfile(uid).stats.totalCoins);
  }

  private static String run(int coins, String extraFields) {
    return """
        {"score":300.5,"wave":3,"wpm":42,"accuracy":96.5,"survivalMs":60000.25,"kills":5,"bossesDefeated":0,
         "streak":4,"coins":%d,"mode":"survival","difficulty":"normal","riddle":false,"style":"typing"%s}"""
        .formatted(coins, extraFields);
  }

  private JsonNode submit(String run) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.setBearerAuth(TOKEN);
    ResponseEntity<JsonNode> response =
        http.postForEntity("/api/profile/run", new HttpEntity<>(run, headers), JsonNode.class);
    assertEquals(HttpStatus.OK, response.getStatusCode());
    return response.getBody();
  }
}
