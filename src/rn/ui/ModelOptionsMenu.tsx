import React from "react";
import {StyleSheet, View} from "react-native";
import {deleteModelDownloadLabel} from "./delete-model-confirm";
import {OverflowMenu, type OverflowMenuItem} from "./OverflowMenu";
import {BusySpinner} from "./review/review-ui";
import {useTheme} from "./theme";
import {spacing} from "./tokens";

/**
 * A settings row's trailing ⋮: the anchored overflow menu in a 48dp slot at the row's end, or a
 * spinner in that same slot while the row's destructive action runs. Every row-level options menu
 * (a downloaded model, a saved API key) is this one control.
 */
export function RowOptionsMenu({
  items,
  accessibilityLabel,
  busy,
  busyLabel,
  disabled = false,
}: {
  items: OverflowMenuItem[];
  accessibilityLabel: string;
  /** True while the action the menu started is running: the slot shows a spinner instead. */
  busy: boolean;
  /** What TalkBack reads for the spinner, e.g. "Deleting". */
  busyLabel: string;
  disabled?: boolean;
}) {
  const {colors} = useTheme();
  if (busy) {
    return (
      <View
        accessible
        accessibilityRole="progressbar"
        accessibilityLabel={busyLabel}
        accessibilityState={{busy: true}}
        style={styles.slot}
      >
        <BusySpinner size={20} color={colors.error} />
      </View>
    );
  }
  return (
    <OverflowMenu
      anchored
      accessibilityLabel={accessibilityLabel}
      disabled={disabled}
      color={colors.iconSecondary}
      style={styles.slot}
      items={items}
    />
  );
}

export function ModelOptionsMenu({
  bytes,
  deleting,
  disabled = false,
  onDelete,
}: {
  bytes: number;
  deleting: boolean;
  disabled?: boolean;
  onDelete: () => void;
}) {
  return (
    <RowOptionsMenu
      accessibilityLabel="Enhanced model options"
      busy={deleting}
      busyLabel="Deleting"
      disabled={disabled}
      items={[
        {
          icon: "delete",
          label: deleteModelDownloadLabel(bytes),
          destructive: true,
          disabled,
          onPress: onDelete,
        },
      ]}
    />
  );
}

const styles = StyleSheet.create({
  slot: {
    width: 48,
    height: 48,
    marginEnd: -spacing.m,
    alignItems: "center",
    justifyContent: "center",
  },
});
