// Mirrors the MappingLens REST DTOs (xyz.nikitacartes.mappinglens.model.Dtos.kt).

export type Namespace = "yarn" | "mojmap" | "intermediary" | "obfuscated";
export type SearchNamespace = "all" | "yarn" | "mojmap" | "intermediary";
export type SearchType = "all" | "class" | "method" | "field";
/** What the search box looks for: names of these types, or text in the decompiled sources. */
export type SearchTarget = SearchType | "source";

export interface VersionInfo {
  id: string;
  releaseType: string;
  releaseTime?: string | null;
  protocolVersion?: number | null;
  dataVersion?: number | null;
  resourcePackVersion?: string | null;
  dataPackVersion?: string | null;
  javaVersion?: number | null;
  hasYarn: boolean;
  hasMojmap: boolean;
  hasIntermediary: boolean;
  classCount: number;
  methodCount: number;
  fieldCount: number;
  indexedAt: string;
}

export interface VersionListResponse {
  versions: VersionInfo[];
}

export interface ClassRef {
  intermediary?: string | null;
  yarn?: string | null;
  mojmap?: string | null;
  obfuscated?: string | null;
}

export interface SearchResultEntry {
  type: "class" | "method" | "field";
  intermediary?: string | null;
  yarn?: string | null;
  mojmap?: string | null;
  obfuscated?: string | null;
  owner?: ClassRef | null;
  // Intermediary whatever `namespace` asked for.
  intermediaryDescriptor?: string | null;
  yarnDescriptor?: string | null;
  mojmapDescriptor?: string | null;
  score: number;
}

export interface SearchResponse {
  query: string;
  version: string;
  totalResults: number;
  results: SearchResultEntry[];
}

export interface SourceSearchHit {
  path: string;
  class: string;
  firstVersion: string;
  lastVersion: string;
  versions: number;
  matches: number;
  lines: { line: number; text: string }[];
}

export interface SourceSearchResponse {
  totalFiles: number;
  results: SourceSearchHit[];
}

// --- Code / structure / compare ---

export type SourceNamespace = "yarn" | "mojmap";

export interface ClassEntry {
  obfuscated?: string | null;
  intermediary?: string | null;
  yarn?: string | null;
  mojmap?: string | null;
  presence?: string | null; // both | yarn_only | mojmap_only
}

export interface ClassListResponse {
  version: string;
  classes: ClassEntry[];
}

/** Names of one class across namespaces — what a code tab carries so it can switch namespace. */
export interface ClassNames {
  obfuscated?: string | null;
  intermediary?: string | null;
  yarn?: string | null;
  mojmap?: string | null;
}

export interface SourceResponse {
  version: string;
  class: string;
  namespace: string;
  source: string;
  path: string;
}

export interface BytecodeResponse {
  version: string;
  class: string;
  bytecode: string;
}

export interface BlameResponse {
  version: string;
  class: string;
  namespace: string;
  path: string;
  /** Versions referenced by `lines`, each listed once. */
  versions: string[];
  /** Index into `versions` for each line of the file, line 1 first. */
  lines: number[];
}

export interface DiffEntryItem {
  type: string;
  name?: string | null;
  intermediary?: string | null;
  owner?: string | null;
  oldName?: string | null;
  newName?: string | null;
  oldAccess?: string | null;
  newAccess?: string | null;
}

export interface DiffChanges {
  added: DiffEntryItem[];
  removed: DiffEntryItem[];
  renamed: DiffEntryItem[];
  accessChanged: DiffEntryItem[];
}

export interface DiffSummary {
  classesAdded: number;
  classesRemoved: number;
  classesRenamed: number;
  classesAccessChanged: number;
  methodsAdded: number;
  methodsRemoved: number;
  methodsRenamed: number;
  methodsAccessChanged: number;
  fieldsAdded: number;
  fieldsRemoved: number;
  fieldsRenamed: number;
  fieldsAccessChanged: number;
}

export interface DiffResponse {
  from: string;
  to: string;
  namespace: string;
  changes: DiffChanges;
  summary: DiffSummary;
}

export interface FileChange {
  path: string;
  methodsAdded: number;
  methodsRemoved: number;
  fieldsAdded: number;
  fieldsRemoved: number;
  linesAdded?: number;
  linesRemoved?: number;
}

export interface FileDiff {
  added: string[];
  removed: string[];
  modified: FileChange[];
}

export interface FileDiffResponse {
  from: string;
  to: string;
  namespace: string;
  files: FileDiff;
}

