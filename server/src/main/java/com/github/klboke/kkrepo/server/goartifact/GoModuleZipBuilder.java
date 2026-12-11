package com.github.klboke.kkrepo.server.goartifact;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

/**
 * Turns the output of {@code git archive --format=zip --prefix=prefix/} into a module zip the way
 * cmd/go codeRepo.Zip and golang.org/x/mod/zip.Create do, so the file set (and the go.sum h1 hash)
 * is the one the go command produces.
 */
final class GoModuleZipBuilder {
  /** A source file: its path in the module and how to read it. */
  record Source(String path, boolean regular, boolean symlink, long size, Opener opener) {}

  interface Opener {
    InputStream open() throws IOException;
  }

  /** The archive holds files Go refuses to put in a module zip. */
  static final class InvalidModule extends IOException {
    InvalidModule(String message) {
      super(message);
    }
  }

  interface LicenseReader {
    byte[] read() throws IOException;
  }

  private GoModuleZipBuilder() {
  }

  /** Builds {@code out} from {@code archive}; {@code subdir} is the module directory in the repo. */
  static void build(Path archive, String subdir, LicenseReader rootLicense, String module, String version,
      Path out) throws IOException {
    if (Files.size(archive) > GoModuleRules.MAX_ZIP_FILE) throw new InvalidModule("downloaded zip file too large");
    String sub = subdir == null || subdir.isEmpty() ? "" : trimSlashes(subdir) + "/";
    try (ZipFile zip = ZipFile.builder().setPath(archive).get()) {
      List<Source> files = new ArrayList<>();
      boolean haveLicense = false;
      String topPrefix = "";
      for (ZipArchiveEntry e : Collections.list(zip.getEntriesInPhysicalOrder())) {
        String entryName = e.getName();
        if (topPrefix.isEmpty()) {
          int i = entryName.indexOf('/');
          if (i < 0) throw new InvalidModule("missing top-level directory prefix");
          topPrefix = entryName.substring(0, i + 1);
        }
        if (!entryName.startsWith(topPrefix)) throw new InvalidModule("zip file contains more than one top-level directory");
        String name = entryName.substring(topPrefix.length());
        if (!name.startsWith(sub)) continue;
        name = name.substring(sub.length());
        if (name.isEmpty() || name.endsWith("/")) continue;
        boolean symlink;
        boolean regular;
        if (e.getPlatform() == ZipArchiveEntry.PLATFORM_UNIX) {
          int type = e.getUnixMode() & 0170000;
          symlink = type == 0120000;
          regular = type == 0 || type == 0100000;
        } else {
          symlink = false;
          regular = (e.getExternalAttributes() & 0x10) == 0;
        }
        files.add(new Source(name, regular, symlink, e.getSize(), () -> zip.getInputStream(e)));
        if (name.equals("LICENSE")) haveLicense = true;
      }
      if (!haveLicense && !sub.isEmpty()) {
        byte[] license = rootLicense.read();
        if (license != null) {
          files.add(new Source("LICENSE", true, false, license.length, () -> new ByteArrayInputStream(license)));
        }
      }
      write(files, module, version, out);
    }
  }

  /** zip.Create: checks the files, then writes the valid ones under {@code module@version/}. */
  static void write(List<Source> files, String module, String version, Path out) throws IOException {
    List<Source> valid = check(files);
    String prefix = module + "@" + version + "/";
    try (OutputStream os = Files.newOutputStream(out); ZipOutputStream zos = new ZipOutputStream(os)) {
      byte[] buf = new byte[65536];
      for (Source f : valid) {
        zos.putNextEntry(new ZipEntry(prefix + f.path()));
        long left = f.size() + 1;
        try (InputStream in = f.opener().open()) {
          int n;
          while ((n = in.read(buf)) > 0) {
            left -= n;
            if (left <= 0) throw new InvalidModule("file " + f.path() + " is larger than declared size");
            zos.write(buf, 0, n);
          }
        }
        zos.closeEntry();
      }
    }
  }

