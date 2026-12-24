import {DeviceEventEmitter, NativeModules} from "react-native";

export type SpeechMode = "standard" | "gemini";
export type CaptionSessionState = "idle" | "starting" | "listening" | "paused" | "error";
export type TextOutline = "none" | "thin" | "thick";
export type TileRequestResult = "added" | "already_added" | "declined" | "unsupported";

export interface CaptionBoxLayoutPayload {
  xRatio: number;
  yRatio: number;
  widthRatio: number;
  heightDp: number;
}

export interface CaptionStylePayload {
  maxLines: number;
  fontSizeSp: number;
  textColor: string;
  textOpacity: number;
  boxColor: string;
  boxOpacity: number;
  textOutline: TextOutline;
  textShadow: boolean;
  boxLocked: boolean;
  showLockPill: boolean;
  portraitLayout: CaptionBoxLayoutPayload;
  landscapeLayout: CaptionBoxLayoutPayload;
}

export interface CaptionSettingsPayload {
  speechMode: SpeechMode;
  activeEngine: SpeechMode;
  sessionState: CaptionSessionState;
  silenceDetected: boolean;
  errorMessage: string | null;
  /** The session stopped because the on-device recognizer lacks the Japanese pack. */
  speechPackMissing: boolean;
  hasGeminiKey: boolean;
  accessibilityEnabled: boolean;
  tileAdded: boolean;
  style: CaptionStylePayload;
}

export interface CaptionStateChangedEvent {
  sessionState: string;
  activeEngine: string;
  silenceDetected: boolean;
  errorMessage: string | null;
  speechPackMissing: boolean;
}

interface GatenCaptionsNative {
  getCaptionSettings(): Promise<CaptionSettingsPayload>;
  updateCaptionStyle(patch: Partial<CaptionStylePayload>): Promise<CaptionSettingsPayload>;
  setSpeechMode(mode: SpeechMode): Promise<CaptionSettingsPayload>;
  setGeminiApiKey(apiKey: string): Promise<CaptionSettingsPayload>;
  clearGeminiApiKey(): Promise<CaptionSettingsPayload>;
  startCaptions(): Promise<void>;
  stopCaptions(): Promise<void>;
  toggleCaptions(): Promise<void>;
  resetCaptionLayout(): Promise<CaptionSettingsPayload>;
  requestAddCaptionTile(): Promise<TileRequestResult>;
  requestJapaneseSpeechDownload(): Promise<JapaneseSpeechDownloadResult>;
}

/** "prompted": Android's own download prompt was requested. "settings": its speech settings opened. */
export type JapaneseSpeechDownloadResult = "prompted" | "settings";

const nativeCaptions = NativeModules.GatenCaptions as GatenCaptionsNative | undefined;

export const DEFAULT_CAPTION_LAYOUT_PORTRAIT: CaptionBoxLayoutPayload = {
  xRatio: 0.05,
  yRatio: 0.72,
  widthRatio: 0.9,
  heightDp: 0,
};

export const DEFAULT_CAPTION_LAYOUT_LANDSCAPE: CaptionBoxLayoutPayload = {
  xRatio: 0.15,
  yRatio: 0.78,
  widthRatio: 0.7,
  heightDp: 0,
};

export const DEFAULT_CAPTION_SETTINGS: CaptionSettingsPayload = {
  speechMode: "standard",
  activeEngine: "standard",
  sessionState: "idle",
  silenceDetected: false,
  errorMessage: null,
  speechPackMissing: false,
  hasGeminiKey: false,
  accessibilityEnabled: false,
  tileAdded: false,
  style: {
    maxLines: 2,
    fontSizeSp: 20,
    textColor: "#FFFFFF",
    textOpacity: 1,
    boxColor: "#000000",
    boxOpacity: 0.7,
    textOutline: "none",
    textShadow: false,
    boxLocked: false,
    showLockPill: true,
    portraitLayout: DEFAULT_CAPTION_LAYOUT_PORTRAIT,
    landscapeLayout: DEFAULT_CAPTION_LAYOUT_LANDSCAPE,
  },
};

export const isCaptionsAvailable = (): boolean => nativeCaptions != null;

const unavailable = <T>(): Promise<T> =>
  Promise.reject(new Error("GatenCaptions is not available on this platform."));

export const getCaptionSettings = (): Promise<CaptionSettingsPayload> =>
  nativeCaptions != null ? nativeCaptions.getCaptionSettings() : Promise.resolve(DEFAULT_CAPTION_SETTINGS);

export const updateCaptionStyle = (
  patch: Partial<CaptionStylePayload>,
): Promise<CaptionSettingsPayload> =>
  nativeCaptions != null ? nativeCaptions.updateCaptionStyle(patch) : unavailable();

export const setSpeechMode = (mode: SpeechMode): Promise<CaptionSettingsPayload> =>
  nativeCaptions != null ? nativeCaptions.setSpeechMode(mode) : unavailable();

export const setGeminiApiKey = (apiKey: string): Promise<CaptionSettingsPayload> =>
  nativeCaptions != null ? nativeCaptions.setGeminiApiKey(apiKey) : unavailable();

export const clearGeminiApiKey = (): Promise<CaptionSettingsPayload> =>
  nativeCaptions != null ? nativeCaptions.clearGeminiApiKey() : unavailable();

export const startCaptions = (): Promise<void> =>
  nativeCaptions != null ? nativeCaptions.startCaptions() : unavailable();

export const stopCaptions = (): Promise<void> =>
  nativeCaptions != null ? nativeCaptions.stopCaptions() : unavailable();

export const toggleCaptions = (): Promise<void> =>
  nativeCaptions != null ? nativeCaptions.toggleCaptions() : unavailable();

export const resetCaptionLayout = (): Promise<CaptionSettingsPayload> =>
  nativeCaptions != null ? nativeCaptions.resetCaptionLayout() : unavailable();

export const requestAddCaptionTile = (): Promise<TileRequestResult> =>
  nativeCaptions != null ? nativeCaptions.requestAddCaptionTile() : Promise.resolve("unsupported");

export const requestJapaneseSpeechDownload = (): Promise<JapaneseSpeechDownloadResult> =>
  nativeCaptions != null ? nativeCaptions.requestJapaneseSpeechDownload() : unavailable();

export function onCaptionStateChanged(
  listener: (event: CaptionStateChangedEvent) => void,
): () => void {
  const subscription = DeviceEventEmitter.addListener("GatenCaptionStateChanged", listener);
  return () => subscription.remove();
}
