const EXAMPLES: { query: string; what: string }[] = [
  { query: "BossBar", what: "a class by a part of its name" },
  { query: "Block#tick", what: "a method of one class" },
  { query: "class_1259", what: "an intermediary name" },
  { query: "setProgress", what: "a method or a field in any class" },
];

/** What stands in the place of the code until a class is open. */
export function StartPage({ onSearch, onPage }: { onSearch: (query: string) => void; onPage: (page: string) => void }) {
  return (
    <div className="startpage">
      <h2>Search a name</h2>
      <ul>
        {EXAMPLES.map(({ query, what }) => (
          <li key={query}>
            <button type="button" className="pill" onClick={() => onSearch(query)}>
              {query}
            </button>{" "}
            {what}
          </li>
        ))}
      </ul>
      <h2>In the source</h2>
      <ul>
        <li>
          <kbd>Ctrl</kbd> + click or <kbd>F12</kbd> opens the declaration of a name.
        </li>
        <li>Right-click a name for its references, its history, and its mixin or access widener entry.</li>
        <li>
          <kbd>Ctrl</kbd> + <kbd>F12</kbd> lists the methods and the fields of the class.
        </li>
        <li>An arrow next to a method leads to the methods that it overrides and to the methods that override it.</li>
        <li>The pointer on a name shows its type and its class, and on a number its hexadecimal form and its color.</li>
        <li>Blame shows the version that last changed each line.</li>
      </ul>
      <h2>More</h2>
      <ul>
        <li>
          <button type="button" className="pill" onClick={() => onPage("compare")}>
            Compare versions
          </button>{" "}
          the changed files and names between two versions
        </li>
        <li>
          <button type="button" className="pill" onClick={() => onPage("resources")}>
            Resources
          </button>{" "}
          textures, sounds, translations, recipes and registries
        </li>
      </ul>
    </div>
  );
}
