import React, {useCallback, useEffect, useMemo, useRef, useState} from "react";
import {AppState, PanResponder, Pressable, Text, View, useWindowDimensions} from "react-native";
import * as GatenCaptions from "../../native/GatenCaptions";
import type {
  CaptionBoxLayoutPayload,
  CaptionSettingsPayload,
  CaptionStylePayload,
  TextOutline,
} from "../../native/GatenCaptions";
import * as GatenHaptics from "../../native/GatenHaptics";
import * as GatenPlatform from "../../native/GatenPlatform";
import {captionSampleLines} from "../captions-copy";
import {DisclosureChevron, Collapsible} from "../Collapsible";
import {Button, Icon} from "../components";
import {DialogShell} from "../DialogShell";
import {PressableScale} from "../PressableScale";
import {Snackbar} from "../Snackbar";
import {useTheme} from "../theme";
import {CONTENT_COLUMN, contentInsetFor, shape, spacing, typeScale} from "../tokens";
import {SettingsPageScaffold, SwitchRow, TextField} from "./settings-components";

type PreviewOrientation = "landscape" | "portrait";

type StyleFields = Pick<
  CaptionStylePayload,
  | "fontSizeSp"
  | "maxLines"
  | "textColor"
  | "textOpacity"
  | "boxColor"
  | "boxOpacity"
  | "textOutline"
  | "textShadow"
  | "showLockPill"
>;

interface StylePreset {
  id: string;
  label: string;
  patch: Pick<
    CaptionStylePayload,
    "boxColor" | "boxOpacity" | "textColor" | "textOpacity" | "textOutline" | "textShadow"
  >;
}

export const STYLE_PRESETS: StylePreset[] = [
  {
    id: "classic",
    label: "Classic",
    patch: {
      boxColor: "#101114",
      boxOpacity: 0.78,
      textColor: "#FFFFFF",
      textOpacity: 1,
      textOutline: "thin",
      textShadow: true,
    },
  },
  {
    id: "black",
    label: "Black",
    patch: {
      boxColor: "#000000",
      boxOpacity: 0.92,
      textColor: "#FFFFFF",
      textOpacity: 1,
      textOutline: "none",
      textShadow: false,
    },
  },
  {
    id: "cinema",
    label: "Cinema",
    patch: {
      boxColor: "#1B1714",
      boxOpacity: 0.72,
      textColor: "#FBF3DF",
      textOpacity: 1,
      textOutline: "thin",
      textShadow: true,
    },
  },
  {
    id: "broadcast",
    label: "Broadcast",
    patch: {
      boxColor: "#000000",
      boxOpacity: 0.65,
      textColor: "#FFE047",
      textOpacity: 1,
      textOutline: "thick",
      textShadow: true,
    },
  },
  {
    id: "paper",
    label: "Paper",
    patch: {
      boxColor: "#F5F5F6",
      boxOpacity: 0.92,
      textColor: "#17171A",
      textOpacity: 1,
      textOutline: "none",
      textShadow: false,
    },
  },
];

const CLASSIC_DEFAULTS: StyleFields = {
  ...STYLE_PRESETS[0].patch,
  fontSizeSp: 20,
  maxLines: 2,
  showLockPill: true,
};

const TEXT_COLOR_SWATCHES = [
  {label: "White", hex: "#FFFFFF"},
  {label: "Warm cream", hex: "#FBF3DF"},
  {label: "Yellow", hex: "#FFE047"},
  {label: "Mint", hex: "#7CE8BE"},
  {label: "Sky", hex: "#8AD4FF"},
  {label: "Ink", hex: "#17171A"},
];

const BOX_COLOR_SWATCHES = [
  {label: "Charcoal", hex: "#101114"},
  {label: "Black", hex: "#000000"},
  {label: "Warm slate", hex: "#1B1714"},
  {label: "Navy", hex: "#121A2B"},
  {label: "Plum", hex: "#231526"},
  {label: "Paper", hex: "#F5F5F6"},
];

const STAGE_LIGHT = "#E6E7EA";
const STAGE_DARK = "#2B2C30";

const OUTLINE_OFFSETS_THIN: ReadonlyArray<[number, number]> = [
  [-0.9, 0],
  [0.9, 0],
  [0, -0.9],
  [0, 0.9],
];

const OUTLINE_OFFSETS_THICK: ReadonlyArray<[number, number]> = [
  [-1.6, 0],
  [1.6, 0],
  [0, -1.6],
  [0, 1.6],
  [-1.2, -1.2],
  [1.2, -1.2],
  [-1.2, 1.2],
  [1.2, 1.2],
];

