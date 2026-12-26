/**
 * Saten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * Edits a local draft and saves it only on Save. Collection/field reads happen through the
 * bridge; selecting an existing note type never changes its templates or any notes in AnkiDroid.
 *
 * Save is offered only when there is something to save and what there is would pass validation, so
 * the button and the reason it cannot be pressed never disagree: the moment the draft turns dirty
 * and invalid, the reason is on the page below it rather than behind a toast that had to be
 * provoked.
 */
import React, {useEffect, useRef, useState} from "react";
import {
  BackHandler,
  KeyboardAvoidingView,
  Modal,
  PermissionsAndroid,
  Pressable,
  ScrollView,
  Text,
  View,
  useWindowDimensions,
  type GestureResponderEvent,
  type Permission,
} from "react-native";
import * as SatenAnki from "../../native/SatenAnki";
import type {
  AnkiCardStyle,
  AnkiDeckResult,
  AnkiImageMode,
  AnkiPreferencesResult,
  AnkiReviewButtons,
  AnkiSettingsError,
  AnkiStatus,
} from "../../native/SatenAnki";
import * as SatenPlatform from "../../native/SatenPlatform";
import {Button, Icon} from "../components";
import {DialogShell} from "../DialogShell";
import {Collapsible, DisclosureChevron} from "../Collapsible";
import {PressableScale} from "../PressableScale";
import {reviewStore} from "../review/review-store";
import {LoadingLine} from "../review/review-ui";
import {ScreenHeader} from "../ScreenHeader";
import {AnkiSettingsSkeleton} from "./AnkiSettingsSkeleton";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {useTheme} from "../theme";
import {APP_FONT, contentInsetFor, spacing, typeScale} from "../tokens";
import {
  CONTENT_COLUMN,
  FieldLabel,
  HelpAction,
  SettingsGroup,
  SettingsTile,
  SwitchRow,
  TextField,
} from "./settings-components";
import {
  ANKI_FIELD_LABELS,
  DEFAULT_BACK,
  DEFAULT_CSS,
  DEFAULT_FRONT,
  VALIDATION_MESSAGES,
  draftsEqual,
  validationError,
  type AnkiField,
} from "./anki-validation";

const CARD_STYLE_OPTIONS: {value: AnkiCardStyle; title: string; summary: string}[] = [
  {
    value: "WORD",
    title: "Word card",
    summary: "Word on front; reading, meaning, and sentence on back",
  },
  {
    value: "SENTENCE",
    title: "Sentence card",
    summary: "Sentence on front when captured; word and meaning on back",
  },
];

const IMAGE_MODE_OPTIONS: {value: AnkiImageMode; title: string; summary: string}[] = [
  {
    value: "NONE",
    title: "Off",
    summary: "Do not attach a screenshot automatically",
  },
  {
    value: "SPOTLIGHT",
    title: "Focused screenshot",
    summary: "Dimmed background around the sentence",
  },
  {
    value: "FULL",
    title: "Full screenshot",
    summary: "Attach the full lookup screenshot",
  },
];

const REVIEW_BUTTONS_OPTIONS: {value: AnkiReviewButtons; title: string; summary: string}[] = [
  {
    value: "FOUR_BUTTONS",
    title: "Standard (4 buttons)",
    summary: "Again, Hard, Good, and Easy",
  },
  {
    value: "TWO_BUTTONS",
    title: "Simple (2 buttons)",
    summary: "Again and Good only",
  },
];

