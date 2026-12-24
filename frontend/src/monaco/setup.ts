import { loader } from "@monaco-editor/react";
import * as monaco from "monaco-editor/esm/vs/editor/editor.api.js";
// The editor with its commands, and the two languages of the explorer. The root of the package would
// add 80 languages and the services for CSS, HTML and TypeScript.
import "monaco-editor/esm/vs/editor/edcore.main.js";
import "monaco-editor/esm/vs/basic-languages/java/java.contribution.js";
import "monaco-editor/esm/vs/language/json/monaco.contribution.js";
import MonacoWorker from "monaco-editor/esm/vs/editor/editor.worker.js?worker";
import JsonWorker from "monaco-editor/esm/vs/language/json/json.worker.js?worker";
import { registerLanguages } from "./languages";

// Bundle Monaco locally instead of loading it from a CDN.
loader.config({ monaco });
globalThis.MonacoEnvironment = {
  getWorker(_id, label) {
    // The base worker does not know JSON, and without its own worker a JSON file neither folds nor validates.
    return label === "json" ? new JsonWorker() : new MonacoWorker();
  },
};
registerLanguages();