const UNDO_WINDOW_MS = 6000;

function clamp(value: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, value));
}

function normalizeHex(input: string): string | null {
  const cleaned = input.trim().replace(/^#/, "").toUpperCase();
  return /^[0-9A-F]{6}$/.test(cleaned) ? `#${cleaned}` : null;
}

function hexToRgba(hex: string, alpha: number): string {
  const clean = hex.replace("#", "");
  if (clean.length !== 6) {
    return `rgba(0, 0, 0, ${alpha})`;
  }
  const r = Number.parseInt(clean.slice(0, 2), 16);
  const g = Number.parseInt(clean.slice(2, 4), 16);
  const b = Number.parseInt(clean.slice(4, 6), 16);
  return `rgba(${r}, ${g}, ${b}, ${clamp(alpha, 0, 1)})`;
}

function isLightHex(hex: string): boolean {
  const clean = hex.replace("#", "");
  if (clean.length !== 6) return false;
  const r = Number.parseInt(clean.slice(0, 2), 16);
  const g = Number.parseInt(clean.slice(2, 4), 16);
  const b = Number.parseInt(clean.slice(4, 6), 16);
  return (r * 299 + g * 587 + b * 114) / 1000 > 180;
}

function tick(): void {
  void GatenHaptics.play("tick").catch(() => {});
}

function presetMatches(style: CaptionStylePayload, preset: StylePreset): boolean {
  return (
    style.boxColor.toUpperCase() === preset.patch.boxColor.toUpperCase() &&
    style.textColor.toUpperCase() === preset.patch.textColor.toUpperCase() &&
    style.textOutline === preset.patch.textOutline &&
    style.textShadow === preset.patch.textShadow &&
    Math.abs(style.boxOpacity - preset.patch.boxOpacity) < 0.03
  );
}

export function captionPresetName(style: CaptionStylePayload): string {
  return STYLE_PRESETS.find((preset) => presetMatches(style, preset))?.label ?? "Custom";
}

function pickStyleFields(style: CaptionStylePayload): StyleFields {
  return {
    fontSizeSp: style.fontSizeSp,
    maxLines: style.maxLines,
    textColor: style.textColor,
    textOpacity: style.textOpacity,
    boxColor: style.boxColor,
    boxOpacity: style.boxOpacity,
    textOutline: style.textOutline,
    textShadow: style.textShadow,
    showLockPill: style.showLockPill,
  };
}

export function SegmentedControl<T extends string | number>({
  options,
  value,
  onSelect,
  accessibilityLabel,
}: {
  options: Array<{value: T; label: string; accessibilityLabel?: string}>;
  value: T;
  onSelect: (next: T) => void;
  accessibilityLabel: string;
}) {
  const {colors} = useTheme();
  return (
    <View
      accessibilityRole="radiogroup"
      accessibilityLabel={accessibilityLabel}
      style={{
        flexDirection: "row",
        borderRadius: shape.button,
        borderWidth: 1,
        borderColor: colors.outlineVariant,
        overflow: "hidden",
      }}
    >
      {options.map((option, index) => {
        const selected = option.value === value;
        return (
          <Pressable
            key={String(option.value)}
            accessibilityRole="radio"
            accessibilityState={{selected}}
            accessibilityLabel={option.accessibilityLabel ?? option.label}
            hitSlop={{top: 4, bottom: 4}}
            onPress={() => {
              if (selected) return;
              tick();
              onSelect(option.value);
            }}
            style={{
              minHeight: 36,
              minWidth: 44,
              paddingHorizontal: spacing.m,
              alignItems: "center",
              justifyContent: "center",
              backgroundColor: selected ? colors.accentSubtle : "transparent",
              borderStartWidth: index === 0 ? 0 : 1,
              borderStartColor: colors.outlineVariant,
            }}
          >
            <Text
              style={[
                typeScale.labelMedium,
                {color: selected ? colors.onPrimaryContainer : colors.onSurfaceVariant},
              ]}
            >
              {option.label}
            </Text>
          </Pressable>
        );
      })}
    </View>
  );
}

function PreviewCaptionLine({
  text,
  fontSize,
  lineHeight,
  textColor,
  textOpacity,
  textOutline,
  textShadow,
}: {
  text: string;
  fontSize: number;
  lineHeight: number;
  textColor: string;
  textOpacity: number;
  textOutline: TextOutline;
  textShadow: boolean;
}) {
  const offsets =
    textOutline === "thick" ? OUTLINE_OFFSETS_THICK : textOutline === "thin" ? OUTLINE_OFFSETS_THIN : [];
  const baseStyle = {...typeScale.labelLarge, fontSize, lineHeight, letterSpacing: 0};
  const strokeInk = hexToRgba("#000000", textOpacity * 0.92);
  return (
    <View>
      {offsets.map(([dx, dy], idx) => (
        <Text
          key={idx}
          numberOfLines={1}
          ellipsizeMode="clip"
          style={[baseStyle, {position: "absolute", left: dx, top: dy, right: -dx, color: strokeInk}]}
        >
          {text}
        </Text>
      ))}
      <Text
        numberOfLines={1}
        ellipsizeMode="clip"
        style={[
          baseStyle,
          {color: hexToRgba(textColor, textOpacity)},
          textShadow
            ? {
                textShadowColor: hexToRgba("#000000", 0.85 * textOpacity),
                textShadowOffset: {width: 0, height: 1.5},
                textShadowRadius: 4,
              }
            : null,
        ]}
      >
        {text}
      </Text>
    </View>
  );
}

function CaptionPreview({
  styleConfig,
  orientation,
  onOrientationChange,
}: {
  styleConfig: CaptionStylePayload;
  orientation: PreviewOrientation;
  onOrientationChange: (next: PreviewOrientation) => void;
}) {
  const {colors} = useTheme();
  const {width, height} = useWindowDimensions();
  const inset = contentInsetFor(width);
  const [sampleIndex, setSampleIndex] = useState(0);

  const lines = useMemo(
    () => captionSampleLines(sampleIndex, styleConfig.maxLines),
    [sampleIndex, styleConfig.maxLines],
  );

  const columnWidth = Math.min(width, 560) - inset * 2;
  const stageHeight = clamp(Math.round(height * 0.19) - 44, 88, 180);
  const landscapeWidth = Math.min(columnWidth, Math.round(stageHeight * (16 / 9)));
  const frameWidth =
    orientation === "landscape" ? landscapeWidth : Math.round(stageHeight * (9 / 16));
  const frameHeight =
    orientation === "landscape" ? Math.round(landscapeWidth * (9 / 16)) : stageHeight;

  const layout =
    orientation === "landscape" ? styleConfig.landscapeLayout : styleConfig.portraitLayout;
  const scale = frameWidth / (orientation === "landscape" ? 640 : 360);
  const boxWidth = clamp(layout.widthRatio, 0.35, 1) * frameWidth;
  const boxLeft = clamp(layout.xRatio * frameWidth, 2, Math.max(2, frameWidth - boxWidth - 2));
  const fontSize = Math.max(6, styleConfig.fontSizeSp * scale);
  const lineHeight = fontSize * 1.38;
  const padV = Math.max(2, 8 * scale);
  const padH = Math.max(4, 14 * scale);
  const explicitHeight =
    layout.heightDp > 0
      ? clamp(layout.heightDp * scale, lineHeight + padV * 2, frameHeight * 0.8)
      : undefined;
  const boxHeight = explicitHeight ?? Math.min(frameHeight * 0.8, lines.length * lineHeight + padV * 2);
  const boxTop = clamp(layout.yRatio * frameHeight, 2, Math.max(2, frameHeight - boxHeight - 2));

  return (
    <View
      style={{
        backgroundColor: colors.background,
        borderBottomWidth: 1,
        borderBottomColor: colors.outlineVariant,
        paddingTop: spacing.xs,
        paddingBottom: spacing.s,
      }}
    >
      <View style={[CONTENT_COLUMN, {paddingHorizontal: inset, alignItems: "center", gap: spacing.s}]}>
        <Pressable
          accessibilityRole="image"
          accessibilityLabel="Caption preview"
          onPress={() => setSampleIndex((prev) => prev + 1)}
          style={{
            width: frameWidth,
            height: frameHeight,
            borderRadius: shape.small,
            borderWidth: 1,
            borderColor: colors.outlineVariant,
            overflow: "hidden",
            flexDirection: "row",
          }}
        >
          <View style={{flex: 1, backgroundColor: STAGE_LIGHT}} />
          <View style={{flex: 1, backgroundColor: STAGE_DARK}} />
          <View
            pointerEvents="none"
            style={{
              position: "absolute",
              left: boxLeft,
              top: boxTop,
              width: boxWidth,
              height: explicitHeight,
              maxHeight: frameHeight * 0.8,
              borderRadius: Math.max(3, 12 * scale),
              backgroundColor: hexToRgba(styleConfig.boxColor, styleConfig.boxOpacity),
              paddingHorizontal: padH,
              paddingVertical: padV,
              justifyContent: "flex-end",
              overflow: "hidden",
            }}
          >
            {lines.map((line, index) => (
              <PreviewCaptionLine
                key={`${index}-${line}`}
                text={line}
                fontSize={fontSize}
                lineHeight={lineHeight}
                textColor={styleConfig.textColor}
                textOpacity={styleConfig.textOpacity}
                textOutline={styleConfig.textOutline}
                textShadow={styleConfig.textShadow}
              />
            ))}
          </View>
        </Pressable>
        <SegmentedControl<PreviewOrientation>
          accessibilityLabel="Preview shape"
          value={orientation}
          onSelect={onOrientationChange}
          options={[
            {value: "landscape", label: "16:9", accessibilityLabel: "Landscape 16 by 9"},
            {value: "portrait", label: "9:16", accessibilityLabel: "Portrait 9 by 16"},
          ]}
        />
      </View>
    </View>
  );
}

function SliderRow({
  title,
  value,
  min,
  max,
  step,
  formatValue,
  onChange,
  onCommit,
}: {
  title: string;
  value: number;
  min: number;
  max: number;
  step: number;
  formatValue: (val: number) => string;
  onChange: (val: number) => void;
  onCommit: (val: number) => void;
}) {
  const {colors} = useTheme();
  const [trackWidth, setTrackWidth] = useState(0);
  const trackWidthRef = useRef(0);
  trackWidthRef.current = trackWidth;
  const grantXRef = useRef(0);
  const latestValRef = useRef(value);
  latestValRef.current = value;
  const onChangeRef = useRef(onChange);
  onChangeRef.current = onChange;
  const onCommitRef = useRef(onCommit);
  onCommitRef.current = onCommit;
  const decimals = step < 1 ? 2 : 0;

  const snapValue = useCallback(
    (rawRatio: number) => {
      const raw = min + clamp(rawRatio, 0, 1) * (max - min);
      const stepped = Math.round((raw - min) / step) * step + min;
      return Number(clamp(stepped, min, max).toFixed(decimals));
    },
    [min, max, step, decimals],
  );
  const snapRef = useRef(snapValue);
  snapRef.current = snapValue;

  const panResponder = useMemo(
    () =>
      PanResponder.create({
        onStartShouldSetPanResponder: () => true,
        onMoveShouldSetPanResponder: () => true,
        onPanResponderTerminationRequest: () => false,
        onPanResponderGrant: (evt) => {
          const width = trackWidthRef.current;
          if (width <= 0) return;
          grantXRef.current = evt.nativeEvent.locationX;
          const next = snapRef.current(grantXRef.current / width);
          latestValRef.current = next;
          onChangeRef.current(next);
        },
        onPanResponderMove: (_evt, gestureState) => {
          const width = trackWidthRef.current;
          if (width <= 0) return;
          const next = snapRef.current((grantXRef.current + gestureState.dx) / width);
          if (next !== latestValRef.current) {
            latestValRef.current = next;
            onChangeRef.current(next);
          }
        },
        onPanResponderRelease: () => {
          tick();
          onCommitRef.current(latestValRef.current);
        },
        onPanResponderTerminate: () => {
          onCommitRef.current(latestValRef.current);
        },
      }),
    [],
  );

  const stepBy = (delta: number) => {
    const next = Number(clamp(value + delta, min, max).toFixed(decimals));
    if (next === value) return;
    tick();
    onChange(next);
    onCommit(next);
  };

  const ratio = max > min ? clamp((value - min) / (max - min), 0, 1) : 0;
  const label = formatValue(value);

  return (
    <View style={{paddingTop: spacing.m, paddingBottom: spacing.xs}}>
      <View style={{flexDirection: "row", alignItems: "center", justifyContent: "space-between", gap: spacing.m}}>
        <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>{title}</Text>
        <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant, fontVariant: ["tabular-nums"]}]}>
          {label}
        </Text>
      </View>
      <View
        {...panResponder.panHandlers}
        accessible
        accessibilityRole="adjustable"
        accessibilityLabel={title}
        accessibilityValue={{text: label}}
        accessibilityActions={[{name: "increment"}, {name: "decrement"}]}
        onAccessibilityAction={(event) => {
          if (event.nativeEvent.actionName === "increment") stepBy(step);
          if (event.nativeEvent.actionName === "decrement") stepBy(-step);
        }}
        onLayout={(event) => {
          const w = event.nativeEvent.layout.width;
          setTrackWidth((prev) => (prev === w ? prev : w));
        }}
        style={{height: 44, justifyContent: "center"}}
      >
        <View
          pointerEvents="none"
          style={{height: 4, borderRadius: 2, backgroundColor: colors.outlineVariant, overflow: "hidden"}}
        >
          <View style={{width: `${ratio * 100}%`, height: 4, backgroundColor: colors.accent}} />
        </View>
        {trackWidth > 0 && (
          <View
            pointerEvents="none"
            style={{
              position: "absolute",
              left: clamp(ratio * trackWidth - 10, 0, Math.max(0, trackWidth - 20)),
              width: 20,
              height: 20,
              borderRadius: 10,
              backgroundColor: colors.accent,
              borderWidth: 2,
              borderColor: colors.background,
            }}
          />
        )}
      </View>
    </View>
  );
}

