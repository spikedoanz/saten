/**
 * Lightweight event bus connecting background lookup-progress sync (main app only) with
 * read-only lookup-progress hooks so mounted lookup screens refresh without ever importing the
 * sync module into the accessibility overlay.
 */

type Listener = () => void;

const listeners = new Set<Listener>();

export function subscribeLookupProgressChanged(listener: Listener): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function notifyLookupProgressChanged(): void {
  for (const listener of listeners) {
    listener();
  }
}
