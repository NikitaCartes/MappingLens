import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import App from "./App";
import "./index.css";

// An update of the server removed the files that an open page still asks for. The address and the
// session hold the view, so the new page shows the same one.
window.addEventListener("vite:preloadError", () => {
  // One reload in a minute, so a file that stays missing does not reload the page forever.
  if (Date.now() - Number(sessionStorage.getItem("reloaded")) < 60_000) return;
  sessionStorage.setItem("reloaded", String(Date.now()));
  window.location.reload();
});

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