function RuledRows({children}: {children: React.ReactNode}) {
  const {colors} = useTheme();
  return (
    <View style={{marginTop: spacing.s}}>
      {React.Children.toArray(children).map((child, index) => (
        <View key={index} style={{borderBottomWidth: 1, borderBottomColor: colors.outlineVariant}}>
          {child}
        </View>
      ))}
    </View>
  );
}

function InlineControlRow({title, children}: {title: string; children: React.ReactNode}) {
  const {colors} = useTheme();
  return (
    <View
      style={{
        minHeight: 60,
        paddingVertical: spacing.m,
        flexDirection: "row",
        alignItems: "center",
        justifyContent: "space-between",
        gap: spacing.m,
      }}
    >
      <Text style={[typeScale.titleMedium, {color: colors.onSurface, flexShrink: 1}]}>{title}</Text>
      {children}
    </View>
  );
}

function SwatchCircle({
  selected,
  accessibilityLabel,
  onPress,
  fill,
  children,
}: {
  selected: boolean;
  accessibilityLabel: string;
  onPress: () => void;
  fill: string;
  children?: React.ReactNode;
}) {
  const {colors} = useTheme();
  return (
    <PressableScale
      accessibilityRole="radio"
      accessibilityLabel={accessibilityLabel}
      accessibilityState={{selected}}
      onPress={onPress}
      style={{width: 44, height: 48, alignItems: "center", justifyContent: "center"}}
    >
      <View
        style={{
          width: 40,
          height: 40,
          borderRadius: 20,
          borderWidth: 2,
          borderColor: selected ? colors.accent : "transparent",
          padding: 3,
        }}
      >
        <View
          style={{
            flex: 1,
            borderRadius: 15,
            backgroundColor: fill,
            borderWidth: 1,
            borderColor: colors.outlineVariant,
            alignItems: "center",
            justifyContent: "center",
          }}
        >
          {children}
        </View>
      </View>
    </PressableScale>
  );
}

