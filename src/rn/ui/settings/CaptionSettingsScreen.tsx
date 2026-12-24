import React, {useCallback, useEffect, useRef, useState} from "react";
import {AppState, StyleSheet, Text, View} from "react-native";
import {useNavigation} from "@react-navigation/native";
import type {NativeStackNavigationProp} from "@react-navigation/native-stack";
import * as GatenCaptions from "../../native/GatenCaptions";
import type {CaptionSettingsPayload, SpeechMode} from "../../native/GatenCaptions";
import * as GatenPlatform from "../../native/GatenPlatform";
import {
  GEMINI_SPEECH_NAME,
  GEMINI_SPEECH_SHORT,
  SPEECH_HELP_PARAGRAPHS,
  STANDARD_SPEECH_NAME,
  STANDARD_SPEECH_SHORT,
  sessionStateLabel,
  speechModeName,
} from "../captions-copy";
import {Button, Icon, StatusDot} from "../components";
import {RowOptionsMenu} from "../ModelOptionsMenu";
import {GeminiApiKeyDialog} from "../GeminiApiKeyDialog";
import type {IconName} from "../icons";
import {InkIcon} from "../InkIcon";
import {openSettingsPage, type SettingsStackParamList} from "../navigation";
import {PressableScale} from "../PressableScale";
import {useTheme} from "../theme";
import {spacing, typeScale} from "../tokens";
import {captionPresetName} from "./CaptionStyleScreen";
import {HeroToggleButton, type HeroStatusTone} from "./HeroToggleButton";
import {
  RowIcon,
  SettingsGroup,
  SettingsPageScaffold,
  SettingsRow,
  useLookupModeRequest,
} from "./settings-components";

function RecommendedBadge({label}: {label: string}) {
  const {colors} = useTheme();
  return (
    <View
      style={{
        backgroundColor: colors.accentSubtle,
        borderRadius: 6,
        paddingHorizontal: spacing.s,
        paddingVertical: 1,
      }}
    >
      <Text style={[typeScale.labelSmall, {color: colors.onPrimaryContainer}]}>{label}</Text>
    </View>
  );
}

function SpeechModeRow({
  icon,
  title,
  summary,
  summaryLive = false,
  badge,
  selected,
  disabled,
  trailing,
  onPress,
}: {
  icon: IconName;
  title: string;
  summary: string;
  summaryLive?: boolean;
  badge?: string;
  selected: boolean;
  disabled?: boolean;
  trailing?: React.ReactNode;
  onPress: () => void;
}) {
  const {colors} = useTheme();
  return (
    <View style={{flexDirection: "row", alignItems: "center"}}>
      <PressableScale
        accessibilityRole="radio"
        accessibilityState={{selected, disabled}}
        accessibilityLabel={badge != null ? `${title}, ${badge}` : title}
        accessibilityHint={summary}
        disabled={disabled}
        onPress={onPress}
        style={{
          flex: 1,
          flexDirection: "row",
          alignItems: "center",
          gap: spacing.m,
          minHeight: 60,
          paddingVertical: spacing.m,
          opacity: disabled ? 0.5 : 1,
        }}
      >
        <RowIcon name={icon} />
        <View style={{flex: 1, minWidth: 0}}>
          <View style={{flexDirection: "row", alignItems: "center", gap: spacing.s}}>
            <Text style={[typeScale.titleMedium, {color: colors.onSurface}]}>{title}</Text>
            {badge != null && <RecommendedBadge label={badge} />}
          </View>
          <Text
            accessibilityLiveRegion={summaryLive ? "polite" : undefined}
            style={[typeScale.bodySmall, {color: colors.onSurfaceVariant, marginTop: spacing.xs}]}
          >
            {summary}
          </Text>
        </View>
        {selected && <Icon name="check" size={20} color={colors.accent} />}
      </PressableScale>
      {trailing}
    </View>
  );
}

