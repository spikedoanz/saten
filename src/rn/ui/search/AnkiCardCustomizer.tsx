import React, {useEffect, useMemo, useState} from "react";
import {
  Image,
  KeyboardAvoidingView,
  Modal,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
  useWindowDimensions,
} from "react-native";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import * as SatenAnki from "../../native/SatenAnki";
import type {
  AnkiCardImageMode,
  AnkiCardStyle,
  AnkiPreferencesResult,
} from "../../native/SatenAnki";
import {displayHeadword} from "../../native/SatenDict";
import * as SatenLookupSheet from "../../native/SatenLookupSheet";
import type {SentenceBox} from "../../native/SatenLookupSheet";
import {Button, IconButton} from "../components";
import {PressableScale} from "../PressableScale";
import {LoadingLine} from "../review/review-ui";
import {useTheme} from "../theme";
import {shape, spacing, typeScale} from "../tokens";
import {
  resolveEditedHighlight,
  sentenceHighlightSegments,
  type ExportContext,
  type ExportEntry,
} from "./useAnkiExport";

export interface AnkiCardSentenceContext {
  sentence: string;
  surface: string;
  start?: number;
  end?: number;
  sentenceBoxes?: SentenceBox[];
  cropToSentence?: boolean;
  inOverlay?: boolean;
}

export interface AnkiCardCustomizerProps {
  visible: boolean;
  entry: ExportEntry;
  ankiSettings: AnkiPreferencesResult;
  sentenceContext?: AnkiCardSentenceContext;
  onClose: () => void;
  onAdd: (context: ExportContext) => void;
}

type ScreenshotMode = "spotlight" | "full" | "none";

const STYLE_SEGMENTS: {value: AnkiCardStyle; label: string}[] = [
  {value: "WORD", label: "Word card"},
  {value: "SENTENCE", label: "Sentence card"},
];

const IMAGE_SEGMENTS: {value: ScreenshotMode; label: string}[] = [
  {value: "spotlight", label: "Focused"},
  {value: "full", label: "Full"},
  {value: "none", label: "Off"},
];

function initialScreenshotMode(ankiSettings: AnkiPreferencesResult): ScreenshotMode {
  const mode = (ankiSettings.imageMode ?? "NONE").toLowerCase();
  return mode === "spotlight" || mode === "full" ? mode : "none";
}

