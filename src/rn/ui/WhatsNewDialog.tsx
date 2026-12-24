/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The "What's new" dialog raised once after an update. It is a [DialogShell] with the app's own type
 * roles and buttons, so it follows light/dark and the reader's accent like every other dialog; the
 * scrim, Back and "Got it" all dismiss it and all record the version as seen, so it never returns for
 * the same release.
 *
 * Whether and what to show is decided by [decideWhatsNew] from the stored last-seen version and the
 * running one. A fresh install records the version without ever showing the dialog.
 */
import React, {useCallback, useEffect, useRef, useState} from "react";
import {Text, View} from "react-native";
import * as GatenAppInfo from "../native/GatenAppInfo";
import {Button, IconBadge} from "./components";
import {DialogShell} from "./DialogShell";
import {useTheme} from "./theme";
import {spacing, typeScale} from "./tokens";
import {decideWhatsNew, notesFor, type ReleaseNote} from "./whats-new";

/** The first-run step that means setup is finished; it matches the shell's own threshold. */
const ONBOARDING_DONE_STEP = 3;

type Shown = {version: string; notes: ReleaseNote};

/**
 * Reads the stored and running versions once the shell knows the setup step, and answers with the
 * release to announce, if any. The read runs once per launch: a fresh install is recorded on the
 * spot, so finishing setup in the same session cannot turn it into an "update".
 */
export function useWhatsNew(onboardingStep: number | null): {
  shown: Shown | null;
  dismiss: () => void;
} {
  const [shown, setShown] = useState<Shown | null>(null);
  const decided = useRef(false);

  useEffect(() => {
    if (onboardingStep === null || decided.current) {
      return undefined;
    }
    decided.current = true;
    let live = true;
    Promise.all([GatenAppInfo.getAppVersion(), GatenAppInfo.getLastSeenAppVersion()])
      .then(([current, lastSeen]) => {
        const decision = decideWhatsNew({
          current,
          lastSeen,
          setupDone: onboardingStep >= ONBOARDING_DONE_STEP,
          notes: notesFor,
        });
        if (decision.kind === "record") {
          return GatenAppInfo.setLastSeenAppVersion(decision.version);
        }
        if (decision.kind === "show" && live) {
          setShown({version: decision.version, notes: decision.notes});
        }
        return undefined;
      })
      // A failed read or write only costs the dialog this launch; it never blocks the app.
      .catch(() => {});
    return () => {
      live = false;
    };
  }, [onboardingStep]);

  const shownRef = useRef<Shown | null>(null);
  shownRef.current = shown;

  const dismiss = useCallback(() => {
    const current = shownRef.current;
    if (current === null) {
      return;
    }
    // Cleared first so a double tap cannot write twice; the write itself is fire-and-forget.
    shownRef.current = null;
    setShown(null);
    void GatenAppInfo.setLastSeenAppVersion(current.version).catch(() => {});
  }, []);

  return {shown, dismiss};
}

export function WhatsNewDialog({onboardingStep}: {onboardingStep: number | null}) {
  const {colors} = useTheme();
  const {shown, dismiss} = useWhatsNew(onboardingStep);
  if (shown === null) {
    return null;
  }
  return (
    <DialogShell
      title="What’s new"
      onDismiss={dismiss}
      scrollBody
      fitToViewport
      titleLeading={
        <IconBadge name="star" size={40} background={colors.accentSubtle} color={colors.accent} />
      }
      actions={
        <Button
          label="Got it"
          accessibilityHint="Closes the list of changes in this update."
          onPress={dismiss}
        />
      }
    >
      <View style={{gap: spacing.m}}>
        <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant}]}>
          Version {shown.version}
        </Text>
        {shown.notes.highlights.map((line) => (
          <View key={line} style={{flexDirection: "row", gap: spacing.s}}>
            <Text style={[typeScale.bodyMedium, {color: colors.accent}]} accessible={false}>
              •
            </Text>
            <Text style={[typeScale.bodyMedium, {color: colors.onSurface, flex: 1}]}>{line}</Text>
          </View>
        ))}
      </View>
    </DialogShell>
  );
}
