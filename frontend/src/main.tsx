import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import * as monaco from "monaco-editor";
import { loader } from "@monaco-editor/react";
import MonacoWorker from "monaco-editor/esm/vs/editor/editor.worker.js?worker";
import JsonWorker from "monaco-editor/esm/vs/language/json/json.worker.js?worker";
import App from "./App";
import { registerLanguages } from "./monaco/languages";
import "./index.css";

// Bundle Monaco locally instead of loading it from a CDN.
loader.config({ monaco });
globalThis.MonacoEnvironment = {
  getWorker(_id, label) {
    // The base worker does not know JSON, and without its own worker a JSON file neither folds nor validates.
    return label === "json" ? new JsonWorker() : new MonacoWorker();
  },
};
registerLanguages();

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
