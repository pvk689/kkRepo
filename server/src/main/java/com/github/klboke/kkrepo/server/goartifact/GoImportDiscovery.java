package com.github.klboke.kkrepo.server.goartifact;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Repository root of an import path, as cmd/go/internal/vcs RepoRootForImportPath finds it:
 * static rules of known hosts and of a {@code .git} path element, else go-get discovery
 * ({@code ?go-get=1} and the go-import meta tag). Only git repositories are supported.
 */
final class GoImportDiscovery {
  /** Import path {@code root} is the git repository {@code url}; the module tree may sit in {@code subdir}. */
  record RepoRoot(String root, String url, String subdir) {}

  record MetaImport(String prefix, String vcs, String repoRoot, String subdir) {}

  /** A static rule matched. A schemeless {@code repo} needs a scheme probe (https, then ssh). */
  record Static(String root, String repo, boolean schemeless) {}

  /** HTTPS token sent as Basic auth to {@code hosts}. */
  record Credentials(String user, String token, Set<String> hosts) {}

  /** go-get discovery gave no usable answer; the caller may try other ways. */
  static final class Failed extends IOException {
    Failed(String message) {
      super(message);
    }
  }

  private record KnownHost(String prefix, Pattern regexp, boolean noVcsSuffix) {}

  // cmd/go vcsPaths, git entries only (chiselapp.com is fossil).
  private static final List<KnownHost> KNOWN = List.of(
      new KnownHost("github.com", Pattern.compile("^(?<root>github\\.com/[\\w.\\-]+/[\\w.\\-]+)(/[\\w.\\-]+)*$"), true),
      new KnownHost("bitbucket.org",
          Pattern.compile("^(?<root>bitbucket\\.org/[\\w.\\-]+/[\\w.\\-]+)(/[\\w.\\-]+)*$"), true),
      new KnownHost("hub.jazz.net/git",
          Pattern.compile("^(?<root>hub\\.jazz\\.net/git/[a-z0-9]+/[\\w.\\-]+)(/[\\w.\\-]+)*$"), true),
      new KnownHost("git.apache.org",
          Pattern.compile("^(?<root>git\\.apache\\.org/[a-z0-9_.\\-]+\\.git)(/[\\w.\\-]+)*$"), false),
      new KnownHost("git.openstack.org",
          Pattern.compile("^(?<root>git\\.openstack\\.org/[\\w.\\-]+/[\\w.\\-]+)(\\.git)?(/[\\w.\\-]+)*$"), false));
  private static final String CHISELAPP = "chiselapp.com";
  private static final Pattern VCS_SUFFIX = Pattern.compile(
      "(?<root>(?<repo>([a-z0-9.\\-]+\\.)+[a-z0-9.\\-]+(:[0-9]+)?(/~?[\\w.\\-]+)+?)\\.(?<vcs>fossil|git|hg|svn))(/~?[\\w.\\-]+)*$");
  private static final List<String> VCS_NAMES = List.of("git", "hg", "svn", "bzr", "fossil");
  private static final int MAX_REDIRECTS = 10;
  private static final int MAX_BODY = 4 << 20;
  private static final long MAX_REQUEST_NANOS = TimeUnit.SECONDS.toNanos(30);

  private final HttpClient http;
  private final String scheme;
  private final Credentials credentials;

  GoImportDiscovery(HttpClient http, String scheme, Credentials credentials) {
    this.http = http;
    this.scheme = scheme;
    this.credentials = credentials;
  }