export interface HierarchyNode {
  name: string;
  simpleName: string;
  isInterface: boolean;
  isAbstract: boolean;
}

export interface HierarchyEdge {
  parent: string;
  child: string;
}

export interface HierarchyResponse {
  version: string;
  namespace: string;
  root: string;
  nodes: HierarchyNode[];
  edges: HierarchyEdge[];
}

/** A method and its relatives, each as `owner:name:descriptor`. */
export interface MethodOverrides {
  method: string;
  overrides: string[];
  overriddenBy: string[];
}

export interface OverridesResponse {
  version: string;
  class: string;
  namespace: string;
  methods: MethodOverrides[];
}

export interface ReferenceItem {
  owner: string;
  ownerSimple: string;
  member?: string | null;
  descriptor?: string | null;
  kind: string; // class | method | field
  via?: string | null; // the subtype that the call names instead of the declaring class
}

export interface ReferenceGroup {
  version: string;
  query: string;
  references: ReferenceItem[];
}

export interface ReferenceResponse {
  namespace: string;
  results: ReferenceGroup[];
}

export interface HistoryMember {
  intermediary?: string | null;
  yarn?: string | null;
  mojmap?: string | null;
  intermediaryDescriptor?: string | null;
  mojmapDescriptor?: string | null;
}

export interface HistorySpan {
  from: string;
  to: string;
  versions: number;
  present: boolean;
  // A class query
  intermediary?: string | null;
  yarn?: string | null;
  mojmap?: string | null;
  // A member query
  owner?: string | null;
  members?: HistoryMember[];
  reason?: string | null;
  declaredIn?: string | null;
}

export interface HistoryResponse {
  namespace: string;
  results: { query: string; type: string; spans: HistorySpan[] }[];
}

/** A version with another source file of a class than the version before it. */
export interface SourceChange {
  version: string;
  previous: string | null;
  change: "added" | "modified" | "moved" | "removed";
  path: string; // of a removed class, the last path
}

export interface SourceChangesResponse {
  query: string;
  namespace: string;
  versions: number;
  changes: SourceChange[];
}

export interface ValidateTarget {
  id: string;
  owner: string;
  method: string;
  descriptor?: string;
  at?: { value: "INVOKE" | "FIELD"; target: string };
}

export interface ValidateSpan {
  from: string;
  to: string;
  versions: number;
  status: string; // ok | renamed | inherited | call_moved | missing
  atCount?: number | null;
  closest?: string | null;
  movedTo?: string | null;
  reason?: string | null;
}

export interface ValidateResponse {
  namespace: string;
  results: { id: string; spans: ValidateSpan[] }[];
}

export interface SourceToken {
  startLine: number;
  startColumn: number;
  endLine: number;
  endColumn: number; // exclusive (one past last char)
  type: "class" | "method" | "field";
  className: string; // owner internal name (slashes, `$` for nested)
  name?: string | null;
  descriptor?: string | null;
  declaration: boolean;
}

export interface TokensResponse {
  version: string;
  class: string;
  namespace: string;
  source: string;
  tokens: SourceToken[];
}

// ---- Resources: the mcmeta explorer ----

export interface ResourceVersion {
  ord: number;
  mcmetaId: string;
  name: string;
  versionId?: string | null;
  releaseType?: string | null;
  releaseTime?: string | null;
  branches: string[];
}

export interface ResourceVersionListResponse {
  versions: ResourceVersion[];
}

export interface ResourceEntry {
  name: string;
  path: string;
  directory: boolean;
  size: number;
  sha?: string | null;
}

export interface ResourceTreeResponse {
  version: string;
  branch: string;
  path: string;
  entries: ResourceEntry[];
}

export interface ResourceChange {
  path: string;
  changeType: "added" | "removed" | "modified";
  fromSha?: string | null;
  toSha?: string | null;
}

export interface ResourceDiffResponse {
  from: string;
  to: string;
  branch: string;
  changes: ResourceChange[];
}

export interface ResourceHistoryEntry {
  fromVersion: string;
  toVersion: string;
  sha: string;
  size: number;
}

export interface ResourceHistoryResponse {
  branch: string;
  path: string;
  entries: ResourceHistoryEntry[];
}

export interface ResourceHit {
  branch: string;
  path: string;
  fromVersion: string;
  toVersion: string;
  key?: string | null;
  value?: string | null;
  sha?: string | null;
}

export interface ResourceSearchResponse {
  query: string;
  type: string;
  total: number;
  results: ResourceHit[];
}
