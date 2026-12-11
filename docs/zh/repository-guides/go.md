# Go 仓库使用指南

kkRepo 支持 Go module `hosted`、`proxy` 和 `group` 仓库。读取路径实现官方 `GOPROXY`
协议；hosted 发布对齐 Nexus 3.93+ 上传合同：向仓库根的 `<version>.zip` PUT 一个规范
module ZIP，module coordinate 从 archive root 中解析。

## 创建仓库

| 用途 | Recipe | 推荐配置 |
| --- | --- | --- |
| 私有 module | `go-hosted` | 不可变版本使用 `ALLOW_ONCE`；按需启用 Cleanup/扫描 |
| 公共 module 缓存 | `go-proxy` | Remote URL `https://proxy.golang.org/` 和缓存 TTL |
| 统一读取入口 | `go-group` | hosted 在前，随后配置一个或多个 proxy 成员 |

Go group 接受 Go hosted 和 proxy 成员，不允许 nested Go group。具体 `.info`、`.mod`、
`.zip` 请求按成员顺序解析；version list 会跨成员合并、去重、按 Go proxy 规则过滤并按 Go
SemVer 排序；`@latest` 跨成员选择，并优先 release，其次 prerelease，最后 pseudo-version。

## 发布私有 Module

ZIP 中所有文件必须位于同一个 `<module>@<version>/` root 下。Root 直接使用 module path，
不能使用 proxy URL 中为大小写编码的 `!` 形式。

```text
git.example.com/acme/payments@v1.2.3/go.mod
git.example.com/acme/payments@v1.2.3/payments.go
git.example.com/acme/payments@v1.2.3/LICENSE
```

以 version 作为仓库根文件名上传：

```bash
curl --fail-with-body \
  -u "$KKREPO_USER:$KKREPO_PASSWORD" \
  --upload-file v1.2.3.zip \
  https://nexus.example.com/repository/go-hosted/v1.2.3.zip
```

Admin UI 和 Components API 提供相同的单 ZIP 上传入口，并复用同一套校验器和事务 writer。
发布会生成规范 `.mod`、`.info`、`.zip` asset；三者的 metadata binding 在一个数据库事务
中一起可见，因此其它副本不会读到只完成一部分的 module version。

校验器覆盖官方 module path、规范 Go version、path-major suffix、ZIP root、大小写折叠冲突、
普通文件和大小限制。压缩 ZIP 与展开后文件总量都不得超过 500 MiB；root `go.mod` 和
`LICENSE` 分别不得超过 16 MiB。符号链接、不安全路径、嵌套或大小写错误的 `go.mod`、
以及 module directive 与 root 不一致都会被拒绝。Root `go.mod` 缺失时，kkRepo 会为
`.mod` endpoint 生成最小的 `module <path>` 文档。

Hosted write policy 作用于完整 module version：

- `DENY`：拒绝发布。
- `ALLOW_ONCE`：任一 release asset 已存在时拒绝重复 coordinate。
- `ALLOW`：在一个事务中替换三类 release asset，并回收不再引用的旧 blob。

## 配置 Go 客户端

把 `GOPROXY` 指向 group：

```bash
go env -w GOPROXY=https://nexus.example.com/repository/go-group/,direct
```

逗号表示 proxy 返回 `404` 或 `410` 时才回退到 `direct`。构建不得绕过 kkRepo 时移除
`,direct`。私有 module namespace 应显式配置 checksum 行为：

```bash
go env -w GOPRIVATE=git.example.com/acme/*
go env -w GONOSUMDB=git.example.com/acme/*
```

不要为必须经过 kkRepo 的 namespace 设置 `GONOPROXY`，否则 Go 会绕过配置的 proxy。
私有仓库凭据应放在权限受控的 `.netrc` 或 Go 客户端支持的其它凭据机制中，不要把可复用
凭据提交到 `go.mod` 或源码仓库 URL。

正常解析并校验 module：

```bash
go list -m git.example.com/acme/payments@latest
go mod download git.example.com/acme/payments@v1.2.3
go mod verify
```

## Cleanup 与 Artifact Scanning

每个 module version 是一个 component，包含 `.mod`、`.info`、`.zip` 三个 asset。Cleanup
`retainCount` 使用 Go SemVer 排序，并把旧迁移数据中的 `package` 与原生 `go-module` 当作
同一个 family。发布时间和最后下载时间复用现有共享策略引擎；删除命中的 component 会同时
删除三个 asset。通过 group 下载时，usage 记录到真实提供内容的 hosted/proxy member。

Release `.zip` 是 Artifact Scanning candidate，生成的 `.mod` 与 `.info` metadata 不是。
发布事务写入标准 asset-change event，扫描继续保持异步且适用于多副本。开启下载阻断后，
在打开对象存储中的 ZIP body 前会先对具体 blob 执行 policy，包括通过 group 的读取。

