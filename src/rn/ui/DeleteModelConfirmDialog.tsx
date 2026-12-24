import React from "react";
import {Text, View, useWindowDimensions} from "react-native";
import {Button} from "./components";
import {DialogShell} from "./DialogShell";
import {deleteModelConfirmCopy, type DeletableModelKind} from "./delete-model-confirm";
import {useTheme} from "./theme";
import {spacing, typeScale} from "./tokens";

export function DeleteModelConfirmDialog({
  kind,
  bytes,
  onCancel,
  onConfirm,
}: {
  kind: DeletableModelKind;
  bytes: number;
  onCancel: () => void;
  onConfirm: () => void;
}) {
  const {colors} = useTheme();
  const {fontScale} = useWindowDimensions();
  const copy = deleteModelConfirmCopy(kind, bytes);
  const stackedActions = fontScale >= 1.6;
  return (
    <DialogShell
      title={copy.title}
      onDismiss={onCancel}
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
            label={copy.cancelLabel}
            accessibilityHint="Closes the dialog without deleting the model."
            onPress={onCancel}
            fullWidth={stackedActions}
          />
          <Button
            variant="destructive"
            label={copy.confirmLabel}
            accessibilityHint="Deletes the downloaded model from this device."
            onPress={onConfirm}
            fullWidth={stackedActions}
          />
        </View>
      }
    >
      <Text style={[typeScale.bodyMedium, {color: colors.onSurface}]}>{copy.body}</Text>
    </DialogShell>
  );
}
