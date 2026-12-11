package com.github.klboke.kkrepo.server.goartifact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class GoModuleRulesTest {
  @Test
  void semverCanonicalAndCompare() {
    assertEquals("v1.0.0", GoModuleRules.canonical("v1"));
    assertEquals("v1.2.0", GoModuleRules.canonical("v1.2"));
    assertEquals("v1.2.3-pre", GoModuleRules.canonical("v1.2.3-pre+meta"));
    assertEquals("", GoModuleRules.canonical("1.2.3"));
    assertEquals("", GoModuleRules.canonical("v1.2-pre"));
    assertEquals("", GoModuleRules.canonical("v01.2.3"));
    assertTrue(GoModuleRules.compare("v1.10.0", "v1.9.0") > 0);
    assertTrue(GoModuleRules.compare("v1.0.0-alpha", "v1.0.0") < 0);
    assertTrue(GoModuleRules.compare("v1.0.0-alpha.2", "v1.0.0-alpha.10") < 0);
    assertTrue(GoModuleRules.compare("v1.0.0-1", "v1.0.0-a") < 0);
    assertEquals(0, GoModuleRules.compare("v1.2.3+a", "v1.2.3"));
    assertTrue(GoModuleRules.compare("bad", "v0.0.1") < 0);
  }

  @Test
  void pseudoVersions() {
    Instant t = Instant.parse("2024-03-04T05:06:07Z");
    assertEquals("v0.0.0-20240304050607-abcdefabcdef", GoModuleRules.pseudoVersion("", "", t, "abcdefabcdef"));
    assertEquals("v2.0.0-20240304050607-abcdefabcdef", GoModuleRules.pseudoVersion("v2", "", t, "abcdefabcdef"));
    assertEquals("v1.2.4-0.20240304050607-abcdefabcdef", GoModuleRules.pseudoVersion("", "v1.2.3", t, "abcdefabcdef"));
    assertEquals("v1.2.10-0.20240304050607-abcdefabcdef", GoModuleRules.pseudoVersion("", "v1.2.9", t, "abcdefabcdef"));
    assertEquals("v1.2.3-rc.1.0.20240304050607-abcdefabcdef",
        GoModuleRules.pseudoVersion("", "v1.2.3-rc.1", t, "abcdefabcdef"));
    assertEquals("", GoModuleRules.pseudoBase("v0.0.0-20240304050607-abcdefabcdef"));
    assertEquals("v1.2.9", GoModuleRules.pseudoBase("v1.2.10-0.20240304050607-abcdefabcdef"));
    assertEquals("v1.2.3-rc.1", GoModuleRules.pseudoBase("v1.2.3-rc.1.0.20240304050607-abcdefabcdef"));
    assertEquals(t, GoModuleRules.pseudoTime("v1.2.4-0.20240304050607-abcdefabcdef"));
    assertEquals("abcdefabcdef", GoModuleRules.parsePseudo("v1.2.4-0.20240304050607-abcdefabcdef+incompatible").rev());
    assertTrue(GoModuleRules.isPseudoVersion("v2.0.1-0.20240304050607-abcdefabcdef+incompatible"));
    assertFalse(GoModuleRules.isPseudoVersion("v1.2.3-rc.1"));
  }

  @Test
  void modulePathsAndMajors() {
    assertEquals(new GoModuleRules.SplitPath("a.io/x", "/v2", true), GoModuleRules.splitPathVersion("a.io/x/v2"));
    assertEquals(new GoModuleRules.SplitPath("a.io/x", "", true), GoModuleRules.splitPathVersion("a.io/x"));
    assertFalse(GoModuleRules.splitPathVersion("a.io/x/v1").ok());
    assertEquals(new GoModuleRules.SplitPath("gopkg.in/yaml", ".v3", true), GoModuleRules.splitPathVersion("gopkg.in/yaml.v3"));
    assertTrue(GoModuleRules.matchPathMajor("v2.1.0", "/v2"));
    assertTrue(GoModuleRules.matchPathMajor("v2.1.0+incompatible", ""));
    assertFalse(GoModuleRules.matchPathMajor("v2.1.0", ""));
    assertTrue(GoModuleRules.isMajor("github.com/hashicorp/consul", ""));
    assertFalse(GoModuleRules.isMajor("a.io/x/v2", ""));
    assertTrue(GoModuleRules.isMajor("other.io/fork/v2", "/v2"));
  }

  @Test
  void goModParsing() {
    byte[] mod = "// c\nmodule  \"a.io/x\" // comment\n\ngo 1.24.1\n".getBytes(StandardCharsets.UTF_8);
    assertEquals("a.io/x", GoModuleRules.modulePath(mod));
    assertTrue(GoModuleRules.declaresGo124(mod));
    assertEquals("b.io/y", GoModuleRules.modulePath("module b.io/y\n".getBytes(StandardCharsets.UTF_8)));
    assertEquals("", GoModuleRules.modulePath("modulex b.io/y\n".getBytes(StandardCharsets.UTF_8)));
    assertFalse(GoModuleRules.declaresGo124("module a\ngo 1.23\n".getBytes(StandardCharsets.UTF_8)));
    assertFalse(GoModuleRules.declaresGo124("module a\n".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void retractDirectives() {
    String mod = """
        module a.io/x

        go 1.21

        retract v1.0.1 // published by mistake
        retract [v1.1.0, v1.1.9]
        retract "v1.3.0"
        retract (
            v1.4.0
            [v0.1.0, v0.2.0] // range in a block
            not-a-version
            [v0.5.0 v0.6.0]
        )
        require (
            b.io/y v1.0.0
        )
        retract v2.0.0+incompatible
        """;
    List<GoModuleRules.Retraction> r = GoModuleRules.retractions(mod.getBytes(StandardCharsets.UTF_8));
    assertEquals(List.of(new GoModuleRules.Retraction("v1.0.1", "v1.0.1"),
        new GoModuleRules.Retraction("v1.1.0", "v1.1.9"),
        new GoModuleRules.Retraction("v1.3.0", "v1.3.0"),
        new GoModuleRules.Retraction("v1.4.0", "v1.4.0"),
        new GoModuleRules.Retraction("v0.1.0", "v0.2.0"),
        new GoModuleRules.Retraction("v2.0.0+incompatible", "v2.0.0+incompatible")), r);
    assertTrue(GoModuleRules.isRetracted(r, "v1.1.5"));
    assertTrue(GoModuleRules.isRetracted(r, "v1.1.9"));
    assertTrue(GoModuleRules.isRetracted(r, "v0.1.5-0.20240101000000-abcdefabcdef"));
    assertFalse(GoModuleRules.isRetracted(r, "v1.2.0"));
    assertFalse(GoModuleRules.isRetracted(r, "v1.1.10"));
    assertTrue(GoModuleRules.isRetracted(r, "v2.0.0+incompatible"));
    assertEquals(List.of(), GoModuleRules.retractions("module a\n/* no */\nretract v1.0.0\n".getBytes(StandardCharsets.UTF_8)));
    assertEquals(List.of(), GoModuleRules.retractions(null));
  }

  @Test
  void zipFileRules() {
    assertTrue(GoModuleRules.isVendoredPackage("vendor/x/y.go", false));
    assertFalse(GoModuleRules.isVendoredPackage("vendor/modules.txt", false));
    assertTrue(GoModuleRules.isVendoredPackage("vendor/modules.txt", true));
    assertTrue(GoModuleRules.isVendoredPackage("pkg/vendor/vendor.go", false));
    assertFalse(GoModuleRules.isVendoredPackage("pkg/vendor/vendor.go", true));
    assertTrue(GoModuleRules.isVendoredPackage("pkg/vendor/x/x.go", true));
    assertNull(GoModuleRules.checkFilePath("a/b c/.hidden/x.go"));
    assertNotNull(GoModuleRules.checkFilePath("a/con.txt"));
    assertNotNull(GoModuleRules.checkFilePath("a/b*.go"));
    assertNotNull(GoModuleRules.checkFilePath("a/b./c"));
  }
}
