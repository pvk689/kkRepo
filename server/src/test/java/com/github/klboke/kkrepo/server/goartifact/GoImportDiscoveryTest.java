package com.github.klboke.kkrepo.server.goartifact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GoImportDiscoveryTest {
  private static final URI FROM = URI.create("https://h.example/x?go-get=1");
  private static final long DEADLINE = System.nanoTime() + 60_000_000_000L;

  private static GoImportDiscovery.MetaImport mi(String prefix, String vcs, String repo) {
    return new GoImportDiscovery.MetaImport(prefix, vcs, repo, "");
  }

  @Test
  void parsesMetaTagsLikeTheGoCommand() {
    String html = """
        <!DOCTYPE html>
        <html><HEAD>
        <!-- <meta name="go-import" content="commented.example/x git https://c.example/x"> -->
        <META NAME="go-import" CONTENT="a.example/x git https://g.example/x.git">
        <meta content='b.example/y   git
            https://g.example/y'  name='go-import' />
        <meta name=go-import content="c.example/z mod https://proxy.example">
        <meta name="go-import" content="d.example/q git https://g.example/q?a=1&amp;b=2 sub/dir">
        <meta name="go-import" content="too few">
        <meta name="Go-Import" content="e.example/e git https://g.example/e">
        <meta name="go-source" content="a.example/x _ _ _">
        </head>
        <meta name="go-import" content="after.example/head git https://g.example/h">
        <body><meta name="go-import" content="body.example/b git https://g.example/b"></body></html>
        """;
    assertEquals(List.of(
        mi("a.example/x", "git", "https://g.example/x.git"),
        mi("b.example/y", "git", "https://g.example/y"),
        new GoImportDiscovery.MetaImport("d.example/q", "git", "https://g.example/q?a=1&b=2", "sub/dir")),
        GoImportDiscovery.parseMetaGoImports(html));
    // Parsing stops at <body> even without a head.
    assertEquals(List.of(), GoImportDiscovery.parseMetaGoImports(
        "<body><meta name=\"go-import\" content=\"x.example/a git https://x\">"));
    assertEquals(List.of(mi("x.example/a", "git", "https://x")), GoImportDiscovery.parseMetaGoImports(
        "<meta name=\"go-import\" content=\"x.example/a git https://x\"><bo"));
  }

  @Test
  void matchesTheImportPath() throws Exception {
    List<GoImportDiscovery.MetaImport> imports = List.of(
        mi("h.example/other", "git", "https://g/o"),
        mi("h.example/x", "git", "https://g/x"),
        mi("h.example/xy", "git", "https://g/xy"));
    assertEquals(imports.get(1), GoImportDiscovery.matchGoImport(imports, "h.example/x/sub/v2", FROM));
    GoImportDiscovery.Failed none = assertThrows(GoImportDiscovery.Failed.class,
        () -> GoImportDiscovery.matchGoImport(imports, "h.example/z", FROM));
    assertTrue(none.getMessage().contains("meta tag h.example/x did not match import path h.example/z"), none.getMessage());
    GoImportDiscovery.Failed multiple = assertThrows(GoImportDiscovery.Failed.class,
        () -> GoImportDiscovery.matchGoImport(List.of(mi("h.example/x", "git", "a"), mi("h.example/x/sub", "git", "b")),
            "h.example/x/sub", FROM));
    assertTrue(multiple.getMessage().contains("multiple meta tags"), multiple.getMessage());
    // A "mod" entry is dropped (direct mode), so the git entry is the only match.
    assertEquals(List.of(mi("h.example/x", "git", "https://g/x")), GoImportDiscovery.parseMetaGoImports(
        "<meta name=\"go-import\" content=\"h.example/x mod https://p\">"
            + "<meta name=\"go-import\" content=\"h.example/x git https://g/x\">"));
  }

  @Test
  void knownHostsAndGitPathElement() {
    assertEquals(new GoImportDiscovery.Static("github.com/Owner/repo", "https://github.com/Owner/repo", false),
        GoImportDiscovery.fromVcsPaths("github.com/Owner/repo/sub/v2"));
    assertEquals(new GoImportDiscovery.Static("bitbucket.org/o/r", "https://bitbucket.org/o/r", false),
        GoImportDiscovery.fromVcsPaths("bitbucket.org/o/r"));
    assertEquals(new GoImportDiscovery.Static("git.apache.org/thrift.git", "https://git.apache.org/thrift.git", false),
        GoImportDiscovery.fromVcsPaths("git.apache.org/thrift.git/lib/go"));
    assertEquals(new GoImportDiscovery.Static("git.openstack.org/a/b", "https://git.openstack.org/a/b", false),
        GoImportDiscovery.fromVcsPaths("git.openstack.org/a/b/c"));
    assertThrows(GoPrivateModuleService.NotFound.class, () -> GoImportDiscovery.fromVcsPaths("github.com/owner"));
    assertThrows(GoPrivateModuleService.NotFound.class, () -> GoImportDiscovery.fromVcsPaths("github.com/owner/repo.git"));
    assertThrows(GoPrivateModuleService.NotFound.class, () -> GoImportDiscovery.fromVcsPaths("chiselapp.com/user/a/repository/b"));
    // Any host: the path up to a .git element is the repository, reached without the suffix.
    assertEquals(new GoImportDiscovery.Static("git.example.com/group/repo.git", "git.example.com/group/repo", true),
        GoImportDiscovery.fromVcsPaths("git.example.com/group/repo.git/sub/v2"));
    // Leftmost-first like Go's regexp: with two .git elements the later one wins.
    assertEquals(new GoImportDiscovery.Static("git.example.com/a.git/b.git", "git.example.com/a.git/b", true),
        GoImportDiscovery.fromVcsPaths("git.example.com/a.git/b.git/c"));
    assertEquals(new GoImportDiscovery.Static("git.example.com:8443/~u/r.git", "git.example.com:8443/~u/r", true),
        GoImportDiscovery.fromVcsPaths("git.example.com:8443/~u/r.git"));
    GoPrivateModuleService.NotFound hg = assertThrows(GoPrivateModuleService.NotFound.class,
        () -> GoImportDiscovery.fromVcsPaths("hg.example.com/r.hg/x"));
    assertTrue(hg.getMessage().contains("only git"), hg.getMessage());
    assertNull(GoImportDiscovery.fromVcsPaths("gitlab.example.com/a/b/c"));
    assertNull(GoImportDiscovery.fromVcsPaths("githubxcom/a/b"));
  }

  @Test
  void discoversAndVerifiesNonAuthoritativeTags() throws Exception {
    try (GoGetTestServer server = new GoGetTestServer()) {
      server.meta("vanity.example/lib", "vanity.example/lib git https://git.example/team/lib");
      server.meta("vanity.example/lib/sub", "vanity.example/lib git https://git.example/team/lib");
      GoImportDiscovery d = server.discovery(null);
      assertEquals(new GoImportDiscovery.RepoRoot("vanity.example/lib", "https://git.example/team/lib", ""),
          d.discover("vanity.example/lib/sub", DEADLINE));
      assertEquals(List.of("vanity.example/lib/sub?go-get=1", "vanity.example/lib?go-get=1"),
          server.requests.stream().map(GoGetTestServer.Request::target).toList());

      // The prefix's own page disagrees: not trusted.
      server.meta("evil.example/a/b", "evil.example/a git https://attacker.example/x");
      server.meta("evil.example/a", "evil.example/a git https://evil.example/a");
      assertThrows(GoImportDiscovery.Failed.class, () -> d.discover("evil.example/a/b", DEADLINE));

      // Non-git vcs: a clear error, no fallback.
      server.meta("hg.example/r", "hg.example/r hg https://hg.example/r");
      GoPrivateModuleService.NotFound hg = assertThrows(GoPrivateModuleService.NotFound.class,
          () -> d.discover("hg.example/r", DEADLINE));
      assertTrue(hg.getMessage().contains("only git"), hg.getMessage());

      server.meta("file.example/r", "file.example/r git file:///etc");
      assertThrows(GoImportDiscovery.Failed.class, () -> d.discover("file.example/r", DEADLINE));
      assertThrows(GoImportDiscovery.Failed.class, () -> d.discover("missing.example/r", DEADLINE));
      assertThrows(GoImportDiscovery.Failed.class, () -> d.discover("nodot/r", DEADLINE));
    }
  }

  @Test
  void followsRedirectsOnTheSameSchemeAndSendsTokenOnlyToItsHosts() throws Exception {
    try (GoGetTestServer server = new GoGetTestServer()) {
      server.pages.put("git.example/a/b", new GoGetTestServer.Page(302, "", "http://other.example/a/b?go-get=1"));
      server.meta("other.example/a/b", "git.example/a/b git https://git.example/a/b.git");
      server.pages.put("git.example/a/c", new GoGetTestServer.Page(301, "", "ftp://git.example/a/c"));
      GoImportDiscovery d = server.discovery(new GoImportDiscovery.Credentials("ci", "TOK", Set.of("git.example")));
      assertEquals(new GoImportDiscovery.RepoRoot("git.example/a/b", "https://git.example/a/b.git", ""),
          d.discover("git.example/a/b", DEADLINE));
      String basic = "Basic " + Base64.getEncoder().encodeToString("ci:TOK".getBytes());
      assertEquals(List.of(new GoGetTestServer.Request("git.example/a/b?go-get=1", basic),
          new GoGetTestServer.Request("other.example/a/b?go-get=1", null)), server.requests);
      assertThrows(GoImportDiscovery.Failed.class, () -> d.discover("git.example/a/c", DEADLINE));
    }
  }
}
