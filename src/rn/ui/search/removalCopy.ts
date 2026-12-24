/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/** What the "Remove from Anki" confirmation says, from the removal plan alone: one line and the deck. Pure. */
import type {RemovalPlan} from "../../native/GatenAnki";

export interface RemovalCopy {
  title: string;
  body: string;
  /** The decks the cards are in, as shown and as read aloud; absent when they are not known. */
  deck: {names: string; label: string} | null;
  /** Absent when nothing may be deleted, so the confirmation only closes. */
  confirmLabel: string | null;
}

export function removalCopy(plan: RemovalPlan): RemovalCopy {
  if (plan.notes.length === 0) {
    return {
      title: "Can't remove from Anki",
      body: "Anki's match is a different word, so Gaten won't delete it.",
      deck: null,
      confirmLabel: null,
    };
  }
  const cards = plan.notes.reduce((sum, note) => sum + note.cardCount, 0);
  const names = plan.decks.join(", ");
  return {
    title: "Remove from Anki?",
    body:
      plan.notes.length === 1
        ? "Its review history will be deleted too."
        : `${cards} cards and their review history will be deleted.`,
    deck: names ? {names, label: `${plan.decks.length === 1 ? "Deck" : "Decks"}: ${names}`} : null,
    confirmLabel: "Remove",
  };
}
