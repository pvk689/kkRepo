# Go Repository Guide

kkRepo supports Go module `hosted`, `proxy`, and `group` repositories. Reads implement the official
`GOPROXY` protocol. Hosted publication follows the Nexus 3.93+ upload contract: PUT one canonical
module ZIP to `<version>.zip`; the module coordinate is read from the archive root.

## Create The Repositories

| Purpose | Recipe | Recommended configuration |
| --- | --- | --- |
| Private modules | `go-hosted` | `ALLOW_ONCE` for immutable versions; enable Cleanup/scanning as required |
| Public module cache | `go-proxy` | Remote URL `https://proxy.golang.org/` and cache TTLs |
| Unified reads | `go-group` | Hosted first, then one or more proxy members |

Go groups accept Go hosted and proxy members. Nested Go groups are rejected. Concrete `.info`,
`.mod`, and `.zip` requests use configured member order. Version lists are merged, deduplicated,
filtered according to the Go proxy rules, and sorted with Go SemVer precedence. `@latest` is selected
across members, preferring a release over a prerelease and a pseudo-version.

## Publish A Private Module

The ZIP must contain files below one `<module>@<version>/` root. The root uses the module path
directly; the `!` case escaping used in proxy URLs does not appear inside the ZIP.

```text
git.example.com/acme/payments@v1.2.3/go.mod
git.example.com/acme/payments@v1.2.3/payments.go
git.example.com/acme/payments@v1.2.3/LICENSE
```

Upload the archive with the version as the repository-root filename:

```bash
curl --fail-with-body \
  -u "$KKREPO_USER:$KKREPO_PASSWORD" \
  --upload-file v1.2.3.zip \
  https://nexus.example.com/repository/go-hosted/v1.2.3.zip
```

The Admin UI and Components API expose the same single-ZIP upload and reuse the same validator and
transactional writer. Publication creates the canonical `.mod`, `.info`, and `.zip` assets. Their
metadata bindings become visible in one database transaction, so another replica cannot observe a
partially published version.

The validator enforces the official module path, canonical Go version, path-major suffix, ZIP root,
case-fold collision, regular-file, and size rules. The compressed archive and expanded files are
limited to 500 MiB; a root `go.mod` and `LICENSE` are each limited to 16 MiB. Symbolic links, unsafe
paths, nested or incorrectly-cased `go.mod` files, and mismatched module directives are rejected. If
the root `go.mod` is absent, kkRepo generates the minimal `module <path>` document required by the
`.mod` endpoint.

Hosted write policies apply to the complete module version:

- `DENY` rejects publication.
- `ALLOW_ONCE` rejects a coordinate that already has any published release asset.
- `ALLOW` replaces all three release assets atomically and retires unreferenced prior blobs.

## Configure The Go Client

Point `GOPROXY` at the group:

```bash
go env -w GOPROXY=https://nexus.example.com/repository/go-group/,direct
```

The comma permits fallback to `direct` only after a proxy returns `404` or `410`. Remove `,direct`
when builds must never bypass kkRepo. For private module namespaces, configure checksum behavior
explicitly:

```bash
go env -w GOPRIVATE=git.example.com/acme/*
go env -w GONOSUMDB=git.example.com/acme/*
```

Do not set `GONOPROXY` for namespaces that must pass through kkRepo: it bypasses the configured
proxy. Supply private repository credentials through a protected `.netrc` or another credential
mechanism supported by the Go client; never commit reusable credentials in `go.mod` or repository
URLs.

Resolve and verify modules normally:

```bash
go list -m git.example.com/acme/payments@latest
go mod download git.example.com/acme/payments@v1.2.3
go mod verify
```

## Cleanup And Artifact Scanning

Each module version is one component containing its `.mod`, `.info`, and `.zip` assets. Cleanup
`retainCount` uses Go SemVer ordering and treats older migrated `package` rows and native
`go-module` rows as one family. Published-age and last-downloaded conditions use the existing shared
policy engine; deleting a selected component removes all three assets. Downloads through a group
record usage against the concrete hosted or proxy member.

The release `.zip` is an Artifact Scanning candidate; generated `.mod` and `.info` metadata are not.
Publication emits the standard transactional asset-change events, so scanning remains asynchronous
and multi-replica safe. When download enforcement is enabled, policy is evaluated for the concrete
ZIP blob before its object-store body is opened, including reads through a group.

