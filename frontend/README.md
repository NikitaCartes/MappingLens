# MappingLens frontend

A linkie-style Minecraft mappings explorer for the MappingLens API. Search a class,
method, or field for any indexed version and see its name in every namespace
(Mojmap, Yarn, Intermediary, Obfuscated) side by side — each result row *is* the
cross-namespace comparison.

The frontend is backed entirely by the MappingLens REST API; it does no decompilation
of its own. (The in-browser decompiler/code-viewer is a separate project, `mcsrc`.)

The address holds the state of the page: the version, the search, the open tab with its line, the
compared pair or the resource. A copied link opens the same view. The other tabs live in the session
storage of the browser.

Back and Forward of the browser go from view to view: another class, tab, page, file or version. A typed search
and a moved cursor are no steps of their own.

"/" and Ctrl+K go to the search. The arrow keys walk through the results, and Enter opens the first one.

The buttons above the source open the references, the hierarchy and the history of the class. The context
menu of the source view opens the definition (also F12 or Ctrl+Click), the references, the
hierarchy, the history of a symbol and the check of a mixin target over a range of versions.

Ctrl+F12 lists the methods and the fields of the class. An arrow next to a method leads to the methods that it
overrides and to the methods that override it. The pointer on a name shows its type and its class. The pointer on
a number shows its hexadecimal form and its color.

In Compare, F7 and Shift+F7 go to the next and the previous change, also over the border of a file.

## Develop

In dev, Vite proxies `/api` → `http://localhost:8080` (see `vite.config.ts`).

```sh
# 1. build the read-only index and start the API (from the repo root)
./gradlew run --args="index"
./gradlew run --args="serve"      # listens on :8080

# 2. start the frontend
cd frontend
npm install
npm run dev                        # http://localhost:5173
```

## Build

```sh
npm run build       # type-checks (tsc), then emits a static bundle to dist/
npm test            # the check of the numbers under the pointer
```

Deploy `dist/` as static files and route `/api` to a running `mappinglens serve`
instance (reverse proxy, or have Ktor serve the static bundle).
