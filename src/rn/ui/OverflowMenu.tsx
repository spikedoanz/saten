/**
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

/**
 * The header's three dots and the menu they open: a card of actions in the top trailing corner, over
 * the button that raised it. A tap outside it, or Back, closes it.
 */
import React, {useRef, useState} from "react";
import {
  Modal,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  View,
  useWindowDimensions,
  type StyleProp,
  type ViewStyle,
} from "react-native";
import {useSafeAreaInsets} from "react-native-safe-area-context";
import {Icon, IconButton} from "./components";
import {PressableScale} from "./PressableScale";
import type {IconName} from "./icons";
import {useTheme} from "./theme";
import {shape, spacing, typeScale} from "./tokens";

export interface OverflowMenuItem {
  icon: IconName;
  label: string;
  /** A second line, for an action its label does not fully explain. */
  detail?: string;
  /** Drawn in the error ink, for a press that deletes something. */
  destructive?: boolean;
  disabled?: boolean;
  onPress: () => void;
}

interface AnchorRect {
  x: number;
  y: number;
  width: number;
  height: number;
}

export function OverflowMenu({
  items,
  accessibilityLabel,
  anchored = false,
  disabled = false,
  color,
  style,
}: {
  items: OverflowMenuItem[];
  accessibilityLabel: string;
  anchored?: boolean;
  disabled?: boolean;
  color?: string;
  style?: StyleProp<ViewStyle>;
}) {
  const {colors} = useTheme();
  const insets = useSafeAreaInsets();
  const {width: windowWidth, height: windowHeight} = useWindowDimensions();
  const anchorRef = useRef<View>(null);
  const [open, setOpen] = useState(false);
  const [anchorRect, setAnchorRect] = useState<AnchorRect | null>(null);
  const [cardHeight, setCardHeight] = useState<number | null>(null);

  const close = () => {
    setOpen(false);
    setCardHeight(null);
  };

  const handleOpen = () => {
    if (disabled) return;
    if (!anchored) {
      setOpen(true);
      return;
    }
    const node = anchorRef.current;
    if (node == null) {
      setAnchorRect(null);
      setOpen(true);
      return;
    }
    node.measureInWindow((x, y, width, height) => {
      if (width > 0 || height > 0) {
        setAnchorRect({x, y, width, height});
      } else {
        setAnchorRect(null);
      }
      setOpen(true);
    });
  };

  const estimatedCardHeight =
    items.reduce((sum, item) => sum + (item.detail != null ? 68 : 48), 0) + spacing.s * 2 + 2;

  let menuPositionStyle: ViewStyle = {
    top: insets.top + spacing.s,
    bottom: insets.bottom + spacing.s,
    right: insets.right + spacing.s,
  };

  if (anchored && anchorRect != null) {
    const belowTop = anchorRect.y + anchorRect.height + spacing.xs;
    const spaceBelow = windowHeight - insets.bottom - spacing.s - belowTop;
    const spaceAbove = anchorRect.y - spacing.xs - (insets.top + spacing.s);
    const requiredHeight = cardHeight ?? estimatedCardHeight;
    const flipAbove = spaceBelow < requiredHeight && spaceAbove > spaceBelow;
    const right = Math.max(
      insets.right + spacing.s,
      windowWidth - (anchorRect.x + anchorRect.width),
    );
    menuPositionStyle = flipAbove
      ? {
          top: insets.top + spacing.s,
          bottom: Math.max(insets.bottom + spacing.s, windowHeight - (anchorRect.y - spacing.xs)),
          left: insets.left + spacing.s,
          right,
          justifyContent: "flex-end",
        }
      : {
          top: Math.max(insets.top + spacing.s, belowTop),
          bottom: insets.bottom + spacing.s,
          left: insets.left + spacing.s,
          right,
          justifyContent: "flex-start",
        };
  }

  return (
    <View ref={anchorRef} collapsable={false} style={[anchored ? undefined : styles.anchor, style]}>
      <IconButton
        name="more_vert"
        accessibilityLabel={accessibilityLabel}
        onPress={handleOpen}
        disabled={disabled}
        color={color ?? colors.onSurface}
      />
      {open && (
        <Modal
          transparent
          statusBarTranslucent
          navigationBarTranslucent
          animationType="fade"
          onRequestClose={close}
          visible
        >
          <Pressable
            accessibilityLabel="Close menu"
            style={StyleSheet.absoluteFill}
            onPress={close}
          />
          <View style={[styles.menu, menuPositionStyle]} pointerEvents="box-none">
            <ScrollView
              showsVerticalScrollIndicator={false}
              onContentSizeChange={
                anchored
                  ? (_width, height) => {
                      const measured = Math.ceil(height) + 2;
                      if (measured > 0 && measured !== cardHeight) {
                        setCardHeight(measured);
                      }
                    }
                  : undefined
              }
              style={[
                styles.card,
                {backgroundColor: colors.surface, borderColor: colors.outlineVariant},
              ]}
              contentContainerStyle={styles.items}
            >
              {items.map((item) => {
                const ink = item.disabled
                  ? colors.onDisabled
                  : item.destructive
                    ? colors.error
                    : colors.onSurface;
                return (
                  <PressableScale
                    key={item.label}
                    accessibilityRole="menuitem"
                    accessibilityLabel={item.label}
                    accessibilityHint={item.detail}
                    accessibilityState={{disabled: item.disabled}}
                    disabled={item.disabled}
                    onPress={() => {
                      close();
                      item.onPress();
                    }}
                    style={styles.item}
                  >
                    <Icon name={item.icon} size={22} color={ink} />
                    <View style={styles.words}>
                      <Text style={[typeScale.bodyMedium, {color: ink}]}>{item.label}</Text>
                      {item.detail != null && (
                        <Text
                          style={[
                            typeScale.bodySmall,
                            {color: item.disabled ? colors.onDisabled : colors.onSurfaceVariant},
                          ]}
                        >
                          {item.detail}
                        </Text>
                      )}
                    </View>
                  </PressableScale>
                );
              })}
            </ScrollView>
          </View>
        </Modal>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  // The glyph's own box is wider than its dots, so it is pulled out to sit at the bar's edge.
  anchor: {marginStart: spacing.xs, marginEnd: -spacing.m},
  menu: {position: "absolute", alignItems: "flex-end", justifyContent: "flex-start"},
  card: {
    flexGrow: 0,
    minWidth: 224,
    maxWidth: 300,
    borderRadius: shape.small,
    borderWidth: 1,
    elevation: 8,
  },
  items: {paddingVertical: spacing.s},
  item: {
    minHeight: 48,
    flexDirection: "row",
    alignItems: "center",
    gap: spacing.m,
    paddingHorizontal: spacing.l,
    paddingVertical: spacing.s,
  },
  words: {flexShrink: 1},
});
