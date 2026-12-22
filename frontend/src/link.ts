/**
 * The address bar holds the current view, so a copied address or a refresh opens the same one.
 *
 * ponytail: the address is replaced and never pushed, so Back leaves the page. Push it, and restore
 * the state on `popstate`, if Back between the views is wanted.
 */
export const readLink = () => new URLSearchParams(window.location.search);

/** Merges `params` into the address. An empty value removes its parameter. */
export function updateLink(params: Record<string, string | number | null | undefined>): void {
  const next = readLink();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === "") next.delete(key);
    else next.set(key, String(value));
  }
  // A query string may hold these characters as they are, and class names are made of them.
  const query = next.toString().replace(/%(2F|24|3A|3B)/g, decodeURIComponent);
  window.history.replaceState(null, "", window.location.pathname + (query ? `?${query}` : ""));
}
