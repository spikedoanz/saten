/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * What the "What's new" dialog says, and when it is allowed to say it. Kept as plain data and one
 * pure decision so the wording has a single edit point and the rules can be checked without a device.
 *
 * Notes are keyed by the app's version name, and the dialog appears when the reader opens a build
 * whose version name differs from the one it last dealt with. `versionName` in `app/build.gradle.kts`
 * is therefore the switch: bump it for a release that should announce itself, add its entry here, and
 * a build whose version has no entry stays silent.
 *
 * COPY STATUS: the wording below is a draft for the author to edit; nothing here is final copy.
 */

export interface ReleaseNote {
  /** One short line each, written for the reader and not for the changelog. */
  highlights: readonly string[];
}

/** Newest first is only a reading aid; lookup is by exact version name. */
export const RELEASE_NOTES: Readonly<Record<string, ReleaseNote>> = {
  "0.6.2": {
    highlights: [
      "Live captions can now use Gemini with your own API key.",
      "Anki reviews get contextual furigana and a two-button review mode.",
      "Anki screenshots can include the live caption, with a Focused spotlight.",
      "WaniKani lookups show a vocabulary card.",
      "Captions stay put while they scroll, and background media pauses more reliably.",
    ],
  },
};

/** The notes for one version name, or null when that release has nothing to announce. */
export function notesFor(version: string): ReleaseNote | null {
  return Object.prototype.hasOwnProperty.call(RELEASE_NOTES, version)
    ? RELEASE_NOTES[version]
    : null;
}

export type WhatsNewDecision =
  /** Show the dialog for `version`; dismissing it records that version as seen. */
  | {kind: "show"; version: string; notes: ReleaseNote}
  /** Show nothing, but record `version` as seen: a fresh install, or an update with no notes. */
  | {kind: "record"; version: string}
  /** Show nothing and write nothing. */
  | {kind: "none"};

/**
 * Whether an app open should raise the dialog.
 *
 * - The version is unknown (`current` empty): nothing happens, so a failed read can never loop.
 * - Already seen (`lastSeen === current`): nothing happens.
 * - Setup not finished: the reader is on a fresh install, so the version is recorded silently and
 *   the dialog never greets someone who has not used the app yet.
 * - Otherwise this is an update. With notes it shows; without, the version is recorded silently so
 *   the next release is compared against this one.
 *
 * A device that never stored a version but has finished setup is an existing reader on the first
 * build that has this dialog, which is an update like any other.
 */
export function decideWhatsNew({
  current,
  lastSeen,
  setupDone,
  notes,
}: {
  current: string;
  lastSeen: string | null;
  setupDone: boolean;
  notes: (version: string) => ReleaseNote | null;
}): WhatsNewDecision {
  if (current === "" || lastSeen === current) {
    return {kind: "none"};
  }
  if (!setupDone) {
    return {kind: "record", version: current};
  }
  const found = notes(current);
  return found === null
    ? {kind: "record", version: current}
    : {kind: "show", version: current, notes: found};
}