function TileRow({added, onAdd}: {added: boolean; onAdd: () => void}) {
  const {colors} = useTheme();
  return (
    <View style={{minHeight: 60, flexDirection: "row", alignItems: "center", gap: spacing.m}}>
      <RowIcon name="widgets" />
      <Text style={[typeScale.titleMedium, {color: colors.onSurface, flex: 1}]}>Quick Settings tile</Text>
      {added ? (
        <Text style={[typeScale.labelMedium, {color: colors.onSurfaceVariant}]}>Added</Text>
      ) : (
        <Button variant="text" label="Add tile" onPress={onAdd} style={{marginEnd: -spacing.m}} />
      )}
    </View>
  );
}

function AccessibilityNotice({onTurnOn}: {onTurnOn: () => void}) {
  const {colors} = useTheme();
  return (
    <View
      style={{
        minHeight: 56,
        flexDirection: "row",
        alignItems: "center",
        gap: spacing.m,
        borderTopWidth: StyleSheet.hairlineWidth,
        borderBottomWidth: StyleSheet.hairlineWidth,
        borderColor: colors.outlineVariant,
      }}
    >
      <InkIcon name="shield" size={22} color={colors.iconSecondary} />
      <Text style={[typeScale.bodyMedium, {color: colors.onSurface, flex: 1}]}>
        Allow accessibility to show captions
      </Text>
      <Button variant="text" label="Turn on" onPress={onTurnOn} style={{marginEnd: -spacing.m}} />
    </View>
  );
}