  static HttpClient newClient(java.net.ProxySelector proxy) {
    HttpClient.Builder b = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10));
    if (proxy != null) b.proxy(proxy);
    return b.build();
  }

  // ---- static rules (repoRootFromVCSPaths) ----

  /** The static rule for {@code path}, or null when go-get discovery is needed. */
  static Static fromVcsPaths(String path) {
    for (KnownHost k : KNOWN) {
      if (!hasPathPrefix(path, k.prefix())) continue;
      Matcher m = k.regexp().matcher(path);
      if (!m.matches()) throw new GoPrivateModuleService.NotFound("invalid " + k.prefix() + " import path \"" + path + "\"");
      String root = m.group("root");
      if (k.noVcsSuffix()) {
        for (String vcs : VCS_NAMES) {
          if (root.endsWith("." + vcs)) {
            throw new GoPrivateModuleService.NotFound("invalid version control suffix in " + k.prefix() + "/ path");
          }
        }
      }
      return new Static(root, "https://" + root, false);
    }
    if (hasPathPrefix(path, CHISELAPP)) {
      throw new GoPrivateModuleService.NotFound(path + ": fossil repositories are not supported, only git");
    }
    Matcher m = VCS_SUFFIX.matcher(path);
    if (!m.find()) return null;
    if (!m.group("vcs").equals("git")) {
      throw new GoPrivateModuleService.NotFound(path + ": " + m.group("vcs") + " repositories are not supported, only git");
    }
    return new Static(m.group("root"), m.group("repo"), true);
  }

  static boolean hasPathPrefix(String s, String prefix) {
    if (s.length() == prefix.length()) return s.equals(prefix);
    if (prefix.isEmpty()) return true;
    if (prefix.endsWith("/")) return s.startsWith(prefix);
    return s.length() > prefix.length() && s.charAt(prefix.length()) == '/' && s.startsWith(prefix);
  }

  // ---- go-get discovery (repoRootForImportDynamic) ----

  /** Root from the go-import meta tag of {@code importPath}. */
  RepoRoot discover(String importPath, long deadlineNanos) throws IOException {
    Page page = get(importPath, deadlineNanos);
    MetaImport mmi = matchGoImport(page.imports(), importPath, page.uri());
    if (!mmi.prefix().equals(importPath)) {
      // Do not trust a page about a prefix it does not serve: the prefix must say the same.
      Page root = get(mmi.prefix(), deadlineNanos);
      if (root.imports().isEmpty()) {
        throw new Failed("fetching " + mmi.prefix() + ": no go-import meta tag found in " + root.uri());
      }
      MetaImport again;
      try {
        again = matchGoImport(root.imports(), importPath, root.uri());
      } catch (Failed e) {
        again = null;
      }
      if (!mmi.equals(again)) {
        throw new Failed(page.uri() + " and " + root.uri() + " disagree about go-import for " + mmi.prefix());
      }
    }
    if (!mmi.subdir().isEmpty() && (mmi.subdir().startsWith("/") || mmi.subdir().startsWith("-"))) {
      throw new Failed(page.uri() + ": invalid subdirectory \"" + mmi.subdir() + "\"");
    }
    String invalid = invalidRepoRoot(mmi.repoRoot());
    if (invalid != null) throw new Failed(page.uri() + ": invalid repo root \"" + mmi.repoRoot() + "\": " + invalid);
    if (!mmi.vcs().equals("git")) {
      throw new GoPrivateModuleService.NotFound(page.uri() + ": go-import uses vcs \"" + mmi.vcs()
          + "\"; only git repositories are supported");
    }
    return new RepoRoot(mmi.prefix(), mmi.repoRoot(), mmi.subdir());
  }

  private static String invalidRepoRoot(String repoRoot) {
    try {
      URI u = new URI(repoRoot);
      if (u.getScheme() == null || u.getScheme().isEmpty()) return "no scheme";
      if (u.getScheme().equals("file")) return "file scheme disallowed";
      return null;
    } catch (URISyntaxException e) {
      return e.getMessage();
    }
  }

  private record Page(URI uri, List<MetaImport> imports) {}

  private Page get(String importPath, long deadlineNanos) throws IOException {
    int slash = importPath.indexOf('/');
    String host = slash < 0 ? importPath : importPath.substring(0, slash);
    String path = slash < 0 ? "/" : importPath.substring(slash);
    if (!host.contains(".")) throw new Failed("import path does not begin with hostname");
    URI uri;
    try {
      uri = new URI(scheme, host, path, "go-get=1", null);
    } catch (URISyntaxException e) {
      throw new Failed("invalid import path " + importPath + ": " + e.getMessage());
    }
    for (int hop = 0; ; hop++) {
      long left = Math.min(MAX_REQUEST_NANOS, deadlineNanos - System.nanoTime());
      if (left <= 0) throw new Failed("go-get discovery of " + importPath + " timed out");
      HttpRequest.Builder req = HttpRequest.newBuilder(uri).GET().timeout(Duration.ofNanos(left));
      if (credentials != null && credentials.hosts().contains(uri.getHost())) {
        String basic = credentials.user() + ":" + credentials.token();
        req.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(basic.getBytes(StandardCharsets.UTF_8)));
      }
      HttpResponse<InputStream> resp;
      try {
        resp = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted", e);
      } catch (IOException e) {
        throw new Failed(scheme + " fetch " + uri + ": " + e);
      }
      int status = resp.statusCode();
      byte[] body;
      try (InputStream in = resp.body()) {
        body = status >= 300 && status < 400 ? new byte[0] : in.readNBytes(MAX_BODY);
      }
      if (status >= 300 && status < 400 && resp.headers().firstValue("Location").isPresent()) {
        if (hop >= MAX_REDIRECTS) throw new Failed(uri + ": stopped after " + MAX_REDIRECTS + " redirects");
        URI next;
        try {
          next = uri.resolve(resp.headers().firstValue("Location").get());
        } catch (IllegalArgumentException e) {
          throw new Failed(uri + ": invalid redirect: " + e.getMessage());
        }
        if (!scheme.equalsIgnoreCase(next.getScheme())) {
          throw new Failed("redirected from secure URL " + uri + " to insecure URL " + next);
        }
        uri = next;
        continue;
      }
      List<MetaImport> imports = parseMetaGoImports(new String(body, StandardCharsets.UTF_8));
      if (imports.isEmpty() && (status < 200 || status >= 300)) {
        throw new Failed("reading " + uri + ": " + status);
      }
      return new Page(uri, imports);
    }
  }

  /** cmd/go matchGoImport over the non-"mod" entries. */
  static MetaImport matchGoImport(List<MetaImport> imports, String importPath, URI from) throws Failed {
    MetaImport match = null;
    List<String> mismatches = new ArrayList<>();
    for (MetaImport im : imports) {
      if (!hasPathPrefix(importPath, im.prefix())) {
        mismatches.add("meta tag " + im.prefix() + " did not match import path " + importPath);
        continue;
      }
      if (match != null) throw new Failed("parse " + from + ": multiple meta tags match import path \"" + importPath + "\"");
      match = im;
    }
    if (match == null) {
      throw new Failed("parse " + from + ": no go-import meta tags (" + String.join(", ", mismatches) + ")");
    }
    return match;
  }

  // ---- HTML (cmd/go parseMetaGoImports, module mode IgnoreMod) ----

  /**
   * go-import meta tags of the page's head: parsing stops at {@code <body>} or {@code </head>},
   * tag and attribute names are case-insensitive, and "mod" entries are dropped (direct mode).
   */
  static List<MetaImport> parseMetaGoImports(String html) {
    List<MetaImport> out = new ArrayList<>();
    int n = html.length();
    int i = 0;
    while (i < n) {
      int lt = html.indexOf('<', i);
      if (lt < 0) break;
      if (html.startsWith("<!--", lt)) {
        int e = html.indexOf("-->", lt + 4);
        if (e < 0) break;
        i = e + 3;
        continue;
      }
      if (html.startsWith("<![CDATA[", lt)) {
        int e = html.indexOf("]]>", lt);
        if (e < 0) break;
        i = e + 3;
        continue;
      }
      if (lt + 1 < n && (html.charAt(lt + 1) == '!' || html.charAt(lt + 1) == '?')) {
        int e = html.indexOf('>', lt);
        if (e < 0) break;
        i = e + 1;
        continue;
      }
      boolean end = lt + 1 < n && html.charAt(lt + 1) == '/';
      int p = end ? lt + 2 : lt + 1;
      int s = p;
      while (p < n && isNameChar(html.charAt(p))) p++;
      if (p == s) {
        i = lt + 1;
        continue;
      }
      String name = localName(html.substring(s, p));
      Map<String, String> attrs = new LinkedHashMap<>();
      i = attributes(html, p, attrs);
      if (end) {
        if (name.equalsIgnoreCase("head")) break;
        continue;
      }
      if (name.equalsIgnoreCase("body")) break;
      if (!name.equalsIgnoreCase("meta") || !"go-import".equals(attrs.get("name"))) continue;
      List<String> f = fields(attrs.getOrDefault("content", ""));
      if (f.size() == 3 || f.size() == 4) {
        out.add(new MetaImport(f.get(0), f.get(1), f.get(2), f.size() == 4 ? f.get(3) : ""));
      }
    }
    out.removeIf(m -> m.vcs().equals("mod"));
    return out;
  }

  private static boolean isNameChar(char c) {
    return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == ':' || c == '.';
  }

  private static String localName(String name) {
    int colon = name.lastIndexOf(':');
    return colon >= 0 ? name.substring(colon + 1) : name;
  }

  /** Reads attributes up to the end of the tag into {@code attrs} (lower-case names, first wins); returns the index after it. */
  private static int attributes(String html, int p, Map<String, String> attrs) {
    int n = html.length();
    while (p < n) {
      char c = html.charAt(p);
      if (c == '>') return p + 1;
      if (Character.isWhitespace(c) || c == '/') {
        p++;
        continue;
      }
      int s = p;
      while (p < n && !Character.isWhitespace(html.charAt(p)) && "=>/".indexOf(html.charAt(p)) < 0) p++;
      if (p == s) {
        p++;
        continue;
      }
      String name = localName(html.substring(s, p)).toLowerCase(java.util.Locale.ROOT);
      while (p < n && Character.isWhitespace(html.charAt(p))) p++;
      String value = name;
      if (p < n && html.charAt(p) == '=') {
        p++;
        while (p < n && Character.isWhitespace(html.charAt(p))) p++;
        if (p < n && (html.charAt(p) == '"' || html.charAt(p) == '\'')) {
          char q = html.charAt(p);
          int e = html.indexOf(q, p + 1);
          if (e < 0) e = n;
          value = html.substring(p + 1, e);
          p = Math.min(n, e + 1);
        } else {
          int vs = p;
          while (p < n && !Character.isWhitespace(html.charAt(p)) && html.charAt(p) != '>') p++;
          value = html.substring(vs, p);
        }
      }
      attrs.putIfAbsent(name, unescape(value));
    }
    return n;
  }

  private static String unescape(String s) {
    if (s.indexOf('&') < 0) return s;
    StringBuilder out = new StringBuilder(s.length());
    int i = 0;
    while (i < s.length()) {
      char c = s.charAt(i);
      int semi = c == '&' ? s.indexOf(';', i) : -1;
      if (semi > i + 1 && semi - i <= 12) {
        String ent = s.substring(i + 1, semi);
        String rep = switch (ent) {
          case "amp" -> "&";
          case "lt" -> "<";
          case "gt" -> ">";
          case "quot" -> "\"";
          case "apos" -> "'";
          default -> numericEntity(ent);
        };
        if (rep != null) {
          out.append(rep);
          i = semi + 1;
          continue;
        }
      }
      out.append(c);
      i++;
    }
    return out.toString();
  }

  private static String numericEntity(String ent) {
    if (!ent.startsWith("#") || ent.length() < 2) return null;
    try {
      int cp = ent.charAt(1) == 'x' || ent.charAt(1) == 'X'
          ? Integer.parseInt(ent.substring(2), 16) : Integer.parseInt(ent.substring(1));
      return Character.isValidCodePoint(cp) ? new String(Character.toChars(cp)) : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** strings.Fields. */
  private static List<String> fields(String s) {
    List<String> out = new ArrayList<>();
    int i = 0;
    while (i < s.length()) {
      while (i < s.length() && isSpace(s.charAt(i))) i++;
      int st = i;
      while (i < s.length() && !isSpace(s.charAt(i))) i++;
      if (i > st) out.add(s.substring(st, i));
    }
    return out;
  }

  private static boolean isSpace(char c) {
    return Character.isWhitespace(c) || c == ' ' || c == '\u0085';
  }
}
