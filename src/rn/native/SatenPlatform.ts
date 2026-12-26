/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The platform bits the settings pages reach for directly: the system screen the accessibility
 * permission lives behind, opening a URL in the browser, the clipboard, and toasts.
 *
 * Every opener answers `false` when nothing on the device can take the intent — the screens
 * show a toast instead of pretending the move landed.
 */
import { NativeModules } from "react-native";

interface SatenPlatformNative {
  openAccessibilitySettings(): Promise<boolean>;
  openNotificationListenerSettings(): Promise<boolean>;
  /** True when Saten is an enabled notification listener (the media-pause permission). */
  isNotificationAccessEnabled(): Promise<boolean>;
  /** Turns Saten's own accessibility service off; `false` when there is no instance to turn off. */
  disableAccessibilityService(): Promise<boolean>;
  openUrl(url: string): Promise<boolean>;
  copyToClipboard(text: string): Promise<boolean>;
  toast(message: string): Promise<boolean>;
  /**
   * Arms the next accessibility connection to bring Saten to the foreground. Optional because a
   * build without the bridge method must keep every existing opener working.
   */
  markAwaitingAccessibilityReturn?(): Promise<void>;
}

const SatenPlatform = NativeModules.SatenPlatform as SatenPlatformNative;
/** The same module, seen as possibly absent, so the optional marker can no-op off-device. */
const nativePlatform = NativeModules.SatenPlatform as SatenPlatformNative | undefined;

/** Opens the system's Accessibility screen; `false` when no activity could take it. */
export function openAccessibilitySettings(): Promise<boolean> {
  return SatenPlatform.openAccessibilitySettings();
}

/**
 * Arms the one automatic return from the system's Accessibility screen: the next time Saten's
 * accessibility service connects, the app comes to the foreground, so the reader lands back on the
 * page that sent them there. Safe on a build without the bridge method and off-device: it then just
 * resolves, leaving the reader to come back the usual way.
 */
export function markAwaitingAccessibilityReturn(): Promise<void> {
  const mark = nativePlatform?.markAwaitingAccessibilityReturn;
  if (typeof mark !== "function") return Promise.resolve();
  return mark.call(nativePlatform);
}

/** Opens the system's Notification Access screen; `false` when no activity could take it. */
export function openNotificationListenerSettings(): Promise<boolean> {
  return SatenPlatform.openNotificationListenerSettings();
}

/** Opens a URL in the browser; a silent no-op resolves `false` when no browser is installed. */
export function openUrl(url: string): Promise<boolean> {
  return SatenPlatform.openUrl(url);
}

/** True when Saten is an enabled notification listener — the media-pause permission. */
export function isNotificationAccessEnabled(): Promise<boolean> {
  return SatenPlatform.isNotificationAccessEnabled();
}

/**
 * Turns Saten's own accessibility service off. `false` means no service instance was connected, so
 * the reader turns it off where Android lists it.
 */
export function disableAccessibilityService(): Promise<boolean> {
  return SatenPlatform.disableAccessibilityService();
}

/** Puts text on the clipboard. */
export function copyToClipboard(text: string): Promise<boolean> {
  return SatenPlatform.copyToClipboard(text);
}

/** Shows a toast, in the same short way the Compose screens did. */
export function toast(message: string): Promise<boolean> {
  return SatenPlatform.toast(message);
}