## Migration And Operations

Nexus Go hosted definitions and data participate in the normal preflight, resumable metadata/blob,
checksum, and report workflow when the source content model is proven. Proxy cache migration remains
explicit opt-in. Group member order is preserved, and migrated legacy component kinds remain
compatible with native hosted lists and Cleanup. The migration matrix exercises the Nexus 3.94 H2
and PostgreSQL source shapes against both target databases, verifies the original module ZIP
checksum, and resolves the migrated module with a real Go client through both application replicas.

Proxy cache and negative-cache TTLs control upstream refresh; the Go client's local module cache is
a separate layer. Use `go env GOPROXY GONOPROXY GONOSUMDB GOPRIVATE` when troubleshooting. An
authentication, authorization, scanning, or write-policy denial is not converted into “not found”
group fallthrough.

## Private Modules

A Go proxy repository can serve modules that live in private git hosts, so clients keep one
`GOPROXY` and need no `GOPRIVATE`, SSH or git credentials. In the admin console open the proxy
repository and fill **Private Go modules** (or `PUT /internal/repositories/{name}/go-private`):

- **Module patterns**: one per line, for example `git.example.com/*` or `github.com/acme/*`.
- **Authentication**: either **SSH key** (an SSH private key) or **HTTPS access token** (with an
  optional **HTTPS username**, default `oauth2`). Saving one method drops the stored credentials and
  settings of the other. Keys and tokens are stored encrypted in the database; leave the field empty
  on update to keep the stored value. The token is sent only to the hosts of the module
  patterns: to `git` over HTTPS (through a `.netrc` file) and, as HTTP Basic auth, to go-get
  discovery requests (`https://<module>?go-get=1`). With an SSH key, discovery requests carry no
  credentials.
- **Trusted SSH host keys** (SSH only): required, so the host key is verified. Tick
  **Disable SSH host key checking** only on a trusted network.
- **SSH client settings / Git settings** (SSH only): optional, for example a custom SSH port.
  Repository URLs are `https://` URLs (see below), so SSH needs an `insteadOf` rewrite such as
  `[url "git@git.example.com:"] insteadOf = https://git.example.com/`.

**Test connection** lists the versions of a module path with the values in the form, before they
are saved (`POST /internal/repositories/{name}/go-private/test` with the same body plus `module`).
Errors name the usual causes: SSH key rejected, host key not trusted, host not resolved, connection
timed out or refused, HTTPS credentials missing or rejected.

Matching modules are fetched with `git` (no `go` binary, so the `go` line of a module's `go.mod`
does not matter) and then cached like any other module; one fetch stores the `.info`, `.mod` and
`.zip` of that version together, so the second request is served from the blob store. kkrepo
follows the go command (`GOPROXY=direct`):

- The repository is found in the go command's order. Known hosts have a fixed root
  (`github.com/<owner>/<repo>`, `bitbucket.org/<owner>/<repo>`, and the other git hosts the go
  command knows), and so has a path with a `.git` element (`git.example.com/group/repo.git/sub`:
  the repository `git.example.com/group/repo`, tried over `https://`, then `ssh://`). Other paths
  use go-get discovery: `https://<module>?go-get=1` (redirects only to `https://`, at most 10) and its
  `<meta name="go-import" content="prefix vcs repo-url [subdir]">` tags. As the go command does,
  the tag whose prefix covers the module path is used, several matching tags are an error, a prefix
  shorter than the module path must give the same tag on its own page, and `mod` entries are
  ignored (direct mode). Only `git` is supported; another vcs is reported as such.
- Vanity import paths work: `go.example.com/x` whose tag points to a repository on GitHub or GitLab
  is fetched from that repository URL and served under `go.example.com/x`. Credentials and
  `insteadOf` rewrites apply to the host of the repository URL, so that host must be reachable
  with the stored settings (for an HTTPS token: listed among the module pattern hosts).
- The root from go-get is checked with `git ls-remote`. When discovery fails, or git does not
  find that repository (GitLab answers an unauthenticated request for a nested-group path
  `host/a/b/c` with `host/a/b`), kkrepo probes the prefixes of the module path, shortest first
  from two elements after the host, and uses the first one `git ls-remote` accepts. A go-get root
  that git accepts is used as is, even when it is shorter than the module path, like the go
  command: on GitLab a path is either a group or a project, never both, so a longer repository
  cannot exist under it. Roots are cached for an hour per node.
