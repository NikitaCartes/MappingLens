import { useEffect, useEffectEvent } from "react";

/** The address bar holds the current view, so a copied address, a refresh or Back opens the same one. */
export const readLink = () => new URLSearchParams(window.location.search);

let step = false;

/**
 * The next change of the address becomes a new entry of the browser history, and Back returns to the
 * address of now. Without this call a change replaces the address, as for a typed letter or a moved cursor.
 */
export const startStep = () => {
  step = true;
};

/** Calls `restore` with the address that Back or Forward went to. */
export function useRestore(restore: (link: URLSearchParams) => void): void {
  const onPop = useEffectEvent(() => {
    step = false;
    restore(readLink());
  });
  useEffect(() => {
    const listener = () => onPop();
    window.addEventListener("popstate", listener);
    return () => window.removeEventListener("popstate", listener);
  }, []);
}

/** Merges `params` into the address. An empty value removes its parameter. */
export function updateLink(params: Record<string, string | number | null | undefined>): void {
  const next = readLink();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === "") next.delete(key);
    else next.set(key, String(value));
  }
  // A query string may hold these characters as they are, and class names are made of them.
  const query = next.toString().replace(/%(2F|24|3A|3B)/g, decodeURIComponent);
  const search = query && `?${query}`;
  if (search === window.location.search) return;
  window.history[step ? "pushState" : "replaceState"](null, "", window.location.pathname + search);
  step = false;
}
