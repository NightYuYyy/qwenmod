import * as React from "react";

let searchOpen = false;
let returnFocusTarget: HTMLElement | null = null;
const listeners = new Set<() => void>();

function emit() {
  for (const listener of listeners) {
    listener();
  }
}

export function openConversationSearch() {
  if (searchOpen) return;
  if (typeof document !== "undefined") {
    const active = document.activeElement;
    if (
      active instanceof HTMLElement &&
      active !== document.body &&
      active !== document.documentElement
    ) {
      returnFocusTarget = active;
    }
  }
  searchOpen = true;
  emit();
}

export function takeConversationSearchReturnFocus(): HTMLElement | null {
  const target = returnFocusTarget;
  returnFocusTarget = null;
  return target;
}

export function setConversationSearchOpen(open: boolean) {
  if (searchOpen === open) return;
  searchOpen = open;
  emit();
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function useConversationSearchOpen() {
  return React.useSyncExternalStore(
    subscribe,
    () => searchOpen,
    () => false,
  );
}