- Tags under the module directory (`sub/v1.2.3`) and major version (`/vN`, root or `vN/`
  subdirectory) make `@v/list`; `vN` tags (N >= 2) of a repository without a root `go.mod` are
  listed as `+incompatible`. `@v/list` lists retracted versions too (clients filter them).
- `@latest` follows the go command's `latest` query: the highest release, else the highest
  prerelease, else the version of the default branch head, leaving out versions retracted by
  the `retract` directives (single versions, `[low, high]` ranges, blocks) of the go.mod of the
  latest version found without retractions, so a version can retract itself. A head commit gets
  its highest non-retracted tag, else a pseudo-version based on the highest non-retracted tag it
  contains. When all of these are retracted there is no `@latest` (404).
- `.info` and `@latest` hold `Version`, `Time` and the `Origin` the go command records in direct
  mode: `VCS` (`git`), `URL` (the repository URL), `Subdir` (module directory, when not the root),
  `Hash` (commit) and, for a tag, `Ref` (`refs/tags/<tag>`).
- Tags are fetched with `--depth=1`. Pseudo-versions must match the commit hash and committer
  time, and their base tag must be an ancestor. A commit at the tip of a ref is fetched with
  `--depth=1`; otherwise the default branch is fetched back to the commit's time
  (`--shallow-since`), and for the ancestor check back to the base tag's time. Only when that
  does not find the commit or the path to the tag is the full history fetched.
- The `.zip` follows `golang.org/x/mod/zip`: `git archive` with `export-ignore` and `export-subst`
  disabled (as the go command does), nested modules, vendored packages and symlinks left out, the
  root `LICENSE` added to a module in a subdirectory, 500 MiB limit. The `go.sum` hashes are the
  ones the go command computes.

Bare git repositories are kept per proxy repository under `<temp-dir>/kkrepo-go-git` as a
node-local cache: removed after a week unused, or least recently used first when free space is
below `min-free-bytes`; any replica rebuilds them on demand.

A module or version that does not exist is remembered by the proxy's negative cache. One fetch per module version runs at a time across replicas, and a
replica that waited re-checks the cache before fetching again. Settings:

| Property | Default | Meaning |
|---|---|---|
| `kkrepo.go.private.max-concurrent` | `16` | fetches running at once on a node |
| `kkrepo.go.private.timeout-seconds` | `300` | time limit of one fetch |
| `kkrepo.go.private.temp-dir` | `java.io.tmpdir` | work directory of the fetches |
| `kkrepo.go.private.min-free-bytes` | `1073741824` | free space the work directory must have before a fetch |
| `kkrepo.go.private.max-module-bytes` | `524288000` | largest module zip accepted |

Each fetch is logged (`Private Go module fetch: repository=... path=... kind=... outcome=...
durationMs=...`) and timed by the metric `kkrepo_go_private_fetch` with tags `kind` and `outcome`
(`ok`, `cached`, `not_found`, `error`).

The image needs `git`, plus `ssh` for SSH keys; the official Dockerfile installs them.
Without them the feature stays off (the form says so) and the Go proxy works as before.

Access:

- Read access follows the repository's normal privileges. Anyone who can read the repository can
  download every module the stored credentials can reach, whatever their own rights on the git
  host. Keep private modules in a separate proxy repository and grant its read privilege only to
  the roles that need it, or turn anonymous access off for it.
- Go clients refuse to send credentials over plain HTTP, so a repository that requires login must
  be served over HTTPS. Otherwise restrict it to a trusted network.
- Clients must list the private hosts in `GONOSUMDB`, because their checksums are not in the public
  sum database.

## Related Documentation

- [Go client recipe](../client-recipes.md#go)
- [Compatibility matrix](../compatibility-matrix.md#repository-format-matrix)
- [Cleanup Policy Guide](../cleanup-policy-guide.md)
- [Artifact Scanning Guide](../artifact-scanning-guide.md)
- [Go hosted performance baseline](../dev/go-hosted-performance-baseline.md)
- [Go Modules Reference and GOPROXY protocol](https://go.dev/ref/mod#goproxy-protocol)