export function AnkiCardCustomizer({
  visible,
  entry,
  ankiSettings,
  sentenceContext,
  onClose,
  onAdd,
}: AnkiCardCustomizerProps) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const {width, height} = useWindowDimensions();
  const inOverlay = sentenceContext?.inOverlay === true;

  const [cardStyle, setCardStyle] = useState<AnkiCardStyle>(ankiSettings.cardStyle ?? "WORD");
  const [sentence, setSentence] = useState(sentenceContext?.sentence ?? "");
  const [imageMode, setImageMode] = useState<ScreenshotMode>(() => initialScreenshotMode(ankiSettings));
  const [galleryUri, setGalleryUri] = useState<string | null>(null);
  const [previewUri, setPreviewUri] = useState<string | null>(null);
  const [hasScreenshot, setHasScreenshot] = useState(false);
  const [previewLoading, setPreviewLoading] = useState(false);

  useEffect(() => {
    if (!visible) return;
    setCardStyle(ankiSettings.cardStyle ?? "WORD");
    setSentence(sentenceContext?.sentence ?? "");
    setImageMode(initialScreenshotMode(ankiSettings));
    setGalleryUri(null);
    setPreviewUri(null);
  }, [
    visible,
    entry.id,
    sentenceContext?.sentence,
    ankiSettings.cardStyle,
    ankiSettings.imageMode,
  ]);

  useEffect(() => {
    if (!visible || galleryUri != null) return;
    let cancelled = false;
    setPreviewLoading(imageMode !== "none");
    void SatenAnki.generateImagePreview(
      imageMode,
      sentenceContext?.sentenceBoxes ?? null,
      sentenceContext?.cropToSentence ?? true,
    )
      .then((result) => {
        if (cancelled) return;
        setHasScreenshot(result.hasScreenshot);
        setPreviewUri(result.uri);
      })
      .catch(() => {
        if (cancelled) return;
        setHasScreenshot(false);
        setPreviewUri(null);
      })
      .finally(() => {
        if (!cancelled) setPreviewLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [visible, imageMode, galleryUri, sentenceContext?.sentenceBoxes, sentenceContext?.cropToSentence]);

  useEffect(() => {
    return () => {
      if (inOverlay) SatenLookupSheet.setTextEntryActive(false);
    };
  }, [inOverlay]);

  const headword = displayHeadword(entry);
  const trimmedSentence = sentence.trim();
  const highlight = useMemo(
    () =>
      resolveEditedHighlight(
        trimmedSentence,
        sentenceContext?.sentence,
        sentenceContext?.surface ?? headword,
        sentenceContext?.start,
        sentenceContext?.end,
      ),
    [
      trimmedSentence,
      sentenceContext?.sentence,
      sentenceContext?.surface,
      sentenceContext?.start,
      sentenceContext?.end,
      headword,
    ],
  );
  const previewSegments = useMemo(
    () =>
      sentenceHighlightSegments(
        trimmedSentence,
        highlight.surface,
        highlight.start,
        highlight.end,
      ),
    [trimmedSentence, highlight.surface, highlight.start, highlight.end],
  );

  if (!visible) return null;

  const pickImage = async () => {
    try {
      const picked = await SatenAnki.pickGalleryImage();
      if (picked) {
        setGalleryUri(picked);
      }
    } catch {
    }
  };

  const handleAdd = () => {
    if (inOverlay) SatenLookupSheet.setTextEntryActive(false);
    const effectiveImageMode: AnkiCardImageMode =
      galleryUri != null ? "uri" : hasScreenshot ? imageMode : "none";
    onAdd({
      sentence: trimmedSentence.length > 0 ? trimmedSentence : undefined,
      surface: highlight.surface,
      start: highlight.start,
      end: highlight.end,
      sentenceBoxes: sentenceContext?.sentenceBoxes,
      cropToSentence: sentenceContext?.cropToSentence,
      cardStyle,
      imageMode: effectiveImageMode,
      imageUri: galleryUri ?? undefined,
    });
  };

  const handleClose = () => {
    if (inOverlay) SatenLookupSheet.setTextEntryActive(false);
    onClose();
  };

  const narrow = width < 360;
  const cardMaxHeight = Math.max(320, height - insets.top - insets.bottom - spacing.xl * 2);

  const formContent = (
    <View style={styles.sections}>
      <View style={styles.section}>
        <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant}]}>Card style</Text>
        <SegmentedBar
          options={STYLE_SEGMENTS}
          value={cardStyle}
          onChange={setCardStyle}
        />
        {cardStyle === "SENTENCE" && trimmedSentence.length === 0 && (
          <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant}]}>
            Add a sentence below to show it on the front.
          </Text>
        )}
      </View>

      <View style={styles.section}>
        <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant}]}>Sentence</Text>
        <View
          style={[
            styles.sentenceInputBox,
            {backgroundColor: colors.surfaceVariant, borderRadius: shape.small},
          ]}
        >
          <TextInput
            value={sentence}
            onChangeText={setSentence}
            multiline
            placeholder="Optional context sentence"
            placeholderTextColor={colors.onSurfaceVariant}
            cursorColor={colors.accent}
            selectionColor={colors.selection}
            selectionHandleColor={colors.accent}
            underlineColorAndroid="transparent"
            onFocus={() => {
              if (inOverlay) SatenLookupSheet.setTextEntryActive(true);
            }}
            onBlur={() => {
              if (inOverlay) SatenLookupSheet.setTextEntryActive(false);
            }}
            style={[typeScale.bodyMedium, styles.sentenceInput, {color: colors.onSurface}]}
          />
        </View>
        {previewSegments.length > 0 && (
          <View
            style={[
              styles.sentencePreviewBox,
              {
                borderColor: colors.outlineVariant,
                borderRadius: shape.small,
              },
            ]}
          >
            <Text style={[typeScale.bodyMedium, {color: colors.onSurface}]}>
              {previewSegments.map((segment, index) => (
                <Text
                  key={index}
                  style={
                    segment.bold
                      ? {
                          color: colors.primary,
                          fontWeight: typeScale.titleMedium.fontWeight,
                          textDecorationLine: "underline",
                        }
                      : undefined
                  }
                >
                  {segment.text}
                </Text>
              ))}
            </Text>
          </View>
        )}
      </View>

      {(hasScreenshot || !inOverlay) && (
        <View style={styles.section}>
          <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant}]}>Image</Text>
          {hasScreenshot && galleryUri == null ? (
            <>
              <SegmentedBar
                options={IMAGE_SEGMENTS}
                value={imageMode}
                onChange={setImageMode}
              />
              {imageMode !== "none" && (
                previewLoading ? (
                  <LoadingLine text="Rendering preview" size="medium" />
                ) : previewUri != null ? (
                  <Image
                    source={{uri: previewUri}}
                    resizeMode="contain"
                    style={[
                      styles.previewImage,
                      {
                        height: inOverlay ? 156 : 180,
                        backgroundColor: colors.surfaceVariant,
                        borderRadius: shape.small,
                      },
                    ]}
                  />
                ) : null
              )}
            </>
          ) : galleryUri != null ? (
            <View style={styles.galleryBlock}>
              <Image
                source={{uri: galleryUri}}
                resizeMode="contain"
                style={[
                  styles.previewImage,
                  {
                    height: inOverlay ? 156 : 180,
                    backgroundColor: colors.surfaceVariant,
                    borderRadius: shape.small,
                  },
                ]}
              />
              <Button
                variant="text"
                label="Remove"
                style={{alignSelf: "flex-start"}}
                onPress={() => setGalleryUri(null)}
              />
            </View>
          ) : (
            <Button
              variant="outlined"
              label="Attach image"
              style={{alignSelf: "flex-start"}}
              onPress={() => void pickImage()}
            />
          )}
        </View>
      )}
    </View>
  );

  const footerActions = (
    <View style={styles.actions}>
      <Button variant="text" label="Cancel" onPress={handleClose} />
      <Button variant="filled" label="Add to Anki" onPress={handleAdd} />
    </View>
  );

  if (inOverlay) {
    return (
      <KeyboardAvoidingView
        behavior="padding"
        style={[StyleSheet.absoluteFill, styles.overlayRoot, {backgroundColor: colors.surface}]}
      >
        <View style={[styles.overlayHeader, {borderBottomColor: colors.outlineVariant}]}>
          <View style={styles.headerText}>
            <Text style={[typeScale.titleLarge, {color: colors.onSurface}]}>Customize card</Text>
            <Text numberOfLines={1} style={[typeScale.bodySmall, {color: colors.onSurfaceVariant}]}>
              {headword}
            </Text>
          </View>
          <IconButton name="close" accessibilityLabel="Close customizer" onPress={handleClose} />
        </View>
        <ScrollView
          style={styles.flex}
          contentContainerStyle={styles.overlayScroll}
          keyboardShouldPersistTaps="handled"
          showsVerticalScrollIndicator={false}
        >
          {formContent}
        </ScrollView>
        <View
          style={[
            styles.overlayFooter,
            {
              borderTopColor: colors.outlineVariant,
              paddingBottom: insets.bottom + spacing.m,
            },
          ]}
        >
          {footerActions}
        </View>
      </KeyboardAvoidingView>
    );
  }

  return (
    <Modal transparent animationType="fade" onRequestClose={handleClose} visible={visible}>
      <KeyboardAvoidingView
        behavior="padding"
        style={[
          styles.modalBackdrop,
          {paddingVertical: spacing.xl, paddingHorizontal: narrow ? spacing.l : spacing.xl},
        ]}
      >
        <Pressable style={StyleSheet.absoluteFill} onPress={handleClose} />
        <View
          style={[
            styles.modalCard,
            {
              backgroundColor: colors.surface,
              borderRadius: shape.medium,
              paddingVertical: spacing.xl,
              paddingHorizontal: narrow ? spacing.l : spacing.xl,
              maxHeight: cardMaxHeight,
            },
          ]}
        >
          <View style={styles.modalHeader}>
            <Text style={[typeScale.titleLarge, {color: colors.onSurface}]}>Customize card</Text>
            <Text numberOfLines={1} style={[typeScale.bodySmall, {color: colors.onSurfaceVariant}]}>
              {headword}
            </Text>
          </View>
          <ScrollView
            style={styles.modalScroll}
            keyboardShouldPersistTaps="handled"
            showsVerticalScrollIndicator={false}
          >
            {formContent}
          </ScrollView>
          <View style={styles.modalFooter}>{footerActions}</View>
        </View>
      </KeyboardAvoidingView>
    </Modal>
  );
}

