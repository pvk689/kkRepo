package com.github.klboke.kkrepo.server.goartifact;

import com.github.klboke.kkrepo.persistence.jdbc.api.GoPrivateModuleDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Admin API for private Go module settings of a proxy repository. */
@RestController
@RequestMapping("/internal/repositories/{name}/go-private")
public class GoPrivateModuleController {
  public record View(boolean enabled, boolean available, boolean sshAvailable, String patterns,
      String authMethod, boolean sshKeySet, String sshConfig, String gitConfig, String sshKnownHosts,
      boolean insecureHostKey, String httpsUsername, boolean httpsTokenSet) {}

  /**
   * Null fields keep the stored value; a blank key or token also keeps it. {@code authMethod} is
   * {@code SSH} or {@code HTTPS}: the credentials of the other method are dropped.
   */
  public record Command(Boolean enabled, String patterns, String authMethod, String sshPrivateKey, String sshConfig,
      String gitConfig, String sshKnownHosts, Boolean insecureHostKey, String httpsUsername,
      String httpsToken, String module) {}

  private final GoPrivateModuleDao dao;
  private final RepositoryDao repositories;
  private final GoPrivateModuleService service;

  public GoPrivateModuleController(
      GoPrivateModuleDao dao, RepositoryDao repositories, GoPrivateModuleService service) {
    this.service = service;
    this.dao = dao;
    this.repositories = repositories;
  }

  @GetMapping
  public View read(@PathVariable("name") String name) {
    long id = repoId(name);
    return view(dao.find(id).orElse(empty(id)));
  }

  @PutMapping
  public View save(@PathVariable("name") String name, @RequestBody Command c) {
    long id = repoId(name);
    GoPrivateModuleDao.Config next = merge(dao.find(id).orElse(empty(id)), c);
    if (next.enabled()) {
      validate(next);
    }
    dao.save(next);
    return view(next);
  }

  /** Tries the settings in the body (merged with the stored ones) without saving them. */
  @PostMapping("/test")
  public GoPrivateModuleService.TestResult test(@PathVariable("name") String name, @RequestBody Command c) {
    long id = repoId(name);
    if (c.module() == null || c.module().isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "module is required");
    }
    GoPrivateModuleDao.Config config = merge(dao.find(id).orElse(empty(id)), c);
    validate(config);
    return service.test(config, c.module().trim());
  }

  @DeleteMapping
  public void delete(@PathVariable("name") String name) {
    dao.delete(repoId(name));
  }

  private void validate(GoPrivateModuleDao.Config c) {
    boolean ssh = GoPrivateModuleService.usesSsh(c);
    if (ssh && !set(c.sshPrivateKey())) {
      throw bad("An SSH private key is required");
    }
    if (!ssh && !set(c.httpsToken())) {
      throw bad("An HTTPS access token is required");
    }
    if (!service.available()) {
      throw bad("go and git are not available on this server");
    }
    if (ssh && !service.sshAvailable()) {
      throw bad("ssh is not available on this server");
    }
    if (ssh && !c.insecureHostKey() && !set(c.sshKnownHosts())) {
      throw bad("sshKnownHosts is required unless insecureHostKey is set");
    }
  }

  private static GoPrivateModuleDao.Config merge(GoPrivateModuleDao.Config old, Command c) {
    String method = c.authMethod() == null ? GoPrivateModuleService.authMethod(old) : c.authMethod().trim().toUpperCase();
    if (!method.equals("SSH") && !method.equals("HTTPS")) {
      throw bad("authMethod must be SSH or HTTPS");
    }
    GoPrivateModuleDao.Config next = new GoPrivateModuleDao.Config(
        old.repositoryId(),
        c.enabled() == null ? old.enabled() : c.enabled(),
        pick(c.patterns(), old.patterns()),
        set(c.sshPrivateKey()) ? c.sshPrivateKey() : old.sshPrivateKey(),
        pick(c.sshConfig(), old.sshConfig()),
        pick(c.gitConfig(), old.gitConfig()),
        pick(c.sshKnownHosts(), old.sshKnownHosts()),
        c.insecureHostKey() == null ? old.insecureHostKey() : c.insecureHostKey(),
        pick(c.httpsUsername(), old.httpsUsername()),
        set(c.httpsToken()) ? c.httpsToken() : old.httpsToken());
    return method.equals("SSH")
        ? new GoPrivateModuleDao.Config(next.repositoryId(), next.enabled(), next.patterns(),
            next.sshPrivateKey(), next.sshConfig(), next.gitConfig(), next.sshKnownHosts(),
            next.insecureHostKey(), "", null)
        : new GoPrivateModuleDao.Config(next.repositoryId(), next.enabled(), next.patterns(),
            null, "", "", "", false, next.httpsUsername(), next.httpsToken());
  }

  private static GoPrivateModuleDao.Config empty(long id) {
    return new GoPrivateModuleDao.Config(id, false, "", null, "", "", "", false, "", null);
  }

  private static String pick(String value, String old) {
    return value != null ? value : old == null ? "" : old;
  }

  private static boolean set(String value) {
    return value != null && !value.isBlank();
  }

  private static ResponseStatusException bad(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private long repoId(String name) {
    return repositories.findByName(name)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository not found"))
        .id();
  }

  private View view(GoPrivateModuleDao.Config c) {
    return new View(c.enabled(), service.available(), service.sshAvailable(), pick(c.patterns(), ""),
        GoPrivateModuleService.authMethod(c), set(c.sshPrivateKey()), pick(c.sshConfig(), ""), pick(c.gitConfig(), ""),
        pick(c.sshKnownHosts(), ""), c.insecureHostKey(), pick(c.httpsUsername(), ""),
        set(c.httpsToken()));
  }
}