const HELP_PARAGRAPHS = [
  "Without Anki access, Add to Anki is unavailable. Grant access here to add cards.",
  "Review buttons chooses whether Anki reviews show all four ratings (Again, Hard, Good, Easy) or only Again and Good.",
  "Choose a deck or enter a new name. New decks are created on export.",
  "Separate tags with spaces. Leave blank for none.",
  "Default card style chooses whether new cards show the word or captured sentence on the front. Sentence cards fall back to the word when no sentence is present.",
  "Default card image attaches a focused or full screenshot from screen lookups when available.",
  "Map Expression to at least one field. Duplicates check the first mapped field across all decks for this note type, and Image cannot be mapped to the first field. Select a note type again to reload its fields.",
  "Anki note types keep their own templates and styling. Cloze note types are not supported.",
  "Use {{Expression}}, {{Reading}}, {{Meaning}}, {{Sentence}}, {{Image}}, and {{SentenceFront}} in HTML. {{FrontSide}} repeats the front on the back; conditional sections such as {{#Sentence}}…{{/Sentence}} and {{#SentenceFront}}…{{/SentenceFront}} are supported. {{Meaning}} includes glosses and part of speech. Layout edits affect future exports only; existing cards keep their note type.",
];

/** The AnkiDroid permission the database reads and writes live behind. */
const ANKI_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE";