  /** zip.checkFiles: returns the files that go into the zip, or throws for an invalid tree. */
  static List<Source> check(List<Source> files) throws IOException {
    Set<String> haveGoMod = new HashSet<>();
    boolean go124 = false;
    for (Source f : files) {
      String p = f.path();
      int slash = p.lastIndexOf('/');
      String dir = p.substring(0, slash + 1);
      String base = p.substring(slash + 1);
      if (base.equalsIgnoreCase("go.mod") && f.regular() && !f.symlink()) {
        haveGoMod.add(dir);
        if (base.equals("go.mod") && dir.isEmpty()) {
          try (InputStream in = f.opener().open()) {
            go124 = GoModuleRules.declaresGo124(in.readNBytes((int) Math.min(GoModuleRules.MAX_GO_MOD + 1, Integer.MAX_VALUE - 8)));
          }
        }
      }
    }
    List<String> invalid = new ArrayList<>();
    Set<String> errPaths = new HashSet<>();
    Map<String, String[]> collisions = new HashMap<>();
    List<Source> valid = new ArrayList<>();
    long maxSize = GoModuleRules.MAX_ZIP_FILE;
    boolean sizeError = false;
    for (Source f : files) {
      String p = f.path();
      if (!p.equals(clean(p))) {
        addError(invalid, errPaths, p, "file path is not clean");
        continue;
      }
      if (p.startsWith("/")) {
        addError(invalid, errPaths, p, "file path is not relative");
        continue;
      }
      if (GoModuleRules.isVendoredPackage(p, go124) || inSubmodule(p, haveGoMod) || p.equals(".hg_archival.txt")) {
        errPaths.add(p);
        continue;
      }
      String bad = GoModuleRules.checkFilePath(p);
      if (bad != null) {
        addError(invalid, errPaths, p, bad);
        continue;
      }
      if (p.equalsIgnoreCase("go.mod") && !p.equals("go.mod")) {
        addError(invalid, errPaths, p, "go.mod files must have lowercase names");
        continue;
      }
      String collision = checkCollision(collisions, p, false);
      if (collision != null) {
        addError(invalid, errPaths, p, collision);
        continue;
      }
      if (f.symlink() || !f.regular()) {
        errPaths.add(p);
        continue;
      }
      long size = f.size();
      if (size >= 0 && size <= maxSize) {
        maxSize -= size;
      } else {
        sizeError = true;
      }
      if (p.equals("go.mod") && size > GoModuleRules.MAX_GO_MOD) {
        addError(invalid, errPaths, p, "go.mod file too large (max size is 16 MiB)");
        continue;
      }
      if (p.equals("LICENSE") && size > GoModuleRules.MAX_LICENSE) {
        addError(invalid, errPaths, p, "LICENSE file too large (max size is 16 MiB)");
        continue;
      }
      valid.add(f);
    }
    if (!invalid.isEmpty()) {
      throw new InvalidModule("invalid module files: " + String.join("; ", invalid.subList(0, Math.min(5, invalid.size()))));
    }
    if (sizeError) {
      throw new InvalidModule("module source tree too large (max size is " + GoModuleRules.MAX_ZIP_FILE + " bytes)");
    }
    return valid;
  }

  private static void addError(List<String> invalid, Set<String> errPaths, String p, String why) {
    if (errPaths.add(p)) invalid.add(p + ": " + why);
  }

  private static boolean inSubmodule(String p, Set<String> haveGoMod) {
    while (true) {
      int slash = p.lastIndexOf('/');
      if (slash < 0) return false;
      String dir = p.substring(0, slash + 1);
      if (haveGoMod.contains(dir)) return true;
      p = p.substring(0, slash);
    }
  }

  /** zip collisionChecker: case-insensitive collisions and file/directory clashes. */
  private static String checkCollision(Map<String, String[]> seen, String p, boolean isDir) {
    String fold = GoModuleRules.strToFold(p);
    String[] other = seen.get(fold);
    if (other != null) {
      if (!p.equals(other[0])) return "case-insensitive file name collision: " + other[0] + " and " + p;
      boolean otherDir = other[1] != null;
      if (isDir != otherDir) return "entry " + p + " is both a file and a directory";
      if (!isDir) return "multiple entries for file " + p;
    } else {
      seen.put(fold, new String[] {p, isDir ? "d" : null});
    }
    int slash = p.lastIndexOf('/');
    return slash > 0 ? checkCollision(seen, p.substring(0, slash), true) : null;
  }

  /** path.Clean for a relative slash path, enough to spot unclean names. */
  private static String clean(String p) {
    if (p.isEmpty()) return ".";
    boolean rooted = p.startsWith("/");
    List<String> out = new ArrayList<>();
    for (String part : p.split("/")) {
      if (part.isEmpty() || part.equals(".")) continue;
      if (part.equals("..")) {
        if (!out.isEmpty() && !out.get(out.size() - 1).equals("..")) {
          out.remove(out.size() - 1);
        } else if (!rooted) {
          out.add("..");
        }
        continue;
      }
      out.add(part);
    }
    String joined = String.join("/", out);
    if (rooted) return "/" + joined;
    return joined.isEmpty() ? "." : joined;
  }

  private static String trimSlashes(String s) {
    int a = 0;
    int b = s.length();
    while (a < b && s.charAt(a) == '/') a++;
    while (b > a && s.charAt(b - 1) == '/') b--;
    return s.substring(a, b);
  }
}
