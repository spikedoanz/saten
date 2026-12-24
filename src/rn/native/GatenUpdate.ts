import {DeviceEventEmitter, NativeModules, type EmitterSubscription} from "react-native";

export type UpdatePrompt = "available" | "open_failed" | "play_handoff";

interface GatenUpdateNative {
  getPrompt(): Promise<UpdatePrompt | null>;
  accept(): Promise<boolean>;
  dismiss(): void;
}

const GatenUpdate = NativeModules.GatenUpdate as GatenUpdateNative;

export function getPrompt(): Promise<UpdatePrompt | null> {
  return GatenUpdate.getPrompt();
}

export function accept(): Promise<boolean> {
  return GatenUpdate.accept();
}

export function dismiss(): void {
  GatenUpdate.dismiss();
}

export function onPromptChanged(listener: () => void): EmitterSubscription {
  return DeviceEventEmitter.addListener("gaten.updatePromptChanged", listener);
}
