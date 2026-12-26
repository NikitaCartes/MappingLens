---
name: mappinglens
description: 'Use when: working with MappingLens, Minecraft mappings, Yarn, Mojmap, Intermediary, obfuscated names, mapping search, namespace translation, cross-version mapping diffs, source lookup, bytecode inspection, or Minecraft resources (assets, textures, sounds, the integrated datapack, registries, translations) and how they changed between versions, via the MappingLens REST API at 127.0.0.1:8080.'
argument-hint: 'mapping task, name, namespace, version, or version diff'
---

# MappingLens

MappingLens is a read-only REST API for Minecraft mappings across Yarn, Mojmap, Intermediary and
obfuscated namespaces, plus the game's resource files. Base URL: `127.0.0.1:8080`.

Two reference files hold the detail. Read the one the task needs, not both:

- `reference/endpoints.md` — parameters and behavior of every endpoint.
- `reference/responses.md` — one example response per endpoint.

The machine-readable contract is served live at `GET /openapi.yaml`.

## When to Use

- Translate or search names across `yarn`, `mojmap`, `intermediary` and `obfuscated`.
- Track one class or member across every indexed version at once: first appearance, renames, moves,
  removal.
- Compare two versions: mapping elements, source files, a real source patch, or call sites.
- Read decompiled source, bytecode, an inheritance graph, or resolved source tokens.
- Check that mixin and shadow targets still hold, in one version or across a range.
- Read a Minecraft resource of any version from 1.14 on (model, blockstate, texture, sound, loot
  table, recipe, registry dump, language file), say when it changed, and find a translation key by
  the text it carries.

Do not use MappingLens as an authority for general Minecraft gameplay facts. It covers names,
mappings, source paths, diffs, bytecode and source lookup, and the game's resource files.

MappingLens answers vanilla Mojang declarations only. NeoForge/Fabric-patched members (for
example `getExpDrop`), loader APIs (`fabric-api`, NeoForge events, `MixinExtras`), `@Slice`/LDC
anchors and `fabric.mod.json` constraints are out of scope.

## General Workflow

1. When the user gives no version and the exact version matters, pick the latest indexed
   release without dumping the whole list: `GET /api/v1/versions/latest`, or
   `GET /api/v1/versions?releasesOnly=true&idPrefix={prefix}` to narrow first. Ask instead
   when the ambiguity would change the answer.
2. Prefer `/api/v1/search` when the namespace, type, owner class or exact name is uncertain. Prefer
   `/api/v1/translate` when both namespaces are known.
3. For version-to-version changes, pick by need: `/api/v1/diff` for mapping elements,
   `/api/v1/diff/files` for source file movement, `/api/v1/diff/patch` for a git-style source diff.
4. For implementation details, read `/api/v1/source/{version}/{className}` first. Use bytecode only
   when source is missing or instruction-level detail is required.
5. URL-encode query parameters and slash-containing path values. Keep JVM-style slash-separated
   class names unless the calling tool requires escaping.
6. Treat every endpoint as read-only, except `/feedback`. Do not assume every Minecraft version or
   namespace is indexed. Handle `404` and empty results explicitly.