export function AnkiSettingsScreen({
  onClose,
  isCurrentDestination,
}: {
  onClose: () => void;
  isCurrentDestination: boolean;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const {width} = useWindowDimensions();
  const horizontalInset = contentInsetFor(width);
  const [draft, setDraft] = useState<AnkiPreferencesResult | null>(null);
  const [showAdvanced, setShowAdvanced] = useState(false);
  const [status, setStatus] = useState<AnkiStatus>("notInstalled");
  const [collection, setCollection] = useState<SatenAnki.AnkiCollectionResult | null>(null);
  const [studyDecks, setStudyDecks] = useState<AnkiDeckResult[]>([]);
  const [studyDeckIds, setStudyDeckIds] = useState<number[] | null>(null);
  const [preferencesRefresh, setPreferencesRefresh] = useState(0);
  const [preferencesLoading, setPreferencesLoading] = useState(true);
  const [preferencesLoadFailed, setPreferencesLoadFailed] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const [loading, setLoading] = useState(false);
  const [loadingFields, setLoadingFields] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveFailed, setSaveFailed] = useState(false);
  const [saveValidationError, setSaveValidationError] = useState<AnkiSettingsError | null>(null);
  const [readFailed, setReadFailed] = useState(false);
  const [confirmDiscard, setConfirmDiscard] = useState(false);
  // What is on disk, to tell an edited draft from an untouched one.
  const savedRef = useRef<AnkiPreferencesResult | null>(null);
  const savedStudyDeckIdsRef = useRef<number[] | null>(null);

  // The saved configuration arrives once, and the draft is seeded from it: the page never argues
  // with a form it has not read.
  useEffect(() => {
    let cancelled = false;
    setPreferencesLoading(true);
    setPreferencesLoadFailed(false);
    savedRef.current = null;
    savedStudyDeckIdsRef.current = null;
    setDraft(null);
    setStudyDeckIds(null);
    void Promise.all([SatenAnki.getPreferences(), SatenAnki.getStudyDeckIds()]).then(
      ([saved, savedDeckIds]) => {
        if (cancelled) return;
        savedRef.current = saved;
        savedStudyDeckIdsRef.current = normalizeDeckIds(savedDeckIds);
        setStudyDeckIds(normalizeDeckIds(savedDeckIds));
        setDraft(saved);
      },
      () => {
        if (!cancelled) setPreferencesLoadFailed(true);
      }
    ).finally(() => {
      if (!cancelled) setPreferencesLoading(false);
    });
    return () => {
      cancelled = true;
    };
  }, [preferencesRefresh]);

  useEffect(() => {
    let cancelled = false;
    void SatenAnki.status().then((v) => {
      if (!cancelled) setStatus(v);
    });
    return () => {
      cancelled = true;
    };
  }, []);

  // An outgoing entry may still be composed while the next page is arriving. Re-registered on
  // every render, so the guard always answers with this render's `dirty`.
  useEffect(() => {
    const subscription = BackHandler.addEventListener("hardwareBackPress", () => {
      if (dirty && isCurrentDestination) {
        leave();
        return true;
      }
      return false;
    });
    return () => subscription.remove();
  });

  useEffect(() => {
    let cancelled = false;
    setReadFailed(false);
    setLoading(false);
    if (status === "ready") {
      setLoading(true);
      void Promise.all([SatenAnki.collection(), SatenAnki.decks()]).then(
        ([result, decks]) => {
          if (cancelled) return;
          setCollection(result);
          setStudyDecks(decks);
          setLoading(false);
        },
        () => {
          if (cancelled) return;
          setReadFailed(true);
          setLoading(false);
        }
      );
    } else {
      setCollection(null);
      setStudyDecks([]);
    }
    return () => {
      cancelled = true;
    };
  }, [status, refresh]);

  const saved = savedRef.current;
  const draftDirty = draft != null && saved != null && !draftsEqual(draft, saved);
  const studyDecksDirty =
    studyDeckIds != null &&
    savedStudyDeckIdsRef.current != null
      ? !sameDeckIds(studyDeckIds, savedStudyDeckIdsRef.current)
      : studyDeckIds !== savedStudyDeckIdsRef.current;
  const dirty = draftDirty || studyDecksDirty;
  // Shown beside the disabled Save, and only for a draft the reader has actually changed: an
  // untouched configuration is never argued with.
  const error = draftDirty && draft != null ? validationError(draft) : null;

  /** Leaves, asking first only when the draft differs from what is saved. */
  const leave = () => {
    if (dirty) setConfirmDiscard(true);
    else onClose();
  };

  if (draft == null || saved == null) {
    return (
      <View style={{flex: 1, backgroundColor: colors.background, paddingTop: insets.top}}>
        <ScreenHeader title="Anki cards" onBack={onClose} />
        {preferencesLoadFailed ? (
          <View style={{flex: 1, padding: spacing.xl, paddingBottom: spacing.xl + insets.bottom, justifyContent: "center"}}>
            <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>Could not read Anki settings</Text>
            <View style={{alignSelf: "flex-start", marginTop: spacing.m}}>
              <Button
                label="Retry"
                onPress={() => setPreferencesRefresh((value) => value + 1)}
                disabled={preferencesLoading}
              />
            </View>
          </View>
        ) : (
          <AnkiSettingsSkeleton />
        )}
      </View>
    );
  }

  const save = () => {
    setSaving(true);
    setSaveFailed(false);
    setSaveValidationError(null);
    void (async () => {
      try {
        if (draftDirty) {
          const nativeError = await SatenAnki.savePreferences({...draft, validationError: error});
          if (nativeError != null) {
            setSaveValidationError(nativeError);
            return;
          }
          savedRef.current = draft;
          reviewStore.setReviewButtons(draft.reviewButtons);
        }
        if (studyDecksDirty) {
          await SatenAnki.saveStudyDeckIds(studyDeckIds);
          savedStudyDeckIdsRef.current = normalizeDeckIds(studyDeckIds);
          reviewStore.studyDeckSelectionChanged(savedStudyDeckIdsRef.current);
        }
        void SatenPlatform.toast("Anki settings saved");
        onClose();
      } catch {
        setSaveFailed(true);
      } finally {
        setSaving(false);
      }
    })();
  };

  const toggleStudyDeck = (deckId: number, selected: boolean) => {
    setStudyDeckIds((currentIds) => {
      const current = currentIds ?? studyDecks.map((deck) => deck.id);
      const next = selected ? [...current, deckId] : current.filter((id) => id !== deckId);
      return [...new Set(next)].sort((left, right) => left - right);
    });
  };

  const requestPermission = async () => {
    const permission = ANKI_PERMISSION as Permission;
    const granted = await PermissionsAndroid.request(permission);
    const nextStatus = await SatenAnki.status();
    setStatus(nextStatus);
    setRefresh((n) => n + 1);
    if (granted !== PermissionsAndroid.RESULTS.GRANTED) {
      void SatenPlatform.toast("Anki did not allow writing to its database");
    }
  };

  const selectModel = (modelId: number | null) => {
    if (loadingFields) return;
    if (modelId == null) {
      setDraft({...draft, modelId: null, modelFields: [], fieldSources: []});
      return;
    }
    const models = collection?.models ?? {};
    if (models[String(modelId)] == null) return;
    setLoadingFields(true);
    void SatenAnki.modelFields(modelId).then(
      (fields) => {
        // The previous mapping, by field name, is reused when it already named this model's
        // fields; the rest fall back to the field whose name matches a source, else EMPTY.
        const previousByName = new Map<string, string>();
        if (draft.modelId === modelId) {
          draft.modelFields.forEach((name, index) =>
            previousByName.set(name, draft.fieldSources[index] ?? "EMPTY")
          );
        }
        setDraft({
          ...draft,
          modelId,
          modelFields: fields,
          fieldSources: fields.map((name, index) => {
            const previousSource = previousByName.get(name);
            if (previousSource != null) return previousSource;
            const matched = (Object.keys(ANKI_FIELD_LABELS) as AnkiField[]).find(
              (field) =>
                field !== "EMPTY" &&
                (index > 0 || field !== "IMAGE") &&
                field.toLowerCase() === name.toLowerCase()
            );
            return matched ?? "EMPTY";
          }),
        });
        setLoadingFields(false);
      },
      () => {
        void SatenPlatform.toast("Could not read Anki. Open Anki, then try Refresh.");
        setLoadingFields(false);
      }
    );
  };

  // The keyboard is turned into layout here, as it is on the search screen: from targetSdk 35 on,
  // the window is displayed edge-to-edge and is not resized for the IME (measured — the app's root
  // view still spans the full height with the keyboard up), so `adjustResize` alone would leave the
  // deck, tag and template fields under it. `padding` rather than `height`, because the scroller
  // below is `flex: 1`: padding shrinks its box without a second measurement. No
  // `keyboardVerticalOffset`: this view is the scene's top child, so its frame is already the
  // rectangle the calculation expects.
  return (
    <KeyboardAvoidingView behavior="padding" style={{flex: 1, backgroundColor: colors.background}}>
      <View style={{paddingTop: insets.top}}>
        <ScreenHeader
          title="Anki cards"
          onBack={leave}
          trailing={
            <>
              <HelpAction paragraphs={HELP_PARAGRAPHS} />
              <Button
                variant="text"
                label="Save"
                disabled={!dirty || (draftDirty && error != null) || preferencesLoading || loading || loadingFields || saving}
                onPress={save}
              />
            </>
          }
        />
      </View>
      <ScrollView
        showsVerticalScrollIndicator={false}
        showsHorizontalScrollIndicator={false}
        // With the keyboard up, a tap on Save, Refresh or a row is the row's own: the keyboard is
        // dismissed by a tap that hits nothing, not by the first tap on a control.
        keyboardShouldPersistTaps="handled"
        contentContainerStyle={{
          ...CONTENT_COLUMN,
          paddingLeft: insets.left + horizontalInset,
          paddingRight: insets.right + horizontalInset,
          paddingTop: spacing.s,
          paddingBottom: spacing.xl + insets.bottom,
        }}
      >
        <SettingsGroup title="Anki" style={{marginTop: spacing.s}}>
          <View style={{paddingVertical: spacing.m}}>
            {status === "notInstalled" && (
              <Text style={[typeScale.bodyMedium, {color: colors.onSurfaceVariant}]}>
                Install Anki to add cards.
              </Text>
            )}
            {status === "needsPermission" && (
              <>
                <Text style={[typeScale.bodyMedium, {color: colors.onSurfaceVariant}]}>
                  Allow access to choose decks and note types and add cards directly.
                </Text>
                <Button
                  fullWidth
                  label="Allow access"
                  style={{marginTop: spacing.m}}
                  onPress={() => void requestPermission()}
                />
              </>
            )}
            {status === "ready" && (
              <View style={{alignSelf: "flex-start"}}>
                <Button
                  variant="text"
                  label="Refresh from Anki"
                  disabled={loading || loadingFields || saving || dirty || preferencesLoading}
                  onPress={() => {
                    setRefresh((n) => n + 1);
                    setPreferencesRefresh((value) => value + 1);
                  }}
                />
              </View>
            )}
            {(loading || loadingFields) && (
              <LoadingLine text="Reading Anki" size="medium" style={{marginTop: spacing.s}} />
            )}
            {readFailed && (
              <Text style={[typeScale.bodyMedium, {color: colors.error, marginTop: spacing.s}]}>
                Could not read Anki. Open Anki, then try Refresh.
              </Text>
            )}
          </View>
        </SettingsGroup>

        <SettingsGroup title="Study decks" style={{marginTop: spacing.l}}>
          <View style={{paddingVertical: spacing.m}}>
            {status !== "ready" ? (
              <Text style={[typeScale.bodyMedium, {color: colors.onSurfaceVariant}]}>
                Allow Anki access to choose study decks.
              </Text>
            ) : loading ? (
              <LoadingLine text="Reading Anki decks" size="medium" />
            ) : studyDecks.length === 0 ? (
              <Text style={[typeScale.bodyMedium, {color: colors.onSurfaceVariant}]}>
                No decks are available.
              </Text>
            ) : (
              <>
                {studyDecks.map((deck, index) => (
                  <SettingsTile
                    key={deck.id}
                    style={index === studyDecks.length - 1 ? {borderBottomWidth: 0} : undefined}
                  >
                    <SwitchRow
                      icon="library_books"
                      title={deck.name}
                      value={studyDeckIds == null || studyDeckIds.includes(deck.id)}
                      onValueChange={(selected) => toggleStudyDeck(deck.id, selected)}
                      disabled={saving}
                    />
                  </SettingsTile>
                ))}
                <View style={{alignSelf: "flex-start", marginTop: spacing.s}}>
                  <Button
                    variant="text"
                    label="Include all decks"
                    disabled={saving}
                    onPress={() => setStudyDeckIds(null)}
                  />
                </View>
              </>
            )}
            {status === "ready" && studyDecks.length > 0 && (
              <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant, marginTop: spacing.xs}]}>
                For review; export deck is separate. Parent decks include subdecks.
              </Text>
            )}
          </View>
        </SettingsGroup>

        <View accessibilityRole="radiogroup" accessibilityLabel="Review buttons">
          <SettingsGroup title="Review buttons" style={{marginTop: spacing.l}}>
            {REVIEW_BUTTONS_OPTIONS.map((option) => (
              <RadioOptionRow
                key={option.value}
                title={option.title}
                summary={option.summary}
                selected={draft.reviewButtons === option.value}
                disabled={saving}
                onPress={() => setDraft({...draft, reviewButtons: option.value})}
              />
            ))}
          </SettingsGroup>
        </View>

        <SettingsGroup title="Export" style={{marginTop: spacing.l}}>
          <View style={{paddingVertical: spacing.m}}>
            <FieldLabel label="Deck" />
            <TextField
              value={draft.deckName}
              onChangeText={(deckName) => setDraft({...draft, deckName})}
            />
            {(collection?.decks.length ?? 0) > 0 && (
              <View style={{marginTop: spacing.m}}>
                <ChoiceRow
                  label="Choose existing deck"
                  value={draft.deckName}
                  options={(collection?.decks ?? []).map((name) => ({id: name, name}))}
                  onSelect={(name) => setDraft({...draft, deckName: String(name)})}
                />
              </View>
            )}
          </View>
          <View style={{paddingVertical: spacing.m}}>
            <FieldLabel label="Tags" />
            <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant, marginBottom: spacing.xs}]}>Separate with spaces.</Text>
            <TextField
              value={draft.tags}
              onChangeText={(tags) => setDraft({...draft, tags})}
            />
          </View>
        </SettingsGroup>

        <View accessibilityRole="radiogroup" accessibilityLabel="Default card style">
          <SettingsGroup title="Default card style" style={{marginTop: spacing.l}}>
            {CARD_STYLE_OPTIONS.map((option) => (
              <RadioOptionRow
                key={option.value}
                title={option.title}
                summary={option.summary}
                selected={draft.cardStyle === option.value}
                disabled={saving}
                onPress={() => setDraft({...draft, cardStyle: option.value})}
              />
            ))}
          </SettingsGroup>
        </View>

        <View accessibilityRole="radiogroup" accessibilityLabel="Default card image">
          <SettingsGroup title="Default card image" style={{marginTop: spacing.l}}>
            {IMAGE_MODE_OPTIONS.map((option) => (
              <RadioOptionRow
                key={option.value}
                title={option.title}
                summary={option.summary}
                selected={draft.imageMode === option.value}
                disabled={saving}
                onPress={() => setDraft({...draft, imageMode: option.value})}
              />
            ))}
          </SettingsGroup>
        </View>

        <SettingsGroup title="Card layout" style={{marginTop: spacing.l}}>
          <View style={{paddingVertical: spacing.m}}>
            <PressableScale
              accessibilityRole="button"
              accessibilityState={{expanded: showAdvanced}}
              onPress={() => setShowAdvanced(!showAdvanced)}
              style={{flexDirection: "row", alignItems: "center", minHeight: 48, paddingVertical: spacing.xs}}
            >
              <Text style={[typeScale.labelLarge, {color: colors.onSurface, flex: 1}]}>
                Edit front, back, and styling
              </Text>
              <DisclosureChevron expanded={showAdvanced} color={colors.onSurfaceVariant} />
            </PressableScale>
            <Collapsible expanded={showAdvanced}>
              <View style={{marginTop: spacing.m}}>
                <ChoiceRow
                  label="Note type"
                  value={
                    draft.modelId == null
                      ? "Saten cards (customizable)"
                      : collection?.models[String(draft.modelId)] ??
                        "Saved note type (unavailable)"
                  }
                  options={[
                    {id: null, name: "Saten cards (customizable)"},
                    ...Object.entries(collection?.models ?? {}).map(([id, name]) => ({
                      id: Number(id),
                      name,
                    })),
                  ]}
                  enabled={!loadingFields}
                  onSelect={(modelId) => selectModel(modelId)}
                />
                {draft.modelId != null
                  ? draft.modelFields.map((name, index) => (
                      <View key={`${name}:${index}`} style={{marginTop: spacing.m}}>
                        <ChoiceRow
                          label={name}
                          value={
                            ANKI_FIELD_LABELS[
                              (draft.fieldSources[index] ?? "EMPTY") as AnkiField
                            ]
                          }
                          options={(Object.keys(ANKI_FIELD_LABELS) as AnkiField[])
                            .filter((field) => index > 0 || field !== "IMAGE")
                            .map((field) => ({
                              id: field,
                              name: ANKI_FIELD_LABELS[field],
                            }))}
                          enabled={!loadingFields}
                          onSelect={(selected) => {
                            const mapping = draft.modelFields.map((_, position) =>
                              position === index
                                ? String(selected)
                                : draft.fieldSources[position] ?? "EMPTY"
                            );
                            setDraft({...draft, fieldSources: mapping});
                          }}
                        />
                      </View>
                    ))
                  : (
                    <>
                      <TemplateEditor
                        label="Front (HTML)"
                        value={draft.front}
                        onChange={(front) => setDraft({...draft, front})}
                      />
                      <TemplateEditor
                        label="Back (HTML)"
                        value={draft.back}
                        onChange={(back) => setDraft({...draft, back})}
                      />
                      <TemplateEditor
                        label="Styling (CSS)"
                        value={draft.css}
                        onChange={(css) => setDraft({...draft, css})}
                      />
                      <Button
                        variant="text"
                        label="Restore default layout"
                        style={{alignSelf: "flex-start"}}
                        onPress={() =>
                          setDraft({
                            ...draft,
                            front: DEFAULT_FRONT,
                            back: DEFAULT_BACK,
                            css: DEFAULT_CSS,
                          })
                        }
                      />
                    </>
                  )}
              </View>
            </Collapsible>
          </View>
        </SettingsGroup>

        {error != null && (
          <Text style={[typeScale.bodyMedium, {color: colors.error, marginTop: spacing.l}]}>
            {VALIDATION_MESSAGES[error]}
          </Text>
        )}
        {saveValidationError != null && (
          <Text style={[typeScale.bodyMedium, {color: colors.error, marginTop: spacing.l}]}>
            {VALIDATION_MESSAGES[saveValidationError]}
          </Text>
        )}
        {saveFailed && (
          <Text style={[typeScale.bodyMedium, {color: colors.error, marginTop: spacing.l}]}>
            Could not save Anki settings. Your changes are still here; try Save again.
          </Text>
        )}
      </ScrollView>

      {confirmDiscard && (
        <DiscardDialog
          onDiscard={() => {
            setConfirmDiscard(false);
            onClose();
          }}
          onStay={() => setConfirmDiscard(false)}
        />
      )}
    </KeyboardAvoidingView>
  );
}