## 迁移与运维

当 source content model 已被证明时，Nexus Go hosted definition 和数据进入标准 preflight、
可恢复 metadata/blob、checksum 与报告流程；proxy cache 仍需管理员显式选择。Group member
顺序会被保留，迁移遗留 component kind 与原生 hosted list/Cleanup 保持兼容。迁移矩阵会在
Nexus 3.94 的 H2 与 PostgreSQL source shape 上覆盖两种目标数据库，校验原始 module ZIP
checksum，并通过两个应用副本上的真实 Go client 解析迁移后的 module。

Proxy cache 与 negative-cache TTL 控制上游刷新，Go 客户端本地 module cache 是另一层缓存。
排障时使用 `go env GOPROXY GONOPROXY GONOSUMDB GOPRIVATE` 检查实际配置。认证、授权、
扫描或 write-policy 拒绝不会被转换为“未找到”后继续 group fallback。

## 私有模块

Go proxy 仓库可以服务位于私有 git 服务器的模块，客户端只需一个 `GOPROXY`，无需 `GOPRIVATE`、
SSH 或 git 凭据。在管理控制台打开该 proxy 仓库，填写 **Private Go modules**（或
`PUT /internal/repositories/{name}/go-private`）：

- **Module patterns**：每行一个，例如 `git.example.com/*` 或 `github.com/acme/*`。
- **Authentication**：二选一，**SSH key**（SSH 私钥）或 **HTTPS access token**（可选 **HTTPS username**，
  默认 `oauth2`）。保存一种方式时会清除另一种方式已保存的凭据和设置。密钥和令牌都加密保存在数据库中；
  更新时留空表示保留原值。令牌只发送给模块匹配规则中的主机：用于通过 HTTPS 的 `git`（通过 `.netrc`
  文件），并以 HTTP Basic 认证用于 go-get 发现请求（`https://<module>?go-get=1`）。使用 SSH 密钥时，
  发现请求不携带凭据。
- **Trusted SSH host keys**（仅 SSH）：必填，用于校验主机密钥；仅在可信网络中才勾选
  **Disable SSH host key checking**。
- **SSH client settings / Git settings**（仅 SSH）：可选，例如自定义 SSH 端口。仓库 URL 为
  `https://` URL（见下文），因此 SSH 需要 `insteadOf` 改写，例如
  `[url "git@git.example.com:"] insteadOf = https://git.example.com/`。

**Test connection** 使用表单中尚未保存的值列出某个模块路径的版本
（`POST /internal/repositories/{name}/go-private/test`，请求体相同，另加 `module`）。错误信息会指出
常见原因：SSH 密钥被拒绝、主机密钥不受信任、主机名无法解析、连接超时或被拒绝、HTTPS 凭据缺失或被拒绝。

匹配的 module 通过 `git` 拉取（不需要 `go` 程序，因此 module `go.mod` 中的 `go` 版本不受限制），之后与普通
module 一样被缓存；一次拉取同时保存该版本的 `.info`、`.mod` 和 `.zip`，第二次请求直接从 blob store 返回。
kkrepo 按 go 命令（`GOPROXY=direct`）的规则处理：

- 仓库按 go 命令的顺序查找。已知主机的仓库根是固定的（`github.com/<owner>/<repo>`、
  `bitbucket.org/<owner>/<repo>` 以及 go 命令认识的其他 git 主机）；路径中带 `.git` 段的也是固定的
  （`git.example.com/group/repo.git/sub` 的仓库是 `git.example.com/group/repo`，先试 `https://`，再试
  `ssh://`）。其他路径使用 go-get 发现：请求 `https://<module>?go-get=1`（只跟随到 `https://` 的重定向，
  最多 10 次），读取 `<meta name="go-import" content="prefix vcs repo-url [subdir]">`。与 go 命令一致：
  使用前缀覆盖 module 路径的那个 tag，多个 tag 同时匹配视为错误，比 module 路径短的前缀必须在它自己的
  页面上给出相同的 tag，`mod` 条目被忽略（direct 模式）。只支持 `git`，其他 vcs 会明确报错。
- 支持 vanity import 路径：`go.example.com/x` 的 tag 指向 GitHub 或 GitLab 上的仓库时，从该仓库 URL
  拉取，并以 `go.example.com/x` 提供。凭据和 `insteadOf` 改写作用于仓库 URL 的主机，因此该主机必须能用
  已保存的设置访问（HTTPS 令牌：需在模块匹配规则的主机中）。
- go-get 得到的仓库根用 `git ls-remote` 校验。发现失败，或 git 找不到该仓库时（GitLab 对未认证请求的
  嵌套群组路径 `host/a/b/c` 返回 `host/a/b`），kkrepo 从主机之后两段开始由短到长探测 module 路径的前缀，
  使用第一个 `git ls-remote` 接受的前缀。git 接受的 go-get 仓库根即使比 module 路径短也直接使用，与 go
  命令一致：GitLab 中一个路径要么是群组要么是项目，不会同时是两者，因此其下不可能存在更长的仓库。
  仓库根在每个节点缓存一小时。
