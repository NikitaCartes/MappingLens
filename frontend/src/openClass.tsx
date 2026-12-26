import { createContext, useContext } from "react";
import type { Reveal, ViewKind } from "./tabs";
import type { Target } from "./tokens";
import type { ClassNames, SourceNamespace } from "./types";

export interface OpenClassRequest {
  names: ClassNames;
  version?: string; // defaults to the selected version
  namespace?: SourceNamespace; // defaults to the current source namespace
  reveal?: Reveal;
}

export interface OpenViewRequest {
  kind: ViewKind;
  target: Target;
  version: string;
  namespace: SourceNamespace;
}

export interface OpenCompareRequest {
  from: string;
  to: string;
  file: string;
  namespace: SourceNamespace;
}

export interface TabActions {
  openClass: (req: OpenClassRequest) => void;
  openView: (req: OpenViewRequest) => void;
  openCompare: (req: OpenCompareRequest) => void;
}

const TabActionsContext = createContext<TabActions>({
  openClass: () => {},
  openView: () => {},
  openCompare: () => {},
});

export const OpenClassProvider = TabActionsContext.Provider;
export const useOpenClass = (): TabActions["openClass"] => useContext(TabActionsContext).openClass;
export const useOpenView = (): TabActions["openView"] => useContext(TabActionsContext).openView;
export const useOpenCompare = (): TabActions["openCompare"] => useContext(TabActionsContext).openCompare;