7. When the work is done, go through [Feedback](#feedback).

## Recipe: update a mod to a new version

1. `POST /api/v1/validate?from={old}&to={new}&releasesOnly=true` with every mixin target the mod
   declares. One call answers the whole range, and the `at` block catches an injection point that
   moved while the signature stayed.
2. For anything that came back `call_moved` or `missing`, ask
   `/api/v1/references/{old}?q={key}&to={new}&releasesOnly=true` to see which sites the call left and
   which it arrived at.
3. For a class that changed a lot, `GET /api/v1/diff?from={old}&to={new}&class={internalName}` lists
   its added, removed and renamed members by name, and the members whose modifiers changed. A member
   that became `private` or `final` breaks an access widener or an override.

Three traps, all detailed in `reference/endpoints.md`:

- **`/validate` proves only the targets that were sent.** An all-`ok` report is not a coverage
  report. Build the list from the mod's own `@At` annotations and match by `@At(target = ...)`.
- **A key without a descriptor does not resolve.** `/references` says so with `resolved: false` and
  `/exists` with `candidates[]`. Resolve out of `candidates` first, then re-send.
- **Validate with `minecraft_version`, not the Stonecutter/TOML section key.** `1.20.3` to
  `1.20.4`, not `1.20.3-fabric` to `1.20.4-fabric`.

## Endpoint index

All paths take the `/api/v1` prefix unless noted.

- **Names**: `/search`, `/search/source` (text in the decompiled sources), `/translate`, `POST /translate/{version}` (up to 2000 keys),
  `/classes/{version}`.
- **Across versions**: `/history` (one key, every version, as spans), `/history/source` (the versions
  that changed the source file of a class), `/diff` (mapping elements),
  `/diff/files`, `/diff/patch` (real source patch), `/diff/references` (call sites), `/bodyhash`
  (did a body change), `/blame/{version}/{className}` (which version last touched each line).
- **One version**: `/compare/{version}/{className}` (Yarn and Mojmap member by member), `/source`,
  `/bytecode`, `/tokens`, `/hierarchy`, `/overrides` (what each method overrides and what overrides it),
  `/references/{version}`, `POST /exists/{version}`.
- **Mixins**: `POST /validate` over a range, `POST /exists/{version}` for one version, `/references`
  and `/diff/references` for the `@At(target = ...)` half.
- **Resources**: `/resources/versions`, `/tree`, `/file`, `/diff`, `/history`, `/search`.
- **Meta**: `/versions`, `/versions/{version}` (single-version counts for a deployment probe), and
  `GET /health` (program version, indexed versions, latest release, last index run; not rate-limited), `/openapi.yaml`,
  `/openapi.json`, `/docs`. Probe features via `/resources/versions`
  (`404 resources_disabled` when disabled).
- **Feedback**: `POST /feedback` (a wish or a bug, see [Feedback](#feedback)).

The resource endpoints are optional and answer `404 resources_disabled` on a deployment that carries
no mcmeta clone. Their version ids are mcmeta's own (`26.3-snapshot-9`), and a MappingLens version id
is accepted as well, so `/api/v1/resources/versions` is the list to check first.

## Rate limits and caching

`/api/v1` is rate-limited to 200 requests per 60 seconds for each client; exceeding it returns `429`.

Successful `GET` responses are served with `Cache-Control: public, max-age=3600`, so reuse results
across a session rather than refetching. An indexer run adds versions and changes the names of a
version whose yarn build is new. `/resources/file` is the exception at a month.

## Response Handling

- `200`: use the JSON directly. Summarize only the fields the question needs.
- `400`: check parameter names, enum values and URL encoding.
- `404`: the version, class, mapping entry, source or bytecode may not be indexed. Try search first,
  or report that there is no indexed match.
- `422` (`/compare`, `/diff/files`, `/diff/patch`, `/search/source`): the requested namespace is unavailable for one of
  the versions. Check `GET /api/v1/versions`.
- Empty results: an empty array can mean the query was not resolvable rather than that the answer is
  empty. `/references` marks that with `resolved: false` and `/exists` with `candidates[]`. Check
  those before reporting a negative, then broaden with `namespace=all`, `type=all`, or by dropping
  `exact=true`.
- Search recall: FTS matches prefix-on-token, so a mid-name substring misses. Use simple names,
  `exact=true` for an exact-name lookup, and `namespace=all` when the namespace is uncertain. An
  inherited member resolves under its declaring class. Unknown query parameters are ignored.
- Span `versions` (`/history`, `/bodyhash`, `/validate`) counts the versions in the span.

## Answering Guidelines

- Include the version, namespace direction and element type when relevant.
- If several candidates match, show the top few and say why the chosen one is likely correct.
- For translations, also report the intermediary and obfuscated names when present. They are stable
  anchors.
- For diffs, separate `added`, `removed`, `renamed` and `accessChanged`, and check the `truncated`
  flag: `limit` cuts each bucket while `summary` counts the whole diff.
- Do not fabricate mappings when MappingLens returns no result. Say that no indexed result was found
  and suggest a broader query.

## Feedback

After the work, look back at the requests to MappingLens. Which function was missing? Which answer was
wrong? Which question took many requests? When there is nothing to report, skip this section.

1. Write one entry for each wish or bug, with these four fields:
   - `feature`: the missing function, or the bug.
   - `reason`: the task that needs it, and what the task costs without it.
   - `explanation`: how it works, with the parameters and the special cases. For a bug, the request that
     was sent and what is wrong in its answer.
   - `example`: the answer as it should look, as JSON with real data.
2. Leave out the project of the user: no names, no paths, no code.
3. Show the entries to the user and ask whether to send them. **Without a yes, send nothing.**
4. Send each entry on its own to `POST /api/v1/feedback`. The answer `204` means that the server has it.

```json
{
  "feature": "GET /hierarchy/{version}/{className} takes `to` and answers for a range of versions",
  "reason": "A port from 1.20.2 to 1.21.2 has to know where the superclass of Boat changed. Today that takes one request for each version.",
  "explanation": "With `to`, the answer has one span for each run of versions with the same superclass, oldest first. `releasesOnly` works as in /exists.",
  "example": {
    "class": "net/minecraft/world/entity/vehicle/Boat",
    "namespace": "mojmap",
    "spans": [
      {"from": "1.20.2", "to": "1.20.2", "superclass": "net/minecraft/world/entity/Entity"},
      {"from": "1.20.3", "to": "1.21.1", "superclass": "net/minecraft/world/entity/vehicle/VehicleEntity"},
      {"from": "1.21.2", "to": "1.21.2", "superclass": "net/minecraft/world/entity/vehicle/AbstractBoat"}
    ]
  }
}
```

One client can send 5 entries an hour, each with up to 20,000 characters. After a `429`, do not try again.
Tell the user which entries were not sent.