- module 目录下的 tag（`sub/v1.2.3`）和主版本（`/vN`，位于根目录或 `vN/` 子目录）组成 `@v/list`；没有
  `go.mod` 的仓库中更高主版本的 tag 以 `+incompatible` 列出。`@v/list` 也列出被 retract 的版本（由客户端
  过滤）。
- `@latest` 遵循 go 命令的 `latest` 查询：最高正式版本，其次最高预发布版本，否则为默认分支最新提交的版本；
  排除被 retract 的版本，retract 来自不考虑 retract 时的最新版本的 go.mod 中的 `retract` 指令（单个版本、
  `[low, high]` 区间、块形式），因此版本可以 retract 自身。默认分支最新提交取其上最高的未 retract tag，
  否则为基于其包含的最高未 retract tag 的 pseudo-version。这些全部被 retract 时没有 `@latest`（404）。
- `.info` 和 `@latest` 包含 `Version`、`Time` 以及 go 命令在 direct 模式下记录的 `Origin`：`VCS`
  （`git`）、`URL`（仓库 URL）、`Subdir`（module 目录，不在根目录时）、`Hash`（提交），tag 版本还有
  `Ref`（`refs/tags/<tag>`）。
- tag 使用 `--depth=1` 拉取。pseudo-version 必须与提交哈希和提交者时间一致，且其基准 tag 必须是祖先。
  位于某个 ref 顶端的提交用 `--depth=1` 拉取；否则把默认分支拉取到该提交的时间（`--shallow-since`），
  祖先检查时再拉取到基准 tag 的时间。只有这样仍找不到提交或到 tag 的路径时才拉取完整历史。
- `.zip` 遵循 `golang.org/x/mod/zip`：使用 `git archive` 并像 go 命令一样禁用 `export-ignore` 与
  `export-subst`，排除嵌套 module、vendor 包和符号链接，子目录中的 module 补上根目录 `LICENSE`，上限
  500 MiB。`go.sum` 哈希与 go 命令计算的一致。

bare git 仓库按 proxy 仓库保存在 `<temp-dir>/kkrepo-go-git`，是节点本地缓存：一周未使用即删除，可用空间
低于 `min-free-bytes` 时按最久未使用先删除；任何副本都会按需重建。

不存在的模块或版本会记入 proxy 的负缓存。同一 module 版本在多个副本间同一时刻只拉取一次，
等待过的副本会先重新检查缓存。配置项：

| 属性 | 默认值 | 含义 |
|---|---|---|
| `kkrepo.go.private.max-concurrent` | `16` | 单节点同时进行的拉取数 |
| `kkrepo.go.private.timeout-seconds` | `300` | 单次拉取的时间上限 |
| `kkrepo.go.private.temp-dir` | `java.io.tmpdir` | 拉取使用的工作目录 |
| `kkrepo.go.private.min-free-bytes` | `1073741824` | 拉取前工作目录至少需要的可用空间 |
| `kkrepo.go.private.max-module-bytes` | `524288000` | 接受的模块 zip 最大大小 |

每次拉取都会记录日志（`Private Go module fetch: repository=... path=... kind=... outcome=...
durationMs=...`），并由指标 `kkrepo_go_private_fetch` 计时，标签为 `kind` 和 `outcome`
（`ok`、`cached`、`not_found`、`error`）。

镜像需要 `git`，使用 SSH 密钥时还需要 `ssh`；官方 Dockerfile 已安装。缺少时该功能保持关闭
（表单会提示），Go proxy 照常工作。

访问控制：

- 读取权限沿用仓库的常规 privilege。能读取该仓库的人可以下载已保存凭据能访问的所有模块，与其本人在
  git 服务器上的权限无关。请把私有模块放在单独的 proxy 仓库，只把读取 privilege 授予需要的角色，
  或为该仓库关闭匿名访问。
- Go 客户端不会通过明文 HTTP 发送凭据，因此需要登录的仓库必须通过 HTTPS 提供，否则请限制在可信网络。
- 客户端需要把私有主机加入 `GONOSUMDB`，因为这些 module 的校验和不在公共 sum database 中。

## 相关文档

- [Go 客户端配置示例](../client-recipes.md#go)
- [兼容性矩阵](../compatibility-matrix.md#仓库格式矩阵)
- [Cleanup Policy 使用指南](../cleanup-policy-guide.md)
- [Artifact Scanning 使用指南](../artifact-scanning-guide.md)
- [Go hosted 性能基线](../dev/go-hosted-performance-baseline.md)
- [Go Modules Reference 与 GOPROXY 协议](https://go.dev/ref/mod#goproxy-protocol)