function ColorRow({
  title,
  swatches,
  selectedHex,
  onSelectHex,
  onOpenCustom,
}: {
  title: string;
  swatches: Array<{label: string; hex: string}>;
  selectedHex: string;
  onSelectHex: (hex: string) => void;
  onOpenCustom: () => void;
}) {
  const {colors} = useTheme();
  const current = selectedHex.toUpperCase();
  const custom = !swatches.some((swatch) => swatch.hex.toUpperCase() === current);
  return (
    <View style={{paddingTop: spacing.m, paddingBottom: spacing.xs}}>
      <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>{title}</Text>
      <View style={{flexDirection: "row", flexWrap: "wrap", alignItems: "center", marginTop: spacing.xs}}>
        {swatches.map((swatch) => {
          const selected = swatch.hex.toUpperCase() === current;
          return (
            <SwatchCircle
              key={swatch.hex}
              selected={selected}
              accessibilityLabel={`${title}: ${swatch.label}`}
              fill={swatch.hex}
              onPress={() => {
                if (selected) return;
                tick();
                onSelectHex(swatch.hex);
              }}
            />
          );
        })}
        <SwatchCircle
          selected={custom}
          accessibilityLabel={`${title}: custom`}
          fill={custom ? current : colors.background}
          onPress={onOpenCustom}
        >
          <Icon
            name="add"
            size={18}
            color={custom ? (isLightHex(current) ? "#17171A" : "#FFFFFF") : colors.onSurfaceVariant}
          />
        </SwatchCircle>
      </View>
    </View>
  );
}