function SegmentedBar<T extends string>({
  options,
  value,
  onChange,
}: {
  options: {value: T; label: string}[];
  value: T;
  onChange: (next: T) => void;
}) {
  const {colors} = useTheme();
  return (
    <View
      style={[
        styles.segmentedTrack,
        {backgroundColor: colors.surfaceVariant, borderRadius: shape.small},
      ]}
    >
      {options.map((option) => {
        const selected = option.value === value;
        return (
          <PressableScale
            key={option.value}
            accessibilityRole="button"
            accessibilityState={{selected}}
            onPress={() => onChange(option.value)}
            style={[
              styles.segmentedOption,
              {
                borderRadius: shape.brandTile,
                backgroundColor: selected ? colors.surface : "transparent",
              },
            ]}
          >
            <Text
              numberOfLines={1}
              style={[
                typeScale.labelMedium,
                {color: selected ? colors.onSurface : colors.onSurfaceVariant},
              ]}
            >
              {option.label}
            </Text>
          </PressableScale>
        );
      })}
    </View>
  );
}

const styles = StyleSheet.create({
  flex: {flex: 1},
  overlayRoot: {flex: 1},
  overlayHeader: {
    flexDirection: "row",
    alignItems: "center",
    paddingLeft: spacing.contentInset,
    paddingRight: spacing.s,
    paddingVertical: spacing.s,
    borderBottomWidth: 1,
  },
  headerText: {flex: 1, minWidth: 0},
  overlayScroll: {
    paddingHorizontal: spacing.contentInset,
    paddingVertical: spacing.l,
  },
  overlayFooter: {
    paddingHorizontal: spacing.contentInset,
    paddingTop: spacing.m,
    borderTopWidth: 1,
  },
  modalBackdrop: {
    flex: 1,
    backgroundColor: "rgba(0,0,0,0.5)",
    alignItems: "center",
    justifyContent: "center",
  },
  modalCard: {
    width: "100%",
    maxWidth: 420,
    flexShrink: 1,
  },
  modalHeader: {
    gap: spacing.xs,
    marginBottom: spacing.m,
  },
  modalScroll: {
    flexShrink: 1,
  },
  modalFooter: {
    marginTop: spacing.l,
  },
  sections: {
    gap: spacing.l,
  },
  section: {
    gap: spacing.s,
  },
  segmentedTrack: {
    flexDirection: "row",
    padding: spacing.xs,
    gap: spacing.xs,
  },
  segmentedOption: {
    flex: 1,
    minHeight: 40,
    alignItems: "center",
    justifyContent: "center",
    paddingHorizontal: spacing.s,
    paddingVertical: spacing.xs,
  },
  sentenceInputBox: {
    paddingHorizontal: spacing.l,
    paddingVertical: spacing.m,
    minHeight: 68,
  },
  sentenceInput: {
    padding: 0,
    minHeight: 44,
    maxHeight: 112,
    textAlignVertical: "top",
  },
  sentencePreviewBox: {
    borderWidth: 1,
    paddingHorizontal: spacing.m,
    paddingVertical: spacing.s,
  },
  galleryBlock: {
    gap: spacing.xs,
  },
  previewImage: {
    width: "100%",
  },
  actions: {
    flexDirection: "row",
    justifyContent: "flex-end",
    alignItems: "center",
    gap: spacing.s,
  },
});
