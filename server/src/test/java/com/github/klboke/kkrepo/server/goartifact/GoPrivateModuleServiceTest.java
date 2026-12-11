package com.github.klboke.kkrepo.server.goartifact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class GoPrivateModuleServiceTest {
  private static final String P = "git.example.com/*\ngithub.com/acme/*, example.com/exact";

  @Test
  void matchesGlobAndExact() {
    assertTrue(GoPrivateModuleService.matchesPatterns(P, "git.example.com/brodev/consul"));
    assertTrue(GoPrivateModuleService.matchesPatterns(P, "github.com/acme/mgo/v2"));
    assertTrue(GoPrivateModuleService.matchesPatterns(P, "example.com/exact/sub"));
  }

  @Test
  void rejectsOthers() {
    assertFalse(GoPrivateModuleService.matchesPatterns(P, "github.com/other/x"));
    assertFalse(GoPrivateModuleService.matchesPatterns(P, "git.example.comx/a"));
    assertFalse(GoPrivateModuleService.matchesPatterns(null, "a/b"));
  }

  @Test
  void hostsDropPortAndWildcards() {
    assertEquals(Set.of("git.example.com", "github.com", "example.com"),
        GoPrivateModuleService.hosts(P + "\ngit.example.com:2222/x/*\n*/any"));
  }

  @Test
  void explainsCommonGitFailures() {
    assertEquals("SSH key rejected by the git host",
        GoPrivateModuleService.explain("git@h: Permission denied (publickey)."));
    assertEquals("SSH host key not trusted (check Trusted SSH host keys)",
        GoPrivateModuleService.explain("Host key verification failed."));
    assertEquals("HTTPS credentials missing or rejected",
        GoPrivateModuleService.explain("fatal: could not read Username for 'https://h': terminal prompts disabled"));
    assertEquals("HTTPS credentials missing or rejected",
        GoPrivateModuleService.explain("reading https://h/x?go-get=1: 403 Forbidden"));
    assertNull(GoPrivateModuleService.explain("unknown revision v1.401.0"));
    assertNull(GoPrivateModuleService.explain("unknown revision v0.9.9"));
  }
}