function PresetRow({
  styleConfig,
  onApply,
}: {
  styleConfig: CaptionStylePayload;
  onApply: (preset: StylePreset) => void;
}) {
  const {colors} = useTheme();
  return (
    <View style={{paddingTop: spacing.m, paddingBottom: spacing.s}}>
      <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>Presets</Text>
      <View style={{flexDirection: "row", marginTop: spacing.xs}}>
        {STYLE_PRESETS.map((preset) => {
          const selected = presetMatches(styleConfig, preset);
          return (
            <PressableScale
              key={preset.id}
              accessibilityRole="radio"
              accessibilityLabel={`${preset.label} preset`}
              accessibilityState={{selected}}
              onPress={() => {
                tick();
                onApply(preset);
              }}
              style={{flex: 1, alignItems: "center"}}
            >
              <View style={{height: 48, alignItems: "center", justifyContent: "center"}}>
                <View
                  style={{
                    width: 40,
                    height: 40,
                    borderRadius: 20,
                    borderWidth: 2,
                    borderColor: selected ? colors.accent : "transparent",
                    padding: 3,
                  }}
                >
                  <View
                    style={{
                      flex: 1,
                      borderRadius: 15,
                      backgroundColor: preset.patch.boxColor,
                      borderWidth: 1,
                      borderColor: colors.outlineVariant,
                      alignItems: "center",
                      justifyContent: "center",
                    }}
                  >
                    <Text style={[typeScale.labelMedium, {color: preset.patch.textColor}]}>Aa</Text>
                  </View>
                </View>
              </View>
              <Text
                numberOfLines={1}
                style={[
                  typeScale.labelMedium,
                  {color: selected ? colors.onSurface : colors.onSurfaceVariant, textAlign: "center"},
                ]}
              >
                {preset.label}
              </Text>
            </PressableScale>
          );
        })}
      </View>
    </View>
  );
}

