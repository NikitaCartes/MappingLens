interface Props {
  value: string;
  onChange: (v: string) => void;
}

export function SearchBar({ value, onChange }: Props) {
  return (
    <input
      type="search"
      className="search-input"
      aria-label="Search"
      placeholder="BossBar, Block#tick, class_1259…"
      value={value}
      autoFocus
      spellCheck={false}
      onChange={(e) => onChange(e.target.value)}
    />
  );
}