export function CaptionSettingsScreen({onClose}: {onClose: () => void}) {
  const {colors} = useTheme();
  const navigation = useNavigation<NativeStackNavigationProp<SettingsStackParamList>>();
  const {request: requestLookupMode, dialog: lookupDialog} = useLookupModeRequest();
  const [settings, setSettings] = useState<CaptionSettingsPayload>(
    GatenCaptions.DEFAULT_CAPTION_SETTINGS,
  );
  const [addingGeminiKey, setAddingGeminiKey] = useState(false);
  const [savingGeminiKey, setSavingGeminiKey] = useState(false);
  const [removingGeminiKey, setRemovingGeminiKey] = useState(false);
  const [geminiKeyError, setGeminiKeyError] = useState<string | null>(null);
  const [savingEngine, setSavingEngine] = useState(false);
  const [togglingSession, setTogglingSession] = useState(false);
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
          void GatenPlatform.toast("Could not read live caption settings.");
        }
      });
  }, []);

  useEffect(() => {
    refresh();
    const appSub = AppState.addEventListener("change", (state) => {
      if (state === "active") refresh();
    });
    const focusSub = navigation.addListener("focus", refresh);
    const unsubState = GatenCaptions.onCaptionStateChanged((event) => {
      if (!mounted.current) return;
      setSettings((prev) => ({
        ...prev,
        sessionState:
          event.sessionState === "idle" ||
          event.sessionState === "starting" ||
          event.sessionState === "listening" ||
          event.sessionState === "paused" ||
          event.sessionState === "error"
            ? event.sessionState
            : prev.sessionState,
        activeEngine: event.activeEngine === "gemini" ? "gemini" : "standard",
        silenceDetected: event.silenceDetected,
        errorMessage: event.errorMessage,
        speechPackMissing: event.speechPackMissing === true,
      }));
    });
    return () => {
      readSeq.current += 1;
      appSub.remove();
      focusSub();
      unsubState();
    };
  }, [navigation, refresh]);

  const selectSpeechMode = (mode: SpeechMode) => {
    if (savingEngine || settings.speechMode === mode) return;
    readSeq.current += 1;
    setSavingEngine(true);
    setSettings((prev) => ({...prev, speechMode: mode}));
    void GatenCaptions.setSpeechMode(mode)
      .then((next) => {
        if (mounted.current) setSettings(next);
      })
      .catch(() => {
        void GatenPlatform.toast("Could not change speech engine.");
        refresh();
      })
      .finally(() => {
        if (mounted.current) setSavingEngine(false);
      });
  };

  const handleSaveGeminiKey = (apiKey: string) => {
    if (!mounted.current || savingGeminiKey) return;
    readSeq.current += 1;
    setSavingGeminiKey(true);
    setGeminiKeyError(null);
    void GatenCaptions.setGeminiApiKey(apiKey)
      .then((next) => {
        if (mounted.current) {
          setSettings(next);
          setAddingGeminiKey(false);
          setGeminiKeyError(null);
        }
      })
      .catch((error: unknown) => {
        if (mounted.current) {
          const message =
            error instanceof Error && error.message
              ? error.message
              : "Could not save the Gemini API key.";
          setGeminiKeyError(message);
        }
      })
      .finally(() => {
        if (mounted.current) setSavingGeminiKey(false);
      });
  };

  const handleRemoveGeminiKey = () => {
    if (!mounted.current || removingGeminiKey || savingEngine) return;
    readSeq.current += 1;
    setRemovingGeminiKey(true);
    void GatenCaptions.clearGeminiApiKey()
      .then((next) => {
        if (mounted.current) setSettings(next);
      })
      .catch((error: unknown) => {
        const message =
          error instanceof Error && error.message
            ? error.message
            : "Could not remove the Gemini API key.";
        void GatenPlatform.toast(message);
        refresh();
      })
      .finally(() => {
        if (mounted.current) setRemovingGeminiKey(false);
      });
  };

  const isSessionActive =
    settings.sessionState === "listening" ||
    settings.sessionState === "starting" ||
    settings.sessionState === "paused";

  const handleToggleSession = () => {
    if (togglingSession) return;
    if (!isSessionActive && !settings.accessibilityEnabled) {
      requestLookupMode();
      return;
    }
    setTogglingSession(true);
    const action = isSessionActive ? GatenCaptions.stopCaptions() : GatenCaptions.startCaptions();
    void action
      .then(() => refresh())
      .catch((error: unknown) => {
        const message =
          error instanceof Error && error.message ? error.message : "Could not toggle live captions.";
        void GatenPlatform.toast(message);
      })
      .finally(() => {
        if (mounted.current) setTogglingSession(false);
      });
  };

  const handleRequestTile = () => {
    void GatenCaptions.requestAddCaptionTile()
      .then((result) => {
        if (result === "added" || result === "already_added") {
          if (mounted.current) setSettings((prev) => ({...prev, tileAdded: true}));
        } else if (result === "declined") {
          void GatenPlatform.toast("Quick Settings tile was not added.");
        } else {
          void GatenPlatform.toast("Add the Live captions tile from your Quick Settings editor.");
        }
      })
      .catch(() => {
        void GatenPlatform.toast("Could not request Quick Settings tile.");
      });
  };

  const handleDownloadJapaneseSpeech = () => {
    void GatenCaptions.requestJapaneseSpeechDownload().catch(() => {
      void GatenPlatform.toast("Could not open speech settings.");
    });
  };

  const openGeminiKeyDialog = () => {
    setGeminiKeyError(null);
    setAddingGeminiKey(true);
  };

  const hasError = settings.sessionState === "error";
  const errorLine =
    settings.errorMessage != null && settings.errorMessage !== ""
      ? settings.errorMessage
      : sessionStateLabel("error");
  const engineName = speechModeName(settings.activeEngine);
  // The line under the circle. An error has its own row below instead, so its Download action can
  // sit at the row's end like every other row action.
  const heroStatus = hasError
    ? null
    : settings.sessionState === "listening"
      ? settings.silenceDetected
        ? "Listening · Waiting for audio"
        : `Listening · ${engineName}`
      : isSessionActive
        ? `${sessionStateLabel(settings.sessionState)} · ${engineName}`
        : `Off · ${engineName}`;
  const heroTone: HeroStatusTone =
    settings.sessionState === "listening" && !settings.silenceDetected ? "connected" : "neutral";
  const geminiDisabled = savingEngine || removingGeminiKey;

  return (
    <>
      <SettingsPageScaffold title="Live captions" onClose={onClose} help={SPEECH_HELP_PARAGRAPHS}>
        <View style={{marginTop: spacing.m, gap: spacing.m}}>
          <HeroToggleButton
            on={isSessionActive}
            label={isSessionActive ? "Stop" : "Start"}
            accessibilityLabel={isSessionActive ? "Stop live captions" : "Start live captions"}
            busy={togglingSession}
            status={heroStatus}
            statusTone={heroTone}
            onPress={handleToggleSession}
          />

          {!settings.accessibilityEnabled && <AccessibilityNotice onTurnOn={requestLookupMode} />}

          {hasError && (
            <View
              accessibilityLiveRegion="polite"
              style={{flexDirection: "row", alignItems: "center", gap: spacing.s, minHeight: 48}}
            >
              <StatusDot tone="warning" />
              <Text style={[typeScale.description, {color: colors.error, flex: 1}]}>{errorLine}</Text>
              {settings.speechPackMissing && (
                <Button
                  variant="text"
                  label="Download"
                  onPress={handleDownloadJapaneseSpeech}
                  style={{marginEnd: -spacing.m}}
                />
              )}
            </View>
          )}
        </View>

        <SettingsGroup title="Speech recognition" style={{marginTop: spacing.xl}}>
          <SpeechModeRow
            icon="mic"
            title={STANDARD_SPEECH_NAME}
            summary={STANDARD_SPEECH_SHORT}
            selected={settings.speechMode === "standard"}
            disabled={savingEngine || removingGeminiKey}
            onPress={() => selectSpeechMode("standard")}
          />
          <SpeechModeRow
            icon="cloud"
            title={GEMINI_SPEECH_NAME}
            summary={GEMINI_SPEECH_SHORT}
            selected={settings.speechMode === "gemini"}
            disabled={geminiDisabled}
            onPress={() => {
              if (settings.hasGeminiKey) {
                selectSpeechMode("gemini");
              } else {
                openGeminiKeyDialog();
              }
            }}
            trailing={
              settings.hasGeminiKey ? (
                <RowOptionsMenu
                  accessibilityLabel="Gemini API key options"
                  busy={removingGeminiKey}
                  busyLabel="Removing key"
                  disabled={savingEngine}
                  items={[
                    {
                      icon: "key",
                      label: "Change key",
                      onPress: openGeminiKeyDialog,
                    },
                    {
                      icon: "delete",
                      label: "Remove key",
                      destructive: true,
                      onPress: handleRemoveGeminiKey,
                    },
                  ]}
                />
              ) : (
                <Button
                  variant="text"
                  label="Add key"
                  disabled={geminiDisabled}
                  onPress={openGeminiKeyDialog}
                  style={{marginEnd: -spacing.m}}
                />
              )
            }
          />
        </SettingsGroup>

        <SettingsGroup title="Appearance & shortcuts" style={{marginTop: spacing.xl}}>
          <SettingsRow
            icon="palette"
            title="Style"
            value={captionPresetName(settings.style)}
            onPress={() => openSettingsPage(navigation, "caption-style")}
          />
          <TileRow added={settings.tileAdded} onAdd={handleRequestTile} />
        </SettingsGroup>

        <View style={{height: spacing.xl}} />
      </SettingsPageScaffold>

      {lookupDialog}

      {addingGeminiKey && (
        <GeminiApiKeyDialog
          saving={savingGeminiKey}
          error={geminiKeyError}
          onClearError={() => setGeminiKeyError(null)}
          onCancel={() => {
            setAddingGeminiKey(false);
            setGeminiKeyError(null);
          }}
          onSave={handleSaveGeminiKey}
        />
      )}
    </>
  );
}