function CustomColorDialog({
  title,
  initialHex,
  onCancel,
  onApply,
}: {
  title: string;
  initialHex: string;
  onCancel: () => void;
  onApply: (hex: string) => void;
}) {
  const {colors} = useTheme();
  const [draft, setDraft] = useState(initialHex.toUpperCase());
  const validHex = normalizeHex(draft);
  return (
    <DialogShell
      title={title}
      onDismiss={onCancel}
      actions={
        <View style={{flexDirection: "row", gap: spacing.s}}>
          <Button variant="text" label="Cancel" onPress={onCancel} />
          <Button
            label="Apply"
            disabled={validHex == null}
            onPress={() => {
              if (validHex != null) onApply(validHex);
            }}
          />
        </View>
      }
    >
      <View style={{gap: spacing.m}}>
        <View style={{flexDirection: "row", alignItems: "center", gap: spacing.m}}>
          <View
            style={{
              width: 44,
              height: 44,
              borderRadius: 22,
              backgroundColor: validHex ?? colors.surfaceVariant,
              borderWidth: 1,
              borderColor: colors.outlineVariant,
            }}
          />
          <View style={{flex: 1}}>
            <TextField
              value={draft}
              onChangeText={setDraft}
              placeholder="#FFFFFF"
              autoCapitalize="characters"
              autoCorrect={false}
              maxLength={7}
              accessibilityLabel={`${title} hex value`}
            />
          </View>
        </View>
        {validHex == null && (
          <Text style={[typeScale.bodySmall, {color: colors.error}]}>
            Enter a 6-digit hex color like #101114.
          </Text>
        )}
      </View>
    </DialogShell>
  );
}

