import React, {useState} from "react";
import {Linking, Text, View, useWindowDimensions} from "react-native";
import * as GatenPlatform from "../native/GatenPlatform";
import {GEMINI_API_KEY_PRIVACY_NOTE, GEMINI_API_KEY_URL} from "./captions-copy";
import {Button} from "./components";
import {DialogShell} from "./DialogShell";
import {BusySpinner} from "./review/review-ui";
import {TextField} from "./settings/settings-components";
import {useTheme} from "./theme";
import {spacing, typeScale} from "./tokens";

export function GeminiApiKeyDialog({
  saving,
  error,
  onClearError,
  onCancel,
  onSave,
}: {
  saving: boolean;
  error: string | null;
  onClearError?: () => void;
  onCancel: () => void;
  onSave: (apiKey: string) => void;
}) {
  const {colors} = useTheme();
  const {fontScale} = useWindowDimensions();
  const [apiKey, setApiKey] = useState("");
  const stackedActions = fontScale >= 1.6;
  const trimmed = apiKey.trim();

  const handleOpenKeyPage = () => {
    void Linking.openURL(GEMINI_API_KEY_URL).catch(() => {
      void GatenPlatform.toast("Could not open Google AI Studio.");
    });
  };

  return (
    <DialogShell
      title="Gemini API key"
      onDismiss={() => {
        if (!saving) onCancel();
      }}
      scrollBody
      fitToViewport
      actions={
        <View
          style={{
            width: "100%",
            flexDirection: stackedActions ? "column" : "row",
            justifyContent: "flex-end",
            alignItems: stackedActions ? "stretch" : "center",
            gap: spacing.s,
          }}
        >
          <Button
            variant="text"
            label="Cancel"
            disabled={saving}
            onPress={onCancel}
            fullWidth={stackedActions}
          />
          <Button
            label={saving ? "Saving" : "Save"}
            leading={saving ? (ink) => <BusySpinner size={16} color={ink} /> : undefined}
            disabled={saving || trimmed.length === 0}
            onPress={() => onSave(trimmed)}
            fullWidth={stackedActions}
          />
        </View>
      }
    >
      <View style={{gap: spacing.s}}>
        <TextField
          value={apiKey}
          onChangeText={(next) => {
            setApiKey(next);
            if (error != null) onClearError?.();
          }}
          placeholder="Paste your API key"
          secureTextEntry
          autoCapitalize="none"
          autoCorrect={false}
          autoComplete="off"
          importantForAutofill="no"
          editable={!saving}
          accessibilityLabel="Gemini API key"
        />
        <View style={{alignSelf: "flex-start", marginStart: -spacing.m}}>
          <Button
            variant="text"
            label="Get a key"
            disabled={saving}
            onPress={handleOpenKeyPage}
          />
        </View>
        <Text style={[typeScale.bodySmall, {color: colors.onSurfaceVariant}]}>
          {GEMINI_API_KEY_PRIVACY_NOTE}
        </Text>
        {error != null && (
          <Text
            accessibilityLiveRegion="polite"
            style={[typeScale.bodySmall, {color: colors.error}]}
          >
            {error}
          </Text>
        )}
      </View>
    </DialogShell>
  );
}