/** One field or section of the form: what fills it, and the way to change it. */
function ChoiceRow<T extends string | number | null>({
  label,
  value,
  options,
  enabled = true,
  onSelect,
}: {
  label: string;
  value: string;
  options: {id: T; name: string}[];
  enabled?: boolean;
  onSelect: (id: T) => void;
}) {
  const {colors} = useTheme();
  const [open, setOpen] = useState(false);
  return (
    <View>
      <FieldLabel label={label} />
      <PressableScale
        accessibilityRole="button"
        accessibilityLabel={`${label}: ${value}`}
        accessibilityState={{expanded: open}}
        onPress={() => setOpen(true)}
        disabled={!enabled}
        style={{
          borderWidth: 1,
          borderColor: colors.outlineVariant,
          borderRadius: 14,
          minHeight: 48,
          paddingVertical: spacing.s,
          paddingHorizontal: spacing.l,
          flexDirection: "row",
          alignItems: "center",
          justifyContent: "space-between",
        }}
      >
        <Text style={[typeScale.bodyLarge, {color: colors.onSurface, flex: 1, flexShrink: 1}]}>
          {value}
        </Text>
        <Icon name="arrow_drop_down" color={colors.onSurfaceVariant} />
      </PressableScale>
      {open && (
        <ChoiceDialog
          options={options}
          onSelect={(id) => {
            setOpen(false);
            onSelect(id);
          }}
          onDismiss={() => setOpen(false)}
        />
      )}
    </View>
  );
}