export function CaptionStyleScreen({onClose}: {onClose: () => void}) {
  const {colors} = useTheme();
  const [settings, setSettings] = useState<CaptionSettingsPayload>(
    GatenCaptions.DEFAULT_CAPTION_SETTINGS,
  );
  const [draftStyle, setDraftStyle] = useState<CaptionStylePayload | null>(null);
  const [orientation, setOrientation] = useState<PreviewOrientation>("landscape");
  const [moreOpen, setMoreOpen] = useState(false);
  const [customColorTarget, setCustomColorTarget] = useState<"textColor" | "boxColor" | null>(null);
  const [undoStyle, setUndoStyle] = useState<StyleFields | null>(null);
  const readSeq = useRef(0);
  const mounted = useRef(true);

  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);

  const refresh = useCallback(() => {
    readSeq.current += 1;
    const seq = readSeq.current;
    void GatenCaptions.getCaptionSettings()
      .then((next) => {
        if (seq === readSeq.current && mounted.current) setSettings(next);
      })
      .catch(() => {
        if (seq === readSeq.current && mounted.current) {
          void GatenPlatform.toast("Could not read caption style.");
        }
      });
  }, []);

  useEffect(() => {
    refresh();
    const appSub = AppState.addEventListener("change", (state) => {
      if (state === "active") refresh();
    });
    return () => {
      readSeq.current += 1;
      appSub.remove();
    };
  }, [refresh]);

  useEffect(() => {
    if (undoStyle == null) return;
    const timer = setTimeout(() => setUndoStyle(null), UNDO_WINDOW_MS);
    return () => clearTimeout(timer);
  }, [undoStyle]);

  const style = draftStyle ?? settings.style;
  const layoutKey = orientation === "landscape" ? "landscapeLayout" : "portraitLayout";
  const layout: CaptionBoxLayoutPayload = style[layoutKey];
  const ratioLabel = orientation === "landscape" ? "16:9" : "9:16";

  const commitStylePatch = useCallback(
    (patch: Partial<CaptionStylePayload>) => {
      readSeq.current += 1;
      setDraftStyle(null);
      setSettings((prev) => ({...prev, style: {...prev.style, ...patch}}));
      void GatenCaptions.updateCaptionStyle(patch)
        .then((next) => {
          if (mounted.current) setSettings(next);
        })
        .catch(() => {
          void GatenPlatform.toast("Could not save caption style.");
          refresh();
        });
    },
    [refresh],
  );

  const draftPatch = (patch: Partial<CaptionStylePayload>) =>
    setDraftStyle((prev) => ({...(prev ?? settings.style), ...patch}));

  const draftLayout = (patch: Partial<CaptionBoxLayoutPayload>) =>
    setDraftStyle((prev) => {
      const base = prev ?? settings.style;
      return {...base, [layoutKey]: {...base[layoutKey], ...patch}};
    });

  const commitLayout = (patch: Partial<CaptionBoxLayoutPayload>) =>
    commitStylePatch({[layoutKey]: {...settings.style[layoutKey], ...patch}});

  const resetLayout = () => {
    tick();
    setDraftStyle(null);
    void GatenCaptions.resetCaptionLayout()
      .then((next) => {
        if (mounted.current) setSettings(next);
        void GatenPlatform.toast("Caption position and size reset.");
      })
      .catch(() => {
        void GatenPlatform.toast("Could not reset caption layout.");
      });
  };

  const resetStyle = () => {
    tick();
    setUndoStyle(pickStyleFields(settings.style));
    commitStylePatch(CLASSIC_DEFAULTS);
  };

  const undoReset = () => {
    if (undoStyle == null) return;
    tick();
    commitStylePatch(undoStyle);
    setUndoStyle(null);
  };

  const heightValue = layout.heightDp === 0 ? 50 : clamp(layout.heightDp, 60, 360);
  const showLegibilityAction =
    style.boxOpacity < 0.35 && style.textOutline === "none" && !style.textShadow;

  return (
    <View style={{flex: 1}}>
      <SettingsPageScaffold
        title="Caption style"
        onClose={onClose}
        stickyTop={
          <CaptionPreview styleConfig={style} orientation={orientation} onOrientationChange={setOrientation} />
        }
      >
        <RuledRows>
          <PresetRow styleConfig={style} onApply={(preset) => commitStylePatch(preset.patch)} />
          <SliderRow
            title="Text size"
            value={style.fontSizeSp}
            min={12}
            max={36}
            step={1}
            formatValue={(v) => `${v} sp`}
            onChange={(fontSizeSp) => draftPatch({fontSizeSp})}
            onCommit={(fontSizeSp) => commitStylePatch({fontSizeSp})}
          />
          <InlineControlRow title="Lines">
            <SegmentedControl<number>
              accessibilityLabel="Lines"
              value={style.maxLines}
              onSelect={(maxLines) => commitStylePatch({maxLines})}
              options={[1, 2, 3, 4].map((count) => ({
                value: count,
                label: String(count),
                accessibilityLabel: count === 1 ? "1 line" : `${count} lines`,
              }))}
            />
          </InlineControlRow>
          <ColorRow
            title="Text color"
            swatches={TEXT_COLOR_SWATCHES}
            selectedHex={style.textColor}
            onSelectHex={(textColor) => commitStylePatch({textColor})}
            onOpenCustom={() => setCustomColorTarget("textColor")}
          />
          <ColorRow
            title="Box color"
            swatches={BOX_COLOR_SWATCHES}
            selectedHex={style.boxColor}
            onSelectHex={(boxColor) => commitStylePatch({boxColor})}
            onOpenCustom={() => setCustomColorTarget("boxColor")}
          />
          <View>
            <SliderRow
              title="Box opacity"
              value={style.boxOpacity}
              min={0}
              max={1}
              step={0.05}
              formatValue={(v) => `${Math.round(v * 100)}%`}
              onChange={(boxOpacity) => draftPatch({boxOpacity})}
              onCommit={(boxOpacity) => commitStylePatch({boxOpacity})}
            />
            {showLegibilityAction && (
              <View style={{alignItems: "flex-start", marginStart: -spacing.m, marginBottom: spacing.xs}}>
                <Button
                  variant="text"
                  label="Add an outline for legibility"
                  onPress={() => {
                    tick();
                    commitStylePatch({textOutline: "thin"});
                  }}
                />
              </View>
            )}
          </View>
        </RuledRows>

        <View style={{marginTop: spacing.xl, borderBottomWidth: 1, borderBottomColor: colors.outlineVariant}}>
          <Pressable
            accessibilityRole="button"
            accessibilityLabel="More options"
            accessibilityState={{expanded: moreOpen}}
            onPress={() => setMoreOpen((prev) => !prev)}
            style={{
              minHeight: 52,
              flexDirection: "row",
              alignItems: "center",
              justifyContent: "space-between",
            }}
          >
            <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>More options</Text>
            <DisclosureChevron expanded={moreOpen} size={15} color={colors.fine} />
          </Pressable>
          <Collapsible expanded={moreOpen}>
            <View style={{paddingBottom: spacing.m}}>
              <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant, marginTop: spacing.s}]}>
                {`Box size (${ratioLabel})`}
              </Text>
              <SliderRow
                title="Width"
                value={layout.widthRatio}
                min={0.35}
                max={1}
                step={0.05}
                formatValue={(v) => `${Math.round(v * 100)}%`}
                onChange={(widthRatio) => draftLayout({widthRatio})}
                onCommit={(widthRatio) => commitLayout({widthRatio})}
              />
              <SliderRow
                title="Height"
                value={heightValue}
                min={50}
                max={360}
                step={10}
                formatValue={(v) => (v <= 50 ? "Auto" : `${v} dp`)}
                onChange={(v) => draftLayout({heightDp: v <= 50 ? 0 : v})}
                onCommit={(v) => commitLayout({heightDp: v <= 50 ? 0 : v})}
              />
              <SliderRow
                title="Text opacity"
                value={style.textOpacity}
                min={0.5}
                max={1}
                step={0.05}
                formatValue={(v) => `${Math.round(v * 100)}%`}
                onChange={(textOpacity) => draftPatch({textOpacity})}
                onCommit={(textOpacity) => commitStylePatch({textOpacity})}
              />
              <InlineControlRow title="Outline">
                <SegmentedControl<TextOutline>
                  accessibilityLabel="Outline"
                  value={style.textOutline}
                  onSelect={(textOutline) => commitStylePatch({textOutline})}
                  options={[
                    {value: "none", label: "Off"},
                    {value: "thin", label: "Thin"},
                    {value: "thick", label: "Thick"},
                  ]}
                />
              </InlineControlRow>
              <SwitchRow
                title="Drop shadow"
                value={style.textShadow}
                onValueChange={(textShadow) => commitStylePatch({textShadow})}
              />
              <SwitchRow
                title="Show lock button when locked"
                summary="When locked"
                value={style.showLockPill}
                onValueChange={(showLockPill) => commitStylePatch({showLockPill})}
              />
              <View style={{flexDirection: "row", flexWrap: "wrap", marginStart: -spacing.m, marginTop: spacing.xs}}>
                <Button variant="text" label="Reset position & size" onPress={resetLayout} />
                <Button variant="text" label="Reset style" onPress={resetStyle} />
              </View>
            </View>
          </Collapsible>
        </View>
      </SettingsPageScaffold>

      {undoStyle != null && (
        <Snackbar
          message="Style reset to Classic"
          action="Undo"
          onAction={undoReset}
          onDismiss={() => setUndoStyle(null)}
        />
      )}

      {customColorTarget != null && (
        <CustomColorDialog
          title={customColorTarget === "textColor" ? "Custom text color" : "Custom box color"}
          initialHex={customColorTarget === "textColor" ? style.textColor : style.boxColor}
          onCancel={() => setCustomColorTarget(null)}
          onApply={(hex) => {
            const key = customColorTarget;
            setCustomColorTarget(null);
            commitStylePatch({[key]: hex});
          }}
        />
      )}
    </View>
  );
}
