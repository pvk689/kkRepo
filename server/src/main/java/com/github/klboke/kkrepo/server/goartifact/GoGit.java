package com.github.klboke.kkrepo.server.goartifact;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs git for one private module fetch: credentials and config come from the fetch's work dir,
 * and all commands share one deadline.
 */
final class GoGit {
  /** The git host answered that the credentials are missing or wrong. */
  static final class CredentialsRejected extends IOException {
    CredentialsRejected(String message) {
      super(message);
    }
  }

  /** The git host could not be reached or not be trusted; trying other paths will not help. */
  static final class HostUnreachable extends IOException {
    HostUnreachable(String message) {
      super(message);
    }
  }

  record Result(int exit, byte[] bytes, String stderr) {
    String stdout() {
      return new String(bytes, StandardCharsets.UTF_8);
    }
  }

  private final Path workDir;
  private final Map<String, String> env;
  private final long timeoutSeconds;
  private final long deadline;

  GoGit(Path workDir, Map<String, String> env, long timeoutSeconds) {
    this.workDir = workDir;
    this.env = env;
    this.timeoutSeconds = timeoutSeconds;
    this.deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
  }

  long remainingNanos() {
    return Math.max(0, deadline - System.nanoTime());
  }

  Result run(Path gitDir, String... args) throws IOException {
    return runBytes(gitDir, 64L << 20, args);
  }

  /** Runs git and keeps at most {@code max} bytes of stdout; more is an error. */
  Result runBytes(Path gitDir, long max, String... args) throws IOException {
    Path out = workDir.resolve("git.out");
    Result r = runToFile(gitDir, out, args);
    try {
      if (r.exit() == 0 && Files.size(out) > max) {
        throw new GoPrivateModuleService.NotFound("git " + args[0] + ": output larger than " + max + " bytes");
      }
      byte[] bytes;
      try (InputStream in = Files.newInputStream(out)) {
        bytes = in.readNBytes((int) Math.min(max, Integer.MAX_VALUE - 8));
      }
      return new Result(r.exit(), bytes, r.stderr());
    } finally {
      Files.deleteIfExists(out);
    }
  }

  /** Runs git with stdout written to {@code out}; the result holds no stdout bytes. */
  Result runToFile(Path gitDir, Path out, String... args) throws IOException {
    List<String> cmd = new ArrayList<>();
    cmd.add("git");
    cmd.addAll(List.of(args));
    ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir.toFile());
    Map<String, String> e = pb.environment();
    e.keySet().removeIf(k -> k.startsWith("GIT_"));
    e.putAll(env);
    e.put("LC_ALL", "C");
    if (gitDir != null) e.put("GIT_DIR", gitDir.toString());
    Path err = workDir.resolve("git.err");
    pb.redirectOutput(out.toFile()).redirectError(err.toFile());
    long left = remainingNanos();
    if (left <= 0) throw new IOException("git " + args[0] + " timed out after " + timeoutSeconds + "s");
    Process p = pb.start();
    p.getOutputStream().close();
    try {
      if (!p.waitFor(left, TimeUnit.NANOSECONDS)) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
        throw new IOException("git " + String.join(" ", visibleArgs(args)) + " timed out after " + timeoutSeconds + "s");
      }
    } catch (InterruptedException ex) {
      p.descendants().forEach(ProcessHandle::destroyForcibly);
      p.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted", ex);
    }
    String stderr = Files.exists(err) ? new String(Files.readAllBytes(err), StandardCharsets.UTF_8) : "";
    Files.deleteIfExists(err);
    return new Result(p.exitValue(), new byte[0], stderr);
  }

  private static List<String> visibleArgs(String[] args) {
    List<String> out = new ArrayList<>();
    for (String a : args) {
      if (a.equals("-c")) continue;
      if (a.contains("=") && !a.startsWith("--")) continue;
      out.add(a);
    }
    return out.size() > 3 ? out.subList(0, 3) : out;
  }
}