/** The picker's own dialog: one row per option, on the surface the other dialogs use. */
function ChoiceDialog<T extends string | number | null>({
  options,
  onSelect,
  onDismiss,
}: {
  options: {id: T; name: string}[];
  onSelect: (id: T) => void;
  onDismiss: () => void;
}) {
  const {colors} = useTheme();
  return (
    <Modal transparent animationType="fade" onRequestClose={onDismiss}>
      <Pressable
        style={{
          flex: 1,
          backgroundColor: "rgba(0,0,0,0.5)",
          alignItems: "center",
          justifyContent: "center",
          padding: spacing.xl,
        }}
        onPress={onDismiss}
      >
        <Pressable
          style={{
            backgroundColor: colors.surface,
            borderRadius: 20,
            paddingVertical: spacing.s,
            width: "100%",
            maxWidth: 360,
            maxHeight: 480,
          }}
          onPress={(event: GestureResponderEvent) => event.stopPropagation()}
        >
          <ScrollView showsVerticalScrollIndicator={false} showsHorizontalScrollIndicator={false}>
            {options.map((option, index) => (
              <PressableScale
                key={`${option.name}:${index}`}
                accessibilityRole="button"
                onPress={() => onSelect(option.id)}
                style={{
                  minHeight: 48,
                  paddingHorizontal: spacing.xl,
                  paddingVertical: spacing.s,
                  flexDirection: "row",
                  alignItems: "center",
                  borderBottomWidth: index < options.length - 1 ? 1 : 0,
                  borderBottomColor: colors.outlineVariant,
                }}
              >
                <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>{option.name}</Text>
              </PressableScale>
            ))}
          </ScrollView>
        </Pressable>
      </Pressable>
    </Modal>
  );
}

