import React, {useCallback, useEffect, useRef, useState} from "react";
import {AppState, StyleSheet, View} from "react-native";
import Svg, {Path, Rect} from "react-native-svg";
import * as GatenCaptions from "../../native/GatenCaptions";
import type {CaptionSessionState} from "../../native/GatenCaptions";
import {PressableScale} from "../PressableScale";
import {useTheme} from "../theme";

const TARGET = 48;

export function useCaptionStatus(focused: boolean): CaptionSessionState {
  const [sessionState, setSessionState] = useState<CaptionSessionState>("idle");
  const readSeq = useRef(0);

  const read = useCallback(() => {
    readSeq.current += 1;
    const seq = readSeq.current;
    void GatenCaptions.getCaptionSettings()
      .then((settings) => {
        if (seq !== readSeq.current) return;
        setSessionState(settings.sessionState);
      })
      .catch(() => {});
  }, []);

  useEffect(() => {
    if (focused) {
      read();
    }
  }, [focused, read]);

  useEffect(() => {
    const appSub = AppState.addEventListener("change", (next) => {
      if (next === "active") {
        read();
      }
    });
    const captionSub = GatenCaptions.onCaptionStateChanged((event) => {
      if (
        event.sessionState === "idle" ||
        event.sessionState === "starting" ||
        event.sessionState === "listening" ||
        event.sessionState === "paused" ||
        event.sessionState === "error"
      ) {
        setSessionState(event.sessionState);
      }
    });
    return () => {
      readSeq.current += 1;
      appSub.remove();
      captionSub();
    };
  }, [read]);

  return sessionState;
}

export function CaptionStatusButton({
  sessionState,
  onOpenSettings,
}: {
  sessionState: CaptionSessionState;
  onOpenSettings: () => void;
}) {
  const {colors} = useTheme();
  const listening = sessionState === "listening" || sessionState === "starting";
  const paused = sessionState === "paused";
  const active = listening || paused;
  const strokeColor = listening ? colors.accent : colors.iconSecondary;
  const label = listening
    ? "Live captions listening. Open live caption settings."
    : paused
      ? "Live captions paused. Open live caption settings."
      : "Live captions off. Open live caption settings.";

  return (
    <PressableScale
      accessibilityRole="button"
      accessibilityLabel={label}
      onPress={onOpenSettings}
      style={styles.target}
    >
      <View style={styles.iconWrap}>
        <Svg width={24} height={24} viewBox="0 0 24 24" fill="none">
          <Rect
            x={3}
            y={5}
            width={18}
            height={14}
            rx={3}
            stroke={strokeColor}
            strokeWidth={1.8}
          />
          <Path
            d="M7 13h4m2 0h4M7 16h6"
            stroke={strokeColor}
            strokeWidth={1.8}
            strokeLinecap="round"
          />
        </Svg>
        {active && (
          <View
            style={[
              styles.activeDot,
              {
                backgroundColor: listening ? colors.success : colors.warning,
                borderColor: colors.background,
              },
            ]}
          />
        )}
      </View>
    </PressableScale>
  );
}

const styles = StyleSheet.create({
  target: {
    width: TARGET,
    height: TARGET,
    borderRadius: TARGET / 2,
    alignItems: "center",
    justifyContent: "center",
  },
  iconWrap: {
    width: 26,
    height: 26,
    alignItems: "center",
    justifyContent: "center",
  },
  activeDot: {
    position: "absolute",
    top: 1,
    right: 0,
    width: 8,
    height: 8,
    borderRadius: 4,
    borderWidth: 1.5,
  },
});
