package com.github.klboke.kkrepo.server.goartifact;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ports of the golang.org/x/mod rules (semver, module, pseudo-version, modfile, zip) that decide
 * what a module version resolves to and which files its zip holds. Kept 1:1 with Go so the go.sum
 * hashes of modules served from git match the ones the go command computes.
 */
final class GoModuleRules {
  private static final Pattern PSEUDO = Pattern.compile(
      "^v[0-9]+\\.(0\\.0-|\\d+\\.\\d+-([^+]*\\.)?0\\.)\\d{14}-[A-Za-z0-9]+(\\+[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*)?$");
  private static final Pattern GO_VERSION = Pattern.compile(
      "^([1-9][0-9]*)\\.(0|[1-9][0-9]*)(\\.(0|[1-9][0-9]*))?([a-z]+[0-9]+)?$");
  private static final Pattern LAX_GO_VERSION = Pattern.compile("^v?(([1-9][0-9]*)\\.(0|[1-9][0-9]*))([^0-9].*)$");
  private static final DateTimeFormatter PSEUDO_TIME =
      DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);
  private static final List<String> BAD_WINDOWS_NAMES = List.of(
      "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8",
      "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

  static final long MAX_ZIP_FILE = 500L << 20;
  static final long MAX_GO_MOD = 16L << 20;
  static final long MAX_LICENSE = 16L << 20;

  private GoModuleRules() {
  }

  // ---- golang.org/x/mod/semver ----

  record Semver(String major, String minor, String patch, String short_, String prerelease, String build) {}

  static Semver parse(String v) {
    if (v == null || v.isEmpty() || v.charAt(0) != 'v') return null;
    int[] pos = {1};
    String major = num(v, pos);
    if (major == null) return null;
    if (pos[0] == v.length()) return new Semver(major, "0", "0", ".0.0", "", "");
    if (v.charAt(pos[0]) != '.') return null;
    pos[0]++;
    String minor = num(v, pos);
    if (minor == null) return null;
    if (pos[0] == v.length()) return new Semver(major, minor, "0", ".0", "", "");
    if (v.charAt(pos[0]) != '.') return null;
    pos[0]++;
    String patch = num(v, pos);
    if (patch == null) return null;
    String pre = "";
    String build = "";
    if (pos[0] < v.length() && v.charAt(pos[0]) == '-') {
      pre = ident(v, pos, true);
      if (pre == null) return null;
    }
    if (pos[0] < v.length() && v.charAt(pos[0]) == '+') {
      build = ident(v, pos, false);
      if (build == null) return null;
    }
    if (pos[0] != v.length()) return null;
    return new Semver(major, minor, patch, "", pre, build);
  }

  private static String num(String v, int[] pos) {
    int i = pos[0];
    while (i < v.length() && Character.isDigit(v.charAt(i)) && v.charAt(i) < 128) i++;
    if (i == pos[0]) return null;
    String n = v.substring(pos[0], i);
    if (n.length() > 1 && n.charAt(0) == '0') return null;
    pos[0] = i;
    return n;
  }

  /** Parses "-a.b" (prerelease) or "+a.b" (build) starting at pos. */
  private static String ident(String v, int[] pos, boolean pre) {
    int start = pos[0];
    int i = start + 1;
    int segStart = i;
    while (i < v.length() && (pre ? v.charAt(i) != '+' : true)) {
      char c = v.charAt(i);
      if (c == '.') {
        if (!segmentOk(v, segStart, i, pre)) return null;
        segStart = i + 1;
      } else if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '-')) {
        return null;
      }
      i++;
    }
    if (!segmentOk(v, segStart, i, pre)) return null;
    pos[0] = i;
    return v.substring(start, i);
  }

  private static boolean segmentOk(String v, int from, int to, boolean pre) {
    if (from == to) return false;
    if (!pre) return true;
    boolean numeric = true;
    for (int k = from; k < to; k++) {
      if (!Character.isDigit(v.charAt(k))) numeric = false;
    }
    return !numeric || to - from == 1 || v.charAt(from) != '0';
  }

  static boolean isValid(String v) {
    return parse(v) != null;
  }

  /** semver.Canonical: "" for an invalid version; drops build metadata. */
  static String canonical(String v) {
    Semver p = parse(v);
    if (p == null) return "";
    if (!p.build().isEmpty()) return v.substring(0, v.length() - p.build().length());
    if (!p.short_().isEmpty()) return v + p.short_();
    return v;
  }

  static String major(String v) {
    Semver p = parse(v);
    return p == null ? "" : "v" + p.major();
  }

  static String prerelease(String v) {
    Semver p = parse(v);
    return p == null ? "" : p.prerelease();
  }

  static String build(String v) {
    Semver p = parse(v);
    return p == null ? "" : p.build();
  }

  /** semver.Compare: an invalid version sorts below every valid one. */
  static int compare(String a, String b) {
    Semver x = parse(a);
    Semver y = parse(b);
    if (x == null && y == null) return 0;
    if (x == null) return -1;
    if (y == null) return 1;
    int c = compareInt(x.major(), y.major());
    if (c == 0) c = compareInt(x.minor(), y.minor());
    if (c == 0) c = compareInt(x.patch(), y.patch());
    if (c == 0) c = comparePrerelease(x.prerelease(), y.prerelease());
    return c;
  }

  private static int compareInt(String a, String b) {
    if (a.length() != b.length()) return a.length() < b.length() ? -1 : 1;
    return Integer.signum(a.compareTo(b));
  }

  private static int comparePrerelease(String x, String y) {
    if (x.equals(y)) return 0;
    if (x.isEmpty()) return 1;
    if (y.isEmpty()) return -1;
    String[] a = x.substring(1).split("\\.", -1);
    String[] b = y.substring(1).split("\\.", -1);
    for (int i = 0; i < Math.min(a.length, b.length); i++) {
      if (a[i].equals(b[i])) continue;
      boolean an = a[i].chars().allMatch(Character::isDigit);
      boolean bn = b[i].chars().allMatch(Character::isDigit);
      if (an != bn) return an ? -1 : 1;
      if (an) return compareInt(a[i], b[i]);
      return Integer.signum(a[i].compareTo(b[i]));
    }
    return Integer.compare(a.length, b.length);
  }

  // ---- golang.org/x/mod/module ----

  record SplitPath(String prefix, String pathMajor, boolean ok) {}

  static SplitPath splitPathVersion(String path) {
    if (path.startsWith("gopkg.in/")) return splitGopkgIn(path);
    int i = path.length();
    boolean dot = false;
    while (i > 0 && (Character.isDigit(path.charAt(i - 1)) || path.charAt(i - 1) == '.')) {
      if (path.charAt(i - 1) == '.') dot = true;
      i--;
    }
    if (i <= 1 || i == path.length() || path.charAt(i - 1) != 'v' || path.charAt(i - 2) != '/') {
      return new SplitPath(path, "", true);
    }
    String prefix = path.substring(0, i - 2);
    String pathMajor = path.substring(i - 2);
    if (dot || pathMajor.length() <= 2 || pathMajor.charAt(2) == '0' || pathMajor.equals("/v1")) {
      return new SplitPath(path, "", false);
    }
    return new SplitPath(prefix, pathMajor, true);
  }

  private static SplitPath splitGopkgIn(String path) {
    int i = path.length();
    if (path.endsWith("-unstable")) i -= "-unstable".length();
    while (i > 0 && Character.isDigit(path.charAt(i - 1))) i--;
    if (i <= 1 || path.charAt(i - 1) != 'v' || path.charAt(i - 2) != '.') return new SplitPath(path, "", false);
    String prefix = path.substring(0, i - 2);
    String pathMajor = path.substring(i - 2);
    if (pathMajor.length() <= 2 || pathMajor.charAt(2) == '0' && !pathMajor.equals(".v0")) {
      return new SplitPath(path, "", false);
    }
    return new SplitPath(prefix, pathMajor, true);
  }

  static boolean matchPathMajor(String v, String pathMajor) {
    if (pathMajor.startsWith(".v") && pathMajor.endsWith("-unstable")) {
      pathMajor = pathMajor.substring(0, pathMajor.length() - "-unstable".length());
    }
    if (v.startsWith("v0.0.0-") && pathMajor.equals(".v1")) return true;
    String m = major(v);
    if (pathMajor.isEmpty()) return m.equals("v0") || m.equals("v1") || build(v).equals("+incompatible");
    return m.equals(pathMajor.substring(1));
  }

  static String pathMajorPrefix(String pathMajor) {
    if (pathMajor.isEmpty()) return "";
    if (pathMajor.startsWith(".v") && pathMajor.endsWith("-unstable")) {
      pathMajor = pathMajor.substring(0, pathMajor.length() - "-unstable".length());
    }
    return pathMajor.substring(1);
  }

  /** cmd/go isMajor: whether a go.mod declaring mpath can serve pathMajor. */
  static boolean isMajor(String mpath, String pathMajor) {
    if (mpath == null || mpath.isEmpty()) return false;
    SplitPath split = splitPathVersion(mpath);
    if (!split.ok()) return false;
    if (pathMajor.isEmpty()) {
      String p = pathMajorPrefix(split.pathMajor());
      return p.isEmpty() || p.equals("v0") || p.equals("v1");
    }
    if (split.pathMajor().isEmpty()) return false;
    return pathMajor.substring(1).equals(split.pathMajor().substring(1));
  }

  /** module.CheckFilePath: null when valid, else the reason. */
  static String checkFilePath(String path) {
    if (path.isEmpty()) return "empty string";
    if (path.contains("//")) return "double slash";
    if (path.endsWith("/")) return "trailing slash";
    for (String elem : path.split("/", -1)) {
      if (elem.isEmpty()) return "empty path element";
      if (elem.chars().allMatch(c -> c == '.')) return "invalid path element " + elem;
      if (elem.endsWith(".")) return "trailing dot in path element";
      int i = 0;
      while (i < elem.length()) {
        int cp = elem.codePointAt(i);
        if (!fileNameOk(cp)) return "invalid char " + new String(Character.toChars(cp));
        i += Character.charCount(cp);
      }
      String shortName = elem.contains(".") ? elem.substring(0, elem.indexOf('.')) : elem;
      for (String bad : BAD_WINDOWS_NAMES) {
        if (bad.equalsIgnoreCase(shortName)) return shortName + " disallowed as path element component on Windows";
      }
    }
    return null;
  }

  private static boolean fileNameOk(int r) {
    if (r < 0x80) {
      if (r >= '0' && r <= '9' || r >= 'A' && r <= 'Z' || r >= 'a' && r <= 'z') return true;
      return "!#$%&()+,-.=@[]^_{}~ ".indexOf(r) >= 0;
    }
    return Character.isLetter(r);
  }

  /** zip.strToFold, close enough for the case-insensitive collision check. */
  static String strToFold(String s) {
    StringBuilder out = new StringBuilder(s.length());
    s.codePoints().forEach(cp -> out.appendCodePoint(Character.toLowerCase(Character.toUpperCase(cp))));
    return out.toString();
  }

  /** x/mod/zip isVendoredPackage; {@code go124} when the root go.mod says go 1.24 or later. */
  static boolean isVendoredPackage(String name, boolean go124) {
    if (go124 && name.equals("vendor/modules.txt")) return true;
    int i;
    if (name.startsWith("vendor/")) {
      i = "vendor/".length();
    } else {
      int j = name.indexOf("/vendor/");
      if (j < 0) return false;
      // Before go 1.24 Go skipped only len("/vendor/") bytes (golang.org/issue/37397).
      i = go124 ? j + "/vendor/".length() : "/vendor/".length();
    }
    return name.substring(i).contains("/");
  }

  // ---- pseudo-versions ----

  static boolean isPseudoVersion(String v) {
    return v != null && v.chars().filter(c -> c == '-').count() >= 2 && isValid(v) && PSEUDO.matcher(v).matches();
  }

  record Pseudo(String base, String timestamp, String rev, String build) {}

  static Pseudo parsePseudo(String v) {
    if (!isPseudoVersion(v)) throw new IllegalArgumentException("not a pseudo-version: " + v);
    String build = build(v);
    String s = v.substring(0, v.length() - build.length());
    int j = s.lastIndexOf('-');
    String rev = s.substring(j + 1);
    s = s.substring(0, j);
    int i = s.lastIndexOf('-');
    int dot = s.lastIndexOf('.');
    if (dot > i) return new Pseudo(s.substring(0, dot), s.substring(dot + 1), rev, build);
    return new Pseudo(s.substring(0, i), s.substring(i + 1), rev, build);
  }

  /** module.PseudoVersionBase; "" when the pseudo-version has no base tag. */
  static String pseudoBase(String v) {
    Pseudo p = parsePseudo(v);
    String pre = prerelease(p.base());
    if (pre.isEmpty()) {
      if (!p.build().isEmpty()) throw new IllegalArgumentException("lacks base version, but has build metadata");
      return "";
    }
    if (pre.equals("-0")) {
      String base = p.base().substring(0, p.base().length() - pre.length());
      int i = base.lastIndexOf('.');
      String patch = decDecimal(base.substring(i + 1));
      if (patch.isEmpty()) throw new IllegalArgumentException("version before " + base + " would have negative patch number");
      return base.substring(0, i + 1) + patch + p.build();
    }
    return p.base().substring(0, p.base().length() - 2) + p.build();
  }

  static Instant pseudoTime(String v) {
    String ts = parsePseudo(v).timestamp();
    return Instant.from(PSEUDO_TIME.parse(ts));
  }

  static String pseudoVersion(String major, String older, Instant t, String rev) {
    if (major.isEmpty()) major = "v0";
    String segment = PSEUDO_TIME.format(t) + "-" + rev;
    String build = build(older);
    older = canonical(older);
    if (older.isEmpty()) return major + ".0.0-" + segment;
    if (!prerelease(older).isEmpty()) return older + ".0." + segment + build;
    int i = older.lastIndexOf('.') + 1;
    return older.substring(0, i) + incDecimal(older.substring(i)) + "-0." + segment + build;
  }

  private static String incDecimal(String d) {
    char[] digits = d.toCharArray();
    int i = digits.length - 1;
    for (; i >= 0 && digits[i] == '9'; i--) digits[i] = '0';
    if (i >= 0) {
      digits[i]++;
      return new String(digits);
    }
    return "1" + new String(digits);
  }

  private static String decDecimal(String d) {
    char[] digits = d.toCharArray();
    int i = digits.length - 1;
    for (; i >= 0 && digits[i] == '0'; i--) digits[i] = '9';
    if (i < 0) return "";
    if (i == 0 && digits[i] == '1' && digits.length > 1) return new String(digits, 1, digits.length - 1);
    digits[i]--;
    return new String(digits);
  }

  // ---- golang.org/x/mod/modfile ----

  /** modfile.ModulePath: the module path a go.mod declares, or "". */
  static String modulePath(byte[] gomod) {
    if (gomod == null) return "";
    for (String raw : new String(gomod, StandardCharsets.UTF_8).split("\n", -1)) {
      String line = raw;
      int c = line.indexOf("//");
      if (c >= 0) line = line.substring(0, c);
      line = line.strip();
      if (!line.startsWith("module")) continue;
      String rest = line.substring("module".length());
      int n = rest.length();
      rest = rest.strip();
      if (rest.length() == n || rest.isEmpty()) continue;
      if (rest.charAt(0) == '`') {
        return rest.length() >= 2 && rest.endsWith("`") && rest.indexOf('`', 1) == rest.length() - 1
            ? rest.substring(1, rest.length() - 1) : "";
      }
      if (rest.charAt(0) == '"') {
        if (rest.length() < 2 || !rest.endsWith("\"") || rest.indexOf('\\') >= 0
            || rest.indexOf('"', 1) != rest.length() - 1) {
          return "";
        }
        return rest.substring(1, rest.length() - 1);
      }
      return rest;
    }
    return "";
  }

  /** module.CanonicalVersion: semver.Canonical keeping a {@code +incompatible} suffix. */
  static String canonicalVersion(String v) {
    String cv = canonical(v);
    return !cv.isEmpty() && build(v).equals("+incompatible") ? cv + "+incompatible" : cv;
  }

  /** modfile.LegacyGoMod: the go.mod synthesized for a version without one. */
  static byte[] legacyGoMod(String modulePath) {
    return ("module " + modulePath + "\n").getBytes(StandardCharsets.UTF_8);
  }

  record Retraction(String low, String high) {
    boolean covers(String v) {
      return compare(low, v) <= 0 && compare(v, high) <= 0;
    }
  }

  static boolean isRetracted(List<Retraction> retractions, String v) {
    for (Retraction r : retractions) {
      if (r.covers(v)) return true;
    }
    return false;
  }

  /**
   * The retract directives of a go.mod, read like modfile.ParseLax: single versions, closed
   * intervals {@code [low, high]} and blocks; an interval that does not parse is skipped, and a
   * file that does not lex has none.
   */
  static List<Retraction> retractions(byte[] gomod) {
    List<Retraction> out = new java.util.ArrayList<>();
    if (gomod == null) return out;
    List<List<String>> lines = goModLines(new String(gomod, StandardCharsets.UTF_8));
    if (lines == null) return out;
    boolean inBlock = false;
    boolean retractBlock = false;
    for (List<String> line : lines) {
      if (line.isEmpty()) continue;
      if (inBlock) {
        if (line.get(0).equals(")")) {
          inBlock = false;
          continue;
        }
        if (retractBlock) addRetraction(line, out);
        continue;
      }
      if (line.get(line.size() - 1).equals("(")) {
        inBlock = true;
        retractBlock = line.size() == 2 && line.get(0).equals("retract");
        continue;
      }
      if (line.get(0).equals("retract")) addRetraction(line.subList(1, line.size()), out);
    }
    return out;
  }

  private static void addRetraction(List<String> args, List<Retraction> out) {
    if (args.isEmpty() || args.get(0).equals("(")) return;
    if (!args.get(0).equals("[")) {
      String v = retractVersion(args.get(0));
      if (v != null) out.add(new Retraction(v, v));
      return;
    }
    if (args.size() < 5 || !args.get(2).equals(",") || !args.get(4).equals("]")) return;
    String low = retractVersion(args.get(1));
    String high = retractVersion(args.get(3));
    if (low != null && high != null) out.add(new Retraction(low, high));
  }

  private static String retractVersion(String token) {
    String t = unquote(token);
    if (t == null) return null;
    String v = canonicalVersion(t);
    return v.isEmpty() ? null : v;
  }

  private static String unquote(String token) {
    if (token.startsWith("`")) return token.length() >= 2 && token.endsWith("`") ? token.substring(1, token.length() - 1) : null;
    if (!token.startsWith("\"")) return token;
    if (token.length() < 2 || !token.endsWith("\"")) return null;
    StringBuilder out = new StringBuilder();
    for (int i = 1; i < token.length() - 1; i++) {
      char c = token.charAt(i);
      if (c != '\\') {
        out.append(c);
        continue;
      }
      if (++i >= token.length() - 1) return null;
      char e = token.charAt(i);
      switch (e) {
        case '"', '\\', '\'' -> out.append(e);
        case 'n' -> out.append('\n');
        case 't' -> out.append('\t');
        default -> {
          return null;
        }
      }
    }
    return out.toString();
  }

  /** Lexes a go.mod into lines of tokens like modfile's lexer; null when it would not parse. */
  static List<List<String>> goModLines(String text) {
    List<List<String>> lines = new java.util.ArrayList<>();
    List<String> line = new java.util.ArrayList<>();
    int n = text.length();
    int i = 0;
    while (i < n) {
      char c = text.charAt(i);
      if (c == '\n') {
        lines.add(line);
        line = new java.util.ArrayList<>();
        i++;
      } else if (c == ' ' || c == '\t' || c == '\r') {
        i++;
      } else if (text.startsWith("//", i)) {
        while (i < n && text.charAt(i) != '\n') i++;
      } else if (text.startsWith("/*", i)) {
        return null;
      } else if ("()[]{},".indexOf(c) >= 0) {
        line.add(String.valueOf(c));
        i++;
      } else if (c == '"' || c == '`') {
        int j = i + 1;
        while (j < n && text.charAt(j) != c) {
          if (c == '"' && text.charAt(j) == '\n') return null;
          if (c == '"' && text.charAt(j) == '\\') j++;
          j++;
        }
        if (j >= n) return null;
        line.add(text.substring(i, j + 1));
        i = j + 1;
      } else {
        int j = i;
        while (j < n) {
          char d = text.charAt(j);
          if (Character.isWhitespace(d) || "()[]{},".indexOf(d) >= 0 || text.startsWith("//", j)) break;
          if (text.startsWith("/*", j) || Character.isISOControl(d)) return null;
          j++;
        }
        if (j == i) return null;
        line.add(text.substring(i, j));
        i = j;
      }
    }
    lines.add(line);
    return lines;
  }

  /** Whether the go directive of a go.mod is go 1.24 or later (zip vendor rules changed there). */
  static boolean declaresGo124(byte[] gomod) {
    if (gomod == null) return false;
    for (String raw : new String(gomod, StandardCharsets.UTF_8).split("\n", -1)) {
      String line = raw;
      int c = line.indexOf("//");
      if (c >= 0) line = line.substring(0, c);
      line = line.strip();
      if (!line.startsWith("go") || line.length() < 3 || !Character.isWhitespace(line.charAt(2))) continue;
      String v = line.substring(2).strip();
      if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) v = v.substring(1, v.length() - 1);
      Matcher m = GO_VERSION.matcher(v);
      int major;
      int minor;
      if (m.matches()) {
        major = Integer.parseInt(m.group(1));
        minor = Integer.parseInt(m.group(2));
      } else {
        Matcher lax = LAX_GO_VERSION.matcher(v);
        if (!lax.matches()) return false;
        major = Integer.parseInt(lax.group(2));
        minor = Integer.parseInt(lax.group(3));
      }
      return major > 1 || major == 1 && minor >= 24;
    }
    return false;
  }
}