function normalizeDeckIds(ids: number[] | null): number[] | null {
  return ids == null ? null : [...new Set(ids.filter((id) => Number.isFinite(id) && id > 0))]
    .sort((left, right) => left - right);
}

function sameDeckIds(left: number[], right: number[]): boolean {
  return left.length === right.length && left.every((id, index) => id === right[index]);
}

/** One monospace template editor, three lines tall and eight at most. */
function TemplateEditor({
  label,
  value,
  onChange,
}: {
  label: string;
  value: string;
  onChange: (next: string) => void;
}) {
  return (
    <View style={{marginBottom: spacing.m}}>
      <FieldLabel label={label} />
      {/* The box stays 60–120 dp: the text area is what gets bounded (36 + the box's 24 dp padding =
          60, 96 + 24 = 120), so a long template scrolls inside its own box instead of growing past
          the fields below it. */}
      <TextField
        value={value}
        onChangeText={onChange}
        multiline
        style={{
          minHeight: 36,
          maxHeight: 96,
          textAlignVertical: "top",
        }}
      />
    </View>
  );
}

/** The draft is lost on leaving, so an edited one asks first. */
function DiscardDialog({
  onDiscard,
  onStay,
}: {
  onDiscard: () => void;
  onStay: () => void;
}) {
  const {colors} = useTheme();
  return (
    <DialogShell
      title="Discard changes?"
      onDismiss={onStay}
      actions={
        <>
          <Button variant="text" label="Discard" onPress={onDiscard} />
          <Button variant="text" label="Keep editing" onPress={onStay} />
        </>
      }
    >
      <Text style={[typeScale.bodyMedium, {color: colors.onSurfaceVariant}]}>
        Your deck visibility, export destination, tags, card style, image, field mapping and template edits are not saved yet.
      </Text>
    </DialogShell>
  );
}

