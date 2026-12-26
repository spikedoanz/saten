import {DeviceEventEmitter, NativeModules, type EmitterSubscription} from "react-native";

export type UpdatePrompt = "available" | "open_failed" | "play_handoff";

interface SatenUpdateNative {
  getPrompt(): Promise<UpdatePrompt | null>;
  accept(): Promise<boolean>;
  dismiss(): void;
}

const SatenUpdate = NativeModules.SatenUpdate as SatenUpdateNative;

export function getPrompt(): Promise<UpdatePrompt | null> {
  return SatenUpdate.getPrompt();
}

export function accept(): Promise<boolean> {
  return SatenUpdate.accept();
}

export function dismiss(): void {
  SatenUpdate.dismiss();
}

export function onPromptChanged(listener: () => void): EmitterSubscription {
  return DeviceEventEmitter.addListener("saten.updatePromptChanged", listener);
}
