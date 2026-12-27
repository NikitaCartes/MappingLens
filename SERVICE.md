# MappingLens Service Reference

*(Русская версия: [SERVICE.ru.md](SERVICE.ru.md))*

MappingLens is a stateless, read-only service for search, translation, comparison and inspection
of Minecraft mappings (Yarn, Mojmap, Intermediary, Obfuscated).

- **`index`**: the offline indexer. It is the only writer of the SQLite index.
- **`index-resources`**: builds the optional resource index.
- **`pack`**: copies the files of the store that the program reads into two small files. Optional.
- **`export`**: copies everything that `serve` reads into one folder, see [Two servers](#two-servers).
- **`serve`**: the HTTP server (Ktor/Netty). It opens the index read-only.
- **`frontend/`**: a browser explorer (React + Vite) over the REST API.

The server decompiles nothing. It reads source and bytecode on demand from a read-only GitCraft store.

---

## Features

| Feature               | Description                                                                          |
|-----------------------|--------------------------------------------------------------------------------------|
| Mapping search        | Search over classes, methods and fields in one version, with the name in every namespace |
| Source search         | Full-text search over the decompiled sources of one version or of all versions       |
| Name translation      | One name, or a batch of keys, between namespaces                                     |
| Symbol diff           | Added, removed and renamed classes, methods and fields, and the ones with other modifiers |
| Source diff           | Changed files, and a unified or git patch of the source                              |
| Version history       | One class or member across every version, and the versions that changed a source file |
| Method body hash      | The versions of a range in which the body of a method changed                        |
| Compare Yarn/Mojmap   | Member-correspondence table for one class                                            |
| Bytecode              | ASM Textifier output for a class, in any namespace                                   |
| Source                | Decompiled `.java` from the artifact store                                           |
| Inheritance hierarchy | Supertypes and subtypes of a class, and what each method overrides                   |
| References            | Where a class, method or field is used                                               |
| Existence check       | Batch check that classes or members still exist in a version                         |
| Mixin target matrix   | A set of mixin targets checked against every version of a range                      |
| Source tokens         | Each `.java` identifier resolved to owner, name and descriptor                       |
| Blame                 | The version that last changed each line of a class source                            |
| Versions              | Indexed versions with namespaces, counts, data version and pack versions             |
| Resource explorer     | Every Minecraft resource of every version from 1.14 on, from a clone of `misode/mcmeta`. Optional |
| OpenAPI / Swagger     | `/openapi.json`, `/openapi.yaml`, and Swagger UI at `/docs`                          |
| Frontend explorer     | Browser UI over the mappings and the resources                                       |

---

## Requirements

- **JDK 21.** The server needs a JDK and not a JRE, because `/tokens` uses the Java compiler.
- **Node.js**, for the frontend.
- **Data on disk:**
  - `index` reads `artifact-store` (with `mappings/`, `mc-versions/`, `decompiled/<version>/`,
    `remapped-mc/<version>/`), plus `yarn`, `mojmap` and `intermediary`.
  - `serve` needs the index beside `database.path` (`mappinglens.db` gives `mappinglens-index.db`) and exits
    without it. During a request it reads jars from `artifact-store` or from the [packs](#packs).
  - The resource explorer needs a clone of `misode/mcmeta` at `resources.repo` and the index
    `mappinglens-resources.db`, which `index-resources` builds. Without them the `/api/v1/resources`
    endpoints answer `404 resources_disabled`.

`serve` does not read the index files of 13.x. Run `index` once to build the new index beside them. When the
new server answers, delete `mappinglens.db`, `mappinglens-search.db`, `mappinglens-sources.db`,
`mappinglens-refs.db` and `mappinglens-decl.db`.

### Packs

GitCraft needs the files of a version until the version is in the source repositories. After that only
this program reads the files. `pack` copies them into two SQLite files beside the index, which take much
less space:

| File                      | Contents                                                                      | Read by             |
|---------------------------|-------------------------------------------------------------------------------|---------------------|
| `mappinglens-jars.db`     | Classes and sources of every version, and the signatures of the libraries     | `serve` and `index` |
| `mappinglens-mappings.db` | The mapping files                                                             | `index`             |

`pack` compares each copy with its file, and a file with a difference stays out of the pack.
`-delete-after=<days>` deletes the files of the store that are older than that and lie in a pack. It also
deletes old files that nothing reads any more, such as `client.jar`. Without the option, `pack` deletes nothing.

The program looks for a file in the store first and in the packs second, so a new yarn build replaces the
packed one.

> **Caution.** Do not use `-delete-after` when another program reads the same store. GitCraft downloads
> and builds a deleted version again when a run names that version.

---

## Configuration

A HOCON file, `application.conf`, is created from the bundled template on first run. Every path is
overridable through an environment variable.

| Key                                                      | Default               | Env / CLI                               | Purpose                                                                              |
|----------------------------------------------------------|-----------------------|-----------------------------------------|--------------------------------------------------------------------------------------|
| `ktor.deployment.host`                                   | `0.0.0.0`             | `HOST`, `-host`                         | Bind address                                                                         |
| `ktor.deployment.port`                                   | `8080`                | `PORT`, `-port`                         | Port                                                                                 |
| `mappinglens.database.path`                              | `data/mappinglens.db` | `MAPPINGLENS_DB_PATH`                   | Folder and first part of the name of the index files                                 |
| `mappinglens.sources.artifact-store`                     | `data/artifact-store` | `MAPPINGLENS_ARTIFACT_STORE`            | Store root                                                                           |
| `mappinglens.sources.yarn-repo`                          | `data/yarn`           | `MAPPINGLENS_YARN_REPO`                 | Yarn source (indexing only)                                                          |
| `mappinglens.sources.mojmap-repo`                        | `data/mojmap`         | `MAPPINGLENS_MOJMAP_REPO`               | Mojmap source (indexing only)                                                        |
| `mappinglens.sources.intermediary-mappings`              | `data/intermediary`   | `MAPPINGLENS_INTERMEDIARY`              | Folder `mappings` of the intermediary repository, which can be a bare clone (indexing only) |
| `mappinglens.sources.unobfuscated-intermediary-mappings` | `""` (off)            | `MAPPINGLENS_UNOBFUSCATED_INTERMEDIARY` | Intermediary source for unobfuscated releases, a separate repository (indexing only) |
| `mappinglens.search.max-results`                         | `200`                 | n/a                                     | Upper bound for the search `limit`                                                   |
| `mappinglens.search.default-results`                     | `50`                  | n/a                                     | Default search `limit`                                                               |
| `mappinglens.indexing.initial-versions`                  | `[]` (all)            | n/a                                     | Versions the `index` command builds; **ignored by `serve`**                          |
| `mappinglens.indexing.mappings`                          | `"yarn,mojmap"`       | `MAPPINGS`                              | Named mappings the `index` command reads: `yarn`, `mojmap` or both                   |
| `mappinglens.indexing.only-releases`                     | `false`               | `ONLY_RELEASES`                         | Index the stable releases alone                                                      |
| `mappinglens.resources.repo`                             | `""` (off)            | `MAPPINGLENS_MCMETA_REPO`               | Clone of `misode/mcmeta`; empty disables the resource explorer                       |
| `mappinglens.cache.reference-indexes`                    | 2 per GB              | `CACHE_REFERENCE_INDEXES`               | Reference indexes, only for versions without prebuilt references                     |
| `mappinglens.cache.declarations`                         | 1 per GB              | `CACHE_DECLARATIONS`                    | Declaration graphs, only for versions without prebuilt declarations                  |
| `mappinglens.cache.name-maps`                            | 1 per GB              | `CACHE_NAME_MAPS`                       | Obfuscated-to-named maps, one per (version, namespace)                               |
| `mappinglens.cache.class-jars`                           | 250 per GB            | `CACHE_CLASS_JARS`                      | Class lists of the jars that `/tokens` reads                                         |
| `mappinglens.cache.open-jars`                            | 16 per GB             | `CACHE_OPEN_JARS`                       | Entry lists of the jars that the last requests read. Not on Windows                  |
| `mappinglens.cache.tokens`                               | 125 per GB            | `CACHE_TOKENS`                          | Resolved token lists, one per (version, class, namespace)                            |
| `mappinglens.cache.paths`                                | `2000`                | `CACHE_PATHS`                           | Resolved jar paths and library jar lists                                             |

The `cache` block limits what the server keeps in memory between requests. "Per GB" counts the gigabytes of the
heap (`-Xmx`), so a server with more memory keeps more.

`resources.repo` turns the resource explorer on. The indexer reads the branches `assets`, `diff`, `registries`
and `atlas`, and skips a branch that the clone does not have. To add a branch later, run
`git remote set-branches --add origin <branch>` and fetch again.

`indexing.only-releases` leaves out snapshots, pre-releases, release candidates, April Fools versions and the
`_unobfuscated` variants. When `indexing.mappings` leaves a mapping out, `/versions` reports that namespace as
absent.

---

## Running

```sh
# 1. Build the read-only index (the only writer of the database).
./gradlew run --args="index"

# 1a. Rebuild only the given versions. `-versions` overrides `indexing.initial-versions`;
#     a version whose files did not change also needs `-force`.
./gradlew run --args="index -force -versions=1.21.4,26.2"

# 1b. Build the resource index (optional). Needs mappinglens.resources.repo.
#     `-fts=content` skips the translation index, `-fts=none` skips both.
./gradlew run --args="index-resources"

# 1c. Pack the store (optional). `-delete-after=30` also deletes the files that are older than 30 days.
./gradlew run --args="pack"

# 1d. Copy what the server reads into a folder for a second server (optional).
./gradlew run --args="export -to=data/export"

# 2. Start the server. `serve` is the default when the first argument is absent or starts with '-'.
./gradlew run --args="serve"            # listens on :8080

# 3. Frontend (dev): Vite proxies /api -> http://localhost:8080
cd frontend
npm install
npm run dev                              # http://localhost:5173
npm run build                            # static bundle in dist/
```

`index` reads only the versions whose files in the store changed since the last run. A new yarn build, a new jar
and a new intermediary file are such changes. `index` exits with code 1 when a version failed. The other versions
are in the index then.

For production, deploy `dist/` as static files and proxy `/api` to a running `serve`. Set `X-Real-IP`
in the proxy to the client address, or all clients share one rate limit.

### Request log

`serve` writes one line for each request to its output, except for the health check. When
`MAPPINGLENS_REQUEST_LOG` names a folder, the same lines go to `requests-<date>.tsv` in that folder. The files
stay for 90 days and take 500 MB at most.

The columns are the time, the milliseconds, the status, the endpoint, the URL with the parameters, and the size
and the start of the body. The address of the client is not in the log.

This command shows the endpoints by their total time, the slowest requests and the most frequent ones of the last
7 days. Another number of days can follow the name.

```sh
docker compose -f docker/docker-compose.yml exec mappinglens /opt/top-requests.sh
```

### Feedback

`POST /api/v1/feedback` takes a wish or a bug report. The [skill](.github/skills/mappinglens/SKILL.md) tells an
agent to ask the user after the work, and to send what was missing. The body has four required fields: `feature`,
`reason`, `explanation` and `example`. The example is the wanted answer, as any JSON.

The server adds the time and writes one line of JSON to `feedback.jsonl`, in the folder of the
[request log](#request-log). Nothing deletes this file. Without the folder, the line goes only to the output of
`serve`. The address of the client is not in the file.

One client address can send 5 requests an hour, and all clients together 100 a day. One entry can have up to
20,000 characters. A restart of `serve` resets the limits.

---

## Docker

Two services. `mappinglens` keeps `serve` running and builds its own data: GitCraft fills the
artifact store and the source repositories, and `index` updates the index. `frontend` serves the
built bundle through nginx, which proxies `/api/` to `http://mappinglens:8080`.

```sh
docker compose -f docker/docker-compose.yml up -d --build
```

| Service       | Host port                             | Dockerfile                   |
|---------------|---------------------------------------|------------------------------|
| `mappinglens` | `8080`: API and Swagger UI at `/docs` | `docker/Dockerfile`          |
| `frontend`    | `3000`: UI                            | `docker/Dockerfile.frontend` |

| Directory under the `/data` volume | Contents                                                              |
|------------------------------------|-----------------------------------------------------------------------|
| `artifact-store/`                  | GitCraft's artifact store                                             |
| `repos/yarn`, `repos/mojmap`       | Git repositories of decompiled source                                 |
| `index/`                           | The index, the index of the resources and the packs                   |
| `mcmeta/`                          | Clone of `misode/mcmeta`, unless `MCMETA_BRANCHES` is empty           |
| `state/`                           | State of the update cycle                                             |
| `gradle/`                          | Gradle home for the GitCraft runs                                     |
| `requests/`                        | The [request log](#request-log) and the [feedback](#feedback)         |

`docker/entrypoint.sh` runs this cycle every `UPDATE_INTERVAL_SECONDS`:

1. It updates the two clones of intermediary.
2. When the Mojang manifest has a new version, GitCraft builds every version that the store lacks.
3. When yarn has a newer build of a version, GitCraft builds that version again. The names of the constants in the
   sources come from yarn, so the Mojmap sources are built again when they are older than their yarn.
4. When the program or a file of the store changed, `index` reads the changed versions. The next cycle tries a
   failed version again.
5. When a branch of mcmeta moved or the image is new, `index-resources` builds the resource index again.
6. When the main index changed, `serve` restarts. A new resource index needs no restart.
7. When `KEEP_FILES_DAYS` is set, `pack` runs after a change of the store, and else one time a day.

`serve` starts again 5 seconds after it exits. The container counts as healthy during the first index build.

An update of the image runs `index` once. When the format of the index changed, that run reads every version
again, and `serve` answers from the old rows meanwhile. After an update from 13.x, `serve` starts at the end of
the first run.

| Variable                  | Default                            | Purpose                                                          |
|---------------------------|------------------------------------|------------------------------------------------------------------|
| `UPDATE_INTERVAL_SECONDS` | `3600`                             | Pause between checks                                             |
| `MAPPINGS`                | `mojmap yarn`                      | Mappings to build and to index                                   |
| `ONLY_RELEASES`           | `false`                            | Stable releases alone                                            |
| `REFS`                    | `all`                              | Prebuilt references: `all`, `releases` or `none`                 |
| `DECL`                    | `all`                              | Prebuilt declarations: `all`, `releases` or `none`               |
| `KEEP_FILES_DAYS`         | none                               | Days that the files of GitCraft stay in the store after they are [packed](#packs); empty keeps every file and makes no packs |
| `MCMETA_BRANCHES`         | `assets diff registries atlas`     | mcmeta branches; empty turns the resource explorer off           |
| `MCMETA_FTS`              | `all`                              | Resource full-text tables: `all`, `content` or `none`            |
| `MCMETA_URL`              | `https://github.com/misode/mcmeta` | Where the clone comes from                                       |
| `PORT`                    | `8080`                             | `serve` port                                                     |
| `MAPPINGLENS_REQUEST_LOG` | `/data/requests`                   | Folder of the [request log](#request-log); empty writes no files |
| `MAPPINGLENS_*`           | paths under `/data`                | Same variables as outside the container                          |
| `GITCRAFT_JAVA_OPTS`      | none                               | JVM options for the GitCraft run                                 |
| `INDEX_JAVA_OPTS`         | none                               | JVM options for `index`                                          |
| `SERVE`                   | `true`                             | `false` builds the data and starts no server, see [Two servers](#two-servers) |
| `SERVE_MEMORY`            | `8g`                               | Heap of `serve`, at least `1g`                                   |
| `SERVE_JAVA_OPTS`         | none                               | More JVM options for `serve`                                     |

The build args `GITCRAFT_REPO` and `GITCRAFT_REF` set where GitCraft comes from. Every build of the image
takes the last commit of that branch.

> On an empty volume, the first run builds every version from nothing and takes days, and `serve`
> starts only once an index exists. An existing artifact store at `/data/artifact-store` makes that first
> build unnecessary.

### Two servers

One computer can build the data, and another one can answer the requests. The second one needs
5 GB of disk for 555 versions, 3 GB of memory and no GitCraft. Only the certificate for HTTPS needs the
internet. The two have no connection to each other: the second one runs from a copy of a folder.

1. On the first computer, export the data. The run takes about 15 minutes the first time and about one
   minute later. A server can answer meanwhile.

   ```sh
   docker compose -f docker/docker-compose.yml exec mappinglens \
       java -jar /opt/mappinglens/mappinglens.jar export -config=/data/config/application.conf -to=/data/export
   ```

2. Copy the folder to the second computer, for example with rsync. rsync sends only what changed.

   ```sh
   rsync -a --delete /path/to/data/export/ user@second:/path/to/export/
   ```

3. On the second computer, set the two paths and the domain in `docker/docker-compose.serve.yml`. The domain
   has to point to this computer, and the ports 80 and 443 have to be open. Caddy gets the certificate and
   renews it. Then start the server. After a later copy, run the same command with `restart mappinglens` in
   place of `up -d --build`.

   ```sh
   docker compose -f docker/docker-compose.serve.yml up -d --build
   ```

| Folder of the export               | Contents                                                      |
|------------------------------------|---------------------------------------------------------------|
| `index/mappinglens-index.db`       | The index                                                     |
| `index/mappinglens-resources.db`   | The index of the resources                                    |
| `index/mappinglens-jars.db`        | The [pack](#packs) with the classes and the sources           |
| `repos/yarn`, `repos/mojmap`       | Bare git repositories of the sources, for `blame` and `git fetch` |
| `mcmeta/`                          | A bare clone of `misode/mcmeta` for the resource explorer     |

The second server gives the same answers as the first one. Without `mcmeta/`, the resource explorer
is off, and the other endpoints work. The mapping files and the artifact store stay on the first computer,
because only the indexer reads them.

The heap of the second server is 2 GB (`SERVE_MEMORY`). A computer with 1 GB of memory is enough for a few
clients when `SERVE_MEMORY` is `512m`.

The [request log](#request-log) and the [feedback](#feedback) of the second server are in the volume `requests`.
`/opt/top-requests.sh` reads the log there.

`export` packs the store before it copies, so `KEEP_FILES_DAYS` can stay empty. When the first computer
answers no requests, set `SERVE` to `false` there.

The way in from the internet is HTTPS on port 443. The ports 3000 and 8080 have no encryption, so only the
second computer itself reaches them. For a server in a home network alone, remove the service `https` and
the `127.0.0.1:` in front of the two ports.

### Fetching the sources

The second server also serves the source repositories, for `git clone` and `git fetch`. nginx serves
them as files. No git program runs on the server, and a push is not possible.

1. Clone `mojmap` or `yarn`.

   ```sh
   git clone --mirror https://mappinglens.example.com/git/mojmap
   ```

2. After a later export, fetch the new versions in the clone.

   ```sh
   git fetch --prune
   ```

The history changes. When Yarn for a version is published, the commit of this version and all later
commits get new ids, and their tags move. A mirror follows on its own. In a clone with a working tree, run
`git fetch --tags --force`, then `git reset --hard origin/master`. The reset discards local changes.

The server answers without a git program, so `--depth` and `--filter` do not work. A full clone takes 34 MB
for `mojmap` and 55 MB for `yarn`. Git for Windows prints `unable to unlink` a few times during the first
clone. The clone is complete nevertheless.

### The skill for coding agents

The explorer serves the skill of `.github/skills` at `/skill.md`. nginx writes the address of the server into the
text, so the saved file needs no change. The two reference files are at `/reference/endpoints.md` and
`/reference/responses.md`, and the skill links to them.

```sh
curl --create-dirs -o ~/.claude/skills/mappinglens/SKILL.md https://mappinglens.example.com/skill.md
```

The explorer also passes `/health`, `/docs`, `/openapi.yaml` and `/openapi.json` on to the API, because the skill
names them.

---

## Endpoints

Base prefix: `/api/v1`. Every endpoint is `GET` unless noted. `{className...}` and `{name...}` take the rest of
the path as a class internal name. A class name can have slashes or dots everywhere, and `Outer.Inner` names a
nested class.

This section has the main rules. The [endpoint reference](.github/skills/mappinglens/reference/endpoints.md)
has every parameter and special case, and the [response reference](.github/skills/mappinglens/reference/responses.md)
has example answers.

### Feedback endpoint

| Endpoint                | Description                                                                              |
|-------------------------|------------------------------------------------------------------------------------------|
| `POST /api/v1/feedback` | Stores a wish or a bug report, see [Feedback](#feedback); `204`, or `429` over the limit |

### Meta (not rate-limited)

| Endpoint            | Description                                                                              |
|---------------------|------------------------------------------------------------------------------------------|
| `GET /`             | Text pointer to `/docs` and `/openapi.json`                                              |
| `GET /health`       | `{status, version, versions, latestRelease, indexedAt}`, or `503` when the index is not readable |
| `GET /openapi.json` | OpenAPI 3.1 as JSON                                                                      |
| `GET /openapi.yaml` | OpenAPI 3.1 as YAML                                                                      |
| `GET /docs`         | Swagger UI                                                                               |

### Versions

| Endpoint                         | Description                                                                |
|----------------------------------|----------------------------------------------------------------------------|
| `GET /api/v1/versions`           | All versions, with namespace flags and counts, semver order (newest first) |
| `GET /api/v1/versions/latest`    | The newest release                                                         |
| `GET /api/v1/versions/{version}` | Metadata for one version (`404 version_not_found`)                         |
| `GET /api/v1/classes/{version}`  | Every class of a version, with its name in every namespace                 |

A **variant** (`<id>_unobfuscated`) is a second copy of a build that is already in the list, and `variantOf` names
that build. The version list, `/history` and the default version leave variants out. `includeVariants=true`
adds them on `/versions`, `/history` and `/references`. A variant always answers by its own name.

`protocolVersion`, `dataVersion`, `resourcePackVersion`, `dataPackVersion` and `javaVersion` come from
the `version.json` of the game. The pack versions are strings such as `88.0`. A field is null when the version
does not publish the number.

### Search

| Endpoint                    | Description                                                                      |
|-----------------------------|----------------------------------------------------------------------------------|
| `GET /api/v1/search`        | Search over classes, methods and fields in one version                           |
| `GET /api/v1/search/source` | Full-text search over the decompiled sources of one version or of all versions   |

Parameters of `/search`: `q` (required), `version` (default: the latest release), `type`
(`class`/`method`/`field`/`all`), `namespace` (`yarn`/`mojmap`/`intermediary`/`all`), `limit` (1 to 200,
default 50), `offset`, `exact`, `includeSynthetic` (default `false`).

- `q` accepts `Owner#member`, `Owner.member` and `Owner/member`. Such a query covers the supertypes of the owner.
- A member row has the descriptor in every namespace. A key with `yarnDescriptor` or `mojmapDescriptor` fits
  `/exists` without a change.
- A higher `score` is better. It compares the results of one call only.
- `includeSynthetic=true` adds the bodies of lambdas.

Parameters of `/search/source`: `q` (required), `namespace` (`yarn`/`mojmap`, default `mojmap`), `version`,
`limit` (1 to 100, default 20) and `offset`.

- A file matches when it holds the words of `q` in this order. Case and the characters between the words do not
  matter.
- Each result is one file with its first five matching lines. `totalFiles` counts every file that matches.
- Without `version` the search covers every version. `firstVersion`, `lastVersion` and `versions` tell which
  versions match, and the lines come from `lastVersion`.

### Translate

| Endpoint                                | Description                                                                                           |
|-----------------------------------------|-------------------------------------------------------------------------------------------------------|
| `GET /api/v1/translate`                 | Translates a name between namespaces (`name`, `from`, `to`, `version?`, `type=auto`)                  |
| `GET /api/v1/translate/class/{name...}` | Shortcut for a class translation (`from`/`to` default to `yarn` to `mojmap`)                          |
| `POST /api/v1/translate/{version}`      | Batch key translation; body `{from, to, keys[]}`; response `{results:[{key, translated, type, intermediary}]}` |

The batch form takes up to 2000 keys: a class internal name, or `owner:name:descriptor`. `translated` is the whole
key in `to`, so it fits `/exists/{version}` without a change. A key without a descriptor gives
`translated: null` when the name is overloaded.

### Diff

| Endpoint                 | Description                                                                                                      |
|--------------------------|------------------------------------------------------------------------------------------------------------------|
| `GET /api/v1/diff`       | Symbol diff (added, removed, renamed, access changed) plus a summary                                             |
| `GET /api/v1/diff/files` | Changed files (`format=json`), or a raw patch (`format=patch`/`git`)                                             |
| `GET /api/v1/diff/patch` | Unified or git patch of the source (`path`/`file`/`function` filters, `context`, `limit`), or JSON with metadata |

Parameters: `from`, `to` (required), `namespace`, `type`, `package`, `class`, `changeType`, `limit`. `/diff`
accepts `yarn`, `mojmap` and `intermediary`, and the other two accept `yarn` and `mojmap`. They return
`422 namespace_unavailable` when one of the versions does not have the namespace.

- `package` is a package-path prefix. `class` is exactly one class by internal name, and the answer lists its
  members. `class` wins when both are given.
- `accessChanged` lists the declarations with another visibility, or with another `static`, `final` or
  `abstract`. `changeType=access` keeps this list alone. The obfuscation widens the access of some members, and
  the diff over the obfuscation border does not report such a difference.
- `lines=true` on `/diff/files` adds `linesAdded` and `linesRemoved` to each modified file.
- A patch without `limit` holds every changed file, which can be 40 MB between two releases.
- `ignoreWhitespace` hides the hunks that differ only in whitespace and line breaks.
- `function` limits a patch to the declarations of one method, given as `tick` or `Entity#tick`.

### Version history

| Endpoint                               | Description                                                                            |
|----------------------------------------|----------------------------------------------------------------------------------------|
| `GET /api/v1/history?q=<key>`          | One class or member across every indexed version, as ranges (`spans`) sharing an answer |
| `GET /api/v1/history/source?q=<class>` | The versions with another source file of one class                                      |

Parameters: `q` (required, repeatable up to 50: a class internal name or `owner:name`), `namespace`
(default `mojmap`), `from`/`to` in any order, `releasesOnly`, `includeVariants`.

The response has one entry per `q`. Each `span` is a run of consecutive versions with the same answer: `from`,
`to`, `versions`, `present`, and the names in this run.

- A class is tracked by its intermediary name, so a rename or a package move stays one history.
- An unobfuscated release (after 1.21.11) has intermediary names only when
  `sources.unobfuscated-intermediary-mappings` is set. Without them, a class that was renamed after 1.21.11 has
  no earlier history.
- `present: false` with an `owner` means that the class declares no such member. `owner: null` means that the
  class is gone. `reason: "inherited"` means that the supertype in `declaredIn` declares the member.
- `/history` reads the mapping index, and `/exists` reads the jar. When the two disagree, the jar is right.

`/history/source` takes one class. The response is `{query, namespace, versions, changes[]}`. Each change has
`version`, `previous`, `change` (`added`, `modified`, `moved` or `removed`) and `path`. The pair `previous` and
`version` fits `/diff/patch`.

### Method body hash

| Endpoint                       | Description                                                                     |
|--------------------------------|---------------------------------------------------------------------------------|
| `GET /api/v1/bodyhash?q=<key>` | One method's body hashed for each version of a range, equal neighbors collapsed |

Parameters: `q` (required, repeatable up to 50: `owner:name` or `owner:name:descriptor`),
`namespace` (`yarn`/`mojmap`, default `mojmap`), `from` and `to` (both required), `releasesOnly`,
`includeVariants`, `normalize` (`named` or `intermediary`). The range has at most 60 versions.

The answer shows whether the behavior changed. `/diff/patch` cannot show this, because it also reports the
differences that come from the decompiler. `hash` is null where the version has no such method.
`normalize=intermediary` keeps the hash over a class rename or a package move.

- A change inside a lambda does not change the hash of the method around it.
- The border of the obfuscation breaks a span in both modes.

### Mixin target matrix

| Endpoint                | Description                                                     |
|-------------------------|-----------------------------------------------------------------|
| `POST /api/v1/validate` | A set of mixin targets checked against every version of a range |

Query parameters: `from` and `to` (both required), `releasesOnly`, `includeVariants`. The range has at most 60
versions. The body is `{namespace, targets: [{id, owner, method, descriptor?, at?}]}` with at most 50 targets.
`at` is `{value, target}`, where `value` is `INVOKE` or `FIELD` and `target` is `owner:name:descriptor`.

Each span of the answer is `{from, to, versions, status, atCount, closest, movedTo}`:

- `ok`: the method is there, and so is the instruction of `at`. `atCount` tells how many times.
- `renamed`: the name is there under another descriptor, which is in `closest`.
- `inherited`: a supertype declares the method. A mixin has to name the supertype in `closest`.
- `call_moved`: the method is there, but the instruction of `at` is not. `movedTo` names the method that holds
  the call now. `/exists` cannot find this case, because every signature is the same.
- `missing`: there is neither the method nor a near declaration.

An `@At` value that does not name one instruction (`HEAD`, `RETURN`, `CONSTANT`) is rejected.

### Compare

| Endpoint                                       | Description                                                       |
|------------------------------------------------|-------------------------------------------------------------------|
| `GET /api/v1/compare/{version}/{className...}` | Member-correspondence table between Yarn and Mojmap, for one class |

`from` (default `yarn`) is the namespace of the class name. `to` has no effect on the result.

The answer also has the members that only one side names. The `status` of a member is `matched`, `yarnOnly`,
`mojmapOnly`, `unmappedYarn`, `synthetic`, `initializer` or `unmapped`. The `presence` of the class is `both`,
`yarn_only` or `mojmap_only`. `access` holds the modifiers. The status is `422` when the version does not have the
namespace `from`.

### Bytecode and source

| Endpoint                                        | Description                                                                                                    |
|-------------------------------------------------|----------------------------------------------------------------------------------------------------------------|
| `GET /api/v1/bytecode/{version}/{className...}` | Disassembled bytecode (ASM Textifier); `namespace`, `format=text/json`                                         |
| `GET /api/v1/source/{version}/{className...}`   | Decompiled `.java`; `namespace=yarn/mojmap`, `format=text/json`                                                |
| `GET /api/v1/tokens/{version}/{className...}`   | `{source, tokens}`: each identifier resolved to owner, name and descriptor; `namespace`, `format=text/json`    |

`/source` also finds a class by its simple name (`ZombifiedPiglin`) when only one class has that name. The field
`class` names the class of the answer. For an ambiguous or unknown name, the `404` lists the candidates.
`format=text` on `/tokens` returns TSV.

### Blame

| Endpoint                                     | Description                                                |
|----------------------------------------------|------------------------------------------------------------|
| `GET /api/v1/blame/{version}/{className...}` | The version that last changed each line of the class source |

`lines` holds one number per line, which is an index into `versions`. `className` resolves as it does for
`/source`. A version without a source repository returns `404`.

### Hierarchy and references

| Endpoint                                         | Description                                                                                                                    |
|--------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------|
| `GET /api/v1/hierarchy/{version}/{className...}` | Supertypes and subtypes of a class (nodes/edges); `namespace=yarn/mojmap`                                                      |
| `GET /api/v1/overrides/{version}/{className...}` | The methods that each method of a class overrides, and the methods that override it; `namespace=yarn/mojmap`                   |
| `GET /api/v1/references/{version}?q=<key>`       | Uses of classes or members (`q` is `owner` or `owner:name:descriptor`, repeatable); `namespace`, `releasesOnly`, `to`, `depth`, `overrides` |
| `POST /api/v1/references/{version}`              | The same call with the targets in a body, up to 2000; `QUERY` is accepted here too                                             |
| `GET /api/v1/diff/references?from=&to=&q=`       | How the sites using a class or member changed between two versions; `{changes: {added, removed, moved}}`                       |
| `POST /api/v1/exists/{version}`                  | Batch existence check; body `{namespace, members[]}`; response `{results:[{key, exists, closest, reason, candidates}]}`        |
| `POST /api/v1/validate?from=&to=`                | The same check over a range, plus the injection point (see [Mixin target matrix](#mixin-target-matrix))                        |

`/overrides` leaves out the methods without relatives and the overrides of JDK methods, such as `toString`. The
descriptors of an override and of the overridden method can differ.

Rules of `/references`:

- `resolved: false` means that the group is not an answer about the target. The key has no descriptor, or the
  index does not know the member. `candidates` then lists the keys that match.
- A member key answers for the declaring class and for every subtype that inherits the member. `via` names the
  subtype in the call instruction. Write an `@At` target with the class in `via`.
- `overrides=true` adds the calls of every method that the target overrides or that overrides it.
- `count` is the number of instructions in one site, which `@At(ordinal = N)` numbers from 0.
- A call inside a lambda has the enclosing method in `member` and the body of the lambda in `synthetic`.
- `depth` above 1 adds `paths`, the chains of callers, at most 200.
- `GET` takes up to 25 `q` values. The range can have at most 25 versions without prebuilt references.
- An answer holds at most 500,000 references for each GB of `SERVE_MEMORY`, up to 2,000,000. A call that finds
  more gets a 400.

`/diff/references` groups the sites by their method. `moved` pairs a removed site with an added one when both
reach the same members.

`/exists` takes up to 2000 keys. For a missing key, `closest` holds the nearest declaration, and `reason` tells the
difference:

- `inherited`: a supertype declares this signature. The call still resolves, but a `@Shadow` has to name the
  supertype.
- `descriptor`: the owner declares this name with another descriptor.
- `kind`: the owner declares a field with this name and not a method, or the other way round.

A key without a descriptor answers with `candidates`, every declaration with that name. With `to`, the answer has
one object for each version of the range. A version without a named jar has `reason: "no-jar"`.

### Resources

| Endpoint                         | Description                                                                                  |
|----------------------------------|----------------------------------------------------------------------------------------------|
| `GET /api/v1/resources/versions` | The versions in the resource index, newest first, with the branches of each                  |
| `GET /api/v1/resources/tree`     | One directory level of one version                                                           |
| `GET /api/v1/resources/file`     | The bytes of one file, with a `Content-Type` from the extension and the blob id as ETag      |
| `GET /api/v1/resources/diff`     | Every path that differs between two versions, with the blob id on each side                  |
| `GET /api/v1/resources/history`  | The version ranges over which one path held each of its contents                             |
| `GET /api/v1/resources/search`   | Full-text search over the contents (`type=content`) or the translations (`type=translation`) |

Parameters: `branch` (`assets`, `diff`, `registries` or `atlas`, default `assets`), `version`,
`from`/`to`, `path`, and `q`/`type`/`version`/`limit` on search. A version can be the mcmeta id
(`26.3-snapshot-9`), the mcmeta name (`26.3 Snapshot 9`) or the MappingLens version id.

The server makes no text diff of resources. Read the file at both versions and compare them. Without a clone or
its index, every endpoint answers `404 resources_disabled`.

---

## General contract rules

- **Default version** (search, translate): the latest `release` by semver order.
- **Errors:** one `ApiError { error, message, status }` shape, where `status` repeats the HTTP code:
  `400 invalid_query`, `404 not_found`, `422 namespace_unavailable`. An unknown version returns `404`.
- **Response formats:** JSON by default. `format=text` returns `text/plain`, and `format=patch` or `git` returns
  `text/x-diff`.
- **Namespaces:** `yarn`, `mojmap`, `intermediary`, `obfuscated` (alias `obf`).
- **`hasIntermediary`** is true for every version with yarn. An unobfuscated release without yarn has intermediary
  names only when `sources.unobfuscated-intermediary-mappings` is set.
- **`hasMojmap`** is also true on unobfuscated releases. There `obfuscated` and `mojmap` return the same name.
- **Rate limit:** 200 requests per 60 seconds on `/api/v1` for each client address. `/feedback` has a
  [limit of its own](#feedback). Behind a proxy the address comes from `X-Real-IP`, which the server reads only
  from a loopback or private address.
- **Caching:** a successful `GET` under `/api/v1` can be cached for an hour, and `/resources/file` for a month.
- **CORS:** pages of every origin can call the API.
- `totalResults` of `/search` is the size of the current page, not the total number of matches.

---

## What the index stores

`mappinglens-index.db` holds everything but the resources. It stores each content one time, and a version is a
list of the numbers of its contents. Source and bytecode are not in the index.

| Tables                                | Contents                                                                      |
|---------------------------------------|-------------------------------------------------------------------------------|
| `versions`, `parts`                   | The versions, their metadata, and the files that each one was read from       |
| `strings`, `classes`, `official`      | The names in every namespace, with the access flags                           |
| `decls`                               | Declarations for `/exists` and `/hierarchy`. `-decl=releases` or `-decl=none` limits them |
| `refs`                                | References for `/references`. `index` builds them for the releases, `-refs=all` for every version, `-refs=none` for no version |
| `texts`, `yarn_words`, `mojmap_words` | The words of the source files                                                 |

A version without `decls` or `refs` still answers, but the server has to read the whole jar for the first question
about that version.

`mappinglens-resources.db` holds the paths, the version ranges and the search words of the resources. The bytes
come from the clone.

The mapping files do not name everything, so the indexer also reads the declarations from the jar of each version:

- An override takes the names of the nearest declaration above it.
- A class or a member that keeps its official name has that name in every namespace.
- The classes and members that only the jar has are in the index too.

---

## Future plan

1. **Frontend: full explorer.** A drill-down view over `/compare`, optional `translate` integration,
   and possibly serving `dist/` from Ktor itself.
2. **Search quality.** Better ranking: mapped over intermediary over obf, with a class/owner bonus.
3. **Commit-accurate diff and history** through JGit, on top of the current jar-based hot path.
4. **Phase 5 (low priority).** In-browser deobfuscation and decompilation, for versions without a
   ready jar.
