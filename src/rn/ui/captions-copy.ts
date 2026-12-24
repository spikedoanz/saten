import type {SpeechMode} from "../native/GatenCaptions";

export const STANDARD_SPEECH_NAME = "Standard";

export const GEMINI_SPEECH_NAME = "Gemini";

export const STANDARD_SPEECH_SUMMARY = "Built-in system recognizer, nothing to download";

export const GEMINI_SPEECH_SUMMARY = "Cloud · Uses your Gemini API key";

export const GEMINI_API_KEY_URL = "https://aistudio.google.com/apikey";

export const GEMINI_API_KEY_PRIVACY_NOTE =
  "Audio from your phone is sent to Google for transcription.";

export const SPEECH_HELP_PARAGRAPHS = [
  "Live captions listen to the audio playing on your phone and show Japanese subtitles in a floating box over any app.",
  "Standard uses the speech recognizer built into your phone. Gemini streams audio to Google using your own API key for more accurate captions.",
  "Captions capture what apps play, like Firefox or YouTube. Some apps block audio capture, so captions won't appear there.",
];

export const SAMPLE_CAPTIONS: string[][] = [
  ["今日はいい天気ですね。"],
  ["どこに行くの？", "ちょっとコンビニまで。"],
  ["このラーメン、本当においしいですね。また来ましょう。"],
  ["すみません、駅はどこですか？", "まっすぐ行って、右に曲がってください。", "ありがとうございます。"],
];

export const SIMULATED_LINES: string[] = [
  "昨日の夜、友達と一緒に映画を見に行きました。",
  "とても面白くて、最後まで目が離せませんでした。",
  "また来週も行きたいと思っています。",
  "お勧めの映画があったら教えてください。",
  "それでは、今日はここまでにしましょう。",
];

export function speechModeName(mode: SpeechMode): string {
  return mode === "gemini" ? GEMINI_SPEECH_NAME : STANDARD_SPEECH_NAME;
}

export function speechModeSummary(mode: SpeechMode): string {
  return mode === "gemini" ? GEMINI_SPEECH_SUMMARY : STANDARD_SPEECH_SUMMARY;
}

export function sessionStateLabel(state: string): string {
  switch (state) {
    case "listening":
      return "Listening";
    case "starting":
      return "Starting";
    case "paused":
      return "Paused";
    case "error":
      return "Error";
    default:
      return "Off";
  }
}

export const STANDARD_SPEECH_SHORT = "Built in";

export const GEMINI_SPEECH_SHORT = "Cloud · Uses your Gemini API key";

export function captionSampleLines(sampleIndex: number, maxLines: number): string[] {
  const pool = [...SIMULATED_LINES, ...SAMPLE_CAPTIONS.flat()];
  const count = Math.max(1, maxLines);
  return Array.from({length: count}, (_, offset) => pool[(sampleIndex + offset) % pool.length]);
}