function RadioOptionRow({
  title,
  summary,
  selected,
  disabled,
  onPress,
}: {
  title: string;
  summary: string;
  selected: boolean;
  disabled: boolean;
  onPress: () => void;
}) {
  const {colors} = useTheme();
  return (
    <PressableScale
      accessibilityRole="radio"
      accessibilityLabel={`${title}. ${summary}`}
      accessibilityState={{checked: selected, disabled}}
      disabled={disabled}
      onPress={onPress}
      style={{
        minHeight: 60,
        paddingVertical: spacing.m,
        flexDirection: "row",
        alignItems: "center",
        gap: spacing.m,
      }}
    >
      <View style={{flex: 1, minWidth: 0}}>
        <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>{title}</Text>
        <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant, marginTop: spacing.xs}]}>
          {summary}
        </Text>
      </View>
      <View
        style={{
          width: 22,
          height: 22,
          borderRadius: 11,
          borderWidth: 2,
          borderColor: disabled ? colors.disabled : selected ? colors.accent : colors.iconSecondary,
          alignItems: "center",
          justifyContent: "center",
        }}
      >
        {selected && (
          <View
            style={{
              width: 10,
              height: 10,
              borderRadius: 5,
              backgroundColor: colors.accent,
            }}
          />
        )}
      </View>
    </PressableScale>
  );
}
